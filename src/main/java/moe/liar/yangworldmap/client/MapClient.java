package moe.liar.yangworldmap.client;

import com.google.gson.Gson;
import moe.liar.yangworldmap.YangWorldMap;
import moe.liar.yangworldmap.client.identity.WorldIdentity;
import moe.liar.yangworldmap.client.radar.EntityRadar;
import moe.liar.yangworldmap.client.render.EntityIconResolver;
import moe.liar.yangworldmap.client.render.WorldMarkers;
import moe.liar.yangworldmap.client.ui.MapUi;
import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.config.ServerPolicy;
import moe.liar.yangworldmap.config.SettingKey;
import moe.liar.yangworldmap.config.SettingKeys;
import moe.liar.yangworldmap.core.*;
import moe.liar.yangworldmap.network.ClientBridge;
import moe.liar.yangworldmap.network.CollaborationMessages;
import moe.liar.yangworldmap.network.Network;
import moe.liar.yangworldmap.storage.WorldDataStore;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import dev.fallacy.lib.ui.client.ClientUi;
import dev.fallacy.lib.ui.client.ToastKind;
import java.io.IOException;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;

/** Client-thread owner of connection-scoped state. No common entry references this class. */
public final class MapClient implements ClientBridge {
    private static final Gson GSON = new Gson();
    private static MapClient singleton;
    private final Minecraft minecraft = Minecraft.getInstance();
    private final Path root;
    private final MapSettings settings;
    private final WorldDataStore data;
    private final TerrainEngine terrain;
    private final WorldIdentity identity;
    private final EntityRadar radar = new EntityRadar();
    private final NavigationController nav;
    private WorldProfile profile;
    private MapInstance instance;
    private List<Waypoint> points = new ArrayList<>();
    private static final class Journey {
        final List<Waypoint> points;
        final List<WaypointManager.Group> groups;
        final List<Route> routes;
        final Track track;
        final long[] versions = new long[4];
        final long[] saved = new long[4];
        final boolean[] failed = new boolean[4];
        Journey(List<Waypoint> points, List<WaypointManager.Group> groups, List<Route> routes, Track track) {
            this.points = points; this.groups = groups; this.routes = routes; this.track = track;
        }
        boolean dirty() {
            for (int n = 0; n < saved.length; n++) if (failed[n] || saved[n] != versions[n]) return true;
            return false;
        }
    }
    private final Map<String, Journey> unsavedJourneys = new LinkedHashMap<>();
    private final ExecutorService journeyIo = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "yangworldmap-journey-io");
        t.setDaemon(true);
        return t;
    });
    private volatile Future<?> activeJourneyWrite;
    private final ConcurrentLinkedQueue<Runnable> completedJourneyCallbacks = new ConcurrentLinkedQueue<>();
    private Journey activeJourney;
    private String dataError;
    private long waypointRevision;
    private List<WaypointManager.Group> groups = new ArrayList<>();
    private List<Route> routes = new ArrayList<>();
    private Track track = new Track();
    private String dimension = "minecraft:overworld", mode = "auto", connectionFingerprint = "";
    private String serverIdentity;
    private record ModeKey(String instance,String dimension) {}
    private record CachedModes(String json,Map<String,String> modes) {}
    private final Map<ModeKey,CachedModes> dimensionModes = new HashMap<>();
    private boolean protocolCompatible, claimActionsSupported;
    private Set<String> negotiatedCapabilities = Set.of();
    private int recordingRadius = -1;
    private Object lastLevel;
    private int layer, ticks, operatorLevel;
    private boolean fixedLayer, skip, admin, terrainReady;
    private Boolean configuredFollowLayer;
    private final CaveDetector cave = new CaveDetector();
    private final DeathTracker deathTracker = new DeathTracker();
    private final Set<String> unsavedDeaths = new HashSet<>();
    private Waypoint pendingDeath;
    private final Set<String> knownPersonalWaypointIds = new HashSet<>();
    private final CollaborationState collaboration = new CollaborationState();

    public record TeamContact(String id, String name, String dimension, double x, double y, double z, long expiresAt) {}
    public record Claim(String id, String dimension, int minX, int minZ, int maxX, int maxZ, String label, int color) {}

    public static MapClient get() {
        if (singleton == null) singleton = new MapClient();
        return singleton;
    }
    /** Event hooks must not initialize the client service graph while worlds are constructing. */
    public static MapClient getIfInitialized() { return singleton; }
    public static void reloadIfPresent() { if (singleton != null) singleton.terrain.refreshColors(); }
    public static void shutdownIfPresent() { if (singleton != null) singleton.shutdown(); }
    private MapClient() {
        root = minecraft.gameDirectory.toPath().resolve("yangworldmap");
        settings = new MapSettings(root);
        data = new WorldDataStore(root);
        terrain = new TerrainEngine(root);
        identity = new WorldIdentity(data);
        identity.setNaming(m -> m.getSingleplayerServer() != null ? m.getSingleplayerServer().getWorldData().getLevelName()
                        : m.getCurrentServer() != null && m.getCurrentServer().name != null && !m.getCurrentServer().name.isBlank() ? m.getCurrentServer().name
                        : Component.translatable("yangworldmap.client.local_world").getString(),
                n -> Component.translatable("yangworldmap.client.default_map", n).getString());
        this.nav = new NavigationController(this, radar);
        ClientBridge.install(this);
    }
    public Path root() { return root; }
    public MapSettings settings() { return settings; }
    public WorldDataStore data() { return data; }
    public TerrainEngine terrain() { return terrain; }
    public WorldProfile profile() { return profile; }
    public MapInstance instance() { return instance; }
    public String instanceId() { return instance == null ? null : instance.id; }
    public String dimension() { return dimension; }
    public List<String> dimensions() {
        Set<String> known = new TreeSet<>(); known.add(dimension);
        if (instance != null) known.addAll(instance.fingerprints.keySet());
        points.forEach(p -> known.add(p.dimension));
        if (minecraft.getConnection() != null) minecraft.getConnection().levels().forEach(k -> known.add(k.identifier().toString()));
        return List.copyOf(known);
    }
    public String recordingStatus() { return dataError != null ? dataError : instance == null ? Component.translatable("yangworldmap.ui.identity_pending").getString() : skip ? Component.translatable("yangworldmap.client.recording_paused").getString() : terrain.status(); }
    /** A failed load leaves its files untouched; the UI can show this reason and disable editing. */
    public boolean dataReadOnly() { return dataError != null || instance == null; }
    public String dataReadOnlyReason() { return dataError; }
    public boolean readOnly() { return dataReadOnly(); }
    public String readOnlyReason() { return dataError != null ? dataError : instance == null ? Component.translatable("yangworldmap.client.select_profile_instance").getString() : ""; }
    public long waypointRevision() { return waypointRevision + collaboration.publicPointsRevision(); }
    public void markWaypointsChanged() {
        waypointRevision++;
        if (activeJourney != null) {
            activeJourney.versions[0]++;
            // Route files contain waypoint snapshots, including mutable shared objects.
            Map<String, Waypoint> byId = new HashMap<>();
            for (Waypoint point : points) if (point.id != null) byId.put(point.id, point);
            nav.onWaypointsChanged(byId, knownPersonalWaypointIds);
        }
    }
    public void markGroupsChanged() { waypointRevision++; if (activeJourney != null) activeJourney.versions[1]++; }
    public void markRoutesChanged() { if (activeJourney != null) activeJourney.versions[2]++; }
    public void markTrackChanged() { if (activeJourney != null) activeJourney.versions[3]++; }
    public Navigation navigation() { return nav.navigation(); }
    public List<Waypoint> waypoints() { return points; }
    public List<WaypointManager.Group> groups() { return groups; }
    public List<Route> routes() { return routes; }
    public Track track() { return track; }
    /** Read-only view of the server's public waypoints. */
    public List<Waypoint> publicWaypoints() { return collaboration.publicPoints(); }
    public boolean isPublicWaypoint(Waypoint w) { return CollaborationState.isPublic(w); }
    public List<TeamContact> teamPositions() { return collaboration.team(); }
    public List<Claim> claims() { return collaboration.claims(); }
    public List<RadarContact> radar() { return radar.contacts(); }
    public List<RadarContact> radar(float partialTick) { return radar.contacts(partialTick); }
    public Entity radarEntity(String id) { return radar.trackedEntity(id); }
    public boolean protocolCompatible() { return protocolCompatible; }
    public Set<String> negotiatedCapabilities() { return negotiatedCapabilities; }
    public int layer() { return layer; }
    public boolean fixedLayer() { return fixedLayer; }
    public String mode() { return mode; }
    public boolean active() { return instance != null && terrainReady && minecraft.level != null && minecraft.player != null; }
    public boolean administrator() { return admin; }
    public ServerPolicy adminPolicy() { return collaboration.adminPolicy(); }
    public long adminPolicyVersion() { return collaboration.adminPolicyVersion(); }
    public void onPlayerRespawn() { identity.onPlayerRespawn(); }
    public int respawnGeneration() { return identity.respawnGeneration(); }
    public boolean enabled(String key) { return settings.bool(key, instanceId(), dimension); }
    public boolean enabled(SettingKey<Boolean> key) { return settings.get(key, instanceId(), dimension); }
    public Coordinates.Position currentPosition() {
        var p = minecraft.player;
        return p == null ? new Coordinates.Position(0, null, 0, dimension) : new Coordinates.Position(p.getX(), p.getY(), p.getZ(), dimension);
    }
    public double coordinateScale() { return minecraft.level == null ? 1 : minecraft.level.dimensionType().coordinateScale(); }
    public String defaultModeForDimension(String dim) {
        String json = settings.get(SettingKeys.MAP_TYPE_DIMENSION_MODES, instanceId(), dim);
        var key=new ModeKey(instanceId(),dim);var cached=dimensionModes.get(key);
        if(cached==null||!cached.json().equals(json)) {
            Map<String,String> modes=new HashMap<>();
            try { var overrides=com.google.gson.JsonParser.parseString(json);if(overrides.isJsonObject())for(var entry:overrides.getAsJsonObject().entrySet()) {
                if(entry.getValue().isJsonPrimitive()){String value=entry.getValue().getAsString();if(Set.of("surface","cave").contains(value))modes.put(entry.getKey(),value);}
            }}catch(RuntimeException ignored){}
            if(dimensionModes.size()>=256)dimensionModes.clear();cached=new CachedModes(json,Map.copyOf(modes));dimensionModes.put(key,cached);
        }
        String selected=cached.modes().get(dim);if(selected!=null)return selected;
        try { var info=terrain.dimensionMetadata(dim); if(info!=null && Set.of("surface","cave").contains(info.defaultMode())) return info.defaultMode(); }
        catch(IOException ignored) { }
        if(minecraft.level!=null && dim.equals(dimension))return minecraft.level.dimensionType().hasCeiling()?"cave":"surface";
        return "surface";
    }
    public boolean caveMode() {
        return caveFor(mode);
    }
    public boolean minimapCaveMode() {
        return caveFor(enabled(SettingKeys.MINIMAP_SYNC_MAP_TYPE) ? mode : settings.get(SettingKeys.MINIMAP_MAP_TYPE, instanceId(), dimension));
    }
    private boolean caveFor(String selectedMode) {
        if (!enabled(SettingKeys.CAVE_ENABLED) || !enabled(SettingKeys.MAP_TYPE_CAVE_ENABLED)) return false;
        if (defaultModeForDimension(dimension).equals("cave") && (!dimension.equals("minecraft:the_nether") || enabled(SettingKeys.CAVE_NETHER_ENABLED)) && !selectedMode.equals("surface")) return true;
        return selectedMode.equals("cave") || (selectedMode.equals("auto") && enabled(SettingKeys.CAVE_AUTO) && cave.underground());
    }
    public boolean setMode(String value) {
        if (value == null || !Set.of("surface", "auto", "cave").contains(value)) return false;
        var effective = settings.effective(SettingKeys.WORLDMAP_MAP_TYPE, instanceId(), dimension);
        if (effective.locked()) {
            mode = Objects.toString(effective.value(), "auto");
            return Objects.equals(value, effective.value());
        }
        if (instance != null) settings.setWorld(instance.id, SettingKeys.WORLDMAP_MAP_TYPE, value);
        else settings.setGlobal(SettingKeys.WORLDMAP_MAP_TYPE, value);
        mode = settings.get(SettingKeys.WORLDMAP_MAP_TYPE, instanceId(), dimension);
        return true;
    }
    public void setLayer(int value) {
        var level = minecraft.level; if (level == null) return;
        int h = settings.get(SettingKeys.CAVE_LAYER_HEIGHT, instanceId(), dimension);
        int minimum = Math.max(level.getMinY(), settings.get(SettingKeys.CAVE_MIN_Y, instanceId(), dimension));
        int maximum = Math.min(level.getMaxY() - 1, settings.get(SettingKeys.CAVE_MAX_Y, instanceId(), dimension));
        int low = Math.max(0, Math.floorDiv(minimum - level.getMinY(), h));
        int high = Math.max(low, Math.floorDiv(maximum - level.getMinY(), h));
        layer = Math.max(low, Math.min(high, value)); fixedLayer = true;
    }
    public void followLayer() { fixedLayer = false; updateCave(); }
    public void tick() {
        drainJourneyCallbacks();
        ticks++;
        if (ticks % 100 == 0) persistJourneyAsync();
        if (minecraft.level == null || minecraft.player == null) {
            if (lastLevel != null) ClientBridge.disconnectedFromServer();
            return;
        }
        String newDimension = minecraft.level.dimension().identifier().toString();
        boolean dimensionChanged = !newDimension.equals(dimension);
        boolean changed = lastLevel != minecraft.level || dimensionChanged;
        if (changed) {
            boolean confirmDimension = lastLevel != null && dimensionChanged;
            lastLevel = minecraft.level; dimension = newDimension;
            nav.onDimensionChanged();
            radar.clear(); collaboration.clearTeam(); cave.reset();
            layer = 0; fixedLayer = false; configuredFollowLayer = null; track.disconnect(); skip = false;
            resolveIdentity(true, confirmDimension && enabled(SettingKeys.PROFILE_CONFIRM_DIMENSION_CHANGE));
        } else if (ticks % 20 == 0) resolveIdentity(false, false);
        if (instance != null && dataError == null && !terrainReady && ticks % 20 == 0) terrainReady = terrain.activateResult(instance.id, dimension).success();
        if (!terrainReady) terrain.setRecording(false);
        mode = settings.get(SettingKeys.WORLDMAP_MAP_TYPE, instanceId(), dimension);
        boolean followLayer = enabled(SettingKeys.CAVE_FOLLOW_LAYER);
        if (configuredFollowLayer == null || configuredFollowLayer != followLayer) {
            fixedLayer = !followLayer;
            configuredFollowLayer = followLayer;
        }
        updateCave();
        MapUi.tick();
        ClientShortcuts.handleKeys(this);
        nav.tickDisabledOrInvalidRoute(enabled(SettingKeys.NAVIGATION_ENABLED), routes);
        if (!active()) return;
        if (skip) { terrain.setRecording(false); radar.clear(); return; }
        String allowed = settings.get(SettingKeys.TERRAIN_ALLOWED_DIMENSIONS, instance.id, dimension);
        boolean dimensionAllowed = allowed.equals("*") || Arrays.stream(allowed.split(",")).anyMatch(dimension::equals);
        int layerHeightSetting = settings.get(SettingKeys.CAVE_LAYER_HEIGHT, instance.id, dimension);
        if (!terrain.setLayerHeightResult(layerHeightSetting).success()) {
            terrainReady=false; terrain.setRecording(false); return;
        }
        terrain.setRecording(enabled(SettingKeys.TERRAIN_RECORDING) && dimensionAllowed);
        terrain.setCacheBudgets(
                settings.get(SettingKeys.PERFORMANCE_CACHE_SIZE_MB, instance.id, dimension),
                settings.get(SettingKeys.PERFORMANCE_GPU_CACHE_SIZE_MB, instance.id, dimension));
        terrain.setDiskWrites(enabled(SettingKeys.TERRAIN_WRITE_CACHE));
        terrain.setLayer(caveMode() || minimapCaveMode() ? layer : -1);
        int radius = settings.get(SettingKeys.TERRAIN_RECORDING_RADIUS, instance.id, dimension);
        if (radius != recordingRadius) { terrain.setRecordingRadius(radius); recordingRadius = radius; }
        int sampleLayer = Math.max(0, Math.floorDiv(minecraft.player.getBlockY() - minecraft.level.getMinY(), layerHeightSetting));
        terrain.setSampleLayer(caveMode() || minimapCaveMode() ? sampleLayer : -1);
        terrain.setStyle(settings.get(SettingKeys.WORLDMAP_COLOR_MODE, instance.id, dimension));
        terrain.setHeightShading(enabled(SettingKeys.WORLDMAP_HEIGHT_SHADING));
        terrain.setLayerView(enabled(SettingKeys.LAYERS_HEIGHT) ? "height"
                : enabled(SettingKeys.LAYERS_BIOME) ? "biome"
                : enabled(SettingKeys.LAYERS_LIGHT) || enabled(SettingKeys.LAYERS_UNLIT) ? "light" : "color");
        terrain.tick(minecraft.level, minecraft.player);
        radar.tick(minecraft.level, minecraft.player, settings, instance.id, layer, caveMode());
        checkDeath();
        nav.tickActive(dimension, minecraft.player.getX(), minecraft.player.getY(), minecraft.player.getZ(),
                settings.get(SettingKeys.NAVIGATION_ARRIVAL_DISTANCE, instance.id, dimension),
                settings.get(SettingKeys.NAVIGATION_ARRIVAL_HEIGHT, instance.id, dimension),
                !enabled(SettingKeys.NAVIGATION_CLEAR_ON_ARRIVAL));
        collaboration.expireTeam(System.currentTimeMillis());
        if (ticks % 20 == 0) {
            long now = System.currentTimeMillis();
            var player = minecraft.player;
            boolean removedTemp = points.removeIf(w -> "temporary".equals(w.type)
                    && w.deletedAt == 0
                    && Objects.equals(dimension, w.dimension)
                    && now - w.createdAt >= 10_000L
                    && Math.hypot(w.x - player.getX(), w.z - player.getZ()) <= 6.0
                    && (w.y == null || Math.abs(w.y - player.getY()) <= 12.0));
            if (removedTemp) {
                markWaypointsChanged();
                notify("yangworldmap.ui.temporary_arrived", "", "info");
            }
        }
        if (ticks % 20 == 0 && enabled(SettingKeys.NAVIGATION_TRACK)) {
            var p = minecraft.player;
            if (!track.segments.isEmpty()) {
                var segment = track.segments.getLast();
                if (!segment.isEmpty()) {
                    var previous = segment.getLast();
                    if (Math.hypot(p.getX()-previous.x(),p.getZ()-previous.z()) > 128) track.disconnect();
                }
            }
            if (track.enabled) markTrackChanged();
            track.add(new Track.Point(dimension,p.getX(),p.getY(),p.getZ(),System.currentTimeMillis()));
        }
    }
    private boolean createdInstance;
    private void resolveIdentity(boolean changed, boolean requireChoice) {
        try {
            var resolved = identity.resolve(minecraft, requireChoice);
            String fingerprint = resolved.fingerprint();
            boolean fingerprintChanged = !Objects.equals(connectionFingerprint, fingerprint);
            boolean confirmationLost = instance != null && resolved.needsChoice();
            boolean instanceChanged = !Objects.equals(instanceId(), resolved.instance() == null ? null : resolved.instance().id);
            if (skip && !changed && !fingerprintChanged && !resolved.needsChoice()) return;
            if (!changed && !fingerprintChanged && !confirmationLost && !instanceChanged && dataError == null) return;
            connectionFingerprint = fingerprint;
            if (resolved.needsChoice()) {
                persistJourney(); resetInstance(); profile = resolved.profile(); dataError = null;
                if (!skip) MapUi.openProfiles();
            } else if (resolved.instance() != null) { createdInstance = resolved.created(); activate(resolved.profile(), resolved.instance()); }
            else { if (instance != null) { persistJourney(); resetInstance(); } profile = resolved.profile(); terrainReady = false; terrain.setRecording(false); }
        } catch (IOException | RuntimeException ex) { failReadOnly("yangworldmap.client.profile_read_failed", ex); }
    }
    public void chooseInstance(String profileId, String instanceId) {
        try {
            for (WorldProfile p : data.profiles()) if (p.id.equals(profileId))
                for (MapInstance i : p.instances) if (i.id.equals(instanceId)) {
                    identity.choose(p, i, minecraft); skip = false; activate(p, i); return;
                }
            throw new IllegalArgumentException(Component.translatable("yangworldmap.client.unknown_instance").getString());
        } catch (IOException | RuntimeException ex) { failReadOnly("yangworldmap.client.instance_select_failed", ex); }
    }
    public void createInstance(String name) {
        try {
            if (identity.fingerprint() == null) throw new IllegalStateException(Component.translatable("yangworldmap.client.wait_for_spawn").getString());
            var created = identity.createInstance(minecraft, profile, name);
            skip = false;
            activate(created.profile(), created.instance());
        } catch (IOException | RuntimeException ex) { failReadOnly("yangworldmap.client.instance_create_failed", ex); }
    }
    /** Map data could not be read or chosen: stop recording and make every editor read-only until resolved. */
    private void failReadOnly(String title, Exception ex) {
        terrainReady = false; terrain.setRecording(false);
        dataError = Component.translatable("yangworldmap.data.read_only", Objects.toString(ex.getMessage(), ex.getClass().getSimpleName())).getString();
        report(title, ex);
    }
    public String profileBinding() { return identity.binding(); }
    public String identityFingerprint() { return identity.fingerprint(); }
    public String identityChoiceReason() {
        return switch(identity.localPathChange()) {
            case MOVED -> Component.translatable("yangworldmap.identity.moved").getString();
            case COPIED -> Component.translatable("yangworldmap.identity.copied").getString();
            default -> "";
        };
    }
    public void bindProfile(String profileId) throws IOException {
        WorldProfile selected = data.profiles().stream().filter(p -> p.id.equals(profileId)).findFirst().orElseThrow();
        String binding = identity.binding();
        if (binding == null || binding.isBlank()) throw new IllegalStateException(Component.translatable("yangworldmap.client.no_world_binding").getString());
        if (instance != null && profile != selected) {
            persistJourney();
            skipRecording(); resetInstance();
        }
        Map<WorldProfile, List<String>> previous = new LinkedHashMap<>();
        for (WorldProfile p : data.profiles()) previous.put(p, new ArrayList<>(p.bindings));
        try {
            for (WorldProfile old : data.profiles()) old.bindings.remove(binding);
            data.bind(selected, binding); data.saveProfiles(); profile = selected;
        } catch (IOException | RuntimeException ex) {
            previous.forEach((p, values) -> { p.bindings.clear(); p.bindings.addAll(values); });
            throw ex;
        }
    }
    public void skipRecording() { identity.skip(profile); skip = true; terrain.setRecording(false); radar.clear(); nav.clearTrackedPlayer(); track.disconnect(); }
    public void deleteProfile(WorldProfile target, Path backup) throws IOException {
        for (MapInstance member : target.instances) {
            Journey journey = unsavedJourneys.get(member.id);
            if (journey != null && !persistJourney(member.id, journey)) {
                throw new IOException(Component.translatable("yangworldmap.ui.save_failed_retry").getString());
            }
        }
        boolean activeProfile = profile == target;
        MapInstance previous = activeProfile ? instance : null;
        try {
            var saved = previous == null ? terrain.flushResult() : terrain.activateResult(null, dimension);
            if (!saved.success()) throw new IOException(saved.error());
            data.deleteProfile(target, backup);
        } catch (IOException | RuntimeException failure) {
            if (previous != null) terrainReady = terrain.activateResult(previous.id, dimension).success();
            throw failure;
        }
        for (MapInstance deleted : target.instances) unsavedJourneys.remove(deleted.id);
        if (activeProfile) {
            profile = null;
            skipRecording();
            resetInstance();
        }
    }
    private void resetInstance() {
        if (instance != null) MapChat.clearPreviews();
        if (instance != null && activeJourney != null && !activeJourney.dirty())
            unsavedJourneys.remove(instance.id, activeJourney);
        activeJourney = null;
        instance = null; terrainReady = false; points = new ArrayList<>(); groups = new ArrayList<>(); routes = new ArrayList<>(); track = new Track();
        pendingDeath = null; deathTracker.reset(); nav.reset(); radar.clear();
        waypointRevision++;
        cave.reset(); fixedLayer = false; layer = 0;
        terrain.activate(null, dimension);
    }
    private void activate(WorldProfile p, MapInstance i) throws IOException {
        if (instance != null && instance.id.equals(i.id) && dataError == null) { terrainReady = terrain.activateResult(i.id, dimension).success(); return; }
        persistJourney();
        // Always inspect all on-disk files before using retained edits, including future versions.
        List<Waypoint> loadedPoints;
        List<WaypointManager.Group> loadedGroups;
        List<Route> loadedRoutes;
        Track loadedTrack;
        loadedPoints = loadData(i.id, "waypoints", () -> data.loadWaypoints(i.id));
        loadedGroups = loadData(i.id, "groups", () -> data.loadGroups(i.id));
        loadedRoutes = loadData(i.id, "routes", () -> data.loadRoutes(i.id));
        loadedTrack = loadData(i.id, "track", () -> data.loadTrack(i.id));
        Journey loadedJourney = new Journey(loadedPoints, loadedGroups, loadedRoutes, loadedTrack);
        Journey retained = unsavedJourneys.get(i.id);
        if (retained != null) { loadedPoints = retained.points; loadedGroups = retained.groups; loadedRoutes = retained.routes; loadedTrack = retained.track; }
        Waypoint loadedDeath = loadedPoints.stream().filter(w -> w.deathPending && "death".equals(w.type)).max(Comparator.comparingLong(w -> w.createdAt)).orElse(null);
        if (!Objects.equals(instanceId(), i.id)) MapChat.clearPreviews();
        resetInstance(); profile = p; instance = i; points = loadedPoints; groups = loadedGroups; routes = loadedRoutes; track = loadedTrack; pendingDeath = loadedDeath; dataError = null;
        knownPersonalWaypointIds.clear(); for (Waypoint point : points) if (point.id != null) knownPersonalWaypointIds.add(point.id);
        activeJourney = retained != null ? retained : loadedJourney;
        unsavedJourneys.put(i.id, activeJourney);
        if (loadedDeath != null) deathTracker.restore(loadedDeath.id.startsWith("death:") ? loadedDeath.id.substring(6) : loadedDeath.id);
        waypointRevision++;
        track.disconnect(); terrainReady = terrain.activateResult(i.id, dimension).success();
        // Recognising a known map is the normal case and stays silent; only a new map is announced.
        if (createdInstance) notify("yangworldmap.client.map_created", p.name + " / " + i.name, "info");
        createdInstance = false;
    }
    @FunctionalInterface private interface DataLoader<T> { T load() throws IOException; }
    private <T> T loadData(String instanceId, String kind, DataLoader<T> loader) throws IOException {
        try { return loader.load(); }
        catch (WorldDataStore.UnsupportedVersionException ex) { throw ex; }
        catch (IOException | RuntimeException ex) {
            try { data.restoreBackup(instanceId, kind); }
            catch (IOException | RuntimeException recovery) { ex.addSuppressed(recovery); throw new IOException(kind + ": " + Objects.toString(ex.getMessage(), ex.getClass().getSimpleName()), ex); }
            T restored = loader.load();
            notify("yangworldmap.data.restored.title", Component.translatable("yangworldmap.data.restored.message", Component.translatable("yangworldmap.data.kind." + kind)).getString(), "warning");
            return restored;
        }
    }
    private void updateCave() {
        var level = minecraft.level; var player = minecraft.player;
        if (level == null || player == null) return;
        int height = settings.get(SettingKeys.CAVE_LAYER_HEIGHT, instanceId(), dimension);
        layer = cave.update(level, player, height, fixedLayer, layer);
        int min = settings.get(SettingKeys.CAVE_MIN_Y, instanceId(), dimension), max = settings.get(SettingKeys.CAVE_MAX_Y, instanceId(), dimension);
        int currentFloor = level.getMinY() + layer * height;
        if (currentFloor < min || currentFloor > max) { boolean fixed = fixedLayer; setLayer(layer); fixedLayer = fixed; }
    }
    static boolean isNaturalCaveRoof(BlockState state) { return CaveDetector.isNaturalCaveRoof(state); }
    public Waypoint newWaypoint(double x, Double y, double z, String dim, String source) {
        Waypoint point = new Waypoint(); point.name = Component.translatable("yangworldmap.client.default_waypoint", points.stream().filter(w -> w.deletedAt == 0).count() + 1).getString();
        point.x = x; point.y = y; point.z = z; point.dimension = dim; point.ySource = source;
        point.color = java.awt.Color.HSBtoRGB((float) ((points.size() * 0.61803398875) % 1), .7f, 1) & 0xffffff;
        if (caveMode()) point.layer = layer;
        return point;
    }
    public void createWaypoint(double x, Double y, double z, String dim, String source) { MapUi.editWaypoint(newWaypoint(x,y,z,dim,source)); }
    public Waypoint createTemporaryWaypoint(double x, Double y, double z, String dim, String source) {
        if (dataReadOnly()) {
            notify("yangworldmap.ui.save_failed", readOnlyReason(), "warning");
            return null;
        }
        Waypoint point = new Waypoint();
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
        point.name = Component.translatable("yangworldmap.ui.create_temporary").getString() + " (" + bx + ", " + bz + ")";
        point.x = x; point.y = y; point.z = z; point.dimension = dim; point.ySource = source;
        point.type = "temporary"; point.group = WaypointManager.GROUP_TEMPORARY;
        point.color = 0x55d8ff; point.beam = true;
        if (caveMode()) point.layer = layer;
        points.add(point);
        knownPersonalWaypointIds.add(point.id);
        waypointRevision++;
        notify("yangworldmap.ui.temporary_created", bx + ", " + bz, "success");
        return point;
    }
    public void editWaypoint(Waypoint point) { MapUi.editWaypoint(point); }
    public enum SaveResult { REJECTED, SAVED, ACCEPTED_PENDING }
    /** REJECTED leaves the model untouched; SAVED includes the waypoint and its group;
     * ACCEPTED_PENDING retains edits for retry if either write fails. */
    public SaveResult acceptWaypoint(Waypoint point) {
        if (!active() || dataReadOnly()) { notify("yangworldmap.ui.save_failed", dataError == null ? Component.translatable("yangworldmap.client.select_profile_instance").getString() : dataError, "warning"); return SaveResult.REJECTED; }
        if (!WaypointValidator.isValidAccepted(point)) return SaveResult.REJECTED;
        point.updatedAt = System.currentTimeMillis();
        int index = -1; for (int n = 0; n < points.size(); n++) if (Objects.equals(points.get(n).id, point.id)) { index = n; break; }
        if (index < 0) points.add(point); else points.set(index, point);
        boolean newGroup = point.group != null && !point.group.isBlank() && groups.stream().noneMatch(g -> point.group.equals(g.name));
        if (newGroup) { groups.add(new WaypointManager.Group(point.group)); markGroupsChanged(); }
        markWaypointsChanged();
        boolean saved = saveWaypointEdits(point.group != null && !point.group.isBlank());
        return saved ? SaveResult.SAVED : SaveResult.ACCEPTED_PENDING;
    }
    /** Compatibility: true only when the accepted edit has been written. */
    public boolean saveWaypoint(Waypoint point) { return acceptWaypoint(point) == SaveResult.SAVED; }
    /** Persist bulk edits, retaining the exact instance's list for retry on failure. */
    public boolean saveAllWaypoints() {
        if (!active() || dataReadOnly()) { notify("yangworldmap.ui.save_failed", readOnlyReason(), "warning"); return false; }
        return saveWaypointEdits(false);
    }
    private boolean saveWaypointEdits(boolean includeGroups) {
        boolean saved = saveJourneyParts(instance.id, activeJourney, includeGroups ? 2 : 1);
        if (saved) waypointRevision++;
        else notify("yangworldmap.client.waypoint_write_failed", Component.translatable("yangworldmap.ui.save_failed_retry").getString(), "warning");
        return saved;
    }
    public void deleteWaypoint(Waypoint point) { if (point == null || !active() || dataReadOnly()) return; point.deletedAt = System.currentTimeMillis(); saveWaypoint(point); }
    public void restoreWaypoint(Waypoint point) { if (point == null || !active() || dataReadOnly()) return; point.deletedAt = 0; saveWaypoint(point); }
    public void temporaryTarget(double x, Double y, double z, String dim) { nav.temporaryTarget(x, y, z, dim); }
    public void navigateTo(Waypoint point) { nav.navigateTo(point); }
    public void cancelNavigation() { nav.cancelNavigation(); }
    public void trackPlayer(String id) { nav.trackPlayer(id); }
    /** Save the current temporary target as a permanent waypoint and keep it selected. */
    public boolean saveTemporaryTarget() { return nav.saveTemporaryTarget(); }
    public boolean navigateViaPortal(Waypoint destination) { return nav.navigateViaPortal(destination); }
    /** Start or resume a route at its current point. */
    public boolean navigateRoute(Route route) { return nav.navigateRoute(route); }
    void handleRouteArrival(Waypoint target) { nav.handleRouteArrival(target); }
    public boolean canTeleport(String targetDimension, double x, Double y, double z) {
        if (!active() || !enabled(SettingKeys.NAVIGATION_TELEPORT) || y == null || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z) || !Objects.equals(targetDimension, dimension)) return false;
        var connection = minecraft.getConnection();
        return connection != null && (connection.getCommands().getRoot().getChild("teleport") != null || connection.getCommands().getRoot().getChild("tp") != null);
    }
    public boolean canTeleport(Waypoint point) {
        return point != null && canTeleport(point.dimension, point.x, point.y, point.z);
    }
    public boolean teleportTo(String targetDimension, double x, double y, double z) {
        if (!canTeleport(targetDimension, x, y, z)) return false;
        String command = minecraft.getConnection().getCommands().getRoot().getChild("teleport") != null ? "teleport" : "tp";
        minecraft.getConnection().sendCommand(String.format(Locale.ROOT, "%s @s %.3f %.3f %.3f", command, x, y, z));
        return true;
    }
    public boolean teleportTo(Waypoint point) {
        return point != null && point.y != null && teleportTo(point.dimension, point.x, point.y, point.z);
    }
    public Long slimeSeed(String dim) {
        if (!"minecraft:overworld".equals(dim)) return null;
        var server = minecraft.getSingleplayerServer();
        if (server == null) return null;
        return server.getWorldGenSettings().options().seed();
    }
    public static boolean isSlimeChunk(long seed, int chunkX, int chunkZ) {
        Random rnd = new Random(seed
                + (long) (chunkX * chunkX * 0x4c1906)
                + (long) (chunkX * 0x5ac0db)
                + (long) (chunkZ * chunkZ) * 0x4307a7L
                + (long) (chunkZ * 0x5f24f) ^ 0x3ad8025fL);
        return rnd.nextInt(10) == 0;
    }
    public boolean canClaimChunks() {
        return negotiatedCapabilities.contains("chunk_actions") && claimActionsSupported;
    }
    public boolean canForceloadChunks() {
        return negotiatedCapabilities.contains("chunk_actions") && (claimActionsSupported || operatorLevel >= 2);
    }
    public boolean sendChunkAction(String action, String dim, int minCx, int minCz, int maxCx, int maxCz) {
        if (!negotiatedCapabilities.contains("chunk_actions") || dim == null) return false;
        try {
            ClientBridge.sendChunkAction(GSON.toJson(new CollaborationMessages.ChunkActionRequest(action, dim, minCx, minCz, maxCx, maxCz)));
            notify("yangworldmap.ui.chunk_action_sent", "", "info");
            return true;
        } catch (RuntimeException ex) {
            notify("yangworldmap.ui.chunk_action_failed", Objects.toString(ex.getMessage(), ""), "warning");
            return false;
        }
    }
    private void checkDeath() {
        var player = minecraft.player;
        if (player == null) return;
        DeathTracker.Transition transition = deathTracker.update(player.getHealth() > 0, minecraft.gui.screen() instanceof DeathScreen, enabled(SettingKeys.DEATH_AUTO_CREATE));
        if (transition.createdEventId() != null) {
            String name = Component.translatable("yangworldmap.client.death_name", LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM-dd HH:mm")), moe.liar.yangworldmap.client.ui.UiLabels.dimension(dimension)).getString();
            pendingDeath = new WaypointManager(points).recordDeath(transition.createdEventId(), name, dimension, player.getX(), player.getY(), player.getZ(), System.currentTimeMillis(), settings.get(SettingKeys.DEATH_KEEP_COUNT, instance.id, dimension));
            pendingDeath.deathPending = true;
            if (player.getY() < minecraft.level.getMinY()) pendingDeath.note = Component.translatable("yangworldmap.client.void_death_warning").getString();
            if (saveWaypoint(pendingDeath)) unsavedDeaths.remove(instance.id);
            else unsavedDeaths.add(instance.id);
        } else if (transition.revivedEventId() != null && pendingDeath != null) {
            if (enabled(SettingKeys.DEATH_AUTO_NAVIGATE)) navigateTo(pendingDeath);
            pendingDeath.deathPending = false;
            if (saveWaypoint(pendingDeath)) unsavedDeaths.remove(instance.id);
            else unsavedDeaths.add(instance.id);
            pendingDeath = null;
        } else if (ticks % 20 == 0 && unsavedDeaths.contains(instance.id)) {
            if (activeJourney == null || !activeJourney.failed[0] || saveAllWaypoints()) unsavedDeaths.remove(instance.id);
        }
    }
    public void openSettings() { MapUi.openSettings(); }
    public void openProfiles() { MapUi.openProfiles(); }
    public void openWaypoints() { MapUi.openWaypoints(); }
    public void share(Waypoint point) {
        if (!enabled(SettingKeys.WAYPOINT_SHARING)) return;
        String text = "[YWM] " + point.name.replaceAll("[\\r\\n]", " ") + " x:" + (int)Math.floor(point.x) + (point.y == null ? "" : " y:" + (int)Math.floor(point.y)) + " z:" + (int)Math.floor(point.z) + " dim:" + point.dimension;
        minecraft.gui.setScreen(new ChatScreen(text, false));
    }
    public void notify(String title, String message, String kind) {
        ClientUi.toast(switch (kind.toLowerCase(Locale.ROOT)) { case "error" -> ToastKind.ERROR; case "warning" -> ToastKind.WARNING; case "success" -> ToastKind.SUCCESS; default -> ToastKind.INFO; }, Component.translatable(title), Component.literal(Objects.toString(message,"")));
    }
    public void report(String title, Exception ex) { YangWorldMap.LOGGER.error(title,ex); notify(title,Objects.toString(ex.getMessage(),ex.getClass().getSimpleName()),"error"); }
    private void saveJourneyPartData(String id, int part, List<Waypoint> wp, List<WaypointManager.Group> grp,
                                     List<Route> rte, Track trk) throws IOException {
        switch (part) {
            case 0 -> data.saveWaypoints(id, persistentWaypoints(wp));
            case 1 -> data.saveGroups(id, grp);
            case 2 -> data.saveRoutes(id, rte);
            case 3 -> data.saveTrack(id, trk);
            default -> throw new IllegalArgumentException("Unknown journey part: " + part);
        }
    }
    private boolean saveJourneyPart(String id, Journey journey, int part) {
        long version = journey.versions[part];
        if (!journey.failed[part] && journey.saved[part] == version) return true;
        try {
            saveJourneyPartData(id, part, journey.points, journey.groups, journey.routes, journey.track);
            journey.saved[part] = version; journey.failed[part] = false;
            return true;
        } catch (IOException | RuntimeException ex) {
            journey.failed[part] = true;
            YangWorldMap.LOGGER.warn("Map edits retained for retry: {}", id, ex);
            return false;
        }
    }
    private boolean saveJourneyParts(String id, Journey journey, int count) {
        awaitJourneyWrite();
        try {
            data.verifyInstance(id);
        } catch (IOException | RuntimeException ex) {
            YangWorldMap.LOGGER.warn("Map edits retained for retry: {}", id, ex);
            return false;
        }
        boolean saved = true;
        for (int part = 0; part < count; part++) saved &= saveJourneyPart(id, journey, part);
        return saved;
    }
    private void drainJourneyCallbacks() {
        Runnable cb;
        while ((cb = completedJourneyCallbacks.poll()) != null) cb.run();
    }
    private void awaitJourneyWrite() {
        Future<?> pending = activeJourneyWrite;
        if (pending != null && !pending.isDone()) {
            try { pending.get(); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            catch (Exception ex) { YangWorldMap.LOGGER.warn("Background journey save failed", ex); }
        }
        drainJourneyCallbacks();
    }
    static List<Waypoint> persistentWaypoints(List<Waypoint> src) {
        List<Waypoint> copy = new ArrayList<>(src.size());
        for (Waypoint w : src) {
            if (w == null) { copy.add(null); continue; }
            if ("temporary".equals(w.type)) continue;
            copy.add(w.copy());
        }
        return copy;
    }
    private static List<Waypoint> snapshotWaypoints(List<Waypoint> src) {
        List<Waypoint> copy = new ArrayList<>(src.size());
        for (Waypoint w : src) copy.add(w == null ? null : w.copy());
        return copy;
    }
    private static List<WaypointManager.Group> snapshotGroups(List<WaypointManager.Group> src) {
        List<WaypointManager.Group> copy = new ArrayList<>(src.size());
        for (WaypointManager.Group g : src) {
            if (g == null) { copy.add(null); continue; }
            WaypointManager.Group ng = new WaypointManager.Group(g.name);
            ng.enabled = g.enabled;
            copy.add(ng);
        }
        return copy;
    }
    private static List<Route> snapshotRoutes(List<Route> src) {
        List<Route> copy = new ArrayList<>(src.size());
        for (Route r : src) {
            if (r == null) { copy.add(null); continue; }
            Route nr = new Route();
            nr.id = r.id;
            nr.name = r.name;
            nr.current = r.current;
            nr.points = snapshotWaypoints(r.points);
            copy.add(nr);
        }
        return copy;
    }
    private static Track snapshotTrack(Track src) {
        Track copy = new Track();
        copy.enabled = src.enabled;
        copy.maxPoints = src.maxPoints;
        List<List<Track.Point>> segs = new ArrayList<>(src.segments.size());
        for (List<Track.Point> seg : src.segments) segs.add(new ArrayList<>(seg));
        copy.segments = segs;
        return copy;
    }
    private void persistJourneyAsync() {
        drainJourneyCallbacks();
        Future<?> pending = activeJourneyWrite;
        if (pending != null && !pending.isDone()) return;
        List<Runnable> tasks = new ArrayList<>();
        for (var entry : new ArrayList<>(unsavedJourneys.entrySet())) {
            String id = entry.getKey();
            Journey journey = entry.getValue();
            if (!journey.dirty() || (journey == activeJourney && dataError != null)) continue;
            long[] snapVersions = journey.versions.clone();
            boolean[] snapFailed = journey.failed.clone();
            long[] snapSaved = journey.saved.clone();
            // Deep-copy dirty payloads on the client thread so background serialization is race-free.
            List<Waypoint> wpSnap = (snapFailed[0] || snapSaved[0] != snapVersions[0]) ? snapshotWaypoints(journey.points) : null;
            List<WaypointManager.Group> grpSnap = (snapFailed[1] || snapSaved[1] != snapVersions[1]) ? snapshotGroups(journey.groups) : null;
            List<Route> rteSnap = (snapFailed[2] || snapSaved[2] != snapVersions[2]) ? snapshotRoutes(journey.routes) : null;
            Track trackSnap = (snapFailed[3] || snapSaved[3] != snapVersions[3]) ? snapshotTrack(journey.track) : null;
            if (wpSnap == null && grpSnap == null && rteSnap == null && trackSnap == null) continue;
            tasks.add(() -> {
                try {
                    data.verifyInstance(id);
                } catch (IOException | RuntimeException ex) {
                    YangWorldMap.LOGGER.warn("Async map edits retained for retry: {}", id, ex);
                    return;
                }
                boolean[] ok = new boolean[4];
                boolean[] attempted = {wpSnap != null, grpSnap != null, rteSnap != null, trackSnap != null};
                for (int part = 0; part < 4; part++) {
                    if (!attempted[part]) continue;
                    try { saveJourneyPartData(id, part, wpSnap, grpSnap, rteSnap, trackSnap); ok[part] = true; }
                    catch (IOException | RuntimeException ex) { YangWorldMap.LOGGER.warn("Async journey save part {} failed: {}", part, id, ex); }
                }
                completedJourneyCallbacks.add(() -> {
                    for (int part = 0; part < 4; part++) {
                        if (!attempted[part]) continue;
                        if (ok[part]) {
                            if (journey.saved[part] < snapVersions[part]) journey.saved[part] = snapVersions[part];
                            if (journey.versions[part] == snapVersions[part]) journey.failed[part] = false;
                        } else {
                            journey.failed[part] = true;
                        }
                    }
                    if (!journey.dirty() && journey != activeJourney) unsavedJourneys.remove(id, journey);
                });
            });
        }
        if (tasks.isEmpty()) return;
        try {
            activeJourneyWrite = journeyIo.submit(() -> { for (Runnable task : tasks) task.run(); });
        } catch (RejectedExecutionException ignored) { }
    }
    private boolean persistJourney(String id, Journey journey) {
        awaitJourneyWrite();
        if (journey.dirty()) {
            if (journey == activeJourney && dataError != null) return false;
            if (!saveJourneyParts(id, journey, journey.saved.length)) return false;
        }
        if (journey != activeJourney) unsavedJourneys.remove(id, journey);
        return true;
    }
    private void persistJourney() {
        awaitJourneyWrite();
        for (var entry : new ArrayList<>(unsavedJourneys.entrySet())) persistJourney(entry.getKey(), entry.getValue());
    }
    public void saveJourney() { persistJourney(); }
    public void shutdown() {
        persistJourney();
        journeyIo.shutdown();
        terrain.close();
        if (!settings.isReadOnly()) {
            try { settings.save(); }
            catch (RuntimeException ex) { YangWorldMap.LOGGER.warn("Failed to save settings on shutdown", ex); }
        }
    }
    @Override public void disconnected() {
        EntityIconResolver.clearEntityCache();
        WorldMarkers.clearCache();
        if (points.removeIf(w -> "temporary".equals(w.type))) markWaypointsChanged();
        dimensionModes.clear();
        MapChat.clearPreviews();
        persistJourney(); terrain.flush(); track.disconnect();
        collaboration.clearAll(settings); identity.reset(); MapUi.disconnect(); resetInstance(); profile = null; dataError = null;
        lastLevel = null;
        admin = false; operatorLevel = 0; claimActionsSupported = false; skip = false; connectionFingerprint = ""; serverIdentity = null; protocolCompatible = false; negotiatedCapabilities = Set.of();
    }
    @Override public void capabilitiesChanged(boolean compatible, Set<String> capabilities) {
        protocolCompatible = compatible;
        negotiatedCapabilities = compatible ? Set.copyOf(capabilities) : Set.of();
        collaboration.capabilitiesChanged(negotiatedCapabilities);
        if (!compatible || !negotiatedCapabilities.contains("identity")) identity.cancelServerIdentityWait();
        if (!compatible || !negotiatedCapabilities.contains("policy")) collaboration.clearPolicy(settings);
        if (!compatible || !negotiatedCapabilities.contains("chunk_actions")) claimActionsSupported = false;
        if (!compatible) notify("yangworldmap.protocol.incompatible.title", Component.translatable("yangworldmap.protocol.incompatible.message").getString(), "warning");
    }
    @Override public void send(Network.Serverbound payload) {
        if (minecraft.getConnection() != null && minecraft.getConnection().hasChannel(Network.Serverbound.TYPE)) ClientPacketDistributor.sendToServer(payload);
    }
    @Override public void receive(String kind, String json) {
        try {
            switch (kind) {
                case "identity" -> {
                    var payload = Objects.requireNonNull(GSON.fromJson(json, CollaborationMessages.IdentityPayload.class));
                    admin = payload.admin();
                    claimActionsSupported = payload.claimActions();
                    String nextIdentity = payload.worldId() == null || payload.worldId().isBlank() ? null : payload.worldId();
                    boolean identityChanged = minecraft.getSingleplayerServer() == null && !Objects.equals(serverIdentity, nextIdentity);
                    if (identityChanged) { serverIdentity = nextIdentity; identity.setServerIdentity(nextIdentity); }
                    List<String> permissions = payload.permissions() == null ? List.of() : List.copyOf(payload.permissions());
                    operatorLevel = payload.operatorLevel();
                    settings.setPolicyContext(Objects.requireNonNull(payload.player()), permissions, operatorLevel);
                    if (identityChanged) { connectionFingerprint = ""; resolveIdentity(false, false); }
                }
                case "chunk_action_result" -> {
                    var res = GSON.fromJson(json, CollaborationMessages.ChunkActionResult.class);
                    if (res != null) notify(res.ok() ? "yangworldmap.ui.chunk_action_done" : "yangworldmap.ui.chunk_action_failed",
                            Objects.toString(res.message(), ""), res.ok() ? "success" : "warning");
                }
                case "policy_error" -> notify("yangworldmap.client.policy_error",GSON.fromJson(json,String.class),"error");
                default -> { if (!collaboration.receive(kind, json, settings)) YangWorldMap.LOGGER.debug("Unknown collaboration message {}",kind); }
            }
        } catch (RuntimeException ex) {
            report("yangworldmap.client.server_data_failed",ex);
        }
    }
}
