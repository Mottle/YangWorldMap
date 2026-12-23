package moe.liar.yangworldmap.client;

import moe.liar.yangworldmap.YangWorldMap;
import moe.liar.yangworldmap.core.Route;
import moe.liar.yangworldmap.core.Track;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.core.WaypointManager;
import moe.liar.yangworldmap.storage.WorldDataStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

/** Manages per-instance journey versioning, thread-safe snapshots, and background/sync disk persistence. */
final class JourneyPersistence {
    enum Part { WAYPOINTS, GROUPS, ROUTES, TRACK }
    private static final List<Part> ALL = List.of(Part.values());
    private static final List<Part> WAYPOINTS = List.of(Part.WAYPOINTS);
    private static final List<Part> WITH_GROUPS = List.of(Part.WAYPOINTS, Part.GROUPS);

    static final class Journey {
        final List<Waypoint> points;
        final List<WaypointManager.Group> groups;
        final List<Route> routes;
        final Track track;
        final List<Waypoint> waypointView;
        final List<WaypointManager.Group> groupView;
        final List<Route> routeView;
        private final EnumMap<Part, Long> pending = new EnumMap<>(Part.class);
        private long revision;

        Journey(List<Waypoint> points, List<WaypointManager.Group> groups, List<Route> routes, Track track) {
            this.points = points;
            this.groups = groups;
            this.routes = routes;
            this.track = track;
            waypointView = Collections.unmodifiableList(points);
            groupView = Collections.unmodifiableList(groups);
            routeView = Collections.unmodifiableList(routes);
        }

        static Journey empty() {
            return new Journey(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new Track());
        }

        boolean dirty() { return !pending.isEmpty(); }
    }

