package moe.liar.yangworldmap.client;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import moe.liar.yangworldmap.YangWorldMap;
import moe.liar.yangworldmap.client.JourneyPersistence.Part;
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
    private final JourneyPersistence journeys;
    private final ProfileArchives archives;
    private final WaypointService waypointService;
    private final JourneyActions journeyActions;
    private String dataError;
    private long waypointRevision;
    private String dimension = "minecraft:overworld", mode = "auto", connectionFingerprint = "";
    private String serverIdentity;
    // Different dimensions and profiles often resolve to the exact same override document.
    private final Map<String, Map<String, String>> dimensionModes = new HashMap<>();
    private boolean protocolCompatible, claimActionsSupported;
    private Set<String> negotiatedCapabilities = Set.of();
    private int recordingRadius = -1;
    private Object lastLevel;
    private int layer, ticks, operatorLevel;
    private boolean fixedLayer, skip, admin, terrainReady;
    private int nextDiskWritesRetry;
    private String diskWritesError;
    private String lastPolicyError = "";
    private long policyErrorSequence;
    private long overviewEpoch = Long.MIN_VALUE;
    private long overviewSettings;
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
        journeys = new JourneyPersistence(data);
        terrain = new TerrainEngine(root);
        archives = new ProfileArchives(data, journeys, () -> dataError != null, terrain::flushResult);
        waypointService = new WaypointService(this);
        journeyActions = new JourneyActions(this);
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
        waypoints().forEach(p -> known.add(p.dimension));
        if (minecraft.getConnection() != null) minecraft.getConnection().levels().forEach(k -> known.add(k.identifier().toString()));
        return List.copyOf(known);
    }
    public String recordingStatus() {
        if (dataError != null) return dataError;
        if (instance == null) return Component.translatable("yangworldmap.ui.identity_pending").getString();
        if (diskWritesError != null) return diskWritesError;
        return skip ? Component.translatable("yangworldmap.client.recording_paused").getString() : terrain.status();
    }
    /** A failed load leaves its files untouched; the UI can show this reason and disable editing. */
    public boolean dataReadOnly() { return dataError != null || instance == null; }
    public String dataReadOnlyReason() { return dataError; }
    public boolean readOnly() { return dataReadOnly(); }
    public String readOnlyReason() { return dataError != null ? dataError : instance == null ? Component.translatable("yangworldmap.client.select_profile_instance").getString() : ""; }
    public long waypointRevision() { return waypointRevision + collaboration.publicPointsRevision(); }
    public long personalWaypointRevision() { return waypointRevision; }
    public void markWaypointsChanged() {
        waypointRevision++;
        if (instance == null) return;
        journeys.markChanged(Part.WAYPOINTS);
        // Routes retain waypoint snapshots. Refresh references before scheduling any writes.
        Map<String, Waypoint> byId = new HashMap<>();
        for (Waypoint point : waypoints()) if (point.id != null) byId.put(point.id, point);
        nav.onWaypointsChanged(byId, knownPersonalWaypointIds);
    }
    public void markGroupsChanged() { waypointRevision++; journeys.markChanged(Part.GROUPS); }
    public void markRoutesChanged() { journeys.markChanged(Part.ROUTES); }
    public void markTrackChanged() { journeys.markChanged(Part.TRACK); }
    public Navigation navigation() { return nav.navigation(); }
    public ProfileArchives archives() { return archives; }
    public WaypointService waypointService() { return waypointService; }
    public JourneyActions journeyActions() { return journeyActions; }
    public List<Waypoint> waypoints() { return journeys.active().waypointView; }
    public List<WaypointManager.Group> groups() { return journeys.active().groupView; }
    public List<Route> routes() { return journeys.active().routeView; }
    public Track track() { return journeys.active().track; }
    List<Waypoint> mutableWaypoints() { return journeys.active().points; }
    List<WaypointManager.Group> mutableGroups() { return journeys.active().groups; }
    List<Route> mutableRoutes() { return journeys.active().routes; }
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
    public boolean canManagePolicy() { return admin && negotiatedCapabilities.contains("policy"); }
    public String lastPolicyError() { return lastPolicyError; }
    public long policyErrorSequence() { return policyErrorSequence; }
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
    private static Map<String, String> parseDimensionModes(String json) {
        try {
            var overrides = JsonParser.parseString(json);
            if (!overrides.isJsonObject()) return Map.of();
            Map<String, String> modes = new HashMap<>();
            for (var entry : overrides.getAsJsonObject().entrySet()) {
                if (!entry.getValue().isJsonPrimitive()) continue;
                String mode = entry.getValue().getAsString();
                if ("surface".equals(mode) || "cave".equals(mode)) modes.put(entry.getKey(), mode);
            }
            return Map.copyOf(modes);
        } catch (JsonParseException invalid) {
            YangWorldMap.LOGGER.warn("Ignoring malformed mapType.dimensionModes setting", invalid);
            return Map.of();
        }
    }
    public String defaultModeForDimension(String dim) {
        String json = settings.get(SettingKeys.MAP_TYPE_DIMENSION_MODES, instanceId(), dim);
        var modes = dimensionModes.get(json);
        if (modes == null) {
            if (dimensionModes.size() >= 256) dimensionModes.clear();
            modes = parseDimensionModes(json);
            dimensionModes.put(json, modes);
        }
        String selected = modes.get(dim);
        if (selected != null) return selected;
        var info = terrain.dimensionMetadata(dim);
        if (info != null && Set.of("surface", "cave").contains(info.defaultMode())) return info.defaultMode();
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
    void beginFrame() {
        radar.beginFrame();
        if (active()) terrain.frameBudget().beginFrame(System.nanoTime(),
                settings.get(SettingKeys.PERFORMANCE_UPDATE_BUDGET, instanceId(), dimension));
    }

    private boolean applyDiskWrites() {
        boolean wanted = enabled(SettingKeys.TERRAIN_WRITE_CACHE);
        if (wanted == terrain.diskWritesEnabled()) {
            diskWritesError = null;
            return true;
        }
        if (diskWritesError != null && ticks - nextDiskWritesRetry < 0) return false;
        var result = terrain.setDiskWritesResult(wanted);
        if (result.success()) {
            diskWritesError = null;
            return true;
        }
        nextDiskWritesRetry = ticks + 100;
        String detail = Component.translatable("yangworldmap.terrain.write_mode_failed", result.error()).getString();
        if (diskWritesError == null) notify("yangworldmap.ui.save_failed", detail, "warning");
        diskWritesError = detail;
        return false;
    }

    private void preloadOverview() {
        long epoch = terrain.terrainEpoch(), revision = settings.revision();
        if (overviewEpoch == epoch && overviewSettings == revision) return;
        var view = TerrainViewRequests.world(this, dimension, "color", false, false, true);
        if (!terrain.renderColorsReady(view)) return;
        if (terrain.preloadOverview(minecraft.player.getX(), minecraft.player.getZ(), view)) {
            overviewEpoch = epoch;
            overviewSettings = revision;
        }
    }

    public void tick() {
        journeys.drainCallbacks();
        ticks++;
        if (ticks % 100 == 0) journeys.persistAsync(dataError != null);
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
            layer = 0; fixedLayer = false; configuredFollowLayer = null; track().disconnect(); skip = false;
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
        nav.tickDisabledOrInvalidRoute(enabled(SettingKeys.NAVIGATION_ENABLED), routes());
        if (!active()) return;
        if (skip) { terrain.setRecording(false); radar.clear(); return; }
        String allowed = settings.get(SettingKeys.TERRAIN_ALLOWED_DIMENSIONS, instance.id, dimension);
        boolean dimensionAllowed = allowed.equals("*") || Arrays.stream(allowed.split(",")).anyMatch(dimension::equals);
        int layerHeightSetting = settings.get(SettingKeys.CAVE_LAYER_HEIGHT, instance.id, dimension);
        if (!terrain.setLayerHeightResult(layerHeightSetting).success()) {
            terrainReady=false; terrain.setRecording(false); return;
        }
        if (!applyDiskWrites()) {
            terrain.setRecording(false);
            return;
        }
        terrain.setRecording(enabled(SettingKeys.TERRAIN_RECORDING) && dimensionAllowed);
        terrain.setCacheBudgets(
                settings.get(SettingKeys.PERFORMANCE_CACHE_SIZE_MB, instance.id, dimension),
                settings.get(SettingKeys.PERFORMANCE_GPU_CACHE_SIZE_MB, instance.id, dimension));
        boolean persistentCache = enabled(SettingKeys.PERFORMANCE_PERSISTENT_CACHE);
        terrain.setPersistentRenderCache(persistentCache);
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
        if (persistentCache && terrain.diskWritesEnabled()) preloadOverview();
        else overviewEpoch = Long.MIN_VALUE;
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
            boolean removedTemp = mutableWaypoints().removeIf(w -> "temporary".equals(w.type)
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
            if (!track().segments.isEmpty()) {
                var segment = track().segments.getLast();
                if (!segment.isEmpty()) {
                    var previous = segment.getLast();
                    if (Math.hypot(p.getX()-previous.x(),p.getZ()-previous.z()) > 128) track().disconnect();
                }
            }
            if (track().enabled) markTrackChanged();
            track().add(new Track.Point(dimension,p.getX(),p.getY(),p.getZ(),System.currentTimeMillis()));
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
    public void skipRecording() { identity.skip(profile); skip = true; terrain.setRecording(false); radar.clear(); nav.clearTrackedPlayer(); track().disconnect(); }
    public void deleteProfile(WorldProfile target, Path backup) throws IOException {
        archives.savePersonalData(target);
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
        for (MapInstance deleted : target.instances) journeys.forget(deleted.id);
        if (activeProfile) {
            profile = null;
            skipRecording();
            resetInstance();
        }
    }
    private void resetInstance() {
        if (instance != null) MapChat.clearPreviews();
        journeys.deactivate(instance == null ? null : instance.id);
        instance = null;
        terrainReady = false;
        knownPersonalWaypointIds.clear();
        pendingDeath = null; deathTracker.reset(); nav.reset(); radar.clear();
        waypointRevision++;
        cave.reset(); fixedLayer = false; layer = 0;
        if (!terrain.isClosed()) {
            var result = terrain.activateResult(null, dimension);
            if (!result.success()) YangWorldMap.LOGGER.warn("Failed to save terrain while deactivating: {}", result.error());
        }
        overviewEpoch = Long.MIN_VALUE;
        diskWritesError = null;
    }
    private void activate(WorldProfile p, MapInstance i) throws IOException {
        if (instance != null && instance.id.equals(i.id) && dataError == null) { terrainReady = terrain.activateResult(i.id, dimension).success(); return; }
        persistJourney();
        var loaded = journeys.load(i.id, kind -> notify("yangworldmap.data.restored.title",
                Component.translatable("yangworldmap.data.restored.message",
                        Component.translatable("yangworldmap.data.kind." + kind)).getString(), "warning"));
        resetInstance();
        profile = p;
        instance = i;
        journeys.activate(i.id, loaded);
        dataError = null;
        for (Waypoint point : loaded.points) if (point.id != null) knownPersonalWaypointIds.add(point.id);
        pendingDeath = loaded.points.stream().filter(w -> w.deathPending && "death".equals(w.type))
                .max(Comparator.comparingLong(w -> w.createdAt)).orElse(null);
        if (pendingDeath != null) {
            String id = pendingDeath.id;
            deathTracker.restore(id.startsWith("death:") ? id.substring(6) : id);
        }
        track().disconnect();
        terrainReady = terrain.activateResult(i.id, dimension).success();
        // Recognising a known map is the normal case and stays silent; only a new map is announced.
        if (createdInstance) notify("yangworldmap.client.map_created", p.name + " / " + i.name, "info");
        createdInstance = false;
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
        Waypoint point = new Waypoint(); point.name = Component.translatable("yangworldmap.client.default_waypoint", waypoints().stream().filter(w -> w.deletedAt == 0).count() + 1).getString();
        point.x = x; point.y = y; point.z = z; point.dimension = dim; point.ySource = source;
        point.color = java.awt.Color.HSBtoRGB((float) ((waypoints().size() * 0.61803398875) % 1), .7f, 1) & 0xffffff;
        if (caveMode()) point.layer = layer;
        return point;
    }
    public void createWaypoint(double x, Double y, double z, String dim, String source) {
        Waypoint point = newWaypoint(x, y, z, dim, source);
        point.name = "";
        MapUi.editWaypoint(point);
    }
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
        mutableWaypoints().add(point);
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
        var points = mutableWaypoints();
        var groups = mutableGroups();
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
        boolean saved = journeys.saveWaypoints(instance.id, includeGroups);
        if (!saved) notify("yangworldmap.client.waypoint_write_failed", Component.translatable("yangworldmap.ui.save_failed_retry").getString(), "warning");
        return saved;
    }
    public void deleteWaypoint(Waypoint point) { waypointService.setDeleted(point, true); }
    public void restoreWaypoint(Waypoint point) { waypointService.setDeleted(point, false); }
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
    static String buildTeleportCommand(String currentDimension, String targetDimension,
                                       double x, double y, double z,
                                       boolean hasTeleport, boolean hasTp, boolean hasExecute) {
        if (targetDimension == null || !targetDimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            return null;
        }
        String command = hasTeleport ? "teleport" : hasTp ? "tp" : null;
        if (command == null) return null;
        if (Objects.equals(targetDimension, currentDimension)) {
            return String.format(Locale.ROOT, "%s @s %.3f %.3f %.3f", command, x, y, z);
        }
        if (!hasExecute) return null;
        return String.format(Locale.ROOT, "execute in %s run %s @s %.3f %.3f %.3f", targetDimension, command, x, y, z);
    }
    private boolean teleportAllowed(String targetDimension) {
        return enabled(SettingKeys.NAVIGATION_TELEPORT)
                && (Objects.equals(targetDimension, dimension)
                        || (targetDimension != null && settings.get(SettingKeys.NAVIGATION_TELEPORT, instanceId(), targetDimension)));
    }
    private String resolveTeleportCommand(String targetDimension, double x, Double y, double z) {
        if (!active() || !teleportAllowed(targetDimension) || y == null) return null;
        var connection = minecraft.getConnection();
        if (connection == null) return null;
        var root = connection.getCommands().getRoot();
        return buildTeleportCommand(dimension, targetDimension, x, y, z,
                root.getChild("teleport") != null,
                root.getChild("tp") != null,
                root.getChild("execute") != null);
    }
    public boolean canTeleport(String targetDimension, double x, Double y, double z) {
        return resolveTeleportCommand(targetDimension, x, y, z) != null;
    }
    public boolean canTeleport(Waypoint point) {
        return point != null && canTeleport(point.dimension, point.x, point.y, point.z);
    }
    public boolean teleportTo(String targetDimension, double x, double y, double z) {
        String command = resolveTeleportCommand(targetDimension, x, y, z);
        if (command == null) return false;
        minecraft.getConnection().sendCommand(command);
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
            pendingDeath = new WaypointManager(mutableWaypoints()).recordDeath(transition.createdEventId(), name, dimension, player.getX(), player.getY(), player.getZ(), System.currentTimeMillis(), settings.get(SettingKeys.DEATH_KEEP_COUNT, instance.id, dimension));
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
            if (!journeys.pending(Part.WAYPOINTS) || saveAllWaypoints()) unsavedDeaths.remove(instance.id);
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
    private void persistJourney() { journeys.persistAll(dataError != null); }
    public SaveResult saveActiveJourney() {
        if (!active() || dataReadOnly()) return SaveResult.REJECTED;
        return journeys.persistInstance(instance.id, false) ? SaveResult.SAVED : SaveResult.ACCEPTED_PENDING;
    }
    public void saveJourney() {
        if (!journeys.persistAll(dataError != null)) {
            notify("yangworldmap.ui.save_failed", Component.translatable("yangworldmap.ui.save_failed_retry").getString(), "warning");
        }
    }
    public void shutdown() {
        journeys.shutdown(dataError != null);
        var result = terrain.closeResult();
        if (!result.success()) YangWorldMap.LOGGER.error("Failed to save terrain on shutdown; {} regions remain pending: {}", result.pendingRegions(), result.error());
        if (!settings.isReadOnly()) {
            try { settings.save(); }
            catch (RuntimeException ex) { YangWorldMap.LOGGER.warn("Failed to save settings on shutdown", ex); }
        }
    }
    @Override public void disconnected() {
        EntityIconResolver.clearEntityCache();
        WorldMarkers.clearCache();
        if (mutableWaypoints().removeIf(w -> "temporary".equals(w.type))) markWaypointsChanged();
        dimensionModes.clear();
        MapChat.clearPreviews();
        persistJourney(); track().disconnect();
        collaboration.clearAll(settings); identity.reset(); MapUi.disconnect(); resetInstance(); profile = null; dataError = null;
        lastLevel = null;
        admin = false; operatorLevel = 0; claimActionsSupported = false; skip = false; connectionFingerprint = ""; serverIdentity = null; protocolCompatible = false; negotiatedCapabilities = Set.of();
        lastPolicyError = ""; policyErrorSequence = 0;
    }
    @Override public void capabilitiesChanged(boolean compatible, Set<String> capabilities) {
        protocolCompatible = compatible;
        negotiatedCapabilities = compatible ? Set.copyOf(capabilities) : Set.of();
        collaboration.capabilitiesChanged(negotiatedCapabilities);
        if (!compatible || !negotiatedCapabilities.contains("identity")) identity.cancelServerIdentityWait();
        if (!compatible || !negotiatedCapabilities.contains("policy")) {
            collaboration.clearPolicy(settings);
            lastPolicyError = "";
            policyErrorSequence++;
        }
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
                case "policy_error" -> {
                    String message = Objects.toString(GSON.fromJson(json, String.class), "");
                    lastPolicyError = message;
                    policyErrorSequence++;
                    notify("yangworldmap.client.policy_error", message, "error");
                }
                default -> {
                    if (!collaboration.receive(kind, json, settings)) YangWorldMap.LOGGER.debug("Unknown collaboration message {}", kind);
                    else if ("admin_policy".equals(kind)) lastPolicyError = "";
                }
            }
        } catch (RuntimeException ex) {
            report("yangworldmap.client.server_data_failed",ex);
        }
    }
}
