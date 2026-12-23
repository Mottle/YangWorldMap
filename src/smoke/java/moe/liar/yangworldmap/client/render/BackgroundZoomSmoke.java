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
        var view = new MapViewState();
        var background = new UnexploredMapBackground();
        // Both first tiles end 0.375 GUI pixels inside the canvas, where truncation used to leave a gap.
        var regressionBounds = new PixelRect(0, 0, 854, 480);
        view.setZoom(.5);
        view.center(853.25, 479.25);
        var edge = new Lines(regressionBounds);
        edge.draw(background, view);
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
                    var drawing = new Lines(bounds);
                    drawing.draw(background, view);
                    var cached = background.geometry();
                    drawing.checkPaperCoverage();
                    drawing = new Lines(bounds);
                    drawing.draw(background, view);
                    if (cached != background.geometry()) throw new IllegalStateException("Unchanged background was rebuilt");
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
        long paperArea;
        boolean first, second;

        Lines(PixelRect bounds) { this.bounds = bounds; }

        void checkPaperCoverage() {
            if (paperArea != (long) bounds.width() * bounds.height())
                throw new IllegalStateException("Paper tiles do not cover the canvas: " + paperArea + " in " + bounds);
        }

        void draw(UnexploredMapBackground background, MapViewState view) {
            var states = new GuiRenderState();
            var graphics = new GuiGraphicsExtractor(Minecraft.getInstance(), states, 0, 0);
            var context = (UiRenderContext) Proxy.newProxyInstance(UiRenderContext.class.getClassLoader(),
                    new Class<?>[]{UiRenderContext.class}, (proxy, method, args) -> {
                        if (method.getName().equals("graphics")) return graphics;
                        throw new IllegalStateException("Unexpected render operation: " + method.getName());
                    });
            background.render(context, bounds, view);
            states.forEachElement(state -> {
                if (state instanceof GuiQuadBatch.TexturedQuadsState batch) {
                    float[] v = batch.verts();
                    for (int i = 0; i < batch.count() * 16; i += 16) {
                        var rect = new PixelRect((int)v[i], (int)v[i+1], (int)(v[i+8]-v[i]), (int)(v[i+9]-v[i+1]));
                        if (batch.tint() == 0xffffffff) {
                            int w = Math.min(bounds.right(), rect.right()) - Math.max(bounds.x(), rect.x());
                            int h = Math.min(bounds.bottom(), rect.bottom()) - Math.max(bounds.y(), rect.y());
                            paperArea += (long) Math.max(0,w) * Math.max(0,h);
                        } else if ((batch.tint() >>> 24) != 0) {
                            stroke(rect, v[i+3] == 0);
                        }
                    }
                } else if (state instanceof GuiQuadBatch.ColoredQuadsState batch) {
                    float[] v = batch.coords();
                    for (int i = 0; i < batch.count() * 8; i += 8) {
                        if (v[i] >= bounds.right() || v[i+1] >= bounds.bottom() || v[i+4] <= bounds.x() || v[i+5] <= bounds.y()) continue;
                        if (v[i+4] - v[i] == 1) first = true;
                        if (v[i+5] - v[i+1] == 1) second = true;
                    }
                }
            }, GuiRenderState.TraverseRange.ALL);
        }

        void stroke(PixelRect rect, boolean descends) {
            if (rect.width() != 64 || rect.height() != 32)
                throw new IllegalStateException("Grid stroke is not at native pixel size");
            for (int i = 0; i < rect.width(); i += 2) {
                int py = rect.y() + (descends ? i / 2 : rect.height() - 1 - i / 2);
                if (bounds.contains(rect.x() + i, py) || bounds.contains(rect.x() + i + 1, py)) {
                    if (descends) first = true; else second = true;
                    break;
                }
            }
        }
    }
}
