package moe.liar.yangworldmap.storage;

import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.core.MapInstance;
import moe.liar.yangworldmap.core.WorldProfile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.ZipFile;

/** Regression checks for commit boundaries and recovery after filesystem failures. */
final class StorageTransactionVerification {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    static void run(Path root) throws Exception {
        recovery(root.resolve("recovery"));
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

        Path cacheDeleteRoot = root.resolve("delete-render-cache");
        WorldDataStore cacheDeleting = new WorldDataStore(cacheDeleteRoot);
        WorldProfile cachedProfile = cacheDeleting.createProfile("cached", null);
        MapInstance cachedInstance = cacheDeleting.createInstance(cachedProfile, "instance");
        cacheDeleting.saveWaypoints(cachedInstance.id, List.of(new moe.liar.yangworldmap.core.Waypoint()));
        cacheDeleting.saveProfiles();
        String instanceHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cachedInstance.id.getBytes(StandardCharsets.UTF_8)));
        Path cache = cacheDeleteRoot.resolve("render-tiles").resolve(instanceHash);
        Files.createDirectories(cache);
        Path marker = cache.resolve("tile");
        Files.writeString(marker, "cached tile");
        Path ordinaryExport = cache.resolve("nested/export.zip");
        cacheDeleting.exportProfile(cachedProfile, ordinaryExport);
        check(Files.isRegularFile(ordinaryExport), "ordinary export may be placed in render cache");
        Path unsafeBackup = cache.resolve("nested/delete.zip");
        try { cacheDeleting.deleteProfile(cachedProfile, unsafeBackup); throw new AssertionError("delete inside render cache should fail"); }
        catch (IOException expected) { }
        check(!Files.exists(unsafeBackup) && Files.readString(marker).equals("cached tile"), "rejected delete preserves cache and creates no backup");
        check(cacheDeleting.profiles().contains(cachedProfile) && new WorldDataStore(cacheDeleteRoot).profiles().size() == 1, "rejected delete preserves profile metadata");
        check(cacheDeleting.loadWaypoints(cachedInstance.id).size() == 1 && Files.isRegularFile(ordinaryExport), "rejected delete preserves instance data and existing export");
        Path safeBackup = root.resolve("delete-render-cache.zip");
        cacheDeleting.deleteProfile(cachedProfile, safeBackup);
        try (ZipFile zip = new ZipFile(safeBackup.toFile())) {
            check(zip.getEntry("profiles.json") != null && zip.getEntry("instances/" + cachedInstance.id + "/waypoints.json") != null, "safe delete retains complete backup");
        }
        check(!Files.exists(cache) && new WorldDataStore(cacheDeleteRoot).profiles().isEmpty(), "safe delete removes cache and profile");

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

        // Quarantined rebuild backups must not break profile export or delete.
        Path rebuildBackupRoot = root.resolve("rebuild-backup-export");
        WorldDataStore rebuildStore = new WorldDataStore(rebuildBackupRoot);
        WorldProfile rebuildProfile = rebuildStore.createProfile("rebuilt", null);
        MapInstance rebuildInstance = rebuildStore.createInstance(rebuildProfile, "rebuilt-instance");
        rebuildStore.saveProfiles();
        Path surfaceDir = moe.liar.yangworldmap.terrain.TerrainLayout.layerDir(
                moe.liar.yangworldmap.terrain.TerrainLayout.dimensionDir(rebuildBackupRoot, rebuildInstance.id, "minecraft:overworld"),
                -1, 16);
        Files.createDirectories(surfaceDir);
        Path regionFile = surfaceDir.resolve("0_0.ywm");
        Path quarantinedBackup = surfaceDir.resolve("0_0.ywm.backup-12345678-1234-1234-1234-1234567890ab");
        Files.writeString(regionFile, "region");
        Files.writeString(quarantinedBackup, "old-region");
        String ownerHash = moe.liar.yangworldmap.terrain.TerrainLayout.ownerHash(rebuildInstance.id);
        String dimHash = moe.liar.yangworldmap.terrain.TerrainLayout.ownerHash("minecraft:overworld");
        check(moe.liar.yangworldmap.terrain.TerrainLayout.isTerrainBackupEntry("terrain/" + ownerHash + "/" + dimHash + "/surface/0_0.ywm.backup-12345678-1234-1234-1234-1234567890ab"),
                "recognizes quarantined terrain backup path");
        check(!moe.liar.yangworldmap.terrain.TerrainLayout.isTerrainBackupEntry("terrain/" + ownerHash + "/" + dimHash + "/surface/evil.txt"),
                "rejects non-backup terrain entry");
        check(!moe.liar.yangworldmap.terrain.TerrainLayout.isTerrainBackupEntry("terrain/" + ownerHash + "/0_0.ywm.backup-1234"),
                "rejects malformed backup depth");
        Path rebuildExport = root.resolve("rebuild-export.zip");
        rebuildStore.exportProfile(rebuildProfile, rebuildExport);
        try (ZipFile zip = new ZipFile(rebuildExport.toFile())) {
            check(zip.getEntry("terrain/" + ownerHash + "/" + dimHash + "/surface/0_0.ywm") != null, "export includes active region file");
            check(zip.getEntry("terrain/" + ownerHash + "/" + dimHash + "/surface/0_0.ywm.backup-12345678-1234-1234-1234-1234567890ab") == null,
                    "export skips quarantined rebuild backup");
        }
        rebuildStore.deleteProfile(rebuildProfile, root.resolve("rebuild-delete.zip"));
        check(!Files.exists(moe.liar.yangworldmap.terrain.TerrainLayout.terrainOwnerDir(rebuildBackupRoot, rebuildInstance.id)),
                "deleteProfile succeeds and deletes terrain directory containing rebuild backups");
    }
    @FunctionalInterface private interface IoAction { void run() throws IOException; }
    private static <T extends Throwable> void expect(Class<T> type, IoAction action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + type.getSimpleName()); }
        catch (Throwable failure) {
            if (!type.isInstance(failure)) throw failure;
        }
    }

    private static void expectOrdinaryIo(IoAction action) throws Exception {
        try { action.run(); throw new AssertionError("Expected ordinary IOException"); }
        catch (WorldDataStore.CorruptDataException | WorldDataStore.UnsupportedVersionException wrong) { throw new AssertionError("Wrong error classification", wrong); }
        catch (IOException expected) { }
    }

    private static void recovery(Path root) throws Exception {
        String instance = "example";
        WorldDataStore store = new WorldDataStore(root);
        store.saveWaypoints(instance, List.of(new moe.liar.yangworldmap.core.Waypoint()));
        store.saveWaypoints(instance, List.of());
        Path file = root.resolve("instances/example/waypoints.json");
        Path backup = file.resolveSibling("waypoints.json.bak");
        byte[] backupBytes = Files.readAllBytes(backup);
        byte[] valid = Files.readAllBytes(file);
        for (String invalid : List.of("{", "{}", "{\"version\":1,\"data\":{}}", "{\"version\":1,\"data\":[null]}")) {
            Files.writeString(file, invalid);
            expect(WorldDataStore.CorruptDataException.class, () -> store.loadWaypoints(instance));
            store.recoverCorruptData(instance, "waypoints");
            check(Arrays.equals(backupBytes, Files.readAllBytes(file)), "recovery installs valid backup");
            check(Arrays.equals(backupBytes, Files.readAllBytes(backup)), "recovery preserves backup");
            try (var paths = Files.list(file.getParent())) {
                check(paths.filter(p -> p.getFileName().toString().startsWith("waypoints.json.corrupt-"))
                        .anyMatch(p -> { try { return Files.readString(p).equals(invalid); } catch (IOException e) { throw new UncheckedIOException(e); } }), "original corrupt bytes preserved");
            }
        }
        Files.write(file, valid);
        store.recoverCorruptData(instance, "waypoints");
        check(Arrays.equals(valid, Files.readAllBytes(file)), "valid replacement is never restored over");
        byte[] future = "{\"version\":999,\"data\":[]}".getBytes(StandardCharsets.UTF_8);
        Files.write(file, future);
        expect(WorldDataStore.UnsupportedVersionException.class, () -> store.loadWaypoints(instance));
        expect(WorldDataStore.UnsupportedVersionException.class, () -> store.recoverCorruptData(instance, "waypoints"));
        check(Arrays.equals(future, Files.readAllBytes(file)), "future version preserved");
        try (var channel = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) {
            channel.position(64L * 1024 * 1024); channel.write(java.nio.ByteBuffer.wrap(new byte[]{0}));
        }
        expectOrdinaryIo(() -> store.loadWaypoints(instance));
        expectOrdinaryIo(() -> store.recoverCorruptData(instance, "waypoints"));
        check(Files.size(file) == 64L * 1024 * 1024 + 1, "oversized file preserved");
        Files.writeString(file, "broken");
        Files.writeString(backup, "broken backup");
        expect(WorldDataStore.CorruptDataException.class, () -> store.recoverCorruptData(instance, "waypoints"));
        check(Files.readString(file).equals("broken"), "invalid backup cannot replace primary");
        Files.write(backup, backupBytes);
        WorldDataStore racing = new WorldDataStore(root, (operation, path) -> {
            if (operation.equals("recover-before-commit")) Files.write(path, valid);
        });
        expect(IOException.class, () -> racing.recoverCorruptData(instance, "waypoints"));
        check(Arrays.equals(valid, Files.readAllBytes(file)), "new valid content survives recovery race");
        Files.write(file, new byte[]{(byte) 0xc3, 0x28});
        expect(WorldDataStore.CorruptDataException.class, () -> store.loadWaypoints(instance));
        Files.writeString(file, "broken");
        WorldDataStore buggy = new WorldDataStore(root, (operation, path) -> {
            if (operation.equals("recover-before-commit")) throw new IllegalStateException("programming failure");
        });
        expect(IllegalStateException.class, () -> buggy.recoverCorruptData(instance, "waypoints"));
        check(Files.readString(file).equals("broken"), "programming error does not replace primary");
        Files.delete(file);
        expectOrdinaryIo(() -> store.recoverCorruptData(instance, "waypoints"));
        expect(IllegalArgumentException.class, () -> store.recoverCorruptData(instance, "unknown"));
        Files.createDirectory(file);
        expectOrdinaryIo(() -> store.loadWaypoints(instance));
        expectOrdinaryIo(() -> store.restoreBackup(instance, "waypoints"));
        check(Files.isDirectory(file), "I/O failure never overwrites primary");
        Files.delete(file);
        Files.write(file, valid);
        store.restoreBackup(instance, "waypoints");
        check(Arrays.equals(backupBytes, Files.readAllBytes(file)), "manual restore still replaces a valid primary");
    }

}
