package moe.liar.yangworldmap.terrain;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import moe.liar.yangworldmap.terrain.FlatTilePipeline.TextureEntry;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileKey;
import moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest;
import static moe.liar.yangworldmap.terrain.FlatTilePipeline.MAX_LOD;
import static moe.liar.yangworldmap.terrain.FlatTilePipeline.TILE;

/** Crops a non-overlapping fallback plan from already resident textures. */
record FlatTileFallback(Map<TileKey, TextureEntry> textures, Function<Set<TileKey>, Set<TileKey>> knownEmpty) {
    void addFallbacks(Set<TileKey> missingCoverage, ViewRequest request, List<MapTile> fallback) {
        if (textures.isEmpty()) return;
        int lod = missingCoverage.iterator().next().lod();
        Set<TileKey> subdivide = new HashSet<>();
        for (TileKey key : textures.keySet()) markFallbackAncestors(key, lod, request, missingCoverage, subdivide);
        Set<TileKey> candidateEmpty = new HashSet<>();
        for (TileKey key : missingCoverage) {
            for (int level = lod + 1; level <= MAX_LOD; level++) candidateEmpty.add(ancestor(key, level, request));
            if (subdivide.contains(key)) collectCandidateEmpty(key, subdivide, candidateEmpty);
        }
        Set<TileKey> empty = knownEmpty.apply(candidateEmpty);
        for (TileKey key : missingCoverage) {
            TileKey source = null;
            for (int level = lod + 1; level <= MAX_LOD; level++) {
                TileKey parent = ancestor(key, level, request);
                if (empty.contains(parent)) break;
                TextureEntry parentEntry = textures.get(parent);
                if (parentEntry == null) continue;
                if (!parentEntry.needsRefresh) { source = parent; break; }
                if (source == null) source = parent;
            }
            collectFallback(key, source, subdivide, empty, fallback);
        }
    }

    private void collectCandidateEmpty(TileKey area, Set<TileKey> subdivide, Set<TileKey> out) {
        if (!subdivide.contains(area)) {
            out.add(area);
            return;
        }
        int level = area.lod() - 1;
        for (int dz = 0; dz < 2; dz++) for (int dx = 0; dx < 2; dx++) {
            TileKey child = new TileKey(area.dimension(), area.layer(), level, area.x() * 2 + dx, area.z() * 2 + dz, area.request().cacheKey(level));
            out.add(child);
            if (subdivide.contains(child)) collectCandidateEmpty(child, subdivide, out);
        }
    }

    private static void markFallbackAncestors(TileKey key, int lod, ViewRequest request,
                                              Set<TileKey> missing, Set<TileKey> subdivide) {
        // LOD 0 shares the two coverage modes. Higher levels must use the caller's mode.
        if (key.lod() >= lod || !request.cacheKey(key.lod()).equals(key.request())
                || !missing.contains(ancestor(key, lod, request))) return;
        for (int level = key.lod() + 1; level <= lod; level++) subdivide.add(ancestor(key, level, request));
    }

    private void collectFallback(TileKey area, TileKey source, Set<TileKey> subdivide, Set<TileKey> empty, List<MapTile> result) {
        if (empty.contains(area)) return;
        TextureEntry local = textures.get(area);
        // A partial pyramid cannot hide a complete parent or any of its finer children.
        if (local != null && (!local.needsRefresh || source == null)) source = area;
        if (subdivide.contains(area)) {
            int level = area.lod() - 1;
            for (int dz = 0; dz < 2; dz++) for (int dx = 0; dx < 2; dx++) {
                collectFallback(new TileKey(area.dimension(), area.layer(), level, area.x() * 2 + dx, area.z() * 2 + dz, area.request().cacheKey(level)),
                        source, subdivide, empty, result);
            }
        } else if (source != null) {
            TextureEntry entry = textures.get(source);
            int size = TILE << area.lod(), sourceSize = TILE << source.lod();
            result.add(new MapTile(entry.id, area.x() * size, area.z() * size, size, entry.uploadedContentRevision, entry.change,
                    source.x() * sourceSize, source.z() * sourceSize, sourceSize));
        }
    }

    private static TileKey ancestor(TileKey key, int lod, ViewRequest request) {
        int factor = 1 << (lod - key.lod());
        return new TileKey(key.dimension(), key.layer(), lod, Math.floorDiv(key.x(), factor), Math.floorDiv(key.z(), factor), request.cacheKey(lod));
    }
}
