package moe.liar.yangworldmap.terrain;

import moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest;

/** Cached bases are independent of time of day. Only presentation uses the live sky level. */
public final class TileLighting {
    private TileLighting() {}

    public static boolean relightable(ViewRequest view) {
        return "color".equals(view.mode()) && view.lightingLevel() >= 0;
    }

    public static boolean canPersist(String dimension, ViewRequest view) {
        return relightable(view) || TerrainEngine.isDiskCanonicalLighting(dimension, view.lightingLevel());
    }

    public static boolean compatible(TerrainEngine.RawRenderTile raw, ViewRequest view) {
        return raw.pixels().length == 0 || !relightable(view)
                || raw.lightMap() != null && raw.lightMap().length == raw.pixels().length;
    }

    public static int[] display(int[] pixels, byte[] lightMap, boolean surface, ViewRequest view) {
        return relightable(view) ? BlockColors.relightPixels(pixels, lightMap, surface, view.lightingLevel()) : pixels;
    }
}
