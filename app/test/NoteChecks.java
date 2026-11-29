package local.plotter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

final class NoteChecks {
    public static void main(String[] args) throws Exception {
        Path folder = Paths.get(args[0]);
        List<String> fonts = Files.readAllLines(folder.resolve("fonts-index.txt"), StandardCharsets.UTF_8);
        if (fonts.size() != 80) throw new AssertionError("Expected 80 original fonts");
        for (int i = 0; i < fonts.size(); i++) {
            if (!Files.isRegularFile(font(folder, i))) throw new AssertionError("Missing " + fonts.get(i));
        }

        String text = "写字测试";
        Map<Integer, GFont.Glyph> glyphs;
        try (InputStream input = Files.newInputStream(font(folder, fonts.indexOf("33_kvenjoy_66")))) {
            glyphs = GFont.read(input, NoteLayout.characters(text));
        }
        WritingJob expected;
        try (InputStream source = Files.newInputStream(Paths.get(args[1]))) {
            expected = WritingJob.read(source);
        }
        NoteLayout.Settings defaults = new NoteLayout.Settings(145, 180, 0, 0, 0, 0, 20, 0, 100);
        List<WritingJob> pages = NoteLayout.arrange(text, defaults, glyphs);
        if (pages.size() != 1) throw new AssertionError("Original sample did not fit one page");
        comparePaths(pages.get(0), expected);
        checkMixedFonts(folder, fonts, glyphs);
        checkParagraphs(defaults, glyphs);
        checkTextImport();
        checkPaperViewport();

        NoteLayout.Settings narrow = new NoteLayout.Settings(15, 12, 2, 2, 1, 2, 1, 1, 100);
        pages = NoteLayout.arrange(text, narrow, glyphs);
        if (pages.size() != 2) throw new AssertionError("Expected wrap and a second page");
        if (pages.get(0).strokes.size() != 8 || pages.get(1).strokes.size() != 12)
            throw new AssertionError("Wrapped at the wrong glyph");
        for (WritingJob page : pages) {
            if (Math.abs(page.strokes.stream().flatMap(List::stream).mapToDouble(point -> point.x).min().getAsDouble() - 2) > 0.001)
                throw new AssertionError("Left margin was lost on new page");
            if (page.width > 13 || page.height > 10) throw new AssertionError("Ink escaped printable area");
        }
        pages = NoteLayout.arrange("写\n\n字", narrow, glyphs);
        if (pages.size() != 3 || pages.get(1) != null) throw new AssertionError("Blank page was lost");
        checkMissingGlyphs(defaults, narrow, glyphs);
        checkFontSupplement(folder, fonts, defaults, narrow, glyphs);
        NoteLayout.Settings larger = NoteLayout.Settings.parse(new String[]{"297", "420", "215", "10", "210",
                "10", "22", "0", "100"});
        WritingJob largePage = NoteLayout.arrange("写字", larger, glyphs).get(0);
        if (largePage.width <= 200 || largePage.width > 287 || largePage.height <= 200 || largePage.height > 410)
            throw new AssertionError("A3 paper did not render within the requested margins");
        System.out.println("A3 paper settings and coordinates past 200 mm passed.");

        int legacy = -1;
        for (int i = 0; i < fonts.size(); i++) {
            if (fonts.get(i).startsWith("方正兰亭超细黑体")) legacy = i;
        }
        try (InputStream input = Files.newInputStream(font(folder, legacy))) {
            int character = 32768;
            if (!GFont.read(input, Collections.singleton(character)).containsKey(character))
                throw new AssertionError("Legacy font could not be read");
        }
        System.out.println("All font assets present; desktop sample matches every XY point; margins, wrapping, blank page, missing glyph and GFont v3 passed.");
    }

    private static void checkPaperViewport() {
        PaperViewport page = new PaperViewport();
        page.resize(390, 508, 145, 180, 16);
        if (page.left() < 15.99f || page.top() < 15.99f || page.scale() * 180 <= page.scale() * 145)
            throw new AssertionError("A portrait page did not fit the viewport");
        float x = 219, y = 277;
        float paperX = (x - page.left()) / page.scale();
        float paperY = (y - page.top()) / page.scale();
        page.zoomBy(2, x, y);
        if (Math.abs(paperX - (x - page.left()) / page.scale()) > 0.001 ||
                Math.abs(paperY - (y - page.top()) / page.scale()) > 0.001)
            throw new AssertionError("Pinch zoom lost its anchor point");
        page.pan(10000, 10000);
        if (Math.abs(page.left() - 16) > 0.001 || Math.abs(page.top() - 16) > 0.001)
            throw new AssertionError("Top-left paper edge could not be reached");
        page.pan(-20000, -20000);
        if (Math.abs(page.left() + page.scale() * 145 - 374) > 0.001 ||
                Math.abs(page.top() + page.scale() * 180 - 492) > 0.001)
            throw new AssertionError("Bottom-right paper edge could not be reached");
        page.zoomBy(100, x, y);
        if (page.zoom() != PaperViewport.MAX_ZOOM) throw new AssertionError("Zoom limit was not applied");
        page.resize(732, 354, 145, 180, 16);
        page.reset();
        if (page.zoom() != 1 || page.left() < 16 || Math.abs(page.top() - 16) > 0.001)
            throw new AssertionError("Fit-to-screen did not work after rotation");
        System.out.println("Portrait preview, pinch anchor, pan limits and fit-to-screen passed.");
    }

