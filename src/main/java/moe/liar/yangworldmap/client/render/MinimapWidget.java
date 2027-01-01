package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.layout.LayoutKind;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.ClipShape;
import dev.fallacy.lib.ui.render.UiRenderContext;
import dev.fallacy.lib.ui.widget.WidgetContext;
import dev.fallacy.lib.ui.widget.WidgetType;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.MapKeys;
import moe.liar.yangworldmap.client.RadarContact;
import moe.liar.yangworldmap.client.TerrainViewRequests;
import moe.liar.yangworldmap.config.SettingKeys;
import moe.liar.yangworldmap.core.Coordinates;
import moe.liar.yangworldmap.core.Waypoint;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Live minimap view (`yangworldmap:minimap_view`). */
final class MinimapWidget implements WidgetType {
    private static final String CACHE_KEY = "map.minimapCache";
    private static MinimapCache sharedMinimapCache;

    private record ArrowGeometry(double playerX, double playerZ, int x, int y, int width, int height,
                                 double zoom, boolean circle, double cos, double sin,
                                 boolean showNorth, int northX, int northY) {}

    record ArrowFrame(List<MapOverlayRenderer.DisplayedWaypoint> points, Waypoint target,
                              ArrowGeometry geometry, boolean showTarget, boolean showAll,
                              double[][] positions) {}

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
            c.putState(CACHE_KEY, sharedMinimapCache);
        }
    }

    @Override
    public void unmounted(WidgetContext c) {
        c.putState("map.arrowFrame", null);
        c.putState("map.pointCache", null);
        releaseCache(c, MapWidgets.state(c).hudPreviewSetting == null);
    }

    private static void releaseCache(WidgetContext c, boolean liveHud) {
        if (c.state(CACHE_KEY) instanceof MinimapCache cache) {
            if (cache == sharedMinimapCache) cache.unpin();
            else cache.close();
            c.putState(CACHE_KEY, null);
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
            releaseCache(c, liveHud);
            return;
        }
        String d = m.dimension();
        int displayedLayer = m.minimapCaveMode() ? m.layer() : -1;
        if (!MapWidgets.bool(m, "minimap.enabled", d) || b.width() == 0 || b.height() == 0) {
            releaseCache(c, liveHud);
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
            releaseCache(c, liveHud);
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
        boolean enlarged = liveHud ? MapKeys.isHeldInGame("enlarge") : MapKeys.isHeld("enlarge");
        if (enlarged && ("area".equals(enlargeMode) || "center".equals(enlargeMode))) {
            coverage = clampCoverage(m, d, Math.min(8192, coverage * 2));
        }
        if (enlarged && "center".equals(enlargeMode)) {
            tint = ((int) Math.round(rawOpacity * chatOpacity * 0.78 * 255) << 24) | 0xffffff;
            alpha = (tint >>> 24) & 0xff;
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
            c.putState(CACHE_KEY, cache);
        } else {
            cache = (MinimapCache) c.state(CACHE_KEY);
            if (cache == null) {
                cache = new MinimapCache();
                c.putState(CACHE_KEY, cache);
            }
        }
        cache.update(m.terrain(), MapWidgets.instance(m), d, displayedLayer, pos.x(), pos.z(), coverage, TerrainViewRequests.minimap(m, d));
        double cxCenter = MapWidgets.cx(b);
        double cyCenter = MapWidgets.cy(b);
        drawMinimapTerrain(r, b, cache, pos, zoom, circle, rotating, angle, cxCenter, cyCenter, alpha, tint);
        boolean showNorth = MapWidgets.bool(m, "minimap.showNorth", d);
        double northAx = Math.sin(angle);
        double northAy = -Math.cos(angle);
        double northRadius = Math.min(b.width(), b.height()) / 2.0 - 6;
        if (!circle) northRadius /= Math.max(Math.abs(northAx), Math.abs(northAy));
        int northX = MapWidgets.ir(cxCenter + northAx * northRadius);
        int northY = MapWidgets.ir(cyCenter + northAy * northRadius);
        r.pushClip(b);
        GuiQuadBatch overlayBatch = cache.beginOverlay();
        double cosA = Math.cos(angle), sinA = Math.sin(angle);
        double mapLimit = Math.min(b.width(), b.height()) / 2.0 - 1;
        drawChunkOverlays(overlayBatch, b, m, d, pos, coverage, zoom, circle, cosA, sinA, cxCenter, cyCenter, mapLimit, alpha);
        drawMinimapWaypoints(c, overlayBatch, r, b, m, view, d, pos, zoom, circle, cosA, sinA, cxCenter, cyCenter, showNorth, northX, northY, alpha);
        drawMinimapRadarAndTeam(overlayBatch, r, b, m, view, d, pos, zoom, circle, angle, cosA, sinA, cxCenter, cyCenter, mapLimit, partialTick, alpha);
        overlayBatch.flushAll(r);
        double playerYaw = rotating ? 180 : Minecraft.getInstance().player == null ? 0 : Minecraft.getInstance().player.getViewYRot(partialTick);
        MapMarkerPrimitives.playerMarker(overlayBatch, b, cxCenter, cyCenter, playerYaw, alpha);
        overlayBatch.flushAll(r);
        r.popClip();
        if (MapWidgets.bool(m, "minimap.showFrame", d)) frame(r, b, circle, alpha);
        if (showNorth) drawNorthAndTicks(r, b, circle, angle, cxCenter, cyCenter, northX, northY, alpha);
    }

    private static void drawMinimapTerrain(UiRenderContext r, PixelRect b, MinimapCache cache,
                                           Coordinates.Position pos, double zoom, boolean circle,
                                           boolean rotating, float angle, double cxCenter, double cyCenter,
                                           int alpha, int tint) {
        if (cache.texture() == null) {
            int bg = MapWidgets.withAlpha(0x161a20, Math.min(alpha, 180));
            if (circle) fillCircle(r, b, bg);
            else r.fill(b, bg);
            return;
        }
        double unit = cache.step() * 1024.0;
        double baseU = pos.x() / unit - Math.floor(pos.x() / unit);
        double baseV = pos.z() / unit - Math.floor(pos.z() / unit);
        if (circle) {
            Identifier tex = cache.texture();
            float radius = Math.min(b.width(), b.height()) / 2.0f;
            var uv = new GuiQuadBatch.BandUv(cxCenter, cyCenter, baseU, baseV, 1.0 / (zoom * unit),
                    (float) Math.cos(angle), (float) Math.sin(angle));
            if (!GuiQuadBatch.submitTexturedDisc(r, tex, b, (float) cxCenter, (float) cyCenter, radius, uv, tint)) {
                int[] bandRects = new int[b.height() * 4];
                int bandCount = collectCircleBands(b, bandRects);
                MinimapBlit blit = minimapBlit(b, cxCenter, cyCenter, zoom, unit, baseU, baseV);
                for (int i = 0; i < bandCount; i++) {
                    int o = i * 4;
                    drawMinimapBand(r, tex, blit.mapRect, blit.u0, blit.v0, blit.u1, blit.v1,
                            bandRects[o], bandRects[o + 1], bandRects[o + 2], bandRects[o + 3],
                            rotating, angle, cxCenter, cyCenter, tint);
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
    }

    private static void drawChunkOverlays(GuiQuadBatch overlayBatch, PixelRect b, MapClient m, String d,
                                          Coordinates.Position pos, int coverage, double zoom, boolean circle,
                                          double cosA, double sinA, double cxCenter, double cyCenter,
                                          double mapLimit, int alpha) {
        int pcx = Math.floorDiv(MapWidgets.floor(pos.x()), 16);
        int pcz = Math.floorDiv(MapWidgets.floor(pos.z()), 16);
        int span = Math.min(16, (int) Math.ceil(coverage * 0.75 / 16.0) + 1);
        if (MapWidgets.setting(m, SettingKeys.MINIMAP_SLIME_CHUNKS, d) && 16 * zoom >= 3) {
            Long seed = m.slimeSeed(d);
            if (seed != null) {
                int slimeColor = MapWidgets.withAlpha(0x39d353, Math.min(80, alpha / 3));
                for (int cz = pcz - span; cz <= pcz + span; cz++) {
                    for (int cx = pcx - span; cx <= pcx + span; cx++) {
                        if (!MapClient.isSlimeChunk(seed, cx, cz)) continue;
                        double x0 = (cx * 16 - pos.x()) * zoom, z0 = (cz * 16 - pos.z()) * zoom;
                        double x1 = x0 + 16 * zoom, z1 = z0 + 16 * zoom;
                        float qx0 = (float) (cxCenter + x0 * cosA - z0 * sinA), qy0 = (float) (cyCenter + x0 * sinA + z0 * cosA);
                        float qx1 = (float) (cxCenter + x0 * cosA - z1 * sinA), qy1 = (float) (cyCenter + x0 * sinA + z1 * cosA);
                        float qx2 = (float) (cxCenter + x1 * cosA - z1 * sinA), qy2 = (float) (cyCenter + x1 * sinA + z1 * cosA);
                        float qx3 = (float) (cxCenter + x1 * cosA - z0 * sinA), qy3 = (float) (cyCenter + x1 * sinA + z0 * cosA);
                        if (circle) {
                            overlayBatch.quadInCircle(cxCenter, cyCenter, mapLimit, qx0, qy0, qx1, qy1, qx2, qy2, qx3, qy3, slimeColor);
                        } else {
                            overlayBatch.quad(qx0, qy0, qx1, qy1, qx2, qy2, qx3, qy3, slimeColor);
                        }
                    }
                }
            }
        }
        if (MapWidgets.setting(m, SettingKeys.MINIMAP_CHUNK_GRID, d) && 16 * zoom >= 4) {
            double ext = span * 16 * zoom;
            int gridColor = MapWidgets.withAlpha(0xffffff, Math.min(68, alpha / 4));
            for (int i = -span; i <= span + 1; i++) {
                double lx = ((pcx + i) * 16 - pos.x()) * zoom;
                double lz = ((pcz + i) * 16 - pos.z()) * zoom;
                double vx0 = cxCenter + lx * cosA + ext * sinA, vy0 = cyCenter + lx * sinA - ext * cosA;
                double vx1 = cxCenter + lx * cosA - ext * sinA, vy1 = cyCenter + lx * sinA + ext * cosA;
                double hx0 = cxCenter - ext * cosA - lz * sinA, hy0 = cyCenter - ext * sinA + lz * cosA;
                double hx1 = cxCenter + ext * cosA - lz * sinA, hy1 = cyCenter + ext * sinA + lz * cosA;
                if (circle) {
                    overlayBatch.lineInCircle(cxCenter, cyCenter, mapLimit, vx0, vy0, vx1, vy1, gridColor);
                    overlayBatch.lineInCircle(cxCenter, cyCenter, mapLimit, hx0, hy0, hx1, hy1, gridColor);
                } else {
                    overlayBatch.line(b, vx0, vy0, vx1, vy1, gridColor);
                    overlayBatch.line(b, hx0, hy0, hx1, hy1, gridColor);
                }
            }
        }
    }

    private static void drawMinimapWaypoints(WidgetContext c, GuiQuadBatch overlayBatch, UiRenderContext r, PixelRect b, MapClient m,
                                             MapViewState view, String d, Coordinates.Position pos, double zoom,
                                             boolean circle, double cosA, double sinA, double cxCenter, double cyCenter,
                                             boolean showNorth, int northX, int northY, int alpha) {
        Waypoint target = MapWidgets.target(m, d);
        List<MapOverlayRenderer.DisplayedWaypoint> points = MapOverlayRenderer.displayedPoints(MapOverlayRenderer.pointCache(c), m, view, d, true);
        MinimapArrowPlacement arrowPositions = null;
        ArrowGeometry geometry = null;
        double[][] positions = null;
        boolean cacheHit = false;
        boolean showTargetArrow = target != null && MapWidgets.bool(m, "minimap.showTargetArrow", d);
        boolean showAllWaypointArrows = !points.isEmpty() && MapWidgets.bool(m, "minimap.showAllWaypointArrows", d);
        ArrowFrame arrowFrame = (ArrowFrame) c.state("map.arrowFrame");
        if (arrowFrame != null && arrowFrame.points() != points) {
            c.putState("map.arrowFrame", null);
            arrowFrame = null;
        }
        double limit = Math.min(b.width(), b.height()) / 2.0 - 5;
        for (int index = 0; index < points.size(); index++) {
            MapOverlayRenderer.DisplayedWaypoint dw = points.get(index);
            Waypoint w = dw.waypoint();
            double dx = (dw.x() - pos.x()) * zoom;
            double dz = (dw.z() - pos.z()) * zoom;
            double px = dx * cosA - dz * sinA;
            double py = dx * sinA + dz * cosA;
            double dist = circle ? Math.hypot(px, py) : Math.max(Math.abs(px), Math.abs(py));
            if (dist > limit) {
                if (w == target ? !showTargetArrow : !showAllWaypointArrows) continue;
                if (geometry == null) {
                    geometry = new ArrowGeometry(pos.x(), pos.z(), b.x(), b.y(), b.width(), b.height(),
                            zoom, circle, cosA, sinA, showNorth, northX, northY);
                    cacheHit = arrowFrame != null && arrowFrame.target() == target
                            && arrowFrame.geometry().equals(geometry) && arrowFrame.showTarget() == showTargetArrow
                            && arrowFrame.showAll() == showAllWaypointArrows;
                    positions = cacheHit ? arrowFrame.positions() : new double[points.size()][];
                    if (!cacheHit) arrowPositions = new MinimapArrowPlacement(limit, circle, cxCenter, cyCenter,
                            showNorth, northX, northY);
                }
                if (cacheHit && positions[index] == null) continue;
                double direction = Math.atan2(py, px);
                if (!cacheHit) positions[index] = arrowPositions.place(direction);
                double[] placed = positions[index];
                if (placed == null) continue;
                double dirX = Math.cos(direction), dirY = Math.sin(direction);
                double ax = placed[0], ay = placed[1];
                int ac = MapWidgets.withAlpha(w.color, dw.crossDimension() ? Math.min(alpha, 200) : alpha);
                if (w == target) {
                    int shadow = MapWidgets.withAlpha(0x0b0d10, alpha);
                    overlayBatch.line(b, ax, ay + 1, ax - dirX * 8 - dirY * 4, ay - dirY * 8 + dirX * 4 + 1, shadow);
                    overlayBatch.line(b, ax, ay + 1, ax - dirX * 8 + dirY * 4, ay - dirY * 8 - dirX * 4 + 1, shadow);
                }
                overlayBatch.line(b, ax, ay, ax - dirX * 8 - dirY * 4, ay - dirY * 8 + dirX * 4, ac);
                overlayBatch.line(b, ax, ay, ax - dirX * 8 + dirY * 4, ay - dirY * 8 - dirX * 4, ac);
                continue;
            }
            int wpAlpha = dw.crossDimension() ? Math.min(alpha, 200) : alpha;
            int markerSize = w == target ? 9 : 8;
            boolean emphasized = w == target;
            int drawSize = MapMarkerPrimitives.waypointDrawSize(markerSize, emphasized);
            int gs = MapWidgets.guiScale();
            float rx = MapMarkerPrimitives.waypointOrigin(cxCenter + px, drawSize, gs);
            float ry = MapMarkerPrimitives.waypointOrigin(cyCenter + py, drawSize, gs);
            MapMarkerPrimitives.waypointMarker(overlayBatch, r, w, rx, ry, drawSize, wpAlpha, emphasized, dw.crossDimension(), gs);
            if (!dw.crossDimension() && w.y != null && pos.y() != null && Math.abs(w.y - pos.y()) > 4) {
                float hx = rx + drawSize + 2f;
                float hy = ry + drawSize * 0.5f;
                int direction = w.y > pos.y() ? -1 : 1;
                overlayBatch.line(b, hx, hy, hx, hy + direction * 4f, MapWidgets.withAlpha(w.color, wpAlpha));
            }
        }
        if (!cacheHit && positions != null) {
            c.putState("map.arrowFrame", new ArrowFrame(points, target, geometry, showTargetArrow, showAllWaypointArrows, positions));
        }
    }

    private static void drawMinimapRadarAndTeam(GuiQuadBatch overlayBatch, UiRenderContext r, PixelRect b, MapClient m,
                                                MapViewState view, String d, Coordinates.Position pos, double zoom,
                                                boolean circle, float angle, double cosA, double sinA,
                                                double cxCenter, double cyCenter, double mapLimit,
                                                float partialTick, int alpha) {
        double limit = Math.min(b.width(), b.height()) / 2.0 - 6;
        if (view.showRadar) {
            boolean showAvatars = MapWidgets.bool(m, "radar.showAvatars", d);
            boolean showHeightDiff = MapWidgets.bool(m, "radar.showHeightDifference", d);
            boolean showRadarNames = MapWidgets.setting(m, SettingKeys.RADAR_SHOW_NAMES, d);
            boolean showPlayerNames = MapWidgets.setting(m, SettingKeys.PLAYER_SHOW_NAMES, d);
            List<PixelRect> entityLabels = new ArrayList<>();
            double labelR2 = (mapLimit - 1) * (mapLimit - 1);
            for (RadarContact contact : m.radar(partialTick)) {
                double dx = (contact.x() - pos.x()) * zoom;
                double dz = (contact.z() - pos.z()) * zoom;
                double px = dx * cosA - dz * sinA;
                double py = dx * sinA + dz * cosA;
                if ((circle ? Math.hypot(px, py) : Math.max(Math.abs(px), Math.abs(py))) > limit) continue;
                MapMarkerPrimitives.radarMarker(overlayBatch, m, contact, cxCenter + px, cyCenter + py, pos.y(), alpha, angle, showAvatars, showHeightDiff);
                if (!MapWidgets.radarNames(showRadarNames, showPlayerNames, contact.category()) || contact.name() == null || contact.name().isBlank()) continue;
                String name = contact.name();
                int nw = r.textWidth(name);
                int fontH = r.fontHeight();
                int gs = MapWidgets.guiScale();
                float tx = (float) MapWidgets.snapPixel(cxCenter + px - nw * 0.5, gs);
                float ty = (float) MapWidgets.snapPixel(cyCenter + py + 6.0, gs);
                PixelRect box = new PixelRect((int) Math.floor(tx) - 1, (int) Math.floor(ty) - 1, nw + 2, fontH + 2);
                if (tx < b.x() + 2 || tx + nw > b.right() - 2 || ty < b.y() + 2 || ty + fontH > b.bottom() - 2) continue;
                if (circle && !rectInsideCircle(box, cxCenter, cyCenter, labelR2)) continue;
                boolean hit = false;
                for (PixelRect prev : entityLabels) {
                    if (box.x() < prev.right() && box.right() > prev.x() && box.y() < prev.bottom() && box.bottom() > prev.y()) { hit = true; break; }
                }
                if (!hit) {
                    entityLabels.add(box);
                    int tc = MapWidgets.withAlpha(0xffffff, alpha);
                    int bgc = MapWidgets.withAlpha(0x101318, Math.min(140, alpha));
                    overlayBatch.defer(() -> MapMarkerPrimitives.drawSubpixelLabel(r, tx, ty, nw, fontH, 1, 1, name, bgc, tc));
                }
            }
        }
        if (view.showTeam && MapWidgets.bool(m, "player.teamPositions", d)) {
            long now = System.currentTimeMillis();
            for (var contact : m.teamPositions()) {
                if (!Objects.equals(d, contact.dimension()) || contact.expiresAt() <= now) continue;
                double dx = (contact.x() - pos.x()) * zoom;
                double dz = (contact.z() - pos.z()) * zoom;
                double px = dx * cosA - dz * sinA;
                double py = dx * sinA + dz * cosA;
                if ((circle ? Math.hypot(px, py) : Math.max(Math.abs(px), Math.abs(py))) <= limit) {
                    MapMarkerPrimitives.renderTeamAvatar(overlayBatch, r, contact.id(), contact.name(), cxCenter + px, cyCenter + py, alpha);
                }
            }
        }
    }

    private static boolean rectInsideCircle(PixelRect box, double cx, double cy, double r2) {
        return cornerIn(box.x(), box.y(), cx, cy, r2) && cornerIn(box.right(), box.y(), cx, cy, r2)
                && cornerIn(box.x(), box.bottom(), cx, cy, r2) && cornerIn(box.right(), box.bottom(), cx, cy, r2);
    }

    private static boolean cornerIn(double x, double y, double cx, double cy, double r2) {
        double dx = x - cx, dy = y - cy;
        return dx * dx + dy * dy <= r2;
    }

    private static void drawNorthAndTicks(UiRenderContext r, PixelRect b, boolean circle, float angle,
                                          double cxCenter, double cyCenter, int northX, int northY, int alpha) {
        if (circle) {
            GuiQuadBatch tickBatch = new GuiQuadBatch();
            int tickCol = MapWidgets.withAlpha(0xd8dee9, Math.min(200, alpha));
            double rOut = Math.min(b.width(), b.height()) / 2.0 - 1;
            for (int k = 1; k < 4; k++) {
                double ca = angle + k * (Math.PI / 2.0);
                double tx = Math.sin(ca), ty = -Math.cos(ca);
                tickBatch.line(cxCenter + tx * (rOut - 4), cyCenter + ty * (rOut - 4), cxCenter + tx * rOut, cyCenter + ty * rOut, tickCol);
            }
            tickBatch.flush(r);
        }
        r.fill(northX - 5, northY - 5, 10, 10, (Math.min(alpha, 200) << 24) | 0x101318);
        Component n = Component.translatable("yangworldmap.ui.north");
        r.text(n, northX - r.textWidth(n) / 2 + 1, northY - 4, MapWidgets.withAlpha(0xff5555, alpha), true);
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
        float radius = Math.min(b.width(), b.height()) / 2.0f;
        GuiQuadBatch batch = new GuiQuadBatch();
        batch.disc((float) MapWidgets.cx(b), (float) MapWidgets.cy(b), radius, color);
        batch.flush(r);
    }

    /** Smooth two-tone rim so the minimap reads cleanly against any terrain. */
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
        float cx = (float) MapWidgets.cx(b);
        float cy = (float) MapWidgets.cy(b);
        float outer = Math.min(w, h) / 2.0f;
        batch.ring(cx, cy, Math.max(0f, outer - 1.2f), outer + 0.4f, dark);
        if (outer > 2.2f) {
            batch.ring(cx, cy, Math.max(0f, outer - 2.2f), outer - 1.0f, light);
        }
        batch.flush(r);
    }
}
