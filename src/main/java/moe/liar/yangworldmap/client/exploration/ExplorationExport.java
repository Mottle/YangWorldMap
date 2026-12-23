package moe.liar.yangworldmap.client.exploration;

import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.render.MapViewState;
import moe.liar.yangworldmap.client.render.MapWidgets;
import moe.liar.yangworldmap.core.*;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import java.util.*;

/** Builds the export overlays from the active map view. */
final class ExplorationExport {
    private ExplorationExport() {}
    enum Layer {
        LIGHTING("exportLighting"), CHUNK_GRID("exportChunkGrid"), REGION_GRID("exportRegionGrid"),
        WAYPOINTS("exportWaypoints"), CLAIMS("exportClaims"), ROUTES("exportRoutes"), TRACK("exportTrack");

        final String binding;
        Layer(String name) { this.binding = name + "On"; }
    }

    record Region(int minX, int minZ, int maxX, int maxZ, int scale) {
        long width() { return ((long) maxX - minX + scale) / scale; }
        long height() { return ((long) maxZ - minZ + scale) / scale; }
    }

    static final class InvalidRegion extends Exception {
        InvalidRegion(String key) { super(key); }
    }

    static Region region(String minX, String minZ, String maxX, String maxZ, String scale) throws InvalidRegion {
        int x0 = coordinate(minX), z0 = coordinate(minZ), x1 = coordinate(maxX), z1 = coordinate(maxZ);
        if (x0 > x1 || z0 > z1) throw new InvalidRegion("invalid_bounds");
        int step;
        try { step = Integer.parseInt(Objects.toString(scale, "").trim()); }
        catch (NumberFormatException e) { throw new InvalidRegion("invalid_scale"); }
        if (step <= 0) throw new InvalidRegion("invalid_scale");
        var region = new Region(x0, z0, x1, z1, TerrainEngine.normalizeExportScale(step));
        // Both spans may be 2^32, so multiplying before validating can overflow a long.
        if (region.width() > TerrainEngine.MAX_EXPORT_PIXELS / region.height()) throw new InvalidRegion("too_large");
        return region;
    }

    private static int coordinate(String value) throws InvalidRegion {
        try { return Integer.parseInt(Objects.toString(value, "").trim()); }
        catch (NumberFormatException e) { throw new InvalidRegion("invalid_bounds"); }
    }

    static TerrainEngine.ExportOptions options(MapClient c, MapViewState view, Set<Layer> layers, int scale) {
        TerrainEngine.ViewRequest base = MapWidgets.currentViewRequest(c, view, c.dimension());
        TerrainEngine.ViewRequest effective = layers.contains(Layer.LIGHTING) ? base
                : new TerrainEngine.ViewRequest(base.style(), base.mode(), base.shading(), base.unlitOverlay(), base.contours(), base.opaqueCoverage(), -1);
        String dim = c.dimension();
        List<TerrainEngine.ExportMarker> markers = new ArrayList<>();
        if (layers.contains(Layer.WAYPOINTS) && c.enabled("waypoint.enabled") && c.enabled("waypoint.showOnMap")) {
            Set<String> disabledGroups = new HashSet<>();
            for (var grp : c.groups()) if (!grp.enabled) disabledGroups.add(grp.name);
            for (Waypoint w : c.waypoints()) if (w.deletedAt == 0 && w.enabled && w.globalVisible && Objects.equals(w.dimension, dim)
                    && view.groupVisibility.getOrDefault(w.group, true) && !disabledGroups.contains(w.group))
                markers.add(new TerrainEngine.ExportMarker(w.x, w.z, w.name, w.color));
            if (view.showPublic) for (Waypoint w : c.publicWaypoints()) if (w.deletedAt == 0 && w.enabled && w.globalVisible && Objects.equals(w.dimension, dim)
                    && view.groupVisibility.getOrDefault(w.group, true) && !disabledGroups.contains(w.group))
                markers.add(new TerrainEngine.ExportMarker(w.x, w.z, w.name, w.color));
        }
        List<TerrainEngine.ExportArea> claims = new ArrayList<>();
        if (layers.contains(Layer.CLAIMS)) {
            for (var cl : c.claims()) if (Objects.equals(cl.dimension(), dim))
                claims.add(new TerrainEngine.ExportArea(cl.minX(), cl.minZ(), cl.maxX(), cl.maxZ(), cl.label(), cl.color()));
        }
        List<TerrainEngine.ExportPolyline> polylines = new ArrayList<>();
        if (layers.contains(Layer.ROUTES) && c.enabled("navigation.routes")) {
            for (Route r : c.routes()) {
                List<double[]> seg = new ArrayList<>();
                for (Waypoint wp : r.points) {
                    if (Objects.equals(wp.dimension, dim)) seg.add(new double[]{wp.x, wp.z});
                    else { if (seg.size() >= 2) polylines.add(new TerrainEngine.ExportPolyline(seg, 0x55ccff, 2.5f)); seg = new ArrayList<>(); }
                }
                if (seg.size() >= 2) polylines.add(new TerrainEngine.ExportPolyline(seg, 0x55ccff, 2.5f));
            }
        }
        if (layers.contains(Layer.TRACK) && c.enabled("navigation.track")) {
            for (List<Track.Point> raw : c.track().segments) {
                List<double[]> seg = new ArrayList<>();
                for (Track.Point pt : raw) {
                    if (Objects.equals(pt.dimension(), dim)) seg.add(new double[]{pt.x(), pt.z()});
                    else { if (seg.size() >= 2) polylines.add(new TerrainEngine.ExportPolyline(seg, 0xf2b33d, 2.0f)); seg = new ArrayList<>(); }
                }
                if (seg.size() >= 2) polylines.add(new TerrainEngine.ExportPolyline(seg, 0xf2b33d, 2.0f));
            }
        }
        return new TerrainEngine.ExportOptions(effective, layers.contains(Layer.CHUNK_GRID), layers.contains(Layer.REGION_GRID), markers, claims, polylines, scale);
    }
}