    private static void checkMixedFonts(Path folder, List<String> fonts, Map<Integer, GFont.Glyph> primary)
            throws IOException {
        Map<Integer, GFont.Glyph> secondary;
        try (InputStream in = Files.newInputStream(font(folder, fonts.indexOf("Apollo_kvenjoy_Zl")))) {
            secondary = new HashMap<>(GFont.read(in, NoteLayout.characters("写字")));
        }
        GFont.Glyph alternate = secondary.get((int) '写');
        if (alternate == null) throw new AssertionError("Second font did not have the test letter");
        secondary.remove((int) '字');
        String content = String.join("", Collections.nCopies(64, "写")) + "字";
        NoteLayout.GlyphMix first = new NoteLayout.GlyphMix(content);
        NoteLayout.GlyphMix second = new NoteLayout.GlyphMix(content);
        first.addFont(primary, new Random(0));
        first.addFont(secondary, new Random(3));
        second.addFont(primary, new Random(0));
        second.addFont(secondary, new Random(5));
        if (!Arrays.asList(first.chosen).contains(alternate) ||
                !Arrays.asList(first.chosen).subList(0, 64).contains(primary.get((int) '写')) ||
                first.chosen[64] != primary.get((int) '字') || Arrays.equals(first.chosen, second.chosen)) {
            throw new AssertionError("Mixed fonts did not randomize available glyphs or fall back for a missing glyph");
        }
        System.out.println("Mixed fonts, refreshed glyph selection and missing-glyph fallback passed.");
    }

    private static void checkParagraphs(NoteLayout.Settings paper, Map<Integer, GFont.Glyph> glyphs) throws IOException {
        NoteLayout.GlyphMix mix = new NoteLayout.GlyphMix("写\n字");
        mix.addFont(glyphs, new Random(1));
        for (NoteLayout.FirstLine firstLine : NoteLayout.FirstLine.values()) {
            NoteFormat options = new NoteFormat(true, 2, firstLine, "UTF-8");
            NoteFormat restored = NoteFormat.decode(options.encode());
            if (!options.encode().equals(restored.encode()))
                throw new AssertionError("Template text settings did not round-trip");
            WritingJob job = NoteLayout.arrange(mix, paper, restored.paragraphs).pages.get(0);
            double firstLeft = job.strokes.subList(0, 5).stream().flatMap(List::stream)
                    .mapToDouble(point -> point.x).min().getAsDouble();
            double firstRight = job.strokes.subList(0, 5).stream().flatMap(List::stream)
                    .mapToDouble(point -> point.x).max().getAsDouble();
            double secondLeft = job.strokes.subList(5, 8).stream().flatMap(List::stream)
                    .mapToDouble(point -> point.x).min().getAsDouble();
            double targetLeft = firstLine == NoteLayout.FirstLine.NONE ? 9 : 0;
            boolean aligned;
            switch (firstLine) {
                case CENTER: aligned = Math.abs((firstRight + firstLeft) / 2 - 72.5) < 0.001; break;
                case RIGHT: aligned = firstRight == 145; break;
                default: aligned = firstLeft == targetLeft; break;
            }
            if (!aligned || secondLeft != 9) throw new AssertionError("Incorrect alignment or paragraph indent");
        }
    }

