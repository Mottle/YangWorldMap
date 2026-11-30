package moe.liar.yangworldmap.client;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import moe.liar.yangworldmap.YangWorldMap;
import moe.liar.yangworldmap.client.identity.WorldIdentity;
import moe.liar.yangworldmap.client.radar.EntityRadar;
import moe.liar.yangworldmap.client.ui.MapUi;
import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.config.ServerPolicy;
import moe.liar.yangworldmap.core.*;
import moe.liar.yangworldmap.network.ClientBridge;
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
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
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
    private final Navigation navigation = new Navigation();
    private Route activeRoute;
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
    private Journey activeJourney;
    private String dataError;
    private long waypointRevision;
    private List<WaypointManager.Group> groups = new ArrayList<>();
    private List<Route> routes = new ArrayList<>();
    private Track track = new Track();
    private String dimension = "minecraft:overworld", mode = "auto", connectionFingerprint = "", trackedPlayer;
    private String serverIdentity;
    private record ModeKey(String instance,String dimension) {}
    private record CachedModes(String json,Map<String,String> modes) {}
    private final Map<ModeKey,CachedModes> dimensionModes = new HashMap<>();
    private Waypoint trackedWaypoint;
    private boolean protocolCompatible, claimActionsSupported;
    private Set<String> negotiatedCapabilities = Set.of();
    private int recordingRadius = -1;
    private Object lastLevel;
    private int layer, ticks, operatorLevel;
    private boolean fixedLayer, underground, candidateUnderground, skip, admin, terrainReady;
    private Boolean configuredFollowLayer;
    private int caveTransitionTicks;
    private final DeathTracker deathTracker = new DeathTracker();
    private final Set<String> unsavedDeaths = new HashSet<>();
    private Waypoint pendingDeath;
    private Waypoint portalDestination;
    private boolean portalNeedsReplan;
    private String portalDestinationDimension;
    private String portalEntranceId, portalExitId;
    private final Set<String> knownPersonalWaypointIds = new HashSet<>();
    private Waypoint temporarySource, temporaryPermanent;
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
        navigation.setGate(() -> enabled("navigation.enabled"));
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
    public long waypointRevision() { return waypointRevision; }
    public void markWaypointsChanged() {
        waypointRevision++;
        if (activeJourney != null) {
            activeJourney.versions[0]++;
            // Route files contain waypoint snapshots, including mutable shared objects.
            Map<String, Waypoint> byId = new HashMap<>();
            for (Waypoint point : points) if (point.id != null) byId.put(point.id, point);
            Waypoint target = navigation.target();
            Waypoint destination = portalDestination;
            Waypoint updatedDestination = personalReplacement(destination, byId);
            boolean replan = updatedDestination != null && !Objects.equals(portalDestinationDimension, updatedDestination.dimension);
            if (destination == null && activeRoute != null && target != null && target.id != null
                    && activeRoute.target() != null && Objects.equals(target.id, activeRoute.target().id)) {
                Waypoint updatedTarget = byId.get(target.id);
                replan = updatedTarget != null && !Objects.equals(navigation.targetDimension(), updatedTarget.dimension);
            }
            boolean referenced = false;
            for (Route route : routes) for (int n = 0; n < route.points.size(); n++) {
                Waypoint existing = route.points.get(n);
                Waypoint replacement = personalReplacement(existing, byId);
                if (replacement != null) { route.points.set(n, replacement); referenced = true; }
            }
            if (referenced) markRoutesChanged();
            Waypoint updatedTarget = personalReplacement(target, byId);
            Waypoint routeTarget = activeRoute == null ? null : activeRoute.target();
            boolean missingDestination = wasPurged(destination, byId) || wasPurged(routeTarget, byId);
            boolean missingTarget = destination == null && wasPurged(target, byId);
            knownPersonalWaypointIds.clear(); knownPersonalWaypointIds.addAll(byId.keySet());
            if (missingDestination || missingTarget || destination == null && (isDeleted(target) || isDeleted(updatedTarget))
                    || isDeleted(destination) || isDeleted(updatedDestination) || isDeleted(routeTarget)) {
                cancelNavigation(); return;
            }
            if (destination != null) {
                Waypoint entrance = byId.get(portalEntranceId), exit = byId.get(portalExitId);
                replan |= entrance == null || !entrance.enabled || entrance.deletedAt != 0
                    || !Objects.equals(entrance.dimension, dimension) || !Objects.equals(entrance.linkedPortalId, portalExitId)
                    || exit == null || !exit.enabled || exit.deletedAt != 0
                    || !Objects.equals(exit.dimension, updatedDestination == null ? destination.dimension : updatedDestination.dimension);
            }
            if (updatedTarget != null) navigation.syncTarget(updatedTarget);
            if (updatedDestination != null) portalDestination = updatedDestination;
            if (replan) {
                boolean planned = activeRoute != null ? navigateRoute(activeRoute) : navigatePortalTarget(portalDestination);
                if (!planned) { cancelNavigation(); notify("yangworldmap.ui.exploration.portal_route_missing", "", "warning"); }
            }
        }
    }
    private static boolean isDeleted(Waypoint point) { return point != null && point.deletedAt != 0; }
    private boolean wasPurged(Waypoint point, Map<String, Waypoint> byId) {
        return point != null && point.id != null && !"temporary".equals(point.type) && !CollaborationState.isPublic(point)
            && knownPersonalWaypointIds.contains(point.id) && !byId.containsKey(point.id);
    }
    private static Waypoint personalReplacement(Waypoint point, Map<String, Waypoint> byId) {
        return point == null || point.id == null || "temporary".equals(point.type) || CollaborationState.isPublic(point)
            ? null : byId.get(point.id);
    }
    public void markGroupsChanged() { if (activeJourney != null) activeJourney.versions[1]++; }
    public void markRoutesChanged() { if (activeJourney != null) activeJourney.versions[2]++; }
    public void markTrackChanged() { if (activeJourney != null) activeJourney.versions[3]++; }
    public Navigation navigation() { return navigation; }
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
    public boolean protocolCompatible() { return protocolCompatible; }
    public Set<String> negotiatedCapabilities() { return negotiatedCapabilities; }
    public int layer() { return layer; }
    public boolean fixedLayer() { return fixedLayer; }
    public String mode() { return mode; }
    public boolean active() { return instance != null && terrainReady && minecraft.level != null && minecraft.player != null; }
    public boolean administrator() { return admin; }
    public ServerPolicy adminPolicy() { return collaboration.adminPolicy(); }
    public boolean enabled(String key) { return settings.bool(key, instanceId(), dimension); }
    public Coordinates.Position currentPosition() {
        var p = minecraft.player;
        return p == null ? new Coordinates.Position(0, null, 0, dimension) : new Coordinates.Position(p.getX(), p.getY(), p.getZ(), dimension);
    }
    public double coordinateScale() { return minecraft.level == null ? 1 : minecraft.level.dimensionType().coordinateScale(); }
    public String defaultModeForDimension(String dim) {
        String json=settings.text("mapType.dimensionModes",instanceId(),dim);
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
        return caveFor(enabled("minimap.syncMapType") ? mode : settings.text("minimap.mapType",instanceId(),dimension));
    }
    private boolean caveFor(String selectedMode) {
        if (!enabled("cave.enabled") || !enabled("mapType.caveEnabled")) return false;
        if (defaultModeForDimension(dimension).equals("cave") && (!dimension.equals("minecraft:the_nether") || enabled("cave.netherEnabled")) && !selectedMode.equals("surface")) return true;
        return selectedMode.equals("cave") || (selectedMode.equals("auto") && enabled("cave.auto") && underground);
    }
    public boolean setMode(String value) {
        if (value == null || !Set.of("surface", "auto", "cave").contains(value)) return false;
        var effective = settings.effective("worldmap.mapType",instanceId(),dimension);
        if (effective.locked()) {
            mode = Objects.toString(effective.value(), "auto");
            return Objects.equals(value, effective.value());
        }
        if (instance != null) settings.setWorld(instance.id,"worldmap.mapType",value); else settings.setGlobal("worldmap.mapType",value);
        mode = settings.text("worldmap.mapType",instanceId(),dimension);
        return true;
    }
    public void setLayer(int value) {
        var level = minecraft.level; if (level == null) return;
        int h = settings.integer("cave.layerHeight", instanceId(), dimension);
        int minimum = Math.max(level.getMinY(), settings.integer("cave.minY", instanceId(), dimension));
        int maximum = Math.min(level.getMaxY() - 1, settings.integer("cave.maxY", instanceId(), dimension));
        int low = Math.max(0, Math.floorDiv(minimum - level.getMinY(), h));
        int high = Math.max(low, Math.floorDiv(maximum - level.getMinY(), h));
        layer = Math.max(low, Math.min(high, value)); fixedLayer = true;
    }
    public void followLayer() { fixedLayer = false; updateCave(); }
    public void tick() {
        ticks++;
        if (ticks % 100 == 0) persistJourney();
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
            if (portalDestination == null) activeRoute = null;
            portalNeedsReplan = portalDestination != null;
            radar.clear(); collaboration.clearTeam(); setTrackedPlayer(null); underground = false; caveTransitionTicks = 0;
            candidateUnderground = false; layer = 0; fixedLayer = false; configuredFollowLayer = null; track.disconnect(); navigation.clear(); skip = false;
            resolveIdentity(true, confirmDimension && enabled("profile.confirmDimensionChange"));
        } else if (ticks % 20 == 0) resolveIdentity(false, false);
        if (instance != null && dataError == null && !terrainReady && ticks % 20 == 0) terrainReady = terrain.activateResult(instance.id, dimension).success();
        if (!terrainReady) terrain.setRecording(false);
        mode = settings.text("worldmap.mapType",instanceId(),dimension);
        boolean followLayer = enabled("cave.followLayer");
        if (configuredFollowLayer == null || configuredFollowLayer != followLayer) {
            fixedLayer = !followLayer;
            configuredFollowLayer = followLayer;
        }
        updateCave();
        MapUi.tick();
        handleKeys();
        if (!enabled("navigation.enabled")) { navigation.clear(); setTrackedPlayer(null); portalDestination = null; portalNeedsReplan = false; activeRoute = null; }
        if (activeRoute != null && !routes.contains(activeRoute)) { activeRoute = null; navigation.clear(); portalDestination = null; portalNeedsReplan = false; }
        if (!active()) return;
        if (skip) { terrain.setRecording(false); radar.clear(); return; }
        if (portalDestination != null) {
            if (Objects.equals(portalDestination.dimension, dimension)) {
                navigation.setTarget(portalDestination); portalDestination = null; portalNeedsReplan = false;
            } else if (portalNeedsReplan) {
                portalNeedsReplan = false;
                if (!navigatePortalTarget(portalDestination)) cancelNavigation();
            }
        }
        String allowed = settings.text("terrain.allowedDimensions", instance.id, dimension);
        boolean dimensionAllowed = allowed.equals("*") || Arrays.stream(allowed.split(",")).anyMatch(dimension::equals);
        if (!terrain.setLayerHeightResult(settings.integer("cave.layerHeight",instance.id,dimension)).success()) {
            terrainReady=false; terrain.setRecording(false); return;
        }
        terrain.setRecording(enabled("terrain.recording") && dimensionAllowed);
        terrain.setCacheBudgets(settings.integer("performance.cacheSizeMb", instance.id, dimension), settings.integer("performance.gpuCacheSizeMb", instance.id, dimension));
        terrain.setDiskWrites(enabled("terrain.writeCache"));
        terrain.setLayer(caveMode() || minimapCaveMode() ? layer : -1);
        int radius = settings.integer("terrain.recordingRadius", instance.id, dimension);
        if (radius != recordingRadius) { terrain.setRecordingRadius(radius); recordingRadius = radius; }
        int sampleLayer = Math.max(0, Math.floorDiv(minecraft.player.getBlockY() - minecraft.level.getMinY(), settings.integer("cave.layerHeight", instance.id, dimension)));
        terrain.setSampleLayer(caveMode() || minimapCaveMode() ? sampleLayer : -1);
        terrain.setStyle(settings.text("worldmap.colorMode", instance.id, dimension));
        terrain.setHeightShading(enabled("worldmap.heightShading"));
        terrain.setLayerView(enabled("layers.height") ? "height" : enabled("layers.biome") ? "biome" : enabled("layers.light") || enabled("layers.unlit") ? "light" : "color");
        terrain.tick(minecraft.level, minecraft.player);
        radar.tick(minecraft.level, minecraft.player, settings, instance.id, layer, caveMode());
        if (trackedPlayer != null) updateTrackedPlayer();
        checkDeath();
        navigation.setThresholds(settings.integer("navigation.arrivalDistance", instance.id, dimension), settings.integer("navigation.arrivalHeight", instance.id, dimension));
        navigation.setKeepOnArrival(!enabled("navigation.clearOnArrival"));
        Waypoint target = navigation.target();
        if (navigation.update(dimension, minecraft.player.getX(), minecraft.player.getY(), minecraft.player.getZ())) {
            notify("yangworldmap.navigation.arrived", target != null && target.y == null ? Component.translatable("yangworldmap.client.arrived_horizontal").getString() : target == null ? "" : target.name, "success");
            handleRouteArrival(target);
        }
        collaboration.expireTeam(System.currentTimeMillis());
        if (ticks % 20 == 0 && enabled("navigation.track")) {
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
    public void skipRecording() { identity.skip(profile); skip = true; terrain.setRecording(false); radar.clear(); setTrackedPlayer(null); track.disconnect(); }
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
        pendingDeath = null; deathTracker.reset(); navigation.clear(); portalDestination = null; portalNeedsReplan = false; activeRoute = null; temporarySource = temporaryPermanent = null; setTrackedPlayer(null); radar.clear();
        waypointRevision++;
        underground = candidateUnderground = false; caveTransitionTicks = 0; fixedLayer = false; layer = 0;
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
        int height = settings.integer("cave.layerHeight", instanceId(), dimension);
        int candidateLayer = Math.max(0, Math.floorDiv(player.getBlockY() - level.getMinY(), height));
        if (!fixedLayer) {
            int bottom = level.getMinY() + layer * height;
            if (player.getY() < bottom - 2 || player.getY() >= bottom + height + 2 || ticks < 3) layer = candidateLayer;
        }
        BlockPos head = BlockPos.containing(player.getX(), player.getEyeY(), player.getZ());
        boolean next = isInCave(level, head, underground);
        if (next != candidateUnderground) { candidateUnderground = next; caveTransitionTicks = 0; }
        if (++caveTransitionTicks >= 20) underground = candidateUnderground;
        int min = settings.integer("cave.minY", instanceId(), dimension), max = settings.integer("cave.maxY", instanceId(), dimension);
        int currentFloor = level.getMinY() + layer * height;
        if (currentFloor < min || currentFloor > max) { boolean fixed = fixedLayer; setLayer(layer); fixedLayer = fixed; }
    }
    static boolean isNaturalCaveRoof(BlockState state) {
        if (state == null || state.isAir()) return false;
        return state.is(BlockTags.BASE_STONE_OVERWORLD)
                || state.is(BlockTags.BASE_STONE_NETHER)
                || state.is(BlockTags.DIRT)
                || state.is(BlockTags.SAND)
                || state.is(BlockTags.TERRACOTTA)
                || state.is(Blocks.GRAVEL)
                || state.is(Blocks.SANDSTONE)
                || state.is(Blocks.RED_SANDSTONE)
                || state.is(Blocks.ICE)
                || state.is(Blocks.PACKED_ICE)
                || state.is(Blocks.BLUE_ICE)
                || state.is(Blocks.SNOW_BLOCK)
                || state.is(Blocks.CLAY)
                || state.is(Blocks.SCULK)
                || state.is(Blocks.BEDROCK)
                || state.is(Blocks.OBSIDIAN)
                || state.is(Blocks.BASALT)
                || state.is(Blocks.BLACKSTONE);
    }
    private static boolean isInCave(ClientLevel level, BlockPos head, boolean currentlyUnderground) {
        if (level.getBrightness(LightLayer.SKY, head) > 0) return false;
        int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, head.getX(), head.getZ());
        int depthBelowSurface = surface - head.getY();
        if (depthBelowSurface < (currentlyUnderground ? 4 : 8)) return false;
        int topScan = Math.min(surface, head.getY() + 16);
        int solidRoof = 0, naturalRoof = 0;
        for (int y = head.getY() + 1; y <= topScan; y++) {
            BlockState state = level.getBlockState(new BlockPos(head.getX(), y, head.getZ()));
            if (state.isAir() || !state.canOcclude()) continue;
            solidRoof++;
            if (isNaturalCaveRoof(state)) naturalRoof++;
        }
        if (depthBelowSurface < 14) {
            if (naturalRoof < 2) return false;
            int openNeighbors = 0;
            int[][] offsets = {{2, 0}, {-2, 0}, {0, 2}, {0, -2}};
            for (int[] off : offsets) {
                if (level.getBrightness(LightLayer.SKY, head.offset(off[0], 0, off[1])) >= 4) openNeighbors++;
            }
            if (openNeighbors >= 2) return false;
        }
        return solidRoof >= 1 || depthBelowSurface >= 14;
    }
    public Waypoint newWaypoint(double x, Double y, double z, String dim, String source) {
        Waypoint point = new Waypoint(); point.name = Component.translatable("yangworldmap.client.default_waypoint", points.stream().filter(w -> w.deletedAt == 0).count() + 1).getString();
        point.x = x; point.y = y; point.z = z; point.dimension = dim; point.ySource = source;
        point.color = java.awt.Color.HSBtoRGB((float) ((points.size() * 0.61803398875) % 1), .7f, 1) & 0xffffff;
        if (caveMode()) point.layer = layer;
        return point;
    }
    public void createWaypoint(double x, Double y, double z, String dim, String source) { MapUi.editWaypoint(newWaypoint(x,y,z,dim,source)); }
    public void editWaypoint(Waypoint point) { MapUi.editWaypoint(point); }
    public enum SaveResult { REJECTED, SAVED, ACCEPTED_PENDING }
    /** REJECTED leaves the model untouched; SAVED includes the waypoint and its group;
     * ACCEPTED_PENDING retains edits for retry if either write fails. */
    public SaveResult acceptWaypoint(Waypoint point) {
        if (!active() || dataReadOnly()) { notify("yangworldmap.ui.save_failed", dataError == null ? Component.translatable("yangworldmap.client.select_profile_instance").getString() : dataError, "warning"); return SaveResult.REJECTED; }
        if (point == null || point.id == null || point.id.isBlank() || point.group == null || point.dimension == null || point.dimension.isBlank()
                || !Double.isFinite(point.x) || !Double.isFinite(point.z) || point.y != null && !Double.isFinite(point.y) || point.name == null || point.name.isBlank()) return SaveResult.REJECTED;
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
    public void deleteWaypoint(Waypoint point) { if (point == null || !active() || dataReadOnly()) return; point.deletedAt = System.currentTimeMillis(); markWaypointsChanged(); saveWaypoint(point); }
    public void restoreWaypoint(Waypoint point) { if (point == null || !active() || dataReadOnly()) return; point.deletedAt = 0; markWaypointsChanged(); saveWaypoint(point); }
    public void temporaryTarget(double x, Double y, double z, String dim) {
        if (!enabled("navigation.enabled")) return;
        Waypoint point = newWaypoint(x,y,z,dim,"map"); point.name = Component.translatable("yangworldmap.client.temporary_target").getString(); point.type = "temporary";
        navigateTo(point);
    }
    public void navigateTo(Waypoint point) {
        activeRoute = null;
        if (!enabled("navigation.enabled")) return;
        setTrackedPlayer(null); portalDestination = null; portalNeedsReplan = false; navigation.setTarget(point);
    }
    public void cancelNavigation() { activeRoute = null; portalDestination = null; portalNeedsReplan = false; setTrackedPlayer(null); navigation.clear(); }
    private void setTrackedPlayer(String id) { if(!Objects.equals(id,trackedPlayer))trackedWaypoint=null;trackedPlayer = id; radar.setSelectedTarget(id); }
    public void trackPlayer(String id) { activeRoute = null; if (!enabled("navigation.enabled")) { setTrackedPlayer(null); navigation.clear(); portalDestination = null; portalNeedsReplan = false; return; } portalDestination = null; portalNeedsReplan = false; setTrackedPlayer(id); if (id == null) navigation.clear(); else updateTrackedPlayer(); }
    /** Save the current temporary target as a permanent waypoint and keep it selected. */
    public boolean saveTemporaryTarget() {
        Waypoint target = navigation.target();
        if (target == null || !"temporary".equals(target.type) || dataReadOnly()) return false;
        if (temporarySource != target) {
            temporarySource = target; temporaryPermanent = GSON.fromJson(GSON.toJson(target), Waypoint.class);
            temporaryPermanent.id = UUID.randomUUID().toString(); temporaryPermanent.type = "normal"; temporaryPermanent.group = WaypointManager.GROUP_COMMON;
        }
        boolean saved = saveWaypoint(temporaryPermanent);
        if (saved) { navigateTo(temporaryPermanent); temporarySource = temporaryPermanent = null; }
        return saved;
    }
    public boolean navigateViaPortal(Waypoint destination) {
        if (!navigatePortalTarget(destination)) return false;
        activeRoute = null;
        return true;
    }
    /** Start or resume a route at its current point. */
    public boolean navigateRoute(Route route) {
        activeRoute = null;
        if (route == null || !routes.contains(route) || route.target() == null || !navigatePortalTarget(route.target())) {
            cancelNavigation(); return false;
        }
        activeRoute = route;
        return true;
    }
    void handleRouteArrival(Waypoint target) {
        Route route = activeRoute;
        if (route == null) return;
        if (!enabled("navigation.enabled") || !routes.contains(route)) { activeRoute = null; return; }
        Waypoint routeTarget = route.target();
        if (portalDestination != null || target == null || target.deletedAt != 0 || target.id == null || routeTarget == null || routeTarget.deletedAt != 0 || !target.id.equals(routeTarget.id)) return;
        route.skip(); markRoutesChanged();
        if (route.target() == null) activeRoute = null;
        else if (!navigateRoute(route)) notify("yangworldmap.ui.exploration.portal_route_missing", "", "warning");
        saveJourney();
    }
    private boolean navigatePortalTarget(Waypoint destination) {
        if (destination == null || destination.deletedAt != 0 || !active() || !enabled("navigation.enabled")) return false;
        if (Objects.equals(destination.dimension,dimension)) { setTrackedPlayer(null); portalDestination = null; portalNeedsReplan = false; navigation.setTarget(destination); return true; }
        var position = currentPosition();
        Waypoint entrance = points.stream().filter(p -> p.enabled && p.deletedAt == 0 && Objects.equals(p.dimension,dimension) && p.linkedPortalId != null)
            .filter(p -> points.stream().anyMatch(exit -> Objects.equals(exit.id, p.linkedPortalId) && exit.enabled && exit.deletedAt == 0 && Objects.equals(exit.dimension,destination.dimension)))
            .min(Comparator.comparingDouble(p -> Math.hypot(p.x-position.x(),p.z-position.z()))).orElse(null);
        if (entrance == null) return false;
        setTrackedPlayer(null); navigation.setTarget(entrance); portalDestination = destination; portalNeedsReplan = false; portalDestinationDimension = destination.dimension;
        portalEntranceId = entrance.id; portalExitId = entrance.linkedPortalId; return true;
    }
    public boolean canTeleport(String targetDimension, double x, Double y, double z) {
        if (!active() || !enabled("navigation.teleport") || y == null || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z) || !Objects.equals(targetDimension, dimension)) return false;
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
        return server.getWorldData().worldGenOptions().seed();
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
        return negotiatedCapabilities.contains("chunk_actions") && (claimActionsSupported || operatorLevel >= 2 || admin);
    }
    public boolean sendChunkAction(String action, String dim, int minCx, int minCz, int maxCx, int maxCz) {
        if (!negotiatedCapabilities.contains("chunk_actions") || dim == null) return false;
        try {
            ClientBridge.sendChunkAction(GSON.toJson(new moe.liar.yangworldmap.server.CollaborationServer.ChunkActionRequest(action, dim, minCx, minCz, maxCx, maxCz)));
            notify("yangworldmap.ui.chunk_action_sent", "", "info");
            return true;
        } catch (RuntimeException ex) {
            notify("yangworldmap.ui.chunk_action_failed", Objects.toString(ex.getMessage(), ""), "warning");
            return false;
        }
    }
    private void updateTrackedPlayer() {
        var contact = radar.contacts().stream().filter(c -> c.id().equals(trackedPlayer) && c.category().equals("player")).findFirst();
        if (contact.isEmpty()) { setTrackedPlayer(null); navigation.clear(); notify("yangworldmap.client.target_lost", Component.translatable("yangworldmap.client.player_out_of_range").getString(), "warning"); return; }
        var c = contact.get();
        if(trackedWaypoint==null){trackedWaypoint=new Waypoint();trackedWaypoint.id="tracked:"+c.id();trackedWaypoint.type="tracked";trackedWaypoint.ySource="player";}
        trackedWaypoint.x=c.x();trackedWaypoint.y=c.y();trackedWaypoint.z=c.z();trackedWaypoint.dimension=dimension;trackedWaypoint.name=c.name();
        if(navigation.target()!=trackedWaypoint)navigation.setTarget(trackedWaypoint);
    }
    private void checkDeath() {
        var player = minecraft.player;
        if (player == null) return;
        DeathTracker.Transition transition = deathTracker.update(player.getHealth() > 0, minecraft.screen instanceof DeathScreen, enabled("death.autoCreate"));
        if (transition.createdEventId() != null) {
            String name = Component.translatable("yangworldmap.client.death_name", LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM-dd HH:mm")), moe.liar.yangworldmap.client.ui.UiLabels.dimension(dimension)).getString();
            pendingDeath = new WaypointManager(points).recordDeath(transition.createdEventId(), name, dimension, player.getX(), player.getY(), player.getZ(), System.currentTimeMillis(), settings.integer("death.keepCount", instance.id, dimension));
            pendingDeath.deathPending = true;
            if (player.getY() < minecraft.level.getMinY()) pendingDeath.note = Component.translatable("yangworldmap.client.void_death_warning").getString();
            if (saveWaypoint(pendingDeath)) unsavedDeaths.remove(instance.id);
            else unsavedDeaths.add(instance.id);
        } else if (transition.revivedEventId() != null && pendingDeath != null) {
            if (enabled("death.autoNavigate")) navigateTo(pendingDeath);
            pendingDeath.deathPending = false;
            if (saveWaypoint(pendingDeath)) unsavedDeaths.remove(instance.id);
            else unsavedDeaths.add(instance.id);
            pendingDeath = null;
        } else if (ticks % 20 == 0 && unsavedDeaths.contains(instance.id)) {
            if (activeJourney == null || !activeJourney.failed[0] || saveAllWaypoints()) unsavedDeaths.remove(instance.id);
        }
    }
    private void handleKeys() {
        if (minecraft.screen != null) return;
        if (MapKeys.MAP.consumeClick()) { while (MapKeys.MAP.consumeClick()) {} MapUi.openMap(); return; }
        if (MapKeys.MANAGER.consumeClick()) { while (MapKeys.MANAGER.consumeClick()) {} MapUi.openWaypoints(); return; }
        if (MapKeys.CREATE.consumeClick()) { while (MapKeys.CREATE.consumeClick()) {} var p = currentPosition(); if (p != null) { createWaypoint(Math.floor(p.x()), p.y() == null ? null : Math.floor(p.y()), Math.floor(p.z()), dimension, "player"); return; } }
        while (MapKeys.INSTANT.consumeClick()) { var p = currentPosition(); if (p != null) { Waypoint w = newWaypoint(Math.floor(p.x()), p.y() == null ? null : Math.floor(p.y()), Math.floor(p.z()), dimension, "player"); if (saveWaypoint(w)) notify("yangworldmap.client.waypoint_created", w.name, "success"); } }
        while (MapKeys.HIDE.consumeClick()) {
            boolean before = enabled("minimap.enabled");
            setShortcut("minimap.enabled", !before);
            boolean after = enabled("minimap.enabled");
            if (after != before) notify(after ? "yangworldmap.ui.shortcut_minimap_shown" : "yangworldmap.ui.shortcut_minimap_hidden", "", "info");
        }
        while (MapKeys.MODE.consumeClick()) {
            String before = mode, candidate = mode;
            for (int step = 0; step < 3; step++) {
                candidate = candidate.equals("auto") ? "surface" : candidate.equals("surface") ? "cave" : "auto";
                if (setMode(candidate)) break;
            }
            if (!mode.equals(before)) notify("yangworldmap.ui.shortcut_mode", Component.translatable("yangworldmap.ui." + mode).getString(), "info");
        }
        if (MapKeys.LAYOUT.consumeClick()) { while (MapKeys.LAYOUT.consumeClick()) {} MapUi.openHudEditor(); return; }
        while (MapKeys.PRESET.consumeClick()) {
            String before = settings.text("minimap.preset.active", instanceId(), dimension);
            String next = before.equals("corner") ? "large" : before.equals("large") ? "none" : "corner";
            setShortcut("minimap.preset.active", next);
            String after = settings.text("minimap.preset.active", instanceId(), dimension);
            MapUi.refreshHud();
            if (!after.equals(before)) notify("yangworldmap.ui.shortcut_preset", moe.liar.yangworldmap.client.ui.UiLabels.choice(after), "info");
        }
        while (MapKeys.RANGE_UP.consumeClick()) changeRange(1);
        while (MapKeys.RANGE_DOWN.consumeClick()) changeRange(-1);
    }
    private void changeRange(int direction) {
        String preset = settings.text("minimap.preset.active", instanceId(), dimension);
        String key = preset.equals("none") ? "minimap.coverage" : "minimap.preset." + preset + ".coverage";
        if (settings.effective("minimap.coverage",instanceId(),dimension).locked() || settings.effective(key,instanceId(),dimension).locked()) return;
        int[] ranges = {64,128,256,512}; int before = settings.integer(key,instanceId(),dimension);
        int index = 0; while (index < ranges.length-1 && ranges[index] < before) index++;
        int requested = ranges[Math.max(0,Math.min(ranges.length-1,index+direction))];
        setShortcut(key, requested);
        int after = settings.integer(key,instanceId(),dimension);
        if (after != before) notify("yangworldmap.ui.shortcut_range", Integer.toString(after), "info");
    }
    private void setShortcut(String key, Object value) {
        if (settings.effective(key, instanceId(), dimension).locked()) return;
        if (instance == null) settings.setGlobal(key, value); else settings.setWorld(instance.id, key, value);
    }
    public void openSettings() { MapUi.openSettings(); }
    public void openProfiles() { MapUi.openProfiles(); }
    public void openWaypoints() { MapUi.openWaypoints(); }
    public void share(Waypoint point) {
        if (!enabled("waypoint.sharing")) return;
        String text = "[YWM] " + point.name.replaceAll("[\\r\\n]", " ") + " x:" + (int)Math.floor(point.x) + (point.y == null ? "" : " y:" + (int)Math.floor(point.y)) + " z:" + (int)Math.floor(point.z) + " dim:" + point.dimension;
        minecraft.setScreen(new ChatScreen(text, false));
    }
    public void notify(String title, String message, String kind) {
        ClientUi.toast(switch (kind.toLowerCase(Locale.ROOT)) { case "error" -> ToastKind.ERROR; case "warning" -> ToastKind.WARNING; case "success" -> ToastKind.SUCCESS; default -> ToastKind.INFO; }, Component.translatable(title), Component.literal(Objects.toString(message,"")));
    }
    public void report(String title, Exception ex) { YangWorldMap.LOGGER.error(title,ex); notify(title,Objects.toString(ex.getMessage(),ex.getClass().getSimpleName()),"error"); }
    private boolean saveJourneyPart(String id, Journey journey, int part) {
        long version = journey.versions[part];
        if (!journey.failed[part] && journey.saved[part] == version) return true;
        try {
            switch (part) {
                case 0 -> data.saveWaypoints(id, journey.points);
                case 1 -> data.saveGroups(id, journey.groups);
                case 2 -> data.saveRoutes(id, journey.routes);
                case 3 -> data.saveTrack(id, journey.track);
                default -> throw new IllegalArgumentException("Unknown journey part: " + part);
            }
            journey.saved[part] = version; journey.failed[part] = false;
            return true;
        } catch (IOException | RuntimeException ex) {
            journey.failed[part] = true;
            YangWorldMap.LOGGER.warn("Map edits retained for retry: {}", id, ex);
            return false;
        }
    }
    private boolean saveJourneyParts(String id, Journey journey, int count) {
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
    private boolean persistJourney(String id, Journey journey) {
        if (journey.dirty()) {
            if (journey == activeJourney && dataError != null) return false;
            if (!saveJourneyParts(id, journey, journey.saved.length)) return false;
        }
        if (journey != activeJourney) unsavedJourneys.remove(id, journey);
        return true;
    }
    private void persistJourney() {
        for (var entry : new ArrayList<>(unsavedJourneys.entrySet())) persistJourney(entry.getKey(), entry.getValue());
    }
    public void saveJourney() { persistJourney(); }
    public void shutdown() {
        persistJourney();
        terrain.close();
        if (!settings.isReadOnly()) {
            try { settings.save(); }
            catch (RuntimeException ex) { YangWorldMap.LOGGER.warn("Failed to save settings on shutdown", ex); }
        }
    }
    @Override public void disconnected() {
        dimensionModes.clear();trackedWaypoint=null;
        MapChat.clearPreviews();
        persistJourney(); terrain.flush(); terrain.activate(null, dimension); radar.clear(); navigation.clear(); track.disconnect();
        collaboration.clearAll(settings); identity.reset(); MapUi.disconnect(); resetInstance(); profile = null; dataError = null;
        trackedPlayer = null; lastLevel = null; pendingDeath = null; deathTracker.reset();
        admin = false; operatorLevel = 0; claimActionsSupported = false; skip = false; portalDestination = null; portalNeedsReplan = false; connectionFingerprint = ""; serverIdentity = null; protocolCompatible = false; negotiatedCapabilities = Set.of();
    }
    @Override public void capabilitiesChanged(boolean compatible, Set<String> capabilities) {
        protocolCompatible = compatible;
        negotiatedCapabilities = compatible ? Set.copyOf(capabilities) : Set.of();
        collaboration.capabilitiesChanged(compatible, negotiatedCapabilities);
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
                    JsonObject object = GSON.fromJson(json, JsonObject.class); admin = object.get("admin").getAsBoolean();
                    claimActionsSupported = object.has("claimActions") && !object.get("claimActions").isJsonNull() && object.get("claimActions").getAsBoolean();
                    var identityValue=object.get("worldId");
                    String nextIdentity = identityValue==null||identityValue.isJsonNull()?null:identityValue.getAsString();
                    if(nextIdentity!=null && nextIdentity.isBlank())nextIdentity=null;
                    boolean identityChanged = minecraft.getSingleplayerServer() == null && !Objects.equals(serverIdentity, nextIdentity);
                    if (identityChanged) { serverIdentity = nextIdentity; identity.setServerIdentity(nextIdentity); }
                    List<String> permissions = new ArrayList<>(); object.getAsJsonArray("permissions").forEach(v -> permissions.add(v.getAsString()));
                    operatorLevel = object.get("operatorLevel").getAsInt();
                    settings.setPolicyContext(object.get("player").getAsString(), permissions, operatorLevel);
                    if (identityChanged) { connectionFingerprint = ""; resolveIdentity(false, false); }
                }
                case "chunk_action_result" -> {
                    var res = GSON.fromJson(json, moe.liar.yangworldmap.server.CollaborationServer.ChunkActionResult.class);
                    if (res != null) notify(res.ok() ? "yangworldmap.ui.chunk_action_done" : "yangworldmap.ui.chunk_action_failed",
                            Objects.toString(res.message(), ""), res.ok() ? "success" : "warning");
                }
                case "policy_error" -> notify("yangworldmap.client.policy_error",GSON.fromJson(json,String.class),"error");
                default -> { if (!collaboration.receive(kind, json, settings)) YangWorldMap.LOGGER.debug("Unknown collaboration message {}",kind); }
            }
        } catch (RuntimeException ex) {
            if (kind.equals("policy_delta")) {
                try { ClientBridge.requestPolicy(); }
                catch (RuntimeException requestFailure) { ex.addSuppressed(requestFailure); }
            }
            report("yangworldmap.client.server_data_failed",ex);
        }
    }
}
