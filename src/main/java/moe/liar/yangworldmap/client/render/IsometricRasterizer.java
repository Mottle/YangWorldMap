package moe.liar.yangworldmap.client.render;

import moe.liar.yangworldmap.core.MapProjection;
import moe.liar.yangworldmap.terrain.MapColumn;
import moe.liar.yangworldmap.terrain.TerrainEngine;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Stateless CPU isometric depth-band renderer and column/span rasterizer. */
final class IsometricRasterizer {
    private static final int DEPTH_BATCH_SIZE = 64;

    private IsometricRasterizer() {}

    static long depth(int x, int z, int orientation) {
        return MapProjection.isometricDepth(x, z, orientation);
    }

    static int[] renderBase(TerrainEngine terrain, String dimension, int orientation, double heightScale,
                            TerrainEngine.ViewRequest request, int tx, int ty, int[] area, Object workspace,
                            long fixedBytes, boolean relightable, byte[] lightMap, BooleanSupplier cancelled) {
        int size = IsometricCache.SIZE;
        int[] pixels = new int[size * size];
        int x0 = area[0], z0 = area[1], x1 = area[2], z1 = area[3];
        long first = Long.MAX_VALUE, last = Long.MIN_VALUE;
        for (int x : new int[]{x0, x1}) {
            for (int z : new int[]{z0, z1}) {
                long d = depth(x, z, orientation);
                first = Math.min(first, d);
                last = Math.max(last, d);
            }
        }
        long expectedEpoch = terrain.terrainEpoch();
        TerrainEngine.ViewRequest renderReq = relightable
                ? new TerrainEngine.ViewRequest(request.style(), request.mode(), request.shading(),
                        request.unlitOverlay(), request.contours(), request.opaqueCoverage(), -1)
                : request;
        for (long start = first; start <= last; ) {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            int batchSize = DEPTH_BATCH_SIZE;
            while (true) {
                long end = Math.min(last, start + batchSize - 1);
                try {
                    List<MapColumn> cols = terrain.renderIsoDepthBatch(dimension, -1, x0, z0, x1, z1, renderReq,
                            workspace, fixedBytes, orientation, start, end + 1, expectedEpoch, cancelled);
                    if (!cols.isEmpty()) {
                        Map<Long, MapColumn> lookup = new HashMap<>(Math.max(16, cols.size() * 2));
                        for (MapColumn c : cols) lookup.put(coord(c.x(), c.z()), c);
                        rasterizeColumns(pixels, lightMap, cols, lookup, tx, ty, orientation, heightScale, end, cancelled);
                    }
                    start = end + 1;
                    break;
                } catch (TerrainEngine.RenderWorkspaceException failure) {
                    if (batchSize == 1) throw failure;
                    batchSize /= 2;
                }
            }
        }
        return pixels;
    }

    static void rasterizeColumns(int[] pixels, List<MapColumn> cols, Map<Long, MapColumn> lookup,
                                 int tx, int ty, int orientation, double heightScale, long lastDepth,
                                 BooleanSupplier cancelled) {
        rasterizeColumns(pixels, null, cols, lookup, tx, ty, orientation, heightScale, lastDepth, cancelled);
    }

