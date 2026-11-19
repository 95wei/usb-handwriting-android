package local.plotter;

import android.graphics.Matrix;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.Xml;
import androidx.core.graphics.PathParser;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.xmlpull.v1.XmlPullParser;

final class Drawing {
    private static final Pattern NUMBER = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");
    private static final Pattern TRANSFORM = Pattern.compile("([A-Za-z]+)\\s*\\(([^()]*)\\)");
    private final List<Path> shapes;
    private final RectF box;
    final float naturalWidth;
    final float aspect;

    private Drawing(List<Path> shapes, RectF box, float naturalWidth) {
        this.shapes = shapes;
        this.box = box;
        this.naturalWidth = naturalWidth;
        this.aspect = box.height() / box.width();
    }

    static Drawing read(InputStream source) throws Exception {
        XmlPullParser xml = Xml.newPullParser();
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
        xml.setInput(source, null);
        List<Path> shapes = new ArrayList<>();
        ArrayDeque<Matrix> matrices = new ArrayDeque<>();
        matrices.push(new Matrix());
        RectF viewBox = null;
        float widthMm = Float.NaN;
        int skip = 0;
        for (int event = xml.nextToken(); event != XmlPullParser.END_DOCUMENT; event = xml.nextToken()) {
            if (event == XmlPullParser.DOCDECL) throw invalid("SVG 含有外部或自定义文档声明");
            if (event == XmlPullParser.END_TAG) {
                if (skip != 0) {
                    if (xml.getDepth() == skip) skip = 0;
                } else {
                    matrices.pop();
                }
                continue;
            }
            if (event != XmlPullParser.START_TAG || skip != 0) continue;
            String name = xml.getName();
            if (xml.getDepth() == 1) {
                if (!"svg".equals(name)) throw invalid("请选择 SVG 文件");
                float[] bounds = numbers(attr(xml, "viewBox", ""));
                if (bounds.length == 4 && bounds[2] > 0 && bounds[3] > 0) {
                    viewBox = new RectF(bounds[0], bounds[1], bounds[0] + bounds[2], bounds[1] + bounds[3]);
                } else if (bounds.length != 0) {
                    throw invalid("SVG 的 viewBox 无效");
                }
                widthMm = dimensionMm(attr(xml, "width", ""));
            } else if ("defs".equals(name) || "title".equals(name) || "desc".equals(name) ||
                    "metadata".equals(name) || "none".equals(attr(xml, "display", "")) ||
                    "hidden".equals(attr(xml, "visibility", ""))) {
                skip = xml.getDepth();
                continue;
            }
            Matrix transform = new Matrix(matrices.peek());
            transform.preConcat(transform(attr(xml, "transform", "")));
            matrices.push(transform);
            String style = attr(xml, "style", "");
            if (!attr(xml, "clip-path", "").isEmpty() || !attr(xml, "mask", "").isEmpty() ||
                    style.matches("(?s).*(?:clip-path|display|visibility|mask|opacity)\\s*:.*")) {
                throw invalid("暂时不能导入带裁剪或蒙版的线稿");
            }
            if (("svg".equals(name) && xml.getDepth() == 1) || "g".equals(name)) continue;
            Path path = geometry(xml, name);
            path.transform(transform);
            shapes.add(path);
            if (shapes.size() > 3500) throw invalid("线稿图元过多，请拆成几张 SVG");
        }
        if (shapes.isEmpty()) throw invalid("SVG 里没有可绘制的矢量路径");
        if (viewBox == null) {
            viewBox = new RectF();
            for (int i = 0; i < shapes.size(); i++) {
                RectF bounds = new RectF();
                shapes.get(i).computeBounds(bounds, true);
                if (i == 0) viewBox.set(bounds);
                else viewBox.set(Math.min(viewBox.left, bounds.left), Math.min(viewBox.top, bounds.top),
                        Math.max(viewBox.right, bounds.right), Math.max(viewBox.bottom, bounds.bottom));
            }
            if (viewBox.height() == 0) viewBox.bottom += 1;
            if (viewBox.width() == 0) viewBox.right += 1;
        }
        if (!Float.isFinite(viewBox.width()) || !Float.isFinite(viewBox.height()) ||
                viewBox.width() <= 0 || viewBox.height() <= 0) throw invalid("SVG 尺寸无效");
        return new Drawing(shapes, viewBox, widthMm);
    }

