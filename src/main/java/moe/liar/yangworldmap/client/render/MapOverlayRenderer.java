package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import dev.fallacy.lib.ui.widget.WidgetContext;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.MapKeys;
import moe.liar.yangworldmap.client.RadarContact;
import moe.liar.yangworldmap.client.platform.DynamicMapTexture;
import moe.liar.yangworldmap.client.ui.UiLabels;
import moe.liar.yangworldmap.config.SettingKeys;
import moe.liar.yangworldmap.core.Coordinates;
import moe.liar.yangworldmap.core.MapProjection;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.terrain.MapColumn;
import moe.liar.yangworldmap.terrain.MapTile;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Shared map tile drawing, waypoint/entity layout, scale bar, and picking helpers used across map widgets. */
final class MapOverlayRenderer {
    private MapOverlayRenderer() {}

    /** Tracks tile/region pins held for the current world-map frame. */
    static final class FlatPins implements AutoCloseable {
        private TerrainEngine terrain;
        private List<MapTile> tiles = List.of();

        void nextFrame() {
            if (terrain != null) terrain.unpinTiles(tiles);
            tiles = List.of();
        }

        void hold(TerrainEngine owner, List<MapTile> value) {
            owner.pinTiles(value);
            terrain = owner;
            tiles = value;
        }

        @Override
        public void close() {
            if (terrain != null) {
                terrain.unpinTiles(tiles);
            }
            terrain = null;
            tiles = List.of();
        }
    }

    /** Scale bar width for a round 1/2/5 length that spans roughly 40-100 px. */
    static int scaleBarWidth(double zoom) {
        if (!(zoom > 0)) return 0;
        double target = 80 / zoom;
        double pow = Math.pow(10, Math.floor(Math.log10(target)));
        double blocks = pow;
        for (double m : new double[]{1, 2, 5, 10}) {
            if (m * pow <= target) blocks = m * pow;
        }
        return Math.max(1, (int) Math.round(blocks * zoom));
    }

    /** Scale bar with a round 1/2/5 length that spans roughly 40-100 px. */
    static void scaleBar(UiRenderContext r, int x, int y, double zoom) {
        if (!(zoom > 0)) return;
        double target = 80 / zoom;
        double pow = Math.pow(10, Math.floor(Math.log10(target)));
        double blocks = pow;
        for (double m : new double[]{1, 2, 5, 10}) {
            if (m * pow <= target) blocks = m * pow;
        }
        int w = Math.max(1, (int) Math.round(blocks * zoom));
        String label = blocks >= 1000
                ? (blocks % 1000 == 0 ? String.format(Locale.ROOT, "%.0f km", blocks / 1000) : String.format(Locale.ROOT, "%.1f km", blocks / 1000))
                : blocks >= 1
                        ? String.format(Locale.ROOT, "%.0f m", blocks)
                        : String.format(Locale.ROOT, "%.2f m", blocks);
        r.fill(x - 1, y + 9, w + 2, 5, 0xa0000000);
        r.fill(x, y + 10, w, 3, 0xffffffff);
        r.fill(x, y + 10, w / 2, 3, 0xff30343a);
        r.fill(x, y + 10, 1, 3, 0xffffffff);
        r.text(label, x, y, 0xffffffff, true);
    }

    static MapClient.Claim claimAt(MapClient m, String d, int bx, int bz) {
        for (var claim : m.claims()) {
            if (Objects.equals(claim.dimension(), d)
                    && bx >= claim.minX() && bx <= claim.maxX()
                    && bz >= claim.minZ() && bz <= claim.maxZ()) {
                return claim;
            }
        }
        return null;
    }

    static double scaleForDimension(MapClient m, String d) {
        if (m != null && m.terrain() != null && d != null) {
            var meta = m.terrain().dimensionMetadata(d);
            if (meta != null && Double.isFinite(meta.coordinateScale()) && meta.coordinateScale() > 0) {
                return meta.coordinateScale();
            }
        }
        return MapProjection.fallbackCoordinateScale(d);
    }

