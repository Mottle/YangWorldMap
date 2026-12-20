package moe.liar.yangworldmap.client.render;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.cursor.CursorType;
import com.mojang.blaze3d.platform.cursor.CursorTypes;
import dev.fallacy.lib.ui.layout.LayoutKind;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.ClipShape;
import dev.fallacy.lib.ui.render.UiRenderContext;
import dev.fallacy.lib.ui.widget.WidgetContext;
import dev.fallacy.lib.ui.widget.WidgetType;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.MapKeys;
import moe.liar.yangworldmap.client.RadarContact;
import moe.liar.yangworldmap.client.ui.MinimapSizing;
import moe.liar.yangworldmap.core.Coordinates;
import moe.liar.yangworldmap.core.Waypoint;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Minimap HUD widgets: live minimap surface, info band, and interactive HUD layout preview. */
final class MinimapWidgets {
    private MinimapWidgets() {}

    /** Live minimap view (`yangworldmap:minimap_view`). */
    static final class Minimap implements WidgetType {
        private static MinimapCache sharedMinimapCache;

        static void closeSharedCache() {
            if (sharedMinimapCache != null) {
                sharedMinimapCache.close();
                sharedMinimapCache = null;
            }
        }

        @Override
        public String id() { return "yangworldmap:minimap_view"; }

        @Override
        public LayoutKind layoutKind() { return LayoutKind.LEAF; }

        @Override
        public void mounted(WidgetContext c) {
            MapViewState state = c.service(MapViewState.class);
            if (state != null && state.hudPreviewSetting == null && sharedMinimapCache != null) {
                c.putState("map.minimapCache", sharedMinimapCache);
            }
        }

        @Override
        public void unmounted(WidgetContext c) {
            if (c.state("map.minimapCache") instanceof MinimapCache cache) {
                if (cache == sharedMinimapCache) cache.unpin();
                else cache.close();
                c.putState("map.minimapCache", null);
            } else if (MapWidgets.state(c).hudPreviewSetting == null && sharedMinimapCache != null) {
                sharedMinimapCache.unpin();
            }
        }

        private void suspend(WidgetContext c, boolean liveHud) {
            if (c.state("map.minimapCache") instanceof MinimapCache cache) {
                if (cache == sharedMinimapCache) cache.unpin();
                else cache.close();
                c.putState("map.minimapCache", null);
            } else if (liveHud && sharedMinimapCache != null) {
                sharedMinimapCache.unpin();
            }
        }

        @Override
        public void render(WidgetContext c) {
            draw(c, c.bounds(), null);
        }

        private static int clampCoverage(MapClient m, String dimension, int coverage) {
            var limit = m.settings().effective("minimap.coverage", MapWidgets.instance(m), dimension);
            if (limit.locked()) return ((Number) limit.value()).intValue();
            if (limit.min() != null) coverage = Math.max(coverage, ((Number) limit.min()).intValue());
            if (limit.max() != null) coverage = Math.min(coverage, ((Number) limit.max()).intValue());
            if (!limit.allowed().isEmpty() && !limit.allowed().contains(coverage)) {
                coverage = ((Number) limit.allowed().get(0)).intValue();
            }
            return coverage;
        }

