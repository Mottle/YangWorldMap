package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.event.RegisterUiEvent;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.runtime.UiView;
import dev.fallacy.lib.ui.widget.WidgetContext;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.config.SettingKey;
import moe.liar.yangworldmap.config.SettingKeys;
import moe.liar.yangworldmap.core.MapProjection;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;

import java.util.Objects;

/** FallacyLib widget registration and shared helpers for map rendering widgets. */
public final class MapWidgets {
    private MapWidgets() {}

    public static void register(RegisterUiEvent event) {
        event.registerWidget(new WorldMapCanvasWidget());
        event.registerWidget(new MinimapWidgets.Minimap());
        event.registerWidget(new MinimapWidgets.Preview());
        event.registerWidget(new MinimapWidgets.Info());
    }

    /** Releases the shared live minimap ring cache on disconnect. */
    public static void closeMinimapCache() {
        MinimapWidgets.Minimap.closeSharedCache();
    }

    /** Releases the shared live isometric cache on disconnect. */
    public static void closeIsometricCache() {
        WorldMapCanvasWidget.closeSharedCache();
    }

    /** Dispatches world-map shortcuts even when toolbar or sidebar widgets currently hold focus. */
    public static boolean handleCanvasKey(UiView view, KeyEvent e, MapViewState s) {
        MapClient m = MapClient.get();
        if (m == null || s == null || s.canvasBounds == null) return false;
        return WorldMapCanvasWidget.handleKey(view, s.canvasBounds, s.canvasMouseX, s.canvasMouseY, e, m, s);
    }

    public static TerrainEngine.ViewRequest currentViewRequest(MapClient m, MapViewState s, String dimension) {
        return viewRequest(m, s, dimension, false);
    }

    static TerrainEngine.ViewRequest viewRequest(MapClient m, MapViewState s, String d, boolean minimap) {
        String mode = minimap ? "color" : s.colorLayer;
        if (!minimap && "color".equals(mode)) {
            mode = setting(m, SettingKeys.LAYERS_HEIGHT, d) ? "height"
                    : setting(m, SettingKeys.LAYERS_BIOME, d) ? "biome"
                    : setting(m, SettingKeys.LAYERS_LIGHT, d) ? "light" : "color";
        }
        int lighting = "color".equals(mode) && setting(m, SettingKeys.WORLDMAP_LIGHTING, d) ? ambientSkyLight(m, d) : -1;
        return new TerrainEngine.ViewRequest(
                setting(m, SettingKeys.WORLDMAP_COLOR_MODE, d),
                mode,
                setting(m, SettingKeys.WORLDMAP_HEIGHT_SHADING, d),
                !minimap && (s.unlitOverlay || setting(m, SettingKeys.LAYERS_UNLIT, d)),
                !minimap && s.contours,
                !minimap && s.displayedLayer() < 0,
                lighting);
    }

    static int guiScale() {
        Minecraft mc = Minecraft.getInstance();
        return mc != null && mc.getWindow() != null ? Math.max(1, mc.getWindow().getGuiScale()) : 1;
    }

    static boolean useLinearFilter(double zoom, int sourceSize) {
        return useLinearFilter(zoom, sourceSize, 1);
    }

    static boolean useLinearFilter(double zoom, int sourceSize, int guiScale) {
        return zoom * Math.max(1, guiScale) * (sourceSize / 512.0) < 0.99;
    }

    static boolean useMipmaps(double zoom, int sourceSize, int guiScale) {
        return zoom * Math.max(1, guiScale) * (sourceSize / 512.0) < 0.5;
    }

    /** Intersection with the projection's reference plane, used only as a zoom anchor. */
    static double[] isometricZoomFallback(MapViewState s, double dx, double dy) {
        return MapProjection.isoZoomFallback(s.centerX, s.centerZ, s.zoom, s.orientation, dx, dy);
    }

