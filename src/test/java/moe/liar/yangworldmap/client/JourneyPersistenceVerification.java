package moe.liar.yangworldmap.client;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipFile;
import moe.liar.yangworldmap.client.JourneyPersistence.Journey;
import moe.liar.yangworldmap.client.JourneyPersistence.Part;
import moe.liar.yangworldmap.core.AtomicFiles;
import moe.liar.yangworldmap.core.Track;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.storage.WorldDataStore;
import moe.liar.yangworldmap.terrain.TerrainEngine;

/** Exercises the same load and archive barriers as the client, without starting a game. */
public final class JourneyPersistenceVerification {
    private static final class Store extends WorldDataStore {
        boolean denyRead, denyWrite;
        Store(Path root) { super(root); }
        @Override public synchronized List<Waypoint> loadWaypoints(String id) throws IOException {
            if (denyRead) throw new AccessDeniedException(id);
            return super.loadWaypoints(id);
        }
        @Override public synchronized void saveTrack(String id, Track track) throws IOException {
            if (denyWrite) throw new AccessDeniedException(id);
            super.saveTrack(id, track);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void run() throws Exception {
        Path root = Files.createTempDirectory("ywm-journey-");
        Store store = new Store(root);
        JourneyPersistence saves = new JourneyPersistence(store);
        try {
            var profile = store.createProfile("Fixture", "test:fixture");
            String id = store.createInstance(profile, "First").id;
            String other = store.createInstance(profile, "Second").id;
            store.saveProfiles();
            Waypoint point = new Waypoint();
            point.name = "older";
            store.saveWaypoints(id, List.of(point));
            point.name = "latest";
            store.saveWaypoints(id, List.of(point));
            byte[] original = store.readRaw(id, "waypoints");
            store.denyRead = true;
            try {
                saves.load(id, kind -> { throw new AssertionError("unexpected recovery of " + kind); });
                throw new AssertionError("expected denied read");
            } catch (AccessDeniedException expected) {
                check(Arrays.equals(original, store.readRaw(id, "waypoints")), "read failure replaced a valid file");
            }
            store.denyRead = false;
            var loaded = saves.load(id, kind -> { throw new AssertionError(kind); });
            saves.activate(id, loaded);
            check(loaded.waypointView.getFirst().name.equals("latest"), "latest edit missing");
            try {
                loaded.waypointView.clear();
                throw new AssertionError("mutable public view");
            } catch (UnsupportedOperationException expected) { /* structural read-only view */ }

            Waypoint temporary = new Waypoint();
            temporary.type = "temporary";
            loaded.points.add(temporary);
            saves.markChanged(Part.WAYPOINTS);
            check(saves.saveWaypoints(id, false) && loaded.points.size() == 2 && store.loadWaypoints(id).size() == 1
                    && store.loadWaypoints(id).getFirst().id.equals(point.id), "Temporary waypoint leaked to disk");
            store.saveTrack(id, loaded.track);
            loaded.track.add(new Track.Point("test:world", 1, 2, 3, 4));
            saves.markChanged(Part.TRACK);
            saves.persistAsync(false);
            loaded.track.add(new Track.Point("test:world", 9, 2, 3, 5));
            saves.markChanged(Part.TRACK);
            saves.deactivate(id);
            saves.activate(other, Journey.empty());
            var archives = new ProfileArchives(store, saves, () -> false, () -> new TerrainEngine.SaveResult(true, 0, ""));
            Path archive = root.resolve("complete.zip");
            archives.export(profile, archive);
            try (ZipFile zip = new ZipFile(archive.toFile())) {
                var entry = zip.getEntry("instances/" + id + "/track.json");
                check(entry != null && Arrays.equals(zip.getInputStream(entry).readAllBytes(), store.readRaw(id, "track")),
                        "archive contains a stale track");
            }
            check(store.loadTrack(id).segments.getFirst().size() == 2, "older async snapshot acknowledged a newer edit");
            saves.active().track.add(new Track.Point("test:world", 4, 5, 6, 7));
            saves.markChanged(Part.TRACK);
            store.denyWrite = true;
            Path failed = root.resolve("failed.zip");
            try {
                archives.export(profile, failed);
                throw new AssertionError("export reported success despite an unsaved track");
            } catch (IOException expected) {
                check(!Files.exists(failed) && saves.pending(Part.TRACK), "failed export must retain pending edits");
            }
            store.denyWrite = false;
            check(saves.persistInstance(other, false) && !saves.pending(Part.TRACK), "retry did not clear saved revision");
            var brokenTerrain = new ProfileArchives(store, saves, () -> false, () -> new TerrainEngine.SaveResult(false, 1, "pending"));
            try {
                brokenTerrain.backupBinding(profile, "test:fixture", ignored -> failed);
                throw new AssertionError("binding backup ignored a failed terrain flush");
            } catch (IOException expected) {
                check(!Files.exists(failed), "failed terrain flush produced an archive");
            }
        } finally {
            store.denyWrite = false;
            saves.shutdown(false);
            AtomicFiles.deleteTree(root);
        }
        System.out.println("Journey recovery, asynchronous changes, archive consistency and retry passed");
    }
}