    List<List<PlotJob.Point>> paths(float width) {
        float scale = width / box.width();
        Matrix normalized = new Matrix();
        normalized.setScale(scale, scale);
        normalized.preTranslate(-box.left, -box.top);
        List<List<PlotJob.Point>> strokes = new ArrayList<>();
        int count = 0;
        for (Path shape : shapes) {
            Path path = new Path(shape);
            path.transform(normalized);
            RectF extent = new RectF();
            path.computeBounds(extent, true);
            if (!Float.isFinite(extent.left) || !Float.isFinite(extent.top) ||
                    !Float.isFinite(extent.right) || !Float.isFinite(extent.bottom) ||
                    extent.left < -500 || extent.top < -500 || extent.right > 700 || extent.bottom > 700)
                throw invalid("SVG 坐标超出可预览的范围");
            float[] points = path.approximate(0.08f);
            List<PlotJob.Point> stroke = new ArrayList<>();
            float lastFraction = -1;
            for (int i = 0; i < points.length; i += 3) {
                float fraction = points[i];
                PlotJob.Point point = new PlotJob.Point(points[i + 1], points[i + 2]);
                if (!Double.isFinite(point.x) || !Double.isFinite(point.y)) throw invalid("SVG 坐标无效");
                if (!stroke.isEmpty()) {
                    PlotJob.Point previous = stroke.get(stroke.size() - 1);
                    if (point.distance(previous) < 0.0005) continue;
                    if (fraction == lastFraction) {
                        if (stroke.size() > 1) strokes.add(stroke);
                        stroke = new ArrayList<>();
                    }
                }
                stroke.add(point);
                lastFraction = fraction;
                if (++count > 20000) throw invalid("路径点过多，请简化或拆分线稿");
            }
            if (stroke.size() > 1) strokes.add(stroke);
        }
        if (strokes.isEmpty()) throw invalid("SVG 里没有可绘制的线段");
        return strokes;
    }

    private static Path geometry(XmlPullParser xml, String name) {
        Path p = new Path();
        switch (name) {
            case "path":
                String data = attr(xml, "d", "");
                if (data.length() > 240000 || !data.matches("(?s)[MmZzLlHhVvCcSsQqTtAa0-9eE+.,\\s-]*")) {
                    throw invalid("SVG path 数据过长或含无效指令");
                }
                return PathParser.createPathFromPathData(data);
            case "line":
                p.moveTo(num(xml, "x1"), num(xml, "y1"));
                p.lineTo(num(xml, "x2"), num(xml, "y2"));
                break;
            case "polyline":
            case "polygon":
                float[] points = numbers(attr(xml, "points", ""));
                if (points.length < 4 || points.length % 2 != 0) throw invalid("SVG 折线坐标无效");
                p.moveTo(points[0], points[1]);
                for (int i = 2; i < points.length; i += 2) p.lineTo(points[i], points[i + 1]);
                if ("polygon".equals(name)) p.close();
                break;
            case "rect":
                float x = num(xml, "x"), y = num(xml, "y"), w = num(xml, "width"), h = num(xml, "height");
                float rx = num(xml, "rx"), ry = num(xml, "ry");
                if (xml.getAttributeValue(null, "rx") == null) rx = ry;
                if (xml.getAttributeValue(null, "ry") == null) ry = rx;
                p.addRoundRect(x, y, x + w, y + h, rx, ry, Path.Direction.CW);
                break;
            case "circle":
            case "ellipse":
                float cx = num(xml, "cx"), cy = num(xml, "cy");
                float a = num(xml, "circle".equals(name) ? "r" : "rx");
                float b = "circle".equals(name) ? a : num(xml, "ry");
                p.addOval(cx - a, cy - b, cx + a, cy + b, Path.Direction.CW);
                break;
            default:
                throw invalid("检测到 <" + name + ">，请先转成 SVG 线条或轮廓路径");
        }
        return p;
    }

