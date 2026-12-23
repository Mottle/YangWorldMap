package moe.liar.yangworldmap.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Typed catalog of core settings registered in {@link MapSettings}. */
public final class SettingKeys {
    private static final List<SettingKey<?>> REGISTERED = new ArrayList<>();

    public static final SettingKey<Boolean> MINIMAP_ENABLED = bool("minimap.enabled");
    public static final SettingKey<Double> MINIMAP_OPACITY = decimal("minimap.opacity");
    public static final SettingKey<Integer> MINIMAP_COVERAGE = integer("minimap.coverage");
    public static final SettingKey<Boolean> MINIMAP_ROTATE = bool("minimap.rotate");
    public static final SettingKey<String> MINIMAP_SHAPE = text("minimap.shape");
    public static final SettingKey<String> MINIMAP_MAP_TYPE = text("minimap.mapType");
    public static final SettingKey<Boolean> MINIMAP_SYNC_MAP_TYPE = bool("minimap.syncMapType");
    public static final SettingKey<String> MINIMAP_CHAT_VISIBILITY = text("minimap.chatVisibility");
    public static final SettingKey<String> MINIMAP_ENLARGE_MODE = text("minimap.enlargeMode");
    public static final SettingKey<String> MINIMAP_PRESET_ACTIVE = text("minimap.preset.active");
    public static final SettingKey<Boolean> MINIMAP_SHOW_FRAME = bool("minimap.showFrame");
    public static final SettingKey<Boolean> MINIMAP_SHOW_NORTH = bool("minimap.showNorth");
    public static final SettingKey<Boolean> MINIMAP_SHOW_TARGET_ARROW = bool("minimap.showTargetArrow");
    public static final SettingKey<Boolean> MINIMAP_SHOW_ALL_WAYPOINT_ARROWS = bool("minimap.showAllWaypointArrows");
    public static final SettingKey<Boolean> MINIMAP_AUTO_SIZE = bool("minimap.autoSize");
    public static final SettingKey<Boolean> MINIMAP_CHUNK_GRID = bool("minimap.chunkGrid");
    public static final SettingKey<Boolean> MINIMAP_SLIME_CHUNKS = bool("minimap.slimeChunks");
    public static final SettingKey<Boolean> MINIMAP_SHOW_SLIME_CHUNK = bool("minimap.showSlimeChunk");
    public static final SettingKey<Boolean> MINIMAP_SHOW_WEATHER = bool("minimap.showWeather");

    public static final SettingKey<Boolean> WORLDMAP_ENABLED = bool("worldmap.enabled");
    public static final SettingKey<String> WORLDMAP_MAP_TYPE = text("worldmap.mapType");
    public static final SettingKey<String> WORLDMAP_COLOR_MODE = text("worldmap.colorMode");
    public static final SettingKey<Boolean> WORLDMAP_HEIGHT_SHADING = bool("worldmap.heightShading");
    public static final SettingKey<Boolean> WORLDMAP_SMOOTH_ZOOM = bool("worldmap.smoothZoom");
    public static final SettingKey<Boolean> WORLDMAP_LIGHTING = bool("worldmap.lighting");
    public static final SettingKey<Boolean> WORLDMAP_CHUNK_GRID = bool("worldmap.chunkGrid");
    public static final SettingKey<Boolean> WORLDMAP_REGION_GRID = bool("worldmap.regionGrid");
    public static final SettingKey<Boolean> WORLDMAP_SHOW_PLAYER = bool("worldmap.showPlayer");
    public static final SettingKey<Double> WORLDMAP_ISO_HEIGHT_SCALE = decimal("worldmap.isometric.heightScale");

    public static final SettingKey<Boolean> MAP_TYPE_CAVE_ENABLED = bool("mapType.caveEnabled");
    public static final SettingKey<String> MAP_TYPE_DIMENSION_MODES = text("mapType.dimensionModes");

    public static final SettingKey<Boolean> CAVE_ENABLED = bool("cave.enabled");
    public static final SettingKey<Boolean> CAVE_AUTO = bool("cave.auto");
    public static final SettingKey<Boolean> CAVE_NETHER_ENABLED = bool("cave.netherEnabled");
    public static final SettingKey<Boolean> CAVE_FOLLOW_LAYER = bool("cave.followLayer");
    public static final SettingKey<Integer> CAVE_MIN_Y = integer("cave.minY");
    public static final SettingKey<Integer> CAVE_MAX_Y = integer("cave.maxY");
    public static final SettingKey<Integer> CAVE_LAYER_HEIGHT = integer("cave.layerHeight");

