package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import dev.fallacy.lib.ui.widget.WidgetContext;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.core.MapProjection;
import moe.liar.yangworldmap.core.Route;
import moe.liar.yangworldmap.core.Waypoint;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Flat/isometric grid, slime chunks, border, routes, track polyline, claims, measurement, and selection overlays. */
final class MapTrackOverlay {
    private MapTrackOverlay() {}

    static void fillRectOutline(GuiQuadBatch batch, PixelRect clip, int x0, int y0, int x1, int y1, int fillColor, int outlineColor) {
        int left = Math.max(clip.x(), x0);
        int top = Math.max(clip.y(), y0);
        int right = Math.min(clip.right(), x1);
        int bottom = Math.min(clip.bottom(), y1);
        if (right <= left || bottom <= top) return;
        if (fillColor != 0) batch.rect(left, top, right - left, bottom - top, fillColor);
        if (outlineColor != 0 && (right - left) >= 2 && (bottom - top) >= 2) {
            if (y0 >= clip.y() && y0 < clip.bottom()) batch.rect(left, y0, right - left, 1, outlineColor);
            if (y1 - 1 >= clip.y() && y1 - 1 < clip.bottom()) batch.rect(left, y1 - 1, right - left, 1, outlineColor);
            if (x0 >= clip.x() && x0 < clip.right()) batch.rect(x0, top, 1, bottom - top, outlineColor);
            if (x1 - 1 >= clip.x() && x1 - 1 < clip.right()) batch.rect(x1 - 1, top, 1, bottom - top, outlineColor);
        }
    }

    static void drawProjectedBox(GuiQuadBatch batch, PixelRect b, MapViewState s, double minX, double minZ, double maxX, double maxZ, double y, int color) {
        double[] c00 = MapWidgets.project(b, s, minX, minZ, y);
        double[] c10 = MapWidgets.project(b, s, maxX, minZ, y);
        double[] c11 = MapWidgets.project(b, s, maxX, maxZ, y);
        double[] c01 = MapWidgets.project(b, s, minX, maxZ, y);
        batch.line(b, c00[0], c00[1], c10[0], c10[1], color);
        batch.line(b, c10[0], c10[1], c11[0], c11[1], color);
        batch.line(b, c11[0], c11[1], c01[0], c01[1], color);
        batch.line(b, c01[0], c01[1], c00[0], c00[1], color);
    }

    static void grid(GuiQuadBatch batch, PixelRect b, MapViewState s, int spacing, int color) {
        if (spacing * s.zoom < 5) return;
        double left = s.centerX - b.width() / 2.0 / s.zoom;
        double right = s.centerX + b.width() / 2.0 / s.zoom;
        double top = s.centerZ - b.height() / 2.0 / s.zoom;
        double bottom = s.centerZ + b.height() / 2.0 / s.zoom;
        for (double x = Math.ceil(left / spacing) * spacing; x <= right; x += spacing) {
            batch.rect(MapWidgets.ir(MapWidgets.cx(b) + (x - s.centerX) * s.zoom), b.y(), 1, b.height(), color);
        }
        for (double z = Math.ceil(top / spacing) * spacing; z <= bottom; z += spacing) {
            batch.rect(b.x(), MapWidgets.ir(MapWidgets.cy(b) + (z - s.centerZ) * s.zoom), b.width(), 1, color);
        }
    }

    static double[] flatViewBounds(PixelRect b, MapViewState s, double pad) {
        double hw = b.width() / 2.0 / s.zoom + pad;
        double hh = b.height() / 2.0 / s.zoom + pad;
        return new double[]{s.centerX - hw, s.centerX + hw, s.centerZ - hh, s.centerZ + hh};
    }