    private static void checkMissingGlyphs(NoteLayout.Settings paper, NoteLayout.Settings narrow,
                                           Map<Integer, GFont.Glyph> glyphs) throws IOException {
        NoteLayout.Paragraphs normal = new NoteLayout.Paragraphs(false, 1, NoteLayout.FirstLine.LEFT);
        NoteLayout.GlyphMix mixed = new NoteLayout.GlyphMix("写缺缺字");
        mixed.addFont(glyphs, new Random(0));
        NoteLayout.Result result = NoteLayout.arrange(mixed, paper, normal);
        WritingJob writable = result.pages.get(0);
        double startOfSecond = writable.strokes.subList(5, 8).stream().flatMap(List::stream)
                .mapToDouble(point -> point.x).min().getAsDouble();
        if (!"缺".equals(result.missing) || writable.strokes.size() != 8 ||
                Math.abs(startOfSecond - 13.036) > 0.001) {
            throw new AssertionError("Missing letters did not leave a blank of two characters");
        }

        NoteLayout.GlyphMix wrapped = new NoteLayout.GlyphMix("写写缺字");
        wrapped.addFont(glyphs, new Random(0));
        result = NoteLayout.arrange(wrapped, narrow, normal);
        double nextLeft = result.pages.get(1).strokes.stream().flatMap(List::stream)
                .mapToDouble(point -> point.x).min().getAsDouble();
        if (result.pages.size() != 2 || !"缺".equals(result.missing) || nextLeft != 7.5)
            throw new AssertionError("Missing glyph was lost during wrapping");

        NoteLayout.GlyphMix blankPage = new NoteLayout.GlyphMix("写\n缺𠀀缺");
        blankPage.addFont(glyphs, new Random(0));
        result = NoteLayout.arrange(blankPage, narrow, normal);
        if (result.pages.size() != 3 || result.pages.get(0) == null ||
                result.pages.get(1) != null || result.pages.get(2) != null || !"缺𠀀".equals(result.missing))
            throw new AssertionError("Pages with only missing glyphs should be preserved without machine moves");
        System.out.println("Missing glyph notice, reserved gaps, wrapping and blank-only pages passed.");
    }

    private static void checkFontSupplement(Path folder, List<String> names, NoteLayout.Settings paper,
                                            NoteLayout.Settings narrow, Map<Integer, GFont.Glyph> main) throws IOException {
        String symbols = "²φ₂Ⅱ→";
        FontCoverage coverage;
        try (InputStream index = Files.newInputStream(folder.resolve(FontCoverage.ASSET))) {
            coverage = FontCoverage.read(index, names.size());
        }
        int bears = names.indexOf("熊仔字体1_xiongzai_熊仔科技");
        int tiny = names.indexOf("奎享手写体2_kvenjoy_奎享科技");
        int standard = names.indexOf("33_kvenjoy_66");
        int corrected = 0;
        for (int i = 0; i < names.size(); i++) if (coverage.metrics(i).scale != 1) corrected++;
        if (corrected != 12 || coverage.metrics(standard).scale != 1 || coverage.metrics(standard).shiftY != 0 ||
                Math.abs(coverage.metrics(bears).scale - 4.945) > 0.01 || coverage.metrics(tiny).scale < 100) {
            throw new AssertionError("Unexpected size calibration for the original font pack");
        }
        int flower = names.indexOf("花如稻_kvenjoy_无名英雄");
        try (InputStream input = Files.newInputStream(font(folder, flower))) {
            Map<Integer, GFont.Glyph> cleaned = GFont.read(input, NoteLayout.characters(".安车"), coverage.metrics(flower));
            GFont.Glyph dot = cleaned.get((int) '.');
            if (cleaned.size() != 3 || dot.strokes.size() != 1 || dot.bottom - dot.top > 60 ||
                    cleaned.get((int) '车').bottom - cleaned.get((int) '车').top > 650)
                throw new AssertionError("Detached strokes remained in calibrated Flower glyphs");
        }
        List<FontCoverage.Match> matches = coverage.recommend(symbols + "𠀀");
        if (matches.isEmpty() || matches.get(0).fontIndex != bears || matches.get(0).count != 5 ||
                !matches.get(0).characters.equals(symbols) || !coverage.recommend("𠀀").isEmpty()) {
            throw new AssertionError("Coverage failed to prioritize the font that fills every available gap");
        }
        Map<Integer, GFont.Glyph> supplemental;
        try (InputStream input = Files.newInputStream(font(folder, bears))) {
            supplemental = GFont.read(input, NoteLayout.characters("写字" + symbols), coverage.metrics(bears));
        }
        GFont.Glyph han = supplemental.get((int) '字'), raised = supplemental.get((int) '²');
        GFont.Glyph lowered = supplemental.get((int) '₂');
        if (han.bottom - han.top < 350 || raised.bottom - raised.top > (han.bottom - han.top) / 2 ||
                raised.bottom >= lowered.top) throw new AssertionError("Calibration lost the subscript and superscript proportions");
        for (NoteLayout.FirstLine alignment : new NoteLayout.FirstLine[]{NoteLayout.FirstLine.CENTER,
                NoteLayout.FirstLine.RIGHT}) {
            NoteLayout.GlyphMix mix = new NoteLayout.GlyphMix("²写φ字Ⅱ\n→𠀀Ⅱ₂\n写字");
            mix.addFont(main, new Random(0));
            NoteLayout.Paragraphs paragraphs = new NoteLayout.Paragraphs(false, 1, alignment);
            NoteLayout.Result base = NoteLayout.arrange(mix, paper, paragraphs);
            NoteLayout.Result partial = base.supplement(Collections.singletonMap((int) '²', supplemental.get((int) '²')));
            NoteLayout.Result filled = partial.supplement(supplemental);
            if (!"𠀀".equals(filled.missing) || !base.missing.contains("²") || partial.missing.contains("²")) {
                throw new AssertionError("Supplementing one font must retain the original and later fill remaining gaps");
            }
            NoteLayout.GlyphMix expectedMix = mix.fillMissing(supplemental);
            for (int i = 0; i < mix.content.length; i++) {
                GFont.Glyph expected = mix.chosen[i] != null ? mix.chosen[i] : supplemental.get(mix.content[i]);
                if (expectedMix.chosen[i] != expected) throw new AssertionError("A primary glyph changed");
            }
            NoteLayout.Result expected = NoteLayout.arrange(expectedMix, paper, paragraphs);
            if (filled.pages.size() != expected.pages.size()) throw new AssertionError("Supplement did not reflow normally");
            for (int i = 0; i < filled.pages.size(); i++) comparePaths(filled.pages.get(i), expected.pages.get(i));
            if (filled.supplement(supplemental) != filled) throw new AssertionError("Supplement applied twice");
        }

        NoteLayout.GlyphMix mix = new NoteLayout.GlyphMix("写\nφ\n字");
        mix.addFont(main, new Random(0));
        NoteLayout.Result base = NoteLayout.arrange(mix, narrow, NoteFormat.DEFAULT.paragraphs);
        NoteLayout.Result filled = base.supplement(supplemental);
        if (base.pages.get(1) != null || filled.pages.get(1) == null || !filled.missing.isEmpty())
            throw new AssertionError("A page of missing characters should become writable after supplementing");

        GFont.Glyph wide = new GFont.Glyph();
        wide.left = 0;
        wide.right = 400;
        wide.top = -200;
        wide.bottom = 0;
        wide.strokes.add(Arrays.asList(new PlotJob.Point(0, -200), new PlotJob.Point(400, 0)));
        NoteLayout.Settings oneRow = new NoteLayout.Settings(9, 9, 0, 0, 0, 0, 1, 0, 100);
        NoteLayout.GlyphMix crowded = new NoteLayout.GlyphMix("写缺字");
        crowded.addFont(main, new Random(0));
        base = NoteLayout.arrange(crowded, oneRow, NoteFormat.DEFAULT.paragraphs);
        filled = base.supplement(Collections.singletonMap((int) '缺', wide));
        if (base.pages.size() != 2 || filled.pages.size() != 3 || Math.abs(filled.pages.get(1).width - 6.857) > 0.001)
            throw new AssertionError("A wide supplementary glyph should reflow without shrinking");
        System.out.println("Font calibration, recommendation, missing-only selection and full-size reflow passed.");
    }

