package local.plotter;

import com.hoho.android.usbserial.driver.UsbSerialPort;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

final class SerialChecks {
    public static void main(String[] args) throws Exception {
        Controller machine = new Controller();
        DiagnosticLog log = new DiagnosticLog();
        GrblLink link = new GrblLink(machine.port(), null, log);
        if (!"1.1f.20240527".equals(link.open().version)) throw new AssertionError("Firmware check failed");
        PlotJob.Origin origin = link.adoptWorkOrigin();
        PlotJob job = new PlotJob(null, null, 5, 5, 22, 10, 600,
                Arrays.asList(
                        Arrays.asList(new PlotJob.Point(2, 3), new PlotJob.Point(8, 3)),
                        Arrays.asList(new PlotJob.Point(14, 7), new PlotJob.Point(20, 7))));
        List<Integer> progress = new ArrayList<>();
        link.plot(job, origin, true, 0, (done, total) -> progress.add(done));
        if (!machine.zPositions.isEmpty()) throw new AssertionError("Dry run issued Z movement");
        if (!progress.equals(Arrays.asList(1, 2))) throw new AssertionError("Bad progress");
        returnedToOrigin(machine);

        link.adjustPen(origin, PlotJob.PEN_STEP);
        double depth = link.savePen(origin);
        if (Math.abs(depth - 0.2) > 0.03) throw new AssertionError("Saved pen depth " + depth);
        machine.zPositions.clear();
        link.plot(job, origin, false, depth, (done, total) -> {});
        if (machine.zPositions.size() != 4 || machine.zPositions.get(0) < 0.15 ||
                Math.abs(machine.zPositions.get(1)) > 0.04 || machine.zPositions.get(2) < 0.15 ||
                Math.abs(machine.zPositions.get(3)) > 0.04)
            throw new AssertionError("Pen must lift between the two strokes: " + machine.zPositions);
        returnedToOrigin(machine);

        machine.onMotion = link::requestStop;
        int beforeStop = machine.motions;
        try {
            link.plot(job, origin, true, 0, (done, total) -> {});
            throw new AssertionError("Stopped connection continued a job");
        } catch (GrblLink.Stopped expected) { }
        if (machine.motions != beforeStop + 1 || !link.cancelJog() || !machine.canceled)
            throw new AssertionError("Stop leaked motion or cancel did not reach controller");

        Controller stalled = new Controller();
        stalled.dropFirstStatus = true;
        stalled.ignoreMotion = true;
        GrblLink failing = new GrblLink(stalled.port(), null, log);
        failing.open();
        try {
            failing.plot(job, failing.adoptWorkOrigin(), true, 0, (done, total) -> {});
            throw new AssertionError("Stationary machine was treated as moving");
        } catch (java.io.IOException expected) {
            if (!expected.getMessage().contains("未到达目标位置")) throw expected;
        }
        if (stalled.motions != 1 || !failing.cancelJog() || !stalled.canceled)
            throw new AssertionError("Stalled move was resent or cancellation was skipped");
        if (!log.snapshot().contains("控制板没有回复 ?")) throw new AssertionError("Handshake timeout was lost");
        System.out.println("Simulated reconnect, XY-only dry run, pen calibration, two-stroke cycle, stalled move and stop passed.");
        checkWriting(Files.readAllBytes(Paths.get(args[0])));
        checkLargeWritingPage();
    }

    private static void checkLargeWritingPage() throws IOException {
        Controller machine = new Controller();
        machine.reportScale = 1;
        GrblLink link = new GrblLink(machine.port(), null, new DiagnosticLog());
        link.open();
        WritingJob job = WritingJob.fromStrokes(Arrays.asList(Arrays.asList(
                new PlotJob.Point(220, 260), new PlotJob.Point(235, 270))));
        link.write(job, false, (done, total) -> {});
        if (!at(machine, 0, 0, 0) || machine.program.size() < 3 || distanceOf(machine.program.get(0)) > 1 ||
                Math.abs(axis(machine.program.get(0), 'X') + axis(machine.program.get(1), 'X') - 220) > 0.001 ||
                Math.abs(axis(machine.program.get(0), 'Y') + axis(machine.program.get(1), 'Y') + 260) > 0.001)
            throw new AssertionError("Large paper position failed to reach the serial writer");
        System.out.println("Relative path beyond 200 mm on both axes passed.");
    }

