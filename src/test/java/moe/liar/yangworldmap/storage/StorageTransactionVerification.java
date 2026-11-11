package moe.liar.yangworldmap.storage;

import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.core.MapInstance;
import moe.liar.yangworldmap.core.WorldProfile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/** Regression checks for commit boundaries and recovery after filesystem failures. */
final class StorageTransactionVerification {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    static void run(Path root) throws Exception {
        Path sourceRoot = root.resolve("source");
        WorldDataStore source = new WorldDataStore(sourceRoot);
        WorldProfile exported = source.createProfile("exported", null);
        MapInstance instance = source.createInstance(exported, "instance");
        source.saveWaypoints(instance.id, List.of(new moe.liar.yangworldmap.core.Waypoint()));
        source.saveProfiles();
        Path archive = root.resolve("import.zip");
        source.exportProfile(exported, archive);

        Path importRoot = root.resolve("import");
        WorldDataStore importing = new WorldDataStore(importRoot, (operation, path) -> {
            if (operation.equals("stamp")) throw new IOException("injected stamp failure");
        });
        importing.importArchive(archive);
        check(importing.profiles().size() == 1 && new WorldDataStore(importRoot).profiles().size() == 1, "import remains committed after stamp failure");
        check(importing.loadWaypoints(instance.id).size() == 1, "import retains installed instance files");
        Path waypointFile = importRoot.resolve("instances").resolve(instance.id).resolve("waypoints.json");
        importing.saveWaypoints(instance.id, importing.loadWaypoints(instance.id));
        Files.writeString(waypointFile, "invalid");
        try { importing.verifyInstance(instance.id); throw new AssertionError("failed stamp must invalidate cache"); }
        catch (IOException expected) { }

        Path mergeRoot = root.resolve("merge");
        WorldDataStore merging = new WorldDataStore(mergeRoot, (operation, path) -> {
            if (operation.equals("stamp")) throw new IOException("injected stamp failure");
        });
        WorldProfile target = merging.createProfile("target", null);
        WorldProfile other = merging.createProfile("other", "binding");
        merging.saveProfiles();
        merging.merge(target, other, root.resolve("merge.zip"));
        check(merging.profiles().size() == 1 && target.bindings.contains("binding"), "merge stays committed in memory");
        check(new WorldDataStore(mergeRoot).profiles().size() == 1, "merge stays committed on disk");

        Path deleteRoot = root.resolve("delete");
        WorldDataStore deleting = new WorldDataStore(deleteRoot, (operation, path) -> {
            if (operation.equals("stamp") || operation.equals("delete-cleanup")) throw new IOException("injected " + operation);
        });
        WorldProfile doomed = deleting.createProfile("delete", null);
        MapInstance deletedInstance = deleting.createInstance(doomed, "instance");
        deleting.saveWaypoints(deletedInstance.id, List.of(new moe.liar.yangworldmap.core.Waypoint()));
        deleting.saveProfiles();
        deleting.deleteProfile(doomed, root.resolve("delete.zip"));
        check(deleting.profiles().isEmpty() && new WorldDataStore(deleteRoot).profiles().isEmpty(), "delete stays committed after stamp and cleanup failures");
        check(!Files.exists(deleteRoot.resolve("instances").resolve(deletedInstance.id)), "deleted data stays staged");

        Path rollbackRoot = root.resolve("rollback");
        boolean[] inject = {false};
        WorldDataStore rollback = new WorldDataStore(rollbackRoot, (operation, path) -> {
            if (inject[0] && operation.equals("write") && path.getFileName().toString().equals("profiles.json")) throw new IOException("primary failure");
            if (inject[0] && operation.equals("delete-restore") && path.getFileName().toString().equals("first")) throw new IOException("restore failure");
        });
        WorldProfile profile = rollback.createProfile("rollback", null);
        MapInstance first = rollback.createInstance(profile, "first"); first.id = "first";
        MapInstance second = rollback.createInstance(profile, "second"); second.id = "second";
        rollback.saveWaypoints(first.id, List.of(new moe.liar.yangworldmap.core.Waypoint()));
        rollback.saveWaypoints(second.id, List.of(new moe.liar.yangworldmap.core.Waypoint()));
        rollback.saveProfiles();
        inject[0] = true;
        try { rollback.deleteProfile(profile, root.resolve("rollback.zip")); throw new AssertionError("delete should fail"); }
        catch (IOException expected) {
            check(expected.getMessage().equals("primary failure"), "preserve primary delete failure");
            check(expected.getSuppressed().length == 1 && expected.getSuppressed()[0].getMessage().equals("restore failure"), "attach restore failure");
        }
        check(rollback.profiles().contains(profile) && new WorldDataStore(rollbackRoot).profiles().size() == 1, "restore profile metadata");
        check(Files.exists(rollbackRoot.resolve("instances/second/waypoints.json")), "continue restoring after failure");

        Path settingsRoot = root.resolve("settings");
        MapSettings settings = new MapSettings(settingsRoot);
        settings.save();
        Path settingsFile = settingsRoot.resolve("settings.json"), backup = settingsRoot.resolve("settings.json.bak");
        byte[] previous = Files.readAllBytes(settingsFile);
        settings.save();
        check(Arrays.equals(previous, Files.readAllBytes(backup)), "settings backup contains previous complete file");
        Files.delete(backup);
        Files.createDirectory(backup);
        Files.writeString(backup.resolve("keep"), "old backup");
        try { settings.save(); throw new AssertionError("backup replacement should fail"); }
        catch (UncheckedIOException expected) { }
        check(Arrays.equals(previous, Files.readAllBytes(settingsFile)), "failed backup replacement leaves settings intact");
        check(Files.readString(backup.resolve("keep")).equals("old backup"), "failed backup replacement preserves existing backup");
    }
}
