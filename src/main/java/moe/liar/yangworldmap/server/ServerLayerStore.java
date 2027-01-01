package moe.liar.yangworldmap.server;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import moe.liar.yangworldmap.YangWorldMap;
import moe.liar.yangworldmap.core.AtomicFiles;
import moe.liar.yangworldmap.core.WaypointValidator;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;

/** Thread-safe storage for server world identity, public points, and dimension claims. */
final class ServerLayerStore {
    private static final Logger LOG = YangWorldMap.LOGGER;
    private static final Gson GSON = new Gson();
    private static final long MAX_POINTS_FILE_BYTES = 8 * 1024 * 1024L;

    private volatile String worldId;
    private volatile String worldIdError;
    private volatile List<CollaborationServer.PublicPoint> points = List.of();
    private final ConcurrentHashMap<String, List<CollaborationServer.Claim>> claims = new ConcurrentHashMap<>();

    String worldId() {
        return worldId;
    }

    String worldIdError() {
        return worldIdError;
    }

    List<CollaborationServer.PublicPoint> points() {
        return points;
    }

    List<CollaborationServer.Claim> claims(String dimension) {
        return claims.getOrDefault(dimension, List.of());
    }

    synchronized void reset() {
        worldId = null;
        worldIdError = null;
        points = List.of();
        claims.clear();
    }

    synchronized void init(MinecraftServer current) {
        reset();
        try {
            worldId = readOrCreateWorldId(current);
        } catch (RuntimeException ex) {
            worldIdError = "Cannot read world identity: " + ex.getMessage();
            LOG.warn(worldIdError, ex);
        }
        try {
            loadPointsLocked(current);
        } catch (RuntimeException ex) {
            LOG.warn("Cannot load public points", ex);
        }
    }

    synchronized List<CollaborationServer.PublicPoint> setPublicPoints(
            MinecraftServer active, Collection<CollaborationServer.PublicPoint> incoming) {
        List<CollaborationServer.PublicPoint> copy = List.copyOf(incoming);
        validatePoints(copy);
        Path path = ServerPlatform.worldRoot(active).resolve("yangworldmap-public-points.json");
        try {
            AtomicFiles.writeAtomic(path, GSON.toJson(copy).getBytes(StandardCharsets.UTF_8), false, true);
        } catch (IOException ex) {
            throw new IllegalStateException("Cannot save public points", ex);
        }
        points = copy;
        return copy;
    }

    synchronized List<CollaborationServer.Claim> setClaims(
            String dimension, Collection<CollaborationServer.Claim> incoming) {
        List<CollaborationServer.Claim> copy = List.copyOf(incoming);
        if (!ServerPlatform.isValidIdentifier(dimension) || copy.size() > 4096 || dimension.length() > 128
                || copy.stream().anyMatch(c -> !dimension.equals(c.dimension())
                        || c.id() == null || c.id().length() > 128
                        || c.label() == null || c.label().length() > 128
                        || c.minX() > c.maxX() || c.minZ() > c.maxZ())) {
            throw new IllegalArgumentException("invalid claims");
        }
        if (!claims.containsKey(dimension) && !copy.isEmpty() && claims.size() >= 128) {
            throw new IllegalArgumentException("too many claim dimensions");
        }
        if (copy.isEmpty()) claims.remove(dimension);
        else claims.put(dimension, copy);
        return copy;
    }

    private static String readOrCreateWorldId(MinecraftServer s) {
        Path path = ServerPlatform.worldRoot(s).resolve("yangworldmap-world-id.txt");
        try {
            if (!Files.exists(path)) {
                try {
                    Files.writeString(path, UUID.randomUUID().toString(), StandardOpenOption.CREATE_NEW);
                } catch (FileAlreadyExistsException ignored) {
                }
            }
            return UUID.fromString(Files.readString(path).trim()).toString();
        } catch (IOException | IllegalArgumentException ex) {
            throw new IllegalStateException("Cannot read world identity", ex);
        }
    }

    private void loadPointsLocked(MinecraftServer current) {
        Path path = ServerPlatform.worldRoot(current).resolve("yangworldmap-public-points.json");
        if (!Files.exists(path)) return;
        try {
            if (Files.size(path) > MAX_POINTS_FILE_BYTES) {
                throw new IllegalArgumentException("public points file too large");
            }
            CollaborationServer.PublicPoint[] loaded =
                    GSON.fromJson(Files.readString(path), CollaborationServer.PublicPoint[].class);
            List<CollaborationServer.PublicPoint> copy = List.of(loaded);
            validatePoints(copy);
            points = copy;
        } catch (IOException | RuntimeException ex) {
            throw new IllegalStateException("Cannot load public points", ex);
        }
    }

    private static void validatePoints(List<CollaborationServer.PublicPoint> list) {
        if (list.size() > 4096) throw new IllegalArgumentException("too many points");
        Set<String> ids = new HashSet<>();
        for (CollaborationServer.PublicPoint p : list) {
            if (p == null || !ids.add(p.id()) || !ServerPlatform.isValidIdentifier(p.dimension())
                    || !WaypointValidator.isValidPublicPoint(p.id(), p.name(), p.dimension(), p.x(), p.y(), p.z(), true)) {
                throw new IllegalArgumentException("invalid public point");
            }
        }
    }
}