    static void renderIsoOverlays(GuiQuadBatch batch, PixelRect b, MapClient m, MapViewState s, String d) {
        if ((s.chunkGrid || MapWidgets.bool(m, "worldmap.chunkGrid", d)) && 16 * s.zoom >= 6) {
            int centerCx = Math.floorDiv(MapWidgets.floor(s.centerX), 16);
            int centerCz = Math.floorDiv(MapWidgets.floor(s.centerZ), 16);
            int span = Math.min(24, Math.max(4, (int) Math.ceil((b.width() + b.height()) / (32.0 * s.zoom)) + 2));
            int minX = (centerCx - span) * 16, maxX = (centerCx + span + 1) * 16;
            int minZ = (centerCz - span) * 16, maxZ = (centerCz + span + 1) * 16;
            for (int cx = centerCx - span; cx <= centerCx + span + 1; cx++) {
                double[] a = MapWidgets.project(b, s, cx * 16, minZ, MapProjection.REFERENCE_Y);
                double[] z = MapWidgets.project(b, s, cx * 16, maxZ, MapProjection.REFERENCE_Y);
                batch.line(b, a[0], a[1], z[0], z[1], 0x44666666);
            }
            for (int cz = centerCz - span; cz <= centerCz + span + 1; cz++) {
                double[] a = MapWidgets.project(b, s, minX, cz * 16, MapProjection.REFERENCE_Y);
                double[] z = MapWidgets.project(b, s, maxX, cz * 16, MapProjection.REFERENCE_Y);
                batch.line(b, a[0], a[1], z[0], z[1], 0x44666666);
            }
        }
        if (s.showRoutes && MapWidgets.bool(m, "navigation.routes", d)) {
            List<Route> routes = new ArrayList<>(m.routes());
            routes.addAll(s.routes);
            for (Route route : routes) {
                for (int i = 1; i < route.points.size(); i++) {
                    Waypoint a = route.points.get(i - 1);
                    Waypoint p = route.points.get(i);
                    if (Objects.equals(a.dimension, d) && Objects.equals(p.dimension, d)) {
                        double[] aa = MapWidgets.point(b, s, a.x, a.z, a.y);
                        double[] pp = MapWidgets.point(b, s, p.x, p.z, p.y);
                        batch.line(b, aa[0], aa[1], pp[0], pp[1], 0xfff0c050);
                    }
                }
            }
        }
        if (s.showTrack && MapWidgets.bool(m, "navigation.track", d)) {
            double pad = (b.width() * 0.5 + b.height()) / Math.max(0.01, s.zoom) + 64.0;
            double vMinX = s.centerX - pad, vMaxX = s.centerX + pad;
            double vMinZ = s.centerZ - pad, vMaxZ = s.centerZ + pad;
            for (var segment : m.track().segments) {
                int n = segment.size();
                for (int i = 1; i < n; i++) {
                    var prev = segment.get(i - 1);
                    var cur = segment.get(i);
                    if (!Objects.equals(prev.dimension(), d) || !Objects.equals(cur.dimension(), d)) continue;
                    if (Math.max(prev.x(), cur.x()) < vMinX || Math.min(prev.x(), cur.x()) > vMaxX
                            || Math.max(prev.z(), cur.z()) < vMinZ || Math.min(prev.z(), cur.z()) > vMaxZ) continue;
                    double[] a = MapWidgets.point(b, s, prev.x(), prev.z(), prev.y());
                    double[] p = MapWidgets.point(b, s, cur.x(), cur.z(), cur.y());
                    if (Math.hypot(p[0] - a[0], p[1] - a[1]) >= 2.0 || i == n - 1) {
                        batch.line(b, a[0], a[1], p[0], p[1], 0xff65c4ed);
                    }
                }
            }
        }
        if (s.showClaims) {
            for (var claim : m.claims()) {
                if (Objects.equals(claim.dimension(), d)) {
                    drawProjectedBox(batch, b, s, claim.minX(), claim.minZ(), claim.maxX() + 1, claim.maxZ() + 1, 64, MapWidgets.withAlpha(claim.color(), 220));
                }
            }
        }
    }

