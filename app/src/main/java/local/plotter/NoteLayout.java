package local.plotter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

final class NoteLayout {
    static final int TEXT_LIMIT = 12000;
    private static final int PAGE_LIMIT = 250;
    // Measured from the 33 font and the exported 145 × 180 mm / 20-row desktop reference.
    private static final double FONT_UNITS_PER_LINE = 525;
    private static final double BASELINE_RATIO = 0.75;

    static final class Result {
        final List<WritingJob> pages;
        final String missing;
        final Settings paper;
        private final GlyphMix glyphs;
        private final Paragraphs paragraphs;

        private Result(List<WritingJob> pages, String missing, Settings paper, GlyphMix glyphs,
                       Paragraphs paragraphs) {
            this.pages = pages;
            this.missing = missing;
            this.paper = paper;
            this.glyphs = glyphs;
            this.paragraphs = paragraphs;
        }

        Result supplement(Map<Integer, GFont.Glyph> font) throws IOException {
            GlyphMix filled = glyphs.fillMissing(font);
            return filled == glyphs ? this : arrange(filled, paper, paragraphs);
        }
    }

    enum FirstLine {
        NONE("无"), LEFT("首行左对齐"), CENTER("首行居中"), RIGHT("首行右对齐");
        final String label;
        FirstLine(String label) { this.label = label; }
    }

    static final class Paragraphs {
        final boolean autoIndent;
        final int indent;
        final FirstLine firstLine;

        Paragraphs(boolean autoIndent, int indent, FirstLine firstLine) {
            if (indent < 0 || indent > 20) throw new IllegalArgumentException("缩进须为 0–20 个字符");
            this.autoIndent = autoIndent;
            this.indent = indent;
            this.firstLine = firstLine;
        }
    }

    static final class GlyphMix {
        final int[] content;
        final GFont.Glyph[] chosen;
        private final Map<Integer, List<Integer>> positions;
        private final Map<Integer, Integer> seen;

        GlyphMix(String text) throws IOException {
            NoteLayout.characters(text);
            content = text.replace("\r\n", "\n").replace('\r', '\n').codePoints().toArray();
            chosen = new GFont.Glyph[content.length];
            positions = new HashMap<>();
            seen = new HashMap<>();
            for (int i = 0; i < content.length; i++) {
                int c = content[i];
                if (!space(c) && c != '\n') positions.computeIfAbsent(c, key -> new ArrayList<>()).add(i);
            }
        }

        private GlyphMix(GlyphMix source, GFont.Glyph[] filled) {
            content = source.content;
            chosen = filled;
            positions = source.positions;
            seen = new HashMap<>(source.seen);
        }

        GlyphMix fillMissing(Map<Integer, GFont.Glyph> font) {
            GFont.Glyph[] filled = chosen.clone();
            boolean changed = false;
            for (Map.Entry<Integer, GFont.Glyph> item : font.entrySet()) {
                List<Integer> slots = positions.get(item.getKey());
                if (slots == null || item.getValue() == null) continue;
                for (int slot : slots) {
                    if (filled[slot] == null) {
                        filled[slot] = item.getValue();
                        changed = true;
                    }
                }
            }
            return changed ? new GlyphMix(this, filled) : this;
        }

        Set<Integer> characters() {
            return positions.keySet();
        }

        void addFont(Map<Integer, GFont.Glyph> font, Random random) {
            for (Map.Entry<Integer, GFont.Glyph> item : font.entrySet()) {
                List<Integer> slots = positions.get(item.getKey());
                if (slots == null) continue;
                int count = seen.merge(item.getKey(), 1, Integer::sum);
                // Reservoir sampling keeps one uniformly chosen glyph per occurrence.
                for (int slot : slots)
                    if (count == 1 || random.nextInt(count) == 0) chosen[slot] = item.getValue();
            }
        }
    }

    static final class Settings {
        final double width, height, left, right, top, bottom, gap, size, rowHeight;
        final int rows;

        Settings(double width, double height, double left, double right, double top, double bottom,
                 int rows, double gap, double size) {
            if (!finiteNonnegative(width, height, left, right, top, bottom, gap, size) ||
                    width <= 0 || height <= 0 ||
                    left + right >= width || top + bottom >= height || rows < 1 || rows > 200 ||
                    gap > width - left - right || size < 1 || size > 300)
                throw new IllegalArgumentException("纸张宽高须大于 0，边距须留出书写区，行数 1–200，字号 1–300%");
            if (width > WritingJob.MAX_COORDINATE_MM || height > WritingJob.MAX_COORDINATE_MM)
                throw new IllegalArgumentException("纸张尺寸超出书写坐标可表示的范围");
            this.width = width;
            this.height = height;
            this.left = left;
            this.right = right;
            this.top = top;
            this.bottom = bottom;
            this.rows = rows;
            this.gap = gap;
            this.size = size;
            rowHeight = (height - top - bottom) / rows;
        }

        static Settings parse(String[] values) {
            try {
                return new Settings(Double.parseDouble(values[0]), Double.parseDouble(values[1]),
                        Double.parseDouble(values[2]), Double.parseDouble(values[3]),
                        Double.parseDouble(values[4]), Double.parseDouble(values[5]),
                        Integer.parseInt(values[6]), Double.parseDouble(values[7]), Double.parseDouble(values[8]));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("请填写有效数值，行数须为整数");
            }
        }

        private static boolean finiteNonnegative(double... values) {
            for (double value : values) if (!Double.isFinite(value) || value < 0) return false;
            return true;
        }
    }

