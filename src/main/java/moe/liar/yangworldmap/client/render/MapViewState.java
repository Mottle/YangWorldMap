package moe.liar.yangworldmap.client.render;

import moe.liar.yangworldmap.core.MapProjection;
import moe.liar.yangworldmap.core.Route;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.client.MapClient;
import java.util.ArrayList;
import java.util.List;

/** Mutable per-window view model. Coordinates and zoom remain doubles until drawing. */
public final class MapViewState {
    public double centerX, centerZ, zoom = 2.0;
    public String dimension;
    public int layer = -1;
    public String mode = "auto";
    public boolean following = true, isometric, chunkGrid, regionGrid, showHelp, sidebarOpen;
    public dev.fallacy.lib.ui.layout.PixelRect canvasBounds;
    public double canvasMouseX = Double.NaN, canvasMouseY = Double.NaN;
    private Object contextMenuSession;
    private Runnable contextMenuClose;
    public boolean contextMenuOpen() { return contextMenuSession != null; }
    boolean ownsContextMenu(Object session) { return session != null && contextMenuSession == session; }
    void openContextMenu(Object session, Runnable close) { Runnable previous=contextMenuClose; contextMenuSession=session; contextMenuClose=close; if(previous!=null) previous.run(); }
    void contextMenuClosed(Object session) { if (ownsContextMenu(session)) { contextMenuSession=null; contextMenuClose=null; menuChunkX=menuChunkZ=menuBlockX=menuBlockZ=null; } }
    public void closeContextMenu() { Runnable close=contextMenuClose; contextMenuSession=null; contextMenuClose=null; menuChunkX=menuChunkZ=menuBlockX=menuBlockZ=null; if(close!=null) close.run(); }
    public boolean showWaypoints = true, showRadar = true, showPublic = true, showTeam = true, showClaims = true, showRoutes = true, showTrack = true;
    public final java.util.Map<String,Boolean> groupVisibility = new java.util.HashMap<>();
    public int orientation;
    public String colorLayer = "color";
    public boolean unlitOverlay, contours;
    private record Saved(double x,double z,double zoom,String mode,int layer,boolean following) {}
    private final java.util.Map<String,Saved> dimensions = new java.util.HashMap<>();
    private final java.util.Map<String,String> remoteModes = new java.util.HashMap<>();
    private double zoomStart, zoomTarget, zoomAnchorX, zoomAnchorZ, zoomScreenX, zoomScreenY;
    private long zoomAt;
    private boolean zoomActive;
    private double panVelX, panVelZ;
    private long lastMotionAt;