    static void renderFlatOverlays(GuiQuadBatch batch, UiRenderContext r, PixelRect b, MapClient m, MapViewState s, String d) {
        double cxCenter = MapWidgets.cx(b);
        double cyCenter = MapWidgets.cy(b);
        if (MapWidgets.bool(m, "layers.slimeChunks", d) && 16 * s.zoom >= 4) {
            Long seed = m.slimeSeed(d);
            if (seed != null) {
                int minCx = Math.floorDiv(MapWidgets.floor(s.centerX - b.width() / 2.0 / s.zoom), 16);
                int maxCx = Math.floorDiv(MapWidgets.floor(s.centerX + b.width() / 2.0 / s.zoom), 16);
                int minCz = Math.floorDiv(MapWidgets.floor(s.centerZ - b.height() / 2.0 / s.zoom), 16);
                int maxCz = Math.floorDiv(MapWidgets.floor(s.centerZ + b.height() / 2.0 / s.zoom), 16);
                if ((long) (maxCx - minCx + 1) * (long) (maxCz - minCz + 1) <= 4096) {
                    for (int cx = minCx; cx <= maxCx; cx++) {
                        for (int cz = minCz; cz <= maxCz; cz++) {
                            if (MapClient.isSlimeChunk(seed, cx, cz)) {
                                int x0 = MapWidgets.ir(cxCenter + (cx * 16 - s.centerX) * s.zoom);
                                int y0 = MapWidgets.ir(cyCenter + (cz * 16 - s.centerZ) * s.zoom);
                                int x1 = MapWidgets.ir(cxCenter + ((cx + 1) * 16 - s.centerX) * s.zoom);
                                int y1 = MapWidgets.ir(cyCenter + ((cz + 1) * 16 - s.centerZ) * s.zoom);
                                fillRectOutline(batch, b, x0, y0, x1, y1, 0x3839d353, 0);
                            }
                        }
                    }
                }
            }
        }
        if (s.chunkGrid || MapWidgets.bool(m, "worldmap.chunkGrid", d)) grid(batch, b, s, 16, 0x66555555);
        if (s.regionGrid || MapWidgets.bool(m, "worldmap.regionGrid", d)) grid(batch, b, s, 512, 0x99ffffff);
        if (Objects.equals(d, m.dimension()) && Minecraft.getInstance().level != null) {
            var border = Minecraft.getInstance().level.getWorldBorder();
            double left = cxCenter + (border.getMinX() - s.centerX) * s.zoom;
            double right = cxCenter + (border.getMaxX() - s.centerX) * s.zoom;
            double top = cyCenter + (border.getMinZ() - s.centerZ) * s.zoom;
            double bottom = cyCenter + (border.getMaxZ() - s.centerZ) * s.zoom;
            if (left >= b.x() && left < b.right()) batch.rect(MapWidgets.ir(left), b.y(), 1, b.height(), 0xffff6666);
            if (right >= b.x() && right < b.right()) batch.rect(MapWidgets.ir(right), b.y(), 1, b.height(), 0xffff6666);
            if (top >= b.y() && top < b.bottom()) batch.rect(b.x(), MapWidgets.ir(top), b.width(), 1, 0xffff6666);
            if (bottom >= b.y() && bottom < b.bottom()) batch.rect(b.x(), MapWidgets.ir(bottom), b.width(), 1, 0xffff6666);
        }
        List<Route> routes = new ArrayList<>(m.routes());
        routes.addAll(s.routes);
        if (s.showRoutes && MapWidgets.bool(m, "navigation.routes", d)) {
            for (Route route : routes) {
                for (int i = 1; i < route.points.size(); i++) {
                    Waypoint a = route.points.get(i - 1);
                    Waypoint p = route.points.get(i);
                    if (Objects.equals(a.dimension, d) && Objects.equals(p.dimension, d)) {
                        double[] aa = MapWidgets.point(b, s, a.x, a.z, a.y);
                        double[] pp = MapWidgets.point(b, s, p.x, p.z, p.y);
                        batch.line(b, aa[0], aa[1], pp[0], pp[1], 0xfff0c050);
                    }
                }
            }
        }
        if (s.showTrack && MapWidgets.bool(m, "navigation.track", d)) {
            double[] vb = flatViewBounds(b, s, 32.0 / Math.max(0.01, s.zoom));
            TrackCursor cur = new TrackCursor();
            TrackLineSink sink = (x0, y0, x1, y1) -> batch.line(b, x0, y0, x1, y1, 0xff65c4ed);
            for (var segment : m.track().segments) {
                int n = segment.size();
                if (n < 2) continue;
                cur.reset();
                for (int i = 0; i < n; i++) {
                    var p = segment.get(i);
                    emitTrackSegment(cur, Objects.equals(p.dimension(), d), i == n - 1,
                            p.x(), p.z(), vb[0], vb[1], vb[2], vb[3], 2.0,
                            s.centerX, s.centerZ, s.zoom, cxCenter, cyCenter, sink);
                }
            }
        }
        if (s.showClaims) {
            double[] vb = flatViewBounds(b, s, 0);
            for (var claim : m.claims()) {
                if (!Objects.equals(claim.dimension(), d)) continue;
                if (claim.maxX() + 1 < vb[0] || claim.minX() > vb[1] || claim.maxZ() + 1 < vb[2] || claim.minZ() > vb[3]) continue;
                int x0 = MapWidgets.ir(cxCenter + (claim.minX() - s.centerX) * s.zoom);
                int y0 = MapWidgets.ir(cyCenter + (claim.minZ() - s.centerZ) * s.zoom);
                int x1 = MapWidgets.ir(cxCenter + (claim.maxX() + 1 - s.centerX) * s.zoom);
                int y1 = MapWidgets.ir(cyCenter + (claim.maxZ() + 1 - s.centerZ) * s.zoom);
                fillRectOutline(batch, b, x0, y0, x1, y1, MapWidgets.withAlpha(claim.color(), 48), MapWidgets.withAlpha(claim.color(), 210));
                if (x1 - x0 >= 48 && y1 - y0 >= 16 && claim.label() != null && !claim.label().isBlank()) {
                    double lx = Math.max(b.x() + 4, x0 + 2);
                    double ly = Math.max(b.y() + 6, y0 + 8);
                    String label = claim.label();
                    int color = MapWidgets.withAlpha(claim.color(), 255);
                    batch.defer(() -> MapOverlayRenderer.drawMapLabel(r, b, lx, ly, label, color));
                }
            }
        }
    }

