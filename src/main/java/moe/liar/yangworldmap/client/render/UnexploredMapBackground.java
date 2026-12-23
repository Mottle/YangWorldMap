package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import moe.liar.yangworldmap.core.MapProjection;
import net.minecraft.resources.Identifier;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

final class UnexploredMapBackground {
    private static final Identifier PAPER = Identifier.fromNamespaceAndPath("yangworldmap", "textures/gui/map_paper.png");
    private static final Identifier GRID_STROKES = Identifier.fromNamespaceAndPath("yangworldmap", "textures/gui/map_grid_strokes.png");
    private static final int STROKE_WIDTH = 64, STROKE_HEIGHT = STROKE_WIDTH / 2;
    private static final int PAPER_PERIOD = 768;
    private static final double MIN_PAPER_PERIOD = 96.0, MAX_PAPER_PERIOD = 768.0;
    // Four by four corner-matched pixel art tiles, each with a one-texel gutter.
    private static final int PAPER_TILE = 96, PAPER_STRIDE = PAPER_TILE + 2, PAPER_ATLAS = 4 * PAPER_STRIDE;
    private static final int INK = 0x765735;
    private static final int MAJOR_ALPHA = 66;
    private static final int MINOR_ALPHA = 38;
    private Geometry geometry;

    Geometry geometry() { return geometry; }

    static double effectivePaperPeriod(double zoom) {
        if (!Double.isFinite(zoom) || zoom <= 0) return PAPER_TILE;
        double period = PAPER_PERIOD * zoom;
        while (period < MIN_PAPER_PERIOD) period *= 2.0;
        while (period > MAX_PAPER_PERIOD) period *= 0.5;
        return period;
    }

    void render(UiRenderContext render, PixelRect bounds, MapViewState view) {
        render(render, bounds, view, view.orientation);
    }

    void render(UiRenderContext render, PixelRect bounds, MapViewState view, int orientation) {
        Viewport key = new Viewport(bounds, view.centerX, view.centerZ, view.zoom, view.isometric, orientation, view.heightScale);
        if (geometry == null || !geometry.key.equals(key)) {
            geometry = new Geometry(key, buildPaper(bounds, view, orientation));
            buildGrid(bounds, view, orientation, geometry);
        }
        geometry.paper.submit(render, PAPER, bounds, 0xffffffff);
        if (geometry.flat != null) geometry.flat.drawRetained(render);
        for (var entry : geometry.strokes.entrySet()) {
            entry.getValue().submit(render, GRID_STROKES, bounds, entry.getKey());
        }
        render.graphics().nextStratum();
    }

    private record Viewport(PixelRect bounds, double x, double z, double zoom, boolean iso, int orientation, double heightScale) {}

    // Retain only the latest view's geometry. Submitted arrays are never mutated or recycled.
    static final class Geometry {
        private final Viewport key;
        private final StrokeBuffer paper;
        private final Map<Integer, StrokeBuffer> strokes;
        private final GuiQuadBatch flat;

        private Geometry(Viewport key, StrokeBuffer paper) {
            this.key = key;
            this.paper = paper;
            strokes = key.iso ? new LinkedHashMap<>(4) : Map.of();
            flat = key.iso ? null : new GuiQuadBatch();
        }
    }

    private static final class StrokeBuffer {
        float[] verts = new float[16 * 16];
        int count;

        void add(int x, int y, int w, int h, float u0, float v0, float u1, float v1) {
            if ((count + 1) * 16 > verts.length) verts = Arrays.copyOf(verts, verts.length * 2);
            int o = count * 16;
            float x0 = x, y0 = y, x1 = x + w, y1 = y + h;
            verts[o] = x0;      verts[o + 1] = y0;  verts[o + 2] = u0;  verts[o + 3] = v0;
            verts[o + 4] = x0;  verts[o + 5] = y1;  verts[o + 6] = u0;  verts[o + 7] = v1;
            verts[o + 8] = x1;  verts[o + 9] = y1;  verts[o + 10] = u1; verts[o + 11] = v1;
            verts[o + 12] = x1; verts[o + 13] = y0; verts[o + 14] = u1; verts[o + 15] = v0;
            count++;
        }

