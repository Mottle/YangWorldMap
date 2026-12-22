package moe.liar.yangworldmap.client.render;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.Identifier;
import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fc;
import org.jspecify.annotations.Nullable;

/** Batches solid quads and lines into a single {@link GuiElementRenderState} to avoid MC 26.3 O(N^2) bounds checks. */
final class GuiQuadBatch {
    private static final int CIRCLE_STEPS = 64;
    private static final float[] CIRCLE_COS = new float[CIRCLE_STEPS + 1];
    private static final float[] CIRCLE_SIN = new float[CIRCLE_STEPS + 1];
    private static final int CLIP_POLY_SIDES = 24;
    private static final float[] CLIP_NX = new float[CLIP_POLY_SIDES];
    private static final float[] CLIP_NY = new float[CLIP_POLY_SIDES];
    private static final float CLIP_COS_HALF = (float) Math.cos(Math.PI / CLIP_POLY_SIDES);

    static {
        for (int i = 0; i < CIRCLE_STEPS; i++) {
            double a = (Math.PI * 2.0 * i) / CIRCLE_STEPS;
            CIRCLE_COS[i] = (float) Math.cos(a);
            CIRCLE_SIN[i] = (float) Math.sin(a);
        }
        CIRCLE_COS[CIRCLE_STEPS] = CIRCLE_COS[0];
        CIRCLE_SIN[CIRCLE_STEPS] = CIRCLE_SIN[0];
        for (int i = 0; i < CLIP_POLY_SIDES; i++) {
            double a = (Math.PI * 2.0 * i) / CLIP_POLY_SIDES;
            CLIP_NX[i] = (float) Math.cos(a);
            CLIP_NY[i] = (float) Math.sin(a);
        }
    }

    private float[] coords = new float[256];
    private int[] colors = new int[32];
    private final double[] clipRange = new double[2];
    private List<Runnable> deferred;
    private int quadCount;
    private float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY;
    private float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;

    boolean isEmpty() { return quadCount == 0; }
    int quadCount() { return quadCount; }
    float minX() { return minX; }
    float minY() { return minY; }
    float maxX() { return maxX; }
    float maxY() { return maxY; }

    void quad(float x0, float y0, float x1, float y1, float x2, float y2, float x3, float y3, int argb) {
        if ((argb >>> 24) == 0) return;
        ensureCapacity(quadCount + 1);
        int o = quadCount * 8;
        coords[o] = x0;     coords[o + 1] = y0;
        coords[o + 2] = x1; coords[o + 3] = y1;
        coords[o + 4] = x2; coords[o + 5] = y2;
        coords[o + 6] = x3; coords[o + 7] = y3;
        colors[quadCount++] = argb;
        minX = Math.min(minX, Math.min(Math.min(x0, x1), Math.min(x2, x3)));
        maxX = Math.max(maxX, Math.max(Math.max(x0, x1), Math.max(x2, x3)));
        minY = Math.min(minY, Math.min(Math.min(y0, y1), Math.min(y2, y3)));
        maxY = Math.max(maxY, Math.max(Math.max(y0, y1), Math.max(y2, y3)));
    }

    void rect(float x, float y, float w, float h, int argb) {
        if (w <= 0 || h <= 0 || (argb >>> 24) == 0) return;
        quad(x, y, x, y + h, x + w, y + h, x + w, y, argb);
    }

    void rectOutline(int x, int y, int w, int h, int thickness, int argb) {
        int t = Math.min(thickness, Math.min(w, h));
        if (t <= 0 || w <= 0 || h <= 0 || (argb >>> 24) == 0) return;
        rect(x, y, w, t, argb);
        if (h > t) rect(x, y + h - t, w, t, argb);
        if (h > t * 2) {
            rect(x, y + t, t, h - t * 2, argb);
            if (w > t) rect(x + w - t, y + t, t, h - t * 2, argb);
        }
    }

