package moe.liar.yangworldmap.client.render;

import com.mojang.blaze3d.platform.InputConstants;
import dev.fallacy.lib.ui.layout.LayoutKind;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import dev.fallacy.lib.ui.runtime.PopupLayer;
import dev.fallacy.lib.ui.runtime.UiView;
import dev.fallacy.lib.ui.widget.WidgetContext;
import dev.fallacy.lib.ui.widget.WidgetType;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.MapKeys;
import moe.liar.yangworldmap.client.RadarContact;
import moe.liar.yangworldmap.client.exploration.ExplorationUi;
import moe.liar.yangworldmap.client.platform.UiWindows;
import moe.liar.yangworldmap.client.ui.MapUi;
import moe.liar.yangworldmap.client.ui.UiLabels;
import moe.liar.yangworldmap.core.Coordinates;
import moe.liar.yangworldmap.core.MapProjection;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.terrain.MapColumn;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Interactive world-map canvas widget (`yangworldmap:map_canvas`). */
final class WorldMapCanvasWidget implements WidgetType {
    private static final DateTimeFormatter RECORDED_TIME =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault());
    private static final int MENU_ROW = 14;
    private static final int MENU_SEP = 5;

    private static IsometricCache sharedIsoCache;

    static void closeSharedCache() {
        if (sharedIsoCache != null) {
            sharedIsoCache.close();
            sharedIsoCache = null;
        }
    }

    private static void suspendOrCloseIso(WidgetContext c) {
        if (c.state("map.isoCache") instanceof IsometricCache cache) {
            if (cache == sharedIsoCache) cache.suspend();
            else cache.close();
            c.putState("map.isoCache", null);
        }
    }

    private record Press(double x, double y, double lastX, double lastY, boolean doubleClick,
                         boolean dragged, boolean selecting, int startChunkX, int startChunkZ,
                         long lastDragNanos, double velX, double velZ) {}

    private record MenuContext(MapClient client, TerrainEngine terrain, Object level, int generation,
                               String instance, String dimension, int layer, String mode, boolean isometric,
                               double x, Double y, double z, Waypoint waypoint, boolean personal,
                               int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ,
                               String biome, String claimLabel, boolean multiSelection) {
        int chunkCount() {
            return (maxChunkX - minChunkX + 1) * (maxChunkZ - minChunkZ + 1);
        }

        int activeLayer() {
            return isometric || "surface".equals(mode) ? -1 : layer;
        }

        private MapColumn liveColumn() {
            return terrain == null ? null : terrain.cachedColumn(dimension, activeLayer(), MapWidgets.floor(x), MapWidgets.floor(z));
        }

        Double liveY() {
            if (y != null) return y;
            MapColumn col = liveColumn();
            return col == null ? null : Double.valueOf(col.height());
        }

        String liveBiome() {
            if (biome != null && !biome.isBlank()) return biome;
            MapColumn col = liveColumn();
            return col != null && col.biome() != null && !col.biome().isBlank() ? UiLabels.biome(col.biome()) : "";
        }
    }

    private static void panByScreenDelta(MapViewState s, double dx, double dy) {
        if (s.isometric) {
            double[] p = MapProjection.unrotate((dy / s.zoom + dx / (2 * s.zoom)) / 2, (dy / s.zoom - dx / (2 * s.zoom)) / 2, s.orientation);
            s.center(s.centerX - p[0], s.centerZ - p[1]);
        } else {
            s.center(s.centerX - dx / s.zoom, s.centerZ - dy / s.zoom);
        }
    }

    @Override
    public String id() { return "yangworldmap:map_canvas"; }

    @Override
    public LayoutKind layoutKind() { return LayoutKind.LEAF; }

    @Override
    public boolean focusable() { return true; }

    static Double resolveY(Integer recordedHeight, Double fallbackY, double[] p, boolean isometric) {
        if (recordedHeight == null) {
            if (p.length > 2) return Double.valueOf(p[2]);
            return fallbackY;
        }
        return Double.valueOf(isometric && p.length > 2 ? p[2] : recordedHeight.doubleValue());
    }

    private static void clearCursor(MapViewState s, String dimension, String status) {
        s.cursorX = null;
        s.cursorY = null;
        s.cursorZ = null;
        s.cursorDimension = dimension;
        s.cursorStatus = status;
    }

    private static void updateCursor(WidgetContext c, MapClient m, MapViewState s, String dimension, double x, double y) {
        if (!c.bounds().contains(x, y)) {
            clearCursor(s, dimension, "outside");
            return;
        }
        double[] p = MapOverlayRenderer.pick(c, m, s, x, y);
        if (p == null) {
            clearCursor(s, dimension, "unknown");
            return;
        }
        s.cursorX = p[0];
        s.cursorZ = p[1];
        s.cursorDimension = dimension;
        MapColumn column = m.terrain().cachedColumn(dimension, s.displayedLayer(), MapWidgets.floor(p[0]), MapWidgets.floor(p[1]));
        s.cursorY = column == null ? null : Double.valueOf(p.length > 2 ? p[2] : (double) column.height());
        if (column != null) {
            s.cursorStatus = "recorded";
            c.putState("map.hoverRegion", null);
            c.putState("map.hoverSince", null);
        } else {
            int rx = Math.floorDiv(MapWidgets.floor(p[0]), 512);
            int rz = Math.floorDiv(MapWidgets.floor(p[1]), 512);
            TerrainEngine.RegionState state = m.terrain().regionState(dimension, s.displayedLayer(), rx, rz);
            s.cursorStatus = state.name().toLowerCase(Locale.ROOT);
            if ((state == TerrainEngine.RegionState.RECORDED || state == TerrainEngine.RegionState.UNKNOWN)
                    && !(c.state("map.press") instanceof Press press && press.dragged())) {
                long regionKey = ((long) rx << 32) | (rz & 0xffffffffL);
                long now = System.nanoTime();
                if (!Long.valueOf(regionKey).equals(c.state("map.hoverRegion"))) {
                    c.putState("map.hoverRegion", regionKey);
                    c.putState("map.hoverSince", now);
                } else if (c.state("map.hoverSince") instanceof Long since && now - since >= 150_000_000L) {
                    m.terrain().prefetchRegion(dimension, s.displayedLayer(), rx, rz);
                }
            }
        }
    }

    private static int connectionGeneration() {
        var client = MapClient.getIfInitialized();
        return client == null ? -1 : client.respawnGeneration();
    }

    private static boolean validMenu(WidgetContext c, MapViewState s, MapClient m, Object session) {
        if (!s.ownsContextMenu(session)) return false;
        if (!(c.state("map.menuContext") instanceof MenuContext menu) || m == null || !m.active() || m.terrain() == null
                || menu.client() != m || menu.terrain() != m.terrain() || menu.level() != Minecraft.getInstance().level
                || menu.generation() != connectionGeneration() || !Objects.equals(menu.instance(), m.instanceId())
                || !Objects.equals(menu.dimension(), MapWidgets.dim(s, m)) || menu.layer() != s.layer
                || !Objects.equals(menu.mode(), s.mode) || menu.isometric() != s.isometric
                || !MapWidgets.bool(m, "worldmap.enabled", menu.dimension())
                || s.disabledLayerKey(m, menu.dimension(), s.displayedLayer()) != null
                || ("auto".equals(s.mode) && Objects.equals(menu.dimension(), m.dimension())
                    && menu.layer() != (m.caveMode() ? m.layer() : -1))) {
            s.closeContextMenu();
            return false;
        }
        return true;
    }

    @Override
    public void unmounted(WidgetContext c) {
        if (MapWidgets.state(c).ownsContextMenu(c.state("map.menuSession"))) {
            MapWidgets.state(c).closeContextMenu();
        }
        suspendOrCloseIso(c);
        if (c.state("map.flatPins") instanceof MapOverlayRenderer.FlatPins pins) pins.close();
        c.putState("map.flatPins", null);
        clearCursor(MapWidgets.state(c), null, "outside");
    }

    private static int menuHeaderHeight(MenuContext target) {
        return target != null && target.waypoint() == null ? 24 : 14;
    }

    private static String[] menuActions(WidgetContext c, MapViewState s) {
        MenuContext target = (MenuContext) c.state("map.menuContext");
        MapClient m = target == null ? MapClient.get() : target.client();
        boolean hasTarget = m != null && target != null && MapWidgets.target(m, target.dimension()) != null;
        List<String> list = new ArrayList<>();
        if (target != null && target.waypoint() != null) {
            if (target.personal()) {
                list.add("edit");
                list.add("navigate");
                if (m != null && m.canTeleport(target.waypoint())) list.add("teleport");
                if (hasTarget) list.add("cancel_navigation");
                list.add("hide");
                list.add("delete");
                list.add("share");
            } else {
                list.add("navigate");
                if (m != null && m.canTeleport(target.waypoint())) list.add("teleport");
                if (hasTarget) list.add("cancel_navigation");
                list.add("share");
            }
        } else if (target != null) {
            list.add("create");
            list.add("navigate");
            if (m != null && m.canTeleport(target.dimension(), target.x(), 0.0, target.z())) list.add("teleport");
            if (hasTarget) list.add("cancel_navigation");
            list.add("-");
            list.add("copy_coordinates");
            list.add("copy_chunk_coordinates");
            if (!MapOverlayRenderer.convertedCoords(m, target.dimension(), target.x(), target.z()).isEmpty()) {
                list.add("copy_converted_coordinates");
            }
            list.add("share");
            list.add("add_measure");
            if (s != null && !s.measurement.isEmpty()) list.add("clear_measure");
            if (!target.isometric() && m != null && MapWidgets.bool(m, "export.enabled", target.dimension())) {
                list.add("export_selection");
            }
            if (target.multiSelection()) list.add("clear_chunk_selection");
            if (m != null && (m.canClaimChunks() || m.canForceloadChunks())) {
                list.add("-");
                if (m.canClaimChunks()) {
                    list.add("claim_chunks");
                    list.add("unclaim_chunks");
                }
                if (m.canForceloadChunks()) {
                    list.add("forceload_chunks");
                    list.add("unforceload_chunks");
                }
            }
            list.add("-");
            list.add("refresh_chunk");
            list.add(Boolean.TRUE.equals(c.state("map.confirmClearChunk")) ? "confirm_clear_chunk" : "clear_chunk");
            list.add("retry_region");
            list.add(Boolean.TRUE.equals(c.state("map.confirmRebuild")) ? "confirm_rebuild_region" : "rebuild_region");
        }
        return list.toArray(String[]::new);
    }

    private static Component menuLabel(String action, MenuContext target) {
        if ("refresh_chunk".equals(action) && target != null && target.chunkCount() > 1) {
            return Component.translatable("yangworldmap.ui.refresh_chunks", target.chunkCount());
        }
        return Component.translatable("yangworldmap.ui." + action);
    }

    private static String menuHeaderPrimary(MenuContext target) {
        if (target.waypoint() != null) return target.waypoint().name;
        boolean hideCoords = target.client() != null && MapWidgets.bool(target.client(), "privacy.hideCoordinates", target.dimension());
        if (target.multiSelection()) {
            int w = target.maxChunkX() - target.minChunkX() + 1;
            int h = target.maxChunkZ() - target.minChunkZ() + 1;
            return Component.translatable("yangworldmap.ui.chunks_selected", target.chunkCount(), w, h).getString();
        }
        if (hideCoords) return Component.translatable("yangworldmap.ui.map_location").getString();
        Double yVal = target.liveY();
        return String.format(Locale.ROOT, "%d %s %d · C[%d, %d]",
                MapWidgets.floor(target.x()),
                yVal == null ? "?" : Integer.toString(MapWidgets.floor(yVal)),
                MapWidgets.floor(target.z()),
                target.minChunkX(),
                target.minChunkZ());
    }

    private static String menuHeaderSecondary(MenuContext target) {
        if (target.waypoint() != null) return "";
        List<String> parts = new ArrayList<>();
        String biome = target.liveBiome();
        if (!biome.isEmpty()) parts.add(biome);
        if (target.claimLabel() != null && !target.claimLabel().isBlank()) parts.add(target.claimLabel());
        boolean hideCoords = target.client() != null && MapWidgets.bool(target.client(), "privacy.hideCoordinates", target.dimension());
        if (parts.isEmpty() && !hideCoords) {
            String conv = MapOverlayRenderer.convertedCoords(target.client(), target.dimension(), target.x(), target.z());
            if (!conv.isEmpty()) parts.add(conv);
        }
        if (parts.isEmpty()) parts.add(UiLabels.dimension(target.dimension()));
        return String.join(" · ", parts);
    }

    private static int menuContentHeight(String[] actions) {
        int height = 0;
        for (String action : actions) height += "-".equals(action) ? MENU_SEP : MENU_ROW;
        return height;
    }

    private void openMenu(WidgetContext c, MapViewState s, double x, double y) {
        var point = c.screenPoint(x, y);
        Object session = new Object();
        c.putState("map.menuSession", session);
        s.openContextMenu(session, () -> c.view().popups().close());
        c.view().popups().open(new PixelRect(MapWidgets.ir(point.x()), MapWidgets.ir(point.y()), 1, 1), new PopupLayer.PopupContent() {
            private double mouseX = Double.NaN, mouseY = Double.NaN;
            private int scrollY = 0;
            private PixelRect lastMenu = new PixelRect(0, 0, 0, 0);

            @Override
            public int measureWidth(Font font, int cellSize) {
                MenuContext target = (MenuContext) c.state("map.menuContext");
                int width = 168;
                if (target != null) {
                    width = Math.max(width, font.width(menuHeaderPrimary(target)) + 16);
                    String sub = menuHeaderSecondary(target);
                    if (!sub.isEmpty()) width = Math.max(width, font.width(sub) + 16);
                }
                for (String action : menuActions(c, s)) {
                    if ("-".equals(action)) continue;
                    width = Math.max(width, font.width(menuLabel(action, target)) + 20);
                }
                return Math.min(250, width);
            }

            @Override
            public int measureHeight(Font font, int cellSize) {
                MenuContext target = (MenuContext) c.state("map.menuContext");
                return menuHeaderHeight(target) + 2 + menuContentHeight(menuActions(c, s));
            }

            @Override
            public void render(UiRenderContext r, PixelRect menu) {
                if (!validMenu(c, s, MapClient.get(), session)) return;
                lastMenu = menu;
                r.fill(menu.x() + 2, menu.y() + 2, menu.width(), menu.height(), 0x60000000);
                r.fill(menu, 0xf01b1e23);
                r.outline(menu, 1, 0xff3c424c);
                MenuContext target = (MenuContext) c.state("map.menuContext");
                int headerH = menuHeaderHeight(target);
                r.text(r.ellipsize(menuHeaderPrimary(target), menu.width() - 10), menu.x() + 5, menu.y() + 4, 0xffd0d7e2, false);
                if (headerH > 16) {
                    r.text(r.ellipsize(menuHeaderSecondary(target), menu.width() - 10), menu.x() + 5, menu.y() + 14, 0xff8e98a8, false);
                }
                r.fill(menu.x() + 1, menu.y() + headerH - 1, menu.width() - 2, 1, 0xff3c424c);
                String[] actions = menuActions(c, s);
                int bodyTop = menu.y() + headerH;
                int bodyHeight = Math.max(0, menu.bottom() - bodyTop - 2);
                int contentHeight = menuContentHeight(actions);
                int maxScroll = Math.max(0, contentHeight - bodyHeight);
                scrollY = Math.max(0, Math.min(maxScroll, scrollY));
                int textMaxWidth = Math.max(16, menu.width() - (maxScroll > 0 ? 18 : 12));
                r.pushClip(new PixelRect(menu.x() + 1, bodyTop, Math.max(0, menu.width() - 2), bodyHeight));
                int yPos = bodyTop - scrollY;
                boolean insideBody = mouseY >= bodyTop && mouseY < bodyTop + bodyHeight;
                for (String action : actions) {
                    if ("-".equals(action)) {
                        r.fill(menu.x() + 6, yPos + 2, menu.width() - (maxScroll > 0 ? 16 : 12), 1, 0xff303640);
                        yPos += MENU_SEP;
                        continue;
                    }
                    PixelRect row = new PixelRect(menu.x() + 1, yPos, menu.width() - (maxScroll > 0 ? 6 : 2), MENU_ROW);
                    boolean disabled = "teleport".equals(action) && target != null && target.waypoint() == null && target.liveY() == null;
                    if (!disabled && insideBody && row.contains(mouseX, mouseY)) r.fill(row, 0x40f2b33d);
                    boolean danger = "delete".equals(action) || "confirm_rebuild_region".equals(action) || "confirm_clear_chunk".equals(action);
                    int textColor = disabled ? 0xff707885 : danger ? 0xffff7070 : 0xffe9edf5;
                    r.text(r.ellipsize(menuLabel(action, target).getString(), textMaxWidth), menu.x() + 6, yPos + 3, textColor, false);
                    yPos += MENU_ROW;
                }
                r.popClip();
                if (maxScroll > 0 && bodyHeight > 8) {
                    int thumbH = Math.max(10, (int) Math.round(bodyHeight * (bodyHeight / (double) contentHeight)));
                    int thumbY = bodyTop + (int) Math.round((bodyHeight - thumbH) * (scrollY / (double) maxScroll));
                    r.fill(menu.right() - 4, bodyTop + 1, 2, Math.max(0, bodyHeight - 2), 0x22ffffff);
                    r.fill(menu.right() - 4, thumbY, 2, thumbH, 0x88ffffff);
                }
            }

            @Override
            public boolean mouseMoved(double mx, double my, PixelRect bounds) {
                mouseX = mx;
                mouseY = my;
                return true;
            }

            @Override
            public boolean mouseScrolled(double mx, double my, double sx, double sy, PixelRect bounds) {
                if (sy == 0) return true;
                PixelRect menu = bounds != null && bounds.height() > 0 ? bounds : lastMenu;
                MenuContext target = (MenuContext) c.state("map.menuContext");
                int bodyHeight = Math.max(0, menu.height() - menuHeaderHeight(target) - 2);
                int maxScroll = Math.max(0, menuContentHeight(menuActions(c, s)) - bodyHeight);
                scrollY = Math.max(0, Math.min(maxScroll, scrollY - (int) Math.round(sy * MENU_ROW)));
                return true;
            }

            @Override
            public boolean mousePressed(MouseButtonEvent e, PixelRect bounds) {
                MapClient m = MapClient.get();
                if (!validMenu(c, s, m, session)) return true;
                if (e.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                    if (!menuClick(c, m, s, bounds, e.x(), e.y(), scrollY) && s.ownsContextMenu(session)) {
                        s.closeContextMenu();
                    }
                } else if (e.button() == InputConstants.MOUSE_BUTTON_RIGHT && !bounds.contains(e.x(), e.y())) {
                    s.closeContextMenu();
                    WorldMapCanvasWidget.this.mousePressed(c, e, false);
                }
                return true;
            }

            @Override
            public void closed() {
                s.contextMenuClosed(session);
            }
        });
    }

    private static void closeFlatPins(WidgetContext c) {
        if (c.state("map.flatPins") instanceof MapOverlayRenderer.FlatPins pins) {
            pins.close();
            c.putState("map.flatPins", null);
        }
    }

    @Override
    public void render(WidgetContext c) {
        MapClient m = MapClient.get();
        if (m == null || m.terrain() == null) {
            closeFlatPins(c);
            return;
        }
        MapViewState s = MapWidgets.state(c);
        s.canvasBounds = c.bounds();
        s.canvasMouseX = c.mouseX();
        s.canvasMouseY = c.mouseY();
        if (!m.active()) {
            closeFlatPins(c);
            suspendOrCloseIso(c);
            c.render().fill(c.bounds(), 0xff22252a);
            c.render().text(m.recordingStatus(), c.bounds().x() + 5, c.bounds().y() + 5, 0xffffffff, true);
            return;
        }
        Coordinates.Position pos = m.currentPosition();
        if (s.following && pos != null && pos.dimension() != null && !Objects.equals(MapWidgets.dim(s, m), pos.dimension())) {
            s.setDimension(pos.dimension());
            s.follow();
        }
        String d = MapWidgets.dim(s, m);
        if (d == null) {
            closeFlatPins(c);
            return;
        }
        var enabled = m.settings().effective("worldmap.enabled", MapWidgets.instance(m), d);
        if (!Boolean.TRUE.equals(enabled.value())) {
            closeFlatPins(c);
            suspendOrCloseIso(c);
            clearCursor(s, d, "disabled");
            PixelRect b = c.bounds();
            var r = c.render();
            r.fill(b, 0xff22252a);
            boolean server = enabled.source() != null && enabled.source().startsWith("server_");
            s.hover = "";
            s.status = Component.translatable(server ? "yangworldmap.ui.map_disabled_server" : "yangworldmap.ui.map_disabled").getString();
            r.text(s.status, b.x() + 8, b.y() + 8, 0xffffffff, true);
            if (enabled.reason() != null && !enabled.reason().isBlank()) {
                r.text(enabled.reason(), b.x() + 8, b.y() + 20, 0xffffffff, true);
            }
            return;
        }
        s.synchronize();
        s.setIsometric(s.isometric);
        s.advanceZoom();
        String focusedId = c.view() == null ? null : c.view().focusedNodeId();
        boolean textFocus = "search".equals(focusedId) || "manager_path".equals(focusedId);
        if (!textFocus && !s.contextMenuOpen() && !s.showHelp && !(c.state("map.press") instanceof Press press && press.dragged())) {
            double panX = (MapKeys.isHeld("pan_right") ? 1 : 0) - (MapKeys.isHeld("pan_left") ? 1 : 0);
            double panY = (MapKeys.isHeld("pan_down") ? 1 : 0) - (MapKeys.isHeld("pan_up") ? 1 : 0);
            s.advanceMotion(panX, panY);
        } else {
            s.stopInertia();
        }
        String disabledKey = s.disabledLayerKey(m, d, s.displayedLayer());
        if (disabledKey != null) {
            closeFlatPins(c);
            suspendOrCloseIso(c);
            s.closeContextMenu();
            var rule = m.settings().effective(disabledKey, MapWidgets.instance(m), d);
            clearCursor(s, d, "disabled");
            s.hover = "";
            s.status = Component.translatable("yangworldmap.ui.disabled").getString()
                    + (rule.reason() == null || rule.reason().isBlank() ? "" : " · " + rule.reason());
            c.render().fill(c.bounds(), 0xff22252a);
            c.render().text(s.status, c.bounds().x() + 5, c.bounds().y() + 5, 0xffffffff, true);
            return;
        }
        s.setHeightScale(m.settings().decimal("worldmap.isometric.heightScale", MapWidgets.instance(m), d));
        if (s.following && pos != null && Objects.equals(d, pos.dimension())) {
            s.followPosition(pos.x(), pos.y(), pos.z());
        }
        PixelRect b = c.bounds();
        UiRenderContext r = c.render();
        r.pushClip(b);
        long now = System.nanoTime();
        Object last = c.state("map.cursorSample");
        if (!b.contains(c.mouseX(), c.mouseY())) {
            clearCursor(s, d, "outside");
        } else if (!s.isometric || !Objects.equals(s.cursorDimension, d) || !(last instanceof Long time) || now - time >= 50_000_000L) {
            updateCursor(c, m, s, d, c.mouseX(), c.mouseY());
            c.putState("map.cursorSample", now);
        }
        if (s.isometric) {
            closeFlatPins(c);
            boolean live = c.service(MapViewState.class) != null;
            IsometricCache cache;
            if (live) {
                if (sharedIsoCache == null) sharedIsoCache = new IsometricCache();
                cache = sharedIsoCache;
                c.putState("map.isoCache", cache);
            } else {
                cache = (IsometricCache) c.state("map.isoCache");
                if (cache == null) {
                    cache = new IsometricCache();
                    c.putState("map.isoCache", cache);
                }
            }
            cache.render(r, b, m.terrain(), MapWidgets.instance(m), d, s, MapWidgets.viewRequest(m, s, d, false));
        } else {
            suspendOrCloseIso(c);
            MapOverlayRenderer.FlatPins pins = (MapOverlayRenderer.FlatPins) c.state("map.flatPins");
            if (pins == null) {
                pins = new MapOverlayRenderer.FlatPins();
                c.putState("map.flatPins", pins);
            }
            MapOverlayRenderer.tiles(r, b, m, s, d, s.centerX, s.centerZ, s.zoom, s.displayedLayer(), pins);
        }
        MapOverlayRenderer.overlays(c, m, s, d);
        renderCompassAndScaleBar(r, b, s);
        updateHoverStatus(c, r, b, m, s, d);
        r.popClip();
    }

    private static void renderCompassAndScaleBar(UiRenderContext r, PixelRect b, MapViewState s) {
        int compassX = b.right() - 24;
        int compassY = b.y() + 52;
        double[] north = s.isometric ? MapProjection.rotate(0, -1, s.orientation) : new double[]{0, -1};
        double vx = s.isometric ? (north[0] - north[1]) * 2 : north[0];
        double vy = s.isometric ? north[0] + north[1] : north[1];
        double norm = Math.hypot(vx, vy);
        MapOverlayRenderer.line(r, compassX, compassY, compassX + vx / norm * 10, compassY + vy / norm * 10, 0xffffffff);
        Component northLabel = Component.translatable("yangworldmap.ui.north");
        int nw = r.textWidth(northLabel);
        int nh = r.fontHeight();
        int nx = MapWidgets.ir(compassX + vx / norm * 16);
        int ny = MapWidgets.ir(compassY + vy / norm * 16);
        r.fill(nx - nw / 2 - 2, ny - nh / 2 - 1, nw + 4, nh + 2, 0x90101318);
        r.text(northLabel, nx - nw / 2, ny - nh / 2, 0xffffffff, true);

        int sidebarOffset = s.sidebarOpen ? Math.max(164, Math.min(280, (int) Math.round(b.width() * .48))) + 12 : 0;
        double barZoom = s.isometric ? s.zoom * Math.sqrt(5) : s.zoom;
        int barW = MapOverlayRenderer.scaleBarWidth(barZoom);
        int barX = b.x() + 10 + sidebarOffset;
        int barY = b.bottom() - 50;
        boolean layersOpen = !s.isometric && s.displayedLayer() >= 0;
        if (layersOpen && barX + Math.max(48, barW) > b.right() - 144) {
            if (b.height() >= 170) {
                barX = Math.max(b.x() + 10, b.right() - 12 - Math.max(48, barW));
                barY = b.bottom() - 104;
            } else {
                barW = 0;
            }
        }
        if (barW > 0) MapOverlayRenderer.scaleBar(r, barX, barY, barZoom);
    }

    private static void updateHoverStatus(WidgetContext c, UiRenderContext r, PixelRect b, MapClient m, MapViewState s, String d) {
        s.hover = "";
        if (b.contains(c.mouseX(), c.mouseY())) {
            Waypoint w = MapOverlayRenderer.waypointAt(c, m, s, c.mouseX(), c.mouseY());
            RadarContact contact = MapOverlayRenderer.radarAt(c, m, s, c.mouseX(), c.mouseY());
            Coordinates.Position player = m.currentPosition();
            boolean hideCoordinates = MapWidgets.bool(m, "privacy.hideCoordinates", d);
            if (w != null) {
                s.hover = w.name + " · " + w.type
                        + (player == null ? "" : " · " + Math.round(Math.hypot(w.x - player.x(), w.z - player.z())) + "m")
                        + (hideCoordinates ? "" : " · " + (w.y == null
                                ? Component.translatable("yangworldmap.ui.height_unknown").getString()
                                : player == null || player.y() == null
                                        ? String.format(Locale.ROOT, "Y %.0f", w.y)
                                        : String.format(Locale.ROOT, "Y %.0f (Δ %+.0f)", w.y, w.y - player.y())));
            } else if (contact != null) {
                s.hover = (MapWidgets.radarNames(m, d, contact.category()) ? contact.name() + " · " : "") + contact.type()
                        + (player == null ? "" : " · " + Math.round(Math.hypot(contact.x() - player.x(), contact.z() - player.z())) + "m")
                        + (hideCoordinates ? "" : " · " + (player == null || player.y() == null
                                ? String.format(Locale.ROOT, "Y %.0f", contact.y())
                                : String.format(Locale.ROOT, "Y %.0f (Δ %+.0f)", contact.y(), contact.y() - player.y())));
            } else if (s.cursorX != null && s.cursorZ != null) {
                int bx = MapWidgets.floor(s.cursorX);
                int bz = MapWidgets.floor(s.cursorZ);
                int cx = Math.floorDiv(bx, 16);
                int cz = Math.floorDiv(bz, 16);
                MapColumn col = m.terrain().cachedColumn(d, s.displayedLayer(), bx, bz);
                if (!hideCoordinates) {
                    s.hover = String.format(Locale.ROOT, "%d, %s, %d · C[%d, %d]",
                            bx, s.cursorY == null ? "?" : Integer.toString(MapWidgets.floor(s.cursorY)), bz, cx, cz);
                }
                if (col != null && col.biome() != null && !col.biome().isBlank()) {
                    s.hover += (s.hover.isEmpty() ? "" : " · ") + UiLabels.biome(col.biome());
                }
                var claim = MapOverlayRenderer.claimAt(m, d, bx, bz);
                if (claim != null && claim.label() != null && !claim.label().isBlank()) {
                    s.hover += (s.hover.isEmpty() ? "" : " · ") + claim.label();
                }
                if (MapWidgets.bool(m, "layers.slimeChunks", d)) {
                    Long seed = m.slimeSeed(d);
                    if (seed != null && MapClient.isSlimeChunk(seed, cx, cz)) {
                        s.hover += (s.hover.isEmpty() ? "" : " · ") + Component.translatable("yangworldmap.ui.slime_chunk").getString();
                    }
                }
                if (col != null) {
                    s.hover += (s.hover.isEmpty() ? "" : " · ")
                            + Component.translatable("yangworldmap.ui.recorded_at", RECORDED_TIME.format(Instant.ofEpochMilli(col.recordedAt()))).getString();
                }
            }
        }
        if (b.contains(c.mouseX(), c.mouseY()) && s.cursorX != null) {
            s.hover += (s.hover.isEmpty() ? "" : " · ") + Component.translatable("yangworldmap.ui.region_state." + s.cursorStatus).getString();
            if ("error".equals(s.cursorStatus) || "readonly".equals(s.cursorStatus)) {
                r.text("!", MapWidgets.ir(c.mouseX()) + 8, MapWidgets.ir(c.mouseY()) + 8, 0xffff9966, true);
            }
        }
        s.status = s.hover;
        if (s.isometric && s.status.isEmpty() && c.state("map.isoCache") instanceof IsometricCache cache) {
            int[] p = cache.progress();
            if (p[1] > 0 && p[0] < p[1]) {
                s.status = Component.translatable("yangworldmap.ui.iso_loading", p[0], p[1]).getString();
            }
        }
    }

    private static boolean menuClick(WidgetContext c, MapClient m, MapViewState s, PixelRect menu, double x, double y, int scrollY) {
        if (!menu.contains(x, y)) return false;
        MenuContext target = (MenuContext) c.state("map.menuContext");
        if (target == null) return false;
        int headerH = menuHeaderHeight(target);
        int bodyTop = menu.y() + headerH;
        if (y < bodyTop || y >= menu.bottom() - 2) return true;
        int offset = (int) (y - bodyTop) + Math.max(0, scrollY);
        String[] actions = menuActions(c, s);
        int item = -1;
        int cur = 0;
        for (int i = 0; i < actions.length; i++) {
            int h = "-".equals(actions[i]) ? MENU_SEP : MENU_ROW;
            if (offset >= cur && offset < cur + h) {
                item = "-".equals(actions[i]) ? -1 : i;
                break;
            }
            cur += h;
        }
        if (item < 0 || item >= actions.length) return true;
        Waypoint selected = target.waypoint();
        String action = actions[item];
        boolean personal = target.personal();
        int actLayer = target.activeLayer();
        switch (action) {
            case "edit" -> { if (personal) m.editWaypoint(selected); }
            case "navigate" -> {
                if (selected != null) {
                    s.navigateTo(selected);
                } else {
                    Waypoint p = m.newWaypoint(target.x(), target.y(), target.z(), target.dimension(), "map");
                    p.name = Component.translatable("yangworldmap.client.temporary_target").getString();
                    p.type = "temporary";
                    s.navigateTo(p);
                }
            }
            case "teleport" -> {
                Double targetY = target.liveY();
                if (selected != null) {
                    if (m.teleportTo(selected)) {
                        m.notify("yangworldmap.ui.exploration.teleported", selected.name, "success");
                        UiWindows.closeActive();
                    }
                } else if (targetY == null) {
                    return true;
                } else if (m.teleportTo(target.dimension(), MapWidgets.floor(target.x()) + 0.5, targetY, MapWidgets.floor(target.z()) + 0.5)) {
                    String label = String.format(Locale.ROOT, "%d, %d, %d",
                            MapWidgets.floor(target.x()), MapWidgets.floor(targetY), MapWidgets.floor(target.z()));
                    m.notify("yangworldmap.ui.exploration.teleported", label, "success");
                    UiWindows.closeActive();
                }
            }
            case "cancel_navigation" -> s.clearTarget();
            case "hide" -> {
                if (personal && !m.dataReadOnly()) {
                    boolean prev = selected.enabled;
                    selected.enabled = false;
                    if (!m.saveWaypoint(selected)) selected.enabled = prev;
                }
            }
            case "delete" -> { if (personal) m.deleteWaypoint(selected); }
            case "share" -> {
                Double targetY = target.liveY();
                m.share(selected != null ? selected : m.newWaypoint(target.x(), targetY, target.z(), target.dimension(), "map"));
            }
            case "create" -> {
                Double targetY = target.liveY();
                m.createWaypoint(target.x(), targetY, target.z(), target.dimension(), targetY == null ? "unknown" : "map");
            }
            case "copy_coordinates" -> {
                Double targetY = target.liveY();
                Minecraft.getInstance().keyboardHandler.setClipboard(String.format(Locale.ROOT, "%d %s %d",
                        MapWidgets.floor(target.x()), targetY == null ? "?" : Integer.toString(MapWidgets.floor(targetY)), MapWidgets.floor(target.z())));
                m.notify("yangworldmap.ui.coordinates_copied", "", "info");
            }
            case "copy_chunk_coordinates" -> {
                String txt = target.multiSelection()
                        ? String.format(Locale.ROOT, "%d %d .. %d %d", target.minChunkX(), target.minChunkZ(), target.maxChunkX(), target.maxChunkZ())
                        : String.format(Locale.ROOT, "%d %d", target.minChunkX(), target.minChunkZ());
                Minecraft.getInstance().keyboardHandler.setClipboard(txt);
                m.notify("yangworldmap.ui.chunk_coordinates_copied", txt, "info");
            }
            case "copy_converted_coordinates" -> {
                String conv = MapOverlayRenderer.convertedCoords(m, target.dimension(), target.x(), target.z()).replace(", ", " ");
                if (!conv.isEmpty()) {
                    Minecraft.getInstance().keyboardHandler.setClipboard(conv);
                    m.notify("yangworldmap.ui.coordinates_copied", conv, "info");
                }
            }
            case "add_measure" -> {
                Waypoint mp = new Waypoint();
                mp.x = MapWidgets.floor(target.x()) + 0.5;
                mp.y = target.y();
                mp.z = MapWidgets.floor(target.z()) + 0.5;
                mp.dimension = target.dimension();
                s.measurement.add(mp);
            }
            case "clear_measure" -> s.measurement.clear();
            case "export_selection" -> ExplorationUi.openExport(
                    s, target.minChunkX() * 16, target.minChunkZ() * 16, target.maxChunkX() * 16 + 15, target.maxChunkZ() * 16 + 15);
            case "clear_chunk_selection" -> s.clearChunkSelection();
            case "claim_chunks", "unclaim_chunks", "forceload_chunks", "unforceload_chunks" -> {
                String act = switch (action) {
                    case "claim_chunks" -> "claim";
                    case "unclaim_chunks" -> "unclaim";
                    case "forceload_chunks" -> "forceload";
                    default -> "unforceload";
                };
                m.sendChunkAction(act, target.dimension(), target.minChunkX(), target.minChunkZ(), target.maxChunkX(), target.maxChunkZ());
            }
            case "refresh_chunk" -> {
                long dx = (long) target.maxChunkX() - target.minChunkX() + 1L;
                long dz = (long) target.maxChunkZ() - target.minChunkZ() + 1L;
                if (dx <= 0 || dz <= 0 || dx > 1024 || dz > 1024 || dx * dz > 1024) {
                    m.notify("yangworldmap.ui.chunk_action_failed", "", "warning");
                    return false;
                }
                int queued = m.terrain().refreshChunks(target.dimension(), actLayer, target.minChunkX(), target.minChunkZ(), target.maxChunkX(), target.maxChunkZ());
                if (queued > 0) m.notify("yangworldmap.ui.chunk_refreshed", Integer.toString(queued), "success");
                else m.notify("yangworldmap.ui.chunk_not_loaded", "", "info");
            }
            case "clear_chunk", "confirm_clear_chunk" -> {
                if (!Boolean.TRUE.equals(c.state("map.confirmClearChunk"))) {
                    c.putState("map.confirmClearChunk", true);
                    return true;
                }
                c.putState("map.confirmClearChunk", false);
                long dx = (long) target.maxChunkX() - target.minChunkX() + 1L;
                long dz = (long) target.maxChunkZ() - target.minChunkZ() + 1L;
                if (dx <= 0 || dz <= 0 || dx > 1024 || dz > 1024 || dx * dz > 1024) {
                    m.notify("yangworldmap.ui.chunk_clear_failed", "", "error");
                    return false;
                }
                m.terrain().clearChunks(target.dimension(), actLayer, target.minChunkX(), target.minChunkZ(), target.maxChunkX(), target.maxChunkZ())
                        .whenComplete((cleared, error) -> Minecraft.getInstance().execute(() -> {
                            if (error != null) m.notify("yangworldmap.ui.chunk_clear_failed", moe.liar.yangworldmap.core.Failures.message(error), "error");
                            else m.notify("yangworldmap.ui.chunk_cleared", Integer.toString(cleared == null ? 0 : cleared), "success");
                        }));
            }
            case "retry_region" -> m.terrain().retryRegion(
                    target.dimension(), actLayer, Math.floorDiv(MapWidgets.floor(target.x()), 512), Math.floorDiv(MapWidgets.floor(target.z()), 512));
            case "rebuild_region", "confirm_rebuild_region" -> {
                if (!Boolean.TRUE.equals(c.state("map.confirmRebuild"))) {
                    c.putState("map.confirmRebuild", true);
                    return true;
                }
                c.putState("map.confirmRebuild", false);
                m.terrain().rebuildRegion(target.dimension(), actLayer, Math.floorDiv(MapWidgets.floor(target.x()), 512), Math.floorDiv(MapWidgets.floor(target.z()), 512))
                        .whenComplete((unused, error) -> Minecraft.getInstance().execute(() -> {
                            if (error != null) m.notify("yangworldmap.ui.region_rebuild_failed", moe.liar.yangworldmap.core.Failures.message(error), "error");
                            else m.notify("yangworldmap.ui.region_rebuild_queued", "", "success");
                        }));
            }
            default -> {}
        }
        return false;
    }

    @Override
    public boolean mousePressed(WidgetContext c, MouseButtonEvent e, boolean doubleClick) {
        MapClient m = MapClient.get();
        if (m == null || !c.bounds().contains(e.x(), e.y())) return false;
        MapViewState s = MapWidgets.state(c);
        s.synchronize();
        s.setIsometric(s.isometric);
        if (!MapWidgets.bool(m, "worldmap.enabled", MapWidgets.dim(s, m))
                || s.disabledLayerKey(m, MapWidgets.dim(s, m), s.displayedLayer()) != null) {
            return false;
        }
        c.requestFocus();
        String d = MapWidgets.dim(s, m);
        if (e.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            s.stopInertia();
            if (e.hasShiftDown() && !s.isometric) {
                double[] p = MapOverlayRenderer.pick(c, m, s, e.x(), e.y());
                if (p != null) {
                    int cx = Math.floorDiv(MapWidgets.floor(p[0]), 16);
                    int cz = Math.floorDiv(MapWidgets.floor(p[1]), 16);
                    s.setChunkSelection(d, cx, cz, cx, cz);
                    c.putState("map.press", new Press(e.x(), e.y(), e.x(), e.y(), false, false, true, cx, cz, System.nanoTime(), 0, 0));
                    return true;
                }
            }
            c.putState("map.press", new Press(e.x(), e.y(), e.x(), e.y(), doubleClick, false, false, 0, 0, System.nanoTime(), 0, 0));
            return true;
        }
        if (e.button() == InputConstants.MOUSE_BUTTON_RIGHT) {
            Waypoint selected = e.hasShiftDown() ? null : MapOverlayRenderer.waypointAt(c, m, s, e.x(), e.y());
            s.selectOnCanvas(selected, c.view());
            double[] p = MapOverlayRenderer.pick(c, m, s, e.x(), e.y());
            if (p == null) {
                if (selected != null) {
                    p = selected.y == null ? new double[]{selected.x, selected.z} : new double[]{selected.x, selected.z, selected.y};
                } else if (s.isometric) {
                    p = MapWidgets.isometricZoomFallback(s, e.x() - MapWidgets.cx(c.bounds()), e.y() - MapWidgets.cy(c.bounds()));
                } else {
                    return false;
                }
            }
            c.putState("map.confirmRebuild", false);
            c.putState("map.confirmClearChunk", false);
            int bx = MapWidgets.floor(p[0]);
            int bz = MapWidgets.floor(p[1]);
            int cx = Math.floorDiv(bx, 16);
            int cz = Math.floorDiv(bz, 16);
            boolean multi = selected == null && s.containsSelectedChunk(d, cx, cz);
            int minCx = multi ? s.selectionMinChunkX : cx;
            int minCz = multi ? s.selectionMinChunkZ : cz;
            int maxCx = multi ? s.selectionMaxChunkX : cx;
            int maxCz = multi ? s.selectionMaxChunkZ : cz;
            if (selected == null && !multi) s.clearChunkSelection();
            MapColumn col = m.terrain().cachedColumn(d, s.displayedLayer(), bx, bz);
            if (col == null) {
                m.terrain().prefetchRegion(d, s.displayedLayer(), Math.floorDiv(bx, 512), Math.floorDiv(bz, 512));
            }
            Double contextY = resolveY(col == null ? null : col.height(), selected == null ? null : selected.y, p, s.isometric);
            String biome = col != null && col.biome() != null && !col.biome().isBlank() ? UiLabels.biome(col.biome()) : "";
            var claim = MapOverlayRenderer.claimAt(m, d, bx, bz);
            String claimLabel = claim != null ? Objects.toString(claim.label(), "") : "";
            s.menuChunkX = cx;
            s.menuChunkZ = cz;
            s.menuBlockX = bx;
            s.menuBlockZ = bz;
            if (!c.fire("contextMenu", new Coordinates.Position(p[0], contextY, p[1], d))) {
                c.putState("map.menuContext", new MenuContext(
                        m, m.terrain(), Minecraft.getInstance().level, connectionGeneration(), m.instanceId(), d,
                        s.layer, s.mode, s.isometric, p[0], contextY, p[1], selected, selected != null && m.waypoints().contains(selected),
                        minCx, minCz, maxCx, maxCz, biome, claimLabel, multi));
                openMenu(c, s, e.x(), e.y());
            }
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseReleased(WidgetContext c, MouseButtonEvent e) {
        if (e.button() != InputConstants.MOUSE_BUTTON_LEFT || !(c.state("map.press") instanceof Press press)) return false;
        c.putState("map.press", null);
        if (press.selecting()) return true;
        MapClient m = MapClient.get();
        MapViewState s = MapWidgets.state(c);
        if (m != null && press.dragged() && System.nanoTime() - press.lastDragNanos() <= 80_000_000L) {
            s.applyInertia(press.velX(), press.velZ());
            return true;
        }
        if (m == null || press.dragged() || !c.bounds().contains(e.x(), e.y())) return true;
        s.synchronize();
        s.setIsometric(s.isometric);
        if (!MapWidgets.bool(m, "worldmap.enabled", MapWidgets.dim(s, m))
                || s.disabledLayerKey(m, MapWidgets.dim(s, m), s.displayedLayer()) != null) {
            return true;
        }
        s.selectOnCanvas(MapOverlayRenderer.waypointAt(c, m, s, press.x(), press.y()), c.view());
        RadarContact contact = MapOverlayRenderer.radarAt(c, m, s, press.x(), press.y());
        if (s.selectedWaypoint == null && contact != null && "player".equals(contact.category())) {
            m.trackPlayer(contact.id());
            m.notify("yangworldmap.ui.tracking_player", contact.name(), "info");
        } else {
            if (s.selectedWaypoint == null) s.clearChunkSelection();
            if (press.doubleClick()) {
                double[] p = MapOverlayRenderer.pick(c, m, s, press.x(), press.y());
                if (p != null) s.center(p[0], p[1]);
            }
        }
        return true;
    }

    @Override
    public boolean mouseDragged(WidgetContext c, MouseButtonEvent e, double dx, double dy) {
        if (e.button() != InputConstants.MOUSE_BUTTON_LEFT) return false;
        MapViewState s = MapWidgets.state(c);
        MapClient m = MapClient.get();
        if (m == null || !MapWidgets.bool(m, "worldmap.enabled", MapWidgets.dim(s, m))) return false;
        double stepDx = dx;
        double stepDy = dy;
        long nowNanos = System.nanoTime();
        if (c.state("map.press") instanceof Press press) {
            if (press.selecting()) {
                double[] p = MapOverlayRenderer.pick(c, m, s, e.x(), e.y());
                if (p != null) {
                    int cx = Math.floorDiv(MapWidgets.floor(p[0]), 16);
                    int cz = Math.floorDiv(MapWidgets.floor(p[1]), 16);
                    s.setChunkSelection(MapWidgets.dim(s, m), press.startChunkX(), press.startChunkZ(), cx, cz);
                }
                c.putState("map.press", new Press(press.x(), press.y(), e.x(), e.y(), false, true, true, press.startChunkX(), press.startChunkZ(), nowNanos, 0, 0));
                return true;
            }
            if (!press.dragged() && Math.hypot(e.x() - press.x(), e.y() - press.y()) < 4.0) return true;
            stepDx = e.x() - press.lastX();
            stepDy = e.y() - press.lastY();
            double dt = Math.max(1e-3, (nowNanos - press.lastDragNanos()) / 1_000_000_000.0);
            double prevX = s.centerX, prevZ = s.centerZ;
            panByScreenDelta(s, stepDx, stepDy);
            double instVx = (s.centerX - prevX) / dt;
            double instVz = (s.centerZ - prevZ) / dt;
            double velX = press.dragged() ? press.velX() * 0.45 + instVx * 0.55 : instVx;
            double velZ = press.dragged() ? press.velZ() * 0.45 + instVz * 0.55 : instVz;
            c.putState("map.press", new Press(press.x(), press.y(), e.x(), e.y(), press.doubleClick(), true, false, 0, 0, nowNanos, velX, velZ));
            return true;
        }
        panByScreenDelta(s, stepDx, stepDy);
        return true;
    }

    @Override
    public boolean mouseScrolled(WidgetContext c, double x, double y, double sx, double sy) {
        MapClient m = MapClient.get();
        if (m == null || sy == 0) return false;
        MapViewState s = MapWidgets.state(c);
        s.synchronize();
        s.setIsometric(s.isometric);
        if (!MapWidgets.bool(m, "worldmap.enabled", MapWidgets.dim(s, m))
                || s.disabledLayerKey(m, MapWidgets.dim(s, m), s.displayedLayer()) != null) {
            return false;
        }
        if (s.following && (sy <= 0 || Math.hypot(x - MapWidgets.cx(c.bounds()), y - MapWidgets.cy(c.bounds())) <= 48.0)) {
            s.zoomFollowing(s.targetZoom() * Math.pow(1.2, sy), MapWidgets.bool(m, "worldmap.smoothZoom", MapWidgets.dim(s, m)));
            return true;
        }
        double[] before = MapOverlayRenderer.pick(c, m, s, x, y);
        if (before == null && s.isometric) {
            before = MapWidgets.isometricZoomFallback(s, x - MapWidgets.cx(c.bounds()), y - MapWidgets.cy(c.bounds()));
        }
        if (before == null) return false;
        if (s.isometric) {
            double dx = x - MapWidgets.cx(c.bounds());
            double dy = y - MapWidgets.cy(c.bounds());
            double[] offset = MapProjection.unrotate((dy + dx / 2) / 2, (dy - dx / 2) / 2, s.orientation);
            double h = before.length > 2 ? before[2] : 64;
            double[] height = MapProjection.unrotate((h - 64) * s.heightScale, (h - 64) * s.heightScale, s.orientation);
            s.zoomAround(s.targetZoom() * Math.pow(1.2, sy), before[0] - height[0], before[1] - height[1],
                    offset[0], offset[1], MapWidgets.bool(m, "worldmap.smoothZoom", MapWidgets.dim(s, m)));
        } else {
            s.zoomAround(s.targetZoom() * Math.pow(1.2, sy), before[0], before[1],
                    x - MapWidgets.cx(c.bounds()), y - MapWidgets.cy(c.bounds()),
                    MapWidgets.bool(m, "worldmap.smoothZoom", MapWidgets.dim(s, m)));
        }
        return true;
    }

    @Override
    public boolean keyPressed(WidgetContext c, KeyEvent e) {
        MapClient m = MapClient.get();
        if (m == null) return false;
        return handleKey(c.view(), c.bounds(), c.mouseX(), c.mouseY(), e, m, MapWidgets.state(c));
    }

    static boolean handleKey(UiView view, PixelRect b, double mx, double my, KeyEvent e, MapClient m, MapViewState s) {
        s.synchronize();
        s.setIsometric(s.isometric);
        String d = MapWidgets.dim(s, m);
        if (!MapWidgets.bool(m, "worldmap.enabled", d)) return false;
        if (MapKeys.matches("pan_right", e) || MapKeys.matches("pan_left", e)
                || MapKeys.matches("pan_down", e) || MapKeys.matches("pan_up", e)) {
            return true;
        }
        if (MapKeys.matches("zoom_in", e) || MapKeys.matches("zoom_out", e)) {
            double factor = MapKeys.matches("zoom_in", e) ? 1.2 : (1.0 / 1.2);
            boolean smooth = MapWidgets.bool(m, "worldmap.smoothZoom", d);
            if (s.following) s.zoomFollowing(s.targetZoom() * factor, smooth);
            else s.zoomAround(s.targetZoom() * factor, s.centerX, s.centerZ, 0, 0, smooth);
            return true;
        }
        if (MapKeys.matches("follow", e)) s.followPlayer();
        else if (MapKeys.matches("help", e)) MapUi.toggleHelp();
        else if (MapKeys.matchesWithControl("jump", e)) {
            if (view != null) view.requestFocus("search");
        } else if (MapKeys.matches("rotate_left", e) && s.isometric) s.rotate(-1);
        else if (MapKeys.matches("rotate_right", e) && s.isometric) s.rotate(1);
        else if (MapKeys.matches("layer_up", e) && !s.isometric) s.stepLayer(1);
        else if (MapKeys.matches("layer_down", e) && !s.isometric) s.stepLayer(-1);
        else if (MapKeys.matches("create", e)) {
            if (b == null || !b.contains(mx, my) || s.disabledLayerKey(m, d, s.displayedLayer()) != null) return false;
            double[] p = MapOverlayRenderer.pick(b, m, s, mx, my);
            if (p == null && s.isometric) {
                p = MapWidgets.isometricZoomFallback(s, mx - MapWidgets.cx(b), my - MapWidgets.cy(b));
            }
            if (p == null) return false;
            Integer recorded = m.terrain().cachedHeight(d, s.displayedLayer(), MapWidgets.floor(p[0]), MapWidgets.floor(p[1]));
            Double yVal = resolveY(recorded, null, p, s.isometric);
            m.createWaypoint(MapWidgets.floor(p[0]), yVal == null ? null : Math.floor(yVal), MapWidgets.floor(p[1]), d, recorded == null ? "unknown" : "map");
        } else {
            return false;
        }
        return true;
    }
}
