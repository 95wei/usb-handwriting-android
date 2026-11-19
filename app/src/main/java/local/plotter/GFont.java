package local.plotter;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class GFont {
    static final class Glyph {
        final List<List<PlotJob.Point>> strokes = new ArrayList<>();
        double left = Double.POSITIVE_INFINITY, right = Double.NEGATIVE_INFINITY;
        double top = Double.POSITIVE_INFINITY, bottom = Double.NEGATIVE_INFINITY;
    }

    static Map<Integer, Glyph> read(InputStream source, Set<Integer> needed) throws IOException {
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

        Map<Integer, Glyph> found = new HashMap<>();
        try (ZipInputStream entries = new ZipInputStream(input)) {
            DataInputStream glyphData = new DataInputStream(entries);
            ZipEntry entry = entries.getNextEntry();
            if (entry == null) throw invalid();
            for (; entry != null; entry = entries.getNextEntry()) {
                String name = entry.getName();
                if (name.matches("[0-9]{1,5}")) {
                    int codepoint = Integer.parseInt(name);
                    if (needed.contains(codepoint) && !found.containsKey(codepoint)) {
                        Glyph glyph = readGlyph(glyphData, codepoint);
                        if (glyph != null) found.put(codepoint, glyph);
                        if (found.size() == needed.size()) break;
                    }
                }
            }
        }
        return found;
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

    private static Glyph readGlyph(DataInputStream input, int codepoint) throws IOException {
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
        return result;
    }

    private static IOException invalid() {
        return new IOException("奎享字库的字形数据不完整");
    }
}
