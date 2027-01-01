package moe.liar.yangworldmap.server;

import com.electronwill.nightconfig.core.file.FileConfig;
import com.google.gson.Gson;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import moe.liar.yangworldmap.YangWorldMap;
import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.config.ServerPolicy;
import moe.liar.yangworldmap.config.ServerPolicyValidator;
import moe.liar.yangworldmap.config.SettingDefinition;
import moe.liar.yangworldmap.core.AtomicFiles;
import moe.liar.yangworldmap.network.Network;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;
import org.slf4j.Logger;

/** Thread-safe TOML persistence, validation, and immutable snapshot publication for {@link ServerPolicy}. */
final class ServerPolicyStore {
    record ReloadResult(boolean ok, String error) {}
    record UpdateResult(boolean updated, boolean versionMismatch, String error) {}

    private static final Logger LOG = YangWorldMap.LOGGER;
    private static final Gson GSON = new Gson();
    private static final Map<String, SettingDefinition> SETTINGS = MapSettings.definitions();

    private final Supplier<Path> configPathSupplier;
    private final Supplier<Map<String, PermissionNode<Boolean>>> permissionNodesSupplier;
    private volatile ServerPolicy policy = emptyPolicy();
    private volatile String lastError;
    private volatile Map<String, PermissionNode<Boolean>> permissionNodes;

    ServerPolicyStore() {
        this(() -> ServerPlatform.configDir().resolve("yangworldmap-server.toml"),
                ServerPlatform::booleanPermissionNodes);
    }

    ServerPolicyStore(Supplier<Path> configPathSupplier,
                      Supplier<Map<String, PermissionNode<Boolean>>> permissionNodesSupplier) {
        this.configPathSupplier = Objects.requireNonNull(configPathSupplier);
        this.permissionNodesSupplier = Objects.requireNonNull(permissionNodesSupplier);
    }

    private static ServerPolicy emptyPolicy() {
        ServerPolicy empty = new ServerPolicy();
        empty.rules = List.of();
        return empty;
    }

    private static ServerPolicy immutablePolicy(ServerPolicy candidate) {
        ServerPolicy immutable = new ServerPolicy();
        immutable.version = candidate.version;
        immutable.exemptOperators = candidate.exemptOperators;
        List<ServerPolicy.Rule> copied = new ArrayList<>();
        if (candidate.rules != null) {
            for (ServerPolicy.Rule r : candidate.rules) copied.add(r == null ? null : r.copy());
        }
        immutable.rules = List.copyOf(copied);
        return immutable;
    }

    private Path configPath() {
        return configPathSupplier.get();
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    ServerPolicy current() {
        return policy;
    }

    String lastError() {
        return lastError;
    }

    synchronized void reset() {
        policy = emptyPolicy();
        lastError = null;
        permissionNodes = null;
    }

    synchronized void init() {
        reset();
        if (Files.exists(configPath())) {
            reload();
        } else {
            try {
                saveLocked(policy);
            } catch (RuntimeException ex) {
                lastError = "Cannot save initial policy: " + ex.getMessage();
                LOG.warn(lastError, ex);
            }
        }
    }

    synchronized ReloadResult reload() {
        try {
            Files.createDirectories(configPath().getParent());
            try (FileConfig file = FileConfig.builder(configPath()).sync().build()) {
                file.load();
                String json = file.getOrElse("rules_json", "[]");
                Boolean exempt = file.getOrElse("op_exempt", true);
                ServerPolicy next = new ServerPolicy();
                next.rules = Arrays.asList(GSON.fromJson(json, ServerPolicy.Rule[].class));
                next.rules.forEach(MapSettings::migrateLegacyBudget);
                validate(next);
                next.version = Math.max(policy.version + 1, ((Number) file.getOrElse("version", 0)).longValue() + 1);
                next.exemptOperators = exempt;
                policy = immutablePolicy(next);
                lastError = null;
            }
            return new ReloadResult(true, null);
        } catch (Exception ex) {
            String error = "Cannot load YangWorldMap server policy: " + ex.getMessage();
            lastError = error;
            LOG.warn(error, ex);
            return new ReloadResult(false, error);
        }
    }

    synchronized UpdateResult applyClientUpdate(String json) {
        try {
            ServerPolicy incoming = GSON.fromJson(json, ServerPolicy.class);
            validate(incoming);
            if (incoming.version != policy.version) {
                return new UpdateResult(false, true,
                        "Policy not saved: it was changed on the server meanwhile; the current version has been reloaded");
            }
            incoming.version = policy.version + 1;
            saveLocked(incoming);
            policy = immutablePolicy(incoming);
            lastError = null;
            return new UpdateResult(true, false, null);
        } catch (RuntimeException ex) {
            return new UpdateResult(false, false,
                    truncate("Invalid policy: " + Objects.toString(ex.getMessage(), "error"), 512));
        }
    }

    synchronized void upsertRule(String key, String ruleJson) {
        ServerPolicy.Rule rule = GSON.fromJson(ruleJson, ServerPolicy.Rule.class);
        if (rule == null) throw new IllegalArgumentException("rule_json must be a JSON object");
        rule.key = key;
        MapSettings.migrateLegacyBudget(rule);
        // Normalize before matching, so another spelling of the same UUID replaces the rule.
        if (rule.player != null) rule.player = UUID.fromString(rule.player).toString();
        ServerPolicy next = new ServerPolicy();
        next.version = policy.version + 1;
        next.exemptOperators = policy.exemptOperators;
        next.rules = new ArrayList<>(policy.rules);
        next.rules.removeIf(r -> r.key.equals(rule.key)
                && Objects.equals(r.dimension, rule.dimension)
                && Objects.equals(r.player, rule.player)
                && Objects.equals(r.permission, rule.permission));
        next.rules.add(rule);
        validate(next);
        saveLocked(next);
        policy = immutablePolicy(next);
        lastError = null;
    }

    synchronized int removeRulesByKey(String key) {
        List<ServerPolicy.Rule> kept = new ArrayList<>(policy.rules.size());
        int removed = 0;
        for (ServerPolicy.Rule r : policy.rules) {
            if (r != null && Objects.equals(r.key, key)) removed++;
            else kept.add(r);
        }
        if (removed == 0) return 0;
        ServerPolicy next = new ServerPolicy();
        next.version = policy.version + 1;
        next.exemptOperators = policy.exemptOperators;
        next.rules = kept;
        validate(next);
        saveLocked(next);
        policy = immutablePolicy(next);
        lastError = null;
        return removed;
    }

    synchronized int clearRules() {
        int removed = policy.rules.size();
        if (removed == 0) return 0;
        ServerPolicy next = new ServerPolicy();
        next.version = policy.version + 1;
        next.exemptOperators = policy.exemptOperators;
        next.rules = List.of();
        validate(next);
        saveLocked(next);
        policy = immutablePolicy(next);
        lastError = null;
        return removed;
    }

    synchronized void setExemptOperators(boolean exempt) {
        ServerPolicy next = new ServerPolicy();
        next.version = policy.version + 1;
        next.exemptOperators = exempt;
        next.rules = new ArrayList<>(policy.rules);
        validate(next);
        saveLocked(next);
        policy = immutablePolicy(next);
        lastError = null;
    }

    private void saveLocked(ServerPolicy candidate) {
        Path temporary = null;
        try {
            Files.createDirectories(configPath().getParent());
            temporary = Files.createTempFile(configPath().getParent(), "yangworldmap-policy-", ".toml");
            if (Files.exists(configPath())) Files.copy(configPath(), temporary, StandardCopyOption.REPLACE_EXISTING);
            try (FileConfig file = FileConfig.builder(temporary).sync().build()) {
                try { file.load(); } catch (RuntimeException ignored) { /* overwrite corrupt file */ }
                file.set("op_exempt", candidate.exemptOperators);
                file.set("version", candidate.version);
                file.set("rules_json", GSON.toJson(candidate.rules));
                file.save();
            }
            AtomicFiles.atomicMove(temporary, configPath(), true);
        } catch (IOException ex) {
            throw new IllegalStateException("Cannot save server policy", ex);
        } finally {
            if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException ignored) {}
        }
    }

