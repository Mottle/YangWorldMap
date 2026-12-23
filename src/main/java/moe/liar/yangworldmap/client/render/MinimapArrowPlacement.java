package moe.liar.yangworldmap.client.render;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;

/** Per-draw occupancy for minimap arrows, indexed by 10-pixel cells. */
final class MinimapArrowPlacement {
    private static final double CELL_SIZE = 10.0;
    private static final int BINS_PER_DEGREE = 2;
    private final Long2ObjectOpenHashMap<ArrayList<double[]>> nearby = new Long2ObjectOpenHashMap<>();
    private final double limit, cx, cy, binTravel;
    private final boolean circle, showNorth;
    private final int northX, northY;
    private final boolean[] blocked = new boolean[360 * BINS_PER_DEGREE];

    MinimapArrowPlacement(double limit, boolean circle, double cx, double cy,
                          boolean showNorth, int northX, int northY) {
        this.limit = limit;
        this.circle = circle;
        this.cx = cx;
        this.cy = cy;
        this.showNorth = showNorth;
        this.northX = northX;
        this.northY = northY;
        // Along a square edge the speed is limit * sec²(angle), at most 2 * limit.
        // Include a rounding cushion. Only skip a bin if every bearing in it collides.
        binTravel = Math.abs(limit) * (circle ? 1 : 2) * Math.toRadians(1.0 / BINS_PER_DEGREE) + 1e-5;
    }

    double[] place(double direction) {
        int base = (int) Math.floor(Math.toDegrees(direction) * BINS_PER_DEGREE);
        for (int attempt = 0; attempt <= 50; attempt++) {
            int offset = ((attempt + 1) / 2) * (attempt % 2 == 0 ? -1 : 1);
            int bin = Math.floorMod(base + offset * BINS_PER_DEGREE, blocked.length);
            if (blocked[bin]) continue;
            double a = direction + offset * Math.PI / 180;
            double vx = Math.cos(a), vy = Math.sin(a);
            double radius = circle ? limit : limit / Math.max(Math.abs(vx), Math.abs(vy));
            double x = cx + vx * radius, y = cy + vy * radius;
            if (showNorth && collides(bin, Math.hypot(x - northX, y - northY), 11)) continue;
            int cellX = (int) Math.floor(x / CELL_SIZE), cellY = (int) Math.floor(y / CELL_SIZE);
            if (collides(bin, cellX, cellY, x, y)) continue;
            // Most attempts fail on a crowded rim. Index only successful positions in the
            // nine cells within reach, so every subsequent attempt needs just one lookup.
            double[] point = {x, y};
            for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) {
                long key = key(cellX + dx, cellY + dy);
                var points = nearby.get(key);
                if (points == null) nearby.put(key, points = new ArrayList<>(4));
                points.add(point);
            }
            return point;
        }
        return null;
    }

    private boolean collides(int bin, double distance, double gap) {
        if (distance + binTravel < gap) blocked[bin] = true;
        return distance < gap;
    }

    private boolean collides(int bin, int cellX, int cellY, double x, double y) {
        var points = nearby.get(key(cellX, cellY));
        if (points == null) return false;
        for (int i = 0; i < points.size(); i++) {
            double[] p = points.get(i);
            if (collides(bin, Math.hypot(x - p[0], y - p[1]), CELL_SIZE)) return true;
        }
        return false;
    }

    private static long key(int x, int y) {
        return ((long) x << 32) | (y & 0xffffffffL);
    }
}