        void submit(UiRenderContext render, Identifier texture, PixelRect bounds, int color) {
            if (count == 0 || GuiQuadBatch.submitTexturedQuads(render, texture, bounds, verts, count, color)) return;
            for (int i = 0; i < count; i++) {
                int o = i * 16;
                int x = (int) verts[o], y = (int) verts[o + 1];
                int w = (int) verts[o + 8] - x, h = (int) verts[o + 5] - y;
                PixelRect rect = new PixelRect(x, y, w, h);
                if (color == 0xffffffff) render.texture(texture, rect, verts[o + 2], verts[o + 3], verts[o + 10], verts[o + 7]);
                else render.textureTinted(texture, rect, verts[o + 2], verts[o + 3], verts[o + 10], verts[o + 7], color);
            }
        }
    }

    private static void buildGrid(PixelRect bounds, MapViewState view, int orientation, Geometry geometry) {
        // Keep the grid legible at each zoom and align every level to the world origin.
        double spacing = 128;
        while (spacing * view.zoom < 64) spacing *= 2;
        while (spacing * view.zoom >= 128) spacing /= 2;
        double detail = Math.min(1, (spacing * view.zoom - 64) / 32);

        double halfWidth = bounds.width() / (2 * view.zoom);
        double halfHeight = bounds.height() / (2 * view.zoom);
        if (view.isometric) {
            // Inverting the isometric projection on Y=64 bounds both X and Z.
            double extent = (halfWidth / 2 + halfHeight) / 2;
            Map<Integer, StrokeBuffer> strokes = geometry.strokes;
            drawAxis(bounds, view, orientation, true, spacing, extent, detail, null, strokes);
            drawAxis(bounds, view, orientation, false, spacing, extent, detail, null, strokes);
        } else {
            GuiQuadBatch batch = geometry.flat;
            drawAxis(bounds, view, orientation, true, spacing, halfWidth, detail, batch, null);
            drawAxis(bounds, view, orientation, false, spacing, halfHeight, detail, batch, null);
        }
    }

    private static StrokeBuffer buildPaper(PixelRect bounds, MapViewState view, int orientation) {
        double period = effectivePaperPeriod(view.zoom);
        // The projected world origin gives the paper the same motion as the terrain.
        double[] origin = view.isometric ? MapWidgets.project(bounds, view, 0, 0, MapProjection.REFERENCE_Y, orientation)
                : MapWidgets.point(bounds, view, 0, 0, MapProjection.REFERENCE_Y);
        long tileX = (long) Math.floor((bounds.x() - origin[0]) / period);
        long tileY = (long) Math.floor((bounds.y() - origin[1]) / period);
        double firstX = origin[0] + tileX * period;
        double firstY = origin[1] + tileY * period;
        StrokeBuffer quads = new StrokeBuffer();
        // Snap shared edges before Minecraft computes its integer scissor bounds.
        int top = (int) Math.round(firstY);
        for (int row = 0; top < bounds.bottom(); row++) {
            int bottom = (int) Math.round(firstY + (row + 1) * period);
            int left = (int) Math.round(firstX);
            for (int col = 0; left < bounds.right(); col++) {
                int right = (int) Math.round(firstX + (col + 1) * period);
                long x = tileX + col, y = tileY + row;
                int variant = paperCorner(x, y) | paperCorner(x + 1, y) << 1
                        | paperCorner(x, y + 1) << 2 | paperCorner(x + 1, y + 1) << 3;
                int u = (variant % 4) * PAPER_STRIDE + 1, v = (variant / 4) * PAPER_STRIDE + 1;
                quads.add(left, top, right - left, bottom - top,
                        u / (float) PAPER_ATLAS, v / (float) PAPER_ATLAS,
                        (u + PAPER_TILE) / (float) PAPER_ATLAS, (v + PAPER_TILE) / (float) PAPER_ATLAS);
                left = right;
            }
            top = bottom;
        }
        return quads;
    }

