package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.Ui;
import dev.fallacy.lib.ui.api.UiDocument;
import dev.fallacy.lib.ui.binding.BindingContext;
import dev.fallacy.lib.ui.binding.BindingSchema;
import dev.fallacy.lib.ui.client.HudHost;
import dev.fallacy.lib.ui.client.UiClientIntegration;
import dev.fallacy.lib.ui.document.UiDocuments;
import dev.fallacy.lib.ui.event.RegisterUiEvent;
import dev.fallacy.lib.ui.theme.UiThemes;
import java.util.Locale;
import java.util.Objects;
import java.util.StringJoiner;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.MapKeys;
import moe.liar.yangworldmap.client.render.MapViewState;
import moe.liar.yangworldmap.core.Coordinates;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.network.chat.Component;

/** Owns the mutually exclusive minimap and navigation HUDs, including their layout lifetimes. */
final class MapHud {
    private static final String MINIMAP = "yangworldmap:minimap", NAV = "yangworldmap:nav";
    private static final BindingSchema HUD_SCHEMA = BindingSchema.builder()
            .value("information", String.class, false).value("opacity", Double.class, false).build();
    private static final BindingSchema NAV_SCHEMA = BindingSchema.builder()
            .value("target", String.class, false).value("opacity", Double.class, false).build();
    private static final String[] DIRECTIONS = {"n", "ne", "e", "se", "s", "sw", "w", "nw"};
    private static final int INFORMATION_SHRINK_TICKS = 40;

    private record SizeKey(String information, boolean enlarged, int width, int height,
                           long revision, String instance, String dimension) {}
    private record Placement(String anchor, int x, int y, boolean hideWithDebug, String chat) {}
    private record Layout(String document, Placement placement, String theme, int size, int informationHeight) {}
    private record OffsetKey(String instance, String dimension, String preset, long revision) {}

    private final MapViewState view;
    private HudHost.HudHandle handle;
    private Layout mounted;
    private OffsetKey offsets;
    private SizeKey sizeKey;
    private MinimapSizing.Fit fit;
    private String information = "";
    private int bandHeight, shrinkTicks;

    MapHud(MapViewState view) { this.view = view; }

    void register(RegisterUiEvent event) {
        var preview = new Placement("top_left", 4, 4, false, "");
        event.registerDefinition(document(new Layout(MINIMAP, preview, "", 160, 24)), HUD_SCHEMA);
        event.registerPreview(MINIMAP, () -> bindings(MINIMAP, null));
        event.registerDefinition(document(new Layout(NAV, preview, "", 200, 28)), NAV_SCHEMA);
        event.registerPreview(NAV, () -> bindings(NAV, null));
    }

    private static UiDocument document(Layout layout) {
        Placement p = layout.placement;
        boolean minimap = MINIMAP.equals(layout.document);
        int height = minimap ? layout.size + layout.informationHeight : layout.informationHeight;
        var builder = Ui.hud(layout.document).cellSize(1).contentSize(layout.size, height).anchor(p.anchor, p.x, p.y);
        if (minimap) {
            builder.add(Ui.node("minimap", "yangworldmap:minimap_view").at(0, 0).size(layout.size, layout.size));
        }
        String id = minimap ? "information" : "target";
        builder.add(Ui.node(id, "yangworldmap:minimap_info").at(0, minimap ? layout.size : 0)
                .size(layout.size, layout.informationHeight).bind("text", id).bind("opacity", "opacity"));
        if (!layout.theme.isEmpty()) builder.theme(layout.theme);
        return builder.build();
    }

    private BindingContext bindings(String document, MapClient client) {
        if (NAV.equals(document)) {
            return BindingContext.builder(NAV_SCHEMA)
                    .value("opacity", Double.class, () -> chatOpacity(client))
                    .value("target", String.class, () -> client == null ? "Waypoint · 120 m" : target(client, client.currentPosition(), true))
                    .build();
        }
        return BindingContext.builder(HUD_SCHEMA).service(MapViewState.class, view)
                .value("opacity", Double.class, () -> client == null ? 1.0 : chatOpacity(client)
                        * client.settings().decimal("minimap.opacity", client.instanceId(), client.dimension()))
                .value("information", String.class, () -> client == null ? "Preview" : information).build();
    }

