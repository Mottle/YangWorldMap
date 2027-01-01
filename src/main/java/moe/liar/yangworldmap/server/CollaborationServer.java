package moe.liar.yangworldmap.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import moe.liar.yangworldmap.YangWorldMap;
import moe.liar.yangworldmap.config.ServerPolicy;
import moe.liar.yangworldmap.network.CollaborationMessages;
import moe.liar.yangworldmap.network.CollaborationMessages.ChunkActionRequest;
import moe.liar.yangworldmap.network.CollaborationMessages.ChunkActionResult;
import moe.liar.yangworldmap.network.Network;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.scores.PlayerTeam;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.server.permission.events.PermissionGatherEvent;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;
import net.neoforged.neoforge.server.permission.nodes.PermissionTypes;
import org.slf4j.Logger;

/**
 * Server-side collaboration coordinator.
 * Compatible with both standard NeoForge single-thread servers and Aleph0 regionized/sharded servers:
 * player/entity state is read only on the owning region thread and published as immutable snapshots,
 * while global team aggregation, policy persistence, and chunk forceload run on the Global thread.
 */
public final class CollaborationServer {
    static final long RATE_LIMIT_NANOS = 250_000_000L;
    static final long UNSET_NANOS = Long.MIN_VALUE;
    private static final long ORPHAN_GRACE_TICKS = 200L;

    private static final Logger LOG = YangWorldMap.LOGGER;
    private static final Gson GSON = new Gson();
    private static final Gson IDENTITY_GSON = new GsonBuilder().serializeNulls().create();
    private static final PermissionNode<Boolean> ADMIN = new PermissionNode<>("yangworldmap", "policy.admin", PermissionTypes.BOOLEAN,
        (p, id, c) -> p != null && level(p, PermissionLevel.ADMINS));
    private static final PermissionNode<Boolean> TEAM = new PermissionNode<>("yangworldmap", "team.view", PermissionTypes.BOOLEAN,
        (p, id, c) -> true);
    private static final PermissionNode<Boolean> BYPASS = new PermissionNode<>("yangworldmap", "policy.bypass", PermissionTypes.BOOLEAN,
        (p, id, c) -> false);

    private static final Object LIFECYCLE_LOCK = new Object();
    private static final ServerPolicyStore POLICY_STORE = new ServerPolicyStore();
    private static final ServerLayerStore LAYER_STORE = new ServerLayerStore();
    private static final ConcurrentHashMap<UUID, PlayerTracker> PLAYERS = new ConcurrentHashMap<>();
    private static final AtomicLong SEQUENCE = new AtomicLong();
    private static final AtomicLong TICKS = new AtomicLong();

    private static volatile MinecraftServer server;
    private static volatile ChunkActionHandler chunkActionHandler;

    private CollaborationServer() {}

    public record PublicPoint(String id, String name, String dimension, double x, double y, double z, int color) {}
    /** Bounding box in block coordinates, exposed only by an explicit server-side provider. */
    public record Claim(String id, String dimension, int minX, int minZ, int maxX, int maxZ, String label, int color) {}
    public record TeamPosition(UUID id, String name, String dimension, double x, double y, double z, long expiresAt) {}
    @FunctionalInterface public interface ChunkActionHandler { ChunkActionResult handle(ServerPlayer player, ChunkActionRequest request); }

    private record PermissionSnapshot(long refreshed, ConcurrentHashMap<String, Boolean> values) {}
    private record PlayerContext(long version, String dimension, long refreshed, Set<String> permissions,
                                 boolean admin, boolean team, int operatorLevel, ServerPolicy effective,
                                 boolean teamDisabled, ServerPolicy serverPolicy) {}
    record PlayerState(UUID id, String name, String dimension, String teamName,
                       double x, double y, double z, boolean hidden, boolean teamAllowed) {}
    private record ActivePlayer(ServerPlayer player, PlayerTracker tracker, PlayerState state) {}

    static final class PlayerTracker {
        final Object connection;
        volatile boolean negotiated;
        volatile Set<String> capabilities = Set.of();
        volatile PlayerContext context;
        volatile PermissionSnapshot permissions;
        volatile PlayerState state;
        volatile List<UUID> lastTeamMembers;
        volatile long missingSinceTick = -1L;
        final AtomicLong lastHelloNanos = new AtomicLong(UNSET_NANOS);
        final AtomicLong lastRequestNanos = new AtomicLong(UNSET_NANOS);

        PlayerTracker(Object connection) {
            this.connection = connection;
        }
    }