        /** Draws the live minimap into {@code b}; the layout editor reuses it at the draft position. */
        void draw(WidgetContext c, PixelRect b, Double opacity) {
            MapViewState view = MapWidgets.state(c);
            boolean liveHud = view.hudPreviewSetting == null && opacity == null;
            MapClient m = MapClient.get();
            if (m.terrain() == null || m.dimension() == null || !m.active()) {
                suspend(c, liveHud);
                return;
            }
            String d = m.dimension();
            int displayedLayer = m.minimapCaveMode() ? m.layer() : -1;
            if (!MapWidgets.bool(m, "minimap.enabled", d) || b.width() == 0 || b.height() == 0) {
                suspend(c, liveHud);
                return;
            }
            String activePreset = view.hudPreviewSetting == null
                    ? MapWidgets.text(m, "minimap.preset.active", d)
                    : (String) view.hudPreviewSetting.apply("minimap.preset.active");
            boolean usePreset = !"none".equals(activePreset);
            String preset = "minimap.preset." + activePreset + ".";
            String shapeKey = usePreset ? preset + "shape" : "minimap.shape";
            boolean circle = "circle".equals(view.hudPreviewSetting == null
                    ? MapWidgets.text(m, shapeKey, d)
                    : view.hudPreviewSetting.apply(shapeKey));
            UiRenderContext r = c.render();
            double chatOpacity = Minecraft.getInstance().gui.screen() instanceof ChatScreen
                    && "fade".equals(MapWidgets.text(m, "minimap.chatVisibility", d)) ? 0.35 : 1.0;
            double rawOpacity = opacity != null ? opacity : m.settings().decimal("minimap.opacity", MapWidgets.instance(m), d);
            int tint = ((int) Math.round(rawOpacity * chatOpacity * 255) << 24) | 0xffffff;
            int alpha = (tint >>> 24) & 0xff;
            if (view.disabledLayerKey(m, d, displayedLayer) != null) {
                suspend(c, liveHud);
                int bg = MapWidgets.withAlpha(0x14181e, Math.min(alpha, 180));
                if (circle) {
                    fillCircle(r, b, bg);
                } else {
                    r.fill(b, bg);
                }
                if (MapWidgets.bool(m, "minimap.showFrame", d)) frame(r, b, circle, alpha);
                Component msg = Component.translatable("yangworldmap.ui.disabled");
                r.text(msg, MapWidgets.ir(MapWidgets.cx(b)) - r.textWidth(msg) / 2,
                        MapWidgets.ir(MapWidgets.cy(b)) - r.fontHeight() / 2, MapWidgets.withAlpha(0xd0d6e0, alpha), true);
                return;
            }
            float partialTick = MapWidgets.partialTick(c);
            Coordinates.Position pos = m.currentPosition();
            if (Minecraft.getInstance().player != null) {
                var interpolated = Minecraft.getInstance().player.getPosition(partialTick);
                pos = new Coordinates.Position(interpolated.x, interpolated.y, interpolated.z, d);
            }
            String coverageKey = usePreset ? preset + "coverage" : "minimap.coverage";
            int coverage = view.hudPreviewSetting == null
                    ? MapWidgets.integer(m, coverageKey, d)
                    : ((Number) view.hudPreviewSetting.apply(coverageKey)).intValue();
            if (usePreset) coverage = clampCoverage(m, d, coverage);
            String enlargeMode = view.hudPreviewSetting == null
                    ? MapWidgets.text(m, "minimap.enlargeMode", d)
                    : (String) view.hudPreviewSetting.apply("minimap.enlargeMode");
            if (MapKeys.isHeld("enlarge") && "area".equals(enlargeMode)) {
                coverage = clampCoverage(m, d, Math.min(8192, coverage * 2));
            }
            double zoom = Math.min(b.width(), b.height()) / (double) Math.max(1, coverage);
            String rotateKey = usePreset ? preset + "rotate" : "minimap.rotate";
            boolean rotating = view.hudPreviewSetting == null
                    ? MapWidgets.bool(m, rotateKey, d)
                    : (Boolean) view.hudPreviewSetting.apply(rotateKey);
            if (usePreset) {
                var rotation = m.settings().effective("minimap.rotate", MapWidgets.instance(m), d);
                if (rotation.locked()) rotating = (Boolean) rotation.value();
                else if (!rotation.allowed().isEmpty() && !rotation.allowed().contains(rotating)) {
                    rotating = (Boolean) rotation.allowed().get(0);
                }
            }
            float angle = rotating && Minecraft.getInstance().player != null
                    ? (float) Math.toRadians(180 - Minecraft.getInstance().player.getViewYRot(partialTick))
                    : 0;
            MinimapCache cache;
            if (liveHud) {
                if (sharedMinimapCache == null) sharedMinimapCache = new MinimapCache();
                cache = sharedMinimapCache;
                c.putState("map.minimapCache", cache);
            } else {
                cache = (MinimapCache) c.state("map.minimapCache");
                if (cache == null) {
                    cache = new MinimapCache();
                    c.putState("map.minimapCache", cache);
                }
            }
            cache.update(m.terrain(), MapWidgets.instance(m), d, displayedLayer, pos.x(), pos.z(), coverage, MapWidgets.viewRequest(m, view, d, true));
            double cxCenter = MapWidgets.cx(b);
            double cyCenter = MapWidgets.cy(b);
            if (cache.texture() != null) {
                double unit = cache.step() * 1024.0;
                double baseU = pos.x() / unit - Math.floor(pos.x() / unit);
                double baseV = pos.z() / unit - Math.floor(pos.z() / unit);
                if (circle) {
                    Identifier tex = cache.texture();
                    int[] bandRects = new int[b.height() * 4];
                    int bandCount = collectCircleBands(b, bandRects);
                    var uv = new GuiQuadBatch.BandUv(cxCenter, cyCenter, baseU, baseV, 1.0 / (zoom * unit),
                            (float) Math.cos(angle), (float) Math.sin(angle));
                    if (!GuiQuadBatch.submitTexturedBands(r, tex, b, bandRects, bandCount, uv, tint)) {
                        MinimapBlit blit = minimapBlit(b, cxCenter, cyCenter, zoom, unit, baseU, baseV);
                        boolean rot = rotating;
                        for (int i = 0; i < bandCount; i++) {
                            int o = i * 4;
                            drawMinimapBand(r, tex, blit.mapRect, blit.u0, blit.v0, blit.u1, blit.v1,
                                    bandRects[o], bandRects[o + 1], bandRects[o + 2], bandRects[o + 3],
                                    rot, angle, cxCenter, cyCenter, tint);
                        }
                    }
                } else {
                    MinimapBlit blit = minimapBlit(b, cxCenter, cyCenter, zoom, unit, baseU, baseV);
                    r.pushClip(b);
                    if (rotating) r.pushRotation(angle, (float) cxCenter, (float) cyCenter);
                    r.textureTinted(cache.texture(), blit.mapRect, blit.u0, blit.v0, blit.u1, blit.v1, tint);
                    if (rotating) r.popTransform();
                    r.popClip();
                }
            } else {
                int bg = MapWidgets.withAlpha(0x161a20, Math.min(alpha, 180));
                if (circle) {
                    fillCircle(r, b, bg);
                } else {
                    r.fill(b, bg);
                }
            }
            boolean showNorth = MapWidgets.bool(m, "minimap.showNorth", d);
            double northAx = Math.sin(angle);
            double northAy = -Math.cos(angle);
            double northRadius = Math.min(b.width(), b.height()) / 2.0 - 6;
            if (!circle) northRadius /= Math.max(Math.abs(northAx), Math.abs(northAy));
            int northX = MapWidgets.ir(cxCenter + northAx * northRadius);
            int northY = MapWidgets.ir(cyCenter + northAy * northRadius);
            r.pushClip(b);
            GuiQuadBatch overlayBatch = new GuiQuadBatch();
            Waypoint target = MapWidgets.target(m, d);
            List<double[]> arrowPositions = new ArrayList<>();
            for (Waypoint w : MapOverlayRenderer.shownPoints(m, view, d, true)) {
                double dx = (w.x - pos.x()) * zoom;
                double dz = (w.z - pos.z()) * zoom;
                double px = dx * Math.cos(angle) - dz * Math.sin(angle);
                double py = dx * Math.sin(angle) + dz * Math.cos(angle);
                double limit = Math.min(b.width(), b.height()) / 2.0 - 5;
                double dist = circle ? Math.hypot(px, py) : Math.max(Math.abs(px), Math.abs(py));
                if (dist > limit) {
                    if (w == target ? !MapWidgets.bool(m, "minimap.showTargetArrow", d) : !MapWidgets.bool(m, "minimap.showAllWaypointArrows", d)) {
                        continue;
                    }
                    double direction = Math.atan2(py, px);
                    double ax = 0, ay = 0;
                    boolean placed = false;
                    double dirX = Math.cos(direction);
                    double dirY = Math.sin(direction);
                    for (int attempt = 0; attempt <= 50; attempt++) {
                        double a = direction + (attempt == 0 ? 0 : ((attempt + 1) / 2) * (attempt % 2 == 0 ? -1 : 1) * Math.PI / 180);
                        double vx = Math.cos(a);
                        double vy = Math.sin(a);
                        double radius = circle ? limit : limit / Math.max(Math.abs(vx), Math.abs(vy));
                        double candidateX = cxCenter + vx * radius;
                        double candidateY = cyCenter + vy * radius;
                        if (showNorth && Math.hypot(candidateX - northX, candidateY - northY) < 11) continue;
                        boolean collision = false;
                        for (double[] used : arrowPositions) {
                            if (Math.hypot(candidateX - used[0], candidateY - used[1]) < 10) {
                                collision = true;
                                break;
                            }
                        }
                        if (!collision) {
                            ax = candidateX;
                            ay = candidateY;
                            placed = true;
                            break;
                        }
                    }
                    if (!placed) continue;
                    arrowPositions.add(new double[]{ax, ay});
                    int ac = MapWidgets.withAlpha(w.color, alpha);
                    if (w == target) {
                        int shadow = MapWidgets.withAlpha(0x0b0d10, alpha);
                        overlayBatch.line(b, ax, ay + 1, ax - dirX * 8 - dirY * 4, ay - dirY * 8 + dirX * 4 + 1, shadow);
                        overlayBatch.line(b, ax, ay + 1, ax - dirX * 8 + dirY * 4, ay - dirY * 8 - dirX * 4 + 1, shadow);
                    }
                    overlayBatch.line(b, ax, ay, ax - dirX * 8 - dirY * 4, ay - dirY * 8 + dirX * 4, ac);
                    overlayBatch.line(b, ax, ay, ax - dirX * 8 + dirY * 4, ay - dirY * 8 - dirX * 4, ac);
                    continue;
                }
                MapOverlayRenderer.waypointMarker(overlayBatch, r, w, cxCenter + px, cyCenter + py, w == target ? 7 : 5, alpha);
                if (w.y != null && pos.y() != null && Math.abs(w.y - pos.y()) > 4) {
                    int direction = w.y > pos.y() ? -1 : 1;
                    overlayBatch.line(b, cxCenter + px + 5, cyCenter + py, cxCenter + px + 5, cyCenter + py + direction * 4, MapWidgets.withAlpha(w.color, alpha));
                }
            }
            if (view.showRadar) {
                for (RadarContact contact : m.radar(partialTick)) {
                    double dx = (contact.x() - pos.x()) * zoom;
                    double dz = (contact.z() - pos.z()) * zoom;
                    double px = dx * Math.cos(angle) - dz * Math.sin(angle);
                    double py = dx * Math.sin(angle) + dz * Math.cos(angle);
                    double limit = Math.min(b.width(), b.height()) / 2.0 - 3;
                    if ((circle ? Math.hypot(px, py) : Math.max(Math.abs(px), Math.abs(py))) <= limit) {
                        MapOverlayRenderer.radarMarker(overlayBatch, r, m, contact, cxCenter + px, cyCenter + py, pos.y(), d, alpha);
                    }
                }
            }
            if (view.showTeam && MapWidgets.bool(m, "player.teamPositions", d)) {
                for (var contact : m.teamPositions()) {
                    if (Objects.equals(d, contact.dimension()) && contact.expiresAt() > System.currentTimeMillis()) {
                        double dx = (contact.x() - pos.x()) * zoom;
                        double dz = (contact.z() - pos.z()) * zoom;
                        double px = dx * Math.cos(angle) - dz * Math.sin(angle);
                        double py = dx * Math.sin(angle) + dz * Math.cos(angle);
                        double limit = Math.min(b.width(), b.height()) / 2.0 - 3;
                        if ((circle ? Math.hypot(px, py) : Math.max(Math.abs(px), Math.abs(py))) <= limit) {
                            overlayBatch.dot(cxCenter + px, cyCenter + py, 4, MapWidgets.withAlpha(0x70d0ff, alpha));
                        }
                    }
                }
            }
            overlayBatch.flushAll(r);
            double playerYaw = rotating ? 180 : Minecraft.getInstance().player == null ? 0 : Minecraft.getInstance().player.getViewYRot(partialTick);
            MapOverlayRenderer.playerArrow(overlayBatch, b, cxCenter, cyCenter, playerYaw, alpha);
            overlayBatch.flush(r);
            r.popClip();
            if (MapWidgets.bool(m, "minimap.showFrame", d)) frame(r, b, circle, alpha);
            if (showNorth) {
                r.fill(northX - 5, northY - 5, 10, 10, (Math.min(alpha, 200) << 24) | 0x101318);
                Component n = Component.translatable("yangworldmap.ui.north");
                r.text(n, northX - r.textWidth(n) / 2 + 1, northY - 4, MapWidgets.withAlpha(0xff5555, alpha), true);
            }
        }

