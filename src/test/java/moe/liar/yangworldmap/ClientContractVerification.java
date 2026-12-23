package moe.liar.yangworldmap;

import moe.liar.yangworldmap.client.ui.MinimapSizing;
import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.config.ServerPolicy;
import moe.liar.yangworldmap.network.Network;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** Client configuration, protocol and rendering logic checks without a game window. */
public final class ClientContractVerification {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        checkSettingsMigration();
        checkMinimapSizeLimitFallback();
        checkProtocol();
        try (var sources = Files.list(Path.of("src/main/java/moe/liar/yangworldmap/mixin"))) {
            for (Path source : sources.filter(p -> p.toString().endsWith(".java")).toList()) {
                check(Files.readString(source).contains("@Mixin("),
                        "Ordinary classes must not reside in the Mixin-owned package: " + source);
            }
        }
        check(moe.liar.yangworldmap.terrain.TerrainEngine.MAX_SECTIONS >= 256,
                "TerrainEngine.MAX_SECTIONS must support tall worlds (256+ sections)");
        TerrainVerification.run();
        moe.liar.yangworldmap.terrain.ChunkSamplerVerification.main(args);
        moe.liar.yangworldmap.client.render.MinimapPlanningVerification.run();
        moe.liar.yangworldmap.client.render.MapViewStateVerification.main(args);
        moe.liar.yangworldmap.client.ui.ProfilesUsageVerification.run();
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
                            && settings.integer("performance.cacheSizeMb", "test", null) == 1024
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

    private static void checkMinimapSizeLimitFallback() throws Exception {
        Path root = Files.createTempDirectory("ywm-minimap-limit-");
        try {
            var settings = new MapSettings(root);
            var defaultPresetLimit = MinimapSizing.sizeLimit(settings, "test", "minecraft:overworld", "minimap.preset.corner.size");
            check(defaultPresetLimit.min() == null && defaultPresetLimit.max() == null && !defaultPresetLimit.locked(),
                    "Preset sizeLimit with no server policy bounds must not unbox null min/max");
            check(MinimapSizing.size(160, false, false, defaultPresetLimit, 800, 600, 0) == 160,
                    "Preset size calculation succeeds when server policy has no bounds");
            ServerPolicy policy = new ServerPolicy();
            policy.version = 1;
            policy.exemptOperators = false;
            ServerPolicy.Rule globalRule = new ServerPolicy.Rule();
            globalRule.key = "minimap.size";
            globalRule.mode = "limit";
            globalRule.allowed = List.of(96, 128);
            ServerPolicy.Rule presetRule = new ServerPolicy.Rule();
            presetRule.key = "minimap.preset.large.size";
            presetRule.mode = "limit";
            presetRule.allowed = List.of(192, 256);
            policy.rules.add(globalRule);
            policy.rules.add(presetRule);
            settings.setServerPolicy(policy);

            var limit = MinimapSizing.sizeLimit(settings, "test", "minecraft:overworld", "minimap.preset.large.size");
            check(List.of(96, 128).equals(limit.allowed()),
                    "Empty allowed-size intersection must fall back to global minimap.size allowed list");
            check(MinimapSizing.size(200, false, false, limit, 800, 600, 0) == 96,
                    "Disjoint preset limit must still enforce global minimap.size whitelist");
            check(MinimapSizing.informationHeight("abc", 40, (t, w) -> 2, 9) == 28
                            && MinimapSizing.informationHeight("", 40, (t, w) -> 2, 9) == 0,
                    "Pure informationHeight computes wrapped band without Minecraft font");

            // Case (a): locked preset value clamped by global minimap.size max
            ServerPolicy lockedPolicy = new ServerPolicy();
            lockedPolicy.version = 2;
            lockedPolicy.exemptOperators = false;
            ServerPolicy.Rule gMaxRule = new ServerPolicy.Rule();
            gMaxRule.key = "minimap.size"; gMaxRule.mode = "limit"; gMaxRule.max = 128;
            ServerPolicy.Rule pForceRule = new ServerPolicy.Rule();
            pForceRule.key = "minimap.preset.large.size"; pForceRule.mode = "force"; pForceRule.value = 320;
            lockedPolicy.rules.add(gMaxRule);
            lockedPolicy.rules.add(pForceRule);
            settings.setServerPolicy(lockedPolicy);
            var lockedEffective = MinimapSizing.sizeLimit(settings, "test", "minecraft:overworld", "minimap.preset.large.size");
            check(lockedEffective.locked() && ((Number) lockedEffective.value()).intValue() == 128,
                    "Locked preset value must be clamped by global minimap.size max");

            // Case (b): preset allowed list above global max cannot bypass global max
            ServerPolicy allowedPolicy = new ServerPolicy();
            allowedPolicy.version = 3;
            allowedPolicy.exemptOperators = false;
            ServerPolicy.Rule pAllowedRule = new ServerPolicy.Rule();
            pAllowedRule.key = "minimap.preset.large.size"; pAllowedRule.mode = "limit"; pAllowedRule.allowed = List.of(192, 256);
            allowedPolicy.rules.add(gMaxRule);
            allowedPolicy.rules.add(pAllowedRule);
            settings.setServerPolicy(allowedPolicy);
            var allowedEffective = MinimapSizing.sizeLimit(settings, "test", "minecraft:overworld", "minimap.preset.large.size");
            check(MinimapSizing.size(200, false, false, allowedEffective, 800, 600, 0) <= 128,
                    "Preset allowed sizes above global max cannot bypass global max");

            // Case (c): disjoint global [min, max] vs preset [min, max] preserves global min
            ServerPolicy disjointPolicy = new ServerPolicy();
            disjointPolicy.version = 4;
            disjointPolicy.exemptOperators = false;
            ServerPolicy.Rule gRangeRule = new ServerPolicy.Rule();
            gRangeRule.key = "minimap.size"; gRangeRule.mode = "limit"; gRangeRule.min = 192; gRangeRule.max = 256;
            ServerPolicy.Rule pRangeRule = new ServerPolicy.Rule();
            pRangeRule.key = "minimap.preset.large.size"; pRangeRule.mode = "limit"; pRangeRule.min = 64; pRangeRule.max = 128;
            disjointPolicy.rules.add(gRangeRule);
            disjointPolicy.rules.add(pRangeRule);
            settings.setServerPolicy(disjointPolicy);
            var disjointEffective = MinimapSizing.sizeLimit(settings, "test", "minecraft:overworld", "minimap.preset.large.size");
            check(MinimapSizing.size(100, false, false, disjointEffective, 800, 600, 0) == 192,
                    "Disjoint preset [min, max] must preserve global minimap.size min");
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
