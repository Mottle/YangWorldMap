package moe.liar.yangworldmap.client.identity;

import moe.liar.yangworldmap.core.MapInstance;
import moe.liar.yangworldmap.core.WorldProfile;
import moe.liar.yangworldmap.storage.WorldDataStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.chat.report.ReportEnvironment;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.level.storage.LevelResource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.IDN;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.*;

/** Client-thread identity state. A null instance means callers must not write world data. */
public final class WorldIdentity {
    public record Resolution(WorldProfile profile, MapInstance instance, String binding, String fingerprint, boolean needsChoice, boolean created) {
        public Resolution(WorldProfile profile, MapInstance instance, String binding, String fingerprint, boolean needsChoice) { this(profile, instance, binding, fingerprint, needsChoice, false); }
    }
    /** How an automatic resolution was reached; only {@link #ASK} needs the player. */
    public enum Outcome { USE, CREATE, WAIT, ASK }
    public record Decision(Outcome outcome, MapInstance instance) {}
    private final WorldDataStore store;
    private String serverIdentity, binding, fingerprint, dimension;
    private ClientLevel selectedLevel;
    private WorldProfile selectedProfile;
    private MapInstance selectedInstance;
    private String selectedBinding, selectedFingerprint;
    private int respawnGeneration;
    private boolean declined, awaitingChoice, waitingForServerIdentity;
    private long serverIdentityWaitStart;
    private ClientPacketListener cachedConnection;
    private String cachedBinding;
    private LocalWorldIdentity localIdentity;
    private IOException cachedIdentityError;
    private long localIdentityLoads;

    public WorldIdentity(WorldDataStore store) { this.store = Objects.requireNonNull(store); }
    public void onPlayerRespawn() { respawnGeneration++; }
    public int respawnGeneration() { return respawnGeneration; }
    private static Long currentRealmId(Minecraft minecraft) {
        var reporting = minecraft.getReportingContext();
        if (reporting != null
                && reporting.environment != null
                && reporting.environment.server() instanceof ReportEnvironment.Server.Realm realm) {
            return realm.realmId();
        }
        return null;
    }
    public void setServerIdentity(String id) {
        serverIdentity = id == null || id.isBlank() ? null : id;
        if (serverIdentity != null) waitingForServerIdentity = false;
    }
    public void cancelServerIdentityWait() { waitingForServerIdentity = false; }
    public String binding() { return binding; }
    public String fingerprint() { return fingerprint; }
    /** Number of local identity load attempts, including failures, over this object's lifetime. */
    public long localIdentityLoads() { return localIdentityLoads; }
    /** Lets the choice UI explain why a local world needs confirmation. */
    public LocalWorldIdentity.PathChange localPathChange() {
        return localIdentity == null ? LocalWorldIdentity.PathChange.NONE : localIdentity.change();
    }

    public Resolution resolve(Minecraft minecraft) { return resolve(minecraft, false); }

