package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import moe.liar.yangworldmap.core.MapProjection;
import net.minecraft.resources.Identifier;

final class UnexploredMapBackground {
    private static final Identifier PAPER = Identifier.fromNamespaceAndPath("yangworldmap", "textures/gui/map_paper.png");
    private static final Identifier GRID_STROKES = Identifier.fromNamespaceAndPath("yangworldmap", "textures/gui/map_grid_strokes.png");
    private static final int STROKE_WIDTH = 64, STROKE_HEIGHT = STROKE_WIDTH / 2;
    private static final int PAPER_PERIOD = 768;
    // Four by four corner-matched pixel art tiles, each with a one-texel gutter.
    private static final int PAPER_TILE = 96, PAPER_STRIDE = PAPER_TILE + 2, PAPER_ATLAS = 4 * PAPER_STRIDE;
    private static final int INK = 0x765735;
    private static final int MAJOR_ALPHA = 66;
    private static final int MINOR_ALPHA = 38;
    private UnexploredMapBackground() {}

    static void render(UiRenderContext render, PixelRect bounds, MapViewState view) {
        render(render, bounds, view, view.orientation);
    }

    static void render(UiRenderContext render, PixelRect bounds, MapViewState view, int orientation) {
        drawPaper(render, bounds, view, orientation);
        drawGrid(render, bounds, view, orientation);
        render.graphics().nextStratum();
    }

    private static void drawGrid(UiRenderContext render, PixelRect bounds, MapViewState view, int orientation) {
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
            drawAxis(render, bounds, view, orientation, true, spacing, extent, detail);
            drawAxis(render, bounds, view, orientation, false, spacing, extent, detail);
        } else {
            drawAxis(render, bounds, view, orientation, true, spacing, halfWidth, detail);
            drawAxis(render, bounds, view, orientation, false, spacing, halfHeight, detail);
        }
    }

    private static void drawPaper(UiRenderContext render, PixelRect bounds, MapViewState view, int orientation) {
        double period = PAPER_PERIOD * view.zoom;
        // The projected world origin gives the paper the same motion as the terrain.
        double[] origin = view.isometric ? MapWidgets.project(bounds, view, 0, 0, MapProjection.REFERENCE_Y, orientation)
                : MapWidgets.point(bounds, view, 0, 0, MapProjection.REFERENCE_Y);
        long tileX = (long) Math.floor((bounds.x() - origin[0]) / period);
        long tileY = (long) Math.floor((bounds.y() - origin[1]) / period);
        double firstX = origin[0] + tileX * period;
        double firstY = origin[1] + tileY * period;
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
                render.texture(PAPER, new PixelRect(left, top, right - left, bottom - top),
                        u / (float) PAPER_ATLAS, v / (float) PAPER_ATLAS,
                        (u + PAPER_TILE) / (float) PAPER_ATLAS, (v + PAPER_TILE) / (float) PAPER_ATLAS);
                left = right;
            }
            top = bottom;
        }
    }

    private static int paperCorner(long x, long y) {
        long hash = x * 0x9e3779b97f4a7c15L + y * 0x632be59bd9b4e019L;
        hash = (hash ^ hash >>> 30) * 0xbf58476d1ce4e5b9L;
        hash = (hash ^ hash >>> 27) * 0x94d049bb133111ebL;
        return (int) (hash >>> 63);
    }

    private static void drawAxis(UiRenderContext render, PixelRect bounds, MapViewState view,
                                 int orientation, boolean constantX, double spacing, double extent, double detail) {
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
                drawProjectedLine(render, bounds, start, end, color);
            } else if (constantX) {
                int x = (int) Math.round(bounds.x() + bounds.width() / 2.0 + (coordinate - center) * view.zoom);
                render.fill(x, bounds.y(), 1, bounds.height(), color);
            } else {
                int y = (int) Math.round(bounds.y() + bounds.height() / 2.0 + (coordinate - center) * view.zoom);
                render.fill(bounds.x(), y, bounds.width(), 1, color);
            }
        }
    }

    private static void drawProjectedLine(UiRenderContext render, PixelRect bounds, double[] start, double[] end, int color) {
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
                render.textureTinted(GRID_STROKES, new PixelRect(x, top, STROKE_WIDTH, STROKE_HEIGHT), 0, v, 1, v + .5f, color);
            }
        }
    }
}