        private record MinimapBlit(PixelRect mapRect, float u0, float v0, float u1, float v1) {}

        private static MinimapBlit minimapBlit(PixelRect b, double cx, double cy, double zoom, double unit, double baseU, double baseV) {
            int side = (int) Math.ceil(Math.hypot(b.width(), b.height())) + 2;
            PixelRect mapRect = new PixelRect(MapWidgets.ir(cx - side / 2.0), MapWidgets.ir(cy - side / 2.0), side, side);
            double half = side / 2.0 / zoom;
            return new MinimapBlit(mapRect, (float) (baseU - half / unit), (float) (baseV - half / unit),
                    (float) (baseU + half / unit), (float) (baseV + half / unit));
        }

        private static int collectCircleBands(PixelRect b, int[] out) {
            int count = 0, runY = -1, runL = 0, runR = 0;
            for (int y = b.y(); y < b.bottom(); y++) {
                int[] chord = ClipShape.ELLIPSE.chord(b, y);
                if (chord == null || chord[1] <= chord[0]) {
                    if (runY >= 0) { count = putBand(out, count, runL, runY, runR - runL, y - runY); runY = -1; }
                    continue;
                }
                if (runY >= 0 && chord[0] == runL && chord[1] == runR) continue;
                if (runY >= 0) count = putBand(out, count, runL, runY, runR - runL, y - runY);
                runY = y; runL = chord[0]; runR = chord[1];
            }
            if (runY >= 0) count = putBand(out, count, runL, runY, runR - runL, b.bottom() - runY);
            return count;
        }

