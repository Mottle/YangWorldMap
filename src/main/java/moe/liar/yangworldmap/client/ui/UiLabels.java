package moe.liar.yangworldmap.client.ui;

import moe.liar.yangworldmap.core.WaypointManager;

import net.minecraft.network.chat.Component;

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
}