    public static String runtimeMode() {
        return ServerPlatform.isAleph0() ? "Aleph0 (regionized)" : "NeoForge";
    }

    /** Register on NeoForge's game event bus (not the mod bus). */
    public static void register(IEventBus bus) {
        bus.addListener(CollaborationServer::permissions);
        bus.addListener(CollaborationServer::login);
        bus.addListener(CollaborationServer::logout);
        bus.addListener((PlayerEvent.PlayerRespawnEvent e) -> resetPlayerContext(e.getEntity()));
        bus.addListener((PlayerEvent.PlayerChangedDimensionEvent e) -> resetPlayerContext(e.getEntity()));
        bus.addListener(CollaborationServer::playerTick);
        bus.addListener(CollaborationServer::serverTick);
        bus.addListener(CollaborationServer::stopped);
        bus.addListener(CollaborationServer::started);
        bus.addListener(CollaborationServer::commands);
    }

    private static boolean level(ServerPlayer p, PermissionLevel level) {
        return ServerPlatform.hasCommandLevel(p, level);
    }

    private static void permissions(PermissionGatherEvent.Nodes e) {
        e.addNodes(ADMIN, TEAM, BYPASS);
    }

    private static void login(PlayerEvent.PlayerLoggedInEvent e) {
        if (!(e.getEntity() instanceof ServerPlayer p) || p.connection == null) return;
        ensureServer(p.level().getServer());
        PlayerTracker tracker = new PlayerTracker(p.connection);
        PLAYERS.put(p.getUUID(), tracker);
        if (!ServerPlatform.isInTransit(p)) {
            publishState(p, tracker, context(p, tracker));
        }
        if (ServerPlatform.hasBothChannels(p)) {
            ServerPlatform.sendToPlayer(p, new Network.Clientbound("hello", Network.hello()));
        }
    }

    private static void logout(PlayerEvent.PlayerLoggedOutEvent e) {
        if (!(e.getEntity() instanceof ServerPlayer p)) return;
        PlayerTracker tracker = PLAYERS.get(p.getUUID());
        if (tracker != null && tracker.connection == p.connection) {
            PLAYERS.remove(p.getUUID(), tracker);
        }
    }

    private static void resetPlayerContext(net.minecraft.world.entity.player.Player entity) {
        if (!(entity instanceof ServerPlayer p) || p.connection == null || ServerPlatform.isInTransit(p)) return;
        PlayerTracker tracker = trackerFor(p);
        if (tracker == null) return;
        tracker.context = null;
        tracker.permissions = null;
        PlayerContext current = context(p, tracker);
        publishState(p, tracker, current);
        if (tracker.negotiated) snapshot(p, tracker, current);
    }

    private static void playerTick(PlayerTickEvent.Post event) {
        if (!(event.getEntity() instanceof ServerPlayer p) || p.connection == null) return;
        MinecraftServer active = p.level().getServer();
        if (active == null || server != active || ServerPlatform.isInTransit(p)) return;
        PlayerTracker tracker = trackerFor(p);
        if (tracker == null) return;
        try {
            PlayerContext old = tracker.context;
            PlayerContext current = context(p, tracker);
            publishState(p, tracker, current);
            if (tracker.negotiated && contextChanged(old, current)) {
                snapshot(p, tracker, current);
            }
        } catch (RuntimeException ex) {
            if (TICKS.get() % 1200 == 1) LOG.error("YangWorldMap player tick failed for {}", p.getUUID(), ex);
        }
    }

    private static boolean contextChanged(PlayerContext old, PlayerContext current) {
        return old != current && (old == null
                || old.version() != current.version()
                || !old.dimension().equals(current.dimension())
                || old.admin() != current.admin()
                || old.operatorLevel() != current.operatorLevel()
                || !old.permissions().equals(current.permissions())
                || !old.effective().rules.equals(current.effective().rules));
    }

    private static void publishState(ServerPlayer p, PlayerTracker tracker, PlayerContext current) {
        PlayerTeam team = p.getTeam();
        tracker.state = new PlayerState(
                p.getUUID(), ServerPlatform.playerName(p), current.dimension(),
                team == null ? null : team.getName(),
                p.getX(), p.getY(), p.getZ(),
                p.isShiftKeyDown() || p.isInvisible(),
                current.team() && !current.teamDisabled());
        tracker.missingSinceTick = -1L;
    }

    private static PlayerTracker trackerFor(ServerPlayer p) {
        if (p.connection == null) return null;
        PlayerTracker tracker = PLAYERS.get(p.getUUID());
        return tracker != null && tracker.connection == p.connection ? tracker : null;
    }

