package local.plotter;

import android.hardware.usb.UsbDeviceConnection;
import android.os.SystemClock;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class GrblLink implements AutoCloseable {
    interface Progress { void update(int done, int total); }
    static final class Connection {
        final String state;
        final String version;
        final boolean canClear;
        final String notice;

        Connection(GrblStatus status, String version) {
            this(status, version, status.hasWork(), "");
        }

        Connection(GrblStatus status, String version, boolean canClear, String notice) {
            this.state = status.state;
            this.version = version;
            this.canClear = canClear;
            this.notice = notice;
        }

        boolean ready() { return version != null; }
    }

    static final class Termination {
        final Connection connection;
        final String message;

        Termination(Connection connection, String message) {
            this.connection = connection;
            this.message = message;
        }
    }

    private static final class Step {
        final int code, x, y, z;

        Step(int code, int x, int y, int z) {
            this.code = code;
            this.x = x;
            this.y = y;
            this.z = z;
        }

        boolean empty() { return x == 0 && y == 0 && z == 0; }

        Step firstPart() {
            if (z != 0) return new Step(code, 0, 0, Math.max(-400, Math.min(400, z)));
            double distance = Math.hypot(x, y);
            if (distance <= 1000) return this;
            return new Step(code, (int) (x * 1000d / distance), (int) (y * 1000d / distance), 0);
        }

        String gcode() {
            if (z != 0) return String.format(Locale.US, "G91 G21 G1 Z%.3f F10000", z / 1000d);
            return String.format(Locale.US, "G91 G21 G%d X%.3f Y%.3f F4000", code, x / 1000d, y / 1000d);
        }
    }

    private static final double POSITION_TOLERANCE = PlotJob.XY_TOLERANCE;
    private static final double Z_TOLERANCE = 0.04;
    private static final double INCH_MM = 25.4;
    private final UsbSerialPort port;
    private final UsbDeviceConnection device;
    private final DiagnosticLog log;
    private final byte[] bytes = new byte[512];
    private final StringBuilder incoming = new StringBuilder();
    private volatile boolean stopRequested;
    private volatile boolean abortRequested;
    private volatile boolean pauseRequested;
    private boolean jogPending;
    private boolean writingPending;
    private boolean writingModesSent;
    private boolean writingZSent;
    private double writingReportScale;
    private long pausedMillis;
    private double unit = 1;
    private PlotJob.Origin workOffset;
    private PlotJob.Origin writingOrigin;
    private String verifiedVersion;

    GrblLink(UsbSerialPort port, UsbDeviceConnection device, DiagnosticLog log) {
        this.port = port;
        this.device = device;
        this.log = log;
    }

    Connection open() throws IOException {
        port.open(device);
        port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
        log.add("USB 串口已打开 · 115200 / 8N1");
        SystemClock.sleep(550);
        GrblStatus ready = null;
        for (int attempt = 0; attempt < 3 && ready == null; attempt++) {
            log.add("查询空闲状态 ?");
            try {
                ready = inspectRaw();
            } catch (ReplyTimeout e) {
                log.add(e.getMessage());
                SystemClock.sleep(250);
            }
        }
        if (ready == null) throw new ReplyTimeout("串口已打开，但 ? 没有收到状态回复");
        log.add("收到状态 " + ready.state);
        return prepare(ready);
    }

    Connection checkConnection() throws IOException {
        return prepare(inspectRaw());
    }

    private Connection prepare(GrblStatus state) throws IOException {
        if (!state.idle()) return new Connection(state, null);
        if (verifiedVersion == null) {
            try {
                verifiedVersion = verifyController();
            } catch (Stopped | Incompatible e) {
                throw e;
            } catch (IOException e) {
                // A prior link can leave a partial line or a late reply. Keep the port available for clearing.
                log.add("串口已连接，握手未完成 · " + e.getMessage());
                return new Connection(state, null, true, "控制板握手未完成。可清除旧任务后再试。");
            }
        }
        return new Connection(state, verifiedVersion);
    }

    private String verifyController() throws IOException {
        String version = null;
        for (String line : command("$I")) {
            if (line.startsWith("[VER:") && line.endsWith("]")) version = line.substring(5, line.length() - 1);
        }
        if (version == null) throw new ReplyTimeout("未收到控制板固件标识");
        if (!version.startsWith("1.1f.20240527:")) throw new Incompatible("固件与本机预设不匹配");
        boolean foundUnits = false;
        for (String line : command("$$")) {
            if ("$13=0".equals(line) || "$13=1".equals(line)) {
                unit = line.endsWith("1") ? INCH_MM : 1;
                log.add("控制板设置 " + line);
                foundUnits = true;
            }
        }
        if (!foundUnits) throw new IOException("读取不到控制板的坐标单位");
        workOffset = null;
        return version.endsWith(":") ? version.substring(0, version.length() - 1) : version;
    }

    GrblStatus inspect() throws IOException {
        return inspectRaw().scaled(unit);
    }

    private GrblStatus inspectRaw() throws IOException {
        checkpoint();
        send("?");
        long end = serialTime() + 1600;
        while (serialTime() < end) {
            checkpoint();
            String line = next(end);
            if (line == null) break;
            if (line.startsWith("ALARM:")) throw new IOException("控制板报警 " + line);
            if (writingPending && line.startsWith("Grbl ")) throw new IOException("书写时控制板重启");
            if (line.startsWith("<") && line.endsWith(">")) {
                GrblStatus status = GrblStatus.parse(line, 1, workOffset);
                workOffset = status.workOffset;
                return status;
            }
        }
        throw new ReplyTimeout("控制板没有回复 ?");
    }

    PlotJob.Origin adoptWorkOrigin() throws IOException {
        for (int attempt = 0; attempt < 25; attempt++) {
            GrblStatus status = inspect();
            if (!status.idle()) throw new IOException("机器状态为 " + status.state + "，请先恢复空闲状态");
            if (status.machine != null && status.workOffset != null) return status.workOffset;
            SystemClock.sleep(110);
        }
        throw new IOException("读取不到现有工作原点");
    }

    PlotJob.Origin current() throws IOException {
        GrblStatus status = inspect();
        if (!status.idle() || status.machine == null) throw new IOException("请等机器空闲并返回位置");
        return status.machine;
    }

    void write(WritingJob job, boolean dryRun, Progress progress) throws IOException {
        pausedMillis = 0;
        writingOrigin = null;
        writingModesSent = false;
        writingZSent = false;
        writingReportScale = 0;
        workOffset = null;
        if (!inspectRaw().idle()) throw new Preflight("请等控制板空闲后再开始书写");
        writingModesSent = true;
        configureRelativeMode();
        workOffset = null;
        PlotJob.Origin start = null;
        for (int attempt = 0; attempt < 25 && start == null; attempt++) {
            GrblStatus status = inspectRaw();
            if (!status.idle()) throw new Preflight("机器状态为 " + status.state + "，请先恢复空闲");
            start = status.machine;
            if (start == null) SystemClock.sleep(110);
        }
        if (start == null) throw new Preflight("控制板未返回当前位置");
        writingOrigin = start;
        log.add(String.format(Locale.US, "本次起点原始坐标 %.4f, %.4f, %.4f", start.x, start.y, start.z));
        int x = 0, y = 0, z = 0;
        int lines = 0;
        for (WritingJob.Move move : job.moves) {
            if (!dryRun || !move.penMove()) {
                int nextX = move.penMove() ? x : microns(move.x);
                int nextY = move.penMove() ? y : microns(move.y);
                int nextZ = move.penMove() ? microns(move.z) : z;
                Step step = new Step(move.code, nextX - x, nextY - y, nextZ - z);
                String context = "第 " + move.line + " 条 · ";
                if (!step.empty() && writingReportScale == 0) {
                    Step first = step.firstPart();
                    sendWritingStep(first, context);
                    synchronize();
                    PlotJob.Origin actual = awaitStopped(true, false).machine;
                    writingPending = false;
                    verifyReportScale(start, actual, x + first.x, y + first.y, z + first.z);
                    step = new Step(step.code, step.x - first.x, step.y - first.y, step.z - first.z);
                    if (!step.empty() && writingReportScale == 0)
                        throw new IOException("无法确认控制板的坐标单位，已中止后续动作");
                }
                if (!step.empty()) sendWritingStep(step, context);
                x = nextX;
                y = nextY;
                z = nextZ;
            }
            progress.update(++lines, job.moves.size());
        }
        synchronize();
        PlotJob.Origin end = awaitStopped(true, false).machine;
        writingPending = false;
        if (!matchesDelta(start, end, 0, 0, 0, writingReportScale == 0 ? 1 : writingReportScale)) {
            throw new IOException("控制板未确认已停在本次起点");
        }
        command("G90");
        writingOrigin = null;
        writingModesSent = false;
        log.add("控制板已空闲，机器坐标已回到本次起点");
    }

    private void sendWritingStep(Step step, String context) throws IOException {
        checkpoint();
        writingPending = true;
        if (step.z != 0) writingZSent = true;
        command(step.gcode(), 15000, context);
    }

    private void synchronize() throws IOException {
        // Grbl acknowledges queued moves before execution. A dwell drains the planner.
        command("G4 P0.01", 60000, "");
    }

    private void configureRelativeMode() throws IOException {
        command("G21");
        command("G91");
        command("G94");
        for (String line : command("$G")) {
            if (!line.startsWith("[GC:") || !line.endsWith("]")) continue;
            List<String> modes = java.util.Arrays.asList(line.substring(4, line.length() - 1).split("\\s+"));
            if (modes.contains("G21") && modes.contains("G91") && modes.contains("G94")) return;
        }
        throw new Preflight("控制板未确认毫米相对坐标模式");
    }

    private void verifyReportScale(PlotJob.Origin start, PlotJob.Origin actual, int x, int y, int z)
            throws IOException {
        boolean millimetres = matchesDelta(start, actual, x, y, z, 1);
        boolean inches = matchesDelta(start, actual, x, y, z, INCH_MM);
        if (!millimetres && !inches) throw new IOException("首段位移和控制板回报不符，已中止后续动作");
        if (millimetres != inches && Math.max(Math.hypot(x, y), Math.abs(z)) >= 250) {
            writingReportScale = millimetres ? 1 : INCH_MM;
            log.add("用首段毫米位移核对坐标回报 · " + (millimetres ? "毫米" : "英寸"));
        }
    }

    private static boolean matchesDelta(PlotJob.Origin start, PlotJob.Origin actual, int x, int y, int z,
                                        double scale) {
        return Math.hypot((actual.x - start.x) * scale - x / 1000d,
                (actual.y - start.y) * scale - y / 1000d) <= POSITION_TOLERANCE &&
                Math.abs((actual.z - start.z) * scale - z / 1000d) <= Z_TOLERANCE;
    }

    private static int microns(double mm) { return (int) Math.round(mm * 1000); }

    Termination terminateWriting() throws IOException {
        if (!terminateRequested()) throw new Stopped();
        PlotJob.Origin origin = writingOrigin;
        boolean raised = !writingZSent;
        double scale = writingReportScale;
        pauseRequested = false;
        stopRequested = false;
        pausedMillis = 0;
        if (origin == null && !writingModesSent)
            return new Termination(checkConnection(), "已终止 · 可以开始新任务");

        GrblStatus still = discardQueue();
        GrblStatus after = awaitStopped(false, false);
        PlotJob.Origin stoppedAt = still.machine;
        PlotJob.Origin position = after.machine;
        Connection ready = prepareAfterClear(after);
        if (!ready.ready()) {
            return new Termination(ready, "旧任务已清除 · 请检查写字机状态");
        }
        if (!raised) {
            if (scale != 0 && stoppedAt != null && position == null) {
                try {
                    position = awaitStopped(true, false).machine;
                } catch (ReplyTimeout e) {
                    log.add("旧任务已清除，重新读取笔尖高度超时");
                }
            }
            if (scale == 0 || stoppedAt == null || position == null ||
                    !matchesDelta(stoppedAt, position, 0, 0, 0, scale)) {
                return new Termination(ready, "旧任务已清除 · 无法确认笔高，请手动抬笔");
            }
            double depth = (position.z - origin.z) * scale;
            if (depth < -Z_TOLERANCE || depth > PlotJob.MAX_PEN_DEPTH + Z_TOLERANCE)
                return new Termination(ready, "旧任务已清除 · 笔高异常，请手动抬笔");
            if (depth > Z_TOLERANCE) {
                int lift = -Math.min(microns(depth), microns(PlotJob.MAX_PEN_DEPTH));
                configureRelativeMode();
                sendWritingStep(new Step(1, 0, 0, lift), "终止抬笔 · ");
                synchronize();
                PlotJob.Origin lifted = awaitStopped(true, false).machine;
                writingPending = false;
                command("G90");
                double remainingDepth = (lifted.z - origin.z) * scale;
                if (Math.abs(remainingDepth) > Z_TOLERANCE ||
                        !matchesDelta(position, lifted, 0, 0, lift, scale)) {
                    return new Termination(ready, "旧任务已清除 · 抬笔高度未确认，请检查笔尖");
                }
            }
        }
        writingPending = false;
        writingOrigin = null;
        log.add("已终止书写，Z 已回到抬笔高度");
        return new Termination(ready, "已终止 · 旧任务已清除");
    }

    Connection clearOldJob() throws IOException {
        stopRequested = false;
        pauseRequested = false;
        pausedMillis = 0;
        discardQueue();
        return prepareAfterClear(awaitStopped(false, false));
    }

    private Connection prepareAfterClear(GrblStatus stopped) throws IOException {
        Connection state = prepare(stopped);
        return state.ready() ? state : new Connection(stopped, null, false, "旧任务已清除，请检查写字机状态。");
    }

    private GrblStatus discardQueue() throws IOException {
        checkpoint();
        send("!");
        log.add("停止接收本页指令，等待控制板停稳");
        GrblStatus still = awaitStopped(false, true);
        checkpoint();
        incoming.setLength(0);
        send("\u0018");
        log.add("控制板已停稳，发送软复位清除队列");
        long deadline = serialTime() + 4000;
        for (String line; (line = next(deadline)) != null;) {
            if (line.startsWith("Grbl ")) {
                workOffset = null;
                verifiedVersion = null;
                writingPending = false;
                writingOrigin = null;
                writingModesSent = false;
                log.add("已收到控制板复位确认");
                return still;
            }
        }
        throw new ReplyTimeout("控制板未确认清除旧任务");
    }

    private GrblStatus awaitStopped(boolean needPosition, boolean allowHold) throws IOException {
        long deadline = serialTime() + 7000;
        int idleReports = 0;
        while (serialTime() < deadline) {
            GrblStatus status = inspectRaw();
            if (!status.stopped() && !status.hasWork())
                throw new IOException("控制板状态为 " + status.state + "，无法继续");
            boolean positioned = !needPosition || status.machine != null;
            if (allowHold && "Hold:0".equals(status.state) && positioned) return status;
            // A report may arrive just before Grbl applies the hold. Require two Idle reports before resetting.
            if (status.idle() && positioned) {
                if (!allowHold || ++idleReports == 2) return status;
            } else idleReports = 0;
            SystemClock.sleep(100);
        }
        throw new ReplyTimeout("控制板未确认停稳或未返回坐标");
    }

    void plot(PlotJob job, PlotJob.Origin origin, boolean dryRun, double depth, Progress progress) throws IOException {
        job.validate();
        PlotJob.Origin current = current();
        verifyOrigin(current, origin);
        if (Math.abs(current.z - origin.z) > Z_TOLERANCE)
            throw new Preflight("笔架还没有回到抬笔位");
        if (!dryRun && (!Double.isFinite(depth) || depth < 0.15 || depth > PlotJob.MAX_PEN_DEPTH))
            throw new Preflight("请先保存落笔位");
        int travelFeed = dryRun ? PlotJob.DRY_RUN_FEED : Math.max(job.feed, 900);
        int drawFeed = dryRun ? PlotJob.DRY_RUN_FEED : job.feed;
        log.add(dryRun ? "开始 X/Y 空跑" : "开始试画");
        int completed = 0;
        for (List<PlotJob.Point> stroke : job.strokes) {
            current = moveXY(current, job.pointAt(origin, stroke.get(0)), travelFeed);
            if (!dryRun) current = moveZ(current, origin.z + depth);
            for (int i = 1; i < stroke.size(); i++) {
                current = moveXY(current, job.pointAt(origin, stroke.get(i)), drawFeed);
            }
            if (!dryRun) current = moveZ(current, origin.z);
            progress.update(++completed, job.strokes.size());
        }
        moveXY(current, origin, travelFeed);
        log.add(dryRun ? "空跑完成，已回到原点" : "试画完成，已回到原点");
    }

    boolean adjustPen(PlotJob.Origin origin, double delta) throws IOException {
        PlotJob.Origin here = current();
        verifyOrigin(here, origin);
        double lowest = origin.z + PlotJob.MAX_PEN_DEPTH;
        double target = here.z + delta;
        if (target < origin.z - POSITION_TOLERANCE || target > lowest + POSITION_TOLERANCE) {
            throw new Preflight("已到笔高调整范围的边缘");
        }
        PlotJob.Origin result = moveZ(here, Math.max(origin.z, Math.min(lowest, target)));
        return Math.abs(result.z - origin.z) <= Z_TOLERANCE;
    }

    double savePen(PlotJob.Origin origin) throws IOException {
        PlotJob.Origin here = current();
        verifyOrigin(here, origin);
        double depth = Math.min(PlotJob.MAX_PEN_DEPTH, Math.round((here.z - origin.z) * 100) / 100d);
        if (depth < 0.15) throw new Preflight("请先用落笔按钮让笔尖轻触纸面");
        moveZ(here, origin.z);
        return depth;
    }

    private static void verifyOrigin(PlotJob.Origin current, PlotJob.Origin origin) throws Preflight {
        if (current.x < origin.x - POSITION_TOLERANCE ||
                current.x > origin.x + PlotJob.MACHINE_TRAVEL + POSITION_TOLERANCE ||
                current.y > origin.y + POSITION_TOLERANCE ||
                current.y < origin.y - PlotJob.MACHINE_TRAVEL - POSITION_TOLERANCE ||
                current.z < origin.z - POSITION_TOLERANCE ||
                current.z > origin.z + PlotJob.MAX_PEN_DEPTH + POSITION_TOLERANCE) {
            throw new Preflight("当前位置和保存的原点不一致，请抬起笔并重新设定绘图原点");
        }
    }

    private PlotJob.Origin moveXY(PlotJob.Origin from, PlotJob.Origin to, int feed) throws IOException {
        PlotJob.Origin current = from;
        for (PlotJob.Origin step : PlotJob.steps(from, to)) {
            if (Math.hypot(step.x - current.x, step.y - current.y) <= POSITION_TOLERANCE) continue;
            PlotJob.Origin target = new PlotJob.Origin(step.x, step.y, current.z);
            current = jog(PlotJob.xyCommand(current, target, feed), target);
        }
        return current;
    }

    private PlotJob.Origin moveZ(PlotJob.Origin from, double z) throws IOException {
        int count = (int) Math.ceil(Math.abs(z - from.z) / (PlotJob.MAX_Z_STEP - Z_TOLERANCE));
        PlotJob.Origin current = from;
        for (int i = 1; i <= count; i++) {
            double step = from.z + (z - from.z) * i / count;
            if (Math.abs(step - current.z) <= Z_TOLERANCE) continue;
            PlotJob.Origin target = new PlotJob.Origin(current.x, current.y, step);
            current = jog(PlotJob.zCommand(step - current.z), target);
        }
        return current;
    }

    private PlotJob.Origin jog(String line, PlotJob.Origin target) throws IOException {
        checkpoint();
        jogPending = true;
        command(line);
        long end = SystemClock.elapsedRealtime() + 10000;
        boolean moved = false;
        int misses = 0;
        while (SystemClock.elapsedRealtime() < end) {
            checkpoint();
            GrblStatus s = inspect();
            if (s.state.startsWith("Alarm") || s.state.startsWith("Hold") || s.state.startsWith("Door")) {
                throw new IOException("机器状态异常 " + s.state);
            }
            PlotJob.Origin current = s.machine;
            if (s.idle() && current != null) {
                boolean atTarget = Math.abs(current.z - target.z) <= Z_TOLERANCE &&
                        Math.hypot(current.x - target.x, current.y - target.y) <= POSITION_TOLERANCE;
                if (atTarget) {
                    jogPending = false;
                    return current;
                }
                if (++misses >= 5 || moved) break;
            }
            if ("Jog".equals(s.state)) moved = true;
            SystemClock.sleep(75);
        }
        throw new IOException("未到达目标位置 · " + line);
    }

    private List<String> command(String command) throws IOException {
        return command(command, 2200, "");
    }

    private List<String> command(String command, int timeout, String context) throws IOException {
        checkpoint();
        log.add(context + "发送 " + command);
        try {
            send(command + "\n");
        } catch (IOException e) {
            throw new IOException(context + "串口发送失败 · " + command, e);
        }
        List<String> result = new ArrayList<>();
        long end = serialTime() + timeout;
        while (serialTime() < end) {
            checkpoint();
            String line = next(end);
            if (line == null) break;
            if ("ok".equals(line)) {
                log.add("收到 ok · " + command);
                return result;
            }
            if (line.startsWith("error:") || line.startsWith("ALARM:")) {
                throw new IOException(context + command + " 返回 " + line);
            }
            if (writingPending && line.startsWith("Grbl ")) {
                throw new IOException(context + "控制板重启");
            }
            if (!line.isEmpty() && !line.startsWith("<")) result.add(line);
        }
        throw new ReplyTimeout(context + "没有收到 " + command + " 的确认");
    }

    private String next(long end) throws IOException {
        while (serialTime() < end) {
            checkpoint();
            int newline = incoming.indexOf("\n");
            if (newline >= 0) {
                String line = incoming.substring(0, newline).trim();
                incoming.delete(0, newline + 1);
                return line;
            }
            int received = port.read(bytes, 80);
            if (received > 0) {
                incoming.append(new String(bytes, 0, received, StandardCharsets.US_ASCII));
                if (incoming.length() > 16000) throw new IOException("串口返回格式异常");
            }
        }
        return null;
    }

    private void send(String text) throws IOException {
        port.write(text.getBytes(StandardCharsets.US_ASCII), 250);
    }

    void requestStop() { stopRequested = true; }

    void requestAbort() { abortRequested = true; }

    boolean terminateRequested() { return stopRequested && !abortRequested; }

    boolean aborted() { return abortRequested; }

    boolean mayHaveQueuedMotion() { return writingPending; }

    void clearUserRequests() {
        stopRequested = false;
        pauseRequested = false;
    }

    void requestPause(boolean paused) { pauseRequested = paused; }

    private long serialTime() { return SystemClock.elapsedRealtime() - pausedMillis; }

    boolean holdWriting() {
        if (!writingPending) return false;
        try {
            send("!");
            log.add("已发送进给保持 !");
            return true;
        } catch (IOException e) {
            log.add("进给保持发送失败");
            return false;
        }
    }

    boolean cancelJog() {
        if (!jogPending) return false;
        try {
            port.write(new byte[]{(byte) 0x85}, 250);
            log.add("已发送点动取消 0x85");
            return true;
        } catch (IOException e) {
            log.add("点动取消发送失败");
            return false;
        }
    }

    private void checkpoint() throws IOException {
        if (stopRequested || abortRequested) throw new Stopped();
        if (!pauseRequested) return;
        long started = SystemClock.elapsedRealtime();
        if (writingPending) {
            send("!");
            log.add("已发送暂停 !");
        }
        while (pauseRequested && !stopRequested && !abortRequested) SystemClock.sleep(40);
        if (stopRequested || abortRequested) throw new Stopped();
        if (writingPending) {
            send("~");
            log.add("已发送继续 ~");
        }
        pausedMillis += SystemClock.elapsedRealtime() - started;
    }

    @Override public void close() {
        try {
            if (port.isOpen()) port.close();
            else device.close();
        } catch (IOException ignored) {
            device.close();
        }
    }

    static final class Stopped extends IOException {}
    private static final class Incompatible extends IOException {
        Incompatible(String message) { super(message); }
    }
    private static final class ReplyTimeout extends IOException {
        ReplyTimeout(String message) { super(message); }
    }
    static final class Preflight extends IOException {
        Preflight(String message) { super(message); }
    }
}