    public double heightScale = 1.0;
    public String minimapPreset = "corner";
    public boolean useMinimapPreset;
    public int hudX, hudY;
    public double hudPreviewSize = 160, hudPreviewOpacity = 1;
    /** Editor hooks: the preview reports wheel resizes and reads the live information line. */
    public java.util.function.IntConsumer hudPreviewResize;
    public java.util.function.Supplier<String> hudPreviewInfo = () -> "";
    /** Non-null only in the editor; values already include the current server policy. */
    public java.util.function.Function<String,Object> hudPreviewSetting;
    public Runnable hudPreviewRefresh;
    /** Information band height the editor already computed for this frame; negative when not provided. */
    public int hudPreviewInfoHeight = -1;
    /** Cursor values are null when unavailable; status is outside, unknown, recorded or disabled. */
    public Double cursorX, cursorY, cursorZ;
    public String cursorDimension, cursorStatus = "outside";
    public String hover = "", status = "";
    public String hoveredWaypointId;
    public Waypoint selectedWaypoint;
    public Integer selectionMinChunkX, selectionMinChunkZ, selectionMaxChunkX, selectionMaxChunkZ;
    public String selectionDimension;
    public Integer menuChunkX, menuChunkZ, menuBlockX, menuBlockZ;
    public final List<Waypoint> measurement = new ArrayList<>();
    public int[] pendingExportBounds;
    /** The mounted map may synchronize canvas picks with its waypoint list. */
    public java.util.function.BiConsumer<Waypoint, dev.fallacy.lib.ui.runtime.UiView> canvasSelection;
    public void selectOnCanvas(Waypoint point, dev.fallacy.lib.ui.runtime.UiView view) {
        selectedWaypoint=point;
        if(canvasSelection!=null) canvasSelection.accept(point,view);
    }
    public boolean hasChunkSelection(String dim) {
        return selectionMinChunkX != null && selectionMinChunkZ != null
                && selectionMaxChunkX != null && selectionMaxChunkZ != null
                && java.util.Objects.equals(selectionDimension, dim);
    }
    public void setChunkSelection(String dim, int cx0, int cz0, int cx1, int cz1) {
        selectionDimension = dim;
        selectionMinChunkX = Math.min(cx0, cx1);
        selectionMinChunkZ = Math.min(cz0, cz1);
        selectionMaxChunkX = Math.max(cx0, cx1);
        selectionMaxChunkZ = Math.max(cz0, cz1);
    }
    public void clearChunkSelection() {
        selectionDimension = null;
        selectionMinChunkX = selectionMinChunkZ = selectionMaxChunkX = selectionMaxChunkZ = null;
    }
    public int selectedChunkCount() {
        if (selectionMinChunkX == null || selectionMaxChunkX == null || selectionMinChunkZ == null || selectionMaxChunkZ == null) return 0;
        return (selectionMaxChunkX - selectionMinChunkX + 1) * (selectionMaxChunkZ - selectionMinChunkZ + 1);
    }
    public int[] selectedBlockBounds() {
        if (selectionMinChunkX == null || selectionMaxChunkX == null || selectionMinChunkZ == null || selectionMaxChunkZ == null) return null;
        return new int[]{selectionMinChunkX * 16, selectionMinChunkZ * 16, selectionMaxChunkX * 16 + 15, selectionMaxChunkZ * 16 + 15};
    }
    public boolean containsSelectedChunk(String dim, int cx, int cz) {
        return hasChunkSelection(dim) && cx >= selectionMinChunkX && cx <= selectionMaxChunkX && cz >= selectionMinChunkZ && cz <= selectionMaxChunkZ;
    }
    public final List<Route> routes = new ArrayList<>();

    public static final double MAX_WORLD_COORD = 30_000_000.0;
    private static double clampCoord(double v) { return Math.max(-MAX_WORLD_COORD, Math.min(MAX_WORLD_COORD, v)); }

