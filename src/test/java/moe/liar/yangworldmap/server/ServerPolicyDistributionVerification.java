package moe.liar.yangworldmap.server;

import com.google.gson.Gson;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.config.ServerPolicy;
import moe.liar.yangworldmap.network.Network;

/** End-to-end checks for policy persistence, player filtering, cross-dimension delivery, and wire round-trips. */
public final class ServerPolicyDistributionVerification {
    private static final Gson GSON = new Gson();

    private ServerPolicyDistributionVerification() {}

    public static void run() throws Exception {
        testStorePersistenceAndMutations();
        testFilterPreservesCrossDimensionRules();
        testTeamDisabledScopedByDimension();
        testWireRoundTripCrossDimensionEnforcement();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static ServerPolicy.Rule rule(String key, String mode, Object value) {
        ServerPolicy.Rule r = new ServerPolicy.Rule();
        r.key = key;
        r.mode = mode;
        r.value = value;
        return r;
    }

    private static void testStorePersistenceAndMutations() throws Exception {
        Path dir = Files.createTempDirectory("ywm-policy-store-");
        Path file = dir.resolve("yangworldmap-server.toml");
        ServerPolicyStore store = new ServerPolicyStore(() -> file, Map::of);
        store.init();
        check(Files.exists(file), "Initial policy file must be created");
        check(store.current().version == 0, "Initial version must be 0");
        check(store.current().exemptOperators, "Initial op_exempt must default to true");

        // Legacy budget migration via upsertRule
        store.upsertRule("performance.updateBudget", "{\"mode\":\"force\",\"value\":500}");
        check(store.current().version == 1, "upsertRule must increment version");
        check(store.current().rules.size() == 1, "upsertRule must add rule");
        Number migrated = (Number) store.current().rules.getFirst().value;
        check(migrated.intValue() == 4, "Legacy updateBudget value must migrate to 4");

        // Toggle op_exempt and persist
        store.setExemptOperators(false);
        check(store.current().version == 2 && !store.current().exemptOperators, "setExemptOperators must persist and bump version");

        // Reload on a fresh store instance
        ServerPolicyStore reloaded = new ServerPolicyStore(() -> file, Map::of);
        reloaded.init();
        check(reloaded.lastError() == null, "Reload must succeed cleanly: " + reloaded.lastError());
        check(reloaded.current().version > 2, "Reload must advance version");
        check(!reloaded.current().exemptOperators, "Reload must preserve op_exempt=false");
        check(reloaded.current().rules.size() == 1, "Reload must preserve rules");

        // Optimistic lock mismatch
        ServerPolicy stale = reloaded.current().copy();
        stale.version = reloaded.current().version - 1;
        var mismatch = reloaded.applyClientUpdate(GSON.toJson(stale));
        check(!mismatch.updated() && mismatch.versionMismatch(), "Stale client update must report version mismatch");

        // Invalid input leaves state untouched
        long versionBeforeInvalid = reloaded.current().version;
        var invalid = reloaded.applyClientUpdate("{not-json");
        check(!invalid.updated() && !invalid.versionMismatch() && invalid.error() != null, "Invalid JSON must return error");
        check(reloaded.current().version == versionBeforeInvalid, "Failed update must not bump version");

        // Unknown future key is preserved through applyClientUpdate
        ServerPolicy withUnknown = reloaded.current().copy();
        ServerPolicy.Rule future = rule("future.experimentalFlag", "force", true);
        withUnknown.rules.add(future);
        var ok = reloaded.applyClientUpdate(GSON.toJson(withUnknown));
        check(ok.updated() && ok.error() == null, "Valid update with unknown rule must succeed: " + ok.error());
        check(reloaded.current().rules.stream().anyMatch(r -> "future.experimentalFlag".equals(r.key)),
                "Unknown future rule must be preserved");

        // Exceeding MAX_POLICY_JSON is rejected
        ServerPolicy oversized = reloaded.current().copy();
        for (int i = 0; i < 60; i++) {
            ServerPolicy.Rule big = rule("radar.enabled", "force", false);
            big.reason = "x".repeat(200);
            oversized.rules.add(big);
        }
        check(GSON.toJson(oversized).length() > Network.MAX_POLICY_JSON, "Test payload must exceed MAX_POLICY_JSON");
        var tooBig = reloaded.applyClientUpdate(GSON.toJson(oversized));
        check(!tooBig.updated() && tooBig.error() != null, "Oversized policy update must be rejected");

        // removeRulesByKey (absent -> 0 without version bump; present -> removes matching)
        long vBeforeRemove = reloaded.current().version;
        check(reloaded.removeRulesByKey("missing.key") == 0, "Removing absent key must return 0");
        check(reloaded.current().version == vBeforeRemove, "No-op remove must not bump version");
        check(reloaded.removeRulesByKey("performance.updateBudget") == 1, "Removing present key must return 1");
        check(reloaded.current().version == vBeforeRemove + 1, "Remove must bump version");

        // clearRules
        check(reloaded.clearRules() == 1, "clearRules must report cleared count");
        check(reloaded.current().rules.isEmpty(), "clearRules must leave rules empty");
        long vAfterClear = reloaded.current().version;
        check(reloaded.clearRules() == 0 && reloaded.current().version == vAfterClear,
                "Second clearRules must be a no-op");
    }

    private static void testFilterPreservesCrossDimensionRules() {
        UUID selfId = UUID.randomUUID();
        UUID otherId = UUID.randomUUID();
        ServerPolicy server = new ServerPolicy();
        server.version = 5;
        server.exemptOperators = false;

        ServerPolicy.Rule overworldLimit = rule("minimap.coverage", "limit", null);
        overworldLimit.dimension = "minecraft:overworld";
        overworldLimit.max = 128;

        ServerPolicy.Rule netherNoTp = rule("navigation.teleport", "force", false);
        netherNoTp.dimension = "minecraft:the_nether";

        ServerPolicy.Rule otherPlayerRule = rule("radar.enabled", "force", false);
        otherPlayerRule.player = otherId.toString();

        ServerPolicy.Rule permRule = rule("cave.enabled", "force", false);
        permRule.permission = "example.no_cave";

        ServerPolicy.Rule futureRule = rule("future.unknownKey", "force", true);

        ServerPolicy.Rule defaultRule = rule("minimap.showTime", "default", true);

        server.rules = List.of(overworldLimit, netherNoTp, otherPlayerRule, permRule, futureRule, defaultRule);

        ServerPolicy filtered = CollaborationServer.filterPolicyForPlayer(server, selfId, Set.of(), false);
        check(filtered.version == 5, "Filtered snapshot must preserve version");
        check(!filtered.exemptOperators, "Filtered snapshot must disable client-side operator exemption");
        check(filtered.rules.size() == 3, "Must keep overworld, nether, and default rules only; got " + filtered.rules.size());
        check(filtered.rules.stream().anyMatch(r -> "minecraft:the_nether".equals(r.dimension)),
                "Cross-dimension rules must NOT be stripped from player policy snapshot");

        ServerPolicy withPerm = CollaborationServer.filterPolicyForPlayer(server, selfId, Set.of("example.no_cave"), false);
        check(withPerm.rules.stream().anyMatch(r -> "cave.enabled".equals(r.key)),
                "Matching permission rule must be included");

        ServerPolicy exempt = CollaborationServer.filterPolicyForPlayer(server, selfId, Set.of("example.no_cave"), true);
        check(exempt.rules.size() == 1 && "default".equals(exempt.rules.getFirst().mode),
                "Exempt player must drop force/limit rules while keeping default rules");
    }

    private static void testTeamDisabledScopedByDimension() {
        ServerPolicy policy = new ServerPolicy();
        ServerPolicy.Rule netherDisable = rule("player.teamPositions", "force", false);
        netherDisable.dimension = "minecraft:the_nether";
        policy.rules = List.of(netherDisable);

        check(!ServerPolicyStore.teamDisabled(policy, "minecraft:overworld"),
                "Nether teamPositions rule must not disable team positions in Overworld");
        check(ServerPolicyStore.teamDisabled(policy, "minecraft:the_nether"),
                "Nether teamPositions rule must disable team positions in Nether");
    }

    private static void testWireRoundTripCrossDimensionEnforcement() throws Exception {
        UUID playerId = UUID.randomUUID();
        ServerPolicy server = new ServerPolicy();
        server.version = 10;
        server.exemptOperators = false;

        ServerPolicy.Rule overworldCoverage = rule("minimap.coverage", "limit", null);
        overworldCoverage.dimension = "minecraft:overworld";
        overworldCoverage.max = 128;

        ServerPolicy.Rule netherNoTp = rule("navigation.teleport", "force", false);
        netherNoTp.dimension = "minecraft:the_nether";
        netherNoTp.reason = "No Nether TP";

        ServerPolicy.Rule netherNoCave = rule("cave.enabled", "force", false);
        netherNoCave.dimension = "minecraft:the_nether";

        server.rules = List.of(overworldCoverage, netherNoTp, netherNoCave);

        String wire = GSON.toJson(CollaborationServer.filterPolicyForPlayer(server, playerId, Set.of(), false));
        ServerPolicy decoded = GSON.fromJson(wire, ServerPolicy.class);

        MapSettings clientSettings = new MapSettings(Files.createTempDirectory("ywm-policy-client-"));
        clientSettings.setGlobal("minimap.coverage", 256);
        clientSettings.setServerPolicy(decoded);

        check(clientSettings.integer("minimap.coverage", "inst", "minecraft:overworld") == 128,
                "Overworld coverage must be clamped to 128");
        check(clientSettings.bool("navigation.teleport", "inst", "minecraft:overworld"),
                "Overworld teleport must remain allowed");
        check(!clientSettings.bool("navigation.teleport", "inst", "minecraft:the_nether"),
                "Nether teleport must be blocked even while client stands in Overworld");
        check(!clientSettings.bool("cave.enabled", "inst", "minecraft:the_nether"),
                "Nether cave mode must be blocked even while client stands in Overworld");
    }
}