    /**
     * Waypoints to draw or hit-test in dimension {@code d}, navigation target first. The target is always shown;
     * other points must pass the view toggles, their own flags and group visibility.
     */
    static List<Waypoint> shownPoints(MapClient m, MapViewState view, String d, boolean minimap) {
        if (!MapWidgets.bool(m, "waypoint.enabled", d)
                || !MapWidgets.bool(m, minimap ? "waypoint.showOnMinimap" : "waypoint.showOnMap", d)) {
            return List.of();
        }
        Waypoint target = MapWidgets.target(m, d);
        List<Waypoint> shown = new ArrayList<>();
        if (target != null && Objects.equals(target.dimension, d)) shown.add(target);
        if (!view.showWaypoints) return shown;
        Set<String> disabledGroups = new HashSet<>();
        for (var g : m.groups()) {
            if (!g.enabled) disabledGroups.add(g.name);
        }
        for (List<Waypoint> source : List.of(m.waypoints(), m.publicWaypoints())) {
            for (Waypoint w : source) {
                if (w == target || !Objects.equals(w.dimension, d) || !w.enabled || w.deletedAt != 0
                        || !(minimap ? w.minimapVisible : w.globalVisible)) {
                    continue;
                }
                if (!view.groupVisibility.getOrDefault(w.group, true)
                        || disabledGroups.contains(w.group)
                        || !view.showPublic && m.isPublicWaypoint(w)) {
                    continue;
                }
                shown.add(w);
            }
        }
        return shown;
    }

    record DisplayedWaypoint(Waypoint waypoint, double x, double z, boolean crossDimension) {}

    // Tracked players move their target in place without changing the saved waypoint revision.
    record PointKey(String instance, String dimension, long revision, long settings,
                    boolean showWaypoints, boolean showPublic, double factor,
                    Waypoint target, String targetDimension, double targetX, double targetZ) {}

    static PointKey pointKey(String instance, String dimension, long revision, long settings,
                             boolean showWaypoints, boolean showPublic, double factor, Waypoint target) {
        return new PointKey(instance, dimension, revision, settings, showWaypoints, showPublic, factor,
                target, target == null ? null : target.dimension,
                target == null ? 0 : target.x, target == null ? 0 : target.z);
    }
    private record PointCache(PointKey key, Map<String, Boolean> groups, List<DisplayedWaypoint> points) {}

    static final class PointCacheOwner {
        private PointCache points;
    }

    static PointCacheOwner pointCache(WidgetContext c) {
        if (c.state("map.pointCache") instanceof PointCacheOwner cache) return cache;
        var cache = new PointCacheOwner();
        c.putState("map.pointCache", cache);
        return cache;
    }

    /** Waypoints to display in dimension {@code d}, including optional 1:8 Overworld/Nether cross-dimension projections. */
    static List<DisplayedWaypoint> displayedPoints(PointCacheOwner owner, MapClient m, MapViewState view, String d, boolean minimap) {
        if (!MapWidgets.bool(m, "waypoint.enabled", d)
                || !MapWidgets.bool(m, minimap ? "waypoint.showOnMinimap" : "waypoint.showOnMap", d)) {
            return List.of();
        }
        String other = MapWidgets.setting(m, SettingKeys.WAYPOINT_CROSS_DIMENSION, d)
                ? MapProjection.counterpartDimension(d) : null;
        double factor = other == null ? 0 : scaleForDimension(m, other) / scaleForDimension(m, d);
        Waypoint target = m.navigation().target();
        PointKey key = pointKey(m.instanceId(), d, m.waypointRevision(), m.settings().revision(),
                view.showWaypoints, view.showPublic, factor, target);
        PointCache cached = owner.points;
        if (cached != null && key.equals(cached.key) && cached.groups.equals(view.groupVisibility)) return cached.points;

        List<Waypoint> local = shownPoints(m, view, d, minimap);
        List<DisplayedWaypoint> result = new ArrayList<>(local.size());
        Set<String> linkedTargets = new HashSet<>();
        for (Waypoint w : local) {
            result.add(new DisplayedWaypoint(w, w.x, w.z, false));
            if (w.linkedPortalId != null && !w.linkedPortalId.isBlank()) {
                linkedTargets.add(w.linkedPortalId);
            }
        }
        if (other != null) {
            for (Waypoint w : shownPoints(m, view, other, minimap)) {
                if (w.id != null && linkedTargets.contains(w.id)) continue;
                result.add(new DisplayedWaypoint(w, w.x * factor, w.z * factor, true));
            }
        }
        PointCache updated = new PointCache(key, Map.copyOf(view.groupVisibility), List.copyOf(result));
        owner.points = updated;
        return updated.points;
    }

