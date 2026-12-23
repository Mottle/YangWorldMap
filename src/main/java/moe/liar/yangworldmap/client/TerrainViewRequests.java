package moe.liar.yangworldmap.client;

import java.util.Objects;
import moe.liar.yangworldmap.config.SettingKeys;
import moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest;
import net.minecraft.client.Minecraft;

/** Shared view policy for map windows, HUD and background overview reads. */
public final class TerrainViewRequests {
    private TerrainViewRequests() {}

    public static ViewRequest minimap(MapClient client, String dimension) {
        return request(client, dimension, "color", false, false, false);
    }

    public static ViewRequest world(MapClient client, String dimension, String mode,
                                    boolean unlit, boolean contours, boolean surface) {
        var settings = client.settings();
        String owner = client.instanceId();
        if ("color".equals(mode)) {
            if (settings.get(SettingKeys.LAYERS_HEIGHT, owner, dimension)) mode = "height";
            else if (settings.get(SettingKeys.LAYERS_BIOME, owner, dimension)) mode = "biome";
            else if (settings.get(SettingKeys.LAYERS_LIGHT, owner, dimension)) mode = "light";
        }
        return request(client, dimension, mode, unlit || settings.get(SettingKeys.LAYERS_UNLIT, owner, dimension),
                contours, surface);
    }

    private static ViewRequest request(MapClient client, String dimension, String mode,
                                       boolean unlit, boolean contours, boolean surface) {
        var settings = client.settings();
        String owner = client.instanceId();
        int lighting = "color".equals(mode) && settings.get(SettingKeys.WORLDMAP_LIGHTING, owner, dimension)
                ? ambientSkyLight(client, dimension) : -1;
        return new ViewRequest(settings.get(SettingKeys.WORLDMAP_COLOR_MODE, owner, dimension), mode,
                settings.get(SettingKeys.WORLDMAP_HEIGHT_SHADING, owner, dimension), unlit, contours, surface, lighting);
    }

    private static int ambientSkyLight(MapClient m, String d) {
        var level = Minecraft.getInstance().level;
        if (level != null && Objects.equals(d, m.dimension())) {
            if (!level.dimensionType().hasSkyLight()) return "minecraft:the_end".equals(d) ? 8 : 4;
            return Math.max(4, 15 - level.getSkyDarken());
        }
        if ("minecraft:the_nether".equals(d)) return 4;
        if ("minecraft:the_end".equals(d)) return 8;
        return 15;
    }
}