    void triangle(float x0, float y0, float x1, float y1, float x2, float y2, int argb) {
        if ((argb >>> 24) == 0
                || !Float.isFinite(x0) || !Float.isFinite(y0)
                || !Float.isFinite(x1) || !Float.isFinite(y1)
                || !Float.isFinite(x2) || !Float.isFinite(y2)) {
            return;
        }
        // Match rect() screen-space winding (negative cross product in Y-down coordinates).
        float cross = (x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0);
        if (cross > 0) {
            float tx = x1, ty = y1;
            x1 = x2; y1 = y2;
            x2 = tx; y2 = ty;
        }
        quad(x0, y0, x1, y1, x2, y2, x2, y2, argb);
    }

    void dot(double x, double y, int size, int argb) {
        if (!Double.isFinite(x) || !Double.isFinite(y)) return;
        double half = size * 0.5;
        rect((float) MapWidgets.snapPixel(x - half), (float) MapWidgets.snapPixel(y - half),
                size, size, MapWidgets.color(argb));
    }

    /** Emits a smooth filled disc using the precomputed 64-segment unit-circle LUT. */
    void disc(float cx, float cy, float radius, int argb) {
        if (radius <= 0 || (argb >>> 24) == 0) return;
        for (int i = 0; i < CIRCLE_STEPS; i += 2) {
            quad(cx, cy,
                    cx + CIRCLE_COS[i + 2] * radius, cy + CIRCLE_SIN[i + 2] * radius,
                    cx + CIRCLE_COS[i + 1] * radius, cy + CIRCLE_SIN[i + 1] * radius,
                    cx + CIRCLE_COS[i] * radius, cy + CIRCLE_SIN[i] * radius,
                    argb);
        }
    }

    /** Emits a smooth annular ring using the precomputed 64-segment unit-circle LUT. */
    void ring(float cx, float cy, float innerR, float outerR, int argb) {
        if (outerR <= innerR || outerR <= 0 || (argb >>> 24) == 0) return;
        float ir = Math.max(0.0f, innerR);
        for (int i = 0; i < CIRCLE_STEPS; i++) {
            float c0 = CIRCLE_COS[i], s0 = CIRCLE_SIN[i];
            float c1 = CIRCLE_COS[i + 1], s1 = CIRCLE_SIN[i + 1];
            quad(cx + c0 * ir, cy + s0 * ir,
                    cx + c1 * ir, cy + s1 * ir,
                    cx + c1 * outerR, cy + s1 * outerR,
                    cx + c0 * outerR, cy + s0 * outerR,
                    argb);
        }
    }

    /** Clips a convex quad against a circular disc via Sutherland-Hodgman against an inscribed 24-gon. */
    void quadInCircle(double cx, double cy, double radius,
                      float x0, float y0, float x1, float y1, float x2, float y2, float x3, float y3, int argb) {
        if (radius <= 0 || (argb >>> 24) == 0) return;
        double r2 = radius * radius;
        if (distSq(x0, y0, cx, cy) <= r2 && distSq(x1, y1, cx, cy) <= r2
                && distSq(x2, y2, cx, cy) <= r2 && distSq(x3, y3, cx, cy) <= r2) {
            quad(x0, y0, x1, y1, x2, y2, x3, y3, argb);
            return;
        }
        float minQx = Math.min(Math.min(x0, x1), Math.min(x2, x3));
        float maxQx = Math.max(Math.max(x0, x1), Math.max(x2, x3));
        float minQy = Math.min(Math.min(y0, y1), Math.min(y2, y3));
        float maxQy = Math.max(Math.max(y0, y1), Math.max(y2, y3));
        if (maxQx < cx - radius || minQx > cx + radius || maxQy < cy - radius || minQy > cy + radius) return;

        float[] px = new float[CLIP_POLY_SIDES + 8];
        float[] py = new float[CLIP_POLY_SIDES + 8];
        float[] ox = new float[CLIP_POLY_SIDES + 8];
        float[] oy = new float[CLIP_POLY_SIDES + 8];
        int n = 4;
        px[0] = (float) (x0 - cx); py[0] = (float) (y0 - cy);
        px[1] = (float) (x1 - cx); py[1] = (float) (y1 - cy);
        px[2] = (float) (x2 - cx); py[2] = (float) (y2 - cy);
        px[3] = (float) (x3 - cx); py[3] = (float) (y3 - cy);
        float limit = (float) radius * CLIP_COS_HALF;
        for (int side = 0; side < CLIP_POLY_SIDES && n > 0; side++) {
            float nx = CLIP_NX[side], ny = CLIP_NY[side];
            int outN = 0;
            float sx = px[n - 1], sy = py[n - 1];
            float sd = sx * nx + sy * ny - limit;
            for (int i = 0; i < n; i++) {
                float ex = px[i], ey = py[i];
                float ed = ex * nx + ey * ny - limit;
                boolean sIn = sd <= 0, eIn = ed <= 0;
                if (eIn) {
                    if (!sIn) {
                        float t = sd / (sd - ed);
                        ox[outN] = sx + (ex - sx) * t;
                        oy[outN] = sy + (ey - sy) * t;
                        outN++;
                    }
                    ox[outN] = ex;
                    oy[outN] = ey;
                    outN++;
                } else if (sIn) {
                    float t = sd / (sd - ed);
                    ox[outN] = sx + (ex - sx) * t;
                    oy[outN] = sy + (ey - sy) * t;
                    outN++;
                }
                sx = ex; sy = ey; sd = ed;
            }
            float[] tx = px; px = ox; ox = tx;
            float[] ty = py; py = oy; oy = ty;
            n = outN;
        }
        if (n < 3) return;
        float ax = (float) (px[0] + cx), ay = (float) (py[0] + cy);
        for (int i = 1; i + 1 < n; i++) {
            triangle(ax, ay,
                    (float) (px[i] + cx), (float) (py[i] + cy),
                    (float) (px[i + 1] + cx), (float) (py[i + 1] + cy),
                    argb);
        }
    }