    static void line(UiRenderContext r, double x1, double y1, double x2, double y2, int color) {
        GuiQuadBatch batch = new GuiQuadBatch();
        batch.line(r.clip(), x1, y1, x2, y2, color);
        batch.flush(r);
    }

    static boolean clipLine(double p, double q, double[] t) {
        if (p == 0) return q >= 0;
        double v = q / p;
        if (p < 0) {
            if (v > t[1]) return false;
            t[0] = Math.max(t[0], v);
        } else {
            if (v < t[0]) return false;
            t[1] = Math.min(t[1], v);
        }
        return true;
    }

    static void tiles(UiRenderContext r, PixelRect b, MapClient m, MapViewState s, String dimension,
                      double x, double z, double zoom, int layer, FlatPins pins, UnexploredMapBackground background) {
        double dMinX = x - b.width() / 2.0 / zoom;
        double dMinZ = z - b.height() / 2.0 / zoom;
        double dMaxX = x + b.width() / 2.0 / zoom;
        double dMaxZ = z + b.height() / 2.0 / zoom;
        pins.nextFrame();
        int guiScale = MapWidgets.guiScale();
        List<MapTile> tiles = m.terrain().tiles(dimension, dMinX, dMinZ, dMaxX, dMaxZ, zoom * guiScale, layer, MapWidgets.currentViewRequest(m, s, dimension));
        pins.hold(m.terrain(), tiles);
        if (layer < 0) background.render(r, b, s);
        else r.fill(b, 0xff22252a);
        drawTiles(r, b, tiles, x, z, zoom);
    }

    static void drawTiles(UiRenderContext r, PixelRect b, List<MapTile> tiles, double x, double z, double zoom) {
        double cx = MapWidgets.cx(b);
        double cy = MapWidgets.cy(b);
        int guiScale = MapWidgets.guiScale();
        for (MapTile t : tiles) {
            DynamicMapTexture.setFilter(t.texture(),
                    MapWidgets.useLinearFilter(zoom, t.sourceSize(), guiScale),
                    MapWidgets.useMipmaps(zoom, t.sourceSize(), guiScale));
            float left = (float) (cx + (t.x() - x) * zoom);
            float top = (float) (cy + (t.z() - z) * zoom);
            float right = (float) (cx + (t.x() + (double) t.size() - x) * zoom);
            float bottom = (float) (cy + (t.z() + (double) t.size() - z) * zoom);
            float u0 = (float) ((t.x() - (double) t.sourceX()) / t.sourceSize());
            float v0 = (float) ((t.z() - (double) t.sourceZ()) / t.sourceSize());
            float u1 = (float) ((t.x() + (double) t.size() - t.sourceX()) / t.sourceSize());
            float v1 = (float) ((t.z() + (double) t.size() - t.sourceZ()) / t.sourceSize());
            if (!GuiQuadBatch.submitTexturedQuad(r, t.texture(), left, top, right, bottom, u0, v0, u1, v1, 0xffffffff)) {
                int il = MapWidgets.ir(left), it = MapWidgets.ir(top);
                r.texture(t.texture(), new PixelRect(il, it, MapWidgets.ir(right) - il, MapWidgets.ir(bottom) - it), u0, v0, u1, v1);
            }
        }
    }

    static Waypoint waypointAt(WidgetContext c, MapClient m, MapViewState s, double x, double y) {
        return waypointAt(c.bounds(), pointCache(c), m, s, x, y);
    }

