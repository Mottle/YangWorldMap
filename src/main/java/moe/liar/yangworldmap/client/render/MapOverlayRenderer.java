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
        String target = MapProjection.counterpartDimension(d);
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

    record DisplayedWaypoint(Waypoint waypoint, double x, double z, boolean crossDimension) {}

    /** Waypoints to display in dimension {@code d}, including optional 1:8 Overworld/Nether cross-dimension projections. */
    static List<DisplayedWaypoint> displayedPoints(MapClient m, MapViewState view, String d, boolean minimap) {
        if (!MapWidgets.bool(m, "waypoint.enabled", d)
                || !MapWidgets.bool(m, minimap ? "waypoint.showOnMinimap" : "waypoint.showOnMap", d)) {
            return List.of();
        }
        List<Waypoint> local = shownPoints(m, view, d, minimap);
        List<DisplayedWaypoint> result = new ArrayList<>(local.size());
        Set<String> linkedTargets = new HashSet<>();
        for (Waypoint w : local) {
            result.add(new DisplayedWaypoint(w, w.x, w.z, false));
            if (w.linkedPortalId != null && !w.linkedPortalId.isBlank()) {
                linkedTargets.add(w.linkedPortalId);
            }
        }
        if (MapWidgets.setting(m, SettingKeys.WAYPOINT_CROSS_DIMENSION, d)) {
            String other = MapProjection.counterpartDimension(d);
            if (other != null) {
                double factor = scaleForDimension(m, other) / scaleForDimension(m, d);
                for (Waypoint w : shownPoints(m, view, other, minimap)) {
                    if (w.id != null && linkedTargets.contains(w.id)) continue;
                    result.add(new DisplayedWaypoint(w, w.x * factor, w.z * factor, true));
                }
            }
        }
        return result;
    }

    /** Short badge glyph for a waypoint: custom icon, typed symbol, or uppercased name initial. */
    static String waypointBadgeSymbol(Waypoint w) {
        if (w.icon != null && !w.icon.isBlank()) return w.icon;
        if ("death".equals(w.type)) return "✕";
        if ("temporary".equals(w.type)) return "◎";
        if ("portal".equals(w.type)) return "◈";
        if (w.name != null) {
            String trimmed = w.name.trim();
            if (!trimmed.isEmpty()) {
                int cp = trimmed.codePointAt(0);
                return new String(Character.toChars(cp)).toUpperCase(Locale.ROOT);
            }
        }
        return "◆";
    }

    static void waypointMarker(GuiQuadBatch batch, UiRenderContext r,
                               Waypoint w, double x, double y, int size, int alpha) {
        waypointMarker(batch, r, w, x, y, size, alpha, false, false);
    }

    static void waypointMarker(GuiQuadBatch batch, UiRenderContext r,
                               Waypoint w, double x, double y, int size, int alpha,
                               boolean emphasized, boolean crossDimension) {
        if (alpha <= 0) return;
        int drawSize = Math.max(emphasized ? 13 : 11, size + (emphasized ? 4 : 3));
        double half = drawSize * 0.5;
        float rx = (float) MapWidgets.snapPixel(x - half);
        float ry = (float) MapWidgets.snapPixel(y - half);
        int bg = MapWidgets.withAlpha(w.color, alpha);
        int dark = MapWidgets.withAlpha(0x0b0d10, Math.min(220, alpha));
        int rim = crossDimension
                ? MapWidgets.withAlpha(0xc070ff, alpha)
                : emphasized
                        ? MapWidgets.withAlpha(0xffe082, alpha)
                        : MapWidgets.withAlpha(0xffffff, Math.min(210, alpha));
        batch.rect(rx - 1, ry - 1, drawSize + 2, drawSize + 2, dark);
        batch.rect(rx, ry, drawSize, drawSize, rim);
        batch.rect(rx + 1, ry + 1, drawSize - 2, drawSize - 2, bg);
        String symbol = waypointBadgeSymbol(w);
        int sw = Minecraft.getInstance().font.width(symbol);
        int tx = MapWidgets.ir(x) - sw / 2;
        int ty = MapWidgets.ir(y) - 4;
        int textColor = MapWidgets.withAlpha(0xffffff, alpha);
        batch.defer(() -> r.text(symbol, tx, ty, textColor, true));
    }

    static int mobAccentColor(RadarContact contact) {
        String t = contact.type() == null ? "" : contact.type();
        return switch (t) {
            case "minecraft:creeper" -> 0xff52d652;
            case "minecraft:skeleton", "minecraft:stray", "minecraft:bogged" -> 0xffe2dfd3;
            case "minecraft:wither_skeleton" -> 0xff3b3b42;
            case "minecraft:enderman" -> 0xffb455ff;
            case "minecraft:spider", "minecraft:cave_spider" -> 0xffb82828;
            case "minecraft:blaze" -> 0xffffaa22;
            case "minecraft:ghast" -> 0xfff4f4f4;
            case "minecraft:piglin", "minecraft:piglin_brute", "minecraft:zombified_piglin" -> 0xffd97e54;
            case "minecraft:warden" -> 0xff1ea39a;
            case "minecraft:ender_dragon", "minecraft:wither" -> 0xffffcc33;
            case "minecraft:zombie", "minecraft:husk", "minecraft:drowned" -> 0xff55a85e;
            case "minecraft:villager", "minecraft:wandering_trader" -> 0xffd4a25a;
            case "minecraft:iron_golem" -> 0xffd8d8d0;
            default -> contact.color();
        };
    }

    static String formatEntityLabel(MapClient m, String dimension, RadarContact contact) {
        String typeLabel = UiLabels.entityType(contact.type());
        boolean showName = MapWidgets.radarNames(m, dimension, contact.category())
                && contact.name() != null && !contact.name().isBlank();
        if (!showName) return typeLabel;
        if ("player".equals(contact.category()) || contact.name().equals(typeLabel)) return contact.name();
        return contact.name() + " (" + typeLabel + ")";
    }

    private static void deferEntityIcon(GuiQuadBatch batch, UiRenderContext r,
                                        EntityIconResolver.EntityIcon icon,
                                        float x0, float y0, float x1, float y1, int alpha) {
        int tint = (alpha << 24) | 0xffffff;
        var face = icon.face();
        var overlay = icon.overlay();
        var texture = icon.texture();
        boolean hasOverlay = overlay != null;
        float ou0 = hasOverlay ? overlay.u0() : 0f;
        float ov0 = hasOverlay ? overlay.v0() : 0f;
        float ou1 = hasOverlay ? overlay.u1() : 0f;
        float ov1 = hasOverlay ? overlay.v1() : 0f;
        batch.defer(() -> {
            if (!GuiQuadBatch.submitTexturedLayers(r, texture, x0, y0, x1, y1,
                    face.u0(), face.v0(), face.u1(), face.v1(),
                    hasOverlay, ou0, ov0, ou1, ov1, tint)) {
                var rect = new PixelRect(MapWidgets.ir(x0), MapWidgets.ir(y0),
                        Math.max(1, MapWidgets.ir(x1 - x0)), Math.max(1, MapWidgets.ir(y1 - y0)));
                r.textureTinted(texture, rect, face.u0(), face.v0(), face.u1(), face.v1(), tint);
                if (hasOverlay) {
                    r.textureTinted(texture, rect, ou0, ov0, ou1, ov1, tint);
                }
            }
        });
    }

    private static EntityIconResolver.EntityIcon findPlayerIcon(String playerId, String playerName) {
        if (Minecraft.getInstance().level == null) return null;
        for (var player : Minecraft.getInstance().level.players()) {
            boolean match = (playerId != null && Objects.equals(player.getUUID().toString(), playerId))
                    || (playerName != null && Objects.equals(player.getGameProfile().name(), playerName));
            if (!match) continue;
            return EntityIconResolver.resolve(player);
        }
        return null;
    }

    private static void emitTriangle(GuiQuadBatch batch, double[] g, int off, int color) {
        batch.triangle((float) g[off], (float) g[off + 1], (float) g[off + 2], (float) g[off + 3],
                (float) g[off + 4], (float) g[off + 5], color);
    }

    private static void drawHeightArrow(GuiQuadBatch batch, float ax, float ay, boolean up, int color) {
        batch.rect(ax, ay, 1f, 6f, color);
        float row1 = up ? ay + 1f : ay + 4f;
        float row2 = up ? ay + 2f : ay + 3f;
        batch.rect(ax - 1f, row1, 1f, 1f, color);
        batch.rect(ax + 1f, row1, 1f, 1f, color);
        batch.rect(ax - 2f, row2, 1f, 1f, color);
        batch.rect(ax + 2f, row2, 1f, 1f, color);
    }

    static void radarMarker(GuiQuadBatch batch, UiRenderContext r,
                            MapClient m, RadarContact contact, double x, double y, Double playerY, String dimension, int hudAlpha) {
        radarMarker(batch, r, m, contact, x, y, playerY, dimension, hudAlpha, 0.0);
    }

    static void radarMarker(GuiQuadBatch batch, UiRenderContext r,
                            MapClient m, RadarContact contact, double x, double y, Double playerY, String dimension, int hudAlpha, double mapRotationRadians) {
        if (hudAlpha <= 0) return;
        Double py = playerY;
        if (py == null) {
            var position = m.currentPosition();
            py = position == null ? null : position.y();
        }
        double difference = py == null ? 0 : contact.y() - py;
        int elevAlpha = (int) Math.max(95, 255 - Math.min(160, Math.abs(difference) * 3));
        int alpha = Math.max(1, (int) Math.round(elevAlpha * (hudAlpha / 255.0)));
        int baseColor = "player".equals(contact.category()) ? contact.color() : mobAccentColor(contact);
        int markerColor = (alpha << 24) | (baseColor & 0xffffff);
        int outlineColor = MapWidgets.withAlpha(0x0b0d10, Math.min(220, alpha));
        double sx = MapWidgets.snapPixel(x);
        double sy = MapWidgets.snapPixel(y);
        float cx = (float) sx;
        float cy = (float) sy;
        EntityIconResolver.EntityIcon icon = null;
        if (MapWidgets.bool(m, "radar.showAvatars", dimension)) {
            icon = EntityIconResolver.resolve(m.radarEntity(contact.id()));
            if (icon == null && "player".equals(contact.category())) {
                icon = findPlayerIcon(contact.id(), null);
            }
        }
        if (contact.hasFacing()) {
            double rad = Math.toRadians(contact.yaw()) + mapRotationRadians;
            double[] g = icon != null
                    ? facingPointerGeometry(cx, cy, rad, 4.5, 4.0, -0.5, 3.2, 2.8, 0.0, 2.0)
                    : facingPointerGeometry(sx, sy, rad, 0.0, 6.5, 2.5, 2.5, 5.2, 2.5, 1.6);
            emitTriangle(batch, g, 0, outlineColor);
            emitTriangle(batch, g, 6, MapWidgets.withAlpha(0xffffff, alpha));
        }
        if (icon != null) {
            batch.rect(cx - 5f, cy - 5f, 10f, 10f, MapWidgets.withAlpha(contact.color(), Math.min(235, alpha)));
            batch.rect(cx - 4f, cy - 4f, 8f, 8f, MapWidgets.withAlpha(0x101318, Math.min(220, alpha)));
            deferEntityIcon(batch, r, icon, cx - 4f, cy - 4f, cx + 4f, cy + 4f, alpha);
        } else {
            if (difference > 4) {
                batch.triangle((float) sx, (float) (sy - 5.0), (float) (sx - 5.0), (float) (sy + 4.0), (float) (sx + 5.0), (float) (sy + 4.0), outlineColor);
                batch.triangle((float) sx, (float) (sy - 3.6), (float) (sx - 3.6), (float) (sy + 2.9), (float) (sx + 3.6), (float) (sy + 2.9), markerColor);
            } else if (difference < -4) {
                batch.triangle((float) sx, (float) (sy + 5.0), (float) (sx - 5.0), (float) (sy - 4.0), (float) (sx + 5.0), (float) (sy - 4.0), outlineColor);
                batch.triangle((float) sx, (float) (sy + 3.6), (float) (sx - 3.6), (float) (sy - 2.9), (float) (sx + 3.6), (float) (sy - 2.9), markerColor);
            } else {
                int s = "player".equals(contact.category()) ? 5 : 4;
                double half = s * 0.5;
                float rx = (float) MapWidgets.snapPixel(x - half);
                float ry = (float) MapWidgets.snapPixel(y - half);
                batch.rect(rx - 1, ry - 1, s + 2, s + 2, outlineColor);
                batch.rect(rx, ry, s, s, markerColor);
            }
        }
        if (MapWidgets.bool(m, "radar.showHeightDifference", dimension) && py != null && Math.abs(contact.y() - py) > 4) {
            float ax = cx + (icon != null ? 7.5f : 6.5f);
            float ay = cy - (icon != null ? 5f : 6f);
            boolean up = contact.y() > py;
            drawHeightArrow(batch, ax + 1f, ay + 1f, up, outlineColor);
            drawHeightArrow(batch, ax, ay, up, MapWidgets.withAlpha(contact.color(), alpha));
        }
    }

    static void renderTeamAvatar(GuiQuadBatch batch, UiRenderContext r, String playerId, String name, double x, double y, int alpha) {
        if (alpha <= 0) return;
        EntityIconResolver.EntityIcon icon = findPlayerIcon(playerId, name);
        if (icon != null) {
            float cx = (float) MapWidgets.snapPixel(x);
            float cy = (float) MapWidgets.snapPixel(y);
            batch.rect(cx - 5f, cy - 5f, 10f, 10f, MapWidgets.withAlpha(0x55ccff, alpha));
            deferEntityIcon(batch, r, icon, cx - 4f, cy - 4f, cx + 4f, cy + 4f, alpha);
            return;
        }
        int outline = MapWidgets.withAlpha(0x0b0d10, Math.min(220, alpha));
        float rx = (float) MapWidgets.snapPixel(x - 3.5);
        float ry = (float) MapWidgets.snapPixel(y - 3.5);
        batch.rect(rx - 1, ry - 1, 9, 9, outline);
        batch.rect(rx, ry, 7, 7, MapWidgets.withAlpha(0x55ccff, alpha));
        if (name != null && !name.isBlank()) {
            String ch = name.substring(0, 1).toUpperCase(Locale.ROOT);
            int tx = MapWidgets.ir(x) - Minecraft.getInstance().font.width(ch) / 2;
            int ty = MapWidgets.ir(y) - 4;
            int tc = MapWidgets.withAlpha(0xffffff, alpha);
            batch.defer(() -> r.text(ch, tx, ty, tc, true));
        }
    }

    static double[] facingPointerGeometry(double cx, double cy, double rad, double boxHalf,
                                            double oTipExtra, double oBaseOffset, double oHalfW,
                                            double iTipExtra, double iBaseOffset, double iHalfW) {
        double dx = -Math.sin(rad);
        double dz = Math.cos(rad);
        double edgeDist = boxHalf > 0 ? boxHalf / Math.max(Math.abs(dx), Math.abs(dz)) : 0.0;
        double oTip = edgeDist + oTipExtra, oBase = edgeDist + oBaseOffset;
        double iTip = edgeDist + iTipExtra, iBase = edgeDist + iBaseOffset;
        return new double[]{
                cx + dx * oTip, cy + dz * oTip,
                cx + dx * oBase + dz * oHalfW, cy + dz * oBase - dx * oHalfW,
                cx + dx * oBase - dz * oHalfW, cy + dz * oBase + dx * oHalfW,
                cx + dx * iTip, cy + dz * iTip,
                cx + dx * iBase + dz * iHalfW, cy + dz * iBase - dx * iHalfW,
                cx + dx * iBase - dz * iHalfW, cy + dz * iBase + dx * iHalfW
        };
    }

    static double[] playerFacingGeometry(double cx, double cy, double yaw) {
        return facingPointerGeometry(cx, cy, Math.toRadians(yaw), 5.0, 5.5, -0.5, 4.0, 4.0, -0.2, 2.6);
    }

    static void playerMarker(GuiQuadBatch batch, UiRenderContext r, PixelRect clip, double x, double y, double yaw, int alpha) {
        if (alpha <= 0) return;
        EntityIconResolver.EntityIcon icon = EntityIconResolver.resolve(Minecraft.getInstance().player);
        if (icon == null) {
            playerArrow(batch, clip, x, y, yaw, alpha);
            return;
        }
        float cx = (float) MapWidgets.snapPixel(x);
        float cy = (float) MapWidgets.snapPixel(y);
        int dark = MapWidgets.withAlpha(0x0b0d10, Math.min(230, alpha));
        int white = MapWidgets.withAlpha(0xffffff, alpha);
        double[] g = playerFacingGeometry(cx, cy, yaw);
        emitTriangle(batch, g, 0, dark);
        batch.rect(cx - 6f, cy - 6f, 12f, 12f, dark);
        batch.rect(cx - 5f, cy - 5f, 10f, 10f, white);
        emitTriangle(batch, g, 6, white);
        deferEntityIcon(batch, r, icon, cx - 4f, cy - 4f, cx + 4f, cy + 4f, alpha);
    }

    static void playerArrow(GuiQuadBatch batch, PixelRect clip, double x, double y, double yaw, int alpha) {
        if (alpha <= 0) return;
        double a = Math.toRadians(yaw);
        double dx = -Math.sin(a);
        double dz = Math.cos(a);
        int shadow = MapWidgets.withAlpha(0x0b0d10, Math.min(255, alpha));
        int fill = MapWidgets.withAlpha(0xffffff, alpha);
        batch.line(clip, x + dx * 6, y + dz * 6 + 1, x - dx * 4 - dz * 3, y - dz * 4 + dx * 3 + 1, shadow);
        batch.line(clip, x + dx * 6, y + dz * 6 + 1, x - dx * 4 + dz * 3, y - dz * 4 - dx * 3 + 1, shadow);
        batch.line(clip, x + dx * 6, y + dz * 6, x - dx * 4 - dz * 3, y - dz * 4 + dx * 3, fill);
        batch.line(clip, x + dx * 6, y + dz * 6, x - dx * 4 + dz * 3, y - dz * 4 - dx * 3, fill);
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
                      double x, double z, double zoom, int layer, FlatPins pins) {
        double dMinX = x - b.width() / 2.0 / zoom;
        double dMinZ = z - b.height() / 2.0 / zoom;
        double dMaxX = x + b.width() / 2.0 / zoom;
        double dMaxZ = z + b.height() / 2.0 / zoom;
        pins.nextFrame();
        int guiScale = MapWidgets.guiScale();
        List<MapTile> tiles = m.terrain().tiles(dimension, dMinX, dMinZ, dMaxX, dMaxZ, zoom * guiScale, layer, MapWidgets.viewRequest(m, s, dimension, false));
        pins.hold(m.terrain(), tiles);
        if (layer < 0) UnexploredMapBackground.render(r, b, s);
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

    static Waypoint waypointAt(WidgetContext c, MapClient m, MapViewState s, double x, double y) {
        return waypointAt(c.bounds(), m, s, x, y);
    }

    static Waypoint waypointAt(PixelRect bounds, MapClient m, MapViewState s, double x, double y) {
        String d = MapWidgets.dim(s, m);
        Waypoint best = null;
        double bestDist = 9.0001;
        for (DisplayedWaypoint dw : displayedPoints(m, s, d, false)) {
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
        GuiQuadBatch batch = new GuiQuadBatch();
        List<PixelRect> labels = new ArrayList<>();
        if (!s.isometric) {
            renderFlatOverlays(batch, r, b, m, s, d);
        } else {
            renderIsoOverlays(batch, b, m, s, d);
        }
        renderMeasurement(batch, r, b, s, d);
        renderChunkSelection(batch, r, b, s, d);
        renderCursorHighlight(c, batch, b, s, d);
        renderWaypoints(c, batch, r, b, m, s, d, labels);
        renderEntities(c, batch, r, b, m, s, d);
        batch.flushAll(r);
        renderPlayerArrow(c, batch, r, b, m, s, d);
    }

    private static void renderIsoOverlays(GuiQuadBatch batch, PixelRect b, MapClient m, MapViewState s, String d) {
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

    private static double[] flatViewBounds(PixelRect b, MapViewState s, double pad) {
        double hw = b.width() / 2.0 / s.zoom + pad;
        double hh = b.height() / 2.0 / s.zoom + pad;
        return new double[]{s.centerX - hw, s.centerX + hw, s.centerZ - hh, s.centerZ + hh};
    }

    private static void renderFlatOverlays(GuiQuadBatch batch, UiRenderContext r, PixelRect b, MapClient m, MapViewState s, String d) {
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
                    batch.defer(() -> drawMapLabel(r, b, lx, ly, label, color));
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

    private static void renderMeasurement(GuiQuadBatch batch, UiRenderContext r, PixelRect b, MapViewState s, String d) {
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
            batch.defer(() -> drawMapLabel(r, b, lx, ly, text, 0xff4ee2ec));
        }
    }

    private static void renderChunkSelection(GuiQuadBatch batch, UiRenderContext r, PixelRect b, MapViewState s, String d) {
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
            batch.defer(() -> drawMapLabel(r, b, lx, ly, tag, 0xff9ecbff));
        } else {
            double hy = s.cursorY != null ? s.cursorY : 64.0;
            drawProjectedBox(batch, b, s, minX, minZ, maxX, maxZ, hy, 0xd858a6ff);
        }
    }

    private static void renderCursorHighlight(WidgetContext c, GuiQuadBatch batch, PixelRect b, MapViewState s, String d) {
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

    private static void renderWaypoints(WidgetContext c, GuiQuadBatch batch, UiRenderContext r, PixelRect b,
                                        MapClient m, MapViewState s, String d, List<PixelRect> labels) {
        Waypoint target = MapWidgets.target(m, d);
        boolean declutter = s.zoom < 0.25;
        double[] vb = s.isometric ? null : flatViewBounds(b, s, 16.0 / Math.max(0.01, s.zoom));
        // Track cluster representatives (sx, sy, hiddenCount) when zoomed out.
        List<double[]> clusters = declutter ? new ArrayList<>() : null;
        for (DisplayedWaypoint dw : displayedPoints(m, s, d, false)) {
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
            if (selected || hovered) {
                batch.rectOutline(MapWidgets.ir(p[0]) - 9, MapWidgets.ir(p[1]) - 9, 19, 19, 1, selected ? 0xffffd45a : 0xff70dfff);
            }
            waypointMarker(batch, r, w, p[0], p[1], w == target ? 9 : 7, dw.crossDimension() ? 225 : 255, selected || hovered, dw.crossDimension());
            if (selected || hovered || w == target || MapKeys.isHeld("names")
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
                int lx = MapWidgets.ir(p[0]) + 7;
                int ly = MapWidgets.ir(p[1]) - 4;
                if (lx + width + 4 > b.right() - 2) lx = Math.max(b.x() + 2, MapWidgets.ir(p[0]) - 7 - width);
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
                    String finalLabel = label;
                    int finalLx = lx, finalLy = ly;
                    int labelColor = dw.crossDimension() ? 0xffe0b8ff : 0xffffffff;
                    batch.defer(() -> {
                        r.fill(box, 0x90101318);
                        r.text(finalLabel, finalLx, finalLy, labelColor, true);
                    });
                }
            }
        }
        if (clusters != null) {
            for (double[] cl : clusters) {
                int extra = (int) cl[2];
                if (extra <= 0) continue;
                String badge = "+" + extra;
                int bx = MapWidgets.ir(cl[0]) + 4;
                int by = MapWidgets.ir(cl[1]) - 8;
                int bw = Minecraft.getInstance().font.width(badge) + 2;
                if (bx + bw > b.right() - 1) bx = MapWidgets.ir(cl[0]) - bw - 3;
                if (by < b.y() + 1) by = MapWidgets.ir(cl[1]) + 4;
                int finalBx = bx, finalBy = by;
                batch.defer(() -> {
                    r.fill(finalBx - 1, finalBy - 1, bw, r.fontHeight() + 1, 0xc0101318);
                    r.text(badge, finalBx, finalBy, 0xffffe082, true);
                });
            }
        }
    }

    private static void renderEntities(WidgetContext c, GuiQuadBatch batch, UiRenderContext r, PixelRect b,
                                       MapClient m, MapViewState s, String d) {
        if (!Objects.equals(d, m.dimension())) return;
        if (s.showRadar) {
            float pt = MapWidgets.partialTick(c);
            var localPlayer = Minecraft.getInstance().player;
            var interpolatedPlayer = localPlayer != null ? localPlayer.getPosition(pt) : null;
            var playerPos = m.currentPosition();
            Double playerY = interpolatedPlayer != null ? interpolatedPlayer.y : (playerPos == null ? null : playerPos.y());
            for (RadarContact contact : m.radar(pt)) {
                double[] p = MapWidgets.point(b, s, contact.x(), contact.z(), contact.y());
                if (!b.contains(p[0], p[1])) continue;
                radarMarker(batch, r, m, contact, p[0], p[1], playerY, d, 255);
                if (Math.hypot(c.mouseX() - p[0], c.mouseY() - p[1]) < 7) {
                    String label = formatEntityLabel(m, d, contact);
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
                        renderTeamAvatar(batch, r, contact.id(), contact.name(), p[0], p[1], 255);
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
            playerMarker(batch, r, b, p[0], p[1], yaw, 255);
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
