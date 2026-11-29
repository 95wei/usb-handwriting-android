package local.plotter;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class BuildFontCoverage {
    private static final String HAN_SAMPLE = "写字测试铸铁轮毂砂芯中国化学机械工具材料制造平原信息纸张书写高低质量直径"
            + "春夏秋冬前后左右上下今天明日清水颜色大小多少人民天地改革发展标准技术数据汉字阅读空间设计控制系统语言文章课本内容问题答案相同不同方法";
    private static final String LATIN_SAMPLE = "azcemnorsuvwx";
    private static final int MIN_SAMPLES = 8;
    private static final double MIN_TYPICAL_RATIO = 0.60;

    private static final class Measurement {
        final double height, baseline;

        Measurement(double height, double baseline) {
            this.height = height;
            this.baseline = baseline;
        }

        GFont.Metrics normalize(double reference, boolean trimDetachedStrokes) {
            // Keep ordinary differences in handwriting size; correct coordinate scales far from the font pack's norm.
            double ratio = height > 0 && reference > 0 ? height / reference : 1;
            if (ratio >= MIN_TYPICAL_RATIO && ratio <= 1 / MIN_TYPICAL_RATIO)
                return new GFont.Metrics(1, 0, trimDetachedStrokes);
            double factor = 1 / ratio;
            return new GFont.Metrics(factor, -baseline * factor, trimDetachedStrokes);
        }
    }

    public static void main(String[] args) throws Exception {
        Path assets = Paths.get(args[0]);
        List<String> names = Files.readAllLines(assets.resolve("fonts-index.txt"), StandardCharsets.UTF_8);
        Set<Integer> han = codepoints(HAN_SAMPLE), latin = codepoints(LATIN_SAMPLE);
        Set<Integer> samples = new HashSet<>(han);
        samples.addAll(latin);
        List<BitSet> coverage = new ArrayList<>();
        List<Measurement> hanMetrics = new ArrayList<>(), latinMetrics = new ArrayList<>();
        boolean[] trim = new boolean[names.size()];
        for (int i = 0; i < names.size(); i++) {
            trim[i] = names.get(i).equals("花如稻_kvenjoy_无名英雄");
            GFont.Metrics raw = trim[i] ? new GFont.Metrics(1, 0, true) : GFont.Metrics.ORIGINAL;
            Map<Integer, GFont.Glyph> glyphs = new HashMap<>();
            try (InputStream font = Files.newInputStream(assets.resolve(FontCoverage.fontAsset(i)))) {
                coverage.add(GFont.coverage(font, raw, samples, glyphs));
            }
            hanMetrics.add(measure(han, glyphs));
            latinMetrics.add(measure(latin, glyphs));
        }
        double hanReference = referenceHeight(hanMetrics), latinReference = referenceHeight(latinMetrics);
        try (DataOutputStream output = new DataOutputStream(new BufferedOutputStream(
                Files.newOutputStream(assets.resolve(FontCoverage.ASSET))))) {
            output.writeShort(names.size());
            for (int i = 0; i < names.size(); i++) {
                Measurement measurement = hanMetrics.get(i);
                GFont.Metrics metrics = measurement.height > 0 ? measurement.normalize(hanReference, trim[i]) :
                        latinMetrics.get(i).normalize(latinReference, trim[i]);
                output.writeDouble(metrics.scale);
                output.writeDouble(metrics.shiftY);
                output.writeBoolean(metrics.trimDetachedStrokes);
                byte[] bitmap = coverage.get(i).toByteArray();
                output.writeShort(bitmap.length);
                output.write(bitmap);
                if (metrics.scale != 1)
                    System.out.printf(java.util.Locale.ROOT, "Font scale %.3f: %s%n", metrics.scale, names.get(i));
            }
        }
    }

    private static Set<Integer> codepoints(String text) {
        Set<Integer> result = new HashSet<>();
        text.codePoints().forEach(result::add);
        return result;
    }

    private static Measurement measure(Set<Integer> characters, Map<Integer, GFont.Glyph> glyphs) {
        List<Double> heights = new ArrayList<>(), bottoms = new ArrayList<>();
        for (int codepoint : characters) {
            GFont.Glyph glyph = glyphs.get(codepoint);
            if (glyph != null && glyph.bottom > glyph.top) {
                heights.add(glyph.bottom - glyph.top);
                bottoms.add(glyph.bottom);
            }
        }
        return heights.size() < MIN_SAMPLES ? new Measurement(0, 0) :
                new Measurement(median(heights), median(bottoms));
    }

    private static double referenceHeight(List<Measurement> measurements) {
        List<Double> heights = new ArrayList<>();
        for (Measurement measurement : measurements) if (measurement.height > 0) heights.add(measurement.height);
        return heights.isEmpty() ? 0 : median(heights);
    }

    private static double median(List<Double> values) {
        values.sort(null);
        int middle = values.size() / 2;
        return (values.get((values.size() - 1) / 2) + values.get(middle)) / 2;
    }
}
