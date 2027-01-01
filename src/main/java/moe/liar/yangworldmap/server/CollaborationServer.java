package moe.liar.yangworldmap.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.StringArgumentType;
import moe.liar.yangworldmap.config.ServerPolicy;
import moe.liar.yangworldmap.network.CollaborationMessages;
import moe.liar.yangworldmap.network.CollaborationMessages.ChunkActionRequest;
import moe.liar.yangworldmap.network.CollaborationMessages.ChunkActionResult;
import moe.liar.yangworldmap.network.Network;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionLevel;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.server.permission.events.PermissionGatherEvent;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;
import net.neoforged.neoforge.server.permission.nodes.PermissionTypes;

import java.util.*;

/** Server-side collaboration. All public operations must run on the server thread. */
public final class CollaborationServer {
    private static final Gson GSON = new Gson();
    private static final Gson IDENTITY_GSON = new GsonBuilder().serializeNulls().create();
    private static final PermissionNode<Boolean> ADMIN = new PermissionNode<>("yangworldmap", "policy.admin", PermissionTypes.BOOLEAN,
        (p, id, c) -> p != null && level(p, PermissionLevel.ADMINS));
    private static final PermissionNode<Boolean> TEAM = new PermissionNode<>("yangworldmap", "team.view", PermissionTypes.BOOLEAN,
        (p, id, c) -> true);
    private static final PermissionNode<Boolean> BYPASS = new PermissionNode<>("yangworldmap", "policy.bypass", PermissionTypes.BOOLEAN,
        (p, id, c) -> false);
    /**
     * Negotiated sessions by player UUID, identified by the network connection. Respawning (death, leaving the End)
     * replaces the ServerPlayer object but keeps the connection, so the session survives; always act on the live
     * player from the player list, never on a stored one.
     */
    private static final Map<UUID, Object> SESSIONS = new HashMap<>();
    private static final Map<UUID, Set<String>> CAPABILITIES = new HashMap<>();
    private static final Map<UUID, PlayerContext> CONTEXTS = new HashMap<>();
    private static final Map<UUID, PermissionSnapshot> PERMISSIONS = new HashMap<>();
    private record PermissionSnapshot(long refreshed, Map<String, Boolean> values) {}
    private static final org.slf4j.Logger LOG = moe.liar.yangworldmap.YangWorldMap.LOGGER;
    private static final ServerPolicyStore POLICY_STORE = new ServerPolicyStore();
    private static final ServerLayerStore LAYER_STORE = new ServerLayerStore();
    private static long sequence;
    private static final Map<UUID, List<UUID>> TEAM_MEMBERS = new HashMap<>();
    private static final Map<UUID, Long> HELLO_TIMES = new HashMap<>();
    private static final Map<UUID, Long> REQUEST_TIMES = new HashMap<>();
    private static long ticks;
    private static volatile MinecraftServer server;
    private CollaborationServer() {}

    public record PublicPoint(String id, String name, String dimension, double x, double y, double z, int color) {}
    /** Bounding box in block coordinates, exposed only by an explicit server-side provider. */
    public record Claim(String id, String dimension, int minX, int minZ, int maxX, int maxZ, String label, int color) {}
    public record TeamPosition(UUID id, String name, String dimension, double x, double y, double z, long expiresAt) {}
    @FunctionalInterface public interface ChunkActionHandler { ChunkActionResult handle(ServerPlayer player, ChunkActionRequest request); }
    private static volatile ChunkActionHandler chunkActionHandler;
    private record PlayerContext(long version, String dimension, long refreshed, Set<String> permissions,
                                 boolean admin, boolean team, int operatorLevel, ServerPolicy effective, boolean teamDisabled) {}

