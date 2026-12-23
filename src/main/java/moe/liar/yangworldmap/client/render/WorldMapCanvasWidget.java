package moe.liar.yangworldmap.client.render;

import com.mojang.blaze3d.platform.InputConstants;
import dev.fallacy.lib.ui.layout.LayoutKind;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import dev.fallacy.lib.ui.runtime.UiView;
import dev.fallacy.lib.ui.widget.WidgetContext;
import dev.fallacy.lib.ui.widget.WidgetType;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.MapKeys;
import moe.liar.yangworldmap.client.RadarContact;
import moe.liar.yangworldmap.client.ui.MapUi;
import moe.liar.yangworldmap.client.ui.UiLabels;
import moe.liar.yangworldmap.core.Coordinates;
import moe.liar.yangworldmap.core.MapProjection;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.terrain.MapColumn;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.Locale;
import java.util.Objects;

/** Interactive world-map canvas widget (`yangworldmap:map_canvas`). */
final class WorldMapCanvasWidget implements WidgetType {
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

    static final class CanvasNodeState {
        final UnexploredMapBackground background = new UnexploredMapBackground();
        Press press;
        Long hoverRegion;
        Long hoverSince;
        long cursorSampleAt;
        boolean cursorSampled;
        IsoPickKey isoPickKey;
        WorldMapContextMenu.MenuContext menuContext;
        Object menuSession;
    }

    static CanvasNodeState nodeState(WidgetContext c) {
        if (c.state("map.canvasState") instanceof CanvasNodeState ns) return ns;
        CanvasNodeState ns = new CanvasNodeState();
        c.putState("map.canvasState", ns);
        return ns;
    }