    private static boolean inSession(ServerPlayer p) {
        PlayerTracker tracker = trackerFor(p);
        return tracker != null && tracker.negotiated;
    }

    static boolean tryAcquireRateLimit(AtomicLong lastNanos, long now, long intervalNanos) {
        while (true) {
            long prev = lastNanos.get();
            if (prev != UNSET_NANOS && now - prev < intervalNanos) return false;
            if (lastNanos.compareAndSet(prev, now)) return true;
        }
    }

    static List<TeamPosition> computeVisibleTeamPositions(PlayerState recipient, List<PlayerState> allStates, long expiry) {
        if (!recipient.teamAllowed() || recipient.teamName() == null) return List.of();
        List<TeamPosition> result = new ArrayList<>();
        for (PlayerState other : allStates) {
            if (!other.id().equals(recipient.id())
                    && !other.hidden()
                    && other.teamAllowed()
                    && recipient.teamName().equals(other.teamName())
                    && recipient.dimension().equals(other.dimension())) {
                result.add(new TeamPosition(other.id(), other.name(), other.dimension(), other.x(), other.y(), other.z(), expiry));
            }
        }
        return result;
    }

    private static void started(ServerStartedEvent e) {
        ensureServer(e.getServer());
    }

    private static void stopped(ServerStoppedEvent e) {
        synchronized (LIFECYCLE_LOCK) {
            if (server == e.getServer()) {
                server = null;
                PLAYERS.clear();
                POLICY_STORE.reset();
                LAYER_STORE.reset();
            }
        }
    }

    private static void ensureServer(MinecraftServer current) {
        if (current == null || server == current) return;
        synchronized (LIFECYCLE_LOCK) {
            if (server == current) return;
            PLAYERS.clear();
            TICKS.set(0);
            POLICY_STORE.init();
            LAYER_STORE.init(current);
            // Publish active server reference only after all initial state is ready.
            server = current;
        }
    }

    private static PermissionSnapshot permissionSnapshot(PlayerTracker tracker, long currentTick) {
        PermissionSnapshot snapshot = tracker.permissions;
        if (snapshot == null || currentTick - snapshot.refreshed() >= 20) {
            snapshot = new PermissionSnapshot(currentTick, new ConcurrentHashMap<>());
            tracker.permissions = snapshot;
        }
        return snapshot;
    }

    private static boolean permission(ServerPlayer p, PermissionSnapshot snapshot, PermissionNode<Boolean> node) {
        return snapshot.values().computeIfAbsent(node.getNodeName(), ignored -> ServerPlatform.hasPermission(p, node));
    }

    private static boolean admin(ServerPlayer p, PlayerTracker tracker) {
        return level(p, PermissionLevel.ADMINS) || permission(p, permissionSnapshot(tracker, TICKS.get()), ADMIN);
    }

    private static boolean hasPermission(ServerPlayer player, PermissionSnapshot permSnap, String name) {
        PermissionNode<Boolean> node = POLICY_STORE.permissionNode(name);
        return node != null && permission(player, permSnap, node);
    }

    private static boolean canSend(ServerPlayer p, PlayerTracker tracker, String kind) {
        String capability = Network.capabilityFor(kind);
        return capability != null
                && tracker != null
                && tracker.negotiated
                && tracker.connection == p.connection
                && tracker.capabilities.contains(capability)
                && ServerPlatform.hasClientChannel(p);
    }

    private static void send(ServerPlayer p, PlayerTracker tracker, String kind, Object data) {
        sendRaw(p, tracker, kind, GSON.toJson(data));
    }

    private static void sendRaw(ServerPlayer p, PlayerTracker tracker, String kind, String json) {
        if (!canSend(p, tracker, kind)) return;
        if (json.length() > Network.MAX_JSON) throw new IllegalArgumentException("collaboration payload exceeds limit");
        ServerPlatform.sendToPlayer(p, new Network.Clientbound(kind, json));
    }

    /**
     * Filters server policy for one player while retaining dimension-scoped rules for all dimensions,
     * so clients enforce restrictions when browsing or teleporting across dimensions.
     */
    static ServerPolicy filterPolicyForPlayer(ServerPolicy currentPolicy, UUID playerId,
                                              Set<String> permissions, boolean exempt) {
        ServerPolicy result = new ServerPolicy();
        result.version = currentPolicy.version;
        result.exemptOperators = false;
        String idString = playerId.toString();
        for (ServerPolicy.Rule rule : currentPolicy.rules) {
            if (!ServerPolicyStore.applicable(rule)) continue;
            if (rule.player != null && !rule.player.equalsIgnoreCase(idString)) continue;
            if (rule.permission != null && !permissions.contains(rule.permission)) continue;
            if (exempt && (rule.mode.equals("force") || rule.mode.equals("limit"))) continue;
            result.rules.add(rule);
        }
        return result;
    }

