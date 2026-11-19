package local.plotter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class PlotJob {
    static final double MACHINE_TRAVEL = 200;
    static final double MAX_PEN_DEPTH = 4;
    static final double PEN_STEP = 0.2;
    static final double MAX_Z_STEP = 0.5;
    static final int Z_FEED = 30;
    static final int DRY_RUN_FEED = 120;
    static final double MAX_XY_STEP = 5;
    static final double XY_TOLERANCE = 0.12;
    private static final double EDGE_TOLERANCE = 0.0005;

    static final class Point {
        final double x;
        final double y;
        Point(double x, double y) { this.x = x; this.y = y; }
        double distance(Point other) { return Math.hypot(x - other.x, y - other.y); }
    }

    static final class Origin {
        final double x, y, z;
        Origin(double x, double y, double z) { this.x = x; this.y = y; this.z = z; }
    }

    final Double rangeWidth, rangeHeight;
    final double shiftX, shiftY, width, height;
    final int feed;
    final List<List<Point>> strokes;

    PlotJob(Double rangeWidth, Double rangeHeight, double shiftX, double shiftY,
            double width, double height, int feed, List<List<Point>> strokes) {
        this.rangeWidth = rangeWidth;
        this.rangeHeight = rangeHeight;
        this.shiftX = shiftX;
        this.shiftY = shiftY;
        this.width = width;
        this.height = height;
        this.feed = feed;
        this.strokes = strokes;
    }

    void validate() {
        validateRange(rangeWidth);
        validateRange(rangeHeight);
        if (!Double.isFinite(shiftX) || !Double.isFinite(shiftY) || !Double.isFinite(width) ||
                !Double.isFinite(height) || width <= 0 || height <= 0 ||
                shiftX < 0 || shiftY < 0 || shiftX + width > MACHINE_TRAVEL + EDGE_TOLERANCE ||
                shiftY + height > MACHINE_TRAVEL + EDGE_TOLERANCE) {
            throw new IllegalArgumentException("图形超出机器 200 mm 行程设置，请减小尺寸或调整位置");
        }
        if ((rangeWidth != null && shiftX + width > rangeWidth + EDGE_TOLERANCE) ||
                (rangeHeight != null && shiftY + height > rangeHeight + EDGE_TOLERANCE)) {
            throw new IllegalArgumentException("图形超出你填写的可用范围，请调整尺寸或位置");
        }
        if (feed < 60 || feed > 3000) throw new IllegalArgumentException("绘图速度须在 60 至 3000 mm/min 之间");
        for (List<Point> stroke : strokes) {
            for (Point point : stroke) {
                if (!Double.isFinite(point.x) || !Double.isFinite(point.y) ||
                        point.x < -EDGE_TOLERANCE || point.x > width + EDGE_TOLERANCE ||
                        point.y < -EDGE_TOLERANCE || point.y > height + EDGE_TOLERANCE) {
                    throw new IllegalArgumentException("SVG 含超出视框的线条，请裁好线稿再导入");
                }
            }
        }
    }

    private static void validateRange(Double limit) {
        if (limit != null && (!Double.isFinite(limit) || limit <= 0 || limit > MACHINE_TRAVEL))
            throw new IllegalArgumentException("可用范围可留空，填写时须大于 0 且不超过 200 mm");
    }

    double previewWidth() {
        return rangeWidth == null ? shiftX + width : rangeWidth;
    }

    double previewHeight() {
        return rangeHeight == null ? shiftY + height : rangeHeight;
    }

    Origin pointAt(Origin origin, Point point) {
        return new Origin(origin.x + shiftX + point.x, origin.y - shiftY - point.y, origin.z);
    }

    static List<Origin> steps(Origin from, Origin to) {
        double distance = Math.hypot(to.x - from.x, to.y - from.y);
        int segments = Math.max(1, (int) Math.ceil(distance / (MAX_XY_STEP - XY_TOLERANCE - 0.002)));
        List<Origin> result = new ArrayList<>(segments);
        for (int i = 1; i <= segments; i++) {
            double ratio = i / (double) segments;
            result.add(new Origin(from.x + (to.x - from.x) * ratio,
                    from.y + (to.y - from.y) * ratio, from.z));
        }
        return result;
    }

    static String xyCommand(Origin from, Origin to, int feed) {
        return String.format(Locale.US, "$J=G91 G21 X%.3f Y%.3f F%d", to.x - from.x, to.y - from.y, feed);
    }

    static String zCommand(double delta) {
        return String.format(Locale.US, "$J=G91 G21 Z%.3f F%d", delta, Z_FEED);
    }
}