    /** Register on NeoForge's game event bus (not the mod bus). */
    public static void register(IEventBus bus) {
        bus.addListener(CollaborationServer::permissions);
        bus.addListener(CollaborationServer::login);
        bus.addListener(CollaborationServer::logout);
        bus.addListener(CollaborationServer::dimension);
        bus.addListener(CollaborationServer::tick);
        bus.addListener(CollaborationServer::stopped);
        bus.addListener(CollaborationServer::started);
        bus.addListener(CollaborationServer::commands);
    }
    private static boolean level(ServerPlayer p, PermissionLevel level) {
        return ServerPlatform.hasCommandLevel(p, level);
    }
    private static void permissions(PermissionGatherEvent.Nodes e) { e.addNodes(ADMIN, TEAM, BYPASS); }
    private static void login(PlayerEvent.PlayerLoggedInEvent e) {
        if (!(e.getEntity() instanceof ServerPlayer p)) return;
        ensureServer(p.level().getServer());
        forget(p.getUUID());
        if (ServerPlatform.hasBothChannels(p))
            ServerPlatform.sendToPlayer(p, new Network.Clientbound("hello", Network.hello()));
    }
    private static void logout(PlayerEvent.PlayerLoggedOutEvent e) { forget(e.getEntity().getUUID()); }
    /** Drops every piece of per-player state. */
    private static void forget(UUID id) { SESSIONS.remove(id); CAPABILITIES.remove(id); CONTEXTS.remove(id); PERMISSIONS.remove(id); TEAM_MEMBERS.remove(id); HELLO_TIMES.remove(id); REQUEST_TIMES.remove(id); }
    private static void forgetAll() { SESSIONS.clear(); CAPABILITIES.clear(); CONTEXTS.clear(); PERMISSIONS.clear(); TEAM_MEMBERS.clear(); HELLO_TIMES.clear(); REQUEST_TIMES.clear(); }
    private static boolean inSession(ServerPlayer p) { return SESSIONS.get(p.getUUID()) == p.connection; }
    /** Live players with a negotiated session. */
    private static List<ServerPlayer> sessionPlayers() {
        return server == null ? List.of() : server.getPlayerList().getPlayers().stream().filter(CollaborationServer::inSession).toList();
    }
    private static void started(ServerStartedEvent e) { ensureServer(e.getServer()); }
    private static void stopped(ServerStoppedEvent e) {
        if (server == e.getServer()) { forgetAll(); POLICY_STORE.reset(); LAYER_STORE.reset(); server = null; }
    }
    private static void dimension(PlayerEvent.PlayerChangedDimensionEvent e) {
        if (e.getEntity() instanceof ServerPlayer p) { CONTEXTS.remove(p.getUUID()); PERMISSIONS.remove(p.getUUID()); if (inSession(p)) snapshot(p); }
    }
    private static void ensureServer(MinecraftServer current) {
        if (server == current) return;
        server = current; forgetAll(); ticks = 0;
        POLICY_STORE.init();
        LAYER_STORE.init(current);
    }
    private static boolean permission(ServerPlayer p, PermissionNode<Boolean> node) {
        PermissionSnapshot snapshot = PERMISSIONS.get(p.getUUID());
        if (snapshot == null || ticks - snapshot.refreshed() >= 20) {
            snapshot = new PermissionSnapshot(ticks, new HashMap<>());
            PERMISSIONS.put(p.getUUID(), snapshot);
        }
        return snapshot.values().computeIfAbsent(node.getNodeName(), ignored -> ServerPlatform.hasPermission(p, node));
    }
    private static boolean admin(ServerPlayer p) { return level(p, PermissionLevel.ADMINS) || permission(p, ADMIN); }
    private static boolean canSend(ServerPlayer p, String kind) {
        String capability = Network.capabilityFor(kind);
        return capability != null && CAPABILITIES.getOrDefault(p.getUUID(), Set.of()).contains(capability) && inSession(p) && ServerPlatform.hasClientChannel(p);
    }
    private static void send(ServerPlayer p, String kind, Object data) {
        sendRaw(p, kind, GSON.toJson(data));
    }
    private static void sendRaw(ServerPlayer p, String kind, String json) {
        if (!canSend(p, kind)) return;
        if (json.length() > Network.MAX_JSON) throw new IllegalArgumentException("collaboration payload exceeds limit");
        ServerPlatform.sendToPlayer(p, new Network.Clientbound(kind, json));
    }
    private static PlayerContext context(ServerPlayer p) {
        UUID id = p.getUUID();
        String dimension = ServerPlatform.dimensionId(p);
        ServerPolicy currentPolicy = POLICY_STORE.current();
        PlayerContext old = CONTEXTS.get(id);
        if (old != null && old.version() == currentPolicy.version && old.dimension().equals(dimension) && ticks - old.refreshed() < 20) return old;
        Set<String> permissions = new HashSet<>();
        boolean isAdmin = admin(p), team = permission(p, TEAM), bypass = permission(p, BYPASS);
        if (isAdmin) permissions.add(ADMIN.getNodeName());
        if (team) permissions.add(TEAM.getNodeName());
        if (bypass) permissions.add(BYPASS.getNodeName());
        Set<String> checked = new HashSet<>(List.of(ADMIN.getNodeName(), TEAM.getNodeName(), BYPASS.getNodeName()));
        for (ServerPolicy.Rule rule : currentPolicy.rules) {
            if (rule.permission != null && checked.add(rule.permission) && hasPermission(p, rule.permission)) permissions.add(rule.permission);
        }
        ServerPolicy result = new ServerPolicy(); result.version = currentPolicy.version; result.exemptOperators = false;
        boolean exempt = (currentPolicy.exemptOperators && level(p, PermissionLevel.GAMEMASTERS)) || bypass;
        for (ServerPolicy.Rule rule : currentPolicy.rules) {
            if (!ServerPolicyStore.applicable(rule)) continue;
            if (rule.dimension != null && !rule.dimension.equals(dimension)) continue;
            if (rule.player != null && !rule.player.equalsIgnoreCase(id.toString())) continue;
            if (rule.permission != null && !permissions.contains(rule.permission)) continue;
            if (exempt && (rule.mode.equals("force") || rule.mode.equals("limit"))) continue;
            result.rules.add(rule);
        }
        int operatorLevel = ServerPlatform.operatorLevel(p);
        PlayerContext next = new PlayerContext(currentPolicy.version, dimension, PERMISSIONS.get(id).refreshed(), Set.copyOf(permissions), isAdmin, team, operatorLevel, result, ServerPolicyStore.teamDisabled(result));
        CONTEXTS.put(id, next);
        return next;
    }
    private static void snapshot(ServerPlayer p) {
        PlayerContext c = context(p);
        sendIdentity(p, c);
        send(p, "policy_snapshot", c.effective());
        if (c.admin()) send(p, "admin_policy", POLICY_STORE.current());
        sendItems(p, "public_points_page", LAYER_STORE.points().stream().filter(x -> x.dimension().equals(c.dimension())).toList());
        sendItems(p, "claims_page", LAYER_STORE.claims(c.dimension()));
    }
    private static void sendIdentity(ServerPlayer p, PlayerContext c) {
        List<String> permissions = new ArrayList<>(c.permissions());
        Collections.sort(permissions);
        sendRaw(p, "identity", IDENTITY_GSON.toJson(new CollaborationMessages.IdentityPayload(
                LAYER_STORE.worldId(), c.dimension(), p.getUUID().toString(), permissions, c.operatorLevel(), c.admin(), chunkActionHandler != null)));
    }
    /** Install an external chunk claim/forceload integration handler for right-click map actions. */
    public static void setChunkActionHandler(ChunkActionHandler handler) {
        chunkActionHandler = handler;
        net.minecraft.server.MinecraftServer active = server;
        if (active == null) return;
        Runnable broadcast = () -> {
            if (server == active) for (ServerPlayer p : sessionPlayers()) sendIdentity(p, context(p));
        };
        if (active.isSameThread()) broadcast.run();
        else active.execute(broadcast);
    }
    public static void receive(ServerPlayer p, Network.Serverbound packet) {
        ensureServer(p.level().getServer());
        long now = System.nanoTime();
        if (packet.kind().equals("hello")) {
            Long lastHello = HELLO_TIMES.get(p.getUUID());
            if (inSession(p) || (lastHello != null && now - lastHello < 250_000_000L)) return;
            HELLO_TIMES.put(p.getUUID(), now);
            Set<String> common = Network.negotiate(packet.json());
            if (common != null && ServerPlatform.hasClientChannel(p)) {
                SESSIONS.put(p.getUUID(), p.connection); CAPABILITIES.put(p.getUUID(), common); snapshot(p);
            }
            return;
        }
        if (!inSession(p)) return;
        String capability = Network.capabilityFor(packet.kind());
        if (capability == null || !CAPABILITIES.getOrDefault(p.getUUID(), Set.of()).contains(capability)) return;
        Long last = REQUEST_TIMES.get(p.getUUID());
        boolean throttled = last != null && now - last < 250_000_000L;
        if (throttled) {
            // A dropped request must not look like success or stall silently.
            if (packet.kind().equals("update_policy") && admin(p)) send(p, "policy_error", "Policy not saved: too many requests, try again");
            else if (packet.kind().equals("chunk_action")) send(p, "chunk_action_result", new ChunkActionResult(false, "", "Too many requests, try again"));
            return;
        }
        REQUEST_TIMES.put(p.getUUID(), now);
        if (packet.kind().equals("request_policy")) { snapshot(p); return; }
        if (packet.kind().equals("chunk_action")) { handleChunkAction(p, packet.json()); return; }
        if (packet.kind().equals("update_policy") && admin(p)) {
            ServerPolicyStore.UpdateResult result = POLICY_STORE.applyClientUpdate(packet.json());
            if (result.updated()) {
                CONTEXTS.clear();
                broadcastPolicy();
            } else {
                send(p, "policy_error", result.error());
                if (result.versionMismatch()) snapshot(p);
            }
        }
    }
    private static boolean hasPermission(ServerPlayer player, String name) {
        PermissionNode<Boolean> node = POLICY_STORE.permissionNode(name);
        return node != null && permission(player, node);
    }
    private static void broadcastPolicy() {
        for (ServerPlayer p : sessionPlayers()) snapshot(p);
    }
    /** Replace the explicitly public server-owned points; private client data is never accepted. */
    /** Server thread only, after the server has started; earlier data would be discarded when it starts. */
    private static void requireServerThread() {
        if (server == null) throw new IllegalStateException("collaboration server has not started");
        if (!server.isSameThread()) throw new IllegalStateException("collaboration data must be changed on the server thread");
    }
    public static void setPublicPoints(Collection<PublicPoint> points) {
        requireServerThread();
        List<PublicPoint> copy = LAYER_STORE.setPublicPoints(server, points);
        for (ServerPlayer p : sessionPlayers()) sendItems(p, "public_points_page", copy.stream().filter(x -> x.dimension().equals(ServerPlatform.dimensionId(p))).toList());
    }
    private static void handleChunkAction(ServerPlayer p, String json) {
        try {
            ChunkActionRequest req = GSON.fromJson(json, ChunkActionRequest.class);
            if (req == null || req.action() == null || !Set.of("claim", "unclaim", "forceload", "unforceload").contains(req.action())
                    || !ServerPlatform.isValidIdentifier(req.dimension())
                    || req.minChunkX() < -1_875_000 || req.maxChunkX() > 1_875_000
                    || req.minChunkZ() < -1_875_000 || req.maxChunkZ() > 1_875_000
                    || req.minChunkX() > req.maxChunkX() || req.minChunkZ() > req.maxChunkZ()) {
                send(p, "chunk_action_result", new ChunkActionResult(false, "", "Invalid chunk action request"));
                return;
            }
            long dx = (long) req.maxChunkX() - req.minChunkX() + 1L;
            long dz = (long) req.maxChunkZ() - req.minChunkZ() + 1L;
            if (dx <= 0 || dz <= 0 || dx > 256 || dz > 256 || dx * dz > 256) {
                send(p, "chunk_action_result", new ChunkActionResult(false, req.action(), "Selection too large"));
                return;
            }
            long count = dx * dz;
            ChunkActionHandler handler = chunkActionHandler;
            if (handler != null) {
                ChunkActionResult result = handler.handle(p, req);
                send(p, "chunk_action_result", result != null ? result : new ChunkActionResult(false, req.action(), "No result"));
                return;
            }
            if (req.action().equals("forceload") || req.action().equals("unforceload")) {
                if (!level(p, PermissionLevel.GAMEMASTERS)) {
                    send(p, "chunk_action_result", new ChunkActionResult(false, req.action(), "Insufficient permission"));
                    return;
                }
                if (count > 64) {
                    send(p, "chunk_action_result", new ChunkActionResult(false, req.action(), "Selection too large"));
                    return;
                }
                var target = ServerPlatform.findLevel(server, req.dimension());
                if (target == null) {
                    send(p, "chunk_action_result", new ChunkActionResult(false, req.action(), "Unknown dimension"));
                    return;
                }
                ServerPlatform.setChunksForced(target, req.minChunkX(), req.minChunkZ(), dx, dz, req.action().equals("forceload"));
                send(p, "chunk_action_result", new ChunkActionResult(true, req.action(), count + " chunk(s)"));
                return;
            }
            send(p, "chunk_action_result", new ChunkActionResult(false, req.action(), "No claim provider installed on server"));
        } catch (RuntimeException ex) {
            LOG.warn("Chunk action failed for {}", ServerPlatform.playerName(p), ex);
            send(p, "chunk_action_result", new ChunkActionResult(false, "", "Chunk action failed"));
        }
    }
    /** Publish a dimension's visible claim layer, supplied by a server-side integration. */
    public static void setClaims(String dimension, Collection<Claim> claims) {
        requireServerThread();
        List<Claim> copy = LAYER_STORE.setClaims(dimension, claims);
        for (ServerPlayer p : sessionPlayers()) if (dimension.equals(ServerPlatform.dimensionId(p))) sendItems(p, "claims_page", copy);
    }
    private static void tick(ServerTickEvent.Post event) {
        if (server != event.getServer()) return;
        // Third-party permission handlers and oversized payloads must not take the server down.
        try { tickSessions(); }
        catch (RuntimeException ex) { if (ticks % 1200 == 1) LOG.error("YangWorldMap collaboration tick failed", ex); }
    }
    private static void tickSessions() {
        ++ticks;
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        for (ServerPlayer p : players) {
            PlayerContext old = CONTEXTS.get(p.getUUID());
            PlayerContext current = context(p);
            if (inSession(p) && old != current && (old == null || old.version() != current.version()
                || !old.dimension().equals(current.dimension()) || old.admin() != current.admin() || old.operatorLevel() != current.operatorLevel()
                || !old.permissions().equals(current.permissions()) || !old.effective().rules.equals(current.effective().rules))) snapshot(p);
        }
        long expiry = System.currentTimeMillis() + 15000;
        Map<UUID, String> serializedPositions = new HashMap<>();
        for (ServerPlayer recipient : sessionPlayers()) {
            PlayerContext recipientContext = context(recipient);
            List<TeamPosition> positions = !recipientContext.team() || recipient.getTeam() == null || recipientContext.teamDisabled() ? List.of() :
                players.stream().filter(p -> !p.getUUID().equals(recipient.getUUID()) && !p.isShiftKeyDown() && !p.isInvisible() && p.getTeam() == recipient.getTeam() && p.level().dimension().equals(recipient.level().dimension()) && context(p).team() && !context(p).teamDisabled())
                .map(p -> new TeamPosition(p.getUUID(), ServerPlatform.playerName(p), ServerPlatform.dimensionId(p), p.getX(), p.getY(), p.getZ(), expiry)).toList();
            List<UUID> members = positions.stream().map(TeamPosition::id).toList();
            if (!Objects.equals(TEAM_MEMBERS.put(recipient.getUUID(), members), members) || ticks % 20 == 0) sendTeamPages(recipient, positions, serializedPositions);
        }
    }
    private static void sendItems(ServerPlayer recipient, String kind, List<?> items) {
        Set<String> capabilities=CAPABILITIES.getOrDefault(recipient.getUUID(),Set.of());
        if (!capabilities.contains(kind)) {
            String legacy=kind.equals("public_points_page")?"public_points":kind.equals("claims_page")?"claims":null;
            if(legacy==null||!capabilities.contains(legacy))return;
            List<String> serialized = items.stream().map(GSON::toJson).toList();
            String json = JsonPages.legacy(serialized, Network.MAX_JSON);
            long fullLength = 2L + Math.max(0, serialized.size() - 1) + serialized.stream().mapToLong(String::length).sum();
            if (json.length() < fullLength) LOG.debug("Legacy client layer is limited by its unpaged protocol: {}", legacy);
            sendRaw(recipient, legacy, json); return;
        }
        List<String> serialized = items.stream().map(GSON::toJson).toList();
        for (String page : JsonPages.pages(serialized, ++sequence, "items", Network.MAX_JSON)) sendRaw(recipient, kind, page);
    }
    private static void sendTeamPages(ServerPlayer recipient, List<TeamPosition> positions, Map<UUID, String> serializedPositions) {
        List<String> serialized = positions.stream().map(position -> serializedPositions.computeIfAbsent(position.id(), ignored -> GSON.toJson(position))).toList();
        for (String page : JsonPages.pages(serialized, ticks, "positions", Network.MAX_JSON)) sendRaw(recipient, "team_page", page);
    }
    private static void commands(RegisterCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("yangworldmap").then(Commands.literal("policy")
            .requires(src -> src.getEntity() instanceof ServerPlayer p ? admin(p) : ServerPlatform.hasCommandLevel(src, PermissionLevel.ADMINS))
            .then(Commands.literal("reload").executes(ctx -> { ensureServer(ctx.getSource().getServer()); ServerPolicyStore.ReloadResult r = POLICY_STORE.reload(); if (!r.ok()) { ctx.getSource().sendFailure(Component.literal(r.error())); return 0; } CONTEXTS.clear(); broadcastPolicy(); ctx.getSource().sendSuccess(() -> Component.literal("Policy reloaded"), true); return 1; }))
            .then(Commands.literal("get").then(Commands.argument("key", StringArgumentType.word()).executes(ctx -> {
                ensureServer(ctx.getSource().getServer()); String key = StringArgumentType.getString(ctx, "key");
                String json = GSON.toJson(POLICY_STORE.current().rules.stream().filter(r -> key.equals(r.key)).toList());
                String idError = LAYER_STORE.worldIdError(), pError = POLICY_STORE.lastError();
                ctx.getSource().sendSuccess(() -> Component.literal(json + (idError == null ? "" : "\nIdentity error: " + idError) + (pError == null ? "" : "\nPolicy error: " + pError)), false); return 1;
            })))
            .then(Commands.literal("set").then(Commands.argument("key", StringArgumentType.word()).then(Commands.argument("rule_json", StringArgumentType.greedyString()).executes(ctx -> {
                ensureServer(ctx.getSource().getServer());
                try {
                    POLICY_STORE.upsertRule(StringArgumentType.getString(ctx, "key"), StringArgumentType.getString(ctx, "rule_json"));
                    CONTEXTS.clear();
                    broadcastPolicy(); ctx.getSource().sendSuccess(() -> Component.literal("Policy updated"), true); return 1;
                } catch (RuntimeException ex) { ctx.getSource().sendFailure(Component.literal("Invalid policy: " + ex.getMessage())); return 0; }
            }))))));
    }
}
