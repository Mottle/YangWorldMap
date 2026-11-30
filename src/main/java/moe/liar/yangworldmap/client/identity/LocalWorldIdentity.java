package moe.liar.yangworldmap.client.identity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** Loaded once per connection; getters and classification do not access the filesystem. */
public final class LocalWorldIdentity {
    public enum PathChange { NONE, MOVED, COPIED }

    private final Path world, registry;
    private String id;
    private final String copyId;
    private PathChange change;

    private LocalWorldIdentity(Path world, Path registry, String id, PathChange change) {
        this.world = world;
        this.registry = registry;
        this.id = id;
        this.change = change;
        this.copyId = change == PathChange.COPIED ? UUID.randomUUID().toString() : null;
    }

    public String id() { return id; }
    public PathChange change() { return change; }
    public String newCopyId() {
        if (copyId == null) throw new IllegalStateException("Not a copied world");
        return copyId;
    }

    /** Pure classification, also usable by verification without a Minecraft connection. */
    public static PathChange classify(Path recorded, Path current, boolean recordedExists) {
        if (recorded.equals(current)) return PathChange.NONE;
        return recordedExists ? PathChange.COPIED : PathChange.MOVED;
    }

    public static LocalWorldIdentity load(Path gameDir, Path worldPath) throws IOException {
        Path world = worldPath.toRealPath();
        Path identity = world.resolve("yangworldmap-identity.txt");
        try {
            Files.writeString(identity, UUID.randomUUID().toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        } catch (java.nio.file.FileAlreadyExistsException ignored) { }
        String id;
        try { id = UUID.fromString(Files.readString(identity, StandardCharsets.UTF_8).trim()).toString(); }
        catch (IllegalArgumentException e) { throw new IOException("Invalid world identity file: " + identity, e); }
        Path registry = gameDir.resolve("yangworldmap").resolve("singleplayer-identities");
        Files.createDirectories(registry);
        Path mapping = registry.resolve(id + ".txt");
        PathChange change;
        try {
            Files.writeString(mapping, world.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            change = PathChange.NONE;
        } catch (java.nio.file.FileAlreadyExistsException ignored) {
            Path recorded;
            try { recorded = Path.of(Files.readString(mapping, StandardCharsets.UTF_8)); }
            catch (java.nio.file.InvalidPathException e) { throw new IOException("Invalid world identity mapping: " + mapping, e); }
            change = classify(recorded, world, Files.exists(recorded));
        }
        return new LocalWorldIdentity(world, registry, id, change);
    }

    /** Persist the explicit choice. A copy receives its own identity, preserving the original mapping. */
    public void confirm(String confirmedId) throws IOException {
        if (change == PathChange.NONE) return;
        if (change == PathChange.COPIED) {
            if (!newCopyId().equals(confirmedId)) throw new IllegalArgumentException("Invalid copy identity");
            atomicWrite(registry.resolve(confirmedId + ".txt"), world.toString());
            atomicWrite(world.resolve("yangworldmap-identity.txt"), confirmedId);
        } else {
            if (!id.equals(confirmedId)) throw new IllegalArgumentException("Invalid moved identity");
            atomicWrite(registry.resolve(id + ".txt"), world.toString());
        }
        id = confirmedId;
        change = PathChange.NONE;
    }

    private static void atomicWrite(Path path, String value) throws IOException {
        Path temporary = Files.createTempFile(path.getParent(), ".ywm-identity-", ".tmp");
        try {
            Files.writeString(temporary, value, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
            try { Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException ex) { Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING); }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