    private final WorldDataStore data;
    private final Map<String, Journey> retained = new LinkedHashMap<>();
    private final ExecutorService journeyIo = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "yangworldmap-journey-io");
        t.setDaemon(true);
        return t;
    });
    private Future<?> activeWrite;
    private final ConcurrentLinkedQueue<Runnable> completedCallbacks = new ConcurrentLinkedQueue<>();
    private Journey active = Journey.empty();

    JourneyPersistence(WorldDataStore data) { this.data = data; }
    Journey active() { return active; }

    Journey load(String id, Consumer<String> restored) throws IOException {
        // A retained edit must never bypass an unreadable or newer file on disk.
        Journey loaded = new Journey(
                loadPart(id, "waypoints", data::loadWaypoints, restored),
                loadPart(id, "groups", data::loadGroups, restored),
                loadPart(id, "routes", data::loadRoutes, restored),
                loadPart(id, "track", data::loadTrack, restored));
        return retained.getOrDefault(id, loaded);
    }

    @FunctionalInterface private interface Reader<T> { T load(String id) throws IOException; }

    private <T> T loadPart(String id, String kind, Reader<T> reader, Consumer<String> restored) throws IOException {
        try {
            return reader.load(id);
        } catch (WorldDataStore.CorruptDataException corrupt) {
            try {
                data.recoverCorruptData(id, kind);
                T result = reader.load(id);
                restored.accept(kind);
                return result;
            } catch (IOException recovery) {
                corrupt.addSuppressed(recovery);
                throw corrupt;
            }
        }
    }

    void activate(String id, Journey journey) {
        active = journey;
        retained.put(id, journey);
    }

    void deactivate(String id) {
        if (id != null && !active.dirty()) retained.remove(id, active);
        active = Journey.empty();
    }

    void forget(String id) { retained.remove(id); }
    void markChanged(Part part) { active.pending.put(part, ++active.revision); }
    boolean pending(Part part) { return active.pending.containsKey(part); }

    void drainCallbacks() {
        Runnable callback;
        while ((callback = completedCallbacks.poll()) != null) callback.run();
    }

    /** Never let a synchronous write overtake an interrupted, still-running background write. */
    private boolean awaitWrite() {
        if (activeWrite != null) {
            try {
                activeWrite.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException ex) {
                YangWorldMap.LOGGER.warn("Background journey save failed, retrying pending changes", ex.getCause());
            }
            activeWrite = null;
        }
        drainCallbacks();
        return true;
    }

    @FunctionalInterface private interface Write { void run() throws IOException; }
    private record PendingWrite(Part part, long revision, Write write) {}

    /** Capture only dirty parts. Workers see detached values and never read the live journey. */
    private List<PendingWrite> prepare(String id, Journey journey, List<Part> parts, boolean background) {
        List<PendingWrite> writes = new ArrayList<>(parts.size());
        for (Part part : parts) {
            Long revision = journey.pending.get(part);
            if (revision == null) continue;
            Write write = switch (part) {
                case WAYPOINTS -> {
                    var points = persistentWaypoints(journey.points);
                    yield () -> data.saveWaypoints(id, points);
                }
                case GROUPS -> {
                    var groups = background ? snapshotGroups(journey.groups) : journey.groups;
                    yield () -> data.saveGroups(id, groups);
                }
                case ROUTES -> {
                    var routes = background ? snapshotRoutes(journey.routes) : journey.routes;
                    yield () -> data.saveRoutes(id, routes);
                }
                case TRACK -> {
                    var track = background ? snapshotTrack(journey.track) : journey.track;
                    yield () -> data.saveTrack(id, track);
                }
            };
            writes.add(new PendingWrite(part, revision, write));
        }
        return writes;
    }

    private boolean write(String id, List<PendingWrite> writes, Consumer<PendingWrite> saved) {
        try {
            data.verifyInstance(id);
        } catch (IOException ex) {
            YangWorldMap.LOGGER.warn("Map edits retained for retry: {}", id, ex);
            return false;
        }
        boolean complete = true;
        for (PendingWrite item : writes) {
            try {
                item.write.run();
                saved.accept(item);
            } catch (IOException ex) {
                complete = false;
                YangWorldMap.LOGGER.warn("Map {} retained for retry: {}", item.part, id, ex);
            }
        }
        return complete;
    }

    private void acknowledge(String id, Journey journey, PendingWrite item) {
        // A newer edit may have happened while the worker wrote the older snapshot.
        journey.pending.remove(item.part, item.revision);
        if (journey != active && !journey.dirty()) retained.remove(id, journey);
    }

    boolean saveWaypoints(String id, boolean includeGroups) {
        if (!awaitWrite() || retained.get(id) != active) return false;
        return write(id, prepare(id, active, includeGroups ? WITH_GROUPS : WAYPOINTS, false),
                item -> acknowledge(id, active, item));
    }

    void persistAsync(boolean activeHasDataError) {
        if (activeWrite != null && !activeWrite.isDone()) return;
        if (!awaitWrite()) return;
        List<Runnable> tasks = new ArrayList<>();
        retained.forEach((id, journey) -> {
            if (!journey.dirty() || (journey == active && activeHasDataError)) return;
            var writes = prepare(id, journey, ALL, true);
            tasks.add(() -> write(id, writes, item -> completedCallbacks.add(() -> acknowledge(id, journey, item))));
        });
        if (!tasks.isEmpty()) activeWrite = journeyIo.submit(() -> tasks.forEach(Runnable::run));
    }

    boolean persistInstance(String id, boolean activeHasDataError) {
        if (!awaitWrite()) return false;
        Journey journey = retained.get(id);
        if (journey == null || !journey.dirty()) return true;
        if (journey == active && activeHasDataError) return false;
        return write(id, prepare(id, journey, ALL, false), item -> acknowledge(id, journey, item));
    }

    boolean persistAll(boolean activeHasDataError) {
        if (!awaitWrite()) return false;
        boolean complete = true;
        for (String id : List.copyOf(retained.keySet())) complete &= persistInstance(id, activeHasDataError);
        return complete;
    }

    void shutdown(boolean activeHasDataError) {
        if (!persistAll(activeHasDataError)) YangWorldMap.LOGGER.warn("Some map edits were still pending at shutdown");
        journeyIo.shutdown();
    }

    static List<Waypoint> persistentWaypoints(List<Waypoint> src) {
        List<Waypoint> copy = new ArrayList<>(src.size());
        for (Waypoint w : src) {
            if (w == null) { copy.add(null); continue; }
            if ("temporary".equals(w.type)) continue;
            copy.add(w.copy());
        }
        return copy;
    }

    private static List<Waypoint> snapshotWaypoints(List<Waypoint> src) {
        List<Waypoint> copy = new ArrayList<>(src.size());
        for (Waypoint w : src) copy.add(w == null ? null : w.copy());
        return copy;
    }

    private static List<WaypointManager.Group> snapshotGroups(List<WaypointManager.Group> src) {
        List<WaypointManager.Group> copy = new ArrayList<>(src.size());
        for (WaypointManager.Group g : src) {
            if (g == null) { copy.add(null); continue; }
            WaypointManager.Group ng = new WaypointManager.Group(g.name);
            ng.enabled = g.enabled;
            copy.add(ng);
        }
        return copy;
    }

    private static List<Route> snapshotRoutes(List<Route> src) {
        List<Route> copy = new ArrayList<>(src.size());
        for (Route r : src) {
            if (r == null) { copy.add(null); continue; }
            Route nr = new Route();
            nr.id = r.id;
            nr.name = r.name;
            nr.current = r.current;
            nr.points = snapshotWaypoints(r.points);
            copy.add(nr);
        }
        return copy;
    }

    private static Track snapshotTrack(Track src) {
        Track copy = new Track();
        copy.enabled = src.enabled;
        copy.maxPoints = src.maxPoints;
        List<List<Track.Point>> segs = new ArrayList<>(src.segments.size());
        for (List<Track.Point> seg : src.segments) segs.add(new ArrayList<>(seg));
        copy.segments = segs;
        return copy;
    }
}