    private void validate(ServerPolicy candidate) {
        if (candidate == null || candidate.rules == null || candidate.rules.size() > 128
                || GSON.toJson(candidate).length() > Network.MAX_POLICY_JSON) {
            throw new IllegalArgumentException("invalid policy size");
        }
        List<ServerPolicy.Rule> limits = new ArrayList<>();
        for (ServerPolicy.Rule r : candidate.rules) {
            if (r == null || r.key == null || !r.key.matches("[A-Za-z0-9_.-]{1,128}") || r.mode == null) {
                throw new IllegalArgumentException("invalid rule");
            }
            // Scope fields are checked for every rule, including ones this version cannot apply.
            if (r.reason != null && r.reason.length() > 256) throw new IllegalArgumentException("reason too long");
            if (r.dimension != null && (r.dimension.length() > 128 || !ServerPlatform.isValidIdentifier(r.dimension))) {
                throw new IllegalArgumentException("invalid dimension");
            }
            if (r.player != null) r.player = UUID.fromString(r.player).toString();
            if (r.permission != null && (r.permission.length() > 128 || permissionNode(r.permission) == null)) {
                throw new IllegalArgumentException("unknown boolean permission");
            }
            // Unknown keys or modes (e.g. from a newer version) are kept on disk but never applied or sent to players.
            if (!applicable(r)) {
                LOG.debug("Keeping inapplicable policy rule: {} / {}", r.key, r.mode);
                continue;
            }
            String error = ServerPolicyValidator.validateRule(r, SETTINGS, true, true);
            if (error != null) throw new IllegalArgumentException(error);
            if ("limit".equals(r.mode)) limits.add(r);
        }
        MapSettings.validateIntersections(limits);
    }

    PermissionNode<Boolean> permissionNode(String name) {
        Map<String, PermissionNode<Boolean>> nodes = permissionNodes;
        if (nodes == null) {
            synchronized (this) {
                nodes = permissionNodes;
                if (nodes == null) {
                    nodes = Map.copyOf(permissionNodesSupplier.get());
                    permissionNodes = nodes;
                }
            }
        }
        return nodes.get(name);
    }

    static boolean applicable(ServerPolicy.Rule r) {
        return ServerPolicyValidator.isApplicable(r, SETTINGS);
    }

    static boolean teamDisabled(ServerPolicy effective, String dimension) {
        ServerPolicy.Rule force = null;
        int forceRank = -1, limitRank = -1;
        List<ServerPolicy.Rule> limits = new ArrayList<>();
        for (ServerPolicy.Rule rule : effective.rules) {
            if (!rule.key.equals("player.teamPositions")) continue;
            if (rule.dimension != null && !rule.dimension.equals(dimension)) continue;
            int rank = (rule.player != null ? 4 : rule.permission != null ? 2 : 0) + (rule.dimension != null ? 1 : 0);
            if (rule.mode.equals("force") && rank > forceRank) { force = rule; forceRank = rank; }
            if (rule.mode.equals("limit")) {
                if (rank > limitRank) { limits.clear(); limitRank = rank; }
                if (rank == limitRank) limits.add(rule);
            }
        }
        if (force != null) return Boolean.FALSE.equals(force.value);
        return limits.stream().anyMatch(r -> r.allowed != null && !r.allowed.contains(Boolean.TRUE));
    }
}