        private static int putBand(int[] out, int index, int x, int y, int w, int h) {
            int o = index * 4;
            out[o] = x; out[o + 1] = y; out[o + 2] = w; out[o + 3] = h;
            return index + 1;
        }

        private static void drawMinimapBand(UiRenderContext r, Identifier texture, PixelRect mapRect,
                                            float u0, float v0, float u1, float v1,
                                            int x, int y, int w, int h, boolean rotating, float angle, double cx, double cy, int tint) {
            r.pushClip(new PixelRect(x, y, w, h));
            if (rotating) r.pushRotation(angle, (float) cx, (float) cy);
            r.textureTinted(texture, mapRect, u0, v0, u1, v1, tint);
            if (rotating) r.popTransform();
            r.popClip();
        }

        private static void fillCircle(UiRenderContext r, PixelRect b, int color) {
            int[] bands = new int[b.height() * 4];
            int count = collectCircleBands(b, bands);
            GuiQuadBatch batch = new GuiQuadBatch();
            for (int i = 0; i < count; i++) {
                int o = i * 4;
                batch.rect(bands[o], bands[o + 1], bands[o + 2], bands[o + 3], color);
            }
            batch.flush(r);
        }

        /** Two-tone rim so the minimap reads against any terrain. */
        private static void frame(UiRenderContext r, PixelRect b, boolean circle, int alpha) {
            int w = b.width(), h = b.height();
            if (w <= 0 || h <= 0) return;
            int dark = (Math.min(255, alpha + 40) << 24) | 0x0b0d10;
            int light = (Math.min(200, alpha) << 24) | 0xa0a8b4;
            GuiQuadBatch batch = new GuiQuadBatch();
            if (!circle) {
                batch.rectOutline(b.x(), b.y(), w, h, 1, dark);
                batch.rectOutline(b.x() + 1, b.y() + 1, Math.max(0, w - 2), Math.max(0, h - 2), 1, light);
                batch.flush(r);
                return;
            }
            int[] lefts = new int[h];
            int[] rights = new int[h];
            for (int i = 0; i < h; i++) {
                int[] chord = ClipShape.ELLIPSE.chord(b, b.y() + i);
                if (chord == null || chord[1] <= chord[0]) {
                    lefts[i] = -1;
                } else {
                    lefts[i] = chord[0];
                    rights[i] = chord[1];
                }
            }
            drawChordRim(batch, b.y(), lefts, rights, dark);
            if (w > 2 && h > 2) {
                int[] innerLefts = new int[h];
                int[] innerRights = new int[h];
                erodeChords(lefts, rights, innerLefts, innerRights);
                drawChordRim(batch, b.y(), innerLefts, innerRights, light);
            }
            batch.flush(r);
        }

