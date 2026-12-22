package moe.liar.yangworldmap.client.ui;

import moe.liar.yangworldmap.terrain.TerrainLayout;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Contract verification for {@link ProfileStorageService#computeUsage(Path, String, List)} without a graphics context. */
public final class ProfilesUsageVerification {
    private ProfilesUsageVerification() {}

    public static void run() throws Exception {
        Path root = Files.createTempDirectory("ywm-profiles-usage-");
        try {
            String profileId = "profile-1";
            String instanceId = "inst-1";

            Path terrainDir = TerrainLayout.terrainOwnerDir(root, instanceId).resolve("overworld/surface");
            Files.createDirectories(terrainDir);
            Files.write(terrainDir.resolve("0_0.ywm"), new byte[120]);

            Path tilesDir = TerrainLayout.renderTilesOwnerDir(root, instanceId).resolve("hash/fmt/var/0");
            Files.createDirectories(tilesDir);
            Files.write(tilesDir.resolve("0_0.tile"), new byte[45]);
            Files.write(tilesDir.resolve("ignored.tmp"), new byte[99]);

            Path instDir = TerrainLayout.instanceDir(root, instanceId);
            Files.createDirectories(instDir);
            Files.write(instDir.resolve("waypoints.json"), new byte[30]);
            Files.write(instDir.resolve("waypoints.json.bak"), new byte[15]);

            Path backupsDir = root.resolve("backups");
            Files.createDirectories(backupsDir);
            Path matchingZip = backupsDir.resolve("match.zip");
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(matchingZip))) {
                out.putNextEntry(new ZipEntry("profiles.json"));
                out.write(("{\"version\":1,\"data\":[{\"id\":\"" + profileId + "\"}]}").getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
            Path otherZip = backupsDir.resolve("other.zip");
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(otherZip))) {
                out.putNextEntry(new ZipEntry("profiles.json"));
                out.write("{\"version\":1,\"data\":[{\"id\":\"other\"}]}".getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }

            long expectedZipSize = Files.size(matchingZip);
            ProfileStorageService.Usage usage = ProfileStorageService.computeUsage(root, profileId, List.of(instanceId));
            if (usage.terrainBytes() != 165L || usage.waypointBytes() != 30L || usage.backupBytes() != 15L + expectedZipSize) {
                throw new AssertionError("Unexpected profile usage calculation: " + usage);
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }
}