    private static int paperCorner(long x, long y) {
        long hash = x * 0x9e3779b97f4a7c15L + y * 0x632be59bd9b4e019L;
        hash = (hash ^ hash >>> 30) * 0xbf58476d1ce4e5b9L;
        hash = (hash ^ hash >>> 27) * 0x94d049bb133111ebL;
        return (int) (hash >>> 63);
    }

    private static void drawAxis(PixelRect bounds, MapViewState view,
                                 int orientation, boolean constantX, double spacing, double extent, double detail,
                                 GuiQuadBatch flatBatch, Map<Integer, StrokeBuffer> isoStrokes) {
        double center = constantX ? view.centerX : view.centerZ;
        double first = Math.ceil((center - extent) / spacing);
        int count = (int) Math.ceil(2 * extent / spacing) + 1;
        for (int i = 0; i < count; i++) {
            double index = first + i;
            double coordinate = index * spacing;
            int fineAlpha = index % 4 == 0 ? MAJOR_ALPHA : MINOR_ALPHA;
            int coarseAlpha = index % 8 == 0 ? MAJOR_ALPHA : index % 2 == 0 ? MINOR_ALPHA : 0;
            int alpha = (int) Math.round(coarseAlpha + (fineAlpha - coarseAlpha) * detail);
            if (alpha == 0) continue;
            int color = alpha << 24 | INK;
            if (view.isometric) {
                double[] start = constantX ? MapWidgets.project(bounds, view, coordinate, view.centerZ - extent, MapProjection.REFERENCE_Y, orientation)
                        : MapWidgets.project(bounds, view, view.centerX - extent, coordinate, MapProjection.REFERENCE_Y, orientation);
                double[] end = constantX ? MapWidgets.project(bounds, view, coordinate, view.centerZ + extent, MapProjection.REFERENCE_Y, orientation)
                        : MapWidgets.project(bounds, view, view.centerX + extent, coordinate, MapProjection.REFERENCE_Y, orientation);
                drawProjectedLine(bounds, start, end, isoStrokes.computeIfAbsent(color, ignored -> new StrokeBuffer()));
            } else if (constantX) {
                int x = (int) Math.round(bounds.x() + bounds.width() / 2.0 + (coordinate - center) * view.zoom);
                flatBatch.rect(x, bounds.y(), 1, bounds.height(), color);
            } else {
                int y = (int) Math.round(bounds.y() + bounds.height() / 2.0 + (coordinate - center) * view.zoom);
                flatBatch.rect(bounds.x(), y, bounds.width(), 1, color);
            }
        }
    }

    private static void drawProjectedLine(PixelRect bounds, double[] start, double[] end, StrokeBuffer out) {
        // Both projected axes have a 2:1 slope. Snap the intercept once so neighbouring stamps
        // share the same two-pixels-across, one-pixel-up staircase at every zoom.
        boolean descends = (end[0] > start[0]) == (end[1] > start[1]);
        int direction = descends ? 1 : -1;
        double yAtLeft = start[1] + direction * .5 * (bounds.x() - start[0]);
        int intercept = (int) Math.round(2 * direction * yAtLeft);
        int x = bounds.x() - Math.floorMod(intercept, 2);
        int y = direction * Math.floorDiv(intercept, 2);
        int top = descends ? y : y - STROKE_HEIGHT + 1;
        float v = descends ? 0 : .5f;
        for (; x < bounds.right(); x += STROKE_WIDTH, top += direction * STROKE_HEIGHT) {
            if (top < bounds.bottom() && top + STROKE_HEIGHT > bounds.y()) {
                out.add(x, top, STROKE_WIDTH, STROKE_HEIGHT, 0, v, 1, v + .5f);
            }
        }
    }
}