    @FunctionalInterface
    interface TrackLineSink {
        void line(double x0, double y0, double x1, double y1);
    }

    static final class TrackCursor {
        boolean hasPrev;
        boolean prevVisible;
        double lastWorldX, lastWorldZ;
        double lastDrawnX = Double.NaN, lastDrawnY = Double.NaN;

        void reset() {
            hasPrev = false;
            prevVisible = false;
            lastDrawnX = Double.NaN;
            lastDrawnY = Double.NaN;
        }
    }

    static void emitTrackSegment(TrackCursor cur, boolean sameDim, boolean isLast,
                                 double px, double pz,
                                 double viewMinX, double viewMaxX, double viewMinZ, double viewMaxZ,
                                 double minSegPx, double centerX, double centerZ, double zoom,
                                 double cxCenter, double cyCenter, TrackLineSink sink) {
        if (!sameDim) {
            cur.reset();
            return;
        }
        boolean inView = px >= viewMinX && px <= viewMaxX && pz >= viewMinZ && pz <= viewMaxZ;
        double sx = cxCenter + (px - centerX) * zoom;
        double sy = cyCenter + (pz - centerZ) * zoom;
        if (!cur.hasPrev) {
            if (inView) {
                cur.lastDrawnX = sx;
                cur.lastDrawnY = sy;
            }
            cur.hasPrev = true;
            cur.prevVisible = inView;
            cur.lastWorldX = px;
            cur.lastWorldZ = pz;
            return;
        }
        if (!inView && !cur.prevVisible) {
            boolean crosses = !(Math.max(cur.lastWorldX, px) < viewMinX || Math.min(cur.lastWorldX, px) > viewMaxX
                    || Math.max(cur.lastWorldZ, pz) < viewMinZ || Math.min(cur.lastWorldZ, pz) > viewMaxZ);
            if (crosses) {
                double psx = cxCenter + (cur.lastWorldX - centerX) * zoom;
                double psy = cyCenter + (cur.lastWorldZ - centerZ) * zoom;
                sink.line(psx, psy, sx, sy);
            }
            cur.lastDrawnX = Double.NaN;
            cur.lastDrawnY = Double.NaN;
        } else if (!cur.prevVisible) {
            double psx = cxCenter + (cur.lastWorldX - centerX) * zoom;
            double psy = cyCenter + (cur.lastWorldZ - centerZ) * zoom;
            sink.line(psx, psy, sx, sy);
            cur.lastDrawnX = sx;
            cur.lastDrawnY = sy;
        } else {
            boolean isEnd = isLast || !inView;
            if (Double.isNaN(cur.lastDrawnX)) {
                cur.lastDrawnX = cxCenter + (cur.lastWorldX - centerX) * zoom;
                cur.lastDrawnY = cyCenter + (cur.lastWorldZ - centerZ) * zoom;
            }
            if (isEnd || Math.hypot(sx - cur.lastDrawnX, sy - cur.lastDrawnY) >= minSegPx) {
                sink.line(cur.lastDrawnX, cur.lastDrawnY, sx, sy);
                if (inView) {
                    cur.lastDrawnX = sx;
                    cur.lastDrawnY = sy;
                } else {
                    cur.lastDrawnX = Double.NaN;
                    cur.lastDrawnY = Double.NaN;
                }
            }
        }
        cur.prevVisible = inView;
        cur.lastWorldX = px;
        cur.lastWorldZ = pz;
    }

