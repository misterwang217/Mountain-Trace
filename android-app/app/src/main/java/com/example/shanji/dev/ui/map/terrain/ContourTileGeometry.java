package com.example.shanji.dev.ui.map.terrain;

import java.util.ArrayList;
import java.util.List;

/** World-pixel layout is shared by all tiles: labels are not restarted at tile edges. */
public final class ContourTileGeometry {
    private ContourTileGeometry() {}
    public static int interval(int zoom) {
        return zoom <= 12 ? 400 : zoom <= 13 ? 200 : zoom <= 14 ? 100 : zoom <= 15 ? 40 : 20;
    }
    public static boolean visible(int elevation, int zoom) {
        // Keep index contours only when the current overview interval allows them.
        return elevation % interval(zoom) == 0 || (zoom >= 15 && elevation % 100 == 0);
    }
    public static final class Line {
        public final int elevation;
        public final double[] xy;
        public final double minX, minY, maxX, maxY;
        public Line(int elevation, double[] xy) {
            this.elevation = elevation; this.xy = xy;
            double left = 1, top = 1, right = 0, bottom = 0;
            for (int i = 0; i < xy.length; i += 2) {
                left = Math.min(left, xy[i]); right = Math.max(right, xy[i]);
                top = Math.min(top, xy[i + 1]); bottom = Math.max(bottom, xy[i + 1]);
            }
            minX = left; minY = top; maxX = right; maxY = bottom;
        }
    }
    public static final class Label {
        public final double x, y;
        public final int elevation;
        Label(double x, double y, int elevation) { this.x = x; this.y = y; this.elevation = elevation; }
        public boolean intersects(int tileX, int tileY) {
            // Include anchors outside a tile so glyphs crossing seams appear on both halves.
            return x + 32 >= tileX * 256.0 && x - 32 <= (tileX + 1) * 256.0
                && y + 12 >= tileY * 256.0 && y - 12 <= (tileY + 1) * 256.0;
        }
    }
    public static List<Label> labels(List<Line> lines, int zoom) {
        double scale = 256.0 * (1 << zoom);
        List<Label> labels = new ArrayList<>();
        // Overview prioritizes scenic-area names; heights return in the detail view.
        if (zoom <= 13) return labels;
        for (Line line : lines) {
            if (line.elevation % 100 != 0 || !visible(line.elevation, zoom)) continue;
            double length = 0;
            for (int i = 2; i < line.xy.length; i += 2)
                length += Math.hypot(line.xy[i] - line.xy[i - 2], line.xy[i + 1] - line.xy[i - 1]) * scale;
            if (length < 90) continue;
            double remaining = length / 2;
            for (int i = 2; i < line.xy.length; i += 2) {
                double dx = (line.xy[i] - line.xy[i - 2]) * scale;
                double dy = (line.xy[i + 1] - line.xy[i - 1]) * scale;
                double segment = Math.hypot(dx, dy);
                if (segment > 0 && remaining <= segment) {
                    double x = line.xy[i - 2] * scale + dx * remaining / segment;
                    double y = line.xy[i - 1] * scale + dy * remaining / segment;
                    boolean free = true;
                    for (Label other : labels)
                        if (Math.abs(other.x - x) < 90 && Math.abs(other.y - y) < 36) { free = false; break; }
                    if (free) labels.add(new Label(x, y, line.elevation));
                    break;
                }
                remaining -= segment;
            }
        }
        return labels;
    }
}