    static void rasterizeColumns(int[] pixels, byte[] lightMap, List<MapColumn> cols, Map<Long, MapColumn> lookup,
                                 int tx, int ty, int orientation, double heightScale, long lastDepth,
                                 BooleanSupplier cancelled) {
        int size = IsometricCache.SIZE;
        cols.sort(Comparator.comparingLong((MapColumn c) -> depth(c.x(), c.z(), orientation))
                .thenComparingInt(MapColumn::x)
                .thenComparingInt(MapColumn::z));
        double[] n1 = rotate(1, 0, -orientation), n2 = rotate(0, 1, -orientation);
        int nx1 = (int) n1[0], nz1 = (int) n1[1], nx2 = (int) n2[0], nz2 = (int) n2[1];
        for (MapColumn c : cols) {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            if (depth(c.x(), c.z(), orientation) > lastDepth) continue;
            byte lb = lightMap == null ? 0 : MapColumn.packLightByte(c.light(), true);
            MapColumn a = lookup.get(coord(c.x() + nx1, c.z() + nz1));
            MapColumn b = lookup.get(coord(c.x() + nx2, c.z() + nz2));
            if (!c.hasSpans() && (a == null || !a.hasSpans()) && (b == null || !b.hasSpans())) {
                double[] p = project(c.x(), c.z(), c.height(), orientation, heightScale);
                double x = p[0] - tx * (double) size, y = p[1] - ty * (double) size;
                face(pixels, lightMap, x, y, c, a, heightScale, true, lb);
                face(pixels, lightMap, x, y, c, b, heightScale, false, lb);
                fillQuad(pixels, lightMap, x, y - 1, x + 2, y, x, y + 1, x - 2, y, c.color(), lb);
                if (c.waterDepth() > 0) {
                    fillQuad(pixels, lightMap, x, y - 1, x + 2, y, x, y + 1, x - 2, y,
                            (0x80 << 24) | (c.waterColor() & 0xffffff), lb);
                }
                continue;
            }
            List<MapColumn.Span> spans = c.spans();
            int count = spans.isEmpty() ? 1 : spans.size();
            for (int i = count - 1; i >= 0; i--) {
                int sTop, sBot, sColor, sWaterDepth, sWaterColor;
                boolean sGrounded;
                if (spans.isEmpty()) {
                    sTop = c.height();
                    sBot = c.height();
                    sGrounded = true;
                    sColor = c.color();
                    sWaterDepth = c.waterDepth();
                    sWaterColor = c.waterColor();
                } else {
                    MapColumn.Span sp = spans.get(i);
                    sTop = sp.topY();
                    sBot = sp.bottomY();
                    sGrounded = sp.grounded();
                    sColor = sp.color();
                    sWaterDepth = sp.waterDepth();
                    sWaterColor = sp.waterColor();
                }
                double[] p = project(c.x(), c.z(), sTop, orientation, heightScale);
                double x = p[0] - tx * (double) size, y = p[1] - ty * (double) size;
                faceSpan(pixels, lightMap, x, y, sTop, sBot, sGrounded, sColor, a, heightScale, true, lb);
                faceSpan(pixels, lightMap, x, y, sTop, sBot, sGrounded, sColor, b, heightScale, false, lb);
                boolean topExposed = i == 0 || spans.get(i - 1).bottomY() > sTop + 1;
                if (topExposed) {
                    fillQuad(pixels, lightMap, x, y - 1, x + 2, y, x, y + 1, x - 2, y, sColor, lb);
                    if (sWaterDepth > 0) {
                        fillQuad(pixels, lightMap, x, y - 1, x + 2, y, x, y + 1, x - 2, y,
                                (0x80 << 24) | (sWaterColor & 0xffffff), lb);
                    }
                }
            }
        }
    }

    private static double[] rotate(double x, double z, int o) {
        return MapProjection.rotate(x, z, o);
    }

    static double[] project(double x, double z, double h, int o, double scale) {
        return MapProjection.projectIso(0, 0, 0, 0, 1.0, scale, o, x, z, h);
    }

    private static void faceSpan(int[] pixels, byte[] lightMap, double x, double y, int sTop, int sBot,
                                 boolean sGrounded, int sColor, MapColumn neighbor, double scale, boolean right, byte lb) {
        int color = shade(sColor, right ? .8 : .6);
        MapColumn.visibleSideFaces(sTop, sBot, sGrounded, neighbor, (eBot, eTop, fadeStep) -> {
            int drawColor = fadeStep == 0 ? color : (color & 0xffffff) | ((int) (255 * (1 - (fadeStep - .5) / 4.0)) << 24);
            side(pixels, lightMap, x, y, (sTop - eTop) * 2 * scale, (sTop - eBot + 1) * 2 * scale, right, drawColor, lb);
        });
    }

    private static long coord(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }

