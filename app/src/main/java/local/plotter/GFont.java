package local.plotter;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class GFont {
    static final class Metrics {
        static final Metrics ORIGINAL = new Metrics(1, 0, false);
        final double scale, shiftY;
        final boolean trimDetachedStrokes;

        Metrics(double scale, double shiftY, boolean trimDetachedStrokes) {
            this.scale = scale;
            this.shiftY = shiftY;
            this.trimDetachedStrokes = trimDetachedStrokes;
        }
    }

    static final class Glyph {
        final List<List<PlotJob.Point>> strokes = new ArrayList<>();
        double left = Double.POSITIVE_INFINITY, right = Double.NEGATIVE_INFINITY;
        double top = Double.POSITIVE_INFINITY, bottom = Double.NEGATIVE_INFINITY;
    }

    static Map<Integer, Glyph> read(InputStream source, Set<Integer> needed) throws IOException {
        return read(source, needed, Metrics.ORIGINAL);
    }

    static Map<Integer, Glyph> read(InputStream source, Set<Integer> needed, Metrics metrics) throws IOException {
        Map<Integer, Glyph> found = new HashMap<>();
        try (ZipInputStream entries = archive(source)) {
            DataInputStream glyphData = new DataInputStream(entries);
            ZipEntry entry = entries.getNextEntry();
            if (entry == null) throw invalid();
            for (; entry != null; entry = entries.getNextEntry()) {
                int codepoint = codepoint(entry);
                if (needed.contains(codepoint) && !found.containsKey(codepoint)) {
                    Glyph glyph = readGlyph(glyphData, codepoint, metrics);
                    if (glyph != null) found.put(codepoint, glyph);
                    if (found.size() == needed.size()) break;
                }
            }
        }
        return found;
    }

    static BitSet coverage(InputStream source, Metrics metrics, Set<Integer> samples,
                           Map<Integer, Glyph> measurements) throws IOException {
        BitSet covered = new BitSet();
        try (ZipInputStream entries = archive(source)) {
            DataInputStream glyphData = new DataInputStream(entries);
            ZipEntry entry = entries.getNextEntry();
            if (entry == null) throw invalid();
            for (; entry != null; entry = entries.getNextEntry()) {
                int codepoint = codepoint(entry);
                if (codepoint < 0 || covered.get(codepoint)) continue;
                try {
                    Glyph glyph = readGlyph(glyphData, codepoint, metrics);
                    if (glyph != null) {
                        covered.set(codepoint);
                        if (samples.contains(codepoint)) measurements.put(codepoint, glyph);
                    }
                } catch (IOException unusableGlyph) {
                    // A damaged glyph is not available for recommendations.
                }
            }
        }
        return covered;
    }

    private static int codepoint(ZipEntry entry) {
        String name = entry.getName();
        if (name.isEmpty() || name.length() > 5) return -1;
        int value = 0;
        for (int i = 0; i < name.length(); i++) {
            int digit = name.charAt(i) - '0';
            if (digit < 0 || digit > 9) return -1;
            value = value * 10 + digit;
        }
        return value <= Character.MAX_VALUE ? value : -1;
    }

    private static ZipInputStream archive(InputStream source) throws IOException {
        DataInputStream input = new DataInputStream(new BufferedInputStream(source));
        int version = input.readInt();
        if (version == 5) {
            int header = input.readInt();
            if (header < 0 || header > 1_000_000) throw invalid();
            if (input.skipBytes(header) != header) throw invalid();
        } else if (version != 3) {
            throw new IOException("暂不支持该奎享字库版本");
        }
        skipToArchive(input);
        return new ZipInputStream(input);
    }

    private static void skipToArchive(DataInputStream input) throws IOException {
        // Both versions can contain inline glyphs before the complete ZIP library.
        for (int i = 0; i < 1_000_000; i++) {
            input.mark(4);
            int signature = input.readInt();
            input.reset();
            if (signature == 0x504b0304) return;
            input.readByte();
        }
        throw invalid();
    }

    private static Glyph readGlyph(DataInputStream input, int codepoint, Metrics metrics) throws IOException {
        if (input.readUnsignedShort() != codepoint) throw invalid();
        int coordinates = input.readInt();
        if (coordinates == 0) return null;
        if (coordinates <= 0 || coordinates % 2 != 0 || coordinates > 8192) throw invalid();
        int count = coordinates / 2;
        PlotJob.Point[] points = new PlotJob.Point[count];
        Glyph result = new Glyph();
        for (int i = 0; i < count; i++) {
            double x = input.readFloat(), y = input.readFloat();
            if (!Double.isFinite(x) || !Double.isFinite(y) || Math.abs(x) > 10000 || Math.abs(y) > 10000)
                throw invalid();
            x *= metrics.scale;
            y = y * metrics.scale + metrics.shiftY;
            result.left = Math.min(result.left, x);
            result.right = Math.max(result.right, x);
            result.top = Math.min(result.top, y);
            result.bottom = Math.max(result.bottom, y);
            points[i] = new PlotJob.Point(x, y);
        }
        if (input.readInt() != count) throw invalid();
        List<PlotJob.Point> stroke = null;
        for (PlotJob.Point point : points) {
            int flag = input.readUnsignedByte();
            if (flag == 0) {
                stroke = new ArrayList<>();
                result.strokes.add(stroke);
            } else if (flag != 1 || stroke == null) {
                throw invalid();
            }
            stroke.add(point);
        }
        if (metrics.trimDetachedStrokes && result.strokes.removeIf(path -> detached(path, metrics))) {
            if (result.strokes.isEmpty()) return null;
            result.left = result.top = Double.POSITIVE_INFINITY;
            result.right = result.bottom = Double.NEGATIVE_INFINITY;
            for (List<PlotJob.Point> path : result.strokes) {
                for (PlotJob.Point point : path) {
                    result.left = Math.min(result.left, point.x);
                    result.right = Math.max(result.right, point.x);
                    result.top = Math.min(result.top, point.y);
                    result.bottom = Math.max(result.bottom, point.y);
                }
            }
        }
        return result;
    }

    // In 花如稻, some glyphs include a tiny detached stroke far to the lower left of the writing area.
    private static boolean detached(List<PlotJob.Point> stroke, Metrics metrics) {
        if (stroke.size() > 8) return false;
        PlotJob.Point first = stroke.get(0);
        for (PlotJob.Point point : stroke) {
            if (point.x >= -250 * metrics.scale || point.y <= 300 * metrics.scale + metrics.shiftY ||
                    Math.max(Math.abs(point.x - first.x), Math.abs(point.y - first.y)) > 16 * metrics.scale)
                return false;
        }
        return true;
    }

    private static IOException invalid() {
        return new IOException("奎享字库的字形数据不完整");
    }
}
