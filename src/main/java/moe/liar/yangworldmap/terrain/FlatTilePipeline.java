package moe.liar.yangworldmap.terrain;

import moe.liar.yangworldmap.cache.CpuBudget;
import moe.liar.yangworldmap.cache.GpuBudget;
import moe.liar.yangworldmap.client.platform.DynamicMapTexture;
import moe.liar.yangworldmap.terrain.TerrainEngine.Availability;
import moe.liar.yangworldmap.terrain.TerrainEngine.AvailabilityStamp;
import moe.liar.yangworldmap.terrain.TerrainEngine.Key;
import moe.liar.yangworldmap.terrain.TerrainEngine.RegionData;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileArea;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileKey;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileQuery;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileSource;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileStats;
import moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest;
import net.minecraft.resources.Identifier;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/** Manages flat 2D terrain tile pyramids, 64x64 incremental sub-tile recoloring, GPU textures, and fallback planning. */
final class FlatTilePipeline {
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();
    private static final int REGION = TerrainFiles.REGION;
    private static final int TILE = 512;
    private static final long TEXTURE_BYTES = DynamicMapTexture.estimatedGpuBytes(TILE, TILE, true);
    private static final int MAX_LOD = 6;
    private static final int[] EMPTY_PIXELS = new int[0];
    private static final int LIGHTING_RELIGHTABLE = -2;

