package moe.liar.yangworldmap.terrain;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import moe.liar.yangworldmap.terrain.TerrainEngine.Key;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileKey;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileSource;

/** Content versions shared by both projections, guarded by the terrain lock. Eviction never resets a version. */
final class TileVersions {
    private record TileArea(String dimension, int layer, int lod, int x, int z) {}
    private record DimLayer(String dimension, int layer) { }
    private final Map<DimLayer, Long> evictedDimStamps = new HashMap<>();
    private final Map<TileArea, Long> tileStamps = new LinkedHashMap<>(1024, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<TileArea, Long> entry) {
            if (size() <= 262_144) return false;
            TileArea area = entry.getKey();
            evictedDimStamps.merge(new DimLayer(area.dimension(), area.layer()), entry.getValue(), Math::max);
            return true;
        }
    };
    private long contentStamp;
    private long regionTouches, colorInvalidations;
    private long colors;

    void reset() {
        tileStamps.clear();
        evictedDimStamps.clear();
        colors = ++contentStamp;
    }
    void invalidateColors() {
        colors = ++contentStamp;
        colorInvalidations++;
    }
    long colors() { return colors; }
    long touches() { return regionTouches; }
    long invalidations() { return colorInvalidations; }

    void touch(Key key) {
        regionTouches++;
        long stamp = ++contentStamp;
        for (int level = 0; level <= FlatTilePipeline.MAX_LOD; level++) {
            int x = key.rx() >> level, z = key.rz() >> level;
            tileStamps.put(new TileArea(key.dimension(), key.layer(), level, x, z), stamp);
            // East and south neighbors use this region's heights along their borders.
            int east = (key.rx() + 1) >> level, south = (key.rz() + 1) >> level;
            if (east != x) tileStamps.put(new TileArea(key.dimension(), key.layer(), level, east, z), stamp);
            if (south != z) tileStamps.put(new TileArea(key.dimension(), key.layer(), level, x, south), stamp);
        }
    }

    long stamp(TileKey key) {
        return stamp(new TileArea(key.dimension(), key.layer(), key.lod(), key.x(), key.z()));
    }
    private long stamp(TileArea area) {
        Long value = tileStamps.get(area);
        if (value == null) value = evictedDimStamps.getOrDefault(new DimLayer(area.dimension(), area.layer()), 0L);
        return Math.max(colors, value);
    }
    long stamp(TileSource source) {
        long version = colors;
        int size = TerrainFiles.REGION;
        for (int z = Math.floorDiv(source.minZ(), size); z <= Math.floorDiv(source.maxZ(), size); z++) {
            for (int x = Math.floorDiv(source.minX(), size); x <= Math.floorDiv(source.maxX(), size); x++) {
                version = Math.max(version, stamp(new TileArea(source.dimension(), source.layer(), 0, x, z)));
            }
        }
        return version;
    }
}