    public Resolution resolve(Minecraft minecraft, boolean requireChoice) {
        Objects.requireNonNull(minecraft);
        ClientLevel level = minecraft.level;
        if (level == null || minecraft.getConnection() == null) {
            if (minecraft.getConnection() == null && cachedConnection != null) reset();
            return new Resolution(null, null, null, null, false);
        }
        try {
            ClientPacketListener connection = minecraft.getConnection();
            if (cachedConnection != connection) {
                cachedConnection = null;
                awaitingChoice = false;
                localIdentity = null;
                cachedIdentityError = null;
                String nextBinding;
                if (minecraft.getSingleplayerServer() != null) {
                    waitingForServerIdentity = false;
                    localIdentityLoads++;
                    try {
                        localIdentity = LocalWorldIdentity.load(minecraft.gameDirectory.toPath(),
                                minecraft.getSingleplayerServer().getWorldPath(LevelResource.ROOT));
                    } catch (IOException e) {
                        cachedIdentityError = e;
                        cachedConnection = connection;
                        throw e;
                    }
                    nextBinding = "singleplayer:" + localIdentity.id();
                } else {
                    ServerData server = minecraft.getCurrentServer();
                    if (server == null) nextBinding = null;
                    else if (server.isRealm()) {
                        Long realmId = currentRealmId(minecraft);
                        nextBinding = realmId == null ? null : "realm:" + realmId;
                    } else if (server.isLan()) {
                        String host = addressHost(server.ip);
                        nextBinding = host == null || server.name == null || server.name.isBlank() ? null : "lan:" + host + ":" + server.name.trim();
                    } else {
                        String address = normalizeAddress(server.ip);
                        nextBinding = address == null ? null : "address:" + address;
                    }
                    waitingForServerIdentity = serverIdentity == null && connection.hasChannel(moe.liar.yangworldmap.network.Network.Clientbound.TYPE);
                    if (waitingForServerIdentity) serverIdentityWaitStart = System.nanoTime();
                }
                cachedBinding = nextBinding;
                cachedConnection = connection;
            } else if (cachedBinding == null && minecraft.getSingleplayerServer() == null) {
                ServerData server = minecraft.getCurrentServer();
                if (server != null && server.isRealm()) {
                    Long realmId = currentRealmId(minecraft);
                    if (realmId != null) cachedBinding = "realm:" + realmId;
                }
            }
            if (cachedIdentityError != null) throw cachedIdentityError;
            String b = localIdentity == null && serverIdentity != null ? "server-id:" + serverIdentity : cachedBinding;
            SpawnAccess spawnAccess = (SpawnAccess) minecraft.getConnection();
            LevelData.RespawnData spawn = spawnAccess.yangworldmap$spawn();
            long seed = level.getBiomeManager().biomeZoomSeed;
            String dim = level.dimension().identifier().toString();
            String fp = null;
            if (spawn != null) {
                BlockPos pos = spawn.globalPos().pos();
                fp = "v1:" + seed + ":" + spawn.globalPos().dimension().identifier() + ":" + pos.getX() + ":" + pos.getY() + ":" + pos.getZ();
            }
            binding = b; fingerprint = fp; dimension = dim;
            if (selectedLevel != level || !Objects.equals(selectedBinding, b) || !Objects.equals(selectedFingerprint, fp)) {
                selectedLevel = level; selectedBinding = b; selectedFingerprint = fp;
                selectedProfile = null; selectedInstance = null; declined = false;
            }
            if (requireChoice) {
                awaitingChoice = true;
                declined = false;
            }
            if (declined) return new Resolution(selectedProfile, null, b, fp, false);
            if (!awaitingChoice && selectedInstance != null) return new Resolution(selectedProfile, selectedInstance, b, fp, false);
            List<WorldProfile> profiles = b == null ? List.of() : store.profiles().stream().filter(p -> p.bindings.contains(b)).toList();
            WorldProfile profile = profiles.size() == 1 ? profiles.get(0) : null;
            boolean copied = localIdentity != null && localIdentity.change() == LocalWorldIdentity.PathChange.COPIED;
            if (awaitingChoice || b == null || profiles.size() > 1 || copied) return new Resolution(profile, null, b, fp, true);
            if (waitingForServerIdentity) {
                if (serverIdentity == null && System.nanoTime() - serverIdentityWaitStart < 2_000_000_000L)
                    return new Resolution(profile, null, b, fp, false);
                waitingForServerIdentity = false;
            }
            Decision decision = decide(profile, localIdentity != null, dim, fp);
            switch (decision.outcome()) {
                case WAIT -> { return new Resolution(profile, null, b, fp, false); }
                case ASK -> { return new Resolution(profile, null, b, fp, true); }
                case USE -> { adopt(profile, decision.instance(), b, dim, fp); return new Resolution(profile, decision.instance(), b, fp, false); }
                default -> {
                    if (profile == null) profile = store.createProfile(profileName(minecraft), b);
                    MapInstance created = store.createInstance(profile, defaultInstanceName.apply(profile.instances.size() + 1));
                    adopt(profile, created, b, dim, fp);
                    return new Resolution(profile, created, b, fp, false, true);
                }
            }
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private java.util.function.IntFunction<String> defaultInstanceName = n -> "Map " + n;
    private java.util.function.Function<Minecraft, String> profileNamer = m -> "World";
    /** Localized names for automatically created profiles and instances. */
    public void setNaming(java.util.function.Function<Minecraft, String> profile, java.util.function.IntFunction<String> instance) {
        profileNamer = Objects.requireNonNull(profile); defaultInstanceName = Objects.requireNonNull(instance);
    }
    private String profileName(Minecraft minecraft) { return profileNamer.apply(minecraft); }

    /**
     * Picks the map for a connection without asking. A world identity is either known (exact or cross-dimension
     * fingerprint, same seed, same local save) or new, in which case a fresh map is created. Hidden seeds fall back to
     * spawn equality and then to the most recently used map, so the player is never blocked; the profile window can
     * still switch afterwards.
     */
    public static Decision decide(WorldProfile profile, boolean singleplayer, String dimension, String fingerprint) {
        if (fingerprint == null) return new Decision(Outcome.WAIT, null);
        if (profile == null || profile.instances.isEmpty()) return new Decision(Outcome.CREATE, null);
        List<MapInstance> exact = profile.instances.stream().filter(i -> i.fingerprints.getOrDefault(dimension, List.of()).contains(fingerprint)).toList();
        if (exact.size() == 1) return new Decision(Outcome.USE, exact.get(0));
        if (exact.size() > 1) return new Decision(Outcome.USE, recent(exact));
        List<MapInstance> anyDimension = profile.instances.stream().filter(i -> i.fingerprints.values().stream().anyMatch(v -> v.contains(fingerprint))).toList();
        if (!anyDimension.isEmpty()) return new Decision(Outcome.USE, recent(anyDimension));
        if (singleplayer) return new Decision(Outcome.USE, recent(profile.instances));
        String seed = part(fingerprint, 1), spawn = fingerprint.substring(fingerprint.indexOf(':', 3) + 1);
        if (seed != null && !seed.equals("0")) {
            List<MapInstance> sameSeed = profile.instances.stream().filter(i -> i.fingerprints.values().stream().flatMap(List::stream).anyMatch(f -> seed.equals(part(f, 1)))).toList();
            return sameSeed.isEmpty() ? new Decision(Outcome.CREATE, null) : new Decision(Outcome.USE, recent(sameSeed));
        }
        List<MapInstance> sameSpawn = profile.instances.stream().filter(i -> i.fingerprints.values().stream().flatMap(List::stream).anyMatch(f -> f.endsWith(":" + spawn))).toList();
        return new Decision(Outcome.USE, recent(sameSpawn.isEmpty() ? profile.instances : sameSpawn));
    }
    private static MapInstance recent(List<MapInstance> instances) {
        MapInstance best = instances.get(0);
        for (MapInstance i : instances) if (i.lastUsedAt > best.lastUsedAt) best = i;
        return best;
    }
    private static String part(String fingerprint, int index) { String[] parts = fingerprint.split(":"); return parts.length > index ? parts[index] : null; }
    private void adopt(WorldProfile profile, MapInstance instance, String b, String dim, String fp) throws IOException {
        if (b != null) store.bind(profile, b);
        store.addFingerprint(instance, dim, fp);
        instance.lastUsedAt = System.currentTimeMillis();
        store.saveProfiles();
        if (localIdentity != null && localIdentity.change() == LocalWorldIdentity.PathChange.MOVED) localIdentity.confirm(b.substring("singleplayer:".length()));
        selectedProfile = profile; selectedInstance = instance; declined = false;
    }

    /** Confirm a profile and instance; only explicit confirmation binds and persists a fingerprint. */
    public void choose(WorldProfile profile, MapInstance instance, Minecraft minecraft) {
        Resolution current = resolve(minecraft);
        if (current.fingerprint() == null) throw new IllegalStateException("Server spawn is not available");
        try {
            if (!store.profiles().contains(profile) || !profile.instances.contains(instance)) throw new IllegalArgumentException("Unknown profile or instance");
            String confirmedBinding = choiceBinding(current.binding());
            saveChoice(profile, instance, confirmedBinding, current.fingerprint());
            confirmChoice(profile, instance, confirmedBinding);
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public Resolution createInstance(Minecraft minecraft, WorldProfile preferred, String name) throws IOException {
        Resolution current = resolve(minecraft);
        if (current.fingerprint() == null) throw new IllegalStateException("Server spawn is not available");
        String confirmedBinding = choiceBinding(current.binding());
        WorldProfile profile = preferred;
        if (localPathChange() == LocalWorldIdentity.PathChange.COPIED) {
            profile = store.profiles().stream().filter(p -> p.bindings.contains(confirmedBinding)).findFirst().orElse(null);
        }
        boolean newProfile = profile == null;
        if (newProfile) profile = store.createProfile(profileName(minecraft), confirmedBinding);
        String instanceName = name.isBlank() ? defaultInstanceName.apply(profile.instances.size() + 1) : name;
        MapInstance instance = store.createInstance(profile, instanceName);
        try {
            saveChoice(profile, instance, confirmedBinding, current.fingerprint());
        } catch (IOException | RuntimeException failure) {
            profile.instances.remove(instance);
            if (newProfile) store.profiles().remove(profile);
            throw failure;
        }
        confirmChoice(profile, instance, confirmedBinding);
        return new Resolution(profile, instance, confirmedBinding, current.fingerprint(), false, true);
    }

    private String choiceBinding(String currentBinding) {
        return localPathChange() == LocalWorldIdentity.PathChange.COPIED ? "singleplayer:" + localIdentity.newCopyId() : currentBinding;
    }

    private void saveChoice(WorldProfile profile, MapInstance instance, String confirmedBinding, String fingerprint) throws IOException {
        if (confirmedBinding != null) store.bind(profile, confirmedBinding);
        store.addFingerprint(instance, dimension, fingerprint);
        instance.lastUsedAt = System.currentTimeMillis();
        store.saveProfiles();
    }

    private void confirmChoice(WorldProfile profile, MapInstance instance, String confirmedBinding) throws IOException {
        if (localPathChange() != LocalWorldIdentity.PathChange.NONE) {
            localIdentity.confirm(confirmedBinding.substring("singleplayer:".length()));
            cachedBinding = confirmedBinding;
            binding = selectedBinding = confirmedBinding;
        }
        selectedProfile = profile;
        selectedInstance = instance;
        awaitingChoice = declined = false;
    }

    /** Suppress recording for this identity until the level or fingerprint changes. */
    public void skip(WorldProfile profile) { selectedProfile = profile; selectedInstance = null; awaitingChoice = false; declined = true; }
    public void reset() {
        binding = fingerprint = dimension = serverIdentity = selectedBinding = selectedFingerprint = null;
        selectedLevel = null; selectedProfile = null; selectedInstance = null; awaitingChoice = declined = waitingForServerIdentity = false;
        respawnGeneration++;
        cachedConnection = null; cachedBinding = null; localIdentity = null; cachedIdentityError = null;
    }

    public static String normalizeAddress(String input) {
        if (input == null || input.isBlank()) return null;
        String s = input.trim(), host, port = "25565";
        if (s.startsWith("[")) {
            int end = s.indexOf(']'); if (end < 0) return null;
            host = s.substring(1, end);
            String rest = s.substring(end + 1);
            if (!rest.isEmpty()) { if (!rest.startsWith(":")) return null; port = rest.substring(1); }
        } else {
            int first = s.indexOf(':'), last = s.lastIndexOf(':');
            if (first >= 0 && first == last) { host = s.substring(0, first); port = s.substring(first + 1); }
            else host = s;
        }
        try {
            int number = Integer.parseInt(port); if (number < 1 || number > 65535 || host.isBlank()) return null;
            if (host.indexOf(':') >= 0) {
                InetAddress ip = InetAddress.getByName(host);
                if (!(ip instanceof Inet6Address)) return null;
                host = "[" + ip.getHostAddress().toLowerCase(Locale.ROOT) + "]";
            } else host = IDN.toASCII(host).toLowerCase(Locale.ROOT);
            return host + ":" + number;
        } catch (Exception e) { return null; }
    }
    private static String addressHost(String address) {
        String normalized = normalizeAddress(address);
        return normalized == null ? null : normalized.substring(0, normalized.lastIndexOf(':'));
    }
}