        private static final class VerticalRun {
            private int y = -1, x, w;
            void push(GuiQuadBatch batch, int baseY, int row, int runX, int runW, int color) {
                if (y >= 0 && x == runX && w == runW) return;
                flush(batch, baseY, row, color);
                y = row; x = runX; w = runW;
            }
            void flush(GuiQuadBatch batch, int baseY, int endRow, int color) {
                if (y >= 0) { batch.rect(x, baseY + y, w, endRow - y, color); y = -1; }
            }
        }

        private static void erodeChords(int[] lefts, int[] rights, int[] outLefts, int[] outRights) {
            int h = lefts.length;
            for (int i = 0; i < h; i++) {
                boolean hasPrev = i > 0 && lefts[i - 1] >= 0;
                boolean hasNext = i + 1 < h && lefts[i + 1] >= 0;
                if (lefts[i] < 0 || !hasPrev || !hasNext) {
                    outLefts[i] = -1;
                    continue;
                }
                int l = lefts[i], rt = rights[i];
                int dl1 = Math.max(l + 1, Math.min(rt, Math.max(lefts[i - 1], lefts[i + 1])));
                int dr0 = Math.max(dl1, Math.min(rt - 1, Math.min(rights[i - 1], rights[i + 1])));
                if (dr0 > dl1) { outLefts[i] = dl1; outRights[i] = dr0; }
                else outLefts[i] = -1;
            }
        }

