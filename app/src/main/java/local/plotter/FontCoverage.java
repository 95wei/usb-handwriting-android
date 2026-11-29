package local.plotter;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

final class FontCoverage {
    static final String ASSET = "font-coverage.bin";
    private static final int BITMAP_LIMIT = (Character.MAX_VALUE + 1) / 8;

    static final class Match {
        final int fontIndex, count;
        final String characters;

        Match(int fontIndex, int count, String characters) {
            this.fontIndex = fontIndex;
            this.count = count;
            this.characters = characters;
        }
    }

    private final List<BitSet> fonts;
    private final List<GFont.Metrics> sizes;

    private FontCoverage(List<BitSet> fonts, List<GFont.Metrics> sizes) {
        this.fonts = fonts;
        this.sizes = sizes;
    }

    static FontCoverage read(InputStream source, int count) throws IOException {
        DataInputStream input = new DataInputStream(source);
        if (input.readUnsignedShort() != count) throw invalid();
        List<BitSet> fonts = new ArrayList<>(count);
        List<GFont.Metrics> sizes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            double scale = input.readDouble(), shiftY = input.readDouble();
            if (!Double.isFinite(scale) || scale <= 0 || !Double.isFinite(shiftY)) throw invalid();
            sizes.add(new GFont.Metrics(scale, shiftY, input.readBoolean()));
            int size = input.readUnsignedShort();
            if (size > BITMAP_LIMIT) throw invalid();
            byte[] bitmap = new byte[size];
            input.readFully(bitmap);
            fonts.add(BitSet.valueOf(bitmap));
        }
        if (input.read() != -1) throw invalid();
        return new FontCoverage(fonts, sizes);
    }

    GFont.Metrics metrics(int index) { return sizes.get(index); }

    List<Match> recommend(String missing) {
        int[] characters = missing.codePoints().distinct().toArray();
        List<Match> matches = new ArrayList<>();
        for (int i = 0; i < fonts.size(); i++) {
            BitSet font = fonts.get(i);
            StringBuilder supported = new StringBuilder();
            int count = 0;
            for (int codepoint : characters) {
                if (font.get(codepoint)) {
                    supported.appendCodePoint(codepoint);
                    count++;
                }
            }
            if (count > 0) matches.add(new Match(i, count, supported.toString()));
        }
        matches.sort(Comparator.comparingInt((Match match) -> match.count).reversed()
                .thenComparingInt(match -> match.fontIndex));
        return matches;
    }

    static String fontAsset(int index) {
        return String.format(Locale.ROOT, "font-%03d.gfont", index);
    }

    private static IOException invalid() { return new IOException("字库覆盖索引不完整"); }
}
