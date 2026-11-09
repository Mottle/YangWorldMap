package moe.liar.yangworldmap.client.render;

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
    public boolean following = true, isometric, chunkGrid, regionGrid, showHelp;
    public boolean contextMenuOpen;
    public boolean showWaypoints = true, showRadar = true, showPublic = true, showTeam = true, showClaims = true, showRoutes = true, showTrack = true;
    public final java.util.Map<String,Boolean> groupVisibility = new java.util.HashMap<>();
    public int orientation;
    public String colorLayer = "color";
    public boolean unlitOverlay, contours;
    private record Saved(double x,double z,double zoom,String mode,int layer,boolean following) {}
    private final java.util.Map<String,Saved> dimensions = new java.util.HashMap<>();
    private double zoomStart, zoomTarget, zoomAnchorX, zoomAnchorZ, zoomScreenX, zoomScreenY;
    private long zoomAt;

    public double heightScale = 1.0;
    public String minimapPreset = "corner";
    public boolean useMinimapPreset;
    public int hudX, hudY;
    public double hudPreviewSize = 160, hudPreviewOpacity = 1;
    /** Editor hooks: the preview reports wheel resizes and reads the live information line. */
    public java.util.function.IntConsumer hudPreviewResize;
    public java.util.function.Supplier<String> hudPreviewInfo = () -> "";
    public double contextX, contextZ;
    public Double contextY;
    /** Cursor values are null when unavailable; status is outside, unknown, recorded or disabled. */
    public Double cursorX, cursorY, cursorZ;
    public String cursorDimension, cursorStatus = "outside";
    public String hover = "", status = "";
    public Waypoint selectedWaypoint;
    public final List<Route> routes = new ArrayList<>();

    public void center(double x, double z) {
        if (Double.isFinite(x) && Double.isFinite(z)) { centerX = x; centerZ = z; following = false; }
    }
    public void follow() { following = true; }
    public void setZoom(double value) { if (Double.isFinite(value)) { zoom = Math.max(0.125, Math.min(32, value)); zoomAt=0; } }
    public void setDimension(String value) {
        if (java.util.Objects.equals(dimension,value)) return;
        String previous=dimension;
        MapClient client=MapClient.get(); if(previous==null && client!=null) previous=client.dimension();
        if (previous != null) dimensions.put(previous,new Saved(centerX,centerZ,zoom,mode,layer,following));
        dimension=value; Saved saved=dimensions.get(value);
        if(saved!=null) { centerX=saved.x; centerZ=saved.z; zoom=saved.zoom; mode=saved.mode; layer=saved.layer; following=saved.following; }
        else { following=false; layer=-1; mode="auto"; }
        zoomAt=0; setIsometric(isometric);
    }
    public void setLayer(int value) {
        layer=Math.max(-1,value); MapClient m=MapClient.get();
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
    }
    public int displayedLayer() { return isometric || "surface".equals(mode) ? -1 : layer; }
    public moe.liar.yangworldmap.terrain.TerrainEngine.DimensionMetadata dimensionMetadata() {
        MapClient m=MapClient.get(); if(m==null || m.terrain()==null) return null;
        try { return m.terrain().dimensionMetadata(dimension==null?m.dimension():dimension); } catch(java.io.IOException e) { return null; }
    }
    public void retryCursorRegion() {
        MapClient m=MapClient.get(); if(m==null || m.terrain()==null || cursorX==null || cursorZ==null) return;
        String d=dimension==null?m.dimension():dimension;
        m.terrain().retryRegion(d,displayedLayer(),Math.floorDiv((int)Math.floor(cursorX),512),Math.floorDiv((int)Math.floor(cursorZ),512));
    }
    public void setMode(String value) {
        if (value==null || !java.util.Set.of("auto", "surface", "cave").contains(value)) return;
        mode=value; MapClient m=MapClient.get();
        if ("cave".equals(value) && layer<0) layer=m!=null && (dimension==null || dimension.equals(m.dimension()))?m.layer():0;
        if(m!=null && (dimension==null || dimension.equals(m.dimension()))) m.setMode(value);
    }
    public String isometricDisabledReason() {
        MapClient m=MapClient.get(); if(m==null || m.terrain()==null) return net.minecraft.network.chat.Component.translatable("yangworldmap.ui.map_unavailable").getString();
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
        MapClient m=MapClient.get();
        if(m==null || !isometricDisabledReason().isEmpty()) { isometric=false; return; }
        String d=dimension==null?m.dimension():dimension;
        var policy=m.settings().effective("worldmap.isometric",m.instanceId(),d);
        isometric=policy.locked()?Boolean.TRUE.equals(policy.value()):value;
    }
    public void zoomAround(double target,double worldX,double worldZ,double screenX,double screenY,boolean smooth) {
        target=Math.max(.125,Math.min(32,target));
        if(!smooth) { setZoom(target); center(worldX-screenX/zoom,worldZ-screenY/zoom); return; }
        zoomStart=zoom; zoomTarget=target; zoomAnchorX=worldX; zoomAnchorZ=worldZ;
        zoomScreenX=screenX; zoomScreenY=screenY; zoomAt=System.nanoTime(); following=false;
    }
    public double targetZoom() { return zoomAt==0?zoom:zoomTarget; }
    public void advanceZoom() {
        if(zoomAt==0) return;
        double t=Math.min(1,(System.nanoTime()-zoomAt)/100_000_000.0);
        zoom=zoomStart*Math.pow(zoomTarget/zoomStart,t);
        centerX=zoomAnchorX-zoomScreenX/zoom; centerZ=zoomAnchorZ-zoomScreenY/zoom;
        if(t>=1) zoomAt=0;
    }
    public void rotate(int steps) { orientation = Math.floorMod(orientation + steps, 4); }
    public void setHeightScale(double value) { if (Double.isFinite(value)) heightScale = Math.max(0.5, Math.min(2, value)); }
    public void setMinimapPreset(String value) { if ("corner".equals(value) || "large".equals(value)) { minimapPreset = value; useMinimapPreset = true; } }
    public void toggleMinimapPreset() { minimapPreset = "corner".equals(minimapPreset) ? "large" : "corner"; useMinimapPreset = true; }
    public void setHudPosition(int x, int y) { hudX = x; hudY = y; }
    public void setGroupVisible(String group, boolean visible) { groupVisibility.put(group,visible); }
    public void createContextWaypoint() { MapClient m=MapClient.get(); if(m!=null) m.createWaypoint(contextX,contextY,contextZ,dimension==null?m.dimension():dimension,contextY==null?"unknown":"map"); }
    public void navigateToContext() { MapClient m=MapClient.get(); if(m!=null) m.temporaryTarget(contextX,contextY,contextZ,dimension==null?m.dimension():dimension); }
    public void navigateTo(Waypoint waypoint) { MapClient m=MapClient.get(); if(m!=null) m.navigation().setTarget(waypoint); }
    public void clearTarget() { MapClient m=MapClient.get(); if(m!=null) m.navigation().clear(); }
}