    private static double chatOpacity(MapClient c) {
        return c != null && Minecraft.getInstance().gui.screen() instanceof ChatScreen
                && "fade".equals(c.settings().text("minimap.chatVisibility", c.instanceId(), c.dimension())) ? 0.35 : 1.0;
    }

    void tick(MapClient c) {
        if (c.dimension() == null) { close(); return; }
        boolean showMap = c.enabled("minimap.enabled");
        if (!showMap && (c.navigation().target() == null || !c.enabled("navigation.enabled"))) {
            unmount();
            return;
        }
        String preset = c.settings().text("minimap.preset.active", c.instanceId(), c.dimension());
        String prefix = "none".equals(preset) ? "minimap." : "minimap.preset." + preset + ".";
        boolean enlarged = MapKeys.isHeldInGame("enlarge");
        boolean center = enlarged && "center".equals(c.settings().text("minimap.enlargeMode", c.instanceId(), c.dimension()));
        var window = Minecraft.getInstance().getWindow();
        int screenWidth = window.getGuiScaledWidth();
        int screenHeight = window.getGuiScaledHeight();
        int size;
        int height;
        if (showMap) {
            information = information(c);
            var key = new SizeKey(information, enlarged, screenWidth, screenHeight,
                    c.settings().revision(), c.instanceId(), c.dimension());
            if (!key.equals(sizeKey)) {
                fit = measure(c, key, prefix, center);
                sizeKey = key;
            }
            size = fit.size();
            height = reserveBand(fit.informationHeight(), Math.max(0, screenHeight - 8 - size));
        } else {
            size = 200;
            height = 28;
        }
        int totalHeight = showMap ? size + height : height;
        Placement placement = placement(c, prefix, center, showMap, size, totalHeight, screenWidth, screenHeight);
        Layout next = new Layout(showMap ? MINIMAP : NAV, placement, theme(showMap ? MINIMAP : NAV), size, height);
        if (next.equals(mounted)) return;
        unmount();
        handle = UiClientIntegration.hud().show(HudHost.ABOVE_HOTBAR, document(next), bindings(next.document, c));
        if (handle != null) {
            mounted = next;
            handle.setVisibility(HudHost.HudVisibility.of(!"hide".equals(placement.chat), false, !placement.hideWithDebug, true));
        }
    }

    private Placement placement(MapClient c, String prefix, boolean center, boolean showMap,
                                int contentWidth, int contentHeight, int screenWidth, int screenHeight) {
        var settings = c.settings();
        String instance = c.instanceId(), dimension = c.dimension();
        String anchor = center ? "center" : settings.text(prefix + "position", instance, dimension);
        int x = center && showMap ? 0 : 4, y = x;
        if ("custom".equals(anchor)) {
            var key = new OffsetKey(instance, dimension, prefix, settings.revision());
            if (!key.equals(offsets) || handle == null) {
                String source = "minimap.".equals(prefix) ? "minimap.preset.corner." : prefix;
                view.hudX = settings.integer(source + "x", instance, dimension);
                view.hudY = settings.integer(source + "y", instance, dimension);
                offsets = key;
            }
            anchor = "top_left";
            x = MinimapSizing.clampX(view.hudX, contentWidth, screenWidth);
            y = MinimapSizing.clampY(view.hudY, contentHeight, screenHeight);
        }
        return new Placement(anchor, x, y, c.enabled("minimap.hideWithDebug"),
                settings.text("minimap.chatVisibility", instance, dimension));
    }

    private static MinimapSizing.Fit measure(MapClient c, SizeKey key, String prefix, boolean center) {
        String size = prefix + "size";
        var limit = MinimapSizing.sizeLimit(c.settings(), key.instance, key.dimension, size);
        int candidate = center ? Math.max(160, Math.min(420, (int) (Math.min(key.width - 32, key.height - 48) * 0.72)))
                : c.settings().integer(size, key.instance, key.dimension);
        return MinimapSizing.fit(candidate, !center && c.enabled("minimap.autoSize"), !center && key.enlarged,
                limit, key.width, key.height, key.information);
    }

    private static String theme(String document) {
        String theme = UiDocuments.resolve(document).theme();
        if (theme != null && !theme.isBlank() && UiThemes.get(theme) != null) return theme;
        return UiThemes.get("yangworldmap:map") != null ? "yangworldmap:map" : "";
    }

