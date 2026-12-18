package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import dev.fallacy.lib.ui.widget.WidgetContext;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.MapKeys;
import moe.liar.yangworldmap.client.RadarContact;
import moe.liar.yangworldmap.client.platform.DynamicMapTexture;
import moe.liar.yangworldmap.client.ui.UiLabels;
import moe.liar.yangworldmap.core.Coordinates;
import moe.liar.yangworldmap.core.MapProjection;
import moe.liar.yangworldmap.core.Route;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.terrain.MapColumn;
import moe.liar.yangworldmap.terrain.MapTile;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/** Shared map tile, overlay, marker, vector geometry, and picking helpers used across map widgets. */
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

        void touch(TerrainEngine owner, String dim, int layer, int x0, int z0, int x1, int z1) {
            terrain = owner;
            owner.touchRenderRegions(this, dim, layer, x0, z0, x1, z1);
        }

        @Override
        public void close() {
            if (terrain != null) {
                terrain.unpinTiles(tiles);
                terrain.releaseRenderRegions(this);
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

    static void fillRectOutline(UiRenderContext r, PixelRect clip, int x0, int y0, int x1, int y1, int fillColor, int outlineColor) {
        int left = Math.max(clip.x(), x0);
        int top = Math.max(clip.y(), y0);
        int right = Math.min(clip.right(), x1);
        int bottom = Math.min(clip.bottom(), y1);
        if (right <= left || bottom <= top) return;
        if (fillColor != 0) r.fill(left, top, right - left, bottom - top, fillColor);
        if (outlineColor != 0 && (right - left) >= 2 && (bottom - top) >= 2) {
            if (y0 >= clip.y() && y0 < clip.bottom()) r.fill(left, y0, right - left, 1, outlineColor);
            if (y1 - 1 >= clip.y() && y1 - 1 < clip.bottom()) r.fill(left, y1 - 1, right - left, 1, outlineColor);
            if (x0 >= clip.x() && x0 < clip.right()) r.fill(x0, top, 1, bottom - top, outlineColor);
            if (x1 - 1 >= clip.x() && x1 - 1 < clip.right()) r.fill(x1 - 1, top, 1, bottom - top, outlineColor);
        }
    }

    static void drawProjectedBox(UiRenderContext r, PixelRect b, MapViewState s, double minX, double minZ, double maxX, double maxZ, double y, int color) {
        double[] c00 = MapWidgets.project(b, s, minX, minZ, y);
        double[] c10 = MapWidgets.project(b, s, maxX, minZ, y);
        double[] c11 = MapWidgets.project(b, s, maxX, maxZ, y);
        double[] c01 = MapWidgets.project(b, s, minX, maxZ, y);
        line(r, c00[0], c00[1], c10[0], c10[1], color);
        line(r, c10[0], c10[1], c11[0], c11[1], color);
        line(r, c11[0], c11[1], c01[0], c01[1], color);
        line(r, c01[0], c01[1], c00[0], c00[1], color);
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
            try {
                var meta = m.terrain().dimensionMetadata(d);
                if (meta != null && Double.isFinite(meta.coordinateScale()) && meta.coordinateScale() > 0) {
                    return meta.coordinateScale();
                }
            } catch (IOException ignored) { }
        }
        return MapProjection.fallbackCoordinateScale(d);
    }

    static String convertedCoords(MapClient m, String d, double x, double z) {
        String target = "minecraft:the_nether".equals(d)
                ? "minecraft:overworld"
                : "minecraft:overworld".equals(d) ? "minecraft:the_nether" : null;
        if (target == null) return "";
        double factor = scaleForDimension(m, d) / scaleForDimension(m, target);
        return String.format(Locale.ROOT, "%d, %d", MapWidgets.floor(x * factor), MapWidgets.floor(z * factor));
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

    static void dot(UiRenderContext r, double x, double y, int size, int color) {
        r.fill(MapWidgets.ir(x) - size / 2, MapWidgets.ir(y) - size / 2, size, size, MapWidgets.color(color));
    }

    static void waypointMarker(UiRenderContext r, Waypoint w, double x, double y, int size) {
        waypointMarker(r, w, x, y, size, 255);
    }

    static void waypointMarker(UiRenderContext r, Waypoint w, double x, double y, int size, int alpha) {
        if (alpha <= 0) return;
        int c = MapWidgets.withAlpha(w.color, alpha);
        if (w.icon == null || w.icon.isBlank()) {
            r.fill(MapWidgets.ir(x) - size / 2, MapWidgets.ir(y) - size / 2, size, size, c);
        } else {
            r.text(w.icon, MapWidgets.ir(x) - Minecraft.getInstance().font.width(w.icon) / 2, MapWidgets.ir(y) - 4, c, true);
        }
    }

    static void radarMarker(UiRenderContext r, MapClient m, RadarContact contact, double x, double y, String dimension) {
        radarMarker(r, m, contact, x, y, dimension, 255);
    }

    static void radarMarker(UiRenderContext r, MapClient m, RadarContact contact, double x, double y, String dimension, int hudAlpha) {
        if (hudAlpha <= 0) return;
        var position = m.currentPosition();
        Double py = position == null ? null : position.y();
        double difference = py == null ? 0 : contact.y() - py;
        int elevAlpha = (int) Math.max(90, 255 - Math.min(165, Math.abs(difference) * 3));
        int alpha = Math.max(1, (int) Math.round(elevAlpha * (hudAlpha / 255.0)));
        int markerColor = (alpha << 24) | (contact.color() & 0xffffff);
        boolean avatar = false;
        if (MapWidgets.bool(m, "radar.showAvatars", dimension)
                && "player".equals(contact.category())
                && Minecraft.getInstance().level != null) {
            for (var player : Minecraft.getInstance().level.players()) {
                if (player.getUUID().toString().equals(contact.id())) {
                    try {
                        var texture = player.getSkin().body().texturePath();
                        var rect = new PixelRect(MapWidgets.ir(x) - 4, MapWidgets.ir(y) - 4, 8, 8);
                        r.textureTinted(texture, rect, 8f / 64, 8f / 64, 16f / 64, 16f / 64, (alpha << 24) | 0xffffff);
                        r.textureTinted(texture, rect, 40f / 64, 8f / 64, 48f / 64, 16f / 64, (alpha << 24) | 0xffffff);
                        avatar = true;
                    } catch (RuntimeException ignored) { }
                    break;
                }
            }
        }
        if (!avatar) {
            if (difference > 4) {
                line(r, x, y - 4, x - 4, y + 3, markerColor);
                line(r, x, y - 4, x + 4, y + 3, markerColor);
                line(r, x - 4, y + 3, x + 4, y + 3, markerColor);
            } else if (difference < -4) {
                line(r, x, y + 4, x - 4, y - 3, markerColor);
                line(r, x, y + 4, x + 4, y - 3, markerColor);
                line(r, x - 4, y - 3, x + 4, y - 3, markerColor);
            } else {
                int s = "player".equals(contact.category()) ? 5 : 4;
                r.fill(MapWidgets.ir(x) - 2, MapWidgets.ir(y) - 2, s, s, markerColor);
            }
        }
        if (MapWidgets.bool(m, "radar.showHeightDifference", dimension) && py != null && Math.abs(contact.y() - py) > 4) {
            r.text(contact.y() > py ? "↑" : "↓", MapWidgets.ir(x) + 3, MapWidgets.ir(y) - 6, markerColor, true);
        }
    }

    static void playerArrow(UiRenderContext r, double x, double y, double yaw) {
        playerArrow(r, x, y, yaw, 255);
    }

    static void playerArrow(UiRenderContext r, double x, double y, double yaw, int alpha) {
        if (alpha <= 0) return;
        double a = Math.toRadians(yaw);
        double dx = -Math.sin(a);
        double dz = Math.cos(a);
        int shadow = MapWidgets.withAlpha(0x0b0d10, Math.min(255, alpha));
        int fill = MapWidgets.withAlpha(0xffffff, alpha);
        line(r, x + dx * 6, y + dz * 6 + 1, x - dx * 4 - dz * 3, y - dz * 4 + dx * 3 + 1, shadow);
        line(r, x + dx * 6, y + dz * 6 + 1, x - dx * 4 + dz * 3, y - dz * 4 - dx * 3 + 1, shadow);
        line(r, x + dx * 6, y + dz * 6, x - dx * 4 - dz * 3, y - dz * 4 + dx * 3, fill);
        line(r, x + dx * 6, y + dz * 6, x - dx * 4 + dz * 3, y - dz * 4 - dx * 3, fill);
    }

    static void line(UiRenderContext r, double x1, double y1, double x2, double y2, int color) {
        PixelRect clip = r.clip();
        double dx = x2 - x1;
        double dy = y2 - y1;
        double[] range = {0, 1};
        if (!clipLine(-dx, x1 - clip.x(), range)
                || !clipLine(dx, clip.right() - 1 - x1, range)
                || !clipLine(-dy, y1 - clip.y(), range)
                || !clipLine(dy, clip.bottom() - 1 - y1, range)) {
            return;
        }
        x2 = x1 + dx * range[1];
        y2 = y1 + dy * range[1];
        x1 += dx * range[0];
        y1 += dy * range[0];
        int n = Math.min(4096, (int) Math.ceil(Math.max(Math.abs(x2 - x1), Math.abs(y2 - y1))));
        if (n == 0) {
            dot(r, x1, y1, 1, color);
            return;
        }
        for (int i = 0; i <= n; i++) {
            dot(r, x1 + (x2 - x1) * i / n, y1 + (y2 - y1) * i / n, 1, color);
        }
    }

    private static boolean clipLine(double p, double q, double[] t) {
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
                      double x, double z, double zoom, int layer, FlatPins pins) {
        double dMinX = x - b.width() / 2.0 / zoom;
        double dMinZ = z - b.height() / 2.0 / zoom;
        double dMaxX = x + b.width() / 2.0 / zoom;
        double dMaxZ = z + b.height() / 2.0 / zoom;
        int minX = MapWidgets.floor(dMinX);
        int minZ = MapWidgets.floor(dMinZ);
        int maxX = MapWidgets.floor(Math.nextDown(dMaxX));
        int maxZ = MapWidgets.floor(Math.nextDown(dMaxZ));
        pins.nextFrame();
        pins.touch(m.terrain(), dimension, layer, minX, minZ, maxX, maxZ);
        List<MapTile> tiles = m.terrain().tiles(dimension, dMinX, dMinZ, dMaxX, dMaxZ, zoom, layer, MapWidgets.viewRequest(m, s, dimension, false));
        pins.hold(m.terrain(), tiles);
        if (layer < 0) UnexploredMapBackground.render(r, b, s);
        else r.fill(b, 0xff22252a);
        drawTiles(r, b, tiles, x, z, zoom);
    }

    static void drawTiles(UiRenderContext r, PixelRect b, List<MapTile> tiles, double x, double z, double zoom) {
        double cx = MapWidgets.cx(b);
        double cy = MapWidgets.cy(b);
        for (MapTile t : tiles) {
            DynamicMapTexture.setLinearFilter(t.texture(), MapWidgets.useLinearFilter(zoom, t.sourceSize()));
            int left = MapWidgets.ir(cx + (t.x() - x) * zoom);
            int top = MapWidgets.ir(cy + (t.z() - z) * zoom);
            int right = MapWidgets.ir(cx + (t.x() + (double) t.size() - x) * zoom);
            int bottom = MapWidgets.ir(cy + (t.z() + (double) t.size() - z) * zoom);
            float u0 = (float) ((t.x() - (double) t.sourceX()) / t.sourceSize());
            float v0 = (float) ((t.z() - (double) t.sourceZ()) / t.sourceSize());
            float u1 = (float) ((t.x() + (double) t.size() - t.sourceX()) / t.sourceSize());
            float v1 = (float) ((t.z() + (double) t.size() - t.sourceZ()) / t.sourceSize());
            r.texture(t.texture(), new PixelRect(left, top, right - left, bottom - top), u0, v0, u1, v1);
        }
    }

    static void grid(UiRenderContext r, PixelRect b, MapViewState s, int spacing, int color) {
        if (spacing * s.zoom < 5) return;
        double left = s.centerX - b.width() / 2.0 / s.zoom;
        double right = s.centerX + b.width() / 2.0 / s.zoom;
        double top = s.centerZ - b.height() / 2.0 / s.zoom;
        double bottom = s.centerZ + b.height() / 2.0 / s.zoom;
        for (double x = Math.ceil(left / spacing) * spacing; x <= right; x += spacing) {
            r.fill(MapWidgets.ir(MapWidgets.cx(b) + (x - s.centerX) * s.zoom), b.y(), 1, b.height(), color);
        }
        for (double z = Math.ceil(top / spacing) * spacing; z <= bottom; z += spacing) {
            r.fill(b.x(), MapWidgets.ir(MapWidgets.cy(b) + (z - s.centerZ) * s.zoom), b.width(), 1, color);
        }
    }

    static Waypoint waypointAt(WidgetContext c, MapClient m, MapViewState s, double x, double y) {
        return waypointAt(c.bounds(), m, s, x, y);
    }

    static Waypoint waypointAt(PixelRect bounds, MapClient m, MapViewState s, double x, double y) {
        String d = MapWidgets.dim(s, m);
        Waypoint best = null;
        double bestDist = 8.0001;
        for (Waypoint w : shownPoints(m, s, d, false)) {
            double[] p = MapWidgets.point(bounds, s, w.x, w.z, w.y);
            double dist = Math.hypot(x - p[0], y - p[1]);
            if (dist <= bestDist) {
                bestDist = dist;
                best = w;
            }
        }
        return best;
    }

    static RadarContact radarAt(WidgetContext c, MapClient m, MapViewState s, double x, double y) {
        if (!s.showRadar || !Objects.equals(MapWidgets.dim(s, m), m.dimension())) return null;
        RadarContact best = null;
        double bestDist = 7.0001;
        for (RadarContact contact : m.radar(c.delta())) {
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
        int lx = MapWidgets.ir(px) + 5;
        int ly = MapWidgets.ir(py) - 4;
        if (lx + width + 4 > bounds.right() - 2) lx = Math.max(bounds.x() + 2, MapWidgets.ir(px) - 5 - width);
        ly = Math.max(bounds.y() + 2, Math.min(bounds.bottom() - height - 2, ly));
        r.fill(lx - 2, ly - 1, width + 4, height + 2, 0x90101318);
        r.text(text, lx, ly, color, true);
    }

    static void overlays(WidgetContext c, MapClient m, MapViewState s, String d) {
        PixelRect b = c.bounds();
        UiRenderContext r = c.render();
        List<PixelRect> labels = new ArrayList<>();
        if (!s.isometric) {
            renderFlatOverlays(r, b, m, s, d);
        } else if (s.showClaims) {
            for (var claim : m.claims()) {
                if (Objects.equals(claim.dimension(), d)) {
                    drawProjectedBox(r, b, s, claim.minX(), claim.minZ(), claim.maxX() + 1, claim.maxZ() + 1, 64, MapWidgets.withAlpha(claim.color(), 220));
                }
            }
        }
        renderMeasurement(r, b, s, d);
        renderChunkSelection(r, b, s, d);
        renderCursorHighlight(c, r, b, s, d);
        renderWaypoints(c, r, b, m, s, d, labels);
        renderEntitiesAndPlayer(c, r, b, m, s, d);
    }

    private static void renderFlatOverlays(UiRenderContext r, PixelRect b, MapClient m, MapViewState s, String d) {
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
                                fillRectOutline(r, b, x0, y0, x1, y1, 0x3839d353, 0);
                            }
                        }
                    }
                }
            }
        }
        if (s.chunkGrid || MapWidgets.bool(m, "worldmap.chunkGrid", d)) grid(r, b, s, 16, 0x66555555);
        if (s.regionGrid || MapWidgets.bool(m, "worldmap.regionGrid", d)) grid(r, b, s, 512, 0x99ffffff);
        if (Objects.equals(d, m.dimension()) && Minecraft.getInstance().level != null) {
            var border = Minecraft.getInstance().level.getWorldBorder();
            double left = cxCenter + (border.getMinX() - s.centerX) * s.zoom;
            double right = cxCenter + (border.getMaxX() - s.centerX) * s.zoom;
            double top = cyCenter + (border.getMinZ() - s.centerZ) * s.zoom;
            double bottom = cyCenter + (border.getMaxZ() - s.centerZ) * s.zoom;
            if (left >= b.x() && left < b.right()) r.fill(MapWidgets.ir(left), b.y(), 1, b.height(), 0xffff6666);
            if (right >= b.x() && right < b.right()) r.fill(MapWidgets.ir(right), b.y(), 1, b.height(), 0xffff6666);
            if (top >= b.y() && top < b.bottom()) r.fill(b.x(), MapWidgets.ir(top), b.width(), 1, 0xffff6666);
            if (bottom >= b.y() && bottom < b.bottom()) r.fill(b.x(), MapWidgets.ir(bottom), b.width(), 1, 0xffff6666);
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
                        line(r, aa[0], aa[1], pp[0], pp[1], 0xfff0c050);
                    }
                }
            }
        }
        if (s.showTrack && MapWidgets.bool(m, "navigation.track", d)) {
            for (var segment : m.track().segments) {
                for (int i = 1; i < segment.size(); i++) {
                    var a = segment.get(i - 1);
                    var p = segment.get(i);
                    if (Objects.equals(a.dimension(), d) && Objects.equals(p.dimension(), d)) {
                        double[] aa = MapWidgets.point(b, s, a.x(), a.z(), a.y());
                        double[] pp = MapWidgets.point(b, s, p.x(), p.z(), p.y());
                        line(r, aa[0], aa[1], pp[0], pp[1], 0xff65c4ed);
                    }
                }
            }
        }
        if (s.showClaims) {
            for (var claim : m.claims()) {
                if (!Objects.equals(claim.dimension(), d)) continue;
                int x0 = MapWidgets.ir(cxCenter + (claim.minX() - s.centerX) * s.zoom);
                int y0 = MapWidgets.ir(cyCenter + (claim.minZ() - s.centerZ) * s.zoom);
                int x1 = MapWidgets.ir(cxCenter + (claim.maxX() + 1 - s.centerX) * s.zoom);
                int y1 = MapWidgets.ir(cyCenter + (claim.maxZ() + 1 - s.centerZ) * s.zoom);
                fillRectOutline(r, b, x0, y0, x1, y1, MapWidgets.withAlpha(claim.color(), 48), MapWidgets.withAlpha(claim.color(), 210));
                if (x1 - x0 >= 48 && y1 - y0 >= 16 && claim.label() != null && !claim.label().isBlank()) {
                    drawMapLabel(r, b, Math.max(b.x() + 4, x0 + 2), Math.max(b.y() + 6, y0 + 8), claim.label(), MapWidgets.withAlpha(claim.color(), 255));
                }
            }
        }
    }

    private static void renderMeasurement(UiRenderContext r, PixelRect b, MapViewState s, String d) {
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
                line(r, aa[0], aa[1], pp[0], pp[1], 0xff4ee2ec);
            }
            double[] pt = MapWidgets.point(b, s, w.x, w.z, w.y);
            if (b.contains(pt[0], pt[1])) dot(r, pt[0], pt[1], 5, 0xff4ee2ec);
            lastScreen = pt;
            prev = w;
        }
        if (lastScreen != null && s.measurement.size() >= 2 && b.contains(lastScreen[0], lastScreen[1])) {
            drawMapLabel(r, b, lastScreen[0], lastScreen[1], String.format(Locale.ROOT, "%.1f m", totalH), 0xff4ee2ec);
        }
    }

    private static void renderChunkSelection(UiRenderContext r, PixelRect b, MapViewState s, String d) {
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
            fillRectOutline(r, b, x0, y0, x1, y1, 0x3858a6ff, 0xd858a6ff);
            int wChunks = s.selectionMaxChunkX - s.selectionMinChunkX + 1;
            int hChunks = s.selectionMaxChunkZ - s.selectionMinChunkZ + 1;
            String tag = Component.translatable("yangworldmap.ui.chunks_selected", s.selectedChunkCount(), wChunks, hChunks).getString();
            drawMapLabel(r, b, Math.max(b.x() + 4, x0 + 2), Math.max(b.y() + 8, y0 + 8), tag, 0xff9ecbff);
        } else {
            double hy = s.cursorY != null ? s.cursorY : 64.0;
            drawProjectedBox(r, b, s, minX, minZ, maxX, maxZ, hy, 0xd858a6ff);
        }
    }

    private static void renderCursorHighlight(WidgetContext c, UiRenderContext r, PixelRect b, MapViewState s, String d) {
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
                fillRectOutline(r, b, x0, y0, x1, y1, chunkFill, chunkOutline);
            }
            if (s.zoom >= 4.0 && hlBx != null && hlBz != null) {
                int bx0 = MapWidgets.ir(MapWidgets.cx(b) + (hlBx - s.centerX) * s.zoom);
                int by0 = MapWidgets.ir(MapWidgets.cy(b) + (hlBz - s.centerZ) * s.zoom);
                int bx1 = MapWidgets.ir(MapWidgets.cx(b) + (hlBx + 1 - s.centerX) * s.zoom);
                int by1 = MapWidgets.ir(MapWidgets.cy(b) + (hlBz + 1 - s.centerZ) * s.zoom);
                fillRectOutline(r, b, bx0, by0, bx1, by1, 0, lockedMenu ? 0xffffd45a : 0xbbffd45a);
            }
        } else {
            double hy = s.cursorY != null ? s.cursorY : 64.0;
            drawProjectedBox(r, b, s, cMinX, cMinZ, cMinX + 16, cMinZ + 16, hy, chunkOutline);
            if (s.zoom >= 4.0 && hlBx != null && hlBz != null) {
                drawProjectedBox(r, b, s, hlBx, hlBz, hlBx + 1, hlBz + 1, hy, lockedMenu ? 0xffffd45a : 0xbbffd45a);
            }
        }
    }

    private static void renderWaypoints(WidgetContext c, UiRenderContext r, PixelRect b, MapClient m, MapViewState s, String d, List<PixelRect> labels) {
        Waypoint target = MapWidgets.target(m, d);
        for (Waypoint w : shownPoints(m, s, d, false)) {
            double[] p = MapWidgets.point(b, s, w.x, w.z, w.y);
            if (!b.contains(p[0], p[1])) continue;
            boolean selected = s.selectedWaypoint != null && Objects.equals(w.id, s.selectedWaypoint.id);
            boolean hovered = Objects.equals(w.id, s.hoveredWaypointId);
            if (selected || hovered) {
                r.outline(new PixelRect(MapWidgets.ir(p[0]) - 8, MapWidgets.ir(p[1]) - 8, 17, 17), 1, selected ? 0xffffd45a : 0xff70dfff);
            }
            waypointMarker(r, w, p[0], p[1], w == target ? 7 : 5);
            if (selected || hovered || w == target || MapKeys.isHeld("names")
                    || MapWidgets.bool(m, "waypoint.showAllNames", d)
                    || Math.hypot(c.mouseX() - p[0], c.mouseY() - p[1]) < 8) {
                String label = w.name;
                int width = Minecraft.getInstance().font.width(label);
                if (width > 120) {
                    while (label.length() > 1 && Minecraft.getInstance().font.width(label + "…") > 120) {
                        label = label.substring(0, label.length() - 1);
                    }
                    label += "…";
                    width = Minecraft.getInstance().font.width(label);
                }
                int lx = MapWidgets.ir(p[0]) + 5;
                int ly = MapWidgets.ir(p[1]) - 4;
                if (lx + width + 4 > b.right() - 2) lx = Math.max(b.x() + 2, MapWidgets.ir(p[0]) - 5 - width);
                ly = Math.max(b.y() + 2, Math.min(b.bottom() - r.fontHeight() - 2, ly));
                PixelRect box = new PixelRect(lx - 2, ly - 1, width + 4, r.fontHeight() + 2);
                boolean collision = false;
                for (PixelRect other : labels) {
                    if (box.x() < other.right() && box.right() > other.x() && box.y() < other.bottom() && box.bottom() > other.y()) {
                        collision = true;
                        break;
                    }
                }
                if (!collision || w == target || selected || hovered) {
                    labels.add(box);
                    r.fill(box, 0x90101318);
                    r.text(label, lx, ly, 0xffffffff, true);
                }
            }
        }
    }

    private static void renderEntitiesAndPlayer(WidgetContext c, UiRenderContext r, PixelRect b, MapClient m, MapViewState s, String d) {
        if (!Objects.equals(d, m.dimension())) return;
        if (s.showRadar) {
            for (RadarContact contact : m.radar(c.delta())) {
                double[] p = MapWidgets.point(b, s, contact.x(), contact.z(), contact.y());
                if (!b.contains(p[0], p[1])) continue;
                radarMarker(r, m, contact, p[0], p[1], d);
                if (Math.hypot(c.mouseX() - p[0], c.mouseY() - p[1]) < 7) {
                    var player = m.currentPosition();
                    String label = (MapWidgets.radarNames(m, d, contact.category()) ? contact.name() + "  " : "") + contact.type();
                    if (player != null) {
                        label += "  " + Math.round(Math.hypot(contact.x() - player.x(), contact.z() - player.z())) + "m"
                                + (player.y() == null ? "" : String.format(Locale.ROOT, "  %+.0f", contact.y() - player.y()));
                    }
                    drawMapLabel(r, b, p[0], p[1], label, 0xffffffff);
                }
            }
        }
        if (s.showTeam && MapWidgets.bool(m, "player.teamPositions", d)) {
            for (var contact : m.teamPositions()) {
                if (Objects.equals(d, contact.dimension()) && contact.expiresAt() > System.currentTimeMillis()) {
                    double[] p = MapWidgets.point(b, s, contact.x(), contact.z(), contact.y());
                    if (b.contains(p[0], p[1])) {
                        dot(r, p[0], p[1], 5, 0xff70d0ff);
                        if (MapWidgets.radarNames(m, d, "player")) drawMapLabel(r, b, p[0], p[1], contact.name(), 0xffffffff);
                    }
                }
            }
        }
        Coordinates.Position pos = m.currentPosition();
        if (pos != null && MapWidgets.bool(m, "worldmap.showPlayer", d)) {
            double[] p = MapWidgets.point(b, s, pos.x(), pos.z(), pos.y());
            double yaw = Minecraft.getInstance().player == null ? 0 : Minecraft.getInstance().player.getViewYRot(c.delta());
            if (s.isometric) {
                double a = Math.toRadians(yaw);
                double[] v = MapProjection.rotate(-Math.sin(a), Math.cos(a), s.orientation);
                double dx = 2 * (v[0] - v[1]);
                double dy = v[0] + v[1];
                yaw = Math.toDegrees(Math.atan2(-dx, dy));
            }
            playerArrow(r, p[0], p[1], yaw);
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
        double bestDepth = Double.NEGATIVE_INFINITY;
        double bestY = Double.NEGATIVE_INFINITY;
        double[] best = null;
        for (int h = bounds[0] - 4; h <= bounds[1]; h++) {
            double sum = dy + (h - 64) * 2 * s.heightScale;
            double[] v = MapProjection.unrotate((sum + dx) / 2, (sum - dx) / 2, s.orientation);
            int baseX = MapWidgets.floor(s.centerX + v[0]);
            int baseZ = MapWidgets.floor(s.centerZ + v[1]);
            for (int ox = -1; ox <= 1; ox++) {
                for (int oz = -1; oz <= 1; oz++) {
                    int wx = baseX + ox;
                    int wz = baseZ + oz;
                    MapColumn col = m.terrain().cachedColumn(dim, -1, wx, wz);
                    if (col == null) continue;
                    double[] rotated = MapProjection.rotate(wx - s.centerX, wz - s.centerZ, s.orientation);
                    double order = rotated[0] + rotated[1];
                    if (order < bestDepth) continue;
                    double hitY = pickColumnSpan(b, s, x, y, wx, wz, col,
                            (nx, nz) -> m.terrain().cachedColumn(dim, -1, nx, nz));
                    if (hitY != Double.NEGATIVE_INFINITY && (order > bestDepth || hitY > bestY)) {
                        bestDepth = order;
                        bestY = hitY;
                        best = new double[]{wx, wz, hitY};
                    }
                }
            }
        }
        return best;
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