    public static final SettingKey<Boolean> TERRAIN_RECORDING = bool("terrain.recording");
    public static final SettingKey<Boolean> TERRAIN_WRITE_CACHE = bool("terrain.writeCache");
    public static final SettingKey<String> TERRAIN_ALLOWED_DIMENSIONS = text("terrain.allowedDimensions");
    public static final SettingKey<Integer> TERRAIN_RECORDING_RADIUS = integer("terrain.recordingRadius");
    public static final SettingKey<Integer> PERFORMANCE_CACHE_SIZE_MB = integer("performance.cacheSizeMb");
    public static final SettingKey<Integer> PERFORMANCE_UPDATE_BUDGET = integer("performance.updateBudget");
    public static final SettingKey<Boolean> PERFORMANCE_PERSISTENT_CACHE = bool("performance.persistentCache");
    public static final SettingKey<Integer> PERFORMANCE_GPU_CACHE_SIZE_MB = integer("performance.gpuCacheSizeMb");

    public static final SettingKey<Boolean> WAYPOINT_ENABLED = bool("waypoint.enabled");
    public static final SettingKey<Boolean> WAYPOINT_SHOW_ON_MAP = bool("waypoint.showOnMap");
    public static final SettingKey<Boolean> WAYPOINT_SHOW_ON_MINIMAP = bool("waypoint.showOnMinimap");
    public static final SettingKey<Boolean> WAYPOINT_SHARING = bool("waypoint.sharing");
    public static final SettingKey<Boolean> WAYPOINT_SHOW_ALL_NAMES = bool("waypoint.showAllNames");
    public static final SettingKey<Boolean> WAYPOINT_CROSS_DIMENSION = bool("waypoint.crossDimension");

    public static final SettingKey<Boolean> DEATH_AUTO_CREATE = bool("death.autoCreate");
    public static final SettingKey<Boolean> DEATH_AUTO_NAVIGATE = bool("death.autoNavigate");
    public static final SettingKey<Integer> DEATH_KEEP_COUNT = integer("death.keepCount");

    public static final SettingKey<Boolean> NAVIGATION_ENABLED = bool("navigation.enabled");
    public static final SettingKey<Boolean> NAVIGATION_CLEAR_ON_ARRIVAL = bool("navigation.clearOnArrival");
    public static final SettingKey<Boolean> NAVIGATION_ROUTES = bool("navigation.routes");
    public static final SettingKey<Boolean> NAVIGATION_TRACK = bool("navigation.track");
    public static final SettingKey<Boolean> NAVIGATION_TELEPORT = bool("navigation.teleport");
    public static final SettingKey<Integer> NAVIGATION_ARRIVAL_DISTANCE = integer("navigation.arrivalDistance");
    public static final SettingKey<Integer> NAVIGATION_ARRIVAL_HEIGHT = integer("navigation.arrivalHeight");

    public static final SettingKey<Boolean> RADAR_SHOW_NAMES = bool("radar.showNames");
    public static final SettingKey<Boolean> RADAR_SHOW_AVATARS = bool("radar.showAvatars");
    public static final SettingKey<Boolean> RADAR_SHOW_HEIGHT_DIFFERENCE = bool("radar.showHeightDifference");
    public static final SettingKey<Boolean> PLAYER_SHOW_NAMES = bool("player.showNames");
    public static final SettingKey<Boolean> PLAYER_TEAM_POSITIONS = bool("player.teamPositions");

    public static final SettingKey<Boolean> LAYERS_SLIME_CHUNKS = bool("layers.slimeChunks");
    public static final SettingKey<Boolean> LAYERS_HEIGHT = bool("layers.height");
    public static final SettingKey<Boolean> LAYERS_BIOME = bool("layers.biome");
    public static final SettingKey<Boolean> LAYERS_LIGHT = bool("layers.light");
    public static final SettingKey<Boolean> LAYERS_UNLIT = bool("layers.unlit");
    public static final SettingKey<Boolean> EXPORT_ENABLED = bool("export.enabled");
    public static final SettingKey<Boolean> PRIVACY_HIDE_COORDINATES = bool("privacy.hideCoordinates");
    public static final SettingKey<Boolean> PROFILE_CONFIRM_DIMENSION_CHANGE = bool("profile.confirmDimensionChange");

    private static final List<SettingKey<?>> ALL = Collections.unmodifiableList(new ArrayList<>(REGISTERED));

    private SettingKeys() {}

    public static List<SettingKey<?>> all() {
        return ALL;
    }

    private static SettingKey<Boolean> bool(String id) {
        return register(id, Boolean.class);
    }

    private static SettingKey<Integer> integer(String id) {
        return register(id, Integer.class);
    }

    private static SettingKey<Double> decimal(String id) {
        return register(id, Double.class);
    }

    private static SettingKey<String> text(String id) {
        return register(id, String.class);
    }

    private static <T> SettingKey<T> register(String id, Class<T> type) {
        SettingKey<T> key = new SettingKey<>(id, type);
        REGISTERED.add(key);
        return key;
    }
}
