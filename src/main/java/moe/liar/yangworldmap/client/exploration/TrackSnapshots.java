package moe.liar.yangworldmap.client.exploration;

import com.google.gson.*;
import moe.liar.yangworldmap.core.Track;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.*;

/** Snapshots are separate from the live track and never overwrite existing files. */
final class TrackSnapshots {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private TrackSnapshots() {}
    private static Path directory(Path root, String instance) {
        if (instance == null || !instance.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("Invalid instance");
        return root.resolve("instances").resolve(instance).resolve("tracks");
    }
    static Path save(Path root, String instance, Track track) throws IOException {
        validateTrack(track);
        Path dir = directory(root, instance); Files.createDirectories(dir);
        JsonObject envelope = new JsonObject(); envelope.addProperty("version", 1); envelope.add("data", GSON.toJsonTree(track));
        byte[] bytes = GSON.toJson(envelope).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IOException("Track snapshot too large");
        Path out = dir.resolve(System.currentTimeMillis() + "-" + UUID.randomUUID() + ".json");
        Path tmp = Files.createTempFile(dir, ".track-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(tmp, WRITE, TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) channel.write(buffer); channel.force(true);
            }
            try { Files.move(tmp, out, ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException ex) { Files.move(tmp, out); }
            return out;
        } finally { Files.deleteIfExists(tmp); }
    }
    private static void validateTrack(Track track) throws IOException {
        if (track == null || track.segments == null || track.segments.size() > 100_000 || track.maxPoints < 1 || track.maxPoints > 1_000_000)
            throw new IOException("Invalid track snapshot");
        long count = 0;
        for (List<Track.Point> segment : track.segments) {
            if (segment == null) throw new IOException("Invalid track segment");
            String dimension = null;
            for (Track.Point p : segment) {
                if (p == null || p.dimension() == null || p.dimension().isBlank() || !Double.isFinite(p.x()) || !Double.isFinite(p.y()) || !Double.isFinite(p.z()) || (dimension != null && !dimension.equals(p.dimension())))
                    throw new IOException("Invalid track point");
                dimension = p.dimension();
                if (++count > track.maxPoints) throw new IOException("Track snapshot exceeds point limit");
            }
        }
    }
    static List<Path> list(Path root, String instance) throws IOException {
        Path dir = directory(root, instance); if (!Files.isDirectory(dir)) return List.of();
        try (var paths = Files.list(dir)) {
            return paths.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .filter(p -> { try { read(p); return true; } catch (IOException | RuntimeException e) { return false; } })
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed()).toList();
        }
    }
    static Track read(Path path) throws IOException {
        if (Files.size(path) > MAX_BYTES) throw new IOException("Track snapshot too large");
        try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            JsonObject envelope = JsonParser.parseReader(reader).getAsJsonObject();
            JsonElement version = envelope.get("version"), data = envelope.get("data");
            if (version == null || !version.isJsonPrimitive() || !version.getAsJsonPrimitive().isNumber() || !"1".equals(version.getAsString()) || data == null || !data.isJsonObject()) throw new IOException("Unsupported track snapshot version");
            JsonElement segsEl = data.getAsJsonObject().get("segments");
            if (segsEl == null || !segsEl.isJsonArray()) throw new IOException("Invalid track snapshot");
            for (JsonElement segEl : segsEl.getAsJsonArray()) {
                if (!segEl.isJsonArray()) throw new IOException("Invalid track segment");
                for (JsonElement ptEl : segEl.getAsJsonArray()) {
                    if (!ptEl.isJsonObject()) throw new IOException("Invalid track point");
                    JsonObject po = ptEl.getAsJsonObject();
                    if (!po.has("x") || po.get("x").isJsonNull() || !po.has("y") || po.get("y").isJsonNull() || !po.has("z") || po.get("z").isJsonNull())
                        throw new IOException("Missing track point coordinates");
                }
            }
            Track track = GSON.fromJson(data, Track.class);
            validateTrack(track);
            track.disconnect(); return track;
        } catch (JsonParseException | IllegalStateException | NullPointerException e) { throw new IOException("Invalid track snapshot", e); }
    }
}