    private record IsoPickKey(String dim, double mx, double my, double cx, double cz, double zoom,
                              int orientation, double heightScale, int layer, long dataRev) {}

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
        CanvasNodeState ns = nodeState(c);
        if (column != null) {
            s.cursorStatus = "recorded";
            ns.hoverRegion = null;
            ns.hoverSince = null;
        } else {
            int rx = Math.floorDiv(MapWidgets.floor(p[0]), 512);
            int rz = Math.floorDiv(MapWidgets.floor(p[1]), 512);
            TerrainEngine.RegionState state = m.terrain().regionState(dimension, s.displayedLayer(), rx, rz);
            s.cursorStatus = state.name().toLowerCase(Locale.ROOT);
            if ((state == TerrainEngine.RegionState.RECORDED || state == TerrainEngine.RegionState.UNKNOWN)
                    && !(ns.press != null && ns.press.dragged())) {
                long regionKey = ((long) rx << 32) | (rz & 0xffffffffL);
                long now = System.nanoTime();
                if (!Long.valueOf(regionKey).equals(ns.hoverRegion)) {
                    ns.hoverRegion = regionKey;
                    ns.hoverSince = now;
                } else if (ns.hoverSince != null && now - ns.hoverSince >= 150_000_000L) {
                    m.terrain().prefetchRegion(dimension, s.displayedLayer(), rx, rz);
                }
            }
        }
    }

    @Override
    public void unmounted(WidgetContext c) {
        CanvasNodeState ns = nodeState(c);
        if (MapWidgets.state(c).ownsContextMenu(ns.menuSession)) {
            MapWidgets.state(c).closeContextMenu();
        }
        c.putState("map.canvasState", null);
        c.putState("map.pointCache", null);
        suspendOrCloseIso(c);
        closeFlatPins(c);
        clearCursor(MapWidgets.state(c), null, "outside");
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
        CanvasNodeState ns = nodeState(c);
        if (!textFocus && !s.contextMenuOpen() && !s.showHelp && !(ns.press != null && ns.press.dragged())) {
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
            var localPlayer = Minecraft.getInstance().player;
            if (localPlayer != null) {
                var interpolated = localPlayer.getPosition(MapWidgets.partialTick(c));
                s.followPosition(interpolated.x, interpolated.y, interpolated.z);
            } else {
                s.followPosition(pos.x(), pos.y(), pos.z());
            }
        }
        PixelRect b = c.bounds();
        UiRenderContext r = c.render();
        r.pushClip(b);
        long now = System.nanoTime();
        if (!b.contains(c.mouseX(), c.mouseY())) {
            clearCursor(s, d, "outside");
            ns.isoPickKey = null;
        } else if (s.isometric) {
            IsoPickKey pickKey = new IsoPickKey(d, c.mouseX(), c.mouseY(), s.centerX, s.centerZ,
                    s.zoom, s.orientation, s.heightScale, s.displayedLayer(), m.terrain().dataRevision());
            if (!pickKey.equals(ns.isoPickKey)
                    && (!Objects.equals(s.cursorDimension, d) || !ns.cursorSampled || now - ns.cursorSampleAt >= 50_000_000L)) {
                updateCursor(c, m, s, d, c.mouseX(), c.mouseY());
                ns.cursorSampleAt = now;
                ns.cursorSampled = true;
                ns.isoPickKey = pickKey;
            }
        } else {
            updateCursor(c, m, s, d, c.mouseX(), c.mouseY());
            ns.cursorSampleAt = now;
            ns.cursorSampled = true;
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
            cache.render(r, b, m.terrain(), MapWidgets.instance(m), d, s, MapWidgets.currentViewRequest(m, s, d), ns.background);
        } else {
            suspendOrCloseIso(c);
            MapOverlayRenderer.FlatPins pins = (MapOverlayRenderer.FlatPins) c.state("map.flatPins");
            if (pins == null) {
                pins = new MapOverlayRenderer.FlatPins();
                c.putState("map.flatPins", pins);
            }
            MapOverlayRenderer.tiles(r, b, m, s, d, s.centerX, s.centerZ, s.zoom, s.displayedLayer(), pins, ns.background);
        }
        MapOverlayRenderer.overlays(c, m, s, d);
        renderCompassAndScaleBar(r, b, s);
        updateHoverStatus(c, r, b, m, s, d);
        r.popClip();
    }

    private static void renderCompassAndScaleBar(UiRenderContext r, PixelRect b, MapViewState s) {
        int compassX = b.right() - 24;
        int compassY = b.y() + 80;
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
                String typeLabel = UiLabels.waypointType(w.type);
                boolean crossDim = !Objects.equals(w.dimension, d);
                s.hover = w.name + (typeLabel.isEmpty() ? "" : " · " + typeLabel)
                        + (crossDim ? " · " + Component.translatable("yangworldmap.ui.cross_dimension_tag", UiLabels.dimension(w.dimension)).getString() : "")
                        + (player == null || crossDim ? "" : " · " + Math.round(Math.hypot(w.x - player.x(), w.z - player.z())) + "m")
                        + (hideCoordinates ? "" : " · " + (w.y == null
                                ? Component.translatable("yangworldmap.ui.height_unknown").getString()
                                : player == null || player.y() == null
                                        ? String.format(Locale.ROOT, "Y %.0f", w.y)
                                        : String.format(Locale.ROOT, "Y %.0f (Δ %+.0f)", w.y, w.y - player.y())));
            } else if (contact != null) {
                String label = MapMarkerPrimitives.formatEntityLabel(m, d, contact);
                s.hover = label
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
                    s.hover = String.format(Locale.ROOT, "%d, %s, %d",
                            bx, s.cursorY == null ? "?" : Integer.toString(MapWidgets.floor(s.cursorY)), bz);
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
            }
        }
        if (b.contains(c.mouseX(), c.mouseY()) && s.cursorX != null
                && ("error".equals(s.cursorStatus) || "readonly".equals(s.cursorStatus))) {
            s.hover += (s.hover.isEmpty() ? "" : " · ") + Component.translatable("yangworldmap.ui.region_state." + s.cursorStatus).getString();
            r.text("!", MapWidgets.ir(c.mouseX()) + 8, MapWidgets.ir(c.mouseY()) + 8, 0xffff9966, true);
        }
        s.status = s.hover;
        if (s.isometric && s.status.isEmpty() && c.state("map.isoCache") instanceof IsometricCache cache) {
            int[] p = cache.progress();
            if (p[1] > 0 && p[0] < p[1]) {
                s.status = Component.translatable("yangworldmap.ui.iso_loading", p[0], p[1]).getString();
            }
        }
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
                    nodeState(c).press = new Press(e.x(), e.y(), e.x(), e.y(), false, false, true, cx, cz, System.nanoTime(), 0, 0);
                    return true;
                }
            }
            nodeState(c).press = new Press(e.x(), e.y(), e.x(), e.y(), doubleClick, false, false, 0, 0, System.nanoTime(), 0, 0);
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
                nodeState(c).menuContext = new WorldMapContextMenu.MenuContext(
                        m, m.terrain(), Minecraft.getInstance().level, WorldMapContextMenu.connectionGeneration(), m.instanceId(), d,
                        s.layer, s.mode, s.isometric, p[0], contextY, p[1], selected, selected != null && m.waypoints().contains(selected),
                        minCx, minCz, maxCx, maxCz, biome, claimLabel, multi);
                WorldMapContextMenu.open(c, s, e.x(), e.y(), ev -> mousePressed(c, ev, false));
            }
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseReleased(WidgetContext c, MouseButtonEvent e) {
        CanvasNodeState ns = nodeState(c);
        if (e.button() != InputConstants.MOUSE_BUTTON_LEFT || ns.press == null) return false;
        Press press = ns.press;
        ns.press = null;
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
        if (s.selectedWaypoint == null) s.clearChunkSelection();
        if (press.doubleClick()) {
            double[] p = MapOverlayRenderer.pick(c, m, s, press.x(), press.y());
            if (p != null) s.center(p[0], p[1]);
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
        CanvasNodeState ns = nodeState(c);
        if (ns.press != null) {
            Press press = ns.press;
            if (press.selecting()) {
                double[] p = MapOverlayRenderer.pick(c, m, s, e.x(), e.y());
                if (p != null) {
                    int cx = Math.floorDiv(MapWidgets.floor(p[0]), 16);
                    int cz = Math.floorDiv(MapWidgets.floor(p[1]), 16);
                    s.setChunkSelection(MapWidgets.dim(s, m), press.startChunkX(), press.startChunkZ(), cx, cz);
                }
                ns.press = new Press(press.x(), press.y(), e.x(), e.y(), false, true, true, press.startChunkX(), press.startChunkZ(), nowNanos, 0, 0);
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
            ns.press = new Press(press.x(), press.y(), e.x(), e.y(), press.doubleClick(), true, false, 0, 0, nowNanos, velX, velZ);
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
