package moe.liar.yangworldmap.client.ui;

import moe.liar.yangworldmap.core.WaypointManager;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/** Built-in stored group names remain stable across client language changes. */
public final class UiLabels {
    private UiLabels() {}
    public static String group(String stored) {
        if(stored==null)return "";
        String key=switch(stored){case WaypointManager.GROUP_COMMON->"common";case WaypointManager.GROUP_DEATHS->"deaths";case WaypointManager.GROUP_TEMPORARY->"temporary";case WaypointManager.GROUP_ARCHIVED_DEATHS->"archived_deaths";default->null;};
        return key==null?stored:Component.translatable("yangworldmap.group."+key).getString();
    }
    /** Player-facing dimension name; modded dimensions fall back to their ID. */
    public static String dimension(String id) {
        if(id==null)return "";
        String key=switch(id){case "minecraft:overworld"->"overworld";case "minecraft:the_nether"->"the_nether";case "minecraft:the_end"->"the_end";default->null;};
        return key==null?id:Component.translatable("yangworldmap.dimension."+key).getString();
    }
    /** Vanilla and modded biomes ship "biome.namespace.path" names; unknown ones keep their ID. */
    public static String biome(String id) {
        if(id==null||id.isEmpty())return "";
        int colon=id.indexOf(':');
        String key="biome."+(colon<0?"minecraft."+id:id.substring(0,colon)+"."+id.substring(colon+1));
        return Component.translatableWithFallback(key,id).getString();
    }
    public static String direction(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String norm = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("n", "ne", "e", "se", "s", "sw", "w", "nw", "north", "south", "east", "west").contains(norm)) return raw;
        return Component.translatableWithFallback("yangworldmap.ui.dir." + norm, raw).getString();
    }
    public static String choice(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String norm = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (norm) {
            case "auto", "surface", "cave" -> Component.translatableWithFallback("yangworldmap.ui." + norm, raw).getString();
            case "corner" -> Component.translatableWithFallback("yangworldmap.ui.hud_preset_corner", raw).getString();
            case "large" -> Component.translatableWithFallback("yangworldmap.ui.hud_preset_large", raw).getString();
            case "none" -> Component.translatableWithFallback("yangworldmap.ui.hud_preset_none", raw).getString();
            case "top_left", "top_right", "bottom_left", "bottom_right" -> Component.translatableWithFallback("yangworldmap.ui." + norm, raw).getString();
            case "detail" -> Component.translatableWithFallback("yangworldmap.ui.hud_enlarge_detail", raw).getString();
            case "area" -> Component.translatableWithFallback("yangworldmap.ui.hud_enlarge_area", raw).getString();
            case "center" -> Component.translatableWithFallback("yangworldmap.ui.hud_enlarge_center", raw).getString();
            case "square", "circle", "custom", "show", "fade", "hide", "texture", "vanilla", "map", "force", "limit", "default", "relative", "absolute", "off", "on", "range", "layer", "all" ->
                    Component.translatableWithFallback("yangworldmap.ui.choice." + norm, raw).getString();
            case "zh_cn" -> "简体中文";
            case "en_us" -> "English";
            default -> raw;
        };
    }
    public static String entityType(String id) {
        if (id == null || id.isBlank()) return "";
        Identifier parsed = Identifier.tryParse(id);
        if (parsed == null) return id;
        return BuiltInRegistries.ENTITY_TYPE.getOptional(parsed)
                .map(type -> type.getDescription().getString())
                .orElse(id);
    }
    public static String waypointType(String type) {
        if (type == null || type.isBlank() || "normal".equals(type)) return "";
        return Component.translatableWithFallback("yangworldmap.ui.waypoint_type." + type, type).getString();
    }
    public static String settingValue(Object value) {
        if (value instanceof Boolean b) return choice(b ? "on" : "off");
        return choice(String.valueOf(value));
    }
}
