package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import java.lang.reflect.Proxy;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.state.gui.GuiRenderState;

/** Records the production renderer's clipped line geometry without waiting for terrain. */
public final class BackgroundZoomSmoke {
    private BackgroundZoomSmoke() {}

    public static void run() {
        var bounds = new PixelRect(17, 23, 480, 320);
        var graphics = new GuiGraphicsExtractor(Minecraft.getInstance(), new GuiRenderState(), 0, 0);
        var view = new MapViewState();
        // Both first tiles end 0.375 GUI pixels inside the canvas, where truncation used to leave a gap.
        var regressionBounds = new PixelRect(0, 0, 854, 480);
        view.setZoom(.5);
        view.center(853.25, 479.25);
        var edge = new Lines(regressionBounds, graphics);
        UnexploredMapBackground.render(edge.context(), regressionBounds, view);
        edge.checkPaperCoverage();

        for (boolean iso : new boolean[]{false, true}) {
            view.isometric = iso;
            for (int orientation = 0; orientation < (iso ? 4 : 1); orientation++) {
                view.orientation = orientation;
                // Sweep in both directions, including the exact grid spacing transitions.
                for (int step = 0; step <= 192; step++) {
                    int position = step <= 96 ? step : 192 - step;
                    view.zoom = .125 * Math.pow(256, position / 96.0);
                    view.centerX = 1.25;
                    view.centerZ = -3.75;
                    var drawing = new Lines(bounds, graphics);
                    UnexploredMapBackground.render(drawing.context(), bounds, view);
                    if (!drawing.first || !drawing.second)
                        throw new IllegalStateException("Background grid lost a visible axis: isometric=" + iso
                                + " orientation=" + orientation + " zoom=" + view.zoom);
                    drawing.checkPaperCoverage();
                }
            }
        }
    }

    private static final class Lines {
        final PixelRect bounds;
        final GuiGraphicsExtractor graphics;
        long paperArea;
        boolean first, second;

        Lines(PixelRect bounds, GuiGraphicsExtractor graphics) { this.bounds = bounds; this.graphics = graphics; }

        void checkPaperCoverage() {
            if (paperArea != (long) bounds.width() * bounds.height())
                throw new IllegalStateException("Paper tiles do not cover the canvas: " + paperArea + " in " + bounds);
        }

        UiRenderContext context() {
            return (UiRenderContext) Proxy.newProxyInstance(UiRenderContext.class.getClassLoader(),
                    new Class<?>[]{UiRenderContext.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "graphics": return graphics;
                            case "texture":
                                var paper = (PixelRect) args[1];
                                int w = Math.min(bounds.right(), paper.right()) - Math.max(bounds.x(), paper.x());
                                int h = Math.min(bounds.bottom(), paper.bottom()) - Math.max(bounds.y(), paper.y());
                                paperArea += (long) Math.max(0,w) * Math.max(0,h);
                                return null;
                            case "textureTinted":
                                var rect = (PixelRect) args[1];
                                boolean descends = (float) args[3] == 0;
                                if (rect.width() != 64 || rect.height() != 32)
                                    throw new IllegalStateException("Grid stroke is not at native pixel size");
                                if (((int) args[6] >>> 24) == 0) return null;
                                for (int i = 0; i < rect.width(); i += 2) {
                                    int py = rect.y() + (descends ? i / 2 : rect.height() - 1 - i / 2);
                                    if (bounds.contains(rect.x() + i, py) || bounds.contains(rect.x() + i + 1, py)) {
                                        if (descends) first = true; else second = true;
                                        break;
                                    }
                                }
                                return null;
                            case "fill":
                                if (args.length != 5) throw new IllegalStateException("Unexpected fill");
                                int x = (int) args[0], y = (int) args[1], width = (int) args[2], height = (int) args[3];
                                if (((int) args[4] >>> 24) == 0 || width <= 0 || height <= 0) return null;
                                if (x < bounds.right() && y < bounds.bottom() && x + width > bounds.x() && y + height > bounds.y()) {
                                    if (width == 1) first = true;
                                    if (height == 1) second = true;
                                }
                                return null;
                            default: throw new IllegalStateException("Unexpected render operation: " + method.getName());
                        }
                    });
        }
    }
}
