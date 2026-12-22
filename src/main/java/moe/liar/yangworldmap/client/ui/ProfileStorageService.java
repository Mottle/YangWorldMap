package moe.liar.yangworldmap.client.ui;

import com.google.gson.JsonParser;
import moe.liar.yangworldmap.YangWorldMap;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.core.WorldProfile;
import moe.liar.yangworldmap.terrain.TerrainLayout;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.zip.ZipFile;

/** Disk usage scanning, backup path allocation, terrain flush guards, and profile summaries outside UI bindings. */
final class ProfileStorageService {
    private static final ExecutorService USAGE_EXECUTOR = new ThreadPoolExecutor(
            0, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            r -> {
                Thread t = new Thread(r, "yangworldmap-usage");
                t.setDaemon(true);
                return t;
            });

    record Usage(long terrainBytes, long waypointBytes, long backupBytes) {}

    private ProfileStorageService() {}

    static List<Path> files(Path dir) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try (var walk = Files.walk(dir)) {
            return walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList();
        } catch (NoSuchFileException ignored) {
            return List.of();
        }
    }

    static long safeSize(Path file) throws IOException {
        try {
            return Files.size(file);
        } catch (NoSuchFileException ignored) {
            return 0L;
        }
    }

    static Path backupPath(Path root, String operation, String id) throws IOException {
        Path dir = root.resolve("backups");
        Files.createDirectories(dir);
        return dir.resolve(operation + "-" + id + "-" + UUID.randomUUID() + ".zip");
    }

    static void flushTerrain(MapClient c, String failurePrefix) throws IOException {
        var result = c.terrain().flushResult();
        if (!result.success()) {
            throw new IOException(failurePrefix + ": " + result.error());
        }
    }

    static String formatBytes(long b) {
        if (b < 1024) return b + " B";
        if (b < 1L << 20) return String.format(Locale.ROOT, "%.1f KB", b / 1024.0);
        if (b < 1L << 30) return String.format(Locale.ROOT, "%.1f MB", b / 1048576.0);
        return String.format(Locale.ROOT, "%.2f GB", b / 1073741824.0);
    }

    static Usage computeUsage(Path root, String profileId, List<String> instanceIds) throws IOException {
        long terrainBytes = 0;
        long waypointBytes = 0;
        long backupBytes = 0;
        for (String id : instanceIds) {
            for (Path f : files(TerrainLayout.terrainOwnerDir(root, id))) {
                terrainBytes += safeSize(f);
            }
            for (Path f : files(TerrainLayout.renderTilesOwnerDir(root, id))) {
                if (f.getFileName().toString().endsWith(".tile")) {
                    terrainBytes += safeSize(f);
                }
            }
            for (Path f : files(TerrainLayout.instanceDir(root, id))) {
                String n = f.getFileName().toString();
                if (n.endsWith(".bak")) {
                    backupBytes += safeSize(f);
                } else if ("waypoints.json".equals(n)) {
                    waypointBytes += safeSize(f);
                }
            }
        }
        for (Path f : files(root.resolve("backups"))) {
            if (!f.getFileName().toString().endsWith(".zip")) continue;
            try (ZipFile zip = new ZipFile(f.toFile())) {
                var entry = zip.getEntry("profiles.json");
                if (entry != null && entry.getSize() >= 0 && entry.getSize() < 4_000_000) {
                    try (var in = zip.getInputStream(entry)) {
                        var json = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                                .getAsJsonObject()
                                .getAsJsonArray("data");
                        for (var item : json) {
                            if (item.getAsJsonObject().get("id").getAsString().equals(profileId)) {
                                backupBytes += safeSize(f);
                                break;
                            }
                        }
                    }
                }
            } catch (RuntimeException | IOException ignored) {
                /* unrelated or damaged archive */
            }
        }
        return new Usage(terrainBytes, waypointBytes, backupBytes);
    }

    static void computeUsageAsync(Path root, String profileId, List<String> instanceIds,
                                  long requestId, LongSupplier currentRequestId,
                                  Consumer<Usage> onSuccess, Runnable onError) {
        USAGE_EXECUTOR.submit(() -> {
            if (requestId != currentRequestId.getAsLong()) return;
            Minecraft mc = Minecraft.getInstance();
            try {
                Usage computed = computeUsage(root, profileId, instanceIds);
                if (mc == null) return;
                mc.execute(() -> {
                    if (requestId != currentRequestId.getAsLong()) return;
                    onSuccess.accept(computed);
                });
            } catch (IOException | RuntimeException ex) {
                YangWorldMap.LOGGER.debug("Failed to calculate profile usage for {}", profileId, ex);
                if (mc != null) {
                    mc.execute(() -> {
                        if (requestId == currentRequestId.getAsLong()) onError.run();
                    });
                }
            }
        });
    }

    static String instanceDetails(MapClient c, WorldProfile p, String wpLabel) throws IOException {
        StringBuilder out = new StringBuilder(p.name).append('\n');
        for (var i : p.instances) {
            long count = c.data().loadWaypoints(i.id).stream().filter(w -> w.deletedAt == 0).count();
            out.append("  ").append(i.name).append(" · ").append(wpLabel).append(' ').append(count).append('\n');
        }
        return out.toString();
    }
}