    private final TerrainEngine engine;
    final LinkedHashMap<TileKey, TextureEntry> textures = new LinkedHashMap<>(32, .75f, true);
    private final Map<Identifier, TextureEntry> textureAccounts = new HashMap<>();
    final Set<TileKey> pendingTiles = new HashSet<>();
    final Map<TileKey, Long> emptyTiles = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<TileKey, Long> entry) { return size() > 4096; }
    };
    private record FlatTileMeta(long revision, long epoch, long colorStamp, int lightingLevel, boolean any, boolean draftColors, long[] subStamps, byte[] lightMap) { }
    final CpuBudget.Pixels<TileKey> flatPixels = new CpuBudget.Pixels<>();
    final Map<TileKey, FlatTileMeta> flatPixelMeta = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<TileKey, FlatTileMeta> entry) { return size() > 4096; }
            });
    private final AtomicLong subTilesRecolored = new AtomicLong(), subTilesSkipped = new AtomicLong();
    final LinkedHashMap<TileKey, Long> tileRetryAt = new LinkedHashMap<>();
    private record TileFault(long generation, long revision) { }
    final Map<TileKey, TileFault> tileFaults = new HashMap<>();
    private record DimLayer(String dimension, int layer) { }
    private final Map<DimLayer, Long> evictedDimStamps = new HashMap<>();
    final Map<TileArea, Long> tileStamps = new LinkedHashMap<>(1024, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<TileArea, Long> entry) {
            if (size() <= 262_144) return false;
            TileArea area = entry.getKey();
            evictedDimStamps.merge(new DimLayer(area.dimension(), area.layer()), entry.getValue(), Math::max);
            return true;
        }
    };
    private long contentStamp;
    private long regionTouches, colorInvalidations;
    final ConcurrentLinkedQueue<TilePixels> readyTiles = new ConcurrentLinkedQueue<>();
    private long uploadedContentSequence;
    private long flatRenderEpoch;
    private volatile TileQuery lastTileQuery = new TileQuery(0, 0, 0, 0);
    private volatile boolean lastQueryHadWanted;
    private final AtomicLong tilesRequested = new AtomicLong(), tilesBuilt = new AtomicLong();
    private long texturesCreated, texturesUpdated, texturesReleased;

    FlatTilePipeline(TerrainEngine engine) {
        this.engine = engine;
    }

    long subTilesRecolored() { return subTilesRecolored.get(); }
    long subTilesSkipped() { return subTilesSkipped.get(); }
    boolean hasReadyTiles() { return !readyTiles.isEmpty(); }
    boolean lastQueryIncomplete() { return lastQueryHadWanted; }

    void clearFlatPixelCache() {
        flatPixels.clear();
        flatPixelMeta.clear();
    }

    /** Clear flat tile bookkeeping when the render source changes. Call on the render thread. */
    void clearFlatTileState() {
        clearFlatPixelCache();
        synchronized (engine.lock) {
            pendingTiles.clear();
            emptyTiles.clear();
            tileRetryAt.clear();
            tileFaults.clear();
            readyTiles.clear();
        }
    }

    void clearOnReset() {
        pendingTiles.clear();
        emptyTiles.clear();
        tileStamps.clear();
        evictedDimStamps.clear();
        bumpColorStamp();
    }

    void clearPendingAndRetry() {
        pendingTiles.clear();
        tileRetryAt.clear();
    }

    void invalidateEmptyAndColors() {
        emptyTiles.clear();
        bumpColorStamp();
    }

    void bumpColorStamp() {
        engine.colorStamp = ++contentStamp;
    }

    void recordColorInvalidation() {
        bumpColorStamp();
        colorInvalidations++;
    }

    void invalidateColors() {
        synchronized (engine.lock) {
            engine.revision++;
            recordColorInvalidation();
        }
    }

    void clearTileFaults() {
        tileFaults.clear();
    }

    void clearTileRetryAt() {
        tileRetryAt.clear();
    }

    void clearReadyTiles() {
        readyTiles.clear();
    }

    /** Marks every LOD tile showing this region stale; east and south neighbours shade against it. */
    void touchTiles(Key k) {
        regionTouches++;
        long stamp = ++contentStamp;
        for (int[] d : new int[][]{{0, 0}, {1, 0}, {0, 1}}) {
            for (int lod = 0; lod <= MAX_LOD; lod++) {
                tileStamps.put(new TileArea(k.dimension(), k.layer(), lod,
                        Math.floorDiv(k.rx() + d[0], 1 << lod), Math.floorDiv(k.rz() + d[1], 1 << lod)), stamp);
            }
        }
    }

    long tileStamp(TileKey key) {
        long floor = evictedDimStamps.getOrDefault(new DimLayer(key.dimension(), key.layer()), 0L);
        return Math.max(engine.colorStamp, tileStamps.getOrDefault(new TileArea(key.dimension(), key.layer(), key.lod(), key.x(), key.z()), floor));
    }

    long lod0Stamp(String dimension, int layer, int x, int z) {
        long floor = evictedDimStamps.getOrDefault(new DimLayer(dimension, layer), 0L);
        return tileStamps.getOrDefault(new TileArea(dimension, layer, 0, x, z), floor);
    }

    List<MapTile> tiles(String dimension, double minX, double minZ, double maxX, double maxZ,
                        double pixelsPerBlock, int layer, ViewRequest request) {
        Objects.requireNonNull(dimension);
        Objects.requireNonNull(request);
        if (engine.closed || engine.instance.isEmpty() || pixelsPerBlock <= 0 || !Double.isFinite(pixelsPerBlock)
                || !Double.isFinite(minX) || !Double.isFinite(minZ) || !Double.isFinite(maxX) || !Double.isFinite(maxZ)) {
            return List.of();
        }
        syncFlatRenderEpoch();
        uploadReady();
        if (minX < Integer.MIN_VALUE || maxX > Integer.MAX_VALUE || minZ < Integer.MIN_VALUE || maxZ > Integer.MAX_VALUE) {
            return List.of();
        }
        int lod = Math.max(0, Math.min(6, (int) Math.floor(Math.log(1 / pixelsPerBlock) / Math.log(2))));
        int size = TILE << lod;
        int x0 = (int) Math.floor(minX / size), x1 = (int) Math.floor(Math.nextDown(maxX) / size);
        int z0 = (int) Math.floor(minZ / size), z1 = (int) Math.floor(Math.nextDown(maxZ) / size);
        long nx = (long) x1 - x0 + 1L, nz = (long) z1 - z0 + 1L;
        if (nx <= 0 || nz <= 0 || nx > 1024 || nz > 1024 || nx * nz > 1024) return List.of();
        List<MapTile> result = new ArrayList<>(), fallback = new ArrayList<>();
        Set<TileKey> missingCoverage = new HashSet<>();
        List<TileRequest> wanted = new ArrayList<>();
        ViewRequest slotRequest = request.cacheKey(lod);
        int countX = x1 - x0 + 1, countZ = z1 - z0 + 1, total = countX * countZ;
        TileKey[] keys = new TileKey[total];
        TextureEntry[] entries = new TextureEntry[total];
        long[] revs = new long[total];
        boolean[] empties = new boolean[total];
        int ki = 0;
        for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++, ki++) {
            TileKey key = new TileKey(dimension, layer, lod, x, z, slotRequest);
            keys[ki] = key;
            entries[ki] = textures.get(key);
        }
        synchronized (engine.lock) {
            for (int i = 0; i < total; i++) {
                long rev = tileStamp(keys[i]);
                revs[i] = rev;
                empties[i] = Objects.equals(emptyTiles.get(keys[i]), rev);
            }
        }
        for (int i = 0; i < total; i++) {
            if (empties[i]) continue;
            TileKey key = keys[i];
            TextureEntry entry = entries[i];
            long rev = revs[i];
            if (entry != null) result.add(mapTile(key, entry));
            else missingCoverage.add(key);
            boolean lightingMismatch = entry != null && entry.lightingLevel != request.lightingLevel();
            boolean stale = entry == null || lightingMismatch || entry.needsRefresh
                    || (entry.revision < rev || entry.draftColors && engine.renderColorsReady(request))
                    && flatRefreshDue(key, entry.builtAt);
            if (stale) wanted.add(new TileRequest(key, rev, missing(entry)));
        }
        if (!missingCoverage.isEmpty()) addFallbacks(missingCoverage, fallback);
        // Missing tiles before stale ones, each nearest the player first (the view centre when the player is off-screen).
        double fx = engine.focusX, fz = engine.focusZ;
        if (!Double.isFinite(fx) || fx < minX || fx > maxX || fz < minZ || fz > maxZ) {
            fx = (minX + maxX) / 2;
            fz = (minZ + maxZ) / 2;
        }
        double cx = fx, cz = fz;
        wanted.sort(Comparator.comparing((TileRequest t) -> !t.missing)
                .thenComparingDouble(t -> Math.hypot((t.key.x() + .5) * size - cx, (t.key.z() + .5) * size - cz)));
        for (TileRequest t : wanted) requestTile(t.key, request, t.revision);
        lastTileQuery = new TileQuery(lod, (x1 - x0 + 1) * (z1 - z0 + 1), result.size(), fallback.size());
        lastQueryHadWanted = !wanted.isEmpty();
        fallback.addAll(result);
        return List.copyOf(fallback);
    }

    private void addFallbacks(Set<TileKey> missingCoverage, List<MapTile> fallback) {
        if (textures.isEmpty()) return;
        int lod = missingCoverage.iterator().next().lod();
        Set<TileKey> subdivide = new HashSet<>();
        for (TileKey key : textures.keySet()) markFallbackAncestors(key, lod, missingCoverage, subdivide);
        Map<TileKey, TileKey> sources = new HashMap<>(missingCoverage.size() * 2);
        Set<TileKey> candidateEmpty = new HashSet<>();
        for (TileKey key : missingCoverage) {
            for (int level = lod + 1; level <= 6; level++) candidateEmpty.add(ancestor(key, level));
            if (subdivide.contains(key)) collectCandidateEmpty(key, subdivide, candidateEmpty);
        }
        Set<TileKey> empty = new HashSet<>();
        synchronized (engine.lock) {
            for (TileKey cand : candidateEmpty) {
                Long rev = emptyTiles.get(cand);
                if (rev != null && rev == tileStamp(cand)) empty.add(cand);
            }
        }
        for (TileKey key : missingCoverage) {
            TileKey source = null;
            for (int level = lod + 1; level <= 6; level++) {
                TileKey parent = ancestor(key, level);
                if (empty.contains(parent)) break;
                if (textures.containsKey(parent)) { source = parent; break; }
            }
            sources.put(key, source);
        }
        for (TileKey key : missingCoverage) {
            collectFallback(key, sources.get(key), subdivide, empty, fallback);
        }
    }

    private void collectCandidateEmpty(TileKey area, Set<TileKey> subdivide, Set<TileKey> out) {
        if (!subdivide.contains(area)) {
            out.add(area);
            return;
        }
        int level = area.lod() - 1;
        for (int dz = 0; dz < 2; dz++) for (int dx = 0; dx < 2; dx++) {
            TileKey child = new TileKey(area.dimension(), area.layer(), level, area.x() * 2 + dx, area.z() * 2 + dz, area.request());
            out.add(child);
            if (subdivide.contains(child)) collectCandidateEmpty(child, subdivide, out);
        }
    }

    private static void markFallbackAncestors(TileKey key, int lod, Set<TileKey> missing, Set<TileKey> subdivide) {
        if (key.lod() >= lod || !missing.contains(ancestor(key, lod))) return;
        for (int level = key.lod() + 1; level <= lod; level++) subdivide.add(ancestor(key, level));
    }

    private void collectFallback(TileKey area, TileKey source, Set<TileKey> subdivide, Set<TileKey> empty, List<MapTile> result) {
        if (empty.contains(area)) return;
        if (textures.containsKey(area)) source = area;
        if (subdivide.contains(area)) {
            int level = area.lod() - 1;
            for (int dz = 0; dz < 2; dz++) for (int dx = 0; dx < 2; dx++) {
                collectFallback(new TileKey(area.dimension(), area.layer(), level, area.x() * 2 + dx, area.z() * 2 + dz, area.request()),
                        source, subdivide, empty, result);
            }
        } else if (source != null) {
            TextureEntry entry = textures.get(source);
            int size = TILE << area.lod(), sourceSize = TILE << source.lod();
            result.add(new MapTile(entry.id, area.x() * size, area.z() * size, size, entry.uploadedContentRevision, entry.change,
                    source.x() * sourceSize, source.z() * sourceSize, sourceSize));
        }
    }

    private static TileKey ancestor(TileKey key, int lod) {
        int factor = 1 << (lod - key.lod());
        return new TileKey(key.dimension(), key.layer(), lod, Math.floorDiv(key.x(), factor), Math.floorDiv(key.z(), factor), key.request());
    }

    private static MapTile mapTile(TileKey key, TextureEntry entry) {
        int size = TILE << key.lod();
        return new MapTile(entry.id, key.x() * size, key.z() * size, size, entry.uploadedContentRevision, entry.change);
    }

    TileStats tileStats() {
        long touches, invalidations;
        synchronized (engine.lock) { touches = regionTouches; invalidations = colorInvalidations; }
        return new TileStats(tilesRequested.get(), tilesBuilt.get(), texturesCreated, texturesUpdated, texturesReleased,
                textures.size(), textures.values().stream().mapToInt(e -> e.pins).sum(), touches, invalidations, lastTileQuery);
    }

    private record TileRequest(TileKey key, long revision, boolean missing) { }
    private static boolean missing(TextureEntry entry) { return entry == null; }

    private boolean flatRefreshDue(TileKey key, long builtAt) {
        int size = TILE << key.lod(), x = key.x() * size, z = key.z() * size;
        return System.nanoTime() - builtAt >= Math.max(500_000_000L << key.lod(), engine.renderRefreshNanos(key.dimension(), x, z, x + size - 1, z + size - 1));
    }

    TileSource flatTileSource(TileKey key) {
        int size = TILE << key.lod(), x = key.x() * size, z = key.z() * size;
        boolean neighbours = key.request().shading() || key.request().contours();
        return engine.renderTileSource("flat", key.dimension(), key.layer(), key.request().toString(), key.request(), key.lod(), key.x(), key.z(),
                neighbours && x > Integer.MIN_VALUE ? x - 1 : x, neighbours && z > Integer.MIN_VALUE ? z - 1 : z, x + size - 1, z + size - 1);
    }

    private void deferTile(TileKey key) {
        synchronized (engine.lock) {
            if (!tileRetryAt.containsKey(key) && tileRetryAt.size() >= 4096) tileRetryAt.remove(tileRetryAt.keySet().iterator().next());
            tileRetryAt.put(key, System.nanoTime() + 1_000_000_000L);
        }
    }

    private int loadShadingNeighbour(Key key, long gen) {
        if (!Files.exists(engine.path(key)) || engine.loadNow(key, gen) != null) return 1;
        // Preserve unsupported files and avoid failing an entire tile when a border neighbour does not fit in a tight CPU budget.
        synchronized (engine.lock) {
            if (!engine.active(key, gen)) return 0;
            if (engine.readOnly.contains(key)) return 1;
            AvailabilityStamp st = engine.availability.get(key);
            return st != null && st.state() == Availability.BUDGET ? 2 : 0;
        }
    }

    boolean tileBlockedByLoadFault(TileKey tile) {
        int size = TILE << tile.lod(), startX = tile.x() * size, startZ = tile.z() * size;
        int minRx = Math.floorDiv(startX, REGION), maxRx = Math.floorDiv(startX + size - 1, REGION);
        int minRz = Math.floorDiv(startZ, REGION), maxRz = Math.floorDiv(startZ + size - 1, REGION);
        for (Key k : engine.loadFaults.keySet()) {
            boolean neighbours = tile.request().shading() || tile.request().contours();
            boolean insideX = k.rx() >= minRx && k.rx() <= maxRx, insideZ = k.rz() >= minRz && k.rz() <= maxRz;
            if (k.instance().equals(engine.instance) && k.dimension().equals(tile.dimension()) && k.layer() == tile.layer() && k.height() == engine.layerHeight
                    && ((insideX && insideZ) || (neighbours && ((insideX && k.rz() == minRz - 1) || (insideZ && k.rx() == minRx - 1))))) {
                return true;
            }
        }
        return false;
    }

    void queueRenderTileWrite(TileKey key, long buildRevision, TileSource source, int[] pixels, boolean current) {
        engine.renderTileCache.queueWrite(key, buildRevision, source, pixels, null, current);
    }

    private void queueRenderTileWrite(TileKey key, long buildRevision, TileSource source, int[] pixels, byte[] lightMap, boolean current) {
        engine.renderTileCache.queueWrite(key, buildRevision, source, pixels, lightMap, current);
    }

    void cacheFlatTile(TileKey key, long revision, long epoch, long colorStampValue, int lightingLevel,
                       int[] pixels, boolean any, boolean draftColors, long[] subStamps) {
        cacheFlatTile(key, revision, epoch, colorStampValue, lightingLevel, pixels, any, draftColors, subStamps, null);
    }

    private void cacheFlatTile(TileKey key, long revision, long epoch, long colorStampValue, int lightingLevel,
                               int[] pixels, boolean any, boolean draftColors, long[] subStamps, byte[] lightMap) {
        flatPixelMeta.put(key, new FlatTileMeta(revision, epoch, colorStampValue, lightingLevel, any, draftColors, subStamps, lightMap));
        if (any && pixels.length == TILE * TILE) {
            flatPixels.put(key, pixels);
            flatPixels.trimTo((int) Math.max(16, Math.min(256, engine.cpuBudget / (4L * TILE * TILE * 4L))));
        } else {
            flatPixels.remove(key);
        }
    }

    private static long[] computeSubStamps(RegionData region, RegionData north, RegionData west, boolean needsNeighbours) {
        long[] stamps = new long[64];
        for (int sz = 0; sz < 8; sz++) {
            for (int sx = 0; sx < 8; sx++) {
                long h = 0xcbf29ce484222325L;
                for (int dz = 0; dz < 4; dz++) {
                    int cz = sz * 4 + dz;
                    int row = cz * 32;
                    for (int dx = 0; dx < 4; dx++) {
                        int cx = sx * 4 + dx;
                        h = (h ^ region.chunkRevisions[row + cx]) * 0x100000001b3L;
                    }
                }
                if (needsNeighbours) {
                    int northCz = sz * 4 - 1;
                    for (int dx = 0; dx < 4; dx++) {
                        int cx = sx * 4 + dx;
                        long nr = northCz >= 0 ? region.chunkRevisions[northCz * 32 + cx]
                                : north != null ? north.chunkRevisions[31 * 32 + cx] : 0L;
                        h = (h ^ nr) * 0x100000001b3L;
                    }
                    int westCx = sx * 4 - 1;
                    for (int dz = 0; dz < 4; dz++) {
                        int cz = sz * 4 + dz;
                        long wr = westCx >= 0 ? region.chunkRevisions[cz * 32 + westCx]
                                : west != null ? west.chunkRevisions[cz * 32 + 31] : 0L;
                        h = (h ^ wr) * 0x100000001b3L;
                    }
                }
                stamps[sz * 8 + sx] = h;
            }
        }
        return stamps;
    }

    private record BuiltFlatTile(int[] pixels, byte[] lightMap, boolean any, boolean degraded, boolean draft, boolean partial, long[] subStamps) { }

    private static boolean usesRelightableCache(ViewRequest request) {
        return request != null && "color".equals(request.mode()) && request.lightingLevel() >= 0;
    }

    private boolean colorChunkBatch(ChunkBatchSnapshot batch, Key k, int startX, int startZ,
                                    ViewRequest renderRequest, boolean relightable, boolean surface,
                                    int[] pixels, byte[] lightMap) {
        int[] range = engine.dimensionHeightRange(k.dimension());
        int minY = range[0], maxY = range[1];
        boolean openSky = engine.isOpenSkyDimension(k.dimension());
        boolean[] any = new boolean[1];
        for (RegionColumns.ChunkSnapshot chunk : batch.body) {
            if (chunk == null) continue;
            chunk.forEach(c -> {
                int px = c.x() - startX, pz = c.z() - startZ;
                if (px < 0 || pz < 0 || px >= TILE || pz >= TILE) return;
                int off = pz * TILE + px;
                if (relightable) {
                    pixels[off] = engine.blockColors.colorUnlit(c, k.layer(), k.height(), renderRequest, batch.neighbors, minY, maxY);
                    lightMap[off] = MapColumn.packLightByte(TerrainEngine.effectiveSurfaceLight(c.light(), k.layer(), openSky), surface);
                } else {
                    MapColumn litCol = TerrainEngine.withEffectiveLight(c, k.layer(), openSky);
                    pixels[off] = engine.blockColors.color(litCol, k.layer(), k.height(), renderRequest, batch.neighbors, minY, maxY);
                }
                any[0] = true;
            });
        }
        return any[0];
    }

    private BuiltFlatTile finalizeBuiltFlatTile(TileKey key, long buildRevision, long currentColorStamp,
                                                ViewRequest renderRequest, boolean relightable, boolean persistDisk,
                                                int[] pixels, byte[] lightMap, boolean any,
                                                boolean degraded, boolean draft, long[] subStamps) {
        int[] finalPixels = any && pixels != null ? pixels : EMPTY_PIXELS;
        byte[] finalLightMap = any && relightable ? lightMap : null;
        int metaLighting = relightable ? LIGHTING_RELIGHTABLE : renderRequest.lightingLevel();
        TileSource source = flatTileSource(key);
        cacheFlatTile(key, buildRevision, source.epoch(), currentColorStamp, metaLighting, finalPixels, any, draft, any ? subStamps : null, finalLightMap);
        if (persistDisk) {
            boolean current;
            synchronized (engine.lock) { current = buildRevision == tileStamp(key); }
            boolean canWrite = (relightable || TerrainEngine.isDiskCanonicalLighting(key.dimension(), renderRequest.lightingLevel()))
                    && current && !degraded && (!any || !draft);
            queueRenderTileWrite(key, buildRevision, source, finalPixels, finalLightMap, canWrite);
        }
        return new BuiltFlatTile(finalPixels, finalLightMap, any, degraded, draft, false, any ? subStamps : null);
    }

    private static boolean isFlatMetaReusable(FlatTileMeta meta, long epoch, long rev, long currentColorStamp,
                                              ViewRequest renderRequest, boolean draftColors, boolean relightable) {
        if (meta == null || meta.epoch != epoch || meta.revision != rev || meta.colorStamp != currentColorStamp) {
            return false;
        }
        if (meta.draftColors && !draftColors) return false;
        if (relightable) {
            return !meta.any || meta.lightMap != null;
        }
        return meta.lightingLevel == renderRequest.lightingLevel();
    }

    private BuiltFlatTile buildFlatTileData(TileKey key, ViewRequest renderRequest, String inst, int height,
                                            long gen, long epoch, long currentColorStamp, boolean draftColors,
                                            boolean relightable, boolean persistDisk, int[] coldBudget) {
        if (gen != engine.generation.get() || epoch != engine.terrainEpoch()) return null;
        synchronized (engine.lock) {
            if (tileBlockedByLoadFault(key)) return null;
        }
        if (key.lod() == 0) {
            return buildLod0FlatTile(key, renderRequest, inst, height, gen, epoch, currentColorStamp,
                    draftColors, relightable, persistDisk, coldBudget);
        }
        return buildPyramidFlatTile(key, renderRequest, inst, height, gen, epoch, currentColorStamp, draftColors, relightable, persistDisk, coldBudget);
    }

    private BuiltFlatTile buildLod0FlatTile(TileKey key, ViewRequest renderRequest, String inst, int height,
                                            long gen, long epoch, long currentColorStamp, boolean draftColors,
                                            boolean relightable, boolean persistDisk, int[] coldBudget) {
        long pendingBefore = engine.blockColors.pendingHitCount();
        long buildRevision;
        synchronized (engine.lock) { buildRevision = tileStamp(key); }
        TileSource source = flatTileSource(key);
        int startX = key.x() * TILE, startZ = key.z() * TILE;
        int rx = key.x(), rz = key.z();
        boolean needsNeighbours = renderRequest.shading() || renderRequest.contours();
        Key k = new Key(inst, key.dimension(), key.layer(), height, rx, rz);
        Key northKey = needsNeighbours ? new Key(inst, key.dimension(), key.layer(), height, rx, rz - 1) : null;
        Key westKey = needsNeighbours ? new Key(inst, key.dimension(), key.layer(), height, rx - 1, rz) : null;
        int[] pixels = null;
        byte[] lightMap = null;
        boolean any = false;
        boolean neighbourDegraded = false;
        long[] subStamps = null;
        RegionData r;
        engine.setTilePins(k, northKey, westKey);
        try {
            synchronized (engine.lock) { r = engine.regions.get(k); }
            if (r == null && Files.exists(engine.path(k))) {
                r = engine.loadNow(k, gen);
                if (r == null) { deferTile(key); return null; }
            }
            if (r != null) {
                if (coldBudget != null) coldBudget[0]--;
                final RegionData region = r;
                if (needsNeighbours) {
                    int northStatus = loadShadingNeighbour(northKey, gen);
                    int westStatus = northStatus == 0 ? 0 : loadShadingNeighbour(westKey, gen);
                    if (northStatus == 0 || westStatus == 0) { deferTile(key); return null; }
                    if (northStatus == 2 || westStatus == 2) neighbourDegraded = true;
                }
                long[] currentSubStamps;
                synchronized (engine.lock) {
                    RegionData north = needsNeighbours ? engine.regions.get(northKey) : null;
                    RegionData west = needsNeighbours ? engine.regions.get(westKey) : null;
                    currentSubStamps = computeSubStamps(region, north, west, needsNeighbours);
                }
                subStamps = currentSubStamps;
                FlatTileMeta prevMeta = flatPixelMeta.get(key);
                int[] prevPixels = prevMeta != null ? flatPixels.get(key) : null;
                boolean prevLightOk = !relightable || (prevMeta != null && prevMeta.lightMap != null);
                boolean prevLightingMatch = relightable || (prevMeta != null && prevMeta.lightingLevel == renderRequest.lightingLevel());
                if (prevMeta != null && prevMeta.epoch == source.epoch() && prevMeta.colorStamp == currentColorStamp
                        && prevLightingMatch && prevLightOk
                        && prevMeta.draftColors == draftColors && prevMeta.subStamps != null
                        && prevPixels != null && prevPixels.length == TILE * TILE) {
                    boolean anySubChanged = false;
                    for (int i = 0; i < 64; i++) {
                        if (currentSubStamps[i] != prevMeta.subStamps[i]) { anySubChanged = true; break; }
                    }
                    if (!anySubChanged) {
                        subTilesSkipped.addAndGet(64);
                        pixels = prevPixels;
                        lightMap = relightable ? prevMeta.lightMap : null;
                        synchronized (engine.lock) { any = !region.columns.isEmpty(); }
                    } else {
                        pixels = Arrays.copyOf(prevPixels, TILE * TILE);
                        lightMap = relightable ? Arrays.copyOf(prevMeta.lightMap, TILE * TILE) : null;
                        boolean surface = k.layer() < 0;
                        for (int sz = 0; sz < 8; sz++) {
                            for (int sx = 0; sx < 8; sx++) {
                                int subIdx = sz * 8 + sx;
                                if (currentSubStamps[subIdx] == prevMeta.subStamps[subIdx]) {
                                    subTilesSkipped.incrementAndGet();
                                    continue;
                                }
                                if (gen != engine.generation.get() || source.epoch() != engine.terrainEpoch()) return null;
                                subTilesRecolored.incrementAndGet();
                                int baseX = sx * 64, baseZ = sz * 64;
                                for (int z = baseZ; z < baseZ + 64; z++) {
                                    Arrays.fill(pixels, z * TILE + baseX, z * TILE + baseX + 64, 0);
                                    if (lightMap != null) Arrays.fill(lightMap, z * TILE + baseX, z * TILE + baseX + 64, (byte) 0);
                                }
                                ChunkBatchSnapshot batch;
                                synchronized (engine.lock) {
                                    RegionData north = needsNeighbours ? engine.regions.get(northKey) : null;
                                    RegionData west = needsNeighbours ? engine.regions.get(westKey) : null;
                                    batch = ChunkBatchSnapshot.capture(k, region, north, west,
                                            sx * 4, sx * 4 + 3, sz * 4, sz * 4 + 3, needsNeighbours);
                                }
                                if (batch == null) continue;
                                colorChunkBatch(batch, k, startX, startZ, renderRequest, relightable, surface, pixels, lightMap);
                            }
                        }
                        synchronized (engine.lock) { any = !region.columns.isEmpty(); }
                    }
                } else {
                    pixels = new int[TILE * TILE];
                    lightMap = relightable ? new byte[TILE * TILE] : null;
                    subTilesRecolored.addAndGet(64);
                    boolean surface = k.layer() < 0;
                    for (int chunkStart = 0; chunkStart < 1024; chunkStart += 16) {
                        if (gen != engine.generation.get() || source.epoch() != engine.terrainEpoch()) return null;
                        int cz = chunkStart / 32, cx0 = chunkStart % 32, cx1 = cx0 + 15;
                        ChunkBatchSnapshot batch;
                        synchronized (engine.lock) {
                            RegionData north = needsNeighbours ? engine.regions.get(northKey) : null;
                            RegionData west = needsNeighbours ? engine.regions.get(westKey) : null;
                            batch = ChunkBatchSnapshot.capture(k, region, north, west, cx0, cx1, cz, cz, needsNeighbours);
                        }
                        if (batch != null && colorChunkBatch(batch, k, startX, startZ, renderRequest, relightable, surface, pixels, lightMap)) {
                            any = true;
                        }
                    }
                }
            }
        } finally {
            engine.clearTilePinsAndEvict();
        }
        // Only a missing surface region needs a preview. Release its build pins first.
        if (r == null && key.layer() < 0 && engine.recording && gen == engine.generation.get()) {
            engine.backfill.requestRegionPreview(inst, key.dimension(), rx, rz, gen);
        }
        boolean effectiveDraft = draftColors || engine.blockColors.pendingHitCount() != pendingBefore;
        return finalizeBuiltFlatTile(key, buildRevision, currentColorStamp, renderRequest, relightable, persistDisk,
                pixels, lightMap, any, neighbourDegraded, effectiveDraft, subStamps);
    }

    BuiltFlatTile buildPyramidFlatTile(TileKey key, ViewRequest renderRequest, String inst, int height,
                                       long gen, long epoch, long currentColorStamp, boolean draftColors,
                                       boolean relightable, boolean persistDisk, int[] coldBudget) {
        if (key.lod() <= 0 || key.lod() > MAX_LOD) return null;
        long buildRevision;
        synchronized (engine.lock) {
            if (gen != engine.generation.get() || epoch != engine.terrainEpoch()) return null;
            buildRevision = tileStamp(key);
        }
        int[] pixels = null;
        byte[] lightMap = null;
        boolean any = false;
        boolean anyDegraded = false;
        boolean anyDraft = draftColors;
        boolean anyPartial = false;
        boolean opaque = renderRequest.opaqueCoverage();
        ViewRequest childSlotRequest = renderRequest.cacheKey(key.lod() - 1);
        for (int cz = 0; cz < 2; cz++) {
            for (int cx = 0; cx < 2; cx++) {
                if (gen != engine.generation.get() || epoch != engine.terrainEpoch()) return null;
                TileKey childKey = new TileKey(key.dimension(), key.layer(), key.lod() - 1, key.x() * 2 + cx, key.z() * 2 + cz, childSlotRequest);
                long childStamp;
                synchronized (engine.lock) {
                    if (gen != engine.generation.get() || epoch != engine.terrainEpoch()) return null;
                    childStamp = tileStamp(childKey);
                }
                int[] childPixels = null;
                byte[] childLights = null;
                boolean childAny = false;

                // 1. Check RAM flatPixels cache.
                FlatTileMeta meta = flatPixelMeta.get(childKey);
                if (isFlatMetaReusable(meta, epoch, childStamp, currentColorStamp, renderRequest, draftColors, relightable)) {
                    if (!meta.any) {
                        childPixels = EMPTY_PIXELS;
                    } else {
                        int[] px = flatPixels.get(childKey);
                        if (px != null && px.length == TILE * TILE) {
                            childPixels = px;
                            childLights = relightable ? meta.lightMap : null;
                            childAny = true;
                        }
                    }
                }

                // 2. Check disk .tile v5 cache.
                if (childPixels == null) {
                    TileSource childSource = flatTileSource(childKey);
                    var raw = engine.renderTileCache.readRenderTileRaw(childSource, false);
                    if (raw != null && raw.current()) {
                        if (raw.pixels().length == 0) {
                            childPixels = EMPTY_PIXELS;
                            cacheFlatTile(childKey, childStamp, epoch, currentColorStamp,
                                    relightable ? LIGHTING_RELIGHTABLE : renderRequest.lightingLevel(), EMPTY_PIXELS, false, false, null, null);
                        } else if (relightable && raw.lightMap() != null) {
                            childPixels = raw.pixels();
                            childLights = raw.lightMap();
                            childAny = true;
                        } else if (!relightable && TerrainEngine.isDiskCanonicalLighting(key.dimension(), renderRequest.lightingLevel())) {
                            childPixels = raw.lightMap() != null
                                    ? BlockColors.relightPixels(raw.pixels(), raw.lightMap(), childKey.layer() < 0,
                                            TerrainEngine.canonicalLightingLevel(key.dimension(), 15))
                                    : raw.pixels();
                            childAny = true;
                        }
                    }
                }

                // 3. Fast empty check via DirIndex + in-memory regions.
                if (childPixels == null) {
                    int childSize = TILE << childKey.lod();
                    int cMinX = childKey.x() * childSize, cMinZ = childKey.z() * childSize;
                    if (!engine.renderTileCache.hasAnyRegionInFootprint(inst, childKey.dimension(), childKey.layer(), height,
                            cMinX, cMinZ, cMinX + childSize - 1, cMinZ + childSize - 1)) {
                        childPixels = EMPTY_PIXELS;
                    }
                }

                // 4. Recursively build the missing child one quadrant at a time, yielding cooperatively when cold budget is spent.
                if (childPixels == null) {
                    if (key.lod() >= 2 && coldBudget != null && coldBudget[0] <= 0) {
                        anyPartial = true;
                        continue;
                    }
                    BuiltFlatTile built = buildFlatTileData(childKey, renderRequest, inst, height,
                            gen, epoch, currentColorStamp, draftColors, relightable, true, coldBudget);
                    if (built == null) return null;
                    if (built.degraded()) anyDegraded = true;
                    if (built.draft()) anyDraft = true;
                    if (built.partial()) anyPartial = true;
                    childPixels = built.pixels();
                    childLights = built.lightMap();
                    childAny = built.any();
                }

                if (!childAny || childPixels.length != TILE * TILE) continue;
                if (pixels == null) {
                    pixels = new int[TILE * TILE];
                    if (relightable) lightMap = new byte[TILE * TILE];
                }
                if (BlockColors.downsampleQuadrant(childPixels, relightable ? childLights : null,
                        pixels, relightable ? lightMap : null, TILE, cx * 256, cz * 256, opaque)) {
                    any = true;
                }
            }
        }
        if (anyPartial) {
            if (!any || pixels == null) {
                return new BuiltFlatTile(EMPTY_PIXELS, null, false, anyDegraded, anyDraft, true, null);
            }
            return new BuiltFlatTile(pixels, relightable ? lightMap : null, true, anyDegraded, anyDraft, true, null);
        }
        return finalizeBuiltFlatTile(key, buildRevision, currentColorStamp, renderRequest, relightable, persistDisk,
                pixels, lightMap, any, anyDegraded, anyDraft, null);
    }

    private static final class ChunkBatchSnapshot {
        final int baseX, baseZ, width, height;
        final RegionColumns.ChunkSnapshot[] body;
        final RegionColumns.ChunkSnapshot[] northStrip;
        final RegionColumns.ChunkSnapshot[] westStrip;
        final BlockColors.Neighbors neighbors;

        private ChunkBatchSnapshot(int baseX, int baseZ, int width, int height,
                                   RegionColumns.ChunkSnapshot[] body,
                                   RegionColumns.ChunkSnapshot[] northStrip,
                                   RegionColumns.ChunkSnapshot[] westStrip) {
            this.baseX = baseX;
            this.baseZ = baseZ;
            this.width = width;
            this.height = height;
            this.body = body;
            this.northStrip = northStrip;
            this.westStrip = westStrip;
            this.neighbors = this::at;
        }

        static ChunkBatchSnapshot capture(Key k, RegionData region, RegionData north, RegionData west,
                                          int cx0, int cx1, int cz0, int cz1, boolean needsNeighbours) {
            int w = cx1 - cx0 + 1, h = cz1 - cz0 + 1;
            RegionColumns.ChunkSnapshot[] body = new RegionColumns.ChunkSnapshot[w * h];
            boolean anyBody = false;
            for (int dz = 0; dz < h; dz++) {
                int row = (cz0 + dz) * 32;
                for (int dx = 0; dx < w; dx++) {
                    RegionColumns.ChunkSnapshot chunk = region.columns.copyChunkSnapshot(row + cx0 + dx);
                    if (chunk != null) { body[dz * w + dx] = chunk; anyBody = true; }
                }
            }
            if (!anyBody) return null;
            RegionColumns.ChunkSnapshot[] northStrip = null;
            RegionColumns.ChunkSnapshot[] westStrip = null;
            if (needsNeighbours) {
                northStrip = new RegionColumns.ChunkSnapshot[w];
                for (int dx = 0; dx < w; dx++) {
                    int cx = cx0 + dx;
                    northStrip[dx] = cz0 > 0 ? region.columns.copyChunkSnapshot((cz0 - 1) * 32 + cx)
                            : north != null ? north.columns.copyChunkSnapshot(31 * 32 + cx) : null;
                }
                westStrip = new RegionColumns.ChunkSnapshot[h];
                for (int dz = 0; dz < h; dz++) {
                    int cz = cz0 + dz;
                    westStrip[dz] = cx0 > 0 ? region.columns.copyChunkSnapshot(cz * 32 + cx0 - 1)
                            : west != null ? west.columns.copyChunkSnapshot(cz * 32 + 31) : null;
                }
            }
            return new ChunkBatchSnapshot(k.rx() * REGION + cx0 * 16, k.rz() * REGION + cz0 * 16, w, h, body, northStrip, westStrip);
        }

        MapColumn at(int x, int z) {
            int lx = x - baseX, lz = z - baseZ;
            if (lx >= 0 && lz >= 0) {
                int cx = lx >> 4, cz = lz >> 4;
                if (cx < width && cz < height) {
                    RegionColumns.ChunkSnapshot chunk = body[cz * width + cx];
                    return chunk == null ? null : chunk.columnAt((lz & 15) * 16 + (lx & 15));
                }
                return null;
            }
            if (lz == -1 && lx >= 0 && northStrip != null) {
                int cx = lx >> 4;
                if (cx < width) {
                    RegionColumns.ChunkSnapshot chunk = northStrip[cx];
                    return chunk == null ? null : chunk.columnAt(15 * 16 + (lx & 15));
                }
            } else if (lx == -1 && lz >= 0 && westStrip != null) {
                int cz = lz >> 4;
                if (cz < height) {
                    RegionColumns.ChunkSnapshot chunk = westStrip[cz];
                    return chunk == null ? null : chunk.columnAt((lz & 15) * 16 + 15);
                }
            }
            return null;
        }
    }

    void requestTile(TileKey key, long rev) {
        TileKey slotKey = key.request() == null ? key : new TileKey(key.dimension(), key.layer(), key.lod(), key.x(), key.z(), key.request().cacheKey(key.lod()));
        requestTile(slotKey, key.request(), rev);
    }

    void requestTile(TileKey key, ViewRequest renderRequest, long rev) {
        boolean readDisk, coldRead, canonicalLighting, relightable;
        long epoch;
        synchronized (engine.lock) {
            engine.refreshLoadFaults();
            TileFault fault = tileFaults.get(key);
            if (fault != null && fault.generation() == engine.generation.get() && fault.revision() == rev) return;
            tileFaults.remove(key);
            if (renderRequest != null) {
                for (TilePixels result : readyTiles) {
                    if (result.key.equals(key) && result.lightingLevel == renderRequest.lightingLevel()) return;
                }
            }
            if (TerrainEngine.coolingDown(tileRetryAt, key, System.nanoTime()) || pendingTiles.size() + readyTiles.size() >= 8 || !pendingTiles.add(key)) return;
            tileRetryAt.remove(key);
            canonicalLighting = renderRequest != null && TerrainEngine.isDiskCanonicalLighting(key.dimension(), renderRequest.lightingLevel());
            relightable = usesRelightableCache(renderRequest);
            TextureEntry resident = textures.get(key);
            coldRead = resident == null && !emptyTiles.containsKey(key);
            boolean lightingRestore = relightable && resident != null && resident.lightingLevel != renderRequest.lightingLevel();
            readDisk = coldRead || lightingRestore;
            epoch = engine.terrainEpoch();
        }
        long gen = engine.generation.get();
        String inst = engine.instance;
        int height = engine.layerHeight;
        tilesRequested.incrementAndGet();
        engine.worker.execute(() -> {
            try {
                TileSource source = flatTileSource(key);
                if (source.epoch() != epoch) return;
                if (gen != engine.generation.get() || source.epoch() != engine.terrainEpoch()) return;
                long buildRevision, currentColorStamp;
                synchronized (engine.lock) { buildRevision = tileStamp(key); currentColorStamp = engine.colorStamp; }
                boolean draftColors = !engine.renderColorsReady(renderRequest);

                // Fast RAM relight path: 0 region loads, 0 disk I/O for day/dusk/night changes.
                if (relightable) {
                    FlatTileMeta meta = flatPixelMeta.get(key);
                    if (isFlatMetaReusable(meta, source.epoch(), buildRevision, currentColorStamp, renderRequest, draftColors, true)) {
                        int[] basePx = meta.any ? flatPixels.get(key) : EMPTY_PIXELS;
                        if (basePx != null && (!meta.any || basePx.length == TILE * TILE)) {
                            int[] relit = meta.any
                                    ? BlockColors.relightPixels(basePx, meta.lightMap, key.layer() < 0, renderRequest.lightingLevel())
                                    : EMPTY_PIXELS;
                            DynamicMapTexture.PreparedTile prepared = coldRead && meta.any ? prepareTileSafe(relit) : null;
                            synchronized (engine.lock) {
                                if (gen == engine.generation.get() && source.epoch() == engine.terrainEpoch()) {
                                    readyTiles.add(new TilePixels(key, relit, buildRevision, gen, meta.any, false, source, meta.draftColors, renderRequest.lightingLevel(), prepared));
                                    tilesBuilt.incrementAndGet();
                                }
                            }
                            return;
                        }
                    }
                }

                // Fast disk .tile v5 path: serves day, dusk, AND night directly with zero .ywm reloads.
                if (readDisk) {
                    var raw = engine.renderTileCache.readRenderTileRaw(source, false);
                    if (raw != null && raw.current()) {
                        boolean anyCached = raw.pixels().length != 0;
                        if (relightable && (!anyCached || raw.lightMap() != null)) {
                            cacheFlatTile(key, buildRevision, source.epoch(), currentColorStamp, LIGHTING_RELIGHTABLE, raw.pixels(), anyCached, false, null, raw.lightMap());
                            int[] relit = anyCached
                                    ? BlockColors.relightPixels(raw.pixels(), raw.lightMap(), key.layer() < 0, renderRequest.lightingLevel())
                                    : EMPTY_PIXELS;
                            DynamicMapTexture.PreparedTile prepared = coldRead && anyCached ? prepareTileSafe(relit) : null;
                            synchronized (engine.lock) {
                                if (gen == engine.generation.get() && source.epoch() == engine.terrainEpoch()) {
                                    readyTiles.add(new TilePixels(key, relit, buildRevision, gen, anyCached, false, source, false, renderRequest.lightingLevel(), prepared));
                                }
                            }
                            return;
                        }
                        int[] display = anyCached && raw.lightMap() != null
                                ? BlockColors.relightPixels(raw.pixels(), raw.lightMap(), key.layer() < 0, TerrainEngine.canonicalLightingLevel(key.dimension(), renderRequest.lightingLevel()))
                                : raw.pixels();
                        int restoredLighting = canonicalLighting ? renderRequest.lightingLevel() : TerrainEngine.canonicalLightingLevel(key.dimension(), renderRequest.lightingLevel());
                        boolean needsRefresh = !canonicalLighting;
                        if (!relightable || !anyCached) {
                            cacheFlatTile(key, buildRevision, source.epoch(), currentColorStamp, restoredLighting,
                                    raw.pixels(), anyCached, false, null, raw.lightMap());
                        }
                        DynamicMapTexture.PreparedTile prepared = coldRead && anyCached ? prepareTileSafe(display) : null;
                        synchronized (engine.lock) {
                            if (gen == engine.generation.get() && source.epoch() == engine.terrainEpoch()) {
                                readyTiles.add(new TilePixels(key, display, buildRevision, gen, anyCached, needsRefresh, source, false, restoredLighting, prepared));
                            }
                        }
                        return;
                    }
                }

                int[] coldBudget = new int[]{8};
                BuiltFlatTile built = buildFlatTileData(key, renderRequest, inst, height, gen, epoch, currentColorStamp, draftColors, relightable, true, coldBudget);
                if (built == null || (built.partial() && !built.any())) return;
                int[] outputPixels = (relightable && built.any())
                        ? BlockColors.relightPixels(built.pixels(), built.lightMap(), key.layer() < 0, renderRequest.lightingLevel())
                        : built.pixels();
                DynamicMapTexture.PreparedTile prepared = coldRead && built.any() ? prepareTileSafe(outputPixels) : null;
                synchronized (engine.lock) {
                    if (gen == engine.generation.get() && source.epoch() == engine.terrainEpoch()) {
                        readyTiles.add(new TilePixels(key, outputPixels, buildRevision, gen, built.any(), built.partial(), source, built.draft(), renderRequest.lightingLevel(), prepared));
                        tilesBuilt.incrementAndGet();
                    }
                    engine.evictRegions();
                }
            } catch (RuntimeException ex) {
                LOG.error("Terrain tile build failed for {}", key, ex);
                synchronized (engine.lock) {
                    if (gen == engine.generation.get() && epoch == engine.terrainEpoch()) {
                        tileFaults.put(key, new TileFault(gen, rev));
                        engine.message = TerrainEngine.translate("tile_build_failed", key.dimension(), key.x(), key.z(), ex.getMessage());
                    }
                }
            } finally {
                synchronized (engine.lock) {
                    if (gen == engine.generation.get() && epoch == engine.terrainEpoch()) pendingTiles.remove(key);
                }
            }
        });
    }

    private static DynamicMapTexture.PreparedTile prepareTileSafe(int[] pixels) {
        if (pixels == null || pixels.length != TILE * TILE) return null;
        try {
            return DynamicMapTexture.prepareFromPixels(TILE, TILE, pixels, true, false);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    void uploadReady() {
        if (readyTiles.isEmpty()) return;
        GpuBudget.setLimit(engine.gpuBudget);
        var budget = engine.frameBudget().flat();
        long start = System.nanoTime();
        long deadline = budget.deadline(start);
        List<TilePixels> deferred = null;
        try {
            for (int count = 0, polled = 0; count < 6 && polled < 24 && (count == 0 || System.nanoTime() < deadline); polled++) {
                // Workers only append. Leave the next unpinned tile at the head when this frame is full.
                TilePixels p = readyTiles.peek();
                if (p == null) break;
                if (p.generation != engine.generation.get() || p.source.epoch() != engine.terrainEpoch()) {
                    readyTiles.remove();
                    continue;
                }
                TextureEntry old = textures.get(p.key);
                if (old != null && old.pins > 0) {
                    if (deferred == null) deferred = new ArrayList<>(4);
                    deferred.add(readyTiles.remove());
                    continue;
                }
                if (old != null && old.lightingLevel == p.lightingLevel && p.revision < old.revision) {
                    readyTiles.remove();
                    continue;
                }
                if (p.any && !budget.tryStart(TEXTURE_BYTES, System.nanoTime(), deadline)) break;
                readyTiles.remove();
                count++;
                if (!p.any) {
                    synchronized (engine.lock) {
                        if (p.revision != tileStamp(p.key)) continue;
                        emptyTiles.put(p.key, p.revision);
                    }
                    if (old != null) releaseTexture(p.key, old);
                    continue;
                }
                synchronized (engine.lock) { emptyTiles.remove(p.key); }
                if (old == null) {
                    Object account = new Object();
                    TileKey key = p.key;
                    GpuBudget.register(account, 1, () -> {
                        TextureEntry victim = textures.get(key);
                        if (victim != null && victim.account == account) releaseTexture(key, victim);
                        else GpuBudget.release(account);
                    });
                    if (!GpuBudget.reserve(account, TEXTURE_BYTES)) {
                        GpuBudget.release(account);
                        deferTile(key);
                        continue;
                    }
                    Identifier id = Identifier.fromNamespaceAndPath("yangworldmap",
                            "tile/g" + p.generation + "/d" + TerrainEngine.hash(p.key.dimension())
                                    + "/v" + TerrainEngine.hash(p.key.request().toString())
                                    + "/l" + signed(p.key.layer()) + "/" + p.key.lod() + "/" + signed(p.key.x()) + "_" + signed(p.key.z()));
                    DynamicMapTexture texture;
                    try {
                        DynamicMapTexture.PreparedTile prep = p.prepared;
                        texture = prep != null
                                ? DynamicMapTexture.wrapPrepared(id, prep, true)
                                : DynamicMapTexture.createFromPixels(id, TILE, TILE, p.pixels, true);
                    } catch (RuntimeException ex) {
                        GpuBudget.release(account);
                        throw ex;
                    }
                    TextureEntry entry = new TextureEntry(id, p.revision, ++uploadedContentSequence, texture, account);
                    entry.needsRefresh = p.needsRefresh;
                    entry.draftColors = p.draftColors;
                    entry.lightingLevel = p.lightingLevel;
                    textures.put(p.key, entry);
                    textureAccounts.put(id, entry);
                    texturesCreated++;
                } else {
                    texturesUpdated++;
                    if (old.texture.pixels() == null) { releaseTexture(p.key, old); continue; }
                    int[] dirty = old.texture.updatePixelsDiff(p.pixels, TILE, TILE);
                    if (dirty != null) {
                        old.change = new MapTile.Change(old.uploadedContentRevision, dirty[0], dirty[1], dirty[2] + 1, dirty[3] + 1, TILE, TILE);
                        old.uploadedContentRevision = ++uploadedContentSequence;
                    }
                    old.revision = p.revision;
                    old.builtAt = System.nanoTime();
                    old.needsRefresh = p.needsRefresh;
                    old.draftColors = p.draftColors;
                    old.lightingLevel = p.lightingLevel;
                }
            }
        } finally {
            if (deferred != null) readyTiles.addAll(deferred);
            budget.charge(System.nanoTime() - start);
        }
    }

    void pinTiles(List<MapTile> tiles) {
        for (MapTile tile : tiles) {
            TextureEntry entry = textureAccounts.get(tile.texture());
            if (entry != null) {
                entry.pins++;
                GpuBudget.pin(entry.account);
            }
        }
    }

    void unpinTiles(List<MapTile> tiles) {
        for (MapTile tile : tiles) {
            TextureEntry entry = textureAccounts.get(tile.texture());
            if (entry != null && entry.pins > 0) {
                entry.pins--;
                GpuBudget.unpin(entry.account);
                if (entry.pins == 0 && entry.retired) {
                    textureAccounts.remove(entry.id);
                    texturesReleased++;
                    DynamicMapTexture.release(entry.id);
                    GpuBudget.release(entry.account);
                }
            }
        }
    }

    private void releaseTexture(TileKey key, TextureEntry entry) {
        texturesReleased++;
        textures.remove(key);
        textureAccounts.remove(entry.id);
        DynamicMapTexture.release(entry.id);
        GpuBudget.release(entry.account);
    }

    private static String signed(int n) {
        return n < 0 ? "n" + -(long) n : "p" + n;
    }

    void releaseTextures() {
        for (TextureEntry e : textures.values()) {
            if (e.pins > 0) {
                e.retired = true;
            } else {
                texturesReleased++;
                textureAccounts.remove(e.id);
                DynamicMapTexture.release(e.id);
                GpuBudget.release(e.account);
            }
        }
        textures.clear();
    }

    void forceReleaseAllTextures() {
        textures.clear();
        for (TextureEntry e : List.copyOf(textureAccounts.values())) {
            texturesReleased++;
            DynamicMapTexture.release(e.id);
            GpuBudget.release(e.account);
        }
        textureAccounts.clear();
    }

    private void syncFlatRenderEpoch() {
        long epoch = engine.renderEpoch;
        if (flatRenderEpoch == epoch) return;
        clearFlatTileState();
        releaseTextures();
        flatRenderEpoch = epoch;
    }

    void close() {
        clearFlatPixelCache();
        flatPixels.close();
        forceReleaseAllTextures();
        readyTiles.clear();
    }

    private static final class TextureEntry {
        final Identifier id;
        final DynamicMapTexture texture;
        final Object account;
        long revision, uploadedContentRevision, builtAt = System.nanoTime();
        int pins, lightingLevel = -1;
        boolean needsRefresh, draftColors, retired;
        MapTile.Change change;

        TextureEntry(Identifier id, long revision, long uploadedContentRevision, DynamicMapTexture texture, Object account) {
            this.id = id;
            this.revision = revision;
            this.uploadedContentRevision = uploadedContentRevision;
            this.texture = texture;
            this.account = account;
        }
    }

    private record TilePixels(TileKey key, int[] pixels, long revision, long generation, boolean any,
                              boolean needsRefresh, TileSource source, boolean draftColors,
                              int lightingLevel, DynamicMapTexture.PreparedTile prepared) { }
}