    private static Matrix transform(String value) {
        Matrix result = new Matrix();
        Matcher entries = TRANSFORM.matcher(value);
        int end = 0;
        while (entries.find()) {
            if (!value.substring(end, entries.start()).matches("[,\\s]*")) throw invalid("SVG 变换无效");
            end = entries.end();
            float[] n = numbers(entries.group(2));
            Matrix item = new Matrix();
            switch (entries.group(1)) {
                case "matrix":
                    if (n.length != 6) throw invalid("SVG 矩阵无效");
                    item.setValues(new float[]{n[0], n[2], n[4], n[1], n[3], n[5], 0, 0, 1});
                    break;
                case "translate":
                    if (n.length < 1 || n.length > 2) throw invalid("SVG 平移无效");
                    item.setTranslate(n[0], n.length == 2 ? n[1] : 0);
                    break;
                case "scale":
                    if (n.length < 1 || n.length > 2) throw invalid("SVG 缩放无效");
                    item.setScale(n[0], n.length == 2 ? n[1] : n[0]);
                    break;
                case "rotate":
                    if (n.length == 1) item.setRotate(n[0]);
                    else if (n.length == 3) item.setRotate(n[0], n[1], n[2]);
                    else throw invalid("SVG 旋转无效");
                    break;
                case "skewX":
                case "skewY":
                    if (n.length != 1) throw invalid("SVG 倾斜无效");
                    float tangent = (float) Math.tan(Math.toRadians(n[0]));
                    item.setSkew("skewX".equals(entries.group(1)) ? tangent : 0,
                            "skewY".equals(entries.group(1)) ? tangent : 0);
                    break;
                default:
                    throw invalid("SVG 含不支持的变换");
            }
            result.preConcat(item);
        }
        if (!value.substring(end).trim().isEmpty()) throw invalid("SVG 变换无效");
        return result;
    }

    private static float[] numbers(String value) {
        List<Float> parsed = new ArrayList<>();
        Matcher m = NUMBER.matcher(value);
        int end = 0;
        while (m.find()) {
            if (!value.substring(end, m.start()).matches("[,\\s]*")) throw invalid("SVG 数字格式无效");
            end = m.end();
            parsed.add(checked(m.group()));
            if (parsed.size() > 30000) throw invalid("SVG 坐标过多");
        }
        if (!value.substring(end).trim().isEmpty()) throw invalid("SVG 数字格式无效");
        float[] result = new float[parsed.size()];
        for (int i = 0; i < result.length; i++) result[i] = parsed.get(i);
        return result;
    }

    private static float num(XmlPullParser xml, String key) {
        return checked(attr(xml, key, "0").trim());
    }

    private static float checked(String value) {
        float result = Float.parseFloat(value);
        if (!Float.isFinite(result) || Math.abs(result) > 10000000) throw invalid("SVG 坐标超出范围");
        return result;
    }

    private static float dimensionMm(String value) {
        value = value.trim();
        Matcher m = NUMBER.matcher(value);
        if (!m.lookingAt()) return Float.NaN;
        float amount = checked(m.group());
        switch (value.substring(m.end())) {
            case "mm": return amount;
            case "cm": return amount * 10;
            case "in": return amount * 25.4f;
            case "px":
            case "": return amount * 25.4f / 96f;
            default: return Float.NaN;
        }
    }

    private static String attr(XmlPullParser xml, String name, String fallback) {
        String v = xml.getAttributeValue(null, name);
        return v == null ? fallback : v;
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException(reason);
    }
}