    private static void checkTextImport() throws IOException {
        String text = "写字测试\r\n下一段";
        for (String name : NoteFormat.ENCODINGS) {
            byte[] encoded = text.getBytes(Charset.forName(name));
            if (!text.equals(NoteFormat.readText(new ByteArrayInputStream(encoded), name)))
                throw new AssertionError("Failed to import text encoded as " + name);
        }
        byte[] withBom = ("\uFEFF" + text).getBytes(StandardCharsets.UTF_8);
        if (!text.equals(NoteFormat.readText(new ByteArrayInputStream(withBom), "UTF-8")))
            throw new AssertionError("UTF-8 BOM leaked into the document");
        try {
            NoteFormat.readText(new ByteArrayInputStream(new byte[]{(byte) 0xff}), "UTF-8");
            throw new AssertionError("Invalid input encoding was silently accepted");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("编码")) throw expected;
        }
        System.out.println("Paragraph indentation, first-line alignment, settings round-trip and text import passed.");
    }

    private static Path font(Path folder, int index) {
        return folder.resolve(String.format(Locale.ROOT, "font-%03d.gfont", index));
    }

    private static void comparePaths(WritingJob actual, WritingJob expected) {
        if (actual.moves.size() != expected.moves.size() || actual.strokes.size() != expected.strokes.size())
            throw new AssertionError("Desktop sample pen command or stroke count mismatch");
        for (int i = 0; i < actual.moves.size(); i++) {
            WritingJob.Move a = actual.moves.get(i), b = expected.moves.get(i);
            if (a.code != b.code || a.penMove() != b.penMove() ||
                    (a.penMove() ? a.z != b.z : Math.abs(a.x - b.x) > 0.001001 || Math.abs(a.y - b.y) > 0.001001)) {
                throw new AssertionError("Desktop reference differs at move " + i + " (" + a.x + "," + a.y +
                        " vs " + b.x + "," + b.y + ")");
            }
        }
    }
}