        private static void drawChordRim(GuiQuadBatch batch, int baseY, int[] lefts, int[] rights, int color) {
            int h = lefts.length;
            VerticalRun left = new VerticalRun(), right = new VerticalRun();
            for (int i = 0; i < h; i++) {
                int l = lefts[i];
                if (l < 0) {
                    left.flush(batch, baseY, i, color);
                    right.flush(batch, baseY, i, color);
                    continue;
                }
                int rt = rights[i];
                boolean hasPrev = i > 0 && lefts[i - 1] >= 0;
                boolean hasNext = i + 1 < h && lefts[i + 1] >= 0;
                if (!hasPrev || !hasNext) {
                    left.flush(batch, baseY, i, color);
                    right.flush(batch, baseY, i, color);
                    batch.rect(l, baseY + i, rt - l, 1, color);
                    continue;
                }
                int dl1 = Math.max(l + 1, Math.min(rt, Math.max(lefts[i - 1], lefts[i + 1])));
                left.push(batch, baseY, i, l, dl1 - l, color);
                int dr0 = Math.max(dl1, Math.min(rt - 1, Math.min(rights[i - 1], rights[i + 1])));
                if (rt > dr0) right.push(batch, baseY, i, dr0, rt - dr0, color);
                else right.flush(batch, baseY, i, color);
            }
            left.flush(batch, baseY, h, color);
            right.flush(batch, baseY, h, color);
        }
    }

    /** Minimap information band: shadowed lines on a translucent backing so they stay legible over bright terrain. */
    static final class Info implements WidgetType {
        @Override
        public String id() { return "yangworldmap:minimap_info"; }

        @Override
        public LayoutKind layoutKind() { return LayoutKind.LEAF; }

        @Override
        public void render(WidgetContext c) {
            Object raw = c.isBound("text") ? c.bound("text", c.property("text")) : c.property("text");
            String text = raw == null ? "" : raw.toString();
            if (text.isBlank()) return;
            Object rawOpacity = c.isBound("opacity") ? c.bound("opacity", c.property("opacity")) : c.property("opacity");
            double op = rawOpacity instanceof Number n ? Math.max(0.0, Math.min(1.0, n.doubleValue())) : 1.0;
            if (!c.isBound("opacity")) {
                MapClient mcClient = MapClient.get();
                if (mcClient != null && mcClient.active() && mcClient.dimension() != null
                        && Minecraft.getInstance().gui.screen() instanceof ChatScreen
                        && "fade".equals(MapWidgets.text(mcClient, "minimap.chatVisibility", mcClient.dimension()))) {
                    op = 0.35;
                }
            }
            if (op <= 0.01) return;
            int bgColor = Math.max(1, (int) Math.round(0x90 * op)) << 24;
            int textColor = (Math.max(4, (int) Math.round(255 * op)) << 24) | 0xffffff;
            UiRenderContext r = c.render();
            PixelRect b = c.bounds();
            int y = b.y() + 1;
            for (var seq : Minecraft.getInstance().font.split(Component.literal(text), Math.max(1, b.width() - 6))) {
                if (y + r.fontHeight() > b.bottom()) return;
                int w = r.textWidth(seq);
                int x = b.x() + Math.max(0, (b.width() - w) / 2);
                r.fill(x - 3, y - 1, w + 6, r.fontHeight() + 2, bgColor);
                r.text(seq, x, y, textColor, true);
                y += r.fontHeight() + 3;
            }
        }
    }