    private static PlayerContext context(ServerPlayer p, PlayerTracker tracker) {
        long currentTick = TICKS.get();
        ServerPolicy currentPolicy = POLICY_STORE.current();
        String dimension = ServerPlatform.dimensionId(p);
        PlayerContext old = tracker.context;
        if (old != null
                && old.version() == currentPolicy.version
                && old.dimension().equals(dimension)
                && currentTick - old.refreshed() < 20) {
            return old;
        }
        PermissionSnapshot permSnap = permissionSnapshot(tracker, currentTick);
        Set<String> permissions = new HashSet<>();
        boolean isAdmin = level(p, PermissionLevel.ADMINS) || permission(p, permSnap, ADMIN);
        boolean team = permission(p, permSnap, TEAM);
        boolean bypass = permission(p, permSnap, BYPASS);
        if (isAdmin) permissions.add(ADMIN.getNodeName());
        if (team) permissions.add(TEAM.getNodeName());
        if (bypass) permissions.add(BYPASS.getNodeName());
        Set<String> checked = new HashSet<>(List.of(ADMIN.getNodeName(), TEAM.getNodeName(), BYPASS.getNodeName()));
        for (ServerPolicy.Rule rule : currentPolicy.rules) {
            if (rule.permission != null && checked.add(rule.permission) && hasPermission(p, permSnap, rule.permission)) {
                permissions.add(rule.permission);
            }
        }
        boolean exempt = (currentPolicy.exemptOperators && level(p, PermissionLevel.GAMEMASTERS)) || bypass;
        ServerPolicy result = filterPolicyForPlayer(currentPolicy, p.getUUID(), permissions, exempt);
        PlayerContext next = new PlayerContext(
                currentPolicy.version, dimension, permSnap.refreshed(), Set.copyOf(permissions),
                isAdmin, team, ServerPlatform.operatorLevel(p), result,
                ServerPolicyStore.teamDisabled(result, dimension), currentPolicy);
        tracker.context = next;
        return next;
    }

    private static void clearCachedContexts() {
        for (PlayerTracker tracker : PLAYERS.values()) {
            tracker.context = null;
        }
    }

    private static void refreshAndSnapshot(ServerPlayer p, PlayerTracker tracker) {
        PlayerContext c = context(p, tracker);
        publishState(p, tracker, c);
        snapshot(p, tracker, c);
    }

    private static void snapshot(ServerPlayer p, PlayerTracker tracker, PlayerContext c) {
        sendIdentity(p, tracker, c);
        send(p, tracker, "policy_snapshot", c.effective());
        if (c.admin()) send(p, tracker, "admin_policy", c.serverPolicy());
        sendItems(p, tracker, "public_points_page",
                LAYER_STORE.points().stream().filter(x -> x.dimension().equals(c.dimension())).toList());
        sendItems(p, tracker, "claims_page", LAYER_STORE.claims(c.dimension()));
    }

    private static void sendIdentity(ServerPlayer p, PlayerTracker tracker, PlayerContext c) {
        List<String> permissions = new ArrayList<>(c.permissions());
        Collections.sort(permissions);
        sendRaw(p, tracker, "identity", IDENTITY_GSON.toJson(new CollaborationMessages.IdentityPayload(
                LAYER_STORE.worldId(), c.dimension(), p.getUUID().toString(),
                permissions, c.operatorLevel(), c.admin(), chunkActionHandler != null)));
    }

    private static void runForSession(ServerPlayer p, MinecraftServer active,
                                      BiConsumer<ServerPlayer, PlayerTracker> action) {
        ServerPlatform.runFor(p, live -> {
            if (server != active) return;
            PlayerTracker tracker = trackerFor(live);
            if (tracker != null && tracker.negotiated) {
                action.accept(live, tracker);
            }
        });
    }

    private static void forEachSessionPlayer(MinecraftServer active,
                                             BiConsumer<ServerPlayer, PlayerTracker> action) {
        if (active == null) return;
        for (ServerPlayer p : active.getPlayerList().getPlayers()) {
            if (p.connection != null && inSession(p)) {
                runForSession(p, active, action);
            }
        }
    }