    static void renderMeasurement(GuiQuadBatch batch, UiRenderContext r, PixelRect b, MapViewState s, String d) {
        if (s.measurement.isEmpty()) return;
        double totalH = 0;
        double[] lastScreen = null;
        Waypoint prev = null;
        for (Waypoint w : s.measurement) {
            if (!Objects.equals(w.dimension, d)) {
                prev = null;
                continue;
            }
            if (prev != null) {
                totalH += Math.hypot(w.x - prev.x, w.z - prev.z);
                double[] aa = MapWidgets.point(b, s, prev.x, prev.z, prev.y);
                double[] pp = MapWidgets.point(b, s, w.x, w.z, w.y);
                batch.line(b, aa[0], aa[1], pp[0], pp[1], 0xff4ee2ec);
            }
            double[] pt = MapWidgets.point(b, s, w.x, w.z, w.y);
            if (b.contains(pt[0], pt[1])) batch.dot(pt[0], pt[1], 5, 0xff4ee2ec);
            lastScreen = pt;
            prev = w;
        }
        if (lastScreen != null && s.measurement.size() >= 2 && b.contains(lastScreen[0], lastScreen[1])) {
            double lx = lastScreen[0], ly = lastScreen[1];
            String text = String.format(Locale.ROOT, "%.1f m", totalH);
            batch.defer(() -> MapOverlayRenderer.drawMapLabel(r, b, lx, ly, text, 0xff4ee2ec));
        }
    }

    static void renderChunkSelection(GuiQuadBatch batch, UiRenderContext r, PixelRect b, MapViewState s, String d) {
        if (!s.hasChunkSelection(d)) return;
        int minX = s.selectionMinChunkX * 16;
        int minZ = s.selectionMinChunkZ * 16;
        int maxX = (s.selectionMaxChunkX + 1) * 16;
        int maxZ = (s.selectionMaxChunkZ + 1) * 16;
        if (!s.isometric) {
            int x0 = MapWidgets.ir(MapWidgets.cx(b) + (minX - s.centerX) * s.zoom);
            int y0 = MapWidgets.ir(MapWidgets.cy(b) + (minZ - s.centerZ) * s.zoom);
            int x1 = MapWidgets.ir(MapWidgets.cx(b) + (maxX - s.centerX) * s.zoom);
            int y1 = MapWidgets.ir(MapWidgets.cy(b) + (maxZ - s.centerZ) * s.zoom);
            fillRectOutline(batch, b, x0, y0, x1, y1, 0x3858a6ff, 0xd858a6ff);
            int wChunks = s.selectionMaxChunkX - s.selectionMinChunkX + 1;
            int hChunks = s.selectionMaxChunkZ - s.selectionMinChunkZ + 1;
            String tag = Component.translatable("yangworldmap.ui.chunks_selected", s.selectedChunkCount(), wChunks, hChunks).getString();
            double lx = Math.max(b.x() + 4, x0 + 2), ly = Math.max(b.y() + 8, y0 + 8);
            batch.defer(() -> MapOverlayRenderer.drawMapLabel(r, b, lx, ly, tag, 0xff9ecbff));
        } else {
            double hy = s.cursorY != null ? s.cursorY : 64.0;
            drawProjectedBox(batch, b, s, minX, minZ, maxX, maxZ, hy, 0xd858a6ff);
        }
    }