    /** Layout editor surface: shows the real minimap at the draft position; drag moves it, the wheel resizes it. */
    static final class Preview implements WidgetType {
        private static final int MARGIN = 4, SNAP = 6, ACCENT = 0xfff2b33d;
        private final Minimap minimap = new Minimap();

        @Override
        public String id() { return "yangworldmap:hud_preview"; }

        @Override
        public LayoutKind layoutKind() { return LayoutKind.LEAF; }

        @Override
        public void unmounted(WidgetContext c) { minimap.unmounted(c); }

        private double scale(WidgetContext c) {
            var window = Minecraft.getInstance().getWindow();
            return Math.max(.01, Math.min(
                    c.bounds().width() / (double) Math.max(1, window.getGuiScaledWidth()),
                    c.bounds().height() / (double) Math.max(1, window.getGuiScaledHeight())));
        }

        private static int screenW() { return Minecraft.getInstance().getWindow().getGuiScaledWidth(); }
        private static int screenH() { return Minecraft.getInstance().getWindow().getGuiScaledHeight(); }

        private static String information(MapViewState s) {
            return s.hudPreviewInfo == null ? "" : Objects.toString(s.hudPreviewInfo.get(), "");
        }

        private static int informationHeight(MapViewState s) {
            if (s.hudPreviewInfoHeight >= 0) return s.hudPreviewInfoHeight;
            int side = Math.max(0, MapWidgets.ir(s.hudPreviewSize));
            return Math.min(Math.max(0, screenH() - 8 - side), MinimapSizing.informationHeight(information(s), side));
        }

        /** Minimap plus its information band, in preview pixels. */
        private PixelRect frame(WidgetContext c) {
            PixelRect b = c.bounds();
            MapViewState s = MapWidgets.state(c);
            double scale = scale(c);
            int side = Math.max(4, MapWidgets.ir(s.hudPreviewSize * scale));
            int height = side + MapWidgets.ir(informationHeight(s) * scale);
            int x = Math.max(b.x(), Math.min(b.right() - side, b.x() + MapWidgets.ir(s.hudX * scale)));
            int y = Math.max(b.y(), Math.min(b.bottom() - height, b.y() + MapWidgets.ir(s.hudY * scale)));
            return new PixelRect(x, y, Math.min(side, b.width()), Math.min(height, b.height()));
        }

        @Override
        public void render(WidgetContext c) {
            PixelRect b = c.bounds();
            MapViewState s = MapWidgets.state(c);
            var r = c.render();
            r.fill(b, 0x30000000);
            if (s.hudPreviewRefresh != null) s.hudPreviewRefresh.run();
            PixelRect f = frame(c);
            int side = f.width();
            PixelRect map = new PixelRect(f.x(), f.y(), side, Math.min(side, f.height()));
            boolean dragging = c.state("hud.grab") instanceof double[];
            int[] guides = c.state("hud.guides") instanceof int[] g ? g : null;
            if (dragging && guides != null) {
                if (guides[0] >= 0) r.fill(new PixelRect(guides[0], b.y(), 1, b.height()), ACCENT);
                if (guides[1] >= 0) r.fill(new PixelRect(b.x(), guides[1], b.width(), 1), ACCENT);
            }
            // Placeholder under the live map: visible when the minimap is disabled or still loading.
            r.fill(map, 0x80202226);
            MapClient m = MapClient.get();
            if (m.terrain() != null) minimap.draw(c, map, Math.max(0, Math.min(1, s.hudPreviewOpacity)));
            String info = information(s);
            int bandHeight = Math.max(0, f.height() - side);
            double infoOp = Math.max(0.0, Math.min(1.0, s.hudPreviewOpacity));
            if (!info.isBlank() && bandHeight > 0 && infoOp > 0.01) {
                int logicalSide = Math.max(1, MapWidgets.ir(s.hudPreviewSize));
                int logicalHeight = informationHeight(s);
                int y = f.y() + side + 1;
                int infoBg = Math.max(1, (int) Math.round(0x90 * infoOp)) << 24;
                int infoText = (Math.max(4, (int) Math.round(255 * infoOp)) << 24) | 0xffffff;
                r.pushClip(new PixelRect(f.x(), f.y() + side, f.width(), bandHeight));
                r.pushTransform((float) scale(c), f.x(), f.y() + side);
                for (var line : Minecraft.getInstance().font.split(Component.literal(info), Math.max(1, logicalSide - 6))) {
                    if (y + r.fontHeight() > f.y() + side + logicalHeight) break;
                    int width = r.textWidth(line);
                    int x = f.x() + Math.max(0, (logicalSide - width) / 2);
                    r.fill(x - 3, y - 1, width + 6, r.fontHeight() + 2, infoBg);
                    r.text(line, x, y, infoText, true);
                    y += r.fontHeight() + 3;
                }
                r.popTransform();
                r.popClip();
            }
            boolean hover = f.contains(c.mouseX(), c.mouseY());
            r.outline(f, 1, dragging || hover ? ACCENT : 0x99ffffff);
            r.text(Math.round(s.hudPreviewSize) + " px", f.x() + 3, f.y() + 3, 0xffffffff, true);
        }