    private static void checkWriting(byte[] source) throws Exception {
        WritingJob job = WritingJob.read(new ByteArrayInputStream(source));
        if (job.strokes.size() != 20 || job.moves.size() != 151 || job.width != 16.712 || job.height != 7.166)
            throw new AssertionError("Unexpected dimensions or commands in original sample");
        String input = new String(source, StandardCharsets.US_ASCII);
        for (String bad : Arrays.asList(input.replace("G21", "G20"), input.replace("Z4.0", "Z40.0"),
                input.replace("G90G0 X0Y0", ""), input + "\nG0 X0Y0", input.replace("X0.463", "X200.463"))) {
            try {
                WritingJob.read(new ByteArrayInputStream(bad.getBytes(StandardCharsets.US_ASCII)));
                throw new AssertionError("Invalid file was accepted");
            } catch (IOException expected) { }
        }

        Controller machine = new Controller();
        GrblLink link = new GrblLink(machine.port(), null, new DiagnosticLog());
        link.open();
        machine.x = -25.4;
        machine.y = 50.8;
        machine.z = 2.54;
        link.write(job, false, (done, total) -> {});
        checkRelativeStart(machine);
        if (!machine.program.get(2).equals("G91 G21 G1 Z4.000 F10000") ||
                machine.syncCount != 2 || !at(machine, -25.4, 50.8, 2.54))
            throw new AssertionError("Wrong translation of original writing path");

        machine.x = 12.7;
        machine.y = -6.35;
        machine.program.clear();
        machine.syncCount = 0;
        link.write(job, true, (done, total) -> {});
        checkRelativeStart(machine);
        if (machine.program.stream().anyMatch(line -> line.contains(" Z")) || !at(machine, 12.7, -6.35, 2.54))
            throw new AssertionError("Dry run moved the pen or used the old origin");

        machine.program.clear();
        machine.errorAt = 4;
        try {
            link.write(job, false, (done, total) -> {});
            throw new AssertionError("Writing ignored a firmware error");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("error:20")) throw expected;
        }
        if (machine.program.size() != 4 || !link.holdWriting() || !machine.held)
            throw new AssertionError("Writing continued or skipped hold after error");

        Controller stopped = new Controller();
        GrblLink stopLink = new GrblLink(stopped.port(), null, new DiagnosticLog());
        stopLink.open();
        stopped.onMotion = stopLink::requestStop;
        try {
            stopLink.write(job, false, (done, total) -> {});
            throw new AssertionError("Writing ignored stop");
        } catch (GrblLink.Stopped expected) { }
        if (stopped.program.size() != 1 || !stopLink.holdWriting() || !stopped.held)
            throw new AssertionError("Writing stop sent an extra motion");

