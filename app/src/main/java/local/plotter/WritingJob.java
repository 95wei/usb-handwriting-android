package local.plotter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class WritingJob {
    // The serial writer stores coordinates as signed integers in thousandths of a millimetre.
    static final double MAX_COORDINATE_MM = Integer.MAX_VALUE / 1000d;
    private static final String NUMBER = "(-?\\d{1,3}(?:\\.\\d{1,3})?)";
    private static final Pattern XY = Pattern.compile("G([01])X" + NUMBER + "Y" + NUMBER + "F4000");
    private static final String UP = "G1G90Z0.0F10000";
    private static final String DOWN = "G1G90Z4.0F10000";
    private static final String RETURN = "G90G0X0Y0";
    private static final int MAX_LINES = 12000;

    static final class Move {
        final int line, code;
        final double x, y, z;

        Move(int line, int code, double x, double y, double z) {
            this.line = line;
            this.code = code;
            this.x = x;
            this.y = y;
            this.z = z;
        }

        boolean penMove() {
            return !Double.isNaN(z);
        }

    }

    final List<Move> moves;
    final List<List<PlotJob.Point>> strokes;
    final double width, height;

    private WritingJob(List<Move> moves, List<List<PlotJob.Point>> strokes, double width, double height) {
        this.moves = Collections.unmodifiableList(moves);
        this.strokes = Collections.unmodifiableList(strokes);
        this.width = width;
        this.height = height;
    }

    static WritingJob fromStrokes(List<List<PlotJob.Point>> strokes) {
        if (strokes.isEmpty()) return null;
        List<Move> moves = new ArrayList<>();
        moves.add(new Move(1, 1, 0, 0, 0));
        moves.add(new Move(2, 1, 0, 0, 0));
        double width = 0, height = 0;
        for (List<PlotJob.Point> stroke : strokes) {
            for (int i = 0; i < stroke.size(); i++) {
                PlotJob.Point point = stroke.get(i);
                width = Math.max(width, point.x);
                height = Math.max(height, point.y);
                moves.add(new Move(moves.size() + 1, i == 0 ? 0 : 1, point.x, -point.y, Double.NaN));
                if (i == 0) moves.add(new Move(moves.size() + 1, 1, 0, 0, PlotJob.MAX_PEN_DEPTH));
            }
            moves.add(new Move(moves.size() + 1, 1, 0, 0, 0));
        }
        moves.add(new Move(moves.size() + 1, 0, 0, 0, Double.NaN));
        return new WritingJob(moves, strokes, width, height);
    }

    long estimateSeconds() {
        double x = 0, y = 0, z = 0, seconds = 0;
        for (Move move : moves) {
            if (move.penMove()) {
                seconds += Math.abs(move.z - z) * 60 / 10000;
                z = move.z;
            } else {
                seconds += Math.hypot(move.x - x, move.y - y) * 60 / 4000;
                x = move.x;
                y = move.y;
            }
        }
        return Math.max(1, Math.round(seconds));
    }

    static WritingJob read(InputStream source) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(source, StandardCharsets.US_ASCII));
        String[] preamble = {"G21", "G90", "F4000", UP, UP};
        List<Move> moves = new ArrayList<>();
        List<List<PlotJob.Point>> strokes = new ArrayList<>();
        List<PlotJob.Point> stroke = null;
        int lineNumber = 0, header = 0;
        boolean down = false, returned = false;
        double width = 0, height = 0;
        for (String raw; (raw = reader.readLine()) != null;) {
            lineNumber++;
            if (lineNumber > MAX_LINES || raw.length() > 80) throw invalid(lineNumber);
            String line = raw.replace(" ", "").replace("\t", "");
            if (line.isEmpty()) continue;
            if (returned) throw invalid(lineNumber);
            if (header < preamble.length) {
                if (!preamble[header].equals(line)) throw invalid(lineNumber);
                if (++header > 3) moves.add(new Move(lineNumber, 1, 0, 0, 0));
                continue;
            }
            Matcher xy = XY.matcher(line);
            if (xy.matches()) {
                int code = Integer.parseInt(xy.group(1));
                if (code == 0 ? stroke != null : !down) throw invalid(lineNumber);
                double x = Double.parseDouble(xy.group(2)), y = Double.parseDouble(xy.group(3));
                if (x < 0 || x > PlotJob.MACHINE_TRAVEL || y > 0 || y < -PlotJob.MACHINE_TRAVEL)
                    throw new IOException("第 " + lineNumber + " 行超出样板支持的右下 200 × 200 mm 范围");
                width = Math.max(width, x);
                height = Math.max(height, -y);
                if (code == 0) stroke = new ArrayList<>();
                stroke.add(new PlotJob.Point(x, -y));
                moves.add(new Move(lineNumber, code, x, y, Double.NaN));
            } else if (DOWN.equals(line) && stroke != null && !down) {
                down = true;
                moves.add(new Move(lineNumber, 1, 0, 0, PlotJob.MAX_PEN_DEPTH));
            } else if (UP.equals(line) && down && stroke.size() >= 2) {
                down = false;
                strokes.add(Collections.unmodifiableList(stroke));
                stroke = null;
                moves.add(new Move(lineNumber, 1, 0, 0, 0));
            } else if (RETURN.equals(line) && stroke == null && !strokes.isEmpty()) {
                returned = true;
                moves.add(new Move(lineNumber, 0, 0, 0, Double.NaN));
            } else {
                throw invalid(lineNumber);
            }
        }
        if (!returned) throw new IOException("写字文件不完整，缺少抬笔或返回原点");
        return new WritingJob(moves, strokes, width, height);
    }

    private static IOException invalid(int lineNumber) {
        return new IOException("第 " + lineNumber + " 行不符合本版支持的奎享写字格式");
    }
}
