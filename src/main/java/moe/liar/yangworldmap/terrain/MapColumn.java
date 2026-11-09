package moe.liar.yangworldmap.terrain;

/** A recorded column. Colors are ARGB; light is block light, or -1 if unavailable. */
public record MapColumn(int x, int z, int height, String block, String biome,
                        int waterDepth, int light, long recordedAt, int color,
                        String underwaterBlock, int baseColor, int waterColor, int mapColor,
                        String stateKey, int tintColor, int caveDepth) {
    public MapColumn withColor(int value) {
        return new MapColumn(x, z, height, block, biome, waterDepth, light, recordedAt,
                value, underwaterBlock, baseColor, waterColor, mapColor, stateKey, tintColor, caveDepth);
    }
}
