package moe.liar.yangworldmap.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.StringArgumentType;
import moe.liar.yangworldmap.config.ServerPolicy;
import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.config.SettingDefinition;
import moe.liar.yangworldmap.network.Network;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.neoforged.neoforge.server.permission.PermissionAPI;
import net.neoforged.neoforge.server.permission.events.PermissionGatherEvent;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;
import net.neoforged.neoforge.server.permission.nodes.PermissionTypes;
import com.electronwill.nightconfig.core.file.FileConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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
    private static final Map<String, PermissionNode<Boolean>> PERMISSION_NODES = new HashMap<>();
    private static final Map<UUID, PermissionSnapshot> PERMISSIONS = new HashMap<>();
    private static boolean permissionNodesLoaded;
    private record PermissionSnapshot(long refreshed, Map<String, Boolean> values) {}
    private static final org.slf4j.Logger LOG = moe.liar.yangworldmap.YangWorldMap.LOGGER;
    private static final Map<String, SettingDefinition> SETTINGS = MapSettings.definitions();
    private static String lastError, policyError, cachedWorldId;
    private static long sequence;
    private static final Map<UUID, List<UUID>> TEAM_MEMBERS = new HashMap<>();
    private static final Map<UUID, Long> REQUEST_TIMES = new HashMap<>();
    private static final List<PublicPoint> POINTS = new ArrayList<>();
    private static final Map<String, List<Claim>> CLAIMS = new HashMap<>();
    private static ServerPolicy policy = new ServerPolicy();
    private static long ticks;
    private static MinecraftServer server;
    private CollaborationServer() {}

    public record PublicPoint(String id, String name, String dimension, double x, double y, double z, int color) {}
    /** Bounding box in block coordinates, exposed only by an explicit server-side provider. */
    public record Claim(String id, String dimension, int minX, int minZ, int maxX, int maxZ, String label, int color) {}
    public record TeamPosition(UUID id, String name, String dimension, double x, double y, double z, long expiresAt) {}
    public record ChunkActionRequest(String action, String dimension, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {}
    public record ChunkActionResult(boolean ok, String action, String message) {}
    @FunctionalInterface public interface ChunkActionHandler { ChunkActionResult handle(ServerPlayer player, ChunkActionRequest request); }
    private static volatile ChunkActionHandler chunkActionHandler;
    private record PlayerContext(long version, String dimension, long refreshed, Set<String> permissions,
                                 boolean admin, boolean team, int operatorLevel, ServerPolicy effective, boolean teamDisabled) {}
    private record Identity(String worldId, String dimension, String player, List<String> permissions, int operatorLevel, boolean admin, boolean claimActions) {}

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
        return p.permissions().hasPermission(new Permission.HasCommandLevel(level));
    }
    private static void permissions(PermissionGatherEvent.Nodes e) { e.addNodes(ADMIN, TEAM, BYPASS); }
    private static void login(PlayerEvent.PlayerLoggedInEvent e) {
        if (!(e.getEntity() instanceof ServerPlayer p)) return;
        ensureServer(p.level().getServer());
        forget(p.getUUID());
        if (NetworkRegistry.hasChannel(p.connection, Network.Clientbound.TYPE.id()) && NetworkRegistry.hasChannel(p.connection, Network.Serverbound.TYPE.id()))
            PacketDistributor.sendToPlayer(p, new Network.Clientbound("hello", Network.hello()));
    }
    private static void logout(PlayerEvent.PlayerLoggedOutEvent e) { forget(e.getEntity().getUUID()); }
    /** Drops every piece of per-player state. */
    private static void forget(UUID id) { SESSIONS.remove(id); CAPABILITIES.remove(id); CONTEXTS.remove(id); PERMISSIONS.remove(id); TEAM_MEMBERS.remove(id); REQUEST_TIMES.remove(id); }
    private static void forgetAll() { SESSIONS.clear(); CAPABILITIES.clear(); CONTEXTS.clear(); PERMISSIONS.clear(); TEAM_MEMBERS.clear(); REQUEST_TIMES.clear(); }
    private static boolean inSession(ServerPlayer p) { return SESSIONS.get(p.getUUID()) == p.connection; }
    /** Live players with a negotiated session. */
    private static List<ServerPlayer> sessionPlayers() {
        return server == null ? List.of() : server.getPlayerList().getPlayers().stream().filter(CollaborationServer::inSession).toList();
    }
    private static void started(ServerStartedEvent e) { ensureServer(e.getServer()); }
    private static void stopped(ServerStoppedEvent e) {
        if (server == e.getServer()) { forgetAll(); POINTS.clear(); CLAIMS.clear(); server = null; cachedWorldId = null; PERMISSION_NODES.clear(); permissionNodesLoaded = false; }
    }
    private static void dimension(PlayerEvent.PlayerChangedDimensionEvent e) {
        if (e.getEntity() instanceof ServerPlayer p) { CONTEXTS.remove(p.getUUID()); PERMISSIONS.remove(p.getUUID()); if (inSession(p)) snapshot(p); }
    }
    private static void ensureServer(MinecraftServer current) {
        if (server == current) return;
        server = current; forgetAll(); POINTS.clear(); CLAIMS.clear(); ticks = 0;
        policy = new ServerPolicy(); lastError = null; policyError = null; cachedWorldId = null; PERMISSION_NODES.clear(); permissionNodesLoaded = false;
        try { cachedWorldId = worldId(current); } catch (RuntimeException ex) { lastError = "Cannot read world identity: " + ex.getMessage(); LOG.warn(lastError, ex); }
        if (Files.exists(configPath())) load();
        else try { save(policy); } catch (RuntimeException ex) { policyError = "Cannot save initial policy: " + ex.getMessage(); LOG.warn(policyError, ex); }
        try { loadPoints(); } catch (RuntimeException ex) { LOG.warn("Cannot load public points", ex); }
    }
    private static Path configPath() { return FMLPaths.CONFIGDIR.get().resolve("yangworldmap-server.toml"); }
    private static boolean load() {
        try {
            Files.createDirectories(configPath().getParent());
            try (FileConfig file = FileConfig.builder(configPath()).sync().build()) {
                file.load();
                String json = file.getOrElse("rules_json", "[]");
                Boolean exempt = file.getOrElse("op_exempt", true);
                ServerPolicy next = new ServerPolicy();
                next.rules = Arrays.asList(GSON.fromJson(json, ServerPolicy.Rule[].class));
                validate(next);
                next.version = Math.max(policy.version + 1, ((Number) file.getOrElse("version", 0)).longValue() + 1);
                next.exemptOperators = exempt;
                policy = next; CONTEXTS.clear(); policyError = null;
            }
            return true;
        } catch (Exception ex) { policyError = "Cannot load YangWorldMap server policy: " + ex.getMessage(); LOG.warn(policyError, ex); return false; }
    }
    private static void save(ServerPolicy candidate) {
        Path temporary = null;
        try {
            Files.createDirectories(configPath().getParent());
            temporary = Files.createTempFile(configPath().getParent(), "yangworldmap-policy-", ".toml");
            if (Files.exists(configPath())) Files.copy(configPath(), temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            try (FileConfig file = FileConfig.builder(temporary).sync().build()) {
                try { file.load(); } catch (RuntimeException ignored) { /* overwrite corrupt file */ }
                file.set("op_exempt", candidate.exemptOperators); file.set("version", candidate.version);
                file.set("rules_json", GSON.toJson(candidate.rules)); file.save();
            }
            try { Files.move(temporary, configPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
            catch (java.nio.file.AtomicMoveNotSupportedException ex) { Files.move(temporary, configPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
        } catch (IOException ex) { throw new IllegalStateException("Cannot save server policy", ex); }
        finally { if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException ignored) {} }
    }
    private static String worldId(MinecraftServer s) {
        Path path = s.getWorldPath(LevelResource.ROOT).resolve("yangworldmap-world-id.txt");
        try {
            if (!Files.exists(path)) {
                try { Files.writeString(path, UUID.randomUUID().toString(), StandardOpenOption.CREATE_NEW); }
                catch (java.nio.file.FileAlreadyExistsException ignored) { }
            }
            return UUID.fromString(Files.readString(path).trim()).toString();
        } catch (IOException | IllegalArgumentException ex) { throw new IllegalStateException("Cannot read world identity", ex); }
    }
    private static boolean permission(ServerPlayer p, PermissionNode<Boolean> node) {
        PermissionSnapshot snapshot = PERMISSIONS.get(p.getUUID());
        if (snapshot == null || ticks - snapshot.refreshed() >= 20) {
            snapshot = new PermissionSnapshot(ticks, new HashMap<>());
            PERMISSIONS.put(p.getUUID(), snapshot);
        }
        return snapshot.values().computeIfAbsent(node.getNodeName(), ignored -> PermissionAPI.getPermission(p, node));
    }
    private static boolean admin(ServerPlayer p) { return permission(p, ADMIN); }
    private static String truncate(String s, int max) { return s == null || s.length() <= max ? s : s.substring(0, max); }
    private static boolean canSend(ServerPlayer p, String kind) {
        String capability = Network.capabilityFor(kind);
        return capability != null && CAPABILITIES.getOrDefault(p.getUUID(), Set.of()).contains(capability) && inSession(p) && NetworkRegistry.hasChannel(p.connection, Network.Clientbound.TYPE.id());
    }
    private static void send(ServerPlayer p, String kind, Object data) {
        if (canSend(p, kind)) sendRaw(p, kind, GSON.toJson(data));
    }
    private static void sendRaw(ServerPlayer p, String kind, String json) {
        if (!canSend(p, kind)) return;
        if (json.length() > Network.MAX_JSON) throw new IllegalArgumentException("collaboration payload exceeds limit");
        PacketDistributor.sendToPlayer(p, new Network.Clientbound(kind, json));
    }
    private static PlayerContext context(ServerPlayer p) {
        UUID id = p.getUUID();
        String dimension = p.level().dimension().identifier().toString();
        PlayerContext old = CONTEXTS.get(id);
        if (old != null && old.version() == policy.version && old.dimension().equals(dimension) && ticks - old.refreshed() < 20) return old;
        Set<String> permissions = new HashSet<>();
        boolean isAdmin = admin(p), team = permission(p, TEAM), bypass = permission(p, BYPASS);
        if (permission(p, ADMIN)) permissions.add(ADMIN.getNodeName());
        if (team) permissions.add(TEAM.getNodeName());
        if (bypass) permissions.add(BYPASS.getNodeName());
        Set<String> checked = new HashSet<>(List.of(ADMIN.getNodeName(), TEAM.getNodeName(), BYPASS.getNodeName()));
        for (ServerPolicy.Rule rule : policy.rules) {
            if (rule.permission != null && checked.add(rule.permission) && hasPermission(p, rule.permission)) permissions.add(rule.permission);
        }
        ServerPolicy result = new ServerPolicy(); result.version = policy.version; result.exemptOperators = false;
        boolean exempt = (policy.exemptOperators && level(p, PermissionLevel.GAMEMASTERS)) || bypass;
        for (ServerPolicy.Rule rule : policy.rules) {
            if (!applicable(rule)) continue;
            if (rule.dimension != null && !rule.dimension.equals(dimension)) continue;
            if (rule.player != null && !rule.player.equalsIgnoreCase(id.toString())) continue;
            if (rule.permission != null && !permissions.contains(rule.permission)) continue;
            if (exempt && (rule.mode.equals("force") || rule.mode.equals("limit"))) continue;
            result.rules.add(rule);
        }
        int operatorLevel = p.level().getServer().getProfilePermissions(p.nameAndId()).level().id();
        PlayerContext next = new PlayerContext(policy.version, dimension, PERMISSIONS.get(id).refreshed(), Set.copyOf(permissions), isAdmin, team, operatorLevel, result, teamDisabled(result));
        CONTEXTS.put(id, next);
        return next;
    }
    private static void snapshot(ServerPlayer p) {
        PlayerContext c = context(p);
        sendIdentity(p, c);
        send(p, "policy_snapshot", c.effective());
        if (c.admin()) send(p, "admin_policy", policy);
        sendItems(p, "public_points_page", POINTS.stream().filter(x -> x.dimension().equals(c.dimension())).toList());
        sendItems(p, "claims_page", CLAIMS.getOrDefault(c.dimension(), List.of()));
    }
    private static void sendIdentity(ServerPlayer p, PlayerContext c) {
        List<String> permissions = new ArrayList<>(c.permissions());
        if (c.admin() && !permissions.contains(ADMIN.getNodeName())) permissions.add(ADMIN.getNodeName());
        Collections.sort(permissions);
        sendRaw(p, "identity", IDENTITY_GSON.toJson(new Identity(cachedWorldId, c.dimension(), p.getUUID().toString(), permissions, c.operatorLevel(), c.admin(), chunkActionHandler != null)));
    }
    /** Install an external chunk claim/forceload integration handler for right-click map actions. */
    public static void setChunkActionHandler(ChunkActionHandler handler) {
        chunkActionHandler = handler;
        if (server != null && server.isSameThread()) {
            for (ServerPlayer p : sessionPlayers()) sendIdentity(p, context(p));
        }
    }
    public static void receive(ServerPlayer p, Network.Serverbound packet) {
        ensureServer(p.level().getServer());
        long now = System.nanoTime();
        Long last = REQUEST_TIMES.get(p.getUUID());
        boolean throttled = last != null && now - last < 250_000_000L;
        if (packet.kind().equals("hello")) {
            if (inSession(p) || throttled) return;
            REQUEST_TIMES.put(p.getUUID(), now);
            Set<String> common = Network.negotiate(packet.json());
            if (common != null && NetworkRegistry.hasChannel(p.connection, Network.Clientbound.TYPE.id())) {
                SESSIONS.put(p.getUUID(), p.connection); CAPABILITIES.put(p.getUUID(), common); snapshot(p);
            }
            return;
        }
        if (!inSession(p)) return;
        String capability = Network.capabilityFor(packet.kind());
        if (capability == null || !CAPABILITIES.getOrDefault(p.getUUID(), Set.of()).contains(capability)) return;
        if (throttled) {
            // A dropped save must not look like success to the admin.
            if (packet.kind().equals("update_policy")) send(p, "policy_error", "Policy not saved: too many requests, try again");
            return;
        }
        REQUEST_TIMES.put(p.getUUID(), now);
        if (packet.kind().equals("request_policy")) { snapshot(p); return; }
        if (packet.kind().equals("chunk_action")) { handleChunkAction(p, packet.json()); return; }
        if (packet.kind().equals("update_policy") && admin(p)) {
            try {
                ServerPolicy incoming = GSON.fromJson(packet.json(), ServerPolicy.class);
                validate(incoming);
                if (incoming.version != policy.version) {
                    send(p, "policy_error", "Policy not saved: it was changed on the server meanwhile; the current version has been reloaded");
                    snapshot(p); return;
                }
                incoming.version = policy.version + 1;
                save(incoming); policy = incoming; policyError = null; CONTEXTS.clear();
                broadcastPolicy();
            } catch (RuntimeException ex) {
                send(p, "policy_error", truncate("Invalid policy: " + Objects.toString(ex.getMessage(), "error"), 512));
            }
        }
    }
    private static boolean applicable(ServerPolicy.Rule r) { return SETTINGS.containsKey(r.key) && Set.of("force", "default", "limit").contains(r.mode); }
    private static void validate(ServerPolicy candidate) {
        if (candidate == null || candidate.rules == null || candidate.rules.size() > 128 || GSON.toJson(candidate).length() > Network.MAX_JSON / 2)
            throw new IllegalArgumentException("invalid policy size");
        Map<String, SettingDefinition> registry = SETTINGS;
        List<ServerPolicy.Rule> limits = new ArrayList<>();
        for (ServerPolicy.Rule r : candidate.rules) {
            if (r == null || r.key == null || !r.key.matches("[A-Za-z0-9_.-]{1,128}") || r.mode == null)
                throw new IllegalArgumentException("invalid rule");
            // Scope fields are checked for every rule, including ones this version cannot apply.
            if (r.reason != null && r.reason.length() > 256) throw new IllegalArgumentException("reason too long");
            if (r.dimension != null && (r.dimension.length() > 128 || net.minecraft.resources.Identifier.tryParse(r.dimension) == null)) throw new IllegalArgumentException("invalid dimension");
            if (r.player != null) r.player = UUID.fromString(r.player).toString();
            if (r.permission != null && (r.permission.length() > 128 || permissionNode(r.permission) == null)) throw new IllegalArgumentException("unknown boolean permission");
            // Unknown keys or modes (e.g. from a newer version) are kept on disk but never applied or sent to players.
            if (!applicable(r)) { LOG.debug("Keeping inapplicable policy rule: {} / {}", r.key, r.mode); continue; }
            SettingDefinition definition = registry.get(r.key);
            if ((r.mode.equals("force") || r.mode.equals("default")) && !scalar(r.value)) throw new IllegalArgumentException("invalid value");
            if (r.mode.equals("force") || r.mode.equals("default")) definition.normalize(r.value);
            if (r.mode.equals("limit")) {
                if (r.min == null && r.max == null && (r.allowed == null || r.allowed.isEmpty())) throw new IllegalArgumentException("empty limit");
                if (r.min != null && !(r.min instanceof Number) || r.max != null && !(r.max instanceof Number)) throw new IllegalArgumentException("invalid bounds");
                if ((r.min != null || r.max != null) && !(definition.defaultValue() instanceof Number)) throw new IllegalArgumentException("numeric bounds on non-numeric setting");
                if (r.min instanceof Number a && !Double.isFinite(a.doubleValue()) || r.max instanceof Number b && !Double.isFinite(b.doubleValue())) throw new IllegalArgumentException("invalid bounds");
                if (r.min instanceof Number a && r.max instanceof Number b && a.doubleValue() > b.doubleValue()) throw new IllegalArgumentException("reversed bounds");
                if (r.min instanceof Number a && definition.max() != null && a.doubleValue() > definition.max() || r.max instanceof Number b && definition.min() != null && b.doubleValue() < definition.min()) throw new IllegalArgumentException("bounds outside setting range");
                if (r.allowed != null && (r.allowed.isEmpty() || r.allowed.size() > 64 || r.allowed.stream().anyMatch(v -> !scalar(v)))) throw new IllegalArgumentException("invalid allowed set");
                if (r.allowed != null) for (Object value : r.allowed) definition.normalize(value);
                limits.add(r);
            }
        }
        MapSettings.validateIntersections(limits);
    }
    private static boolean scalar(Object value) {
        return value instanceof Boolean || value instanceof String s && s.length() <= 256 || value instanceof Number n && Double.isFinite(n.doubleValue());
    }
    @SuppressWarnings("unchecked")
    private static PermissionNode<Boolean> permissionNode(String name) {
        PermissionNode<Boolean> cached = PERMISSION_NODES.get(name);
        if (cached != null) return cached;
        if (!permissionNodesLoaded) {
            for (PermissionNode<?> node : PermissionAPI.getRegisteredNodes())
                if (node.getType().equals(PermissionTypes.BOOLEAN)) PERMISSION_NODES.put(node.getNodeName(), (PermissionNode<Boolean>) node);
            permissionNodesLoaded = true;
        }
        return PERMISSION_NODES.get(name);
    }
    private static boolean hasPermission(ServerPlayer player, String name) {
        PermissionNode<Boolean> node = permissionNode(name);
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
        List<PublicPoint> copy = List.copyOf(points);
        validatePoints(copy);
        if (server == null) throw new IllegalStateException("No active server");
        Path path = server.getWorldPath(LevelResource.ROOT).resolve("yangworldmap-public-points.json");
        try {
            Path temp = Files.createTempFile(path.getParent(), "yangworldmap-points-", ".tmp");
            try {
                Files.writeString(temp, GSON.toJson(copy));
                try { Files.move(temp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
                catch (java.nio.file.AtomicMoveNotSupportedException ex) { Files.move(temp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
            } finally { Files.deleteIfExists(temp); }
        } catch (IOException ex) { throw new IllegalStateException("Cannot save public points", ex); }
        POINTS.clear(); POINTS.addAll(copy);
        for (ServerPlayer p : sessionPlayers()) sendItems(p, "public_points_page", POINTS.stream().filter(x -> x.dimension().equals(p.level().dimension().identifier().toString())).toList());
    }
    private static void validatePoints(List<PublicPoint> points) {
        if (points.size() > 128) throw new IllegalArgumentException("too many points");
        Set<String> ids = new HashSet<>();
        for (PublicPoint p : points) if (p == null || p.id() == null || p.id().length() > 128 || !ids.add(p.id()) || p.name() == null || p.name().length() > 128 || p.dimension() == null || p.dimension().length() > 128 || net.minecraft.resources.Identifier.tryParse(p.dimension()) == null || !Double.isFinite(p.x()) || !Double.isFinite(p.y()) || !Double.isFinite(p.z())) throw new IllegalArgumentException("invalid public point");
    }
    private static void loadPoints() {
        Path path = server.getWorldPath(LevelResource.ROOT).resolve("yangworldmap-public-points.json");
        if (!Files.exists(path)) return;
        try {
            if (Files.size(path) > 1024 * 1024L) throw new IllegalArgumentException("public points file too large");
            PublicPoint[] loaded = GSON.fromJson(Files.readString(path), PublicPoint[].class);
            List<PublicPoint> copy = List.of(loaded); validatePoints(copy); POINTS.addAll(copy);
        } catch (IOException | RuntimeException ex) { throw new IllegalStateException("Cannot load public points", ex); }
    }
    private static void handleChunkAction(ServerPlayer p, String json) {
        try {
            ChunkActionRequest req = GSON.fromJson(json, ChunkActionRequest.class);
            if (req == null || req.action() == null || !Set.of("claim", "unclaim", "forceload", "unforceload").contains(req.action())
                    || req.dimension() == null || net.minecraft.resources.Identifier.tryParse(req.dimension()) == null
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
                net.minecraft.server.level.ServerLevel target = null;
                for (var lvl : server.getAllLevels()) {
                    if (lvl.dimension().identifier().toString().equals(req.dimension())) { target = lvl; break; }
                }
                if (target == null) {
                    send(p, "chunk_action_result", new ChunkActionResult(false, req.action(), "Unknown dimension"));
                    return;
                }
                boolean load = req.action().equals("forceload");
                for (long ox = 0; ox < dx; ox++) {
                    for (long oz = 0; oz < dz; oz++) {
                        target.setChunkForced((int) (req.minChunkX() + ox), (int) (req.minChunkZ() + oz), load);
                    }
                }
                send(p, "chunk_action_result", new ChunkActionResult(true, req.action(), count + " chunk(s)"));
                return;
            }
            send(p, "chunk_action_result", new ChunkActionResult(false, req.action(), "No claim provider installed on server"));
        } catch (RuntimeException ex) {
            LOG.warn("Chunk action failed for {}", p.getGameProfile().name(), ex);
            send(p, "chunk_action_result", new ChunkActionResult(false, "", "Chunk action failed"));
        }
    }
    /** Publish a dimension's visible claim layer, supplied by a server-side integration. */
    public static void setClaims(String dimension, Collection<Claim> claims) {
        requireServerThread();
        List<Claim> copy = List.copyOf(claims);
        if (dimension == null || net.minecraft.resources.Identifier.tryParse(dimension) == null || copy.size() > 128 || dimension.length() > 128 || copy.stream().anyMatch(c -> !dimension.equals(c.dimension()) || c.id() == null || c.id().length() > 128 || c.label() == null || c.label().length() > 128 || c.minX() > c.maxX() || c.minZ() > c.maxZ())) throw new IllegalArgumentException("invalid claims");
        if (!CLAIMS.containsKey(dimension) && !copy.isEmpty() && CLAIMS.size() >= 128) throw new IllegalArgumentException("too many claim dimensions");
        if (copy.isEmpty()) CLAIMS.remove(dimension); else CLAIMS.put(dimension, copy);
        for (ServerPlayer p : sessionPlayers()) if (dimension.equals(p.level().dimension().identifier().toString())) sendItems(p, "claims_page", copy);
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
                .map(p -> new TeamPosition(p.getUUID(), p.getGameProfile().name(), p.level().dimension().identifier().toString(), p.getX(), p.getY(), p.getZ(), expiry)).toList();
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
    private static boolean teamDisabled(ServerPolicy effective) {
        ServerPolicy.Rule force = null;
        int forceRank = -1, limitRank = -1;
        List<ServerPolicy.Rule> limits = new ArrayList<>();
        for (ServerPolicy.Rule rule : effective.rules) {
            if (!rule.key.equals("player.teamPositions")) continue;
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
    private static void commands(RegisterCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("yangworldmap").then(Commands.literal("policy")
            .requires(src -> src.getEntity() instanceof ServerPlayer p ? admin(p) : src.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.ADMINS)))
            .then(Commands.literal("reload").executes(ctx -> { ensureServer(ctx.getSource().getServer()); if (!load()) { ctx.getSource().sendFailure(Component.literal(policyError)); return 0; } broadcastPolicy(); ctx.getSource().sendSuccess(() -> Component.literal("Policy reloaded"), true); return 1; }))
            .then(Commands.literal("get").then(Commands.argument("key", StringArgumentType.word()).executes(ctx -> {
                ensureServer(ctx.getSource().getServer()); String key = StringArgumentType.getString(ctx, "key");
                String json = GSON.toJson(policy.rules.stream().filter(r -> key.equals(r.key)).toList());
                ctx.getSource().sendSuccess(() -> Component.literal(json + (lastError == null ? "" : "\nIdentity error: " + lastError) + (policyError == null ? "" : "\nPolicy error: " + policyError)), false); return 1;
            })))
            .then(Commands.literal("set").then(Commands.argument("key", StringArgumentType.word()).then(Commands.argument("rule_json", StringArgumentType.greedyString()).executes(ctx -> {
                ensureServer(ctx.getSource().getServer());
                try {
                    ServerPolicy.Rule rule = GSON.fromJson(StringArgumentType.getString(ctx, "rule_json"), ServerPolicy.Rule.class);
                    if (rule == null) throw new IllegalArgumentException("rule_json must be a JSON object");
                    rule.key = StringArgumentType.getString(ctx, "key");
                    // Normalize before matching, so another spelling of the same UUID replaces the rule.
                    if (rule.player != null) rule.player = UUID.fromString(rule.player).toString();
                    ServerPolicy next = new ServerPolicy(); next.version = policy.version + 1; next.exemptOperators = policy.exemptOperators; next.rules = new ArrayList<>(policy.rules);
                    next.rules.removeIf(r -> r.key.equals(rule.key) && Objects.equals(r.dimension, rule.dimension) && Objects.equals(r.player, rule.player) && Objects.equals(r.permission, rule.permission)); next.rules.add(rule);
                    validate(next); save(next); policy = next; policyError = null; CONTEXTS.clear();
                    broadcastPolicy(); ctx.getSource().sendSuccess(() -> Component.literal("Policy updated"), true); return 1;
                } catch (RuntimeException ex) { ctx.getSource().sendFailure(Component.literal("Invalid policy: " + ex.getMessage())); return 0; }
            }))))));
    }
}