    public void center(double x, double z) {
        if (Double.isFinite(x) && Double.isFinite(z)) {
            zoomActive = false; panVelX = panVelZ = 0; lastMotionAt = 0;
            centerX = clampCoord(x); centerZ = clampCoord(z); following = false;
        }
    }
    /** Centers and zooms the camera to fit the inclusive world block rectangle inside {@code bounds}. */
    public void fitBounds(int minX, int minZ, int maxX, int maxZ, dev.fallacy.lib.ui.layout.PixelRect bounds) {
        if (maxX < minX || maxZ < minZ) return;
        double worldW = Math.max(1.0, (double) maxX - minX + 1.0);
        double worldH = Math.max(1.0, (double) maxZ - minZ + 1.0);
        double viewW = bounds != null && bounds.width() > 0 ? bounds.width() * 0.92 : 640.0;
        double viewH = bounds != null && bounds.height() > 0 ? bounds.height() * 0.92 : 360.0;
        double target = isometric
                ? Math.min(viewW / (worldW * 2.0 + worldH * 2.0), viewH / (worldW + worldH))
                : Math.min(viewW / worldW, viewH / worldH);
        setZoom(target);
        center((minX + (double) maxX + 1.0) * 0.5, (minZ + (double) maxZ + 1.0) * 0.5);
    }
    public void follow() { zoomActive = false; panVelX = panVelZ = 0; lastMotionAt = 0; following = true; }
    public void stopInertia() { panVelX = panVelZ = 0; lastMotionAt = 0; }
    /** Starts post-drag inertial gliding in world blocks per second. */
    public void applyInertia(double vx, double vz) {
        if (!Double.isFinite(vx) || !Double.isFinite(vz)) return;
        double maxSpeed = 4000.0 / Math.max(minZoom(), zoom);
        double speed = Math.hypot(vx, vz);
        if (speed < 20.0 / Math.max(minZoom(), zoom)) { stopInertia(); return; }
        if (speed > maxSpeed) {
            double s = maxSpeed / speed;
            vx *= s; vz *= s;
        }
        panVelX = vx; panVelZ = vz; lastMotionAt = System.nanoTime(); following = false;
    }
    /** Advances held-key smooth panning (screen-space unit axes) and drag inertia decay. */
    public void advanceMotion(double heldPanX, double heldPanY) {
        long now = System.nanoTime();
        double dt = lastMotionAt == 0 ? 1.0 / 60.0 : Math.min(0.05, Math.max(0.0, (now - lastMotionAt) / 1_000_000_000.0));
        lastMotionAt = now;
        if (heldPanX != 0 || heldPanY != 0) {
            panVelX = panVelZ = 0;
            double len = Math.hypot(heldPanX, heldPanY);
            double speed = 360.0 / Math.max(minZoom(), zoom);
            double sx = (heldPanX / len) * speed * dt;
            double sy = (heldPanY / len) * speed * dt;
            if (isometric) {
                double[] p = MapProjection.unrotate((sy + sx / 2.0) / 2.0, (sy - sx / 2.0) / 2.0, orientation);
                centerX = clampCoord(centerX + p[0]); centerZ = clampCoord(centerZ + p[1]);
            } else {
                centerX = clampCoord(centerX + sx); centerZ = clampCoord(centerZ + sy);
            }
            following = false;
            zoomActive = false;
            return;
        }
        if (panVelX != 0 || panVelZ != 0) {
            centerX = clampCoord(centerX + panVelX * dt);
            centerZ = clampCoord(centerZ + panVelZ * dt);
            double decay = Math.exp(-8.0 * dt);
            panVelX *= decay;
            panVelZ *= decay;
            double stopThreshold = 4.0 / Math.max(minZoom(), zoom);
            if (Math.hypot(panVelX, panVelZ) < stopThreshold) {
                panVelX = panVelZ = 0;
                lastMotionAt = 0;
            }
        } else {
            lastMotionAt = 0;
        }
    }
    /** Locate the camera on the isometric renderer's reference plane. */
    void followPosition(double x, Double y, double z) {
        double height = isometric && y != null && Double.isFinite(y) ? (y - MapProjection.REFERENCE_Y) * heightScale : 0;
        double[] d = MapProjection.rotate(height, height, -orientation);
        centerX = clampCoord(x - d[0]);
        centerZ = clampCoord(z - d[1]);
    }
    private static MapClient client() {
        return net.minecraft.client.Minecraft.getInstance() == null ? null : MapClient.get();
    }
    public void followPlayer() {
        MapClient m=client();
        if(m==null || m.dimension()==null) return;
        setDimension(m.dimension());
        var pos=m.currentPosition();
        if(pos!=null) followPosition(pos.x(),pos.y(),pos.z());
        follow();
    }
    public double minZoom() { return isometric ? 0.0625 : 0.015625; }
    public void zoomFollowing(double target, boolean smooth) {
        target=Math.max(minZoom(),Math.min(32,target));
        panVelX = panVelZ = 0; lastMotionAt = 0;
        if(!smooth) { setZoom(target); return; }
        zoomStart=zoom; zoomTarget=target; zoomAt=System.nanoTime(); zoomActive=true;
    }
    public void setZoom(double value) { if (Double.isFinite(value)) { zoom = Math.max(minZoom(), Math.min(32, value)); zoomActive = false; } }
    private static double dimensionCoordinateScale(MapClient client, String dim) {
        if (client != null && client.terrain() != null && dim != null) {
            try {
                var meta = client.terrain().dimensionMetadata(dim);
                if (meta != null && Double.isFinite(meta.coordinateScale()) && meta.coordinateScale() > 0) return meta.coordinateScale();
            } catch (java.io.IOException ignored) { }
        }
        return MapProjection.fallbackCoordinateScale(dim);
    }
    public void setDimension(String value) {
        if (java.util.Objects.equals(dimension,value)) return;
        closeContextMenu();
        clearChunkSelection();
        String previous=dimension;
        MapClient client=client(); if(previous==null && client!=null) previous=client.dimension();
        if (previous != null) dimensions.put(previous,new Saved(centerX,centerZ,zoom,mode,layer,following));
        dimension=value; Saved saved=dimensions.get(value);
        if(saved!=null) { centerX=saved.x; centerZ=saved.z; zoom=saved.zoom; mode=saved.mode; layer=saved.layer; following=saved.following; }
        else {
            if (previous != null && Double.isFinite(centerX) && Double.isFinite(centerZ)) {
                double ratio = dimensionCoordinateScale(client, previous) / Math.max(1e-6, dimensionCoordinateScale(client, value));
                centerX = clampCoord(centerX * ratio); centerZ = clampCoord(centerZ * ratio);
            }
            following=false; layer=-1; mode="auto";
        }
        zoomActive = false; panVelX = panVelZ = 0; lastMotionAt = 0; synchronize(); setIsometric(isometric);
    }
    static String constrainedMode(String requested, moe.liar.yangworldmap.config.MapSettings.Effective effective) {
        if (effective.locked() || (!effective.allowed().isEmpty() && !effective.allowed().contains(requested)))
            return java.util.Objects.toString(effective.value(), "auto");
        return requested;
    }
    /** Refresh policy-dependent state without writing settings or discarding remote choices. */
    public void synchronize() {
        MapClient m=client(); if(m==null || m.dimension()==null) return;
        String d=dimension==null?m.dimension():dimension;
        var effective=m.settings().effective("worldmap.mapType",m.instanceId(),d);
        boolean current=d.equals(m.dimension());
        String next=current?java.util.Objects.toString(effective.value(),"auto"):
                constrainedMode(remoteModes.computeIfAbsent(d,ignored->mode),effective);
        int nextLayer=layer;
        if(current) nextLayer="auto".equals(next)?(m.caveMode()?m.layer():-1):m.layer();
        else if("cave".equals(next) && nextLayer<0) nextLayer=0;
        if(!java.util.Objects.equals(mode,next) || layer!=nextLayer) closeContextMenu();
        mode=next; layer=nextLayer;
    }
    public static String disabledLayerKey(int displayedLayer, boolean surfaceEnabled, boolean caveEnabled, boolean caveTypeEnabled) {
        if(displayedLayer<0) return surfaceEnabled?null:"mapType.surfaceEnabled";
        if(!caveEnabled) return "cave.enabled";
        return caveTypeEnabled?null:"mapType.caveEnabled";
    }
    public String disabledLayerKey(MapClient m, String d, int displayedLayer) {
        return disabledLayerKey(displayedLayer,m.settings().bool("mapType.surfaceEnabled",m.instanceId(),d),
                m.settings().bool("cave.enabled",m.instanceId(),d),m.settings().bool("mapType.caveEnabled",m.instanceId(),d));
    }
    public void setLayer(int value) {
        // Prefer showing the chosen layer in cave mode; if policy keeps another mode, still fix the layer as before.
        if(value>=0 && !"cave".equals(mode)) setMode("cave");
        int previous=layer;
        layer=Math.max(-1,value); MapClient m=client();
        if(layer>=0 && m!=null && (dimension==null || dimension.equals(m.dimension()))) { m.setLayer(layer); layer=m.layer(); }
        else if(layer>=0 && m!=null) {
            var metadata=dimensionMetadata();String d=dimension==null?m.dimension():dimension;
            if(metadata!=null) {
                int height=m.settings().integer("cave.layerHeight",m.instanceId(),d);
                int low=Math.max(metadata.minY(),m.settings().integer("cave.minY",m.instanceId(),d));
                int high=Math.min(metadata.maxY(),m.settings().integer("cave.maxY",m.instanceId(),d));
                layer=Math.max(0,Math.max(Math.floorDiv(low-metadata.minY(),height),Math.min(Math.floorDiv(high-metadata.minY(),height),layer)));
            }
        }
        if(layer!=previous) closeContextMenu();
    }
    /** Steps cave layers from the current layer or the player's elevation when leaving surface view. */
    public void stepLayer(int delta) {
        int base = layer;
        if (base < 0) {
            MapClient m = client();
            base = m != null && (dimension == null || java.util.Objects.equals(dimension, m.dimension())) ? m.layer() : 0;
        }
        setLayer(Math.max(0, base + delta));
    }
    /** Clears per-world camera and selection state when leaving a world/server. */
    public void reset() {
        closeContextMenu();
        centerX = 0; centerZ = 0; zoom = 2.0; dimension = null; layer = -1; mode = "auto";
        following = true; isometric = false; orientation = 0; zoomActive = false; panVelX = panVelZ = 0; lastMotionAt = 0; showHelp = false;
        dimensions.clear(); remoteModes.clear(); groupVisibility.clear(); canvasSelection = null;
        selectedWaypoint = null; hoveredWaypointId = null;
        clearChunkSelection(); menuChunkX = menuChunkZ = menuBlockX = menuBlockZ = null;
        measurement.clear(); pendingExportBounds = null;
        cursorX = null; cursorY = null; cursorZ = null; cursorDimension = null; cursorStatus = "outside";
        hover = ""; status = ""; canvasBounds = null; canvasMouseX = Double.NaN; canvasMouseY = Double.NaN;
    }
    public void followHeight() {
        MapClient m=client();
        if(m==null || (dimension!=null && !dimension.equals(m.dimension()))) return;
        // Release a fixed layer even when policy forbids switching back to automatic mode.
        if(!"auto".equals(mode)) setMode("auto");
        m.followLayer();
        synchronize();
    }
    public int displayedLayer() { return isometric || "surface".equals(mode) ? -1 : layer; }
    public moe.liar.yangworldmap.terrain.TerrainEngine.DimensionMetadata dimensionMetadata() {
        MapClient m=client(); if(m==null || m.terrain()==null) return null;
        try { return m.terrain().dimensionMetadata(dimension==null?m.dimension():dimension); } catch(java.io.IOException e) { return null; }
    }
    public void retryCursorRegion() {
        MapClient m=client(); if(m==null || m.terrain()==null || cursorX==null || cursorZ==null) return;
        String d=dimension==null?m.dimension():dimension;
        m.terrain().retryRegion(d,displayedLayer(),Math.floorDiv((int)Math.floor(cursorX),512),Math.floorDiv((int)Math.floor(cursorZ),512));
    }
    public boolean setMode(String value) {
        if (value==null || !java.util.Set.of("auto", "surface", "cave").contains(value)) return false;
        MapClient m=client();
        if(m!=null) {
            String d=dimension==null?m.dimension():dimension;
            var effective=m.settings().effective("worldmap.mapType",m.instanceId(),d);
            if(!value.equals(constrainedMode(value,effective))) { synchronize(); return false; }
            if(java.util.Objects.equals(d,m.dimension())) {
                if(!value.equals(m.mode()) || !value.equals(effective.value())) {
                    if(!m.setMode(value)) { synchronize(); return false; }
                }
                value=java.util.Objects.toString(m.settings().effective("worldmap.mapType",m.instanceId(),d).value(),"auto");
            } else remoteModes.put(d,value);
        }
        if(!value.equals(mode)) closeContextMenu();
        mode=value;
        if ("cave".equals(value) && layer<0) layer=m!=null && (dimension==null || dimension.equals(m.dimension()))?m.layer():0;
        return true;
    }
    public String isometricDisabledReason() {
        MapClient m=client(); if(m==null || m.terrain()==null) return net.minecraft.network.chat.Component.translatable("yangworldmap.ui.map_unavailable").getString();
        String d=dimension==null?m.dimension():dimension;
        if(d==null) return net.minecraft.network.chat.Component.translatable("yangworldmap.ui.dimension_unavailable").getString();
        if("cave".equals(m.defaultModeForDimension(d))) return net.minecraft.network.chat.Component.translatable("yangworldmap.ui.no_surface_dimension").getString();
        var enabled=m.settings().effective("worldmap.enabled",m.instanceId(),d);
        var surface=m.settings().effective("mapType.surfaceEnabled",m.instanceId(),d);
        var iso=m.settings().effective("worldmap.isometric",m.instanceId(),d);
        if(!Boolean.TRUE.equals(enabled.value())) return enabled.reason()==null?net.minecraft.network.chat.Component.translatable("yangworldmap.ui.map_disabled").getString():enabled.reason();
        if(!Boolean.TRUE.equals(surface.value())) return surface.reason()==null?net.minecraft.network.chat.Component.translatable("yangworldmap.ui.surface_disabled").getString():surface.reason();
        if(iso.locked() && !Boolean.TRUE.equals(iso.value())) return iso.reason()==null?net.minecraft.network.chat.Component.translatable("yangworldmap.ui.isometric_disabled").getString():iso.reason();
        return "";
    }
    public void setIsometric(boolean value) {
        boolean previous=isometric;
        MapClient m=client();
        if(m==null || !isometricDisabledReason().isEmpty()) { isometric=false; if(previous) closeContextMenu(); return; }
        String d=dimension==null?m.dimension():dimension;
        var policy=m.settings().effective("worldmap.isometric",m.instanceId(),d);
        isometric=policy.locked()?Boolean.TRUE.equals(policy.value()):value;
        if(zoom<minZoom()) { zoom=minZoom(); zoomActive=false; }
        if(isometric!=previous) closeContextMenu();
    }
    public void zoomAround(double target,double worldX,double worldZ,double screenX,double screenY,boolean smooth) {
        target=Math.max(minZoom(),Math.min(32,target));
        panVelX = panVelZ = 0; lastMotionAt = 0;
        if(!smooth) { setZoom(target); center(worldX-screenX/zoom,worldZ-screenY/zoom); return; }
        zoomStart=zoom; zoomTarget=target; zoomAnchorX=worldX; zoomAnchorZ=worldZ;
        zoomScreenX=screenX; zoomScreenY=screenY; zoomAt=System.nanoTime(); zoomActive=true; following=false;
    }
    public double targetZoom() { return zoomActive?zoomTarget:zoom; }
    public void advanceZoom() {
        if(!zoomActive) return;
        double t=Math.max(0,Math.min(1,(System.nanoTime()-zoomAt)/120_000_000.0));
        double ease=1.0-Math.pow(1.0-t,3);
        zoom=zoomStart*Math.pow(zoomTarget/zoomStart,ease);
        if(!following) { centerX=clampCoord(zoomAnchorX-zoomScreenX/zoom); centerZ=clampCoord(zoomAnchorZ-zoomScreenY/zoom); }
        if(t>=1) zoomActive=false;
    }
    public void rotate(int steps) { orientation = Math.floorMod(orientation + steps, 4); }
    public void setHeightScale(double value) { if (Double.isFinite(value)) heightScale = Math.max(0.5, Math.min(2, value)); }
    public void setMinimapPreset(String value) { if ("corner".equals(value) || "large".equals(value)) { minimapPreset = value; useMinimapPreset = true; } }
    public void toggleMinimapPreset() { minimapPreset = "corner".equals(minimapPreset) ? "large" : "corner"; useMinimapPreset = true; }
    public void setHudPosition(int x, int y) { hudX = x; hudY = y; }
    public void setGroupVisible(String group, boolean visible) { groupVisibility.put(group,visible); }
    public void navigateTo(Waypoint waypoint) {
        MapClient m=client();
        if(m==null || waypoint==null || m.navigateViaPortal(waypoint)) return;
        // Only a missing portal link deserves this hint; disabled or inactive navigation fails silently as before.
        if(m.active() && m.enabled("navigation.enabled") && waypoint.deletedAt==0 && !java.util.Objects.equals(waypoint.dimension,m.dimension()))
            m.notify("yangworldmap.ui.exploration.portal_route_missing", "", "warning");
    }
    public void clearTarget() { MapClient m=client(); if(m!=null) m.cancelNavigation(); }
}
