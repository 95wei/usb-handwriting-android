package local.plotter;

final class PaperViewport {
    static final float MAX_ZOOM = 6;
    private float width, height, paperWidth, paperHeight, padding;
    private float fitScale = 1;
    private float zoom = 1, x, y;

    void resize(float width, float height, float paperWidth, float paperHeight, float padding) {
        this.width = width;
        this.height = height;
        this.paperWidth = paperWidth;
        this.paperHeight = paperHeight;
        this.padding = padding;
        fitScale = Math.max(0.01f,
                Math.min((width - 2 * padding) / paperWidth, (height - 2 * padding) / paperHeight));
        clampPan();
    }

    void zoomBy(float factor, float focusX, float focusY) {
        float next = Math.min(MAX_ZOOM, Math.max(1, zoom * factor));
        float ratio = next / zoom;
        x = focusX - width / 2 + ratio * (x + width / 2 - focusX);
        y = focusY - height / 2 + ratio * (y + height / 2 - focusY);
        zoom = next;
        clampPan();
    }

    void pan(float dx, float dy) {
        x += dx;
        y += dy;
        clampPan();
    }

    void reset() {
        zoom = 1;
        x = 0;
        y = 0;
    }

    float zoom() { return zoom; }
    float scale() { return fitScale * zoom; }
    float left() { return (width - paperWidth * scale()) / 2 + x; }
    float top() { return (height - paperHeight * scale()) / 2 + y; }

    private void clampPan() {
        float maxX = Math.max(0, (paperWidth * scale() - width) / 2 + padding);
        float maxY = Math.max(0, (paperHeight * scale() - height) / 2 + padding);
        x = Math.max(-maxX, Math.min(maxX, x));
        y = Math.max(-maxY, Math.min(maxY, y));
    }
}
