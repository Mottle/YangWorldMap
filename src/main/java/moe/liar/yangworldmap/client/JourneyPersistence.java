package moe.liar.yangworldmap.client;

import moe.liar.yangworldmap.YangWorldMap;
import moe.liar.yangworldmap.core.Route;
import moe.liar.yangworldmap.core.Track;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.core.WaypointManager;
import moe.liar.yangworldmap.storage.WorldDataStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

/** Manages per-instance journey versioning, thread-safe snapshots, and background/sync disk persistence. */
final class JourneyPersistence {
    static final class Journey {
        final List<Waypoint> points;
        final List<WaypointManager.Group> groups;
        final List<Route> routes;
        final Track track;
        final long[] versions = new long[4];
        final long[] saved = new long[4];
        final boolean[] failed = new boolean[4];

        Journey(List<Waypoint> points, List<WaypointManager.Group> groups, List<Route> routes, Track track) {
            this.points = points;
            this.groups = groups;
            this.routes = routes;
            this.track = track;
        }

        boolean dirty() {
            for (int n = 0; n < saved.length; n++) if (failed[n] || saved[n] != versions[n]) return true;
            return false;
        }
    }

    private final WorldDataStore data;
    private final Map<String, Journey> unsavedJourneys = new LinkedHashMap<>();
    private final ExecutorService journeyIo = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "yangworldmap-journey-io");
        t.setDaemon(true);
        return t;
    });
    private volatile Future<?> activeJourneyWrite;
    private final ConcurrentLinkedQueue<Runnable> completedCallbacks = new ConcurrentLinkedQueue<>();
    private Journey activeJourney;

    JourneyPersistence(WorldDataStore data) {
        this.data = data;
    }

    Journey active() { return activeJourney; }

    Journey retained(String id) { return unsavedJourneys.get(id); }

    void activate(String id, Journey journey) {
        activeJourney = journey;
        unsavedJourneys.put(id, journey);
    }

    void deactivate(String id) {
        if (id != null && activeJourney != null && !activeJourney.dirty()) {
            unsavedJourneys.remove(id, activeJourney);
        }
        activeJourney = null;
    }

    void forget(String id) { unsavedJourneys.remove(id); }

    void markChanged(int part) {
        if (activeJourney != null) activeJourney.versions[part]++;
    }

    boolean hasFailed(int part) {
        return activeJourney != null && activeJourney.failed[part];
    }

    void drainCallbacks() {
        Runnable cb;
        while ((cb = completedCallbacks.poll()) != null) cb.run();
    }

    private void awaitWrite() {
        Future<?> pending = activeJourneyWrite;
        if (pending != null && !pending.isDone()) {
            try { pending.get(); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            catch (Exception ex) { YangWorldMap.LOGGER.warn("Background journey save failed", ex); }
        }
        drainCallbacks();
    }

    private void savePartData(String id, int part, List<Waypoint> wp, List<WaypointManager.Group> grp,
                              List<Route> rte, Track trk) throws IOException {
        switch (part) {
            case 0 -> data.saveWaypoints(id, persistentWaypoints(wp));
            case 1 -> data.saveGroups(id, grp);
            case 2 -> data.saveRoutes(id, rte);
            case 3 -> data.saveTrack(id, trk);
            default -> throw new IllegalArgumentException("Unknown journey part: " + part);
        }
    }

    private boolean savePart(String id, Journey journey, int part) {
        long version = journey.versions[part];
        if (!journey.failed[part] && journey.saved[part] == version) return true;
        try {
            savePartData(id, part, journey.points, journey.groups, journey.routes, journey.track);
            journey.saved[part] = version;
            journey.failed[part] = false;
            return true;
        } catch (IOException | RuntimeException ex) {
            journey.failed[part] = true;
            YangWorldMap.LOGGER.warn("Map edits retained for retry: {}", id, ex);
            return false;
        }
    }

    private boolean saveParts(String id, Journey journey, int count) {
        awaitWrite();
        try {
            data.verifyInstance(id);
        } catch (IOException | RuntimeException ex) {
            YangWorldMap.LOGGER.warn("Map edits retained for retry: {}", id, ex);
            return false;
        }
        boolean saved = true;
        for (int part = 0; part < count; part++) saved &= savePart(id, journey, part);
        return saved;
    }

    boolean saveActiveParts(String id, int count) {
        return saveParts(id, activeJourney, count);
    }

    void persistAsync(boolean activeHasDataError) {
        drainCallbacks();
        Future<?> pending = activeJourneyWrite;
        if (pending != null && !pending.isDone()) return;
        List<Runnable> tasks = new ArrayList<>();
        for (var entry : new ArrayList<>(unsavedJourneys.entrySet())) {
            String id = entry.getKey();
            Journey journey = entry.getValue();
            if (!journey.dirty() || (journey == activeJourney && activeHasDataError)) continue;
            long[] snapVersions = journey.versions.clone();
            boolean[] snapFailed = journey.failed.clone();
            long[] snapSaved = journey.saved.clone();
            // Deep-copy dirty payloads on the client thread so background serialization is race-free.
            List<Waypoint> wpSnap = (snapFailed[0] || snapSaved[0] != snapVersions[0]) ? snapshotWaypoints(journey.points) : null;
            List<WaypointManager.Group> grpSnap = (snapFailed[1] || snapSaved[1] != snapVersions[1]) ? snapshotGroups(journey.groups) : null;
            List<Route> rteSnap = (snapFailed[2] || snapSaved[2] != snapVersions[2]) ? snapshotRoutes(journey.routes) : null;
            Track trackSnap = (snapFailed[3] || snapSaved[3] != snapVersions[3]) ? snapshotTrack(journey.track) : null;
            if (wpSnap == null && grpSnap == null && rteSnap == null && trackSnap == null) continue;
            tasks.add(() -> {
                try {
                    data.verifyInstance(id);
                } catch (IOException | RuntimeException ex) {
                    YangWorldMap.LOGGER.warn("Async map edits retained for retry: {}", id, ex);
                    return;
                }
                boolean[] ok = new boolean[4];
                boolean[] attempted = {wpSnap != null, grpSnap != null, rteSnap != null, trackSnap != null};
                for (int part = 0; part < 4; part++) {
                    if (!attempted[part]) continue;
                    try { savePartData(id, part, wpSnap, grpSnap, rteSnap, trackSnap); ok[part] = true; }
                    catch (IOException | RuntimeException ex) { YangWorldMap.LOGGER.warn("Async journey save part {} failed: {}", part, id, ex); }
                }
                completedCallbacks.add(() -> {
                    for (int part = 0; part < 4; part++) {
                        if (!attempted[part]) continue;
                        if (ok[part]) {
                            if (journey.saved[part] < snapVersions[part]) journey.saved[part] = snapVersions[part];
                            if (journey.versions[part] == snapVersions[part]) journey.failed[part] = false;
                        } else {
                            journey.failed[part] = true;
                        }
                    }
                    if (!journey.dirty() && journey != activeJourney) unsavedJourneys.remove(id, journey);
                });
            });
        }
        if (tasks.isEmpty()) return;
        try {
            activeJourneyWrite = journeyIo.submit(() -> { for (Runnable task : tasks) task.run(); });
        } catch (RejectedExecutionException ignored) { }
    }

    boolean persistInstance(String id, boolean activeHasDataError) {
        Journey journey = unsavedJourneys.get(id);
        if (journey == null) return true;
        return persistJourney(id, journey, activeHasDataError);
    }

    private boolean persistJourney(String id, Journey journey, boolean activeHasDataError) {
        awaitWrite();
        if (journey.dirty()) {
            if (journey == activeJourney && activeHasDataError) return false;
            if (!saveParts(id, journey, journey.saved.length)) return false;
        }
        if (journey != activeJourney) unsavedJourneys.remove(id, journey);
        return true;
    }

    void persistAll(boolean activeHasDataError) {
        awaitWrite();
        for (var entry : new ArrayList<>(unsavedJourneys.entrySet())) {
            persistJourney(entry.getKey(), entry.getValue(), activeHasDataError);
        }
    }

    void shutdown(boolean activeHasDataError) {
        persistAll(activeHasDataError);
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