        @Override
        public CursorType cursor(WidgetContext c) {
            return c.state("hud.grab") instanceof double[] || frame(c).contains(c.mouseX(), c.mouseY())
                    ? CursorTypes.RESIZE_ALL
                    : null;
        }

        @Override
        public boolean mousePressed(WidgetContext c, MouseButtonEvent e, boolean doubleClick) {
            if (e.button() != InputConstants.MOUSE_BUTTON_LEFT) return false;
            PixelRect f = frame(c);
            if (!f.contains(e.x(), e.y())) return false;
            MapViewState s = MapWidgets.state(c);
            double scale = scale(c);
            c.putState("hud.grab", new double[]{(e.x() - c.bounds().x()) / scale - s.hudX, (e.y() - c.bounds().y()) / scale - s.hudY});
            return true;
        }

        @Override
        public boolean mouseReleased(WidgetContext c, MouseButtonEvent e) {
            boolean had = c.state("hud.grab") != null;
            c.putState("hud.grab", null);
            c.putState("hud.guides", null);
            return had;
        }

        @Override
        public void pointerCancelled(WidgetContext c) {
            c.putState("hud.grab", null);
            c.putState("hud.guides", null);
        }

        @Override
        public boolean mouseDragged(WidgetContext c, MouseButtonEvent e, double dx, double dy) {
            if (e.button() != InputConstants.MOUSE_BUTTON_LEFT || !(c.state("hud.grab") instanceof double[] grab)) return false;
            MapViewState s = MapWidgets.state(c);
            double scale = scale(c);
            int side = MapWidgets.ir(s.hudPreviewSize);
            int height = side + informationHeight(s);
            int x = MapWidgets.ir((e.x() - c.bounds().x()) / scale - grab[0]);
            int y = MapWidgets.ir((e.y() - c.bounds().y()) / scale - grab[1]);
            int maxX = Math.max(0, screenW() - side);
            int maxY = Math.max(0, screenH() - height);
            int gx = -1, gy = -1;
            // Snap to the screen margins and centre lines; the guide shows which one caught.
            int[] xs = {MARGIN, maxX - MARGIN, (screenW() - side) / 2};
            int[] ys = {MARGIN, maxY - MARGIN, (screenH() - height) / 2};
            int[] xg = {MARGIN, screenW() - MARGIN, screenW() / 2};
            int[] yg = {MARGIN, screenH() - MARGIN, screenH() / 2};
            for (int i = 0; i < 3; i++) {
                if (Math.abs(x - xs[i]) <= SNAP) {
                    x = xs[i];
                    gx = c.bounds().x() + MapWidgets.ir(xg[i] * scale);
                    break;
                }
            }
            for (int i = 0; i < 3; i++) {
                if (Math.abs(y - ys[i]) <= SNAP) {
                    y = ys[i];
                    gy = c.bounds().y() + MapWidgets.ir(yg[i] * scale);
                    break;
                }
            }
            s.hudX = Math.max(0, Math.min(maxX, x));
            s.hudY = Math.max(0, Math.min(maxY, y));
            c.putState("hud.guides", new int[]{gx, gy});
            c.fire("move", new int[]{s.hudX, s.hudY});
            return true;
        }

        @Override
        public boolean mouseScrolled(WidgetContext c, double mouseX, double mouseY, double scrollX, double scrollY) {
            if (scrollY == 0 || !frame(c).contains(mouseX, mouseY)) return false;
            MapViewState s = MapWidgets.state(c);
            int size = (int) Math.max(32, Math.min(1024, Math.round(s.hudPreviewSize) + Math.signum(scrollY) * 8));
            if (s.hudPreviewResize != null) s.hudPreviewResize.accept(size);
            else s.hudPreviewSize = size;
            return true;
        }
    }
}