    /** Grow immediately but avoid rebuilding on repeated line-wrap changes. */
    private int reserveBand(int needed, int available) {
        if (needed > bandHeight || bandHeight > available || (needed < bandHeight && ++shrinkTicks >= INFORMATION_SHRINK_TICKS)) {
            bandHeight = needed;
            shrinkTicks = 0;
        } else if (needed == bandHeight) shrinkTicks = 0;
        return bandHeight;
    }

    private void unmount() {
        if (handle != null) handle.close();
        handle = null;
        mounted = null;
    }

    void close() {
        unmount();
        bandHeight = shrinkTicks = 0;
        offsets = null;
        sizeKey = null;
        fit = null;
        information = "";
    }

    static String information(MapClient c) {
        if (!c.active()) return c.recordingStatus();
        var pos = c.currentPosition();
        var mc = Minecraft.getInstance();
        var lines = new StringJoiner("\n");
        var info = new StringJoiner(" · ");
        boolean coordinates = c.enabled("player.showCoordinates") && !c.enabled("privacy.hideCoordinates");
        if (coordinates && c.enabled("minimap.showCoordinates")) {
            lines.add((long) Math.floor(pos.x()) + " " + (pos.y() == null ? "?" : (long) Math.floor(pos.y())) + " " + (long) Math.floor(pos.z()));
        }
        if (c.enabled("minimap.showDirection") && c.enabled("player.showDirection") && !c.enabled("privacy.hideCoordinates")) {
            info.add(UiLabels.direction(mc.player.getDirection().getName()));
        }
        if (c.enabled("minimap.showDimension")) info.add(UiLabels.dimension(c.dimension()));
        if (c.enabled("minimap.showTime")) {
            long clock = mc.level.getOverworldClockTime();
            String time = String.format(Locale.ROOT, "%02d:%02d", (clock / 1000 + 6) % 24, (clock % 1000) * 60 / 1000);
            info.add(Component.translatable("yangworldmap.ui.day_time", clock / 24000L + 1, time).getString());
        }
        if (c.enabled("minimap.showWeather")) {
            String key = mc.level.isThundering() ? "weather_thunder" : mc.level.isRaining() ? "weather_rain" : "weather_clear";
            info.add(Component.translatable("yangworldmap.ui." + key).getString());
        }
        if (c.enabled("minimap.showLight")) {
            info.add(Component.translatable("yangworldmap.ui.light").getString() + ": " + mc.level.getMaxLocalRawBrightness(mc.player.blockPosition()));
        }
        if (coordinates && c.enabled("minimap.showConvertedCoordinates")) {
            String converted = MapUi.convertedCoordinates(c, pos);
            if (!converted.isEmpty()) info.add(converted);
        }
        if (c.enabled("minimap.showBiome")) {
            mc.level.getBiome(mc.player.blockPosition()).unwrapKey().ifPresent(key -> info.add(UiLabels.biome(key.identifier().toString())));
        }
        if (c.enabled("minimap.showSlimeChunk")) {
            Long seed = c.slimeSeed(c.dimension());
            if (seed != null && MapClient.isSlimeChunk(seed, mc.player.getBlockX() >> 4, mc.player.getBlockZ() >> 4)) {
                info.add(Component.translatable("yangworldmap.ui.slime_chunk").getString());
            }
        }
        if (info.length() > 0) lines.add(info.toString());
        String target = target(c, pos, false);
        if (!target.isEmpty()) lines.add(target);
        return lines.toString();
    }

    private static String target(MapClient client, Coordinates.Position pos, boolean direction) {
        var target = client.navigation().target();
        if (target == null) return "";
        if (!Objects.equals(target.dimension, pos.dimension())) return target.name + " · " + UiLabels.dimension(target.dimension);
        double dx = target.x - pos.x(), dz = target.z - pos.z();
        String label = target.name;
        boolean hidden = client.enabled("privacy.hideCoordinates");
        if (direction && client.enabled("player.showDirection") && !hidden) {
            int bearing = Math.floorMod((int) Math.round(Math.atan2(dx, -dz) / (Math.PI / 4)), 8);
            label += " · " + UiLabels.direction(DIRECTIONS[bearing]);
        }
        label += String.format(" · %.0f m", Math.hypot(dx, dz));
        if (!hidden && client.enabled("player.showCoordinates") && target.y != null && pos.y() != null) {
            label += String.format(" · ΔY %.0f", target.y - pos.y());
        }
        return label;
    }
}
