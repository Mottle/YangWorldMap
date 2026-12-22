package moe.liar.yangworldmap.client.exploration;

import dev.fallacy.lib.ui.client.ClientUi;
import dev.fallacy.lib.ui.binding.BindingContext;
import dev.fallacy.lib.ui.binding.BindingSchema;
import dev.fallacy.lib.ui.binding.MutableValue;
import dev.fallacy.lib.ui.event.RegisterUiEvent;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.render.MapViewState;
import moe.liar.yangworldmap.client.render.MapWidgets;
import moe.liar.yangworldmap.client.ui.UiLabels;
import moe.liar.yangworldmap.core.*;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import net.minecraft.network.chat.Component;

/** Exploration tools. The caller owns registration and supplies the active map view. */
public final class ExplorationUi {
    private static final String ID = "yangworldmap:exploration";
    private static final String[] ACTIONS = {"measureAdd", "measureCursor", "measureClear", "route", "routeAdd", "up", "down", "skip", "navigate", "track", "trackClear", "trackSave", "trackNext", "trackRestore", "portalFirst", "portalLink", "portalNavigate", "teleport", "exportExplored", "export", "cancel", "chunk", "region", "waypoints", "radar", "routes", "trackLayer", "height", "biome", "light"};
    private static final String[] FIELDS = {"name", "minX", "minZ", "maxX", "maxZ"};
    private static final String[] PAGES = {"measure", "route", "portal", "track", "layers", "export"};
    private static final String[] LAYERS = {"chunk", "region", "waypoints", "radar", "routes", "trackLayer", "height", "biome", "light", "track"};
    private static final String[] EXPORT_TOGGLES = {"exportLighting", "exportChunkGrid", "exportRegionGrid", "exportWaypoints", "exportClaims", "exportRoutes", "exportTrack"};
    private static final BindingSchema SCHEMA = schema();
    private ExplorationUi() {}
    private static Component t(String key) { return Component.translatable("yangworldmap.ui.exploration." + key); }
    private static BindingSchema schema() {
        BindingSchema.Builder b = BindingSchema.builder().value("status", String.class, false).value("selection", String.class, false).value("measurement", String.class, false).value("legend", String.class, false).value("legendSource", String.class, false).value("legendHeight", String.class, false).value("snapshot", String.class, false).value("canTeleport", Boolean.class, false).value("estimate", String.class, false);
        for (String f : FIELDS) b.value(f, String.class, true);
        b.value("pointId", String.class, true).value("routeId", String.class, true).value("routePointId", String.class, true)
         .value("exportScale", String.class, true)
         .value("pointOptions", List.class, false).value("routeOptions", List.class, false).value("routePointOptions", List.class, false);
        b.value("page", String.class, true).value("measureHint", String.class, false).value("portalHint", String.class, false).value("exportHint", String.class, false);
        for (String p : PAGES) b.value("hide_" + p, Boolean.class, false);
        b.value("hide_point", Boolean.class, false);
        for (String l : LAYERS) b.value(l + "On", Boolean.class, true);
        for (String e : EXPORT_TOGGLES) b.value(e + "On", Boolean.class, true);
        for (String a : ACTIONS) b.action(a);
        return b.build();
    }
    public static void register(RegisterUiEvent event) {
        event.registerDefinition(moe.liar.yangworldmap.client.ui.BundledLayouts.load("exploration"), SCHEMA);
        event.registerPreview(ID, () -> bindings(new MapViewState(), false));
    }
    public static void open(MapViewState state) { openPage(state, "layers"); }
    public static void openPortals(MapViewState state) { openPage(state, "portal"); }
    public static void openExport(MapViewState state, int minX, int minZ, int maxX, int maxZ) {
        Objects.requireNonNull(state).pendingExportBounds = new int[]{minX, minZ, maxX, maxZ};
        openPage(state, "export");
    }
    private static void openPage(MapViewState state, String page) {
        var context=bindings(Objects.requireNonNull(state),true,page);
        ClientUi.open(moe.liar.yangworldmap.client.ui.FallacyContextMenuBinder.prepare(dev.fallacy.lib.ui.document.UiDocuments.resolve(ID),context),context);
    }
    private static BindingContext bindings(MapViewState view, boolean live) {
        return bindings(view, live, "layers");
    }
    private static BindingContext bindings(MapViewState view, boolean live, String initialPage) {
        class State {
            String name = "", minX = "0", minZ = "0", maxX = "255", maxZ = "255", status = "", exportScale = "1";
            String pointId="", routeId="", page=initialPage; int routePoint = -1;
            String portal;
            String snapshotInstance;
            List<Path> snapshots = List.of();
            int snapshotIndex;
            boolean confirmTrackClear;
            boolean exportLighting = live && client() != null && client().active() ? client().enabled("worldmap.lighting") : true;
            boolean exportChunkGrid = view.chunkGrid;
            boolean exportRegionGrid = view.regionGrid;
            boolean exportWaypoints = true;
            boolean exportClaims = true;
            boolean exportRoutes = view.showRoutes;
            boolean exportTrack = view.showTrack;
            final List<Waypoint> measurement = view.measurement;
            {
                if (view.pendingExportBounds != null && view.pendingExportBounds.length == 4) {
                    minX = Integer.toString(view.pendingExportBounds[0]);
                    minZ = Integer.toString(view.pendingExportBounds[1]);
                    maxX = Integer.toString(view.pendingExportBounds[2]);
                    maxZ = Integer.toString(view.pendingExportBounds[3]);
                    view.pendingExportBounds = null;
                }
            }
            CompletableFuture<Path> export;
            MapClient client() { return live ? MapClient.get() : null; }
            List<Waypoint> points() { MapClient c = client(); return c == null || !c.active() ? List.of() : c.waypoints().stream().filter(p -> p.deletedAt == 0).toList(); }
            Waypoint point() { return points().stream().filter(p -> Objects.equals(p.id,pointId)).findFirst().orElse(null); }
            Route route() { MapClient c = client(); return c == null || !c.active() ? null : c.routes().stream().filter(r -> Objects.equals(r.id,routeId)).findFirst().orElse(null); }
            boolean allowed(String key) { MapClient c=client(); if(c==null || !c.active() || !c.enabled(key)) { message("disabled"); return false; } return true; }
            boolean enabled(String key) { MapClient c = client(); return c != null && c.active() && c.enabled(key); }
            boolean layer(String l) { return switch (l) {
                case "chunk" -> view.chunkGrid; case "region" -> view.regionGrid; case "waypoints" -> view.showWaypoints; case "radar" -> view.showRadar;
                case "routes" -> view.showRoutes; case "trackLayer" -> view.showTrack; case "height" -> enabled("layers.height"); case "biome" -> enabled("layers.biome");
                case "light" -> enabled("layers.light"); default -> enabled("navigation.track"); }; }
            void flip(String l) { switch (l) {
                case "chunk" -> view.chunkGrid = !view.chunkGrid; case "region" -> view.regionGrid = !view.regionGrid;
                case "waypoints" -> view.showWaypoints = !view.showWaypoints; case "radar" -> view.showRadar = !view.showRadar;
                case "routes" -> { view.showRoutes = !view.showRoutes; if (view.showRoutes && client() != null && client().active() && !enabled("navigation.routes")) toggle("navigation.routes"); }
                case "trackLayer" -> view.showTrack = !view.showTrack;
                case "track" -> { if (client() != null && client().active()) { toggle("navigation.track"); client().track().disconnect(); } }
                default -> toggle("layers." + l);
            } }
            boolean planar() { if (!view.isometric) return true; status = t("planar_only").getString(); return false; }
            String selection() { Waypoint p = point(); Route r = route(); return t("selection").getString() + ": " + (p == null ? "—" : p.name + " [" + UiLabels.dimension(p.dimension) + "]") + "  /  " + (r == null ? "—" : r.name + " (" + (routePoint < 0 || routePoint >= r.points.size() ? 0 : routePoint + 1) + "/" + r.points.size() + ") " + (routePoint < 0 || routePoint >= r.points.size() ? "" : r.points.get(routePoint).name)); }
            String measure() {
                double h = 0, d = 0; boolean three = measurement.size() >= 2, connected = true;
                for (int i = 1; i < measurement.size(); i++) { Waypoint a = measurement.get(i-1), b = measurement.get(i); if (!Objects.equals(a.dimension,b.dimension)) { connected = false; three = false; continue; } h += Math.hypot(a.x-b.x,a.z-b.z); var v = Route.distance3d(a,b); if (v.isPresent()) d += v.getAsDouble(); else three = false; }
                return t("measurement").getString() + ": " + measurement.size() + " · " + String.format(Locale.ROOT,"%.1f", h) + " m" + (three ? String.format(Locale.ROOT," · 3D %.1f m",d) : "") + (connected ? "" : " · " + t("dimension_break").getString());
            }
            int parsedScale() {
                try { return TerrainEngine.normalizeExportScale(Integer.parseInt(exportScale.trim())); }
                catch (RuntimeException ignored) { return 1; }
            }
            int[] bounds() { int a = Integer.parseInt(minX.trim()), b = Integer.parseInt(minZ.trim()), c = Integer.parseInt(maxX.trim()), d = Integer.parseInt(maxZ.trim()); if (a > c || b > d) throw new IllegalArgumentException(); return new int[]{a,b,c,d}; }
            String estimate() { try { int[] b = bounds(); int sc = parsedScale(); long w = ((long)b[2]-b[0]+1+sc-1)/sc, h = ((long)b[3]-b[1]+1+sc-1)/sc; if (w > TerrainEngine.MAX_EXPORT_PIXELS || h > TerrainEngine.MAX_EXPORT_PIXELS || w*h > TerrainEngine.MAX_EXPORT_PIXELS) return t("too_large").getString(); return t("estimate").getString() + ": " + w + " × " + h + " px (1:" + sc + ") · " + String.format(Locale.ROOT,"%.1f MiB", w*h*4.0/1048576); } catch (RuntimeException e) { return t("invalid_bounds").getString(); } }
            void save() { client().saveJourney(); }
            boolean toggle(String key) {
                MapClient c = client();
                if (c == null || !c.active()) return false;
                try {
                    c.settings().saveEdit(c.instanceId(), c.instanceId(), c.dimension(), key, !c.enabled(key), false);
                    return true;
                } catch (RuntimeException ex) {
                    status = Objects.toString(ex.getMessage(), t("save_failed").getString());
                    return false;
                }
            }
            void message(String key) { confirmTrackClear = false; status = t(key).getString(); }
            void refreshSnapshots() {
                MapClient c = client(); if (c == null || !c.active()) { snapshots = List.of(); snapshotInstance = null; return; }
                try { snapshots = TrackSnapshots.list(c.root(), c.instanceId()); snapshotInstance = c.instanceId(); snapshotIndex = 0; }
                catch (Exception e) { snapshots = List.of(); snapshotInstance = c.instanceId(); c.report("yangworldmap.ui.exploration.snapshot_failed", e); message("snapshot_failed"); }
            }
            void ensureSnapshots() { MapClient c = client(); if (c != null && c.active() && !Objects.equals(snapshotInstance, c.instanceId())) refreshSnapshots(); }
            Path snapshot() { ensureSnapshots(); return snapshots.isEmpty() ? null : snapshots.get(Math.floorMod(snapshotIndex, snapshots.size())); }
            boolean exportToggle(String key) { return switch (key) {
                case "exportLighting" -> exportLighting; case "exportChunkGrid" -> exportChunkGrid;
                case "exportRegionGrid" -> exportRegionGrid; case "exportWaypoints" -> exportWaypoints;
                case "exportClaims" -> exportClaims; case "exportRoutes" -> exportRoutes;
                default -> exportTrack; }; }
            void setExportToggle(String key, boolean val) { switch (key) {
                case "exportLighting" -> exportLighting = val; case "exportChunkGrid" -> exportChunkGrid = val;
                case "exportRegionGrid" -> exportRegionGrid = val; case "exportWaypoints" -> exportWaypoints = val;
                case "exportClaims" -> exportClaims = val; case "exportRoutes" -> exportRoutes = val;
                default -> exportTrack = val; }; }
            TerrainEngine.ExportOptions buildExportOptions(MapClient c) {
                TerrainEngine.ViewRequest base = MapWidgets.currentViewRequest(c, view, c.dimension());
                TerrainEngine.ViewRequest effective = exportLighting ? base
                        : new TerrainEngine.ViewRequest(base.style(), base.mode(), base.shading(), base.unlitOverlay(), base.contours(), base.opaqueCoverage(), -1);
                String dim = c.dimension();
                List<TerrainEngine.ExportMarker> markers = new ArrayList<>();
                if (exportWaypoints && c.enabled("waypoint.enabled") && c.enabled("waypoint.showOnMap")) {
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
                if (exportClaims) {
                    for (var cl : c.claims()) if (Objects.equals(cl.dimension(), dim))
                        claims.add(new TerrainEngine.ExportArea(cl.minX(), cl.minZ(), cl.maxX(), cl.maxZ(), cl.label(), cl.color()));
                }
                List<TerrainEngine.ExportPolyline> polylines = new ArrayList<>();
                if (exportRoutes && c.enabled("navigation.routes")) {
                    for (Route r : c.routes()) {
                        List<double[]> seg = new ArrayList<>();
                        for (Waypoint wp : r.points) {
                            if (Objects.equals(wp.dimension, dim)) seg.add(new double[]{wp.x, wp.z});
                            else { if (seg.size() >= 2) polylines.add(new TerrainEngine.ExportPolyline(seg, 0x55ccff, 2.5f)); seg = new ArrayList<>(); }
                        }
                        if (seg.size() >= 2) polylines.add(new TerrainEngine.ExportPolyline(seg, 0x55ccff, 2.5f));
                    }
                }
                if (exportTrack && c.enabled("navigation.track")) {
                    for (List<Track.Point> raw : c.track().segments) {
                        List<double[]> seg = new ArrayList<>();
                        for (Track.Point pt : raw) {
                            if (Objects.equals(pt.dimension(), dim)) seg.add(new double[]{pt.x(), pt.z()});
                            else { if (seg.size() >= 2) polylines.add(new TerrainEngine.ExportPolyline(seg, 0xf2b33d, 2.0f)); seg = new ArrayList<>(); }
                        }
                        if (seg.size() >= 2) polylines.add(new TerrainEngine.ExportPolyline(seg, 0xf2b33d, 2.0f));
                    }
                }
                return new TerrainEngine.ExportOptions(effective, exportChunkGrid, exportRegionGrid, markers, claims, polylines, parsedScale());
            }
        }
        State s = new State();
        BindingContext.Builder b = BindingContext.builder(SCHEMA)
            .value("name", String.class, MutableValue.of(() -> s.name, v -> s.name = v))
            .value("minX", String.class, MutableValue.of(() -> s.minX, v -> s.minX = v))
            .value("minZ", String.class, MutableValue.of(() -> s.minZ, v -> s.minZ = v))
            .value("maxX", String.class, MutableValue.of(() -> s.maxX, v -> s.maxX = v))
            .value("maxZ", String.class, MutableValue.of(() -> s.maxZ, v -> s.maxZ = v))
            .value("exportScale", String.class, MutableValue.of(() -> s.exportScale, v -> s.exportScale = v == null || v.isBlank() ? "1" : v))
            .value("status", String.class, () -> {
                MapClient c = s.client();
                if (c != null && s.export != null) {
                    var progress = c.terrain().exportProgress();
                    if (progress.running()) return t("exporting").getString() + ": " + progress.completed() + " / " + progress.total();
                }
                return s.status;
            })
            .value("selection", String.class, s::selection).value("measurement", String.class, s::measure)
            .value("estimate", String.class, s::estimate)
            .value("canTeleport", Boolean.class, () -> { MapClient c = s.client(); Waypoint p = s.point(); return c != null && p != null && c.canTeleport(p); })
            .value("snapshot", String.class, () -> { Path p = s.snapshot(); return t("snapshot").getString() + ": " + (p == null ? "—" : (s.snapshotIndex + 1) + "/" + s.snapshots.size() + " " + p.getFileName()); })
            .value("legendSource", String.class, () -> t("legend_source").getString())
            .value("legendHeight", String.class, () -> t("legend_height").getString())
            .value("legend", String.class, () -> t("legend").getString() + " · " + (view.chunkGrid ? "✓ " : "○ ") + t("chunk").getString() + " · " + (view.regionGrid ? "✓ " : "○ ") + t("region").getString() + " · " + (view.showWaypoints ? "✓ " : "○ ") + t("waypoints").getString() + " · " + (view.showRadar ? "✓ " : "○ ") + t("radar").getString());
        b.value("page", String.class, MutableValue.of(() -> s.page, v -> { s.confirmTrackClear = false; s.page = v == null || v.isBlank() ? "layers" : v; }))
         .value("measureHint", String.class, () -> t("measure_hint").getString()).value("portalHint", String.class, () -> t("portal_hint").getString()).value("exportHint", String.class, () -> t("export_hint").getString());
        for (String p : PAGES) b.value("hide_" + p, Boolean.class, () -> !p.equals(s.page));
        b.value("hide_point", Boolean.class, () -> !Set.of("measure", "route", "portal").contains(s.page));
        for (String l : LAYERS) b.value(l + "On", Boolean.class, MutableValue.of(() -> s.layer(l), v -> { if (v != null && v != s.layer(l)) s.flip(l); }));
        for (String e : EXPORT_TOGGLES) b.value(e + "On", Boolean.class, MutableValue.of(() -> s.exportToggle(e), v -> { if (v != null) s.setExportToggle(e, v); }));
        b.value("pointId",String.class,MutableValue.of(() -> s.pointId,v -> s.pointId=Objects.toString(v,"")))
         .value("routeId",String.class,MutableValue.of(() -> s.routeId,v -> { s.routeId=Objects.toString(v,""); s.routePoint=-1; }))
         .value("routePointId",String.class,MutableValue.of(() -> s.routePoint < 0 ? "" : Integer.toString(s.routePoint),v -> { try { int n=Integer.parseInt(v); Route r=s.route(); s.routePoint=r!=null && n>=0 && n<r.points.size() ? n : -1; } catch(RuntimeException e) { s.routePoint=-1; } }))
         .value("pointOptions",List.class,() -> s.points().stream().map(p -> Map.of("value",p.id,"label",Objects.toString(p.name,"")+" ["+UiLabels.dimension(p.dimension)+"]")).toList())
         .value("routeOptions",List.class,() -> { MapClient c=s.client(); return c==null || !c.active() ? List.of() : c.routes().stream().map(r -> Map.of("value",r.id,"label",Objects.toString(r.name,""))).toList(); })
         .value("routePointOptions",List.class,() -> { Route r=s.route(); return r==null ? List.of() : java.util.stream.IntStream.range(0,r.points.size()).mapToObj(i -> Map.of("value",Integer.toString(i),"label",(i+1)+" · "+Objects.toString(r.points.get(i).name,""))).toList(); });
        b.action("measureAdd", a -> { Waypoint p = s.point(); if (p != null && s.allowed("navigation.measurement") && s.planar()) s.measurement.add(p); })
         .action("measureCursor", a -> { if (!s.allowed("navigation.measurement") || !s.planar()) return; if (view.cursorX==null || view.cursorZ==null || view.cursorDimension==null) { s.message("cursor_unavailable"); return; } Waypoint p=new Waypoint(); p.x=view.cursorX; p.y=view.cursorY; p.z=view.cursorZ; p.dimension=view.cursorDimension; s.measurement.add(p); })
         .action("measureClear", a -> s.measurement.clear())
         .action("route", a -> { MapClient c = s.client(); if (c == null || !c.active() || !s.allowed("navigation.routes") || !s.planar() || s.name.isBlank()) return; Route r = new Route(); r.name = s.name.trim(); c.routes().add(r); s.routeId = r.id; s.routePoint = -1; c.markRoutesChanged(); s.save(); })
         .action("routeAdd", a -> { Route r = s.route(); Waypoint p = s.point(); if (r != null && p != null && s.allowed("navigation.routes") && s.planar()) { r.points.add(p); s.routePoint = r.points.size()-1; s.client().markRoutesChanged(); s.save(); } })
         .action("up", a -> { Route r = s.route(); if (r != null && s.allowed("navigation.routes") && s.routePoint > 0 && s.routePoint < r.points.size() && s.planar()) { Waypoint before = r.points.get(s.routePoint-1), selected = r.points.get(s.routePoint); int current = r.current; r.move(s.routePoint, s.routePoint-1); s.routePoint--; if (before != selected || current != r.current) s.client().markRoutesChanged(); s.save(); } })
         .action("down", a -> { Route r = s.route(); if (r != null && s.allowed("navigation.routes") && s.routePoint >= 0 && s.routePoint+1 < r.points.size() && s.planar()) { Waypoint before = r.points.get(s.routePoint+1), selected = r.points.get(s.routePoint); int current = r.current; r.move(s.routePoint, s.routePoint+1); s.routePoint++; if (before != selected || current != r.current) s.client().markRoutesChanged(); s.save(); } })
         .action("skip", a -> { Route r = s.route(); if (r != null && s.allowed("navigation.routes") && s.planar()) { int current = r.current; r.skip(); if (current != r.current) s.client().markRoutesChanged(); s.routePoint = Math.min(r.current, Math.max(0,r.points.size()-1)); if (!s.client().navigateRoute(r) && r.target() != null && s.client().enabled("navigation.enabled")) s.message("portal_route_missing"); s.save(); } })
         .action("navigate", a -> { Route r = s.route(); if (r != null && r.target() != null && s.allowed("navigation.routes") && s.planar() && s.client().enabled("navigation.enabled") && !s.client().navigateRoute(r)) s.message("portal_route_missing"); })
         .action("track", a -> { s.confirmTrackClear = false; if (s.client() != null && s.client().active()) { s.toggle("navigation.track"); s.client().track().disconnect(); } })
         .action("trackClear", a -> { if (s.client() != null && s.client().active()) { if (!s.confirmTrackClear) { s.confirmTrackClear = true; s.status = t("track_clear_confirm").getString(); return; } s.confirmTrackClear = false; Track track = s.client().track(); boolean changed = !track.segments.isEmpty(); track.clear(); if (changed) s.client().markTrackChanged(); s.save(); s.message("saved"); } })
         .action("trackSave", a -> { s.confirmTrackClear = false; MapClient c = s.client(); if (c == null || !c.active()) return; try { Path path = TrackSnapshots.save(c.root(), c.instanceId(), c.track()); s.refreshSnapshots(); s.status = t("saved").getString() + ": " + path; } catch (Exception e) { c.report("yangworldmap.ui.exploration.save_failed", e); s.message("save_failed"); } })
         .action("trackNext", a -> { s.confirmTrackClear = false; s.ensureSnapshots(); if (!s.snapshots.isEmpty()) s.snapshotIndex = (s.snapshotIndex + 1) % s.snapshots.size(); })
         .action("trackRestore", a -> {
             s.confirmTrackClear = false;
             MapClient c = s.client();
             Path path = s.snapshot();
             if (c == null || !c.active() || path == null) return;
             try {
                 Track saved = TrackSnapshots.read(path);
                 Track current = c.track();
                 boolean changed = !Objects.equals(current.segments, saved.segments)
                         || current.maxPoints != saved.maxPoints
                         || current.enabled != saved.enabled;
                 current.segments = saved.segments;
                 current.maxPoints = saved.maxPoints;
                 current.enabled = saved.enabled;
                 current.disconnect();
                 if (changed) c.markTrackChanged();
                 s.save();
                 s.message("track_restored");
             } catch (Exception e) {
                 c.report("yangworldmap.ui.exploration.snapshot_failed", e);
                 s.message("snapshot_failed");
             }
         })
         .action("portalFirst", a -> { Waypoint p = s.point(); if (p != null) { s.portal = p.id; s.status = Component.translatable("yangworldmap.ui.exploration.portal_first_label", p.name).getString(); } })
         .action("portalLink", a -> {
             MapClient c = s.client();
             Waypoint p = s.point();
             if (c == null || c.readOnly() || p == null || s.portal == null) return;
             Waypoint first = c.waypoints().stream()
                     .filter(w -> w.id.equals(s.portal) && w.deletedAt == 0)
                     .findFirst().orElse(null);
             if (first == null || first == p || Objects.equals(first.dimension, p.dimension)
                     || first.linkedPortalId != null || p.linkedPortalId != null) {
                 s.message("portal_invalid");
                 return;
             }
             first.linkedPortalId = p.id;
             p.linkedPortalId = first.id;
             first.type = "portal";
             p.type = "portal";
             c.markWaypointsChanged();
             if (c.saveAllWaypoints()) {
                 s.portal = null;
                 s.message("saved");
             } else {
                 s.message("save_failed");
             }
         })
         .action("portalNavigate", a -> { MapClient c = s.client(); Waypoint p = s.point(); if (c != null && p != null && !c.navigateViaPortal(p)) s.message("portal_route_missing"); })
         .action("teleport", a -> { MapClient c = s.client(); Waypoint p = s.point(); if (c != null && p != null && c.canTeleport(p) && c.teleportTo(p)) c.notify("yangworldmap.ui.exploration.teleported", p.name, "success"); })
         .action("exportExplored", a -> {
             MapClient c = s.client();
             if (c == null || !c.active() || !s.planar() || (view.dimension != null && !view.dimension.equals(c.dimension()))) return;
             s.message("export_scanning_bounds");
             String instId = c.instanceId();
             String dim = c.dimension();
             int targetLayer = c.caveMode() ? c.layer() : -1;
             c.terrain().recordedHorizontalBoundsAsync(dim, targetLayer).whenComplete((bounds, err) -> net.minecraft.client.Minecraft.getInstance().execute(() -> {
                 MapClient current = s.client();
                 if (current == null || !current.active() || !Objects.equals(instId, current.instanceId())
                         || !Objects.equals(dim, current.dimension()) || targetLayer != (current.caveMode() ? current.layer() : -1)) {
                     return;
                 }
                 if (err != null || bounds == null) { s.message("no_explored_bounds"); return; }
                 s.minX = Integer.toString(bounds[0]); s.minZ = Integer.toString(bounds[1]);
                 s.maxX = Integer.toString(bounds[2]); s.maxZ = Integer.toString(bounds[3]);
                 long w = (long) bounds[2] - bounds[0] + 1, h = (long) bounds[3] - bounds[1] + 1;
                 long maxDim = Math.max(w, h);
                 int chosen = 1;
                 for (int candidate : new int[]{1, 2, 4, 8}) {
                     chosen = candidate;
                     long ow = (w + candidate - 1) / candidate, oh = (h + candidate - 1) / candidate;
                     if (ow * oh * 4L <= (48L << 20) && maxDim / candidate <= 8192) break;
                 }
                 s.exportScale = Integer.toString(chosen);
                 s.message("explored_bounds_filled");
             }));
         })
         .action("export", a -> {
             MapClient c = s.client();
             if (c == null || !c.active() || !s.planar() || !c.enabled("export.enabled")
                     || (view.dimension != null && !view.dimension.equals(c.dimension()))
                     || c.terrain().exportProgress().running()
                     || (s.export != null && !s.export.isDone())) {
                 return;
             }
             int[] v;
             int sc;
             try {
                 v = s.bounds();
                 sc = s.parsedScale();
                 long w = ((long) v[2] - v[0] + 1 + sc - 1) / sc;
                 long h = ((long) v[3] - v[1] + 1 + sc - 1) / sc;
                 if (w > TerrainEngine.MAX_EXPORT_PIXELS || h > TerrainEngine.MAX_EXPORT_PIXELS
                         || w * h > TerrainEngine.MAX_EXPORT_PIXELS) {
                     throw new IllegalArgumentException("Export dimensions exceed limit");
                 }
             } catch (IllegalArgumentException e) {
                 s.message("invalid_bounds");
                 return;
             }
             try {
                 Path dir = c.root().resolve("exports");
                 Files.createDirectories(dir);
                 Path out = dir.resolve("region-" + UUID.randomUUID() + ".png");
                 s.export = c.terrain().exportRegion(out, c.caveMode() ? c.layer() : -1,
                         v[0], v[1], v[2], v[3], s.buildExportOptions(c));
                 s.message("exporting");
                 CompletableFuture<Path> task = s.export;
                 task.whenComplete((path, error) -> net.minecraft.client.Minecraft.getInstance().execute(() -> {
                     if (s.export != task) return;
                     if (error == null) s.status = t("saved").getString() + ": " + path;
                     else s.message(task.isCancelled() ? "cancelled" : "export_failed");
                 }));
             } catch (IOException | RuntimeException e) {
                 c.report("yangworldmap.ui.exploration.export_failed", e);
                 s.message("export_failed");
             }
         })
         .action("cancel", a -> { if (s.export != null) s.export.cancel(false); })
         .action("chunk", a -> view.chunkGrid = !view.chunkGrid).action("region", a -> view.regionGrid = !view.regionGrid)
         .action("waypoints", a -> view.showWaypoints = !view.showWaypoints).action("radar", a -> view.showRadar = !view.showRadar)
         .action("routes", a -> { view.showRoutes = !view.showRoutes; if (view.showRoutes && s.client() != null && s.client().active() && !s.client().enabled("navigation.routes")) s.toggle("navigation.routes"); }).action("trackLayer", a -> view.showTrack = !view.showTrack)
         .action("height", a -> s.toggle("layers.height")).action("biome", a -> s.toggle("layers.biome")).action("light", a -> s.toggle("layers.light"));
        return b.build();
    }
}