    static Waypoint waypointAt(PixelRect bounds, PointCacheOwner cache, MapClient m, MapViewState s, double x, double y) {
        String d = MapWidgets.dim(s, m);
        Waypoint best = null;
        double bestDist = 9.0001;
        for (DisplayedWaypoint dw : displayedPoints(cache, m, s, d, false)) {
            double[] p = MapWidgets.point(bounds, s, dw.x(), dw.z(), dw.waypoint().y);
            double dist = Math.hypot(x - p[0], y - p[1]);
            if (dist <= bestDist) {
                bestDist = dist;
                best = dw.waypoint();
            }
        }
        return best;
    }

    static RadarContact radarAt(WidgetContext c, MapClient m, MapViewState s, double x, double y) {
        if (!s.showRadar || !Objects.equals(MapWidgets.dim(s, m), m.dimension())) return null;
        RadarContact best = null;
        double bestDist = 7.0001;
        for (RadarContact contact : m.radar(MapWidgets.partialTick(c))) {
            double[] p = MapWidgets.point(c.bounds(), s, contact.x(), contact.z(), contact.y());
            double dist = Math.hypot(x - p[0], y - p[1]);
            if (dist <= bestDist) {
                bestDist = dist;
                best = contact;
            }
        }
        return best;
    }

    static void drawMapLabel(UiRenderContext r, PixelRect bounds, double px, double py, String text, int color) {
        int width = r.textWidth(text);
        int height = r.fontHeight();
        float sx = (float) MapWidgets.snapPixel(px);
        float sy = (float) MapWidgets.snapPixel(py);
        float lx = sx + 5f;
        float ly = sy - 4f;
        if (lx + width + 4f > bounds.right() - 2f) lx = Math.max(bounds.x() + 2f, sx - 5f - width);
        ly = Math.max(bounds.y() + 2f, Math.min(bounds.bottom() - height - 2f, ly));
        MapMarkerPrimitives.drawSubpixelLabel(r, lx, ly, width, height, text, 0x90101318, color);
    }

    static void overlays(WidgetContext c, MapClient m, MapViewState s, String d) {
        PixelRect b = c.bounds();
        UiRenderContext r = c.render();
        GuiQuadBatch batch = new GuiQuadBatch();
        List<PixelRect> labels = new ArrayList<>();
        if (!s.isometric) {
            MapTrackOverlay.renderFlatOverlays(batch, r, b, m, s, d);
        } else {
            MapTrackOverlay.renderIsoOverlays(batch, b, m, s, d);
        }
        MapTrackOverlay.renderMeasurement(batch, r, b, s, d);
        MapTrackOverlay.renderChunkSelection(batch, r, b, s, d);
        MapTrackOverlay.renderCursorHighlight(c, batch, b, s, d);
        renderWaypoints(c, batch, r, b, m, s, d, labels);
        renderEntities(c, batch, r, b, m, s, d);
        batch.flushAll(r);
        renderPlayerArrow(c, batch, r, b, m, s, d);
    }