        Controller reset = new Controller();
        GrblLink resetLink = new GrblLink(reset.port(), null, new DiagnosticLog());
        resetLink.open();
        reset.onMotion = () -> reset.reply("Grbl 1.1f ['$' for help]\r\n");
        try {
            resetLink.write(job, false, (done, total) -> {});
            throw new AssertionError("Writing continued after controller restart");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("控制板重启")) throw expected;
        }
        if (reset.program.size() != 1) throw new AssertionError("Restart sent an extra motion");

        Controller paused = new Controller();
        GrblLink pauseLink = new GrblLink(paused.port(), null, new DiagnosticLog());
        pauseLink.open();
        paused.onMotion = () -> {
            if (paused.program.size() == 1) pauseLink.requestPause(true);
        };
        paused.onHold = () -> pauseLink.requestPause(false);
        pauseLink.write(job, false, (done, total) -> {});
        if (!paused.realtime.equals(Arrays.asList("!", "~")) || !at(paused, 0, 0, 0))
            throw new AssertionError("Pause and resume should issue real-time commands and preserve the program");

        Controller wrongEnd = new Controller();
        wrongEnd.failToReturn = true;
        GrblLink wrongEndLink = new GrblLink(wrongEnd.port(), null, new DiagnosticLog());
        wrongEndLink.open();
        try {
            wrongEndLink.write(job, false, (done, total) -> {});
            throw new AssertionError("Accepted wrong final position");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("本次起点")) throw expected;
        }
        checkTermination(job, false);
        checkTermination(job, true);
        checkChangedPosition(job);
        checkReconnect("Run", job);
        checkReconnect("Hold:0", job);
        checkReconnect("Idle", job);
        checkAlarmDoesNotReset();
        checkMismatchedUnits(job);
        System.out.println("Original writing sample, malformed files, fresh XYZ origin, XY dry run, synchronization, errors and stop passed.");
    }

    private static void checkTermination(WritingJob job, boolean pauseFirst) throws Exception {
        Controller machine = new Controller();
        machine.reportScale = 1;
        machine.x = -25.4;
        machine.y = 50.8;
        machine.z = 2.54;
        GrblLink link = new GrblLink(machine.port(), null, new DiagnosticLog());
        link.open();
        machine.executeFirst = 4;
        machine.onMotion = () -> {
            if (machine.program.size() == 5) {
                if (pauseFirst) link.requestPause(true);
                else link.requestStop();
            }
        };
        if (pauseFirst) machine.onHold = link::requestStop;
        expectUserStop(link, job);
        machine.onMotion = null;
        machine.onHold = null;
        GrblLink.Termination result = link.terminateWriting();
        if (!result.connection.ready() || result.connection.canClear || machine.resets != 1 ||
                machine.realtime.contains("~") || machine.program.size() != 6 ||
                !machine.program.get(5).equals("G91 G21 G1 Z-4.000 F10000") ||
                !at(machine, -24.835, 47.571, 2.54) || !machine.queued.isEmpty()) {
            throw new AssertionError("Termination must clear the old queue, lift Z only and stay connected");
        }
        machine.program.clear();
        machine.executeFirst = 0;
        link.write(job, false, (done, total) -> {});
        if (!at(machine, -24.835, 47.571, 2.54) || machine.openCount != 1) {
            throw new AssertionError("A new task did not restart cleanly on the same USB connection");
        }
    }

    private static void checkChangedPosition(WritingJob job) throws Exception {
        Controller machine = new Controller();
        GrblLink link = new GrblLink(machine.port(), null, new DiagnosticLog());
        link.open();
        machine.executeFirst = 4;
        machine.changePositionOnReset = true;
        machine.onMotion = () -> { if (machine.program.size() == 5) link.requestStop(); };
        expectUserStop(link, job);
        GrblLink.Termination result = link.terminateWriting();
        if (machine.program.size() != 5 || !result.connection.ready() || result.connection.canClear ||
                !result.message.contains("旧任务已清除") || !result.message.contains("手动抬笔") ||
                link.mayHaveQueuedMotion())
            throw new AssertionError("Unsafe lift or already cleared queue offered again");
    }

    private static void checkReconnect(String startupState, WritingJob job) throws Exception {
        Controller machine = new Controller();
        machine.state = startupState;
        machine.z = 2.54;
        machine.lateAck = "Idle".equals(startupState);
        machine.queued.add("G53 G0 X100.000 Y100.000 F4000");
        GrblLink link = new GrblLink(machine.port(), null, new DiagnosticLog());
        GrblLink.Connection stopped = link.open();
        if (stopped.ready() || !stopped.canClear || !startupState.equals(stopped.state) ||
                machine.firmwareChecks != ("Idle".equals(startupState) ? 1 : 0))
            throw new AssertionError("Reconnecting to " + startupState + " must allow recovery");
        GrblLink.Connection recovered = link.clearOldJob();
        if (!recovered.ready() || machine.resets != 1 || !machine.program.isEmpty() ||
                !machine.queued.isEmpty() || machine.realtime.contains("~") ||
                machine.openCount != 1 || machine.x != 0 || machine.y != 0 || machine.z != 2.54) {
            throw new AssertionError("Clearing an interrupted task must leave XYZ in place");
        }
        link.write(job, false, (done, total) -> {});
        checkRelativeStart(machine);
        if (machine.openCount != 1 || !at(machine, 0, 0, 2.54))
            throw new AssertionError("A new task could not start after clearing the old one");
        System.out.println("Reconnection from " + startupState + " cleared the queued program without motion.");
    }

    private static void checkMismatchedUnits(WritingJob job) throws Exception {
        // The incident's raw positions. The controller reports mm even though $$ has $13=1.
        Controller machine = new Controller();
        machine.reportScale = 1;
        machine.state = "Hold:0";
        machine.x = 27.775;
        machine.y = -28.144;
        machine.z = 4.000;
        machine.queued.add("G53 G1 Z101.600 F10000");
        DiagnosticLog log = new DiagnosticLog();
        GrblLink link = new GrblLink(machine.port(), null, log);
        if (link.open().ready() || !link.clearOldJob().ready() || !at(machine, 27.775, -28.144, 4))
            throw new AssertionError("Replaying the incident's queue reset did not preserve position");
        link.write(job, false, (done, total) -> {});
        checkRelativeStart(machine);
        if (!at(machine, 27.775, -28.144, 4) || !log.snapshot().contains("坐标回报 · 毫米") ||
                machine.program.stream().anyMatch(line -> line.contains("G53") || line.contains("Z101.600")))
            throw new AssertionError("Status value with a 25.4× mismatch was sent back as a target");

        Controller mismatched = new Controller();
        mismatched.reportScale = 1;
        mismatched.motionGain = 2;
        GrblLink rejecting = new GrblLink(mismatched.port(), null, new DiagnosticLog());
        rejecting.open();
        try {
            rejecting.write(job, false, (done, total) -> {});
            throw new AssertionError("Unrecognised motion scale was accepted");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("首段位移")) throw expected;
        }
        if (mismatched.program.size() != 1 || distanceOf(mismatched.program.get(0)) > 1 ||
                rejecting.mayHaveQueuedMotion())
            throw new AssertionError("Commands continued following a failed first movement check");

        Controller absoluteOnly = new Controller();
        absoluteOnly.refuseRelativeMode = true;
        GrblLink noRelative = new GrblLink(absoluteOnly.port(), null, new DiagnosticLog());
        noRelative.open();
        try {
            noRelative.write(job, false, (done, total) -> {});
            throw new AssertionError("Unverified G91 mode was accepted");
        } catch (GrblLink.Preflight expected) {
            if (!absoluteOnly.program.isEmpty()) throw new AssertionError("Moved without relative mode");
        }
        System.out.println("Incident replay: lying $13, bounded first move, incompatible motion and safe termination passed.");
    }

    private static void checkRelativeStart(Controller machine) {
        if (machine.program.size() < 3 || distanceOf(machine.program.get(0)) > 1 ||
                machine.program.stream().anyMatch(line -> !line.startsWith("G91 G21 ")))
            throw new AssertionError("Motion was not sent as bounded-checked relative millimetre commands");
        double dx = axis(machine.program.get(0), 'X') + axis(machine.program.get(1), 'X');
        double dy = axis(machine.program.get(0), 'Y') + axis(machine.program.get(1), 'Y');
        if (Math.abs(dx - 0.463) > 0.000001 || Math.abs(dy + 2.589) > 0.000001)
            throw new AssertionError("First move no longer matches the original trajectory");
    }

    private static double distanceOf(String line) {
        return Math.hypot(axis(line, 'X'), axis(line, 'Y'));
    }

    private static double axis(String line, char axis) {
        for (String word : line.split(" "))
            if (word.charAt(0) == axis) return Double.parseDouble(word.substring(1));
        return 0;
    }

    private static boolean at(Controller machine, double x, double y, double z) {
        return Math.hypot(machine.x - x, machine.y - y) <= 0.001 && Math.abs(machine.z - z) <= 0.001;
    }

    private static void checkAlarmDoesNotReset() throws IOException {
        Controller machine = new Controller();
        machine.state = "Alarm";
        GrblLink link = new GrblLink(machine.port(), null, new DiagnosticLog());
        GrblLink.Connection state = link.open();
        if (state.ready() || state.canClear)
            throw new AssertionError("Alarm was offered as a recoverable writing queue");
        try {
            link.clearOldJob();
            throw new AssertionError("An alarm must halt recovery");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("Alarm")) throw expected;
        }
        if (machine.resets != 0 || !machine.program.isEmpty())
            throw new AssertionError("Recovery sent commands while controller was in alarm");
    }

    private static void expectUserStop(GrblLink link, WritingJob job) throws IOException {
        try {
            link.write(job, false, (done, total) -> {});
            throw new AssertionError("Writing ignored termination");
        } catch (GrblLink.Stopped expected) {
            if (!link.terminateRequested()) throw new AssertionError("Missed user termination");
        }
    }

    private static void returnedToOrigin(Controller machine) {
        if (Math.hypot(machine.x, machine.y) > 0.12 || Math.abs(machine.z) > 0.04)
            throw new AssertionError("Plot must finish at the raised origin");
    }

    private static final class Controller {
        final ArrayDeque<byte[]> pending = new ArrayDeque<>();
        final ArrayDeque<String> queued = new ArrayDeque<>();
        final List<Double> zPositions = new ArrayList<>();
        final List<String> program = new ArrayList<>();
        final List<String> realtime = new ArrayList<>();
        double x, y, z;
        double reportScale = 25.4, motionGain = 1;
        int motions, errorAt, openCount, resets, firmwareChecks, executeFirst, syncCount;
        String state = "Idle";
        String lastStatus = "";
        boolean canceled, ignoreMotion, dropFirstStatus, held, failToReturn, changePositionOnReset;
        boolean lateAck, relativeMode, refuseRelativeMode;
        Runnable onMotion, onHold;

        UsbSerialPort port() {
            return (UsbSerialPort) Proxy.newProxyInstance(UsbSerialPort.class.getClassLoader(),
                    new Class<?>[]{UsbSerialPort.class}, (self, method, args) -> {
                        switch (method.getName()) {
                            case "read":
                                byte[] reply = pending.poll();
                                if (reply == null) return 0;
                                System.arraycopy(reply, 0, args[0], 0, reply.length);
                                return reply.length;
                            case "write":
                                byte[] command = (byte[]) args[0];
                                if (command.length == 1 && command[0] == (byte) 0x85) canceled = true;
                                else receive(new String(command, StandardCharsets.US_ASCII));
                                return null;
                            case "open":
                                openCount++;
                                return null;
                            case "setParameters":
                                return null;
                            default:
                                throw new AssertionError("Unexpected serial call " + method.getName());
                        }
                    });
        }

        private void receive(String input) {
            switch (input) {
                case "!":
                    held = true;
                    if ("Run".equals(state)) state = "Hold:1";
                    else if ("Idle".equals(state)) state = "Hold:0";
                    realtime.add(input);
                    if (onHold != null) onHold.run();
                    return;
                case "~":
                    realtime.add(input);
                    state = "Idle";
                    return;
                case "\u0018":
                    if (!"Hold:0".equals(lastStatus) && !"Idle".equals(lastStatus))
                        throw new AssertionError("Reset attempted before motion had stopped");
                    resets++;
                    realtime.add(input);
                    queued.clear();
                    pending.clear();
                    state = "Idle";
                    relativeMode = false;
                    if (changePositionOnReset) x += 5;
                    reply("Grbl 1.1f ['$' for help]\r\n");
                    return;
                case "G21\n":
                case "G94\n":
                case "F4000\n":
                    reply("ok\r\n");
                    return;
                case "G90\n":
                    relativeMode = false;
                    reply("ok\r\n");
                    return;
                case "G91\n":
                    relativeMode = !refuseRelativeMode;
                    reply("ok\r\n");
                    return;
                case "$G\n":
                    reply("[GC:G0 G54 G17 G21 " + (relativeMode ? "G91" : "G90") + " G94 M5 M9 T0 F0 S0]\r\nok\r\n");
                    return;
                case "G4 P0.01\n":
                    while (!queued.isEmpty()) move(queued.remove());
                    state = "Idle";
                    if (failToReturn && program.size() > 1) x += 5;
                    syncCount++;
                    reply("ok\r\n");
                    return;
                case "$I\n":
                    firmwareChecks++;
                    reply("[VER:1.1f.20240527:]\r\n[OPT:VMHL,15,512]\r\nok\r\n");
                    return;
                case "$$\n":
                    reply("$13=1\r\n$20=0\r\nok\r\n");
                    return;
                case "?":
                    if (dropFirstStatus) {
                        dropFirstStatus = false;
                        return;
                    }
                    reply(String.format(Locale.US, "<%s|MPos:%.4f,%.4f,%.4f|WCO:0,0,0>\r\n",
                            state, x / reportScale, y / reportScale, z / reportScale));
                    lastStatus = state;
                    if (lateAck) {
                        reply("ok\r\n");
                        lateAck = false;
                    }
                    if ("Hold:1".equals(state)) state = "Hold:0";
                    return;
                default:
                    if (input.startsWith("G91 G21 ")) {
                        if (!relativeMode) throw new AssertionError("Motion was sent before switching to G91");
                        if (!pending.isEmpty()) throw new AssertionError("Command sent before earlier acknowledgment");
                        program.add(input.trim());
                        if (program.size() != errorAt) {
                            if (program.size() <= executeFirst) {
                                state = "Run";
                                move(input.trim());
                            } else queued.add(input.trim());
                        }
                        if (onMotion != null) onMotion.run();
                        reply(program.size() == errorAt ? "error:20\r\n" : "ok\r\n");
                        return;
                    }
                    if (!input.startsWith("$J=G91 G21 ")) throw new AssertionError(input);
                    motions++;
                    if (onMotion != null) onMotion.run();
                    if (ignoreMotion) {
                        reply("ok\r\n");
                        return;
                    }
                    double nx = x, ny = y;
                    for (String word : input.trim().split(" ")) {
                        if (word.startsWith("X")) nx += Double.parseDouble(word.substring(1));
                        if (word.startsWith("Y")) ny += Double.parseDouble(word.substring(1));
                        if (word.startsWith("Z")) {
                            double dz = Double.parseDouble(word.substring(1));
                            if (Math.abs(dz) > PlotJob.MAX_Z_STEP || !input.endsWith(" F30\n"))
                                throw new AssertionError("Unbounded pen move " + input);
                            z += dz;
                            zPositions.add(z);
                        }
                    }
                    if (z > 0.15 && (Math.abs(ny - y) > 0.04 || nx < x - 0.04))
                        throw new AssertionError("Pen-down travel outside horizontal sample");
                    x = nx;
                    y = ny;
                    reply("ok\r\n");
            }
        }

        private void move(String line) {
            boolean relative = line.startsWith("G91 ");
            for (String word : line.split(" ")) {
                if (word.startsWith("X")) x = relative ? x + distance(word) : distance(word);
                if (word.startsWith("Y")) y = relative ? y + distance(word) : distance(word);
                if (word.startsWith("Z")) z = relative ? z + distance(word) : distance(word);
            }
        }

        private double distance(String word) { return Double.parseDouble(word.substring(1)) * motionGain; }

        private void reply(String line) { pending.add(line.getBytes(StandardCharsets.US_ASCII)); }
    }
}
