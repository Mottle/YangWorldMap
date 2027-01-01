package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.RadarContact;
import moe.liar.yangworldmap.client.ui.UiLabels;
import moe.liar.yangworldmap.core.Waypoint;
import net.minecraft.client.Minecraft;

import java.util.Locale;
import java.util.Objects;

/** Shared waypoint badge, entity/player avatar, height arrow, and facing pointer drawing primitives. */
final class MapMarkerPrimitives {
    private MapMarkerPrimitives() {}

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

    @FunctionalInterface
    private interface SubpixelDraw {
        void draw(int ix, int iy);
    }

    static int waypointDrawSize(int size, boolean emphasized) {
        return Math.max(emphasized ? 13 : 11, size + (emphasized ? 4 : 3));
    }

    static float waypointOrigin(double coord, int drawSize, int guiScale) {
        return (float) MapWidgets.snapPixel(coord - drawSize * 0.5, guiScale);
    }

    /** Returns {rx, ry, textX, textY} snapped so the glyph offset relative to the badge frame is invariant. */
    static float[] waypointLayout(double x, double y, int drawSize, int symbolWidth, int guiScale) {
        double half = drawSize * 0.5;
        float rx = waypointOrigin(x, drawSize, guiScale);
        float ry = waypointOrigin(y, drawSize, guiScale);
        float offsetX = (float) MapWidgets.snapPixel(half - symbolWidth * 0.5, guiScale);
        float offsetY = (float) MapWidgets.snapPixel(half - 4.0, guiScale);
        return new float[]{rx, ry, rx + offsetX, ry + offsetY};
    }

    private static void withSubpixelPose(UiRenderContext r, float x, float y, SubpixelDraw draw) {
        int ix = (int) Math.floor(x);
        int iy = (int) Math.floor(y);
        float fx = x - ix;
        float fy = y - iy;
        var graphics = r.graphics();
        if (graphics == null || (fx == 0f && fy == 0f)) {
            draw.draw(ix, iy);
            return;
        }
        var pose = graphics.pose();
        pose.pushMatrix();
        try {
            pose.translate(fx, fy);
            draw.draw(ix, iy);
        } finally {
            pose.popMatrix();
        }
    }

    static void drawSubpixelText(UiRenderContext r, String text, float x, float y, int color, boolean shadow) {
        if (text == null || text.isEmpty() || (color >>> 24) == 0) return;
        withSubpixelPose(r, x, y, (ix, iy) -> r.text(text, ix, iy, color, shadow));
    }

    static void drawSubpixelLabel(UiRenderContext r, float x, float y, int width, int height,
                                  String text, int bgColor, int textColor) {
        drawSubpixelLabel(r, x, y, width, height, 2, 1, text, bgColor, textColor);
    }

    static void drawSubpixelLabel(UiRenderContext r, float x, float y, int width, int height,
                                  int padX, int padY, String text, int bgColor, int textColor) {
        withSubpixelPose(r, x, y, (ix, iy) -> {
            r.fill(ix - padX, iy - padY, width + padX * 2, height + padY * 2, bgColor);
            r.text(text, ix, iy, textColor, true);
        });
    }

    static void waypointMarker(GuiQuadBatch batch, UiRenderContext r,
                               Waypoint w, double x, double y, int size, int alpha) {
        waypointMarker(batch, r, w, x, y, size, alpha, false, false);
    }

    static void waypointMarker(GuiQuadBatch batch, UiRenderContext r,
                               Waypoint w, double x, double y, int size, int alpha,
                               boolean emphasized, boolean crossDimension) {
        if (alpha <= 0) return;
        int drawSize = waypointDrawSize(size, emphasized);
        int gs = MapWidgets.guiScale();
        waypointMarker(batch, r, w, waypointOrigin(x, drawSize, gs), waypointOrigin(y, drawSize, gs),
                drawSize, alpha, emphasized, crossDimension, gs);
    }

    static void waypointMarker(GuiQuadBatch batch, UiRenderContext r,
                               Waypoint w, float rx, float ry, int drawSize, int alpha,
                               boolean emphasized, boolean crossDimension, int guiScale) {
        if (alpha <= 0) return;
        String symbol = waypointBadgeSymbol(w);
        int sw = Minecraft.getInstance().font.width(symbol);
        double half = drawSize * 0.5;
        float textX = rx + (float) MapWidgets.snapPixel(half - sw * 0.5, guiScale);
        float textY = ry + (float) MapWidgets.snapPixel(half - 4.0, guiScale);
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
        int textColor = MapWidgets.withAlpha(0xffffff, alpha);
        batch.defer(() -> drawSubpixelText(r, symbol, textX, textY, textColor, true));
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

    private static void deferEntityIcon(GuiQuadBatch batch,
                                        EntityIconResolver.EntityIcon icon,
                                        float x0, float y0, float x1, float y1, int alpha) {
        int tint = (alpha << 24) | 0xffffff;
        var face = icon.face();
        var overlay = icon.overlay();
        var texture = icon.texture();
        batch.texturedQuad(texture, x0, y0, x1, y1, face.u0(), face.v0(), face.u1(), face.v1(), tint);
        if (overlay != null) {
            batch.texturedQuad(texture, x0, y0, x1, y1, overlay.u0(), overlay.v0(), overlay.u1(), overlay.v1(), tint);
        }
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

    static void radarMarker(GuiQuadBatch batch,
                            MapClient m, RadarContact contact, double x, double y, Double playerY,
                            int hudAlpha, double mapRotationRadians, boolean showAvatars, boolean showHeightDiff) {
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
        if (showAvatars) {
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
            deferEntityIcon(batch, icon, cx - 4f, cy - 4f, cx + 4f, cy + 4f, alpha);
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
        if (showHeightDiff && py != null && Math.abs(contact.y() - py) > 4) {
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
            deferEntityIcon(batch, icon, cx - 4f, cy - 4f, cx + 4f, cy + 4f, alpha);
            return;
        }
        int outline = MapWidgets.withAlpha(0x0b0d10, Math.min(220, alpha));
        float rx = (float) MapWidgets.snapPixel(x - 3.5);
        float ry = (float) MapWidgets.snapPixel(y - 3.5);
        batch.rect(rx - 1, ry - 1, 9, 9, outline);
        batch.rect(rx, ry, 7, 7, MapWidgets.withAlpha(0x55ccff, alpha));
        if (name != null && !name.isBlank()) {
            String ch = name.substring(0, 1).toUpperCase(Locale.ROOT);
            int sw = Minecraft.getInstance().font.width(ch);
            int gs = MapWidgets.guiScale();
            float tx = rx + (float) MapWidgets.snapPixel(3.5 - sw * 0.5, gs);
            float ty = ry + (float) MapWidgets.snapPixel(3.5 - 4.0, gs);
            int tc = MapWidgets.withAlpha(0xffffff, alpha);
            batch.defer(() -> drawSubpixelText(r, ch, tx, ty, tc, true));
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

    static void playerMarker(GuiQuadBatch batch, PixelRect clip, double x, double y, double yaw, int alpha) {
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
        deferEntityIcon(batch, icon, cx - 4f, cy - 4f, cx + 4f, cy + 4f, alpha);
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
}