    private static void face(int[] pixels, byte[] lightMap, double x, double y, MapColumn c, MapColumn neighbor,
                             double scale, boolean right, byte lb) {
        int depth = Math.max(0, c.height() - (neighbor == null ? c.height() - 4 : neighbor.height()));
        if (depth == 0) return;
        double length = depth * 2 * scale;
        int color = shade(c.color(), right ? .8 : .6);
        if (neighbor == null) {
            for (int i = 0; i < depth; i++) {
                double a = i * 2 * scale, b = (i + 1) * 2 * scale;
                int alpha = (int) (255 * (1 - (i + .5) / depth));
                side(pixels, lightMap, x, y, a, b, right, (color & 0xffffff) | (alpha << 24), lb);
            }
        } else {
            side(pixels, lightMap, x, y, 0, length, right, color, lb);
        }
    }

    private static void side(int[] p, byte[] lm, double x, double y, double a, double b, boolean right, int color, byte lb) {
        double edge = right ? 2 : -2;
        fillQuad(p, lm, x, y + 1 + a, x + edge, y + a, x + edge, y + b, x, y + 1 + b, color, lb);
    }

    private static int shade(int c, double f) {
        return (c & 0xff000000) | ((int) ((c >> 16 & 255) * f) << 16) | ((int) ((c >> 8 & 255) * f) << 8) | (int) ((c & 255) * f);
    }

    private static void fillQuad(int[] p, byte[] lm, double x0, double y0, double x1, double y1,
                                 double x2, double y2, double x3, double y3, int color, byte lb) {
        int size = IsometricCache.SIZE;
        double minX = Math.min(Math.min(x0, x1), Math.min(x2, x3)), maxX = Math.max(Math.max(x0, x1), Math.max(x2, x3));
        double minY = Math.min(Math.min(y0, y1), Math.min(y2, y3)), maxY = Math.max(Math.max(y0, y1), Math.max(y2, y3));
        int xStart = Math.max(0, (int) Math.floor(minX)), xEnd = Math.min(size, (int) Math.ceil(maxX));
        int yStart = Math.max(0, (int) Math.floor(minY)), yEnd = Math.min(size, (int) Math.ceil(maxY));
        if (xStart >= xEnd || yStart >= yEnd) return;
        double s0 = y3 == y0 ? 0 : (x3 - x0) / (y3 - y0);
        double s1 = y0 == y1 ? 0 : (x0 - x1) / (y0 - y1);
        double s2 = y1 == y2 ? 0 : (x1 - x2) / (y1 - y2);
        double s3 = y2 == y3 ? 0 : (x2 - x3) / (y2 - y3);
        int srcA = color >>> 24;
        for (int y = yStart; y < yEnd; y++) {
            double py = y + .5;
            boolean e0 = (y0 > py) != (y3 > py), e1 = (y1 > py) != (y0 > py), e2 = (y2 > py) != (y1 > py), e3 = (y3 > py) != (y2 > py);
            double ix0 = e0 ? s0 * (py - y0) + x0 : 0, ix1 = e1 ? s1 * (py - y1) + x1 : 0;
            double ix2 = e2 ? s2 * (py - y2) + x2 : 0, ix3 = e3 ? s3 * (py - y3) + x3 : 0;
            int row = y * size;
            for (int x = xStart; x < xEnd; x++) {
                double px = x + .5;
                boolean inside = false;
                if (e0 && px < ix0) inside = !inside;
                if (e1 && px < ix1) inside = !inside;
                if (e2 && px < ix2) inside = !inside;
                if (e3 && px < ix3) inside = !inside;
                if (inside) {
                    int idx = row + x;
                    p[idx] = srcA == 255 ? color : blend(p[idx], color);
                    if (lm != null && srcA != 0) lm[idx] = lb;
                }
            }
        }
    }

    private static int blend(int dst, int src) {
        int a = src >>> 24;
        if (a == 255) return src;
        if (a == 0) return dst;
        int da = dst >>> 24, out = a + (da * (255 - a) + 127) / 255;
        if (out == 0) return 0;
        int result = out << 24;
        for (int shift = 0; shift < 24; shift += 8) {
            int s = (src >>> shift) & 255, d = (dst >>> shift) & 255;
            result |= ((s * a + d * da * (255 - a) / 255) / out) << shift;
        }
        return result;
    }
}