    private static void broadcastPolicy(MinecraftServer active) {
        clearCachedContexts();
        forEachSessionPlayer(active, CollaborationServer::refreshAndSnapshot);
    }

    /** Install an external chunk claim/forceload integration handler for right-click map actions. */
    public static void setChunkActionHandler(ChunkActionHandler handler) {
        chunkActionHandler = handler;
        MinecraftServer active = server;
        if (active == null) return;
        ServerPlatform.runGlobal(active, () -> {
            if (server == active) {
                forEachSessionPlayer(active, (live, tracker) -> sendIdentity(live, tracker, context(live, tracker)));
            }
        });
    }

    public static void receive(ServerPlayer p, Network.Serverbound packet) {
        if (p.connection == null) return;
        MinecraftServer active = p.level().getServer();
        ensureServer(active);
        long now = System.nanoTime();
        if (packet.kind().equals("hello")) {
            PlayerTracker tracker = PLAYERS.compute(p.getUUID(), (id, existing) ->
                    existing != null && existing.connection == p.connection ? existing : new PlayerTracker(p.connection));
            if (tracker.negotiated || !tryAcquireRateLimit(tracker.lastHelloNanos, now, RATE_LIMIT_NANOS)) return;
            Set<String> common = Network.negotiate(packet.json());
            if (common != null && ServerPlatform.hasClientChannel(p)) {
                tracker.capabilities = common;
                tracker.negotiated = true;
                refreshAndSnapshot(p, tracker);
            }
            return;
        }
        PlayerTracker tracker = trackerFor(p);
        if (tracker == null || !tracker.negotiated) return;
        String capability = Network.capabilityFor(packet.kind());
        if (capability == null || !tracker.capabilities.contains(capability)) return;
        if (!tryAcquireRateLimit(tracker.lastRequestNanos, now, RATE_LIMIT_NANOS)) {
            if (packet.kind().equals("update_policy") && admin(p, tracker)) {
                send(p, tracker, "policy_error", "Policy not saved: too many requests, try again");
            } else if (packet.kind().equals("chunk_action")) {
                send(p, tracker, "chunk_action_result", new ChunkActionResult(false, "", "Too many requests, try again"));
            }
            return;
        }
        switch (packet.kind()) {
            case "request_policy" -> refreshAndSnapshot(p, tracker);
            case "chunk_action" -> handleChunkAction(p, tracker, active, packet.json());
            case "update_policy" -> {
                if (admin(p, tracker)) handlePolicyUpdate(p, active, packet.json());
            }
            default -> {}
        }
    }

    private static void handlePolicyUpdate(ServerPlayer p, MinecraftServer active, String json) {
        ServerPlatform.runGlobal(active, () -> {
            if (server != active) return;
            ServerPolicyStore.UpdateResult result = POLICY_STORE.applyClientUpdate(json);
            if (result.updated()) {
                broadcastPolicy(active);
            } else if (result.versionMismatch()) {
                runForSession(p, active, (live, liveTracker) -> {
                    send(live, liveTracker, "policy_error", result.error());
                    refreshAndSnapshot(live, liveTracker);
                });
            } else if (result.error() != null) {
                runForSession(p, active, (live, liveTracker) -> send(live, liveTracker, "policy_error", result.error()));
            }
        });
    }

    /** Requires an active tick thread (Global or region tick on Aleph0; server thread on NeoForge). */
    private static MinecraftServer requireTickThread() {
        MinecraftServer active = server;
        if (active == null) throw new IllegalStateException("collaboration server has not started");
        if (!ServerPlatform.isTickThread(active)) {
            throw new IllegalStateException("collaboration data must be changed on a server tick thread");
        }
        return active;
    }

    /** Replace the explicitly public server-owned points; private client data is never accepted. */
    public static void setPublicPoints(Collection<PublicPoint> incoming) {
        MinecraftServer active = requireTickThread();
        List<PublicPoint> copy = LAYER_STORE.setPublicPoints(active, incoming);
        forEachSessionPlayer(active, (p, tracker) -> {
            String dim = ServerPlatform.dimensionId(p);
            sendItems(p, tracker, "public_points_page", copy.stream().filter(x -> x.dimension().equals(dim)).toList());
        });
    }