    static double[] project(PixelRect b, MapViewState s, double x, double z, double h) {
        return project(b, s, x, z, h, s.orientation);
    }

    static double[] project(PixelRect b, MapViewState s, double x, double z, double h, int orientation) {
        return MapProjection.projectIso(cx(b), cy(b), s.centerX, s.centerZ, s.zoom, s.heightScale, orientation, x, z, h);
    }

    static double[] point(PixelRect b, MapViewState s, double x, double z, Double y) {
        return s.isometric
                ? project(b, s, x, z, y == null ? MapProjection.REFERENCE_Y : y)
                : new double[]{cx(b) + (x - s.centerX) * s.zoom, cy(b) + (z - s.centerZ) * s.zoom};
    }

    static MapViewState state(WidgetContext c) {
        MapViewState state = c.service(MapViewState.class);
        if (state != null) return state;
        // FallacyLib's literal layout editor mounts custom widgets with an empty binding context.
        // Keep its state on the individual node instead of sharing a live map view.
        state = (MapViewState) c.state("map.view");
        if (state == null) {
            state = new MapViewState();
            c.putState("map.view", state);
        }
        return state;
    }

    static String dim(MapViewState s, MapClient m) { return s.dimension == null ? m.dimension() : s.dimension; }
    static String instance(MapClient m) { return m.instance() == null ? null : m.instance().id; }
    static <T> T setting(MapClient m, SettingKey<T> key, String d) { return m.settings().get(key, instance(m), d); }
    static boolean bool(MapClient m, String key, String d) { return m.settings().bool(key, instance(m), d); }
    static int integer(MapClient m, String key, String d) { return m.settings().integer(key, instance(m), d); }
    static String text(MapClient m, String key, String d) { return m.settings().text(key, instance(m), d); }

    static boolean radarNames(boolean showRadarNames, boolean showPlayerNames, String category) {
        return showRadarNames && (!"player".equals(category) || showPlayerNames);
    }

    static boolean radarNames(MapClient m, String d, String category) {
        return radarNames(setting(m, SettingKeys.RADAR_SHOW_NAMES, d), setting(m, SettingKeys.PLAYER_SHOW_NAMES, d), category);
    }

    static Waypoint target(MapClient m, String d) {
        return setting(m, SettingKeys.NAVIGATION_ENABLED, d) ? m.navigation().target() : null;
    }

    static int ambientSkyLight(MapClient m, String d) {
        var level = Minecraft.getInstance().level;
        if (level != null && Objects.equals(d, m.dimension())) {
            if (!level.dimensionType().hasSkyLight()) return "minecraft:the_end".equals(d) ? 8 : 4;
            return Math.max(4, 15 - level.getSkyDarken());
        }
        if ("minecraft:the_nether".equals(d)) return 4;
        if ("minecraft:the_end".equals(d)) return 8;
        return 15;
    }

    static double cx(PixelRect b) { return b.x() + b.width() / 2.0; }
    static double cy(PixelRect b) { return b.y() + b.height() / 2.0; }
    static int ir(double n) { return (int) Math.round(n); }
    static float partialTick(WidgetContext c) {
        Minecraft mc = Minecraft.getInstance();
        return mc != null ? mc.getDeltaTracker().getGameTimeDeltaPartialTick(false) : c.delta();
    }
    static double snapPixel(double v) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getWindow() == null) return v;
        return snapPixel(v, mc.getWindow().getGuiScale());
    }
    static double snapPixel(double v, int guiScale) {
        if (!Double.isFinite(v) || guiScale <= 0) return v;
        return guiScale > 1 ? Math.round(v * guiScale) / (double) guiScale : Math.round(v);
    }
    static int floor(double n) { return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, Math.floor(n))); }
    static int color(int c) { return (c & 0xff000000) == 0 ? c | 0xff000000 : c; }
    static int withAlpha(int c, int alpha) { return (Math.max(0, Math.min(255, alpha)) << 24) | (c & 0xffffff); }
}