    private static double distSq(double x, double y, double cx, double cy) {
        double dx = x - cx, dy = y - cy;
        return dx * dx + dy * dy;
    }

    void defer(Runnable task) {
        if (deferred == null) deferred = new ArrayList<>();
        deferred.add(task);
    }

    void flushAll(UiRenderContext r) {
        flush(r);
        if (deferred != null && !deferred.isEmpty()) {
            for (Runnable task : deferred) task.run();
            deferred.clear();
        }
    }

    private static boolean isFinite(double a, double b, double c, double d) {
        return Double.isFinite(a) && Double.isFinite(b) && Double.isFinite(c) && Double.isFinite(d);
    }

    private void emitLine(double x1, double y1, double x2, double y2, int argb) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double len = Math.hypot(dx, dy);
        if (len < 1e-4) {
            rect((float) (x1 - 0.5), (float) (y1 - 0.5), 1.0f, 1.0f, argb);
            return;
        }
        float nx = (float) (dy / len * 0.5);
        float ny = (float) (-dx / len * 0.5);
        float fx1 = (float) x1, fy1 = (float) y1, fx2 = (float) x2, fy2 = (float) y2;
        quad(fx1 + nx, fy1 + ny, fx1 - nx, fy1 - ny, fx2 - nx, fy2 - ny, fx2 + nx, fy2 + ny, argb);
    }

    void line(double x1, double y1, double x2, double y2, int argb) {
        if ((argb >>> 24) == 0 || !isFinite(x1, y1, x2, y2)) return;
        emitLine(x1, y1, x2, y2, argb);
    }

    /** Clips a line segment analytically against a circular disc and emits it. */
    void lineInCircle(double cx, double cy, double radius, double x1, double y1, double x2, double y2, int argb) {
        if (radius <= 0 || (argb >>> 24) == 0 || !isFinite(x1, y1, x2, y2)) return;
        double dx = x2 - x1, dy = y2 - y1;
        double fx = x1 - cx, fy = y1 - cy;
        double a = dx * dx + dy * dy;
        if (a < 1e-8) {
            if (fx * fx + fy * fy <= radius * radius) emitLine(x1, y1, x2, y2, argb);
            return;
        }
        double b = 2.0 * (fx * dx + fy * dy);
        double c = fx * fx + fy * fy - radius * radius;
        double disc = b * b - 4.0 * a * c;
        if (disc <= 0) return;
        double sqrtD = Math.sqrt(disc);
        double t0 = Math.max(0.0, (-b - sqrtD) / (2.0 * a));
        double t1 = Math.min(1.0, (-b + sqrtD) / (2.0 * a));
        if (t1 <= t0) return;
        emitLine(x1 + dx * t0, y1 + dy * t0, x1 + dx * t1, y1 + dy * t1, argb);
    }

    void line(PixelRect clip, double x1, double y1, double x2, double y2, int argb) {
        if ((argb >>> 24) == 0 || !isFinite(x1, y1, x2, y2)) return;
        double dx = x2 - x1;
        double dy = y2 - y1;
        clipRange[0] = 0;
        clipRange[1] = 1;
        if (!MapOverlayRenderer.clipLine(-dx, x1 - clip.x(), clipRange)
                || !MapOverlayRenderer.clipLine(dx, clip.right() - 1 - x1, clipRange)
                || !MapOverlayRenderer.clipLine(-dy, y1 - clip.y(), clipRange)
                || !MapOverlayRenderer.clipLine(dy, clip.bottom() - 1 - y1, clipRange)) {
            return;
        }
        emitLine(x1 + dx * clipRange[0], y1 + dy * clipRange[0],
                x1 + dx * clipRange[1], y1 + dy * clipRange[1], argb);
    }

    void flush(UiRenderContext r) {
        if (quadCount == 0) return;
        int count = quadCount;
        float x0 = minX, y0 = minY, x1 = maxX, y1 = maxY;
        quadCount = 0;
        minX = Float.POSITIVE_INFINITY;
        minY = Float.POSITIVE_INFINITY;
        maxX = Float.NEGATIVE_INFINITY;
        maxY = Float.NEGATIVE_INFINITY;

        GuiGraphicsExtractor graphics = r.graphics();
        if (graphics == null) return;
        int bx = (int) Math.floor(x0);
        int by = (int) Math.floor(y0);
        int bw = (int) Math.ceil(x1) - bx;
        int bh = (int) Math.ceil(y1) - by;
        if (bw <= 0 || bh <= 0) return;
        Matrix3x2f pose = new Matrix3x2f(graphics.pose());
        ScreenRectangle scissor = graphics.peekScissorStack();
        ScreenRectangle bounds = clippedBounds(pose, scissor, bx, by, bw, bh);
        if (bounds == null) return;
        graphics.submitGuiElementRenderState(new ColoredQuadsState(
                pose, scissor, bounds, Arrays.copyOf(coords, count * 8), Arrays.copyOf(colors, count), count));
    }

    private static @Nullable ScreenRectangle clippedBounds(Matrix3x2fc pose, @Nullable ScreenRectangle scissor,
                                                           int x, int y, int w, int h) {
        ScreenRectangle bounds = new ScreenRectangle(x, y, w, h).transformMaxBounds(pose);
        return scissor != null ? scissor.intersection(bounds) : bounds;
    }

    private void ensureCapacity(int needed) {
        if (needed <= colors.length) return;
        int cap = Math.max(needed, colors.length * 2);
        coords = Arrays.copyOf(coords, cap * 8);
        colors = Arrays.copyOf(colors, cap);
    }

    /** UV mapping parameters for {@link #submitTexturedBands}. */
    record BandUv(double cx, double cy, double baseU, double baseV, double uvScale, float cosA, float sinA) {}

    private static boolean submitTextured(UiRenderContext r, Identifier textureId,
                                          int bx, int by, int bw, int bh,
                                          float[] verts, int quadCount, int tint) {
        if (bw <= 0 || bh <= 0 || quadCount <= 0 || (tint >>> 24) == 0) return true;
        GuiGraphicsExtractor graphics = r.graphics();
        Minecraft mc = Minecraft.getInstance();
        if (graphics == null || mc == null || textureId == null) return false;
        AbstractTexture tex = mc.getTextureManager().getTexture(textureId);
        if (tex == null) return false;
        GpuTextureView view;
        try {
            view = tex.getTextureView();
        } catch (IllegalStateException ex) {
            return false;
        }
        GpuSampler sampler = tex.getSampler();
        if (sampler == null) return false;

        Matrix3x2f pose = new Matrix3x2f(graphics.pose());
        ScreenRectangle scissor = graphics.peekScissorStack();
        ScreenRectangle bounds = clippedBounds(pose, scissor, bx, by, bw, bh);
        if (bounds == null) return true;

        graphics.submitGuiElementRenderState(new TexturedQuadsState(
                TextureSetup.singleTexture(view, sampler),
                pose, scissor, bounds, verts, quadCount, tint));
        return true;
    }

    /** Submits a pre-built batch of textured quads as one {@link GuiElementRenderState}. */
    static boolean submitTexturedQuads(UiRenderContext r, Identifier textureId, PixelRect boundsRect,
                                       float[] verts, int quadCount, int tint) {
        return submitTextured(r, textureId,
                boundsRect.x(), boundsRect.y(), boundsRect.width(), boundsRect.height(),
                verts, quadCount, tint);
    }

    /** Submits a single textured quad with exact float screen coordinates (no integer rounding jitter). */
    static boolean submitTexturedQuad(UiRenderContext r, Identifier textureId,
                                      float x0, float y0, float x1, float y1,
                                      float u0, float v0, float u1, float v1, int tint) {
        if (x1 <= x0 || y1 <= y0 || (tint >>> 24) == 0) return true;
        int bx = (int) Math.floor(x0);
        int by = (int) Math.floor(y0);
        float[] verts = new float[]{
                x0, y0, u0, v0,
                x0, y1, u0, v1,
                x1, y1, u1, v1,
                x1, y0, u1, v0
        };
        return submitTextured(r, textureId, bx, by, (int) Math.ceil(x1) - bx, (int) Math.ceil(y1) - by, verts, 1, tint);
    }

    /** Submits a 1- or 2-layer textured quad (e.g., entity head + hat overlay) with exact float screen coordinates. */
    static boolean submitTexturedLayers(UiRenderContext r, Identifier textureId,
                                        float x0, float y0, float x1, float y1,
                                        float u0, float v0, float u1, float v1,
                                        boolean hasOverlay, float ou0, float ov0, float ou1, float ov1,
                                        int tint) {
        if (x1 <= x0 || y1 <= y0 || (tint >>> 24) == 0) return true;
        int bx = (int) Math.floor(x0);
        int by = (int) Math.floor(y0);
        int bw = (int) Math.ceil(x1) - bx;
        int bh = (int) Math.ceil(y1) - by;
        int quads = hasOverlay ? 2 : 1;
        float[] verts = hasOverlay
                ? new float[]{
                        x0, y0, u0, v0, x0, y1, u0, v1, x1, y1, u1, v1, x1, y0, u1, v0,
                        x0, y0, ou0, ov0, x0, y1, ou0, ov1, x1, y1, ou1, ov1, x1, y0, ou1, ov0
                }
                : new float[]{
                        x0, y0, u0, v0, x0, y1, u0, v1, x1, y1, u1, v1, x1, y0, u1, v0
                };
        return submitTextured(r, textureId, bx, by, bw, bh, verts, quads, tint);
    }

    /** Submits all horizontal circle bands of a (possibly rotated) texture as one {@link GuiElementRenderState}. */
    static boolean submitTexturedBands(UiRenderContext r, Identifier textureId, PixelRect boundsRect,
                                         int[] bandRects, int bandCount, BandUv uv, int tint) {
        if (bandCount <= 0 || (tint >>> 24) == 0) return true;
        float[] verts = new float[bandCount * 16];
        for (int i = 0; i < bandCount; i++) {
            int bi = i * 4;
            int bx = bandRects[bi], by = bandRects[bi + 1], bw = bandRects[bi + 2], bh = bandRects[bi + 3];
            float x0 = bx, y0 = by, x1 = bx + bw, y1 = by + bh;
            int vo = i * 16;
            putTexturedVertex(verts, vo,      x0, y0, uv);
            putTexturedVertex(verts, vo + 4,  x0, y1, uv);
            putTexturedVertex(verts, vo + 8,  x1, y1, uv);
            putTexturedVertex(verts, vo + 12, x1, y0, uv);
        }
        return submitTextured(r, textureId,
                boundsRect.x(), boundsRect.y(), boundsRect.width(), boundsRect.height(),
                verts, bandCount, tint);
    }

    /** Submits a smooth circular textured disc as one {@link GuiElementRenderState} using the precomputed LUT. */
    static boolean submitTexturedDisc(UiRenderContext r, Identifier textureId, PixelRect boundsRect,
                                      float cx, float cy, float radius, BandUv uv, int tint) {
        if (radius <= 0 || (tint >>> 24) == 0) return true;
        int pairs = CIRCLE_STEPS / 2;
        float[] verts = new float[pairs * 16];
        for (int p = 0; p < pairs; p++) {
            int i = p * 2;
            int vo = p * 16;
            putTexturedVertex(verts, vo,      cx, cy, uv);
            putTexturedVertex(verts, vo + 4,  cx + CIRCLE_COS[i + 2] * radius, cy + CIRCLE_SIN[i + 2] * radius, uv);
            putTexturedVertex(verts, vo + 8,  cx + CIRCLE_COS[i + 1] * radius, cy + CIRCLE_SIN[i + 1] * radius, uv);
            putTexturedVertex(verts, vo + 12, cx + CIRCLE_COS[i] * radius, cy + CIRCLE_SIN[i] * radius, uv);
        }
        return submitTextured(r, textureId,
                boundsRect.x(), boundsRect.y(), boundsRect.width(), boundsRect.height(),
                verts, pairs, tint);
    }

    private static void putTexturedVertex(float[] verts, int offset, float sx, float sy, BandUv uv) {
        double dx = sx - uv.cx;
        double dy = sy - uv.cy;
        double mx = dx * uv.cosA + dy * uv.sinA;
        double my = -dx * uv.sinA + dy * uv.cosA;
        verts[offset] = sx;
        verts[offset + 1] = sy;
        verts[offset + 2] = (float) (uv.baseU + mx * uv.uvScale);
        verts[offset + 3] = (float) (uv.baseV + my * uv.uvScale);
    }

    private record ColoredQuadsState(
            Matrix3x2fc pose,
            @Nullable ScreenRectangle scissorArea,
            @Nullable ScreenRectangle bounds,
            float[] coords,
            int[] colors,
            int count
    ) implements GuiElementRenderState {
        @Override
        public void buildVertices(VertexConsumer vc) {
            for (int i = 0; i < count; i++) {
                int o = i * 8;
                int c = colors[i];
                vc.addVertexWith2DPose(pose, coords[o], coords[o + 1]).setColor(c);
                vc.addVertexWith2DPose(pose, coords[o + 2], coords[o + 3]).setColor(c);
                vc.addVertexWith2DPose(pose, coords[o + 4], coords[o + 5]).setColor(c);
                vc.addVertexWith2DPose(pose, coords[o + 6], coords[o + 7]).setColor(c);
            }
        }

        @Override public RenderPipeline pipeline() { return RenderPipelines.GUI; }
        @Override public TextureSetup textureSetup() { return TextureSetup.noTexture(); }
    }

    private record TexturedQuadsState(
            TextureSetup textureSetup,
            Matrix3x2fc pose,
            @Nullable ScreenRectangle scissorArea,
            @Nullable ScreenRectangle bounds,
            float[] verts,
            int count,
            int tint
    ) implements GuiElementRenderState {
        @Override
        public void buildVertices(VertexConsumer vc) {
            for (int i = 0; i < count; i++) {
                int o = i * 16;
                vc.addVertexWith2DPose(pose, verts[o], verts[o + 1]).setUv(verts[o + 2], verts[o + 3]).setColor(tint);
                vc.addVertexWith2DPose(pose, verts[o + 4], verts[o + 5]).setUv(verts[o + 6], verts[o + 7]).setColor(tint);
                vc.addVertexWith2DPose(pose, verts[o + 8], verts[o + 9]).setUv(verts[o + 10], verts[o + 11]).setColor(tint);
                vc.addVertexWith2DPose(pose, verts[o + 12], verts[o + 13]).setUv(verts[o + 14], verts[o + 15]).setColor(tint);
            }
        }

        @Override public RenderPipeline pipeline() { return RenderPipelines.GUI_TEXTURED; }
    }
}