    /** Publish a dimension's visible claim layer, supplied by a server-side integration. */
    public static void setClaims(String dimension, Collection<Claim> claims) {
        MinecraftServer active = requireTickThread();
        List<Claim> copy = LAYER_STORE.setClaims(dimension, claims);
        forEachSessionPlayer(active, (p, tracker) -> {
            if (dimension.equals(ServerPlatform.dimensionId(p))) {
                sendItems(p, tracker, "claims_page", copy);
            }
        });
    }

    private static void handleChunkAction(ServerPlayer p, PlayerTracker tracker, MinecraftServer active, String json) {
        try {
            ChunkActionRequest req = GSON.fromJson(json, ChunkActionRequest.class);
            if (req == null || req.action() == null || !Set.of("claim", "unclaim", "forceload", "unforceload").contains(req.action())
                    || !ServerPlatform.isValidIdentifier(req.dimension())
                    || req.minChunkX() < -1_875_000 || req.maxChunkX() > 1_875_000
                    || req.minChunkZ() < -1_875_000 || req.maxChunkZ() > 1_875_000
                    || req.minChunkX() > req.maxChunkX() || req.minChunkZ() > req.maxChunkZ()) {
                send(p, tracker, "chunk_action_result", new ChunkActionResult(false, "", "Invalid chunk action request"));
                return;
            }
            long dx = (long) req.maxChunkX() - req.minChunkX() + 1L;
            long dz = (long) req.maxChunkZ() - req.minChunkZ() + 1L;
            if (dx <= 0 || dz <= 0 || dx > 256 || dz > 256 || dx * dz > 256) {
                send(p, tracker, "chunk_action_result", new ChunkActionResult(false, req.action(), "Selection too large"));
                return;
            }
            long count = dx * dz;
            ChunkActionHandler handler = chunkActionHandler;
            if (handler != null) {
                ChunkActionResult result = handler.handle(p, req);
                send(p, tracker, "chunk_action_result", result != null ? result : new ChunkActionResult(false, req.action(), "No result"));
                return;
            }
            if (req.action().equals("forceload") || req.action().equals("unforceload")) {
                if (!level(p, PermissionLevel.GAMEMASTERS)) {
                    send(p, tracker, "chunk_action_result", new ChunkActionResult(false, req.action(), "Insufficient permission"));
                    return;
                }
                if (count > 64) {
                    send(p, tracker, "chunk_action_result", new ChunkActionResult(false, req.action(), "Selection too large"));
                    return;
                }
                boolean forced = req.action().equals("forceload");
                ServerPlatform.runGlobal(active, () -> {
                    if (server != active) return;
                    ChunkActionResult result;
                    try {
                        var target = ServerPlatform.findLevel(active, req.dimension());
                        if (target == null) {
                            result = new ChunkActionResult(false, req.action(), "Unknown dimension");
                        } else {
                            ServerPlatform.setChunksForced(target, req.minChunkX(), req.minChunkZ(), dx, dz, forced);
                            result = new ChunkActionResult(true, req.action(), count + " chunk(s)");
                        }
                    } catch (RuntimeException ex) {
                        LOG.warn("Chunk forceload action failed in {}", req.dimension(), ex);
                        result = new ChunkActionResult(false, req.action(), "Chunk action failed");
                    }
                    ChunkActionResult finalResult = result;
                    runForSession(p, active, (live, liveTracker) -> send(live, liveTracker, "chunk_action_result", finalResult));
                });
                return;
            }
            send(p, tracker, "chunk_action_result", new ChunkActionResult(false, req.action(), "No claim provider installed on server"));
        } catch (RuntimeException ex) {
            LOG.warn("Chunk action failed for {}", ServerPlatform.playerName(p), ex);
            send(p, tracker, "chunk_action_result", new ChunkActionResult(false, "", "Chunk action failed"));
        }
    }

    private static void serverTick(ServerTickEvent.Post event) {
        MinecraftServer active = event.getServer();
        if (server != active) return;
        try {
            tickTeamSnapshots(active);
        } catch (RuntimeException ex) {
            if (TICKS.get() % 1200 == 1) LOG.error("YangWorldMap collaboration tick failed", ex);
        }
    }