    static Set<Integer> characters(String text) throws IOException {
        if (text.length() > TEXT_LIMIT) throw new IOException("一篇笔记最多输入 12000 个字符");
        Set<Integer> result = new HashSet<>();
        text.codePoints().filter(c -> !space(c) && c != '\n' && c != '\r').forEach(result::add);
        if (result.isEmpty()) throw new IOException("请先输入要书写的文字");
        return result;
    }

    private static boolean space(int character) {
        return Character.isSpaceChar(character) || character == '\t';
    }

    static List<WritingJob> arrange(String text, Settings page, Map<Integer, GFont.Glyph> glyphs) throws IOException {
        GlyphMix mix = new GlyphMix(text);
        mix.addFont(glyphs, new Random(0));
        return arrange(mix, page, new Paragraphs(false, 1, FirstLine.LEFT)).pages;
    }

    static Result arrange(GlyphMix mix, Settings page, Paragraphs format) throws IOException {
        Set<Integer> missing = new LinkedHashSet<>();
        double scale = page.rowHeight * page.size / (100 * FONT_UNITS_PER_LINE);
        double limit = page.width - page.right;
        List<WritingJob> pages = new ArrayList<>();
        List<List<PlotJob.Point>> strokes = new ArrayList<>();
        int row = 0, pointCount = 0;
        double em = page.rowHeight * page.size / 200;
        double indent = format.autoIndent ? format.indent * em : 0;
        boolean firstLine = true, hasLetter = false;
        double cursor = page.left + (format.firstLine == FirstLine.NONE ? indent : 0);
        double firstBlankLeft = Double.POSITIVE_INFINITY, firstBlankRight = 0;
        for (int i = 0; i < mix.content.length; i++) {
            int codepoint = mix.content[i];
            GFont.Glyph glyph = mix.chosen[i];
            boolean newline = codepoint == '\n';
            boolean absent = glyph == null && !newline && !space(codepoint);
            double advance = glyph == null ? em : (glyph.right - glyph.left) * scale;
            if (newline || (hasLetter && cursor + advance > limit + 0.000001)) {
                if (firstLine) alignFirstLine(strokes, page, format.firstLine, firstBlankLeft, firstBlankRight);
                firstLine = false;
                hasLetter = false;
                cursor = page.left + (newline ? indent : 0);
                if (++row == page.rows) {
                    if (pages.size() >= PAGE_LIMIT - 1) throw new IOException("笔记超过 250 页，请分成几篇");
                    pages.add(WritingJob.fromStrokes(strokes));
                    strokes = new ArrayList<>();
                    row = 0;
                }
                if (glyph == null && !absent) continue;
            }
            if (glyph == null) {
                if (absent) {
                    missing.add(codepoint);
                    advance = Math.min(advance, Math.max(0, limit - cursor));
                    if (firstLine) {
                        firstBlankLeft = Math.min(firstBlankLeft, cursor);
                        firstBlankRight = Math.max(firstBlankRight, cursor + advance);
                    }
                    hasLetter = true;
                } else if (format.autoIndent && !hasLetter) continue;
                cursor += advance + page.gap;
                continue;
            }
            if (cursor + advance > limit + 0.000001 ||
                    (glyph.bottom - glyph.top) * scale > page.height - page.top - page.bottom)
                throw new IOException("当前字号下，字形超出可写范围，请减小字号或调整边距");
            double baseline = page.top + (row + BASELINE_RATIO) * page.rowHeight;
            baseline = Math.max(page.top - glyph.top * scale,
                    Math.min(baseline, page.height - page.bottom - glyph.bottom * scale));
            for (List<PlotJob.Point> path : glyph.strokes) {
                pointCount += path.size();
                if (pointCount > 350000) throw new IOException("笔画过多，请把长笔记分成几篇");
                List<PlotJob.Point> stroke = new ArrayList<>(path.size());
                for (PlotJob.Point point : path) {
                    double x = cursor + (point.x - glyph.left) * scale;
                    double y = baseline + point.y * scale;
                    stroke.add(new PlotJob.Point(round(x), round(y)));
                }
                strokes.add(stroke);
            }
            hasLetter = true;
            cursor += advance + page.gap;
        }
        if (firstLine) alignFirstLine(strokes, page, format.firstLine, firstBlankLeft, firstBlankRight);
        if (hasLetter || !strokes.isEmpty() || pages.isEmpty() || row != 0)
            pages.add(WritingJob.fromStrokes(strokes));
        StringBuilder letters = new StringBuilder();
        for (int codepoint : missing) letters.appendCodePoint(codepoint);
        return new Result(pages, letters.toString(), page, mix, format);
    }

    private static void alignFirstLine(List<List<PlotJob.Point>> strokes, Settings page, FirstLine alignment,
                                       double left, double right) {
        if (alignment != FirstLine.CENTER && alignment != FirstLine.RIGHT) return;
        if (strokes.isEmpty()) return;
        for (List<PlotJob.Point> stroke : strokes)
            for (PlotJob.Point point : stroke) {
                left = Math.min(left, point.x);
                right = Math.max(right, point.x);
            }
        double shift = alignment == FirstLine.RIGHT ? page.width - page.right - right :
                (page.left + page.width - page.right - left - right) / 2;
        for (List<PlotJob.Point> stroke : strokes)
            for (int i = 0; i < stroke.size(); i++) {
                PlotJob.Point point = stroke.get(i);
                stroke.set(i, new PlotJob.Point(round(point.x + shift), point.y));
            }
    }

    private static double round(double mm) {
        return Math.round(mm * 1000) / 1000d;
    }
}