    private static void renderWaypoints(WidgetContext c, GuiQuadBatch batch, UiRenderContext r, PixelRect b,
                                        MapClient m, MapViewState s, String d, List<PixelRect> labels) {
        Waypoint target = MapWidgets.target(m, d);
        boolean declutter = s.zoom < 0.25;
        String focusedId = c.view() == null ? null : c.view().focusedNodeId();
        boolean textFocus = "search".equals(focusedId) || "manager_path".equals(focusedId);
        boolean showHeldNames = !textFocus && MapKeys.isHeld("names");
        int gs = MapWidgets.guiScale();
        double[] vb = s.isometric ? null : MapTrackOverlay.flatViewBounds(b, s, 16.0 / Math.max(0.01, s.zoom));
        // Track cluster representatives (sx, sy, hiddenCount) when zoomed out.
        List<double[]> clusters = declutter ? new ArrayList<>() : null;
        for (DisplayedWaypoint dw : displayedPoints(pointCache(c), m, s, d, false)) {
            Waypoint w = dw.waypoint();
            if (vb != null && (dw.x() < vb[0] || dw.x() > vb[1] || dw.z() < vb[2] || dw.z() > vb[3])) continue;
            double[] p = MapWidgets.point(b, s, dw.x(), dw.z(), w.y);
            if (!b.contains(p[0], p[1])) continue;
            boolean selected = s.selectedWaypoint != null && Objects.equals(w.id, s.selectedWaypoint.id);
            boolean hovered = Objects.equals(w.id, s.hoveredWaypointId) || Math.hypot(c.mouseX() - p[0], c.mouseY() - p[1]) < 9;
            boolean priority = w == target || selected || hovered;
            if (declutter && !priority) {
                boolean crowded = false;
                for (double[] existing : clusters) {
                    if (Math.hypot(p[0] - existing[0], p[1] - existing[1]) < 10.0) {
                        existing[2] += 1;
                        crowded = true;
                        break;
                    }
                }
                if (crowded) continue;
            }
            if (clusters != null) clusters.add(new double[]{p[0], p[1], 0});
            int markerSize = w == target ? 9 : 7;
            boolean emphasized = selected || hovered;
            int drawSize = MapMarkerPrimitives.waypointDrawSize(markerSize, emphasized);
            float rx = MapMarkerPrimitives.waypointOrigin(p[0], drawSize, gs);
            float ry = MapMarkerPrimitives.waypointOrigin(p[1], drawSize, gs);
            if (emphasized) {
                batch.rectOutline(rx - 3f, ry - 3f, drawSize + 6f, drawSize + 6f, 1f, selected ? 0xffffd45a : 0xff70dfff);
            }
            MapMarkerPrimitives.waypointMarker(batch, r, w, rx, ry, drawSize, dw.crossDimension() ? 225 : 255, emphasized, dw.crossDimension(), gs);
            if (selected || hovered || w == target || showHeldNames
                    || MapWidgets.bool(m, "waypoint.showAllNames", d)) {
                String label = dw.crossDimension() ? w.name + " [" + UiLabels.dimension(w.dimension) + "]" : w.name;
                int width = Minecraft.getInstance().font.width(label);
                if (width > 140) {
                    while (label.length() > 1 && Minecraft.getInstance().font.width(label + "…") > 140) {
                        label = label.substring(0, label.length() - 1);
                    }
                    label += "…";
                    width = Minecraft.getInstance().font.width(label);
                }
                int fontH = r.fontHeight();
                float lx = rx + drawSize + 2f;
                float ly = ry + (float) MapWidgets.snapPixel(drawSize * 0.5 - fontH * 0.5, gs);
                if (lx + width + 4f > b.right() - 2f) lx = Math.max(b.x() + 2f, rx - 2f - width);
                ly = Math.max(b.y() + 2f, Math.min(b.bottom() - fontH - 2f, ly));
                PixelRect box = new PixelRect((int) Math.floor(lx) - 2, (int) Math.floor(ly) - 1, width + 4, fontH + 2);
                boolean collision = false;
                for (PixelRect other : labels) {
                    if (box.x() < other.right() && box.right() > other.x() && box.y() < other.bottom() && box.bottom() > other.y()) {
                        collision = true;
                        break;
                    }
                }
                if (!collision || w == target || selected || hovered) {
                    labels.add(box);
                    String finalLabel = label;
                    float finalLx = lx, finalLy = ly;
                    int finalWidth = width;
                    int labelColor = dw.crossDimension() ? 0xffe0b8ff : 0xffffffff;
                    batch.defer(() -> MapMarkerPrimitives.drawSubpixelLabel(r, finalLx, finalLy, finalWidth, fontH, finalLabel, 0x90101318, labelColor));
                }
            }
        }
        if (clusters != null) {
            int fontH = r.fontHeight();
            for (double[] cl : clusters) {
                int extra = (int) cl[2];
                if (extra <= 0) continue;
                String badge = "+" + extra;
                int textW = Minecraft.getInstance().font.width(badge);
                float sx = (float) MapWidgets.snapPixel(cl[0], gs);
                float sy = (float) MapWidgets.snapPixel(cl[1], gs);
                float bx = sx + 4f;
                float by = sy - 8f;
                if (bx + textW + 2f > b.right() - 1f) bx = sx - textW - 5f;
                if (by < b.y() + 1f) by = sy + 4f;
                float finalBx = bx, finalBy = by;
                batch.defer(() -> MapMarkerPrimitives.drawSubpixelLabel(r, finalBx, finalBy, textW, fontH, 1, 1, badge, 0xc0101318, 0xffffe082));
            }
        }
    }