    private static void tickTeamSnapshots(MinecraftServer active) {
        long tick = TICKS.incrementAndGet();
        var playerList = active.getPlayerList();
        List<ServerPlayer> online = playerList.getPlayers();
        List<ActivePlayer> activePlayers = new ArrayList<>(online.size());
        List<PlayerState> allStates = new ArrayList<>(online.size());

        for (ServerPlayer p : online) {
            if (p.connection == null || ServerPlatform.isInTransit(p)) continue;
            PlayerTracker tracker = trackerFor(p);
            if (tracker == null || tracker.state == null) continue;
            activePlayers.add(new ActivePlayer(p, tracker, tracker.state));
            allStates.add(tracker.state);
        }

        // Prune orphaned trackers that are absent from the player list beyond the grace period.
        for (Map.Entry<UUID, PlayerTracker> entry : PLAYERS.entrySet()) {
            if (playerList.getPlayer(entry.getKey()) == null) {
                PlayerTracker tracker = entry.getValue();
                long since = tracker.missingSinceTick;
                if (since < 0L) tracker.missingSinceTick = tick;
                else if (tick - since >= ORPHAN_GRACE_TICKS) PLAYERS.remove(entry.getKey(), tracker);
            }
        }

        long expiry = System.currentTimeMillis() + 15000;
        Map<UUID, String> serializedPositions = new HashMap<>();
        for (ActivePlayer recipient : activePlayers) {
            PlayerTracker tracker = recipient.tracker();
            if (!tracker.negotiated) continue;
            List<TeamPosition> positions = computeVisibleTeamPositions(recipient.state(), allStates, expiry);
            List<UUID> members = positions.stream().map(TeamPosition::id).toList();
            List<UUID> previous = tracker.lastTeamMembers;
            tracker.lastTeamMembers = members;
            if (!Objects.equals(previous, members) || tick % 20 == 0) {
                List<String> pages = buildTeamPages(positions, serializedPositions, tick);
                runForSession(recipient.player(), active, (live, liveTracker) -> {
                    if (liveTracker == tracker) {
                        for (String page : pages) sendRaw(live, liveTracker, "team_page", page);
                    }
                });
            }
        }
    }

    private static List<String> buildTeamPages(List<TeamPosition> positions, Map<UUID, String> serializedPositions, long tick) {
        List<String> serialized = positions.stream()
                .map(position -> serializedPositions.computeIfAbsent(position.id(), ignored -> GSON.toJson(position)))
                .toList();
        return JsonPages.pages(serialized, tick, "positions", Network.MAX_JSON);
    }

    private static void sendItems(ServerPlayer recipient, PlayerTracker tracker, String kind, List<?> items) {
        Set<String> capabilities = tracker.capabilities;
        if (!capabilities.contains(kind)) {
            String legacy = kind.equals("public_points_page") ? "public_points" : kind.equals("claims_page") ? "claims" : null;
            if (legacy == null || !capabilities.contains(legacy)) return;
            List<String> serialized = items.stream().map(GSON::toJson).toList();
            String json = JsonPages.legacy(serialized, Network.MAX_JSON);
            long fullLength = 2L + Math.max(0, serialized.size() - 1) + serialized.stream().mapToLong(String::length).sum();
            if (json.length() < fullLength) LOG.debug("Legacy client layer is limited by its unpaged protocol: {}", legacy);
            sendRaw(recipient, tracker, legacy, json);
            return;
        }
        List<String> serialized = items.stream().map(GSON::toJson).toList();
        for (String page : JsonPages.pages(serialized, SEQUENCE.incrementAndGet(), "items", Network.MAX_JSON)) {
            sendRaw(recipient, tracker, kind, page);
        }
    }

    private static boolean isCommandAdmin(CommandSourceStack src) {
        if (src.getEntity() instanceof ServerPlayer p) {
            PlayerTracker tracker = trackerFor(p);
            return tracker != null ? admin(p, tracker) : (level(p, PermissionLevel.ADMINS) || ServerPlatform.hasPermission(p, ADMIN));
        }
        return ServerPlatform.hasCommandLevel(src, PermissionLevel.ADMINS);
    }

