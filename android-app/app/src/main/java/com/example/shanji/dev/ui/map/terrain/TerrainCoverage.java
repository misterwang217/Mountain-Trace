package com.example.shanji.dev.ui.map.terrain;

/** Classifies viewport polygons against the transformed crop boundary, not just its bounding box. */
public final class TerrainCoverage {
    public enum State { FULL, PARTIAL, OUTSIDE, UNSUPPORTED_ZOOM }
    private TerrainCoverage() {}
    public static State classify(double[] crop, double[] viewport, float zoom) {
        if (!Float.isFinite(zoom) || zoom < 11 || zoom > 16) return State.UNSUPPORTED_ZOOM;
        validate(crop); validate(viewport);
        boolean all = true, overlap = false, crossing = false;
        for (int i = 0; i < viewport.length; i += 2) {
            boolean inside = contains(crop, viewport[i], viewport[i + 1]);
            all &= inside; overlap |= inside;
        }
        for (int i = 0; i < crop.length; i += 2) overlap |= contains(viewport, crop[i], crop[i + 1]);
        for (int i = 0; i < crop.length; i += 2) for (int j = 0; j < viewport.length; j += 2) {
            int a = (i + 2) % crop.length, b = (j + 2) % viewport.length;
            double c1 = side(crop[i], crop[i+1], crop[a], crop[a+1], viewport[j], viewport[j+1]);
            double c2 = side(crop[i], crop[i+1], crop[a], crop[a+1], viewport[b], viewport[b+1]);
            double v1 = side(viewport[j], viewport[j+1], viewport[b], viewport[b+1], crop[i], crop[i+1]);
            double v2 = side(viewport[j], viewport[j+1], viewport[b], viewport[b+1], crop[a], crop[a+1]);
            if (c1 * c2 < 0 && v1 * v2 < 0) { crossing = true; overlap = true; }
        }
        return all && !crossing ? State.FULL : overlap ? State.PARTIAL : State.OUTSIDE;
    }
    private static void validate(double[] polygon) {
        if (polygon == null || polygon.length < 6 || polygon.length % 2 != 0)
            throw new IllegalArgumentException("Invalid coverage polygon");
        for (double value : polygon) if (!Double.isFinite(value)) throw new IllegalArgumentException("Invalid coverage coordinate");
    }
    private static double side(double ax, double ay, double bx, double by, double x, double y) {
        return (bx - ax) * (y - ay) - (by - ay) * (x - ax);
    }
    private static boolean contains(double[] polygon, double x, double y) {
        boolean inside = false;
        for (int i = 0, j = polygon.length - 2; i < polygon.length; j = i, i += 2) {
            double ax = polygon[j], ay = polygon[j+1], bx = polygon[i], by = polygon[i+1];
            if (Math.abs(side(ax, ay, bx, by, x, y)) <= 1e-18
                    && x >= Math.min(ax,bx) && x <= Math.max(ax,bx) && y >= Math.min(ay,by) && y <= Math.max(ay,by)) return true;
            if ((ay > y) != (by > y) && x < (bx-ax) * (y-ay) / (by-ay) + ax) inside = !inside;
        }
        return inside;
    }
}