    static void renderCursorHighlight(WidgetContext c, GuiQuadBatch batch, PixelRect b, MapViewState s, String d) {
        boolean lockedMenu = s.contextMenuOpen() && s.menuChunkX != null && s.menuChunkZ != null;
        Integer hlCx = lockedMenu
                ? s.menuChunkX
                : (!s.contextMenuOpen() && b.contains(c.mouseX(), c.mouseY()) && s.cursorX != null && s.cursorZ != null && Objects.equals(s.cursorDimension, d))
                        ? Math.floorDiv(MapWidgets.floor(s.cursorX), 16)
                        : null;
        Integer hlCz = lockedMenu ? s.menuChunkZ : hlCx != null ? Math.floorDiv(MapWidgets.floor(s.cursorZ), 16) : null;
        Integer hlBx = lockedMenu ? s.menuBlockX : hlCx != null ? MapWidgets.floor(s.cursorX) : null;
        Integer hlBz = lockedMenu ? s.menuBlockZ : hlCx != null ? MapWidgets.floor(s.cursorZ) : null;
        if (hlCx == null || hlCz == null) return;
        int cMinX = hlCx * 16;
        int cMinZ = hlCz * 16;
        int chunkFill = lockedMenu ? 0x38f2b33d : 0x22ffffff;
        int chunkOutline = lockedMenu ? 0xe8f2b33d : 0xaaffffff;
        if (!s.isometric) {
            if (16 * s.zoom >= 3) {
                int x0 = MapWidgets.ir(MapWidgets.cx(b) + (cMinX - s.centerX) * s.zoom);
                int y0 = MapWidgets.ir(MapWidgets.cy(b) + (cMinZ - s.centerZ) * s.zoom);
                int x1 = MapWidgets.ir(MapWidgets.cx(b) + (cMinX + 16 - s.centerX) * s.zoom);
                int y1 = MapWidgets.ir(MapWidgets.cy(b) + (cMinZ + 16 - s.centerZ) * s.zoom);
                fillRectOutline(batch, b, x0, y0, x1, y1, chunkFill, chunkOutline);
            }
            if (s.zoom >= 4.0 && hlBx != null && hlBz != null) {
                int bx0 = MapWidgets.ir(MapWidgets.cx(b) + (hlBx - s.centerX) * s.zoom);
                int by0 = MapWidgets.ir(MapWidgets.cy(b) + (hlBz - s.centerZ) * s.zoom);
                int bx1 = MapWidgets.ir(MapWidgets.cx(b) + (hlBx + 1 - s.centerX) * s.zoom);
                int by1 = MapWidgets.ir(MapWidgets.cy(b) + (hlBz + 1 - s.centerZ) * s.zoom);
                fillRectOutline(batch, b, bx0, by0, bx1, by1, 0, lockedMenu ? 0xffffd45a : 0xbbffd45a);
            }
        } else {
            double hy = s.cursorY != null ? s.cursorY : 64.0;
            drawProjectedBox(batch, b, s, cMinX, cMinZ, cMinX + 16, cMinZ + 16, hy, chunkOutline);
            if (s.zoom >= 4.0 && hlBx != null && hlBz != null) {
                drawProjectedBox(batch, b, s, hlBx, hlBz, hlBx + 1, hlBz + 1, hy, lockedMenu ? 0xffffd45a : 0xbbffd45a);
            }
        }
    }
}