    private static void commands(RegisterCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("yangworldmap").then(Commands.literal("policy")
            .requires(CollaborationServer::isCommandAdmin)
            .then(Commands.literal("reload").executes(ctx -> ServerPlatform.dispatchGlobalCommand(ctx.getSource(), src -> {
                MinecraftServer active = src.getServer();
                ensureServer(active);
                ServerPolicyStore.ReloadResult result = POLICY_STORE.reload();
                if (!result.ok()) {
                    src.sendFailure(Component.literal(result.error() != null ? result.error() : "Failed to reload policy"));
                    return 0;
                }
                broadcastPolicy(active);
                src.sendSuccess(() -> Component.literal("Policy reloaded"), true);
                return 1;
            })))
            .then(Commands.literal("get")
                .executes(ctx -> ServerPlatform.dispatchGlobalCommand(ctx.getSource(), src -> {
                    ensureServer(src.getServer());
                    ServerPolicy current = POLICY_STORE.current();
                    String idErr = LAYER_STORE.worldIdError();
                    String polErr = POLICY_STORE.lastError();
                    String summary = "version=" + current.version
                            + " op_exempt=" + current.exemptOperators
                            + " rules=" + GSON.toJson(current.rules)
                            + (idErr == null ? "" : "\nIdentity error: " + idErr)
                            + (polErr == null ? "" : "\nPolicy error: " + polErr);
                    src.sendSuccess(() -> Component.literal(summary), false);
                    return 1;
                }))
                .then(Commands.argument("key", StringArgumentType.word()).executes(ctx -> {
                    String key = StringArgumentType.getString(ctx, "key");
                    return ServerPlatform.dispatchGlobalCommand(ctx.getSource(), src -> {
                        ensureServer(src.getServer());
                        String json = GSON.toJson(POLICY_STORE.current().rules.stream().filter(r -> key.equals(r.key)).toList());
                        String idErr = LAYER_STORE.worldIdError();
                        String polErr = POLICY_STORE.lastError();
                        src.sendSuccess(() -> Component.literal(json
                                + (idErr == null ? "" : "\nIdentity error: " + idErr)
                                + (polErr == null ? "" : "\nPolicy error: " + polErr)), false);
                        return 1;
                    });
                })))
            .then(Commands.literal("set").then(Commands.argument("key", StringArgumentType.word()).then(Commands.argument("rule_json", StringArgumentType.greedyString()).executes(ctx -> {
                String key = StringArgumentType.getString(ctx, "key");
                String ruleJson = StringArgumentType.getString(ctx, "rule_json");
                return ServerPlatform.dispatchGlobalCommand(ctx.getSource(), src -> {
                    MinecraftServer active = src.getServer();
                    ensureServer(active);
                    try {
                        POLICY_STORE.upsertRule(key, ruleJson);
                        broadcastPolicy(active);
                        src.sendSuccess(() -> Component.literal("Policy updated"), true);
                        return 1;
                    } catch (RuntimeException ex) {
                        src.sendFailure(Component.literal("Invalid policy: " + ex.getMessage()));
                        return 0;
                    }
                });
            }))))
            .then(Commands.literal("remove").then(Commands.argument("key", StringArgumentType.word()).executes(ctx -> {
                String key = StringArgumentType.getString(ctx, "key");
                return ServerPlatform.dispatchGlobalCommand(ctx.getSource(), src -> {
                    MinecraftServer active = src.getServer();
                    ensureServer(active);
                    try {
                        int removed = POLICY_STORE.removeRulesByKey(key);
                        if (removed == 0) {
                            src.sendFailure(Component.literal("No policy rules found for key: " + key));
                            return 0;
                        }
                        broadcastPolicy(active);
                        src.sendSuccess(() -> Component.literal("Removed " + removed + " rule(s) for " + key), true);
                        return removed;
                    } catch (RuntimeException ex) {
                        src.sendFailure(Component.literal("Failed to remove policy rule: " + ex.getMessage()));
                        return 0;
                    }
                });
            })))
            .then(Commands.literal("clear").executes(ctx -> ServerPlatform.dispatchGlobalCommand(ctx.getSource(), src -> {
                MinecraftServer active = src.getServer();
                ensureServer(active);
                try {
                    int removed = POLICY_STORE.clearRules();
                    if (removed > 0) broadcastPolicy(active);
                    src.sendSuccess(() -> Component.literal("Cleared " + removed + " policy rule(s)"), true);
                    return 1;
                } catch (RuntimeException ex) {
                    src.sendFailure(Component.literal("Failed to clear policy: " + ex.getMessage()));
                    return 0;
                }
            })))
            .then(Commands.literal("op_exempt").then(Commands.argument("enabled", BoolArgumentType.bool()).executes(ctx -> {
                boolean enabled = BoolArgumentType.getBool(ctx, "enabled");
                return ServerPlatform.dispatchGlobalCommand(ctx.getSource(), src -> {
                    MinecraftServer active = src.getServer();
                    ensureServer(active);
                    try {
                        POLICY_STORE.setExemptOperators(enabled);
                        broadcastPolicy(active);
                        src.sendSuccess(() -> Component.literal("Policy op_exempt set to " + enabled), true);
                        return 1;
                    } catch (RuntimeException ex) {
                        src.sendFailure(Component.literal("Failed to update op_exempt: " + ex.getMessage()));
                        return 0;
                    }
                });
            })))));
    }
}