    private static void renderEntities(WidgetContext c, GuiQuadBatch batch, UiRenderContext r, PixelRect b,
                                       MapClient m, MapViewState s, String d) {
        if (!Objects.equals(d, m.dimension())) return;
        if (s.showRadar) {
            boolean showAvatars = MapWidgets.bool(m, "radar.showAvatars", d);
            boolean showHeightDiff = MapWidgets.bool(m, "radar.showHeightDifference", d);
            float pt = MapWidgets.partialTick(c);
            var localPlayer = Minecraft.getInstance().player;
            var interpolatedPlayer = localPlayer != null ? localPlayer.getPosition(pt) : null;
            var playerPos = m.currentPosition();
            Double playerY = interpolatedPlayer != null ? interpolatedPlayer.y : (playerPos == null ? null : playerPos.y());
            for (RadarContact contact : m.radar(pt)) {
                double[] p = MapWidgets.point(b, s, contact.x(), contact.z(), contact.y());
                if (!b.contains(p[0], p[1])) continue;
                MapMarkerPrimitives.radarMarker(batch, m, contact, p[0], p[1], playerY, 255, 0.0, showAvatars, showHeightDiff);
                if (Math.hypot(c.mouseX() - p[0], c.mouseY() - p[1]) < 7) {
                    String label = MapMarkerPrimitives.formatEntityLabel(m, d, contact);
                    if (playerPos != null) {
                        double px = interpolatedPlayer != null ? interpolatedPlayer.x : playerPos.x();
                        double pz = interpolatedPlayer != null ? interpolatedPlayer.z : playerPos.z();
                        label += " · " + Math.round(Math.hypot(contact.x() - px, contact.z() - pz)) + "m"
                                + (playerY == null ? "" : String.format(Locale.ROOT, " · Δ %+.0f", contact.y() - playerY));
                    }
                    double lx = p[0], ly = p[1];
                    String finalLabel = label;
                    batch.defer(() -> drawMapLabel(r, b, lx, ly, finalLabel, 0xffffffff));
                }
            }
        }
        if (s.showTeam && MapWidgets.bool(m, "player.teamPositions", d)) {
            for (var contact : m.teamPositions()) {
                if (Objects.equals(d, contact.dimension()) && contact.expiresAt() > System.currentTimeMillis()) {
                    double[] p = MapWidgets.point(b, s, contact.x(), contact.z(), contact.y());
                    if (b.contains(p[0], p[1])) {
                        MapMarkerPrimitives.renderTeamAvatar(batch, r, contact.id(), contact.name(), p[0], p[1], 255);
                        if (MapWidgets.radarNames(m, d, "player")) {
                            double lx = p[0], ly = p[1];
                            String name = contact.name();
                            batch.defer(() -> drawMapLabel(r, b, lx, ly, name, 0xffffffff));
                        }
                    }
                }
            }
        }
    }

    private static void renderPlayerArrow(WidgetContext c, GuiQuadBatch batch, UiRenderContext r, PixelRect b,
                                          MapClient m, MapViewState s, String d) {
        if (!Objects.equals(d, m.dimension())) return;
        Coordinates.Position pos = m.currentPosition();
        if (pos != null && MapWidgets.bool(m, "worldmap.showPlayer", d)) {
            float pt = MapWidgets.partialTick(c);
            var localPlayer = Minecraft.getInstance().player;
            if (localPlayer != null) {
                var interpolated = localPlayer.getPosition(pt);
                pos = new Coordinates.Position(interpolated.x, interpolated.y, interpolated.z, d);
            }
            double[] p = MapWidgets.point(b, s, pos.x(), pos.z(), pos.y());
            if (p[0] < b.x() - 16 || p[0] > b.right() + 16 || p[1] < b.y() - 16 || p[1] > b.bottom() + 16) return;
            double yaw = localPlayer == null ? 0 : localPlayer.getViewYRot(pt);
            if (s.isometric) {
                double a = Math.toRadians(yaw);
                double[] v = MapProjection.rotate(-Math.sin(a), Math.cos(a), s.orientation);
                double dx = 2 * (v[0] - v[1]);
                double dy = v[0] + v[1];
                yaw = Math.toDegrees(Math.atan2(-dx, dy));
            }
            MapMarkerPrimitives.playerMarker(batch, b, p[0], p[1], yaw, 255);
            batch.flushAll(r);
        }
    }

