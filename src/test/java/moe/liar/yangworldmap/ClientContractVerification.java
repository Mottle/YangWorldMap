package moe.liar.yangworldmap;

import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.network.Network;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Set;

/** Client configuration, protocol and rendering logic checks without a game window. */
public final class ClientContractVerification {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        checkSettingsMigration();
        checkProtocol();
        try (var sources = Files.list(Path.of("src/main/java/moe/liar/yangworldmap/mixin"))) {
            for (Path source : sources.filter(p -> p.toString().endsWith(".java")).toList()) {
                check(Files.readString(source).contains("@Mixin("),
                        "Ordinary classes must not reside in the Mixin-owned package: " + source);
            }
        }
        TerrainVerification.run();
        moe.liar.yangworldmap.client.render.MinimapPlanningVerification.run();
        moe.liar.yangworldmap.client.render.MapViewStateVerification.main(args);
        System.out.println("Client configuration, protocol and rendering contracts passed.");
    }

    private static void checkSettingsMigration() throws Exception {
        Path root = Files.createTempDirectory("ywm-settings-range-");
        try {
            Files.writeString(root.resolve("settings.json"), """
                    {"version":1,"global":{"performance.cacheSizeMb":0,"terrain.recordingRadius":4096,"minimap.opacity":0.5},
                     "worlds":{"test":{"performance.cacheSizeMb":65536}}}
                    """);
            var settings = new MapSettings(root);
            check(settings.integer("performance.cacheSizeMb", null, null) == 64
                            && settings.integer("performance.cacheSizeMb", "test", null) == 256
                            && settings.integer("terrain.recordingRadius", null, null) == 128
                            && settings.decimal("minimap.opacity", null, null) == 0.5,
                    "Legacy recorder ranges migrate without resetting unrelated settings");
            check(Files.exists(root.resolve("settings.json")),
                    "Previously valid settings must not be quarantined as corrupt");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static void checkProtocol() {
        check(Network.negotiate("{\"protocol\":1,\"capabilities\":[\"policy\"]}").isEmpty(),
                "Policy cannot operate without identity context");
        check(Network.negotiate("{\"protocol\":1,\"capabilities\":[\"identity\",\"policy\"]}").contains("policy"),
                "Compatible policy and identity must be negotiated");
        check(Network.negotiate("{\"protocol\":999,\"capabilities\":[\"identity\"]}") == null,
                "Incompatible protocol must not negotiate features");
        check(!Network.negotiate("1").contains("public_points_page"), "Legacy hello must not claim paging support");
        check(Network.negotiate("{\"protocol\":1,\"capabilities\":[\"identity\",\"public_points_page\",\"claims_page\"]}")
                        .containsAll(Set.of("public_points_page", "claims_page")),
                "Paged map layers must be explicitly negotiated");
        check(Network.negotiate("{\"protocol\":1,\"capabilities\":[\"chunk_actions\"]}").isEmpty(),
                "Chunk actions cannot operate without identity context");
        check(!Network.negotiate("1").contains("chunk_actions"),
                "Legacy hello must not advertise chunk actions");
        check(Network.negotiate("{\"protocol\":1,\"capabilities\":[\"identity\",\"chunk_actions\"]}")
                        .contains("chunk_actions"),
                "Chunk actions must negotiate alongside identity");
        check(moe.liar.yangworldmap.client.MapClient.isSlimeChunk(123456789L, 3, -5)
                        == moe.liar.yangworldmap.client.MapClient.isSlimeChunk(123456789L, 3, -5),
                "Slime chunk calculation must be deterministic");
    }
}
