package moe.liar.yangworldmap.client.render;

import com.mojang.blaze3d.platform.InputConstants;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import dev.fallacy.lib.ui.runtime.PopupLayer;
import dev.fallacy.lib.ui.widget.WidgetContext;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.exploration.ExplorationUi;
import moe.liar.yangworldmap.client.platform.UiWindows;
import moe.liar.yangworldmap.client.ui.UiLabels;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.terrain.MapColumn;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;

/** Right-click context menu popup, action builder, validation, and command dispatch for the world-map canvas. */
final class WorldMapContextMenu {
    private static final int MENU_ROW = 14;
    private static final int MENU_SEP = 5;

    private WorldMapContextMenu() {}

    record MenuContext(MapClient client, TerrainEngine terrain, Object level, int generation,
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

    static int connectionGeneration() {
        var client = MapClient.getIfInitialized();
        return client == null ? -1 : client.respawnGeneration();
    }

    static boolean validMenu(WidgetContext c, MapViewState s, MapClient m, Object session) {
        if (!s.ownsContextMenu(session)) return false;
        MenuContext menu = WorldMapCanvasWidget.nodeState(c).menuContext;
        if (menu == null || m == null || !m.active() || m.terrain() == null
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

    private static Double teleportY(MenuContext target) {
        Waypoint wp = target.waypoint();
        if (wp != null) {
            if (wp.y != null) return wp.y;
            if (Objects.equals(wp.dimension, target.dimension())) {
                Double y = target.liveY();
                return y == null ? null : y + 1.0;
            }
            MapColumn col = target.terrain() == null ? null
                    : target.terrain().cachedColumn(wp.dimension, -1, MapWidgets.floor(wp.x), MapWidgets.floor(wp.z));
            return col == null ? null : Double.valueOf(col.height() + 1.0);
        }
        Double y = target.liveY();
        return y == null ? null : y + 1.0;
    }

    private static int menuHeaderHeight(MenuContext target) {
        return target.waypoint() == null ? 24 : 14;
    }

    private static String[] menuActions(MenuContext target) {
        MapClient m = target.client();
        List<String> list = new ArrayList<>();
        if (target.waypoint() != null) {
            boolean canTp = m.canTeleport(target.waypoint().dimension, target.waypoint().x, 0.0, target.waypoint().z);
            if (target.personal()) {
                list.add("edit");
                if (canTp) list.add("teleport");
                list.add("hide");
                list.add("delete");
                list.add("share");
            } else {
                if (canTp) list.add("teleport");
                list.add("share");
            }
        } else {
            list.add("create");
            list.add("create_temporary");
            if (m.canTeleport(target.dimension(), target.x(), 0.0, target.z())) list.add("teleport");
            list.add("-");
            list.add("copy_coordinates");
            list.add("share");
            if (!target.isometric() && MapWidgets.bool(m, "export.enabled", target.dimension())) {
                list.add("export_selection");
            }
            if (target.multiSelection()) list.add("clear_chunk_selection");
            if (m.canClaimChunks() || m.canForceloadChunks()) {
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
        }
        return list.toArray(String[]::new);
    }

    private static Component menuLabel(String action, MenuContext target) {
        if ("refresh_chunk".equals(action) && target.chunkCount() > 1) {
            return Component.translatable("yangworldmap.ui.refresh_chunks", target.chunkCount());
        }
        return Component.translatable("yangworldmap.ui." + action);
    }

    private static String menuHeaderPrimary(MenuContext target) {
        if (target.waypoint() != null) {
            if (!Objects.equals(target.waypoint().dimension, target.dimension())) {
                return target.waypoint().name + " [" + UiLabels.dimension(target.waypoint().dimension) + "]";
            }
            return target.waypoint().name;
        }
        boolean hideCoords = target.client() != null && MapWidgets.bool(target.client(), "privacy.hideCoordinates", target.dimension());
        if (target.multiSelection()) {
            int w = target.maxChunkX() - target.minChunkX() + 1;
            int h = target.maxChunkZ() - target.minChunkZ() + 1;
            return Component.translatable("yangworldmap.ui.chunks_selected", target.chunkCount(), w, h).getString();
        }
        if (hideCoords) return Component.translatable("yangworldmap.ui.map_location").getString();
        Double yVal = target.liveY();
        return String.format(Locale.ROOT, "%d %s %d",
                MapWidgets.floor(target.x()),
                yVal == null ? "?" : Integer.toString(MapWidgets.floor(yVal)),
                MapWidgets.floor(target.z()));
    }

    private static String menuHeaderSecondary(MenuContext target) {
        if (target.waypoint() != null) return "";
        List<String> parts = new ArrayList<>();
        String biome = target.liveBiome();
        if (!biome.isEmpty()) parts.add(biome);
        if (target.claimLabel() != null && !target.claimLabel().isBlank()) parts.add(target.claimLabel());
        if (parts.isEmpty()) parts.add(UiLabels.dimension(target.dimension()));
        return String.join(" · ", parts);
    }

    private static int menuContentHeight(String[] actions) {
        int height = 0;
        for (String action : actions) height += "-".equals(action) ? MENU_SEP : MENU_ROW;
        return height;
    }

    static void open(WidgetContext c, MapViewState s, double x, double y,
                     Consumer<MouseButtonEvent> onRightClickOutside) {
        var point = c.screenPoint(x, y);
        Object session = new Object();
        WorldMapCanvasWidget.nodeState(c).menuSession = session;
        s.openContextMenu(session, () -> c.view().popups().close());
        c.view().popups().open(new PixelRect(MapWidgets.ir(point.x()), MapWidgets.ir(point.y()), 1, 1), new PopupLayer.PopupContent() {
            private double mouseX = Double.NaN, mouseY = Double.NaN;
            private int scrollY = 0;
            private PixelRect lastMenu = new PixelRect(0, 0, 0, 0);

            @Override
            public int measureWidth(Font font, int cellSize) {
                MenuContext target = WorldMapCanvasWidget.nodeState(c).menuContext;
                int width = 168;
                if (target != null) {
                    width = Math.max(width, font.width(menuHeaderPrimary(target)) + 16);
                    String sub = menuHeaderSecondary(target);
                    if (!sub.isEmpty()) width = Math.max(width, font.width(sub) + 16);
                    for (String action : menuActions(target)) {
                        if ("-".equals(action)) continue;
                        width = Math.max(width, font.width(menuLabel(action, target)) + 20);
                    }
                }
                return Math.min(250, width);
            }

            @Override
            public int measureHeight(Font font, int cellSize) {
                MenuContext target = WorldMapCanvasWidget.nodeState(c).menuContext;
                if (target == null) return 0;
                return menuHeaderHeight(target) + 2 + menuContentHeight(menuActions(target));
            }

            @Override
            public void render(UiRenderContext r, PixelRect menu) {
                if (!validMenu(c, s, MapClient.get(), session)) return;
                lastMenu = menu;
                r.fill(menu.x() + 2, menu.y() + 2, menu.width(), menu.height(), 0x60000000);
                r.fill(menu, 0xf01b1e23);
                r.outline(menu, 1, 0xff3c424c);
                MenuContext target = WorldMapCanvasWidget.nodeState(c).menuContext;
                int headerH = menuHeaderHeight(target);
                r.text(r.ellipsize(menuHeaderPrimary(target), menu.width() - 10), menu.x() + 5, menu.y() + 4, 0xffd0d7e2, false);
                if (headerH > 16) {
                    r.text(r.ellipsize(menuHeaderSecondary(target), menu.width() - 10), menu.x() + 5, menu.y() + 14, 0xff8e98a8, false);
                }
                r.fill(menu.x() + 1, menu.y() + headerH - 1, menu.width() - 2, 1, 0xff3c424c);
                String[] actions = menuActions(target);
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
                    boolean disabled = "teleport".equals(action) && teleportY(target) == null;
                    if (!disabled && insideBody && row.contains(mouseX, mouseY)) r.fill(row, 0x40f2b33d);
                    boolean danger = "delete".equals(action);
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
                MenuContext target = WorldMapCanvasWidget.nodeState(c).menuContext;
                if (target == null) return true;
                int bodyHeight = Math.max(0, menu.height() - menuHeaderHeight(target) - 2);
                int maxScroll = Math.max(0, menuContentHeight(menuActions(target)) - bodyHeight);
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
                    onRightClickOutside.accept(e);
                }
                return true;
            }

            @Override
            public void closed() {
                s.contextMenuClosed(session);
            }
        });
    }

    private static boolean menuClick(WidgetContext c, MapClient m, MapViewState s, PixelRect menu, double x, double y, int scrollY) {
        if (!menu.contains(x, y)) return false;
        MenuContext target = WorldMapCanvasWidget.nodeState(c).menuContext;
        if (target == null) return false;
        int headerH = menuHeaderHeight(target);
        int bodyTop = menu.y() + headerH;
        if (y < bodyTop || y >= menu.bottom() - 2) return true;
        int offset = (int) (y - bodyTop) + Math.max(0, scrollY);
        String[] actions = menuActions(target);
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
            case "teleport" -> {
                Double destY = teleportY(target);
                if (destY == null) return true;
                if (selected != null) {
                    if (m.teleportTo(selected.dimension, selected.x, destY, selected.z)) {
                        m.notify("yangworldmap.ui.exploration.teleported", selected.name, "success");
                        UiWindows.closeActive();
                    }
                } else if (m.teleportTo(target.dimension(), MapWidgets.floor(target.x()) + 0.5, destY, MapWidgets.floor(target.z()) + 0.5)) {
                    String label = String.format(Locale.ROOT, "%d, %d, %d",
                            MapWidgets.floor(target.x()), MapWidgets.floor(destY), MapWidgets.floor(target.z()));
                    m.notify("yangworldmap.ui.exploration.teleported", label, "success");
                    UiWindows.closeActive();
                }
            }
            case "hide" -> { if (personal) m.waypointService().hide(selected); }
            case "delete" -> { if (personal) m.deleteWaypoint(selected); }
            case "share" -> {
                Double targetY = target.liveY();
                m.share(selected != null ? selected : m.newWaypoint(target.x(), targetY, target.z(), target.dimension(), "map"));
            }
            case "create" -> {
                Double targetY = target.liveY();
                m.createWaypoint(target.x(), targetY, target.z(), target.dimension(), targetY == null ? "unknown" : "map");
            }
            case "create_temporary" -> {
                Double targetY = target.liveY();
                m.createTemporaryWaypoint(target.x(), targetY, target.z(), target.dimension(), targetY == null ? "unknown" : "map");
            }
            case "copy_coordinates" -> {
                Double targetY = target.liveY();
                Minecraft.getInstance().keyboardHandler.setClipboard(String.format(Locale.ROOT, "%d %s %d",
                        MapWidgets.floor(target.x()), targetY == null ? "?" : Integer.toString(MapWidgets.floor(targetY)), MapWidgets.floor(target.z())));
                m.notify("yangworldmap.ui.coordinates_copied", "", "info");
            }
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
            default -> {}
        }
        return false;
    }
}