    static double[] pick(WidgetContext c, MapClient m, MapViewState s, double x, double y) {
        return pick(c.bounds(), m, s, x, y);
    }

    static double[] pick(PixelRect b, MapClient m, MapViewState s, double x, double y) {
        if (!s.isometric) {
            return new double[]{s.centerX + (x - MapWidgets.cx(b)) / s.zoom, s.centerZ + (y - MapWidgets.cy(b)) / s.zoom};
        }
        // Trace the screen ray through the recorded vertical extent, testing top and visible faces.
        double dx = (x - MapWidgets.cx(b)) / (2 * s.zoom);
        double dy = (y - MapWidgets.cy(b)) / s.zoom;
        String dim = MapWidgets.dim(s, m);
        int[] bounds = m.terrain().recordedHeightBounds(dim, -1);
        if (bounds == null) return null;
        return m.terrain().pickIsometric(dim, bounds[0], bounds[1], s.centerX, s.centerZ, dx, dy, s.orientation, s.heightScale,
                (wx, wz, col, lookup) -> pickColumnSpan(b, s, x, y, wx, wz, col, lookup));
    }

    /** Pure per-column isometric span hit test. Returns highest hit Y or {@link Double#NEGATIVE_INFINITY}. */
    static double pickColumnSpan(PixelRect b, MapViewState s, double x, double y, int wx, int wz,
                                 MapColumn col, java.util.function.BiFunction<Integer, Integer, MapColumn> neighborLookup) {
        double half = 2 * s.zoom;
        double verticalScale = 2 * s.heightScale * s.zoom;
        double bestY = Double.NEGATIVE_INFINITY;
        java.util.List<MapColumn.Span> spans = col.spans();
        int count = spans.isEmpty() ? 1 : spans.size();
        for (int i = 0; i < count; i++) {
            int sTop, sBot;
            boolean sGrounded;
            if (spans.isEmpty()) {
                sTop = col.height();
                sBot = col.height();
                sGrounded = true;
            } else {
                MapColumn.Span sp = spans.get(i);
                sTop = sp.topY();
                sBot = sp.bottomY();
                sGrounded = sp.grounded();
            }
            double[] top = MapWidgets.project(b, s, wx, wz, sTop);
            double vertical = y - top[1];
            double horizontal = x - top[0];
            boolean topExposed = i == 0 || spans.get(i - 1).bottomY() > sTop + 1;
            boolean hitTop = topExposed && Math.abs(horizontal) / half + Math.abs(vertical) / s.zoom <= 1;
            double hitY = Double.NEGATIVE_INFINITY;
            if (hitTop) {
                hitY = sTop;
            } else if (Math.abs(horizontal) <= half) {
                double faceTop = (1 - Math.abs(horizontal) / half) * s.zoom;
                if (vertical >= faceTop) {
                    double[] side = MapProjection.rotate(horizontal >= 0 ? 1 : 0, horizontal >= 0 ? 0 : 1, -s.orientation);
                    MapColumn neighbor = neighborLookup.apply(wx + (int) side[0], wz + (int) side[1]);
                    double[] sideHit = new double[]{Double.NEGATIVE_INFINITY};
                    MapColumn.visibleSideFaces(sTop, sBot, sGrounded, neighbor, (eBot, eTop, fadeStep) -> {
                        double iTop = faceTop + (sTop - eTop) * verticalScale;
                        double iBot = faceTop + (sTop - eBot + 1) * verticalScale;
                        if (vertical >= iTop && vertical <= iBot) {
                            double candidate = Math.max(eBot, Math.min(eTop, sTop - Math.floor((vertical - faceTop) / verticalScale)));
                            if (candidate > sideHit[0]) sideHit[0] = candidate;
                        }
                    });
                    hitY = sideHit[0];
                }
            }
            if (hitY > bestY) {
                bestY = hitY;
            }
        }
        return bestY;
    }
}
