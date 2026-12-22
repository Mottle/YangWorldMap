package moe.liar.yangworldmap.terrain;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import moe.liar.yangworldmap.cache.CpuBudget;
import moe.liar.yangworldmap.cache.GpuBudget;
import moe.liar.yangworldmap.client.platform.DynamicMapTexture;
import moe.liar.yangworldmap.core.AtomicFiles;
import moe.liar.yangworldmap.core.MapProjection;
import moe.liar.yangworldmap.terrain.TerrainFiles.Summary;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** Client terrain recorder. Call tick and tiles on the client/render thread. */
public final class TerrainEngine implements AutoCloseable {
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();
    static final int MAX_CHUNKS = 16384;
    public static final int MAX_SECTIONS = 256;
    private static final int MAX_REGION_REQUESTS = 256;
    private static final long MAX_CPU = 1024L << 20;
    static final long WORK_RESERVE = 32L << 20;
    long workReserve() { return Math.min(WORK_RESERVE, cpuBudget / 4); }
    private static final int REGION = TerrainFiles.REGION, TILE = 512;
    private static final int[] EMPTY_PIXELS = new int[0];
    volatile long cpuBudget = Math.max(64L << 20, Math.min(512L << 20, Runtime.getRuntime().maxMemory() / 100 * 15));
    private final Object terrainAccount = new Object();
    private volatile long gpuBudget = 256L << 20;
    final Path root;
    final ExecutorService worker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "yangworldmap-terrain"); t.setDaemon(true); return t; });
    final ExecutorService sampleWorker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "yangworldmap-sample"); t.setDaemon(true); return t; });
    final ExecutorService ioWorker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "yangworldmap-io"); t.setDaemon(true); return t; });
    final Object lock = new Object();
    /** Serializes disk commits independently of {@link #lock}. Always acquire before {@link #lock} if both are needed. */
    final Object diskIoLock = new Object();
    final LinkedHashMap<Key, RegionData> regions = new LinkedHashMap<>(32, .75f, true);
    private final Map<Key, Long> regionRevisions = new LinkedHashMap<>(256, .75f, true) { @Override protected boolean removeEldestEntry(Map.Entry<Key, Long> entry) { return size() > 32_768; } };
    private enum Availability { DATA, EMPTY, FAILED, BUDGET, LOADING, READONLY }
    private final Map<Key, Long> loadRetryAt = new LinkedHashMap<>(64, .75f, true) { @Override protected boolean removeEldestEntry(Map.Entry<Key, Long> entry) { return size() > 4_096; } };
    private final Map<Key, Integer> loadFailures = new LinkedHashMap<>(64, .75f, true) { @Override protected boolean removeEldestEntry(Map.Entry<Key, Integer> entry) { return size() > 4_096; } };
    record FileVersion(boolean exists, long size, java.nio.file.attribute.FileTime modified, Object fileKey) { }
    private record LoadFault(long generation, FileVersion version) { }
    private final Map<Key, LoadFault> loadFaults = new HashMap<>();
    private long nextLoadFaultCheck;
    private boolean loadFaultCheckArmed;
    private static <K> boolean coolingDown(Map<K, Long> map, K key, long now) { Long at = map.get(key); return at != null && now - at < 0; }
    private static void atomicMove(Path from, Path to, boolean replace) throws IOException { AtomicFiles.atomicMove(from, to, replace); }
    static FileVersion fileVersion(Path file) {
        try {
            var attrs = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class);
            return new FileVersion(true, attrs.size(), attrs.lastModifiedTime(), attrs.fileKey());
        } catch (IOException ex) { return new FileVersion(false, 0, null, null); }
    }
    private void deferLoad(Key key, Availability state) {
        int attempts = Math.min(5, loadFailures.getOrDefault(key, 0));
        loadFailures.put(key, attempts + 1);
        loadFailureCount++;
        loadRetryAt.put(key, System.nanoTime() + Math.min(4_000_000_000L, 250_000_000L << attempts));
        setAvailability(key, state);
    }
    private record AvailabilityStamp(Availability state, long revision) { }
    private final Map<Key, AvailabilityStamp> availability = new LinkedHashMap<>(256, .75f, true) { @Override protected boolean removeEldestEntry(Map.Entry<Key, AvailabilityStamp> entry) { return size() > 16_384; } };
    private long availabilitySequence, uploadedContentSequence, evictionCount, loadFailureCount;
    private static final long VIEW_LEASE_NANOS = 2_000_000_000L;
    private record RegionLease(String instance, String dimension, int layer, int height, int x0, int z0, int x1, int z1, long expires) { }
    private final Map<Object, RegionLease> regionLeases = new IdentityHashMap<>();
    private Key samplingRegion;
    private Key pinnedTileRegion, pinnedTileNorth, pinnedTileWest;
    public void touchRenderRegions(Object owner, String dim, int layer, int minX, int minZ, int maxX, int maxZ) {
        leaseRenderRegions(owner, dim, layer, minX, minZ, maxX, maxZ, false);
    }
    public void leaseRenderRegions(Object owner, String dim, int layer, int minX, int minZ, int maxX, int maxZ, boolean snapshot) {
        Objects.requireNonNull(owner); Objects.requireNonNull(dim);
        synchronized (lock) {
            if (closed || maxX < minX || maxZ < minZ) { regionLeases.remove(owner); return; }
            regionLeases.put(owner, new RegionLease(instance, dim, layer, layerHeight, Math.floorDiv(minX, REGION), Math.floorDiv(minZ, REGION), Math.floorDiv(maxX, REGION), Math.floorDiv(maxZ, REGION), snapshot ? Long.MAX_VALUE : System.nanoTime() + VIEW_LEASE_NANOS));
        }
    }
    public void releaseRenderRegions(Object owner) { synchronized (lock) { regionLeases.remove(owner); } }
    private boolean protectedRegion(Key key) {
        long now = System.nanoTime();
        regionLeases.values().removeIf(lease -> lease.expires != Long.MAX_VALUE && now - lease.expires >= 0);
        for (RegionLease lease : regionLeases.values())
            if (lease.instance.equals(key.instance) && lease.dimension.equals(key.dimension) && lease.layer == key.layer && lease.height == key.height && key.rx >= lease.x0 && key.rx <= lease.x1 && key.rz >= lease.z0 && key.rz <= lease.z1) return true;
        return false;
    }
    private boolean regionPinned(Key key) {
        return protectedRegion(key)
                || key.equals(samplingRegion)
                || key.equals(pinnedTileRegion)
                || key.equals(pinnedTileNorth)
                || key.equals(pinnedTileWest);
    }
    private void setTilePins(Key region, Key north, Key west) {
        synchronized (lock) { pinnedTileRegion = region; pinnedTileNorth = north; pinnedTileWest = west; }
    }
    private void clearTilePinsAndEvict() {
        synchronized (lock) { pinnedTileRegion = null; pinnedTileNorth = null; pinnedTileWest = null; evictRegions(); }
    }
    public record RenderDiagnostics(long evictionCount, int protectedRegionCount, long loadFailureCount) { }
    public RenderDiagnostics renderDiagnostics() {
        synchronized (lock) { int count = 0; for (Key key : regions.keySet()) if (protectedRegion(key)) count++; return new RenderDiagnostics(evictionCount, count, loadFailureCount); }
    }
    private final LinkedHashMap<Key, Summary> summaries = new LinkedHashMap<>(256, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Key, Summary> e) {
            if (size() <= 32_768) return false;
            summaryBoundsDirty = true;
            return true;
        }
    };
    private final Map<BoundsKey, int[]> summaryBounds = new HashMap<>();
    private boolean summaryBoundsDirty;
    long nextDirtyScanAt;
    boolean dirtyScanArmed;
    int lastDirtyScanX = Integer.MIN_VALUE, lastDirtyScanZ = Integer.MIN_VALUE;
    private final Set<Key> summaryLoading = new HashSet<>();
    private final Set<Key> summaryMissing = Collections.newSetFromMap(new LinkedHashMap<>(256, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Key, Boolean> e) { return size() > 16_384; }
    });
    private final Map<String, DimensionMetadata> dimensionBounds = new HashMap<>();
    private final Map<BoundsKey, int[]> recordedBounds = new HashMap<>();
    private final Set<BoundsKey> boundsLoading = new HashSet<>(), boundsKnown = new HashSet<>();
    private final Set<Key> loading = new HashSet<>(), failed = new HashSet<>(), readOnly = new HashSet<>();
    private final Map<Key, CountDownLatch> inFlightLoads = new HashMap<>();
    private final Set<Key> pendingLoadRetries = new HashSet<>();
    final LinkedHashSet<Long> dirtyChunks = new LinkedHashSet<>();
    final LinkedHashMap<Long, Long> deferredChunks = new LinkedHashMap<>();
    final Map<Long, Integer> chunkFailures = new HashMap<>();
    final Set<Long> chunkFaults = new HashSet<>();
    final Set<Long> samplingChunks = new HashSet<>();
    final Set<Long> loadedChunks = new HashSet<>();
    final LinkedHashMap<Long, LevelChunk> unloadedChunks = new LinkedHashMap<>();
    static final int MAX_UNLOADED = 1024;
    private final LinkedHashMap<TileKey, TextureEntry> textures = new LinkedHashMap<>(32, .75f, true);
    private final Map<Identifier, TextureEntry> textureAccounts = new HashMap<>();
    private final Set<TileKey> pendingTiles = new HashSet<>();
    private final Map<TileKey, Long> emptyTiles = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<TileKey, Long> entry) { return size() > 4096; }
    };
    private record FlatTileMeta(long revision, long epoch, long colorStamp, int lightingLevel, boolean any, boolean draftColors, long[] subStamps, byte[] lightMap) { }
    private final CpuBudget.Pixels<TileKey> flatPixels = new CpuBudget.Pixels<>();
    private final Map<TileKey, FlatTileMeta> flatPixelMeta = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<TileKey, FlatTileMeta> entry) { return size() > 4096; }
            });
    private final AtomicLong subTilesRecolored = new AtomicLong(), subTilesSkipped = new AtomicLong();
    long subTilesRecolored() { return subTilesRecolored.get(); }
    long subTilesSkipped() { return subTilesSkipped.get(); }
    private void clearFlatPixelCache() { flatPixels.clear(); flatPixelMeta.clear(); }
    private void clearPendingTileWrites() { renderTileCache.clearPendingWrites(); }
    /** Clear flat tile bookkeeping when the render source changes. Call on the render thread. */
    private void clearFlatTileState() {
        clearFlatPixelCache();
        synchronized (lock) {
            pendingTiles.clear(); emptyTiles.clear(); tileRetryAt.clear(); tileFaults.clear(); readyTiles.clear();
        }
    }
    private final LinkedHashMap<TileKey, Long> tileRetryAt = new LinkedHashMap<>();
    private record TileFault(long generation, long revision) { }
    private final Map<TileKey, TileFault> tileFaults = new HashMap<>();
    /** Content stamp per tile area (any view request); a tile is current when built at or after this stamp. */
    record TileArea(String dimension, int layer, int lod, int x, int z) { }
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
    long colorStamp;
    private static final int MAX_LOD = 6;
    /** Marks every LOD tile showing this region stale; east and south neighbours shade against it. */
    private long regionTouches, colorInvalidations;
    private void touchTiles(Key k) {
        regionTouches++;
        long stamp = ++contentStamp;
        for (int[] d : new int[][]{{0,0},{1,0},{0,1}}) for (int lod = 0; lod <= MAX_LOD; lod++)
            tileStamps.put(new TileArea(k.dimension, k.layer, lod, Math.floorDiv(k.rx + d[0], 1 << lod), Math.floorDiv(k.rz + d[1], 1 << lod)), stamp);
    }
    long tileStamp(TileKey key) {
        long floor = evictedDimStamps.getOrDefault(new DimLayer(key.dimension, key.layer), 0L);
        return Math.max(colorStamp, tileStamps.getOrDefault(new TileArea(key.dimension, key.layer, key.lod, key.x, key.z), floor));
    }
    private final ConcurrentLinkedQueue<TilePixels> readyTiles = new ConcurrentLinkedQueue<>();
    final AtomicLong generation = new AtomicLong();
    volatile long renderEpoch;
    private long flatRenderEpoch;
    public long terrainEpoch() { return renderEpoch; }
    private void nextGeneration() { generation.incrementAndGet(); renderEpoch++; lastChunkSamples.clear(); dirtyScanArmed = false; loadFaultCheckArmed = false; loadFaults.clear(); pendingLoadRetries.clear(); tileFaults.clear(); chunkFaults.clear(); }
    private final java.util.concurrent.atomic.AtomicBoolean saveQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean saveFailed;
    final BlockColors blockColors = new BlockColors();
    String renderPackKey = "";
    volatile String instance = "", dimension = "", message = translate("inactive"), saveError = "";
    volatile boolean recording = true, diskWrites = true, closed;
    volatile int layer = -1, sampleLayer = -1, recordingRadius = 32;
    volatile boolean memoryPaused;
    private String metadataDimension = "";
    long droppedRegions, missedChunks;
    volatile int layerHeight = 16;
    /** Last known player block position; tile generation starts here and grows outward. */
    private volatile double focusX = Double.NaN, focusZ = Double.NaN;
    final Map<Long, Long> lastChunkSamples = new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Long> entry) { return size() > MAX_CHUNKS; }
    };
    /** Cell indices of a (2r+1)^2 square, row-major, sorted by distance from the centre cell. */
    public static int[] spiralOrder(int radius) { return ChunkSampler.spiralOrder(radius); }
    private final ChunkSampler sampler = new ChunkSampler(this);
    private final RenderTileDiskCache renderTileCache = new RenderTileDiskCache(this);
    private final TerrainExporter exporter = new TerrainExporter(this);
    private volatile String style = "texture", view = "color";
    private volatile boolean shading = true;
    private final AnvilBackfill backfill = new AnvilBackfill(
            () -> generation.get(),
            () -> recording,
            () -> layerHeight,
            this::isBackfillChunkRecorded,
            (snapshot, inst, dim, gen, job) -> AnvilBackfill.await(sampleWorker.submit(() -> sample(snapshot, inst, dim, gen, job))),
            this::flushBackfill,
            msg -> message = msg,
            TerrainEngine::translate);
    private Key backfillPresenceKey;
    private java.util.BitSet backfillPresenceBits;
    private void clearBackfillPresence() {
        backfillPresenceKey = null;
        backfillPresenceBits = null;
    }
    private long lastLazyColorInvalidation;
    private long lastSave = System.currentTimeMillis();
    private volatile long revision;
    private String lastTickBoundsDim;
    private DimensionMetadata lastTickBounds;
    private long lastMemoryCheck = System.nanoTime() - 5_000_000_000L;

    static String translate(String key, Object... args) { return Component.translatable("yangworldmap.terrain." + key, args).getString(); }

    public TerrainEngine(Path root) {
        this.root = Objects.requireNonNull(root).toAbsolutePath().normalize();
        CpuBudget.setLimit(cpuBudget);
        CpuBudget.reserve(terrainAccount, workReserve(), null);
        this.backfill.setFocusSupplier(() -> Double.isFinite(focusX) && Double.isFinite(focusZ)
                ? new int[]{(int) Math.floor(focusX), (int) Math.floor(focusZ)} : null);
        this.backfill.setRegionCompleteChecker(this::isBackfillRegionComplete);
    }

    public void setCacheBudgets(int cpuMiB, int gpuMiB) {
        long requestedCpu=Math.max(64L << 20, Math.min(MAX_CPU, (long)cpuMiB << 20));
        long requestedGpu=(long)gpuMiB << 20;
        if(cpuBudget==requestedCpu && gpuBudget==requestedGpu)return;
        cpuBudget = requestedCpu;
        CpuBudget.setLimit(cpuBudget);
        synchronized (lock) { evictRegions(); if (CpuBudget.usage().shrinkPending()) memoryPaused = true; }
        if (CpuBudget.usage().shrinkPending()) scheduleSave();
        gpuBudget = requestedGpu;
        GpuBudget.setLimit(requestedGpu);
    }

    public void activate(String instance, String dimension) { activateResult(instance, dimension); }
    public SaveResult activateResult(String instance, String dimension) {
        instance = instance == null ? "" : instance; Objects.requireNonNull(dimension);
        if (instance.equals(this.instance) && dimension.equals(this.dimension)) return new SaveResult(true, 0, "");
        cancelBackfill(); cancelExport(); SaveResult saved = flushResult();
        clearFlatPixelCache(); clearPendingTileWrites();
        lastTickBoundsDim = null; lastTickBounds = null;
        synchronized (lock) { nextGeneration(); regionLeases.clear(); loadRetryAt.clear(); loadFailures.clear(); memoryPaused = !saved.success(); saveFailed = !saved.success(); metadataDimension = ""; availability.clear(); regionRevisions.clear(); summaries.clear(); summaryBounds.clear(); summaryBoundsDirty = false; summaryLoading.clear(); summaryMissing.clear(); dimensionBounds.clear(); dimensionLoading.clear(); dimensionMissing.clear(); recordedBounds.clear(); boundsLoading.clear(); boundsKnown.clear(); unloadedChunks.clear(); clearBackfillPresence(); this.instance = instance; this.dimension = dimension; regions.entrySet().removeIf(e -> !e.getValue().dirty || e.getValue().sessionOnly); loading.clear(); failed.clear(); readOnly.clear(); dirtyChunks.clear(); loadedChunks.clear(); pendingTiles.clear(); emptyTiles.clear(); tileStamps.clear(); evictedDimStamps.clear(); colorStamp = ++contentStamp; revision++; publishTerrain(); }
        releaseTextures(); readyTiles.clear();
        sampler.clearSnapshotBuilder(); synchronized (lock) { deferredChunks.clear(); chunkFailures.clear(); samplingChunks.clear(); tileRetryAt.clear(); } sampler.resetDiscovery(!instance.isEmpty());
        if (!instance.isEmpty() && diskWrites) {
            renderTileCache.pruneRenderCacheAsync(instance, RenderTileDiskCache.DEFAULT_MAX_CACHE_BYTES);
        }
        message = !saved.success() ? translate("previous_save_failed") : instance.isEmpty() ? translate("identity_pending") : translate("active");
        return saved;
    }
    public void setLayer(int layer) { if (layer < -1) throw new IllegalArgumentException("layer"); if (this.layer != layer) { this.layer = layer; synchronized (lock) { retryChunkFaults(); } } }
    /** Player sampling layer, independent of the layer selected for browsing. */
    public void setSampleLayer(int layer) { if (layer < -1) throw new IllegalArgumentException("layer"); if (sampleLayer != layer) { sampleLayer = layer; cancelSnapshot(); synchronized (lock) { retryChunkFaults(); } } }
    /** Radius in chunks. */
    public void setRecordingRadius(int radius) { if (radius < 0 || radius > 128) throw new IllegalArgumentException("radius"); if (recordingRadius != radius) { recordingRadius = radius; sampler.resetDiscovery(true); } }
    private void enqueueLoaded() { dirtyScanArmed = false; for (long p : loadedChunks) { if (chunkFaults.contains(p)) continue; if (dirtyChunks.size() >= MAX_CHUNKS) { deferChunk(p, false); continue; } deferredChunks.remove(p); dirtyChunks.add(p); } }
    private void retryChunkFaults() {
        chunkFaults.clear();
        lastChunkSamples.clear();
        dirtyScanArmed = false;
        enqueueLoaded();
        for (long p : unloadedChunks.keySet()) enqueueChunk(p);
    }
    void deferChunk(long pos, boolean failure) {
        synchronized (lock) {
            if (!loadedChunks.contains(pos) && !unloadedChunks.containsKey(pos)) return;
            if (!deferredChunks.containsKey(pos) && deferredChunks.size() >= MAX_CHUNKS) { missedChunks++; return; }
            dirtyChunks.remove(pos);
            int attempts = failure ? Math.min(5, chunkFailures.getOrDefault(pos, 0)) : 0;
            if (failure) chunkFailures.put(pos, attempts + 1);
            deferredChunks.put(pos, failure ? System.nanoTime() + Math.min(4_000_000_000L, 250_000_000L << attempts) : null);
        }
    }
    /** Layers a chunk sample writes; mirrors the layer set built in {@link #sample}. */
    private Set<Integer> samplingLayers() {
        Set<Integer> layers = new HashSet<>(); layers.add(-1);
        if (sampleLayer >= 0) layers.add(sampleLayer);
        if (layer >= 0) layers.add(layer);
        return layers;
    }
    boolean hasChunkLoadFault(long pos) {
        Set<Integer> layers = samplingLayers();
        for (Key k : loadFaults.keySet())
            if (k.instance.equals(instance) && k.dimension.equals(dimension) && k.height == layerHeight && layers.contains(k.layer) && k.rx == Math.floorDiv((int)(pos >> 32), 32) && k.rz == Math.floorDiv((int)pos, 32)) return true;
        return false;
    }
    private void refreshLoadFaults() {
        long now = System.nanoTime();
        if (loadFaults.isEmpty() || (loadFaultCheckArmed && now - nextLoadFaultCheck < 0)) return;
        nextLoadFaultCheck = now + 1_000_000_000L; loadFaultCheckArmed = true;
        boolean changed = loadFaults.entrySet().removeIf(e -> e.getValue().generation() != generation.get() || !e.getValue().version().equals(fileVersion(path(e.getKey()))));
        if (changed) tileFaults.clear();
    }
    private void promoteDeferred(int pcx, int pcz, int radius) {
        synchronized (lock) {
            if (!deferredChunks.isEmpty()) refreshLoadFaults();
            Set<Long> blockedRegions = new HashSet<>(); Set<Integer> layers = samplingLayers();
            for (Key k : loadFaults.keySet())
                if (k.instance.equals(instance) && k.dimension.equals(dimension) && k.height == layerHeight && layers.contains(k.layer)) blockedRegions.add(pack(k.rx, k.rz));
            long now = System.nanoTime();
            Iterator<Map.Entry<Long, Long>> it = deferredChunks.entrySet().iterator();
            while (it.hasNext() && dirtyChunks.size() < MAX_CHUNKS) {
                var entry = it.next(); long p = entry.getKey();
                if (chunkFaults.contains(p)) continue;
                if (blockedRegions.contains(pack(Math.floorDiv((int)(p >> 32), 32), Math.floorDiv((int)p, 32)))) continue;
                if ((entry.getValue() != null && now - entry.getValue() < 0) || (!unloadedChunks.containsKey(p) && (Math.abs((long)(int)(p >> 32) - pcx) > radius || Math.abs((long)(int)p - pcz) > radius))) continue;
                dirtyChunks.add(p); dirtyScanArmed = false; it.remove();
            }
        }
    }
    private void recheckMemory() {
        synchronized (lock) {
            if (!memoryPaused || saveFailed) return;
            evictRegions();
            long terrainBytes = workReserve();
            for (RegionData region : regions.values()) terrainBytes += region.columns.bytes();
            Object probe = new Object();
            boolean available = terrainBytes <= cpuBudget && !CpuBudget.usage().shrinkPending()
                    && CpuBudget.reserve(probe, 65536, null);
            CpuBudget.release(probe);
            if (available) memoryPaused = false;
        }
    }
    private void cancelSnapshot() {
        sampler.cancelSnapshot();
    }
    public void setLayerHeight(int height) { setLayerHeightResult(height); }
    public SaveResult setLayerHeightResult(int height) {
        if (height < 1 || height > 256) throw new IllegalArgumentException("layer height");
        if (height == layerHeight) return new SaveResult(true, 0, "");
        cancelBackfill(); cancelExport(); SaveResult saved = flushResult(); if (!saved.success()) return saved;
        clearFlatPixelCache(); clearPendingTileWrites();
        lastTickBoundsDim = null; lastTickBounds = null;
        synchronized (lock) { nextGeneration(); regionLeases.clear(); loadRetryAt.clear(); loadFailures.clear(); layerHeight = height; regions.clear(); availability.clear(); summaries.clear(); summaryBounds.clear(); summaryBoundsDirty = false; summaryLoading.clear(); summaryMissing.clear(); regionRevisions.clear(); loading.clear(); failed.clear(); readOnly.clear(); pendingTiles.clear(); emptyTiles.clear(); tileStamps.clear(); evictedDimStamps.clear(); clearBackfillPresence(); colorStamp = ++contentStamp; enqueueLoaded(); revision++; publishTerrain(); }
        releaseTextures(); readyTiles.clear(); cancelSnapshot();
        return saved;
    }
    public boolean canRecord() { return !closed && recording && !instance.isEmpty(); }
    public void setRecording(boolean enabled) {
        if (enabled == recording) return;
        if (!enabled) cancelSnapshot();
        synchronized (lock) {
            if (enabled && !recording) {
                enqueueLoaded();
                // Events may have preceded initialization or tracking may have reached its cap.
                sampler.resetDiscovery(true);
            }
            recording = enabled;
        }
    }
    public void setDiskWrites(boolean enabled) {
        if (enabled == diskWrites) return;
        if (!enabled) { flushResult(); clearPendingTileWrites(); }
        clearFlatPixelCache();
        synchronized (diskIoLock) {
            synchronized (lock) {
                cancelSnapshot(); nextGeneration(); pendingTiles.clear(); tileRetryAt.clear(); loading.clear(); summaryLoading.clear(); boundsLoading.clear(); dimensionLoading.clear(); readyTiles.clear(); enqueueLoaded();
                diskWrites = enabled;
                if (enabled) {
                    regions.entrySet().removeIf(e -> e.getValue().sessionOnly);
                    publishTerrain();
                    availability.clear(); summaries.clear(); summaryBounds.clear(); summaryBoundsDirty = false; summaryMissing.clear(); regionRevisions.clear();
                    clearBackfillPresence();
                    emptyTiles.clear(); colorStamp = ++contentStamp;
                    if (!saveFailed) memoryPaused = false; enqueueLoaded(); revision++;
                    message = translate("session_discarded");
                }
            }
        }
    }
    public void setStyle(String style) { if (!Objects.equals(this.style, style)) { this.style = Objects.requireNonNull(style); invalidateColors(); } }
    public void setHeightShading(boolean enabled) { if (shading != enabled) { shading = enabled; invalidateColors(); } }
    public void setLayerView(String mode) { if (!Set.of("color", "height", "biome", "light").contains(mode)) throw new IllegalArgumentException("mode"); if (!view.equals(mode)) { view = mode; invalidateColors(); } }
    void enqueueChunk(long p) {
        if (dirtyChunks.size() < MAX_CHUNKS || dirtyChunks.contains(p)) { deferredChunks.remove(p); dirtyChunks.add(p); dirtyScanArmed = false; }
        else { deferChunk(p, false); message = translate("sample_queue_full"); }
    }
    public void markDirty(int chunkX, int chunkZ) {
        if (!canRecord()) return;
        synchronized (lock) { if (canRecord()) { long p = pack(chunkX, chunkZ); chunkFaults.remove(p); enqueueChunk(p); } }
    }
    public void markLoadedDirty(int chunkX, int chunkZ) {
        if (!canRecord()) return;
        synchronized (lock) {
            if (!canRecord()) return;
            long p = pack(chunkX, chunkZ);
            if (loadedChunks.contains(p)) { chunkFaults.remove(p); enqueueChunk(p); }
        }
    }
    public void prefetchRegion(String dim, int layer, int rx, int rz) {
        if (dim == null) return;
        synchronized (lock) {
            if (closed || instance.isEmpty()) return;
            Key key = new Key(instance, dim, layer, layerHeight, rx, rz);
            if (regions.get(key) == null) requestLoad(key);
        }
    }
    public void onChunkLoaded(int chunkX, int chunkZ) {
        synchronized (lock) {
            long p = pack(chunkX, chunkZ);
            chunkFaults.remove(p);
            unloadedChunks.remove(p);
            if (loadedChunks.size() < MAX_CHUNKS || loadedChunks.contains(p)) loadedChunks.add(p);
            if (canRecord()) enqueueChunk(p);
        }
    }
    public void onChunkUnloaded(int chunkX, int chunkZ) { synchronized (lock) { long p = pack(chunkX, chunkZ); loadedChunks.remove(p); dirtyChunks.remove(p); unloadedChunks.remove(p); deferredChunks.remove(p); chunkFailures.remove(p); chunkFaults.remove(p); } }
    public void onChunkUnloaded(LevelChunk chunk) {
        long p = pack(chunk.getPos().x(), chunk.getPos().z());
        synchronized (lock) {
            loadedChunks.remove(p);
            if (canRecord() && (dirtyChunks.contains(p) || deferredChunks.containsKey(p) || samplingChunks.contains(p))) {
                if (unloadedChunks.size() < MAX_UNLOADED || unloadedChunks.containsKey(p)) { unloadedChunks.put(p, chunk); dirtyScanArmed = false; }
                else { dirtyChunks.remove(p); deferredChunks.remove(p); chunkFailures.remove(p); chunkFaults.remove(p); missedChunks++; message = translate("unloaded_queue_full"); }
            } else if (!canRecord()) {
                dirtyChunks.remove(p); deferredChunks.remove(p); chunkFailures.remove(p); unloadedChunks.remove(p); chunkFaults.remove(p);
            } else { unloadedChunks.remove(p); chunkFaults.remove(p); }
        }
    }

    public void tick(ClientLevel level, LocalPlayer player) {
        if (closed || level == null || player == null || instance.isEmpty()) return;
        int minY = level.getMinY(), maxY = minY + level.getHeight() - 1;
        double scale = level.dimensionType().coordinateScale();
        String defaultMode = level.dimensionType().hasCeiling() ? "cave" : "surface";
        if (!dimension.equals(lastTickBoundsDim) || lastTickBounds == null
                || lastTickBounds.minY() != minY || lastTickBounds.maxY() != maxY
                || Double.compare(lastTickBounds.coordinateScale(), scale) != 0
                || !defaultMode.equals(lastTickBounds.defaultMode())) {
            DimensionMetadata meta = new DimensionMetadata(minY, maxY, scale, defaultMode);
            lastTickBoundsDim = dimension;
            lastTickBounds = meta;
            synchronized (lock) { dimensionBounds.put(dimension, meta); }
        }
        if (!metadataDimension.equals(dimension) && diskWrites) {
            String inst = instance, dim = dimension;
            DimensionMetadata meta = lastTickBounds;
            metadataDimension = dim;
            try {
                ioWorker.execute(() -> {
                    try { writeDimensionMetadataFile(inst, dim, meta); }
                    catch (IOException | RuntimeException ex) { message = translate("dimension_save_failed", ex.getMessage()); }
                });
            } catch (RejectedExecutionException ex) { message = translate("dimension_save_failed", ex.getMessage()); }
        }
        focusX = player.getX(); focusZ = player.getZ();
        if (!blockColors.initialized()) refreshColors();
        blockColors.step();
        if (System.nanoTime() - lastLazyColorInvalidation >= 1_500_000_000L && blockColors.consumeDirty()) {
            lastLazyColorInvalidation = System.nanoTime();
            invalidateColors();
        }
        // Loads can precede identity activation. Revisit the loaded window after
        // movement; loadedChunks keeps this from resampling completed chunks.
        sampler.stepDiscovery(level, player);
        int playerChunkX = player.blockPosition().getX() >> 4, playerChunkZ = player.blockPosition().getZ() >> 4;
        int currentRadius = recordingRadius == 0 ? Minecraft.getInstance().options.getEffectiveRenderDistance() : recordingRadius;
        promoteDeferred(playerChunkX, playerChunkZ, currentRadius);
        if (memoryPaused && System.nanoTime() - lastMemoryCheck >= 5_000_000_000L) { lastMemoryCheck = System.nanoTime(); recheckMemory(); }
        sampler.stepSampling(level, player, playerChunkX, playerChunkZ);
        if (System.currentTimeMillis() - lastSave >= 15_000) { lastSave = System.currentTimeMillis(); scheduleSave(); }
    }

    enum SampleStatus { OK, MEMORY_FULL, RETRY_EVICTED, ABORTED, FAILED }
    record SampleResult(boolean complete, boolean changed, SampleStatus status) {
        static SampleResult of(SampleStatus status, boolean changed) { return new SampleResult(status == SampleStatus.OK, changed, status); }
    }
    private boolean sampleAborted(long gen, CompletableFuture<Void> backfillJob) {
        return gen != generation.get() || !recording || (backfillJob != null && backfillJob.isCancelled());
    }
    private static boolean hasChunkColumns(RegionData region, int cx, int cz) {
        for (int i = 0; i < 256; i++) {
            if (region.columns.containsKey(index(cx * 16 + (i & 15), cz * 16 + (i >> 4)))) return true;
        }
        return false;
    }
    SampleResult sample(ColumnScanner.Snapshot s, String inst, String dim, long gen, CompletableFuture<Void> backfillJob) {
        if (sampleAborted(gen, backfillJob)) return SampleResult.of(SampleStatus.ABORTED, false);
        if (memoryPaused) return SampleResult.of(SampleStatus.MEMORY_FULL, false);
        boolean changed = false;
        SampleStatus status = SampleStatus.OK;
        Set<Integer> layers = new LinkedHashSet<>(); layers.add(-1);
        if (s.layer() >= 0) layers.add(s.layer());
        if (s.browseLayer() >= 0) layers.add(s.browseLayer());
        IdentityHashMap<BlockState, String[]> stateStrings = new IdentityHashMap<>();
        IdentityHashMap<Holder<Biome>, String> biomeStrings = new IdentityHashMap<>();
        int[] colorBuf = new int[3];
        for (int l : layers) {
            if (l < -1 || (l >= 0 && (long) l * s.layerHeight() >= (long) s.sections().length * 16)) continue;
            Key key = new Key(inst, dim, l, s.layerHeight(), Math.floorDiv(s.cx(), 32), Math.floorDiv(s.cz(), 32));
            synchronized (lock) { samplingRegion = key; }
            try {
                RegionData region = loadNow(key, gen);
                if (region == null) {
                    synchronized (lock) {
                        if (sampleAborted(gen, backfillJob)) return SampleResult.of(SampleStatus.ABORTED, changed);
                        AvailabilityStamp st = availability.get(key);
                        if (memoryPaused || (st != null && st.state() == Availability.BUDGET)) return SampleResult.of(SampleStatus.MEMORY_FULL, changed);
                    }
                    status = SampleStatus.FAILED;
                    continue;
                }
                synchronized (lock) {
                    if (sampleAborted(gen, backfillJob)) return SampleResult.of(SampleStatus.ABORTED, changed);
                    if (memoryPaused) return SampleResult.of(SampleStatus.MEMORY_FULL, changed);
                    if (regions.get(key) != region) return SampleResult.of(SampleStatus.RETRY_EVICTED, changed);
                    if (!diskWrites && region.dirty && !region.sessionOnly) { status = SampleStatus.FAILED; message = translate("pending_region_no_writes"); continue; }
                    if (backfillJob != null && hasChunkColumns(region, s.cx(), s.cz())) continue;
                }
                MapColumn[] cols = new MapColumn[256];
                for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) cols[z * 16 + x] = ColumnScanner.scan(s, l, x, z, stateStrings, biomeStrings, colorBuf);
                synchronized (lock) {
                    if (sampleAborted(gen, backfillJob)) return SampleResult.of(SampleStatus.ABORTED, changed);
                    if (memoryPaused) return SampleResult.of(SampleStatus.MEMORY_FULL, changed);
                    if (regions.get(key) != region) return SampleResult.of(SampleStatus.RETRY_EVICTED, changed);
                    if (backfillJob != null && hasChunkColumns(region, s.cx(), s.cz())) continue;
                    // Re-sampling an unchanged chunk must not dirty the region or invalidate its tiles.
                    boolean same = true;
                    for (int i = 0; i < 256 && same; i++) same = sameContent(region.columns.get(index(s.cx() * 16 + (i & 15), s.cz() * 16 + (i >> 4))), cols[i]);
                    if (same) continue;
                    long extra = 1100;
                    for (MapColumn col : cols) if (col != null) extra += RegionColumns.columnBytes(col);
                    if (!admit(region, extra)) { memoryPaused = true; message = translate("memory_full"); return SampleResult.of(SampleStatus.MEMORY_FULL, changed); }
                    for (int i = 0; i < cols.length; i++) {
                        int x = s.cx() * 16 + (i & 15), z = s.cz() * 16 + (i >> 4);
                        if (cols[i] == null) region.columns.remove(index(x, z));
                        else region.columns.put(index(x, z), cols[i]);
                    }
                    publishTerrain();
                    region.dirty = true; if (!diskWrites) region.sessionOnly = true;
                    setAvailability(key, region.columns.isEmpty() ? Availability.EMPTY : Availability.DATA);
                    long previous = regionRevisions.getOrDefault(key, 0L);
                    region.revision = Math.max(System.currentTimeMillis(), previous + 1); regionRevisions.put(key, region.revision);
                    region.chunkRevisions[Math.floorMod(s.cz(),32)*32+Math.floorMod(s.cx(),32)]=region.revision;
                    summaries.put(key, summarize(region, region.revision)); summaryBoundsDirty = true; summaryMissing.remove(key); revision++; touchTiles(key); changed = true;
                    evictRegions();
                }
            } finally {
                synchronized (lock) { if (key.equals(samplingRegion)) samplingRegion = null; }
            }
        }
        return SampleResult.of(status, changed);
    }
    public enum RegionState { LOADING, ERROR, UNKNOWN, RECORDED, READONLY }
    public record RegionInfo(RegionState state, long revision, Integer minHeight, Integer maxHeight) { }
    public RegionInfo regionInfo(String dim, int layer, int rx, int rz) {
        Key key = new Key(instance, dim, layer, layerHeight, rx, rz);
        synchronized (lock) {
            Summary s = summaries.get(key); if (s == null) requestSummary(key);
            RegionState state = failed.contains(key) ? RegionState.ERROR : readOnly.contains(key) ? RegionState.READONLY : s != null && s.count() > 0 ? RegionState.RECORDED : loading.contains(key) || summaryLoading.contains(key) ? RegionState.LOADING : RegionState.UNKNOWN;
            return new RegionInfo(state, s == null ? regionRevisions.getOrDefault(key, 0L) : s.revision(), s == null || s.count() == 0 ? null : s.min(), s == null || s.count() == 0 ? null : s.max());
        }
    }
    public long regionStamp(String dim, int layer, int rx, int rz) { return regionInfo(dim, layer, rx, rz).revision(); }
    /** Changes when this region's content first becomes available or its load outcome changes.
     * Ordinary cache eviction and reloading the same outcome do not change it. */
    public long regionContentAvailabilityStamp(String dim, int layer, int rx, int rz) {
        Key key = new Key(instance, dim, layer, layerHeight, rx, rz);
        synchronized (lock) { AvailabilityStamp stamp = availability.get(key); return stamp == null ? 0 : stamp.revision(); }
    }
    /** Content readiness for renderers. Summary I/O and normal eviction are not content changes. */
    public record RenderRegion(long revision, long availability, String status) { }
    public RenderRegion renderRegion(String dim, int layer, int rx, int rz, int minX, int minZ, int maxX, int maxZ) {
        return renderRegion(dim, layer, rx, rz, minX, minZ, maxX, maxZ, true);
    }
    public String renderRegionStatus(String dim, int layer, int rx, int rz) {
        return renderRegion(dim, layer, rx, rz, 0, 0, 0, 0, false).status();
    }
    private RenderRegion renderRegion(String dim, int layer, int rx, int rz, int minX, int minZ, int maxX, int maxZ, boolean revision) {
        Key key = new Key(instance, dim, layer, layerHeight, rx, rz);
        synchronized (lock) {
            RegionData region = regions.get(key);
            AvailabilityStamp stamp = availability.get(key);
            if (region != null || stamp != null && stamp.state() == Availability.EMPTY) {
                if (!revision) return new RenderRegion(0, 0, "ready");
                long hash=1;
                int x0=Math.max(0,Math.floorDiv(minX,16)-rx*32), x1=Math.min(31,Math.floorDiv(maxX,16)-rx*32);
                int z0=Math.max(0,Math.floorDiv(minZ,16)-rz*32), z1=Math.min(31,Math.floorDiv(maxZ,16)-rz*32);
                for(int z=z0;z<=z1;z++) for(int x=x0;x<=x1;x++) hash=31*hash+(region==null ? 0 : region.chunkRevisions[z*32+x]);
                return new RenderRegion(hash,stamp == null ? 0 : stamp.revision(),"ready");
            }
            requestLoad(key);
            stamp = availability.get(key);
            String status = stamp == null ? "loading" : switch (stamp.state()) {
                case FAILED, BUDGET, READONLY -> stamp.state().name();
                default -> "loading";
            };
            return new RenderRegion(regionRevisions.getOrDefault(key, 0L), stamp == null ? 0 : stamp.revision(), status);
        }
    }
    private void setAvailability(Key key, Availability state) {
        AvailabilityStamp previous = availability.get(key);
        if (previous == null || previous.state() != state) availability.put(key, new AvailabilityStamp(state, ++availabilitySequence));
    }
    public long regionLastRecord(String dim, int layer, int rx, int rz) {
        Key key = new Key(instance, dim, layer, layerHeight, rx, rz);
        synchronized (lock) { Summary s = summaries.get(key); if (s == null) { requestSummary(key); return 0; } return s.last(); }
    }
    private Summary summarize(RegionData r, long rev) { return r.columns.summary(rev); }
    private Path dimensionPath(String inst, String dim) { return TerrainLayout.dimensionDir(root, inst, dim).resolve("dimension.meta"); }
    Path summaryPath(Key k) { return path(k).resolveSibling(k.rx + "_" + k.rz + ".h" + k.height + ".summary"); }
    private Summary readSummary(Key k) throws IOException { return TerrainFiles.readSummary(summaryPath(k), k.height); }
    Summary readCurrentSummary(Key k, FileVersion region) throws IOException {
        if (!region.exists) return null;
        FileVersion summary = fileVersion(summaryPath(k));
        return summary.exists && summary.modified.compareTo(region.modified) >= 0 ? readSummary(k) : null;
    }
    private void writeSummaryIfValid(Key k, Summary s, java.util.function.BooleanSupplier canCommit) throws IOException {
        boolean[] committed = new boolean[1];
        TerrainFiles.writeSummary(summaryPath(k), k.height, s, move -> {
            synchronized (diskIoLock) {
                boolean allowed;
                synchronized (lock) { allowed = canCommit.getAsBoolean(); }
                if (allowed) { move.run(); committed[0] = true; }
            }
        });
        if (committed[0] && s.count() > 0) updateRecordedBounds(k, s.min(), s.max());
    }
    private Path boundsPath(Key k) { return path(k).resolveSibling("bounds.h" + k.height + ".summary"); }
    private int[] readBounds(Key k) throws IOException { return TerrainFiles.readBounds(boundsPath(k), k.height); }
    private void updateRecordedBounds(Key k, int min, int max) throws IOException {
        BoundsKey bk = new BoundsKey(k.instance, k.dimension, k.layer, k.height);
        int[] old = readBounds(k); if (old != null) { min = Math.min(min, old[0]); max = Math.max(max, old[1]); }
        TerrainFiles.writeBounds(boundsPath(k), k.height, min, max);
        int[] merged = {min, max};
        synchronized (lock) { recordedBounds.put(bk, merged); boundsKnown.add(bk); }
    }
    private void requestRecordedBounds(Key k) {
        BoundsKey bk = new BoundsKey(k.instance, k.dimension, k.layer, k.height);
        if (closed || k.instance.isEmpty() || boundsKnown.contains(bk) || boundsLoading.size() >= 32 || !boundsLoading.add(bk)) return;
        long gen = generation.get(); worker.execute(() -> {
            int[] value = null; try { value = readBounds(k); } catch (IOException ex) { message = translate("bounds_read_failed", ex.getMessage()); }
            synchronized (lock) { if (active(k, gen)) { boundsLoading.remove(bk); boundsKnown.add(bk); if (value != null) recordedBounds.putIfAbsent(bk, value); } }
        });
    }
    private void requestSummary(Key k) {
        if (closed || k.instance.isEmpty() || summaryMissing.contains(k) || summaryLoading.size() >= MAX_REGION_REQUESTS || !summaryLoading.add(k)) return;
        long gen = generation.get();
        worker.execute(() -> {
            Summary s = null; try { s = readSummary(k); } catch (IOException ex) { message = translate("summary_read_failed", ex.getMessage()); }
            synchronized (lock) { if (active(k, gen)) { summaryLoading.remove(k); if (s == null) { summaryMissing.add(k); } else if (!summaries.containsKey(k)) { summaries.put(k, s); summaryBoundsDirty = true; regionRevisions.put(k, s.revision()); } } }
        });
    }
    private final Set<String> dimensionLoading = new HashSet<>(), dimensionMissing = new HashSet<>();
    private void requestDimensionBounds(String dim) {
        synchronized (lock) {
            if (closed || instance.isEmpty() || dimensionMissing.contains(dim) || dimensionLoading.size() >= 32 || !dimensionLoading.add(dim)) return;
            long gen = generation.get(); String inst = instance;
            worker.execute(() -> {
                DimensionMetadata value = null;
                try { value = TerrainFiles.readDimension(dimensionPath(inst, dim)); } catch (IOException | RuntimeException ex) { message = translate("dimension_read_failed", ex.getMessage()); }
                synchronized (lock) { if (gen == generation.get()) { dimensionLoading.remove(dim); if (value == null) dimensionMissing.add(dim); else dimensionBounds.putIfAbsent(dim, value); } }
            });
        }
    }
    public RegionState regionState(String dim, int layer, int rx, int rz) { return regionInfo(dim, layer, rx, rz).state(); }
    /** Retry a failed read or write without replacing the original file. */
    public void retryRegion(String dim, int layer, int rx, int rz) {
        Key key = new Key(instance, dim, layer, layerHeight, rx, rz);
        synchronized (lock) { loadFaults.remove(key); tileFaults.clear(); retryChunkFaults(); touchTiles(key);
            failed.remove(key); readOnly.remove(key); loadRetryAt.remove(key); loadFailures.remove(key); availability.remove(key); saveFailed = false; memoryPaused = false;
            RegionData current = regions.get(key); if (loading.contains(key)) pendingLoadRetries.add(key); else if (current == null) requestLoad(key); else setAvailability(key, current.columns.isEmpty() ? Availability.EMPTY : Availability.DATA);
        }
        scheduleSave();
    }
    /** Quarantine an unreadable supported-format region before rebuilding it from loaded chunks. */
    public CompletableFuture<Void> rebuildRegion(String dim, int layer, int rx, int rz) {
        Key key = new Key(instance, dim, layer, layerHeight, rx, rz); long gen = generation.get();
        if (!diskWrites) return CompletableFuture.failedFuture(new IllegalStateException(translate("disk_writes_disabled")));
        return CompletableFuture.runAsync(() -> {
            try {
                Path file = path(key);
                synchronized (diskIoLock) {
                    synchronized (lock) {
                        if (!active(key, gen) || !diskWrites) throw new CancellationException();
                        if (readOnly.contains(key)) throw new IOException(translate("unsupported_rebuild"));
                        RegionData current = regions.get(key);
                        if (current != null && current.dirty) throw new IOException(translate("region_unsaved"));
                    }
                    if (Files.exists(file) && !TerrainFiles.hasCurrentHeader(file)) throw new IOException(translate("unsupported_rebuild"));
                    if (Files.exists(file)) atomicMove(file, file.resolveSibling(file.getFileName() + ".backup-" + UUID.randomUUID()), false);
                    Files.deleteIfExists(summaryPath(key));
                    synchronized (lock) {
                        renderTileCache.invalidateRegion(key);
                        renderEpoch++;
                        clearBackfillPresence();
                        regions.remove(key); publishTerrain(); failed.remove(key); loadFaults.remove(key); loadRetryAt.remove(key); loadFailures.remove(key); pendingLoadRetries.remove(key); availability.remove(key); summaries.remove(key); summaryBoundsDirty = true; summaryMissing.remove(key); regionRevisions.merge(key, 1L, Long::sum); revision++; touchTiles(key);
                        if (key.dimension.equals(dimension)) {
                            Set<Long> candidates = new HashSet<>(loadedChunks); candidates.addAll(unloadedChunks.keySet());
                            for (long p : candidates) if (Math.floorDiv((int)(p >> 32), 32) == key.rx && Math.floorDiv((int)p, 32) == key.rz) { chunkFaults.remove(p); enqueueChunk(p); }
                        }
                    }
                }
            } catch (IOException ex) { throw new CompletionException(ex); }
        }, worker);
    }
    /** Queue currently loaded chunks inside the given inclusive chunk rectangle for resampling and refresh visible tiles. */
    public int refreshChunks(String dim, int layer, int minCx, int minCz, int maxCx, int maxCz) {
        if (dim == null || minCx > maxCx || minCz > maxCz) throw new IllegalArgumentException("chunk range");
        long dx = (long) maxCx - minCx + 1L, dz = (long) maxCz - minCz + 1L;
        if (dx <= 0 || dz <= 0 || dx > 1024 || dz > 1024 || dx * dz > 1024) throw new IllegalArgumentException("chunk range too large");
        int queued = 0;
        synchronized (lock) {
            if (closed || instance.isEmpty()) return 0;
            if (dim.equals(dimension)) {
                for (long ox = 0; ox < dx; ox++) for (long oz = 0; oz < dz; oz++) {
                    long p = pack((int) (minCx + ox), (int) (minCz + oz));
                    if (loadedChunks.contains(p) || unloadedChunks.containsKey(p)) {
                        chunkFaults.remove(p); chunkFailures.remove(p); enqueueChunk(p); queued++;
                    }
                }
            }
            int rx0 = Math.floorDiv(minCx, 32), rz0 = Math.floorDiv(minCz, 32);
            int rx1 = Math.floorDiv(maxCx, 32), rz1 = Math.floorDiv(maxCz, 32);
            for (int rx = rx0; rx <= rx1; rx++) for (int rz = rz0; rz <= rz1; rz++)
                touchTiles(new Key(instance, dim, layer, layerHeight, rx, rz));
        }
        return queued;
    }
    /** Clear recorded columns inside the given inclusive chunk rectangle while keeping neighbouring chunks intact. */
    public CompletableFuture<Integer> clearChunks(String dim, int layer, int minCx, int minCz, int maxCx, int maxCz) {
        if (dim == null || minCx > maxCx || minCz > maxCz) throw new IllegalArgumentException("chunk range");
        long dx = (long) maxCx - minCx + 1L, dz = (long) maxCz - minCz + 1L;
        if (dx <= 0 || dz <= 0 || dx > 1024 || dz > 1024 || dx * dz > 1024) throw new IllegalArgumentException("chunk range too large");
        long gen; String inst; int lh;
        synchronized (lock) {
            if (closed || instance.isEmpty()) return CompletableFuture.completedFuture(0);
            gen = generation.get(); inst = instance; lh = layerHeight;
        }
        return CompletableFuture.supplyAsync(() -> {
            int clearedChunks = 0; boolean anyChanged = false;
            int rx0 = Math.floorDiv(minCx, 32), rz0 = Math.floorDiv(minCz, 32);
            int rx1 = Math.floorDiv(maxCx, 32), rz1 = Math.floorDiv(maxCz, 32);
            try {
                for (int rx = rx0; rx <= rx1; rx++) for (int rz = rz0; rz <= rz1; rz++) {
                    Key key = new Key(inst, dim, layer, lh, rx, rz);
                    boolean needLoad;
                    synchronized (lock) {
                        if (!active(key, gen)) throw new CancellationException();
                        if (readOnly.contains(key)) throw new IOException(translate("unsupported_rebuild"));
                        needLoad = diskWrites && regions.get(key) == null;
                    }
                    boolean loadedFailure = needLoad && Files.exists(path(key)) && loadNow(key, gen) == null;
                    synchronized (lock) {
                        if (!active(key, gen)) throw new CancellationException();
                        if (loadedFailure) throw new IOException(translate("region_unreadable", rx, rz));
                        if (readOnly.contains(key)) throw new IOException(translate("unsupported_rebuild"));
                        RegionData region = regions.get(key);
                        if (region == null) continue;
                        if (!diskWrites && region.dirty && !region.sessionOnly) throw new IOException(translate("region_unsaved"));
                        int cxStart = Math.max(minCx, rx * 32), cxEnd = Math.min(maxCx, rx * 32 + 31);
                        int czStart = Math.max(minCz, rz * 32), czEnd = Math.min(maxCz, rz * 32 + 31);
                        boolean regionChanged = false;
                        for (int cx = cxStart; cx <= cxEnd; cx++) for (int cz = czStart; cz <= czEnd; cz++) {
                            boolean chunkChanged = false;
                            int bx = cx * 16, bz = cz * 16;
                            for (int dxOff = 0; dxOff < 16; dxOff++) for (int dzOff = 0; dzOff < 16; dzOff++) {
                                int colIdx = index(bx + dxOff, bz + dzOff);
                                if (region.columns.containsKey(colIdx)) {
                                    region.columns.remove(colIdx);
                                    chunkChanged = true;
                                }
                            }
                            if (chunkChanged) {
                                clearedChunks++; regionChanged = true;
                                region.chunkRevisions[Math.floorMod(cx, 32) + Math.floorMod(cz, 32) * 32] = ++region.revision;
                            }
                        }
                        if (regionChanged) {
                            anyChanged = true;
                            if (!diskWrites) region.sessionOnly = true;
                            region.dirty = true;
                            renderTileCache.invalidateRegion(key);
                        renderEpoch++;
                            clearBackfillPresence();
                            setAvailability(key, region.columns.isEmpty() ? Availability.EMPTY : Availability.DATA);
                            summaries.put(key, summarize(region, region.revision));
                            summaryBoundsDirty = true;
                            summaryMissing.remove(key);
                            regionRevisions.put(key, region.revision);
                            revision++;
                            touchTiles(key);
                            publishTerrain();
                        }
                    }
                }
                if (anyChanged && diskWrites) scheduleSave();
                return clearedChunks;
            } catch (IOException ex) { throw new CompletionException(ex); }
        }, worker);
    }
    public record DimensionMetadata(int minY, int maxY, double coordinateScale, String defaultMode) {
        public DimensionMetadata { if (minY > maxY || !Double.isFinite(coordinateScale) || coordinateScale <= 0) throw new IllegalArgumentException("dimension metadata"); Objects.requireNonNull(defaultMode); }
    }
    public void setDimensionMetadata(String dim, DimensionMetadata metadata) throws IOException {
        Objects.requireNonNull(dim); Objects.requireNonNull(metadata);
        synchronized (lock) { dimensionBounds.put(dim, metadata); dimensionMissing.remove(dim); }
        if (!diskWrites || instance.isEmpty()) return;
        writeDimensionMetadataFile(instance, dim, metadata);
    }
    private void writeDimensionMetadataFile(String inst, String dim, DimensionMetadata metadata) throws IOException {
        TerrainFiles.writeDimension(dimensionPath(inst, dim), metadata, move -> {
            synchronized (diskIoLock) {
                boolean allowed;
                synchronized (lock) { allowed = diskWrites && !closed; }
                if (allowed) move.run();
            }
        });
    }
    boolean isOpenSkyDimension(String dim) {
        synchronized (lock) {
            DimensionMetadata meta = dimensionBounds.get(dim);
            if (meta != null) return !"cave".equals(meta.defaultMode());
        }
        return !"minecraft:the_nether".equals(dim);
    }

    static int effectiveSurfaceLight(int rawLight, int layer, boolean openSky) {
        if (layer < 0 && openSky && rawLight >= 0
                && (rawLight & MapColumn.SKY_LIGHT_PRESENT) != 0
                && ((rawLight >>> 4) & 0x0f) == 0) {
            return MapColumn.packLight(rawLight & 0x0f, 15);
        }
        return rawLight;
    }

    static MapColumn withEffectiveLight(MapColumn c, int layer, boolean openSky) {
        int healed = effectiveSurfaceLight(c.light(), layer, openSky);
        if (healed == c.light()) return c;
        return new MapColumn(c.x(), c.z(), c.height(), c.block(), c.biome(), c.waterDepth(), healed,
                c.recordedAt(), c.color(), c.underwaterBlock(), c.baseColor(), c.waterColor(), c.mapColor(),
                c.stateKey(), c.tintColor(), c.caveDepth(), c.spans());
    }

    int[] dimensionHeightRange(String dim) {
        synchronized (lock) {
            DimensionMetadata meta = dimensionBounds.get(dim);
            if (meta != null && meta.maxY() > meta.minY()) return new int[]{meta.minY(), meta.maxY()};
        }
        return new int[]{-64, 320};
    }
    Set<Long> existingRegionsSnapshot(Path dir) {
        return renderTileCache.existingRegionsSnapshot(dir);
    }
    public DimensionMetadata dimensionMetadata(String dim) throws IOException {
        if (instance.isEmpty()) return null;
        synchronized(lock) { DimensionMetadata known=dimensionBounds.get(dim); if(known!=null)return known; }
        requestDimensionBounds(dim);return null;
    }
    public long dataRevision() { synchronized (lock) { return revision; } }
    public boolean hasReadyTiles() { return !readyTiles.isEmpty(); }
    public boolean lastQueryIncomplete() { return lastQueryHadWanted; }

    public record TileSource(String instance, String dimension, int layer, int height,
                             int minX, int minZ, int maxX, int maxZ, Path file, long epoch, boolean usesPalette) {}
    public record RenderTile(int[] pixels, boolean current) {}
    public record RawRenderTile(int[] pixels, byte[] lightMap, boolean current) {}
    public record TileStamp(long revision, long palette) {}

    public boolean renderColorsReady(ViewRequest request) {
        return !RenderTileDiskCache.usesPalette(request) || blockColors.complete();
    }

    public boolean hasAnyRecordedRegion(String dim, int layer, int minX, int minZ, int maxX, int maxZ) {
        if (closed || instance.isEmpty() || dim == null || maxX < minX || maxZ < minZ) return false;
        return renderTileCache.hasAnyRegionInFootprint(instance, dim, layer, layerHeight, minX, minZ, maxX, maxZ);
    }

    public TileSource renderTileSource(String kind, String dim, int layer, String variant, ViewRequest request, int lod, int x, int z,
                                       int minX, int minZ, int maxX, int maxZ) {
        return renderTileCache.renderTileSource(kind, dim, layer, variant, request, lod, x, z, minX, minZ, maxX, maxZ);
    }

    Path renderCacheRoot() { return root.resolve("render-tiles"); }
    Path renderCache(String owner) { return TerrainLayout.renderTilesOwnerDir(root, owner); }

    public RenderTile readRenderTile(TileSource source) {
        return renderTileCache.readRenderTile(source, false);
    }

    public RenderTile readRenderTile(TileSource source, boolean allowStale) {
        return renderTileCache.readRenderTile(source, allowStale);
    }

    public RawRenderTile readRenderTileRaw(TileSource source, boolean allowStale) {
        return renderTileCache.readRenderTileRaw(source, allowStale);
    }

    public void writeRenderTile(TileSource source, TileStamp stamp, int[] pixels, boolean current) {
        renderTileCache.writeRenderTile(source, stamp, pixels, null, current);
    }

    public void queueRenderTileWrite(TileSource source, int lod, long buildRevision, int[] pixels, byte[] lightMap, boolean current) {
        renderTileCache.queueSourceWrite(lod, buildRevision, source, pixels, lightMap, current);
    }

    /** A file's saved summary uses the same revision as its in-memory data. Reading a cached tile need not load its columns. */
    public TileStamp renderTileSourceStamp(TileSource source) {
        return renderTileCache.renderTileSourceStamp(source);
    }

    /** In-process render invalidation only tracks actual changes, independent of region residency. */
    public long renderTileRevision(TileSource source) {
        return renderTileCache.renderTileRevision(source);
    }

    public long renderRefreshNanos(String dim, int minX, int minZ, int maxX, int maxZ) {
        if (!dimension.equals(dim) || !Double.isFinite(focusX)) return 30_000_000_000L;
        double dx = Math.max(0, Math.max(minX - focusX, focusX - maxX));
        double dz = Math.max(0, Math.max(minZ - focusZ, focusZ - maxZ));
        return refreshNanos(Math.max(dx, dz));
    }

    static long refreshNanos(double distance) {
        if (distance <= 64) return 150_000_000L;
        if (distance <= 128) return 400_000_000L;
        if (distance <= 512) return 1_500_000_000L;
        if (distance <= 2048) return 6_000_000_000L;
        return 30_000_000_000L;
    }

    public int[] recordedHeightBounds(String dim, int layer) {
        synchronized (lock) {
            Key key = new Key(instance, dim, layer, layerHeight, 0, 0); requestRecordedBounds(key);
            BoundsKey bk = new BoundsKey(instance, dim, layer, layerHeight);
            if (summaryBoundsDirty) {
                summaryBounds.clear();
                for (var entry : summaries.entrySet()) {
                    Summary s = entry.getValue();
                    if (s.count() <= 0) continue;
                    Key k = entry.getKey();
                    BoundsKey entryBk = new BoundsKey(k.instance, k.dimension, k.layer, k.height);
                    int[] b = summaryBounds.get(entryBk);
                    if (b == null) summaryBounds.put(entryBk, new int[]{s.min(), s.max()});
                    else { if (s.min() < b[0]) b[0] = s.min(); if (s.max() > b[1]) b[1] = s.max(); }
                }
                summaryBoundsDirty = false;
            }
            int[] recorded = recordedBounds.get(bk);
            int[] sb = summaryBounds.get(bk);
            int min = recorded == null ? Integer.MAX_VALUE : recorded[0], max = recorded == null ? Integer.MIN_VALUE : recorded[1];
            if (sb != null) { min = Math.min(min, sb[0]); max = Math.max(max, sb[1]); }
            recorded = min <= max ? new int[]{min, max} : null;
            DimensionMetadata bounds = dimensionBounds.get(dim);
            if (bounds != null) return new int[]{recorded == null ? bounds.minY() : Math.min(bounds.minY(), recorded[0]), recorded == null ? bounds.maxY() : Math.max(bounds.maxY(), recorded[1])};
            if (recorded != null) { requestDimensionBounds(dim); return recorded.clone(); }
        }
        requestDimensionBounds(dim);
        return null;
    }
    @FunctionalInterface
    public interface IsometricColumnTester {
        double test(int wx, int wz, MapColumn col, java.util.function.BiFunction<Integer, Integer, MapColumn> neighborLookup);
    }

    /** Single-lock top-to-bottom isometric ray pick with region lookup caching and depth-order early exit. */
    public double[] pickIsometric(String dim, int minY, int maxY, double centerX, double centerZ,
                                  double dx, double dy, int orientation, double heightScale,
                                  IsometricColumnTester tester) {
        if (closed || instance.isEmpty() || dim == null) return null;
        double bestDepth = Double.NEGATIVE_INFINITY;
        double bestY = Double.NEGATIVE_INFINITY;
        double[] best = null;
        synchronized (lock) {
            final int height = layerHeight;
            final String inst = instance;
            final int[] lastRx = {Integer.MIN_VALUE};
            final int[] lastRz = {Integer.MIN_VALUE};
            final RegionData[] lastRegion = {null};
            java.util.function.BiFunction<Integer, Integer, MapColumn> lookup = (x, z) -> {
                int rx = Math.floorDiv(x, REGION);
                int rz = Math.floorDiv(z, REGION);
                RegionData r;
                if (rx == lastRx[0] && rz == lastRz[0]) {
                    r = lastRegion[0];
                } else {
                    r = regions.get(new Key(inst, dim, -1, height, rx, rz));
                    lastRx[0] = rx;
                    lastRz[0] = rz;
                    lastRegion[0] = r;
                }
                return r == null ? null : r.columns.get(index(x, z));
            };
            int minH = minY - 4;
            for (int h = maxY; h >= minH; h--) {
                double sum = dy + (h - MapProjection.REFERENCE_Y) * 2.0 * heightScale;
                if (best != null && sum + 4.5 < bestDepth) break;
                double[] v = MapProjection.unrotate((sum + dx) / 2.0, (sum - dx) / 2.0, orientation);
                int baseX = (int) Math.floor(centerX + v[0]);
                int baseZ = (int) Math.floor(centerZ + v[1]);
                for (int ox = -1; ox <= 1; ox++) {
                    for (int oz = -1; oz <= 1; oz++) {
                        int wx = baseX + ox;
                        int wz = baseZ + oz;
                        MapColumn col = lookup.apply(wx, wz);
                        if (col == null) continue;
                        double order = MapProjection.isometricDepthDouble(wx - centerX, wz - centerZ, orientation);
                        if (order < bestDepth) continue;
                        double hitY = tester.test(wx, wz, col, lookup);
                        if (hitY != Double.NEGATIVE_INFINITY && (order > bestDepth || hitY > bestY)) {
                            bestDepth = order;
                            bestY = hitY;
                            best = new double[]{wx, wz, hitY};
                        }
                    }
                }
            }
        }
        return best;
    }

    /** Lightweight cached column lookup without triggering async loads or color evaluation. */
    public MapColumn cachedColumn(String dim, int layer, int x, int z) {
        if (instance.isEmpty() || closed || dim == null) return null;
        Key k = new Key(instance, dim, layer, layerHeight, Math.floorDiv(x, REGION), Math.floorDiv(z, REGION));
        synchronized (lock) {
            RegionData r = regions.get(k);
            return r == null ? null : r.columns.get(index(x, z));
        }
    }
    /** Lightweight cached column height lookup without triggering async loads or color evaluation. */
    public Integer cachedHeight(String dim, int layer, int x, int z) {
        if (instance.isEmpty() || closed || dim == null) return null;
        Key k = new Key(instance, dim, layer, layerHeight, Math.floorDiv(x, REGION), Math.floorDiv(z, REGION));
        synchronized (lock) {
            RegionData r = regions.get(k);
            if (r == null) return null;
            MapColumn c = r.columns.get(index(x, z));
            return c == null ? null : c.height();
        }
    }
    public MapColumn column(String dim, int layer, int x, int z) { return column(dim, layer, x, z, defaultView()); }
    public MapColumn column(String dim, int layer, int x, int z, ViewRequest request) {
        if (instance.isEmpty() || closed) return null;
        Key k = new Key(instance, dim, layer, layerHeight, Math.floorDiv(x, REGION), Math.floorDiv(z, REGION));
        synchronized (lock) {
            RegionData r = regions.get(k);
            if (r == null) { requestLoad(k); return null; }
            MapColumn c = r.columns.get(index(x, z));
            return c == null ? null : c.withColor(color(c, k, r, request));
        }
    }
    /** Returns currently loaded columns and schedules missing regions for asynchronous loading. */
    public List<MapColumn> columns(String dim, int layer, int minX, int minZ, int maxX, int maxZ) { return columns(dim, layer, minX, minZ, maxX, maxZ, defaultView()); }
    public List<MapColumn> columns(String dim, int layer, int minX, int minZ, int maxX, int maxZ, ViewRequest request) {
        if (maxX < minX || maxZ < minZ || closed || instance.isEmpty()) return List.of();
        int rx0 = Math.floorDiv(minX, REGION), rx1 = Math.floorDiv(maxX, REGION);
        int rz0 = Math.floorDiv(minZ, REGION), rz1 = Math.floorDiv(maxZ, REGION);
        if (((long) rx1 - rx0 + 1) * ((long) rz1 - rz0 + 1) > 1024) throw new IllegalArgumentException("too many regions");
        List<MapColumn> result = new ArrayList<>();
        synchronized (lock) {
            for (int rz = rz0; rz <= rz1; rz++) for (int rx = rx0; rx <= rx1; rx++) {
                Key k = new Key(instance, dim, layer, layerHeight, rx, rz); RegionData r = regions.get(k);
                if (r == null) { requestLoad(k); continue; }
                int bx = rx * REGION, bz = rz * REGION; Key key = k; RegionData region = r;
                r.columns.collect(Math.max(minX, bx) - bx, Math.max(minZ, bz) - bz, Math.min(maxX, bx + REGION - 1) - bx, Math.min(maxZ, bz + REGION - 1) - bz,
                        c -> result.add(c.withColor(color(c, key, region, request))));
            }
        }
        return List.copyOf(result);
    }
    /** Reserve render memory while retaining the regions needed by this tile. */
    public boolean reserveRenderWorkspace(Object workspace, long bytes, String dim, int layer,
                                          int minX, int minZ, int maxX, int maxZ) {
        synchronized (lock) {
            int rx0=Math.floorDiv(minX,REGION), rx1=Math.floorDiv(maxX,REGION);
            int rz0=Math.floorDiv(minZ,REGION), rz1=Math.floorDiv(maxZ,REGION);
            Iterator<Map.Entry<Key,RegionData>> it=regions.entrySet().iterator();
            while (!CpuBudget.reserve(workspace,bytes,null)) {
                boolean removed=false;
                while (it.hasNext()) {
                    var entry=it.next(); Key key=entry.getKey(); RegionData region=entry.getValue();
                    if (region.dirty || regionPinned(key) || key.instance.equals(instance) && key.dimension.equals(dim)
                            && key.layer==layer && key.height==layerHeight && key.rx>=rx0 && key.rx<=rx1 && key.rz>=rz0 && key.rz<=rz1) continue;
                    it.remove(); evictionCount++; publishTerrain(); removed=true; break;
                }
                if (!removed) return false;
            }
            return true;
        }
    }
    public static final class RegionUnavailableException extends IllegalStateException {
        public RegionUnavailableException(String message) { super(message); }
    }
    public static final class RenderWorkspaceException extends IllegalStateException {
        public RenderWorkspaceException(String message) { super(message); }
    }
    /** Columns colored per lock hold; the render thread waits at most one batch behind a render worker. */
    private static final int RENDER_COLOR_BATCH = 4096;
    /**
     * Snapshot, reserve, then color. The snapshot visits only the 16x16 chunks that intersect the window in a single pass;
     * the reservation evicts nothing inside the window, and coloring takes the lock again in short batches. Columns are
     * immutable, so a terrain update between batches only makes neighbour shading newer; revisions schedule the redraw.
     */
    public List<MapColumn> renderColumns(String dim, int layer, int minX, int minZ, int maxX, int maxZ,
                                         ViewRequest request, Object workspace, long fixedBytes,
                                         int orientation, long firstDepth, long lastDepth) {
        int rx0=Math.floorDiv(minX,REGION), rx1=Math.floorDiv(maxX,REGION);
        int rz0=Math.floorDiv(minZ,REGION), rz1=Math.floorDiv(maxZ,REGION);
        if (maxX<minX || maxZ<minZ || ((long)rx1-rx0+1)*((long)rz1-rz0+1)>1024) throw new IllegalArgumentException("invalid render region");
        List<MapColumn> result=new ArrayList<>();
        List<Key> keys=new ArrayList<>();
        synchronized (lock) {
            for(int rz=rz0;rz<=rz1;rz++) for(int rx=rx0;rx<=rx1;rx++) {
                Key key=new Key(instance,dim,layer,layerHeight,rx,rz);
                if(regions.get(key)==null) {
                    AvailabilityStamp stamp=availability.get(key);
                    if(stamp==null || stamp.state()!=Availability.EMPTY) { requestLoad(key); throw new RegionUnavailableException("region unavailable: "+rx+","+rz); }
                }
            }
            for(int rz=rz0;rz<=rz1;rz++) for(int rx=rx0;rx<=rx1;rx++) {
                Key key=new Key(instance,dim,layer,layerHeight,rx,rz); RegionData region=regions.get(key);
                if(region==null) continue;
                int bx=rx*REGION, bz=rz*REGION, from=result.size();
                region.columns.collectDepthBand(Math.max(minX,bx)-bx, Math.max(minZ,bz)-bz, Math.min(maxX,bx+REGION-1)-bx, Math.min(maxZ,bz+REGION-1)-bz,
                        bx, bz, orientation, firstDepth, lastDepth, result::add);
                for(int i=from;i<result.size();i++) keys.add(key);
            }
        }
        long spanBytes=0;
        for(MapColumn c:result) spanBytes+=RegionColumns.spansBytes(c.spans());
        long bytes=Math.addExact(Math.addExact(fixedBytes,Math.multiplyExact((long)result.size(),256L)),spanBytes);
        if(!reserveRenderWorkspace(workspace,bytes,dim,layer,minX,minZ,maxX,maxZ)) throw new RenderWorkspaceException("workspace reservation failed: "+bytes+" "+CpuBudget.usage());
        colorRenderColumns(result, keys, request);
        return result;
    }

    /**
     * Streaming isometric depth-band reader: visits only regions intersecting both the footprint and depth band,
     * leasing and loading at most one region at a time so large saves never deadlock waiting for all regions in RAM.
     */
    public List<MapColumn> renderIsoDepthBatch(String dim, int layer, int minX, int minZ, int maxX, int maxZ,
                                               ViewRequest request, Object workspace, long fixedBytes,
                                               int orientation, long firstDepth, long lastDepth,
                                               long expectedEpoch, java.util.function.BooleanSupplier cancelled) {
        if (maxX < minX || maxZ < minZ) return List.of();
        int rx0 = Math.floorDiv(minX, REGION), rx1 = Math.floorDiv(maxX, REGION);
        int rz0 = Math.floorDiv(minZ, REGION), rz1 = Math.floorDiv(maxZ, REGION);
        if (((long) rx1 - rx0 + 1) * ((long) rz1 - rz0 + 1) > 1024) throw new IllegalArgumentException("invalid render region");
        List<MapColumn> result = new ArrayList<>();
        long totalSpanBytes = 0;
        String inst;
        int height;
        long gen;
        synchronized (lock) {
            if (closed || instance.isEmpty() || expectedEpoch != renderEpoch) throw new java.util.concurrent.CancellationException();
            inst = instance;
            height = layerHeight;
            gen = generation.get();
        }
        for (int rz = rz0; rz <= rz1; rz++) {
            for (int rx = rx0; rx <= rx1; rx++) {
                if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                int bx = rx * REGION, bz = rz * REGION;
                int x0 = Math.max(minX, bx), z0 = Math.max(minZ, bz);
                int x1 = Math.min(maxX, bx + REGION - 1), z1 = Math.min(maxZ, bz + REGION - 1);
                if (!MapProjection.depthBandIntersects(x0, z0, x1, z1, orientation, firstDepth, lastDepth)) continue;

                Key key = new Key(inst, dim, layer, height, rx, rz);
                for (int attempt = 0; attempt < 2; attempt++) {
                    RegionData region;
                    Availability state;
                    synchronized (lock) {
                        if (closed || !active(key, gen) || expectedEpoch != renderEpoch) throw new java.util.concurrent.CancellationException();
                        region = regions.get(key);
                        AvailabilityStamp stamp = availability.get(key);
                        state = stamp == null ? null : stamp.state();
                    }
                    if (region == null) {
                        if (attempt == 0) {
                            if (state == Availability.EMPTY || state == Availability.READONLY || state == Availability.FAILED) break;
                            if (!renderTileCache.hasAnyRegionInFootprint(inst, dim, layer, height, bx, bz, bx + REGION - 1, bz + REGION - 1)) break;
                        }
                        if (loadRegionForIsoBatch(key, gen, cancelled) == null) break;
                    }
                    leaseRenderRegions(workspace, dim, layer, bx, bz, bx + REGION - 1, bz + REGION - 1, true);
                    try {
                        List<MapColumn> slice = null;
                        synchronized (lock) {
                            RegionData current = regions.get(key);
                            if (current != null) {
                                List<MapColumn> captured = new ArrayList<>();
                                current.columns.collectDepthBand(x0 - bx, z0 - bz, x1 - bx, z1 - bz,
                                        bx, bz, orientation, firstDepth, lastDepth, captured::add);
                                slice = captured;
                            }
                        }
                        if (slice == null) {
                            if (attempt == 1) throw new RegionUnavailableException("region evicted before lease: " + rx + "," + rz);
                            continue;
                        }
                        if (slice.isEmpty()) break;
                        long sliceSpanBytes = 0;
                        for (MapColumn c : slice) sliceSpanBytes += RegionColumns.spansBytes(c.spans());
                        totalSpanBytes = Math.addExact(totalSpanBytes, sliceSpanBytes);
                        long bytes = Math.addExact(Math.addExact(fixedBytes, Math.multiplyExact((long) result.size() + slice.size(), 256L)), totalSpanBytes);
                        if (!reserveRenderWorkspace(workspace, bytes, dim, layer, bx, bz, bx + REGION - 1, bz + REGION - 1)) {
                            throw new RenderWorkspaceException("workspace reservation failed: " + bytes + " " + CpuBudget.usage());
                        }
                        colorRenderColumns(slice, Collections.nCopies(slice.size(), key), request);
                        result.addAll(slice);
                        break;
                    } finally {
                        releaseRenderRegions(workspace);
                    }
                }
            }
        }
        return result;
    }

    private RegionData loadRegionForIsoBatch(Key key, long gen, java.util.function.BooleanSupplier cancelled) {
        RegionData loaded = loadNow(key, gen);
        if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
        if (loaded == null) {
            synchronized (lock) {
                AvailabilityStamp stamp = availability.get(key);
                if (stamp != null && stamp.state() == Availability.BUDGET) {
                    throw new RegionUnavailableException("region budget unavailable: " + key.rx + "," + key.rz);
                }
            }
        }
        return loaded;
    }

    private void colorRenderColumns(List<MapColumn> result, List<Key> keys, ViewRequest request) {
        for(int from=0;from<result.size();from+=RENDER_COLOR_BATCH) synchronized (lock) {
            Key lastKey=null; RegionData lastRegion=null; int[] yRange=null; boolean openSky=true;
            for(int i=from, end=Math.min(result.size(),from+RENDER_COLOR_BATCH);i<end;i++) {
                Key k=keys.get(i);
                if (!k.equals(lastKey)) {
                    if (yRange == null || !k.dimension.equals(lastKey.dimension)) {
                        yRange = dimensionHeightRange(k.dimension);
                        openSky = isOpenSkyDimension(k.dimension);
                    }
                    lastKey = k;
                    lastRegion = regions.get(k);
                }
                RegionData region = lastRegion;
                MapColumn c=result.get(i);
                MapColumn litCol = withEffectiveLight(c, k.layer, openSky);
                int topColor=blockColors.color(litCol,k.layer,k.height,request,(x,z)->nearby(k,region,x,z),yRange[0],yRange[1]);
                if (!c.hasSpans()) {
                    result.set(i,litCol.withColor(topColor));
                } else {
                    List<MapColumn.Span> rawSpans=c.spans();
                    List<MapColumn.Span> coloredSpans=new ArrayList<>(rawSpans.size());
                    for(int j=0;j<rawSpans.size();j++) {
                        MapColumn.Span span=rawSpans.get(j);
                        if(j==0) {
                            coloredSpans.add(span.withColor(topColor));
                        } else {
                            boolean underOverhang=rawSpans.get(j-1).bottomY()>span.topY()+1;
                            coloredSpans.add(span.withColor(blockColors.colorSpan(litCol,span,underOverhang,k.layer,k.height,request,yRange[0],yRange[1])));
                        }
                    }
                    result.set(i,litCol.withColor(topColor,coloredSpans));
                }
            }
        }
    }
    public record BackfillProgress(boolean running, int completed, int total, int imported, int errors) { }

    /** Reads generated chunks through the integrated server's existing asynchronous storage. */
    public CompletableFuture<Void> startBackfill() { return backfill.start(instance, dimension, closed); }
    public BackfillProgress backfillProgress() { return backfill.progress(); }
    public AnvilBackfill backfill() { return backfill; }
    public void cancelBackfill() { backfill.cancel(); }
    public record ViewRequest(String style, String mode, boolean shading, boolean unlitOverlay, boolean contours, boolean opaqueCoverage, int lightingLevel) {
        public ViewRequest(String style, String mode, boolean shading, boolean unlitOverlay, boolean contours) {
            this(style, mode, shading, unlitOverlay, contours, false, -1);
        }
        public ViewRequest(String style, String mode, boolean shading, boolean unlitOverlay, boolean contours, boolean opaqueCoverage) {
            this(style, mode, shading, unlitOverlay, contours, opaqueCoverage, -1);
        }
        public ViewRequest { Objects.requireNonNull(style); if (!Set.of("color", "height", "biome", "light").contains(mode)) throw new IllegalArgumentException("mode"); }
        /** Structural view identity for texture/disk cache slots; collapses dynamic skylight buckets into one slot. */
        public ViewRequest cacheKey() {
            return lightingLevel < 0 ? this : new ViewRequest(style, mode, shading, unlitOverlay, contours, opaqueCoverage, 15);
        }
        /** Structural view identity per LOD; LOD 0 does not downsample, so opaqueCoverage is shared. */
        public ViewRequest cacheKey(int lod) {
            int normLight = lightingLevel < 0 ? lightingLevel : 15;
            boolean normOpaque = lod == 0 ? false : opaqueCoverage;
            if (normLight == lightingLevel && normOpaque == opaqueCoverage) return this;
            return new ViewRequest(style, mode, shading, unlitOverlay, contours, normOpaque, normLight);
        }
    }
    public static int canonicalLightingLevel(String dim, int lightingLevel) {
        if (lightingLevel < 0) return -1;
        if ("minecraft:the_nether".equals(dim)) return 4;
        if ("minecraft:the_end".equals(dim)) return 8;
        return 15;
    }
    public static boolean isDiskCanonicalLighting(String dim, int lightingLevel) {
        return lightingLevel == canonicalLightingLevel(dim, lightingLevel);
    }
    public record HeightLegend(int minorInterval, int majorInterval) { }
    public HeightLegend heightLegend() { return new HeightLegend(16, 64); }
    ViewRequest defaultView() { return new ViewRequest(style, view, shading, false, false); }
    private int color(MapColumn c, Key k, RegionData r, ViewRequest request) {
        int[] yRange = dimensionHeightRange(k.dimension);
        MapColumn litCol = withEffectiveLight(c, k.layer, isOpenSkyDimension(k.dimension));
        return blockColors.color(litCol, k.layer, k.height, request, (x, z) -> nearby(k, r, x, z), yRange[0], yRange[1]);
    }
    /** Equal map content; the sampling time alone is not a change. */
    private static boolean sameContent(MapColumn a, MapColumn b) {
        if (a == null || b == null) return a == b;
        return a.x() == b.x() && a.z() == b.z() && a.height() == b.height() && a.block().equals(b.block()) && a.biome().equals(b.biome())
                && a.waterDepth() == b.waterDepth() && a.light() == b.light() && a.color() == b.color() && a.underwaterBlock().equals(b.underwaterBlock())
                && a.baseColor() == b.baseColor() && a.waterColor() == b.waterColor() && a.mapColor() == b.mapColor() && a.stateKey().equals(b.stateKey())
                && a.tintColor() == b.tintColor() && a.caveDepth() == b.caveDepth() && a.spans().equals(b.spans());
    }
    private MapColumn nearby(Key k, RegionData r, int x, int z) {
        int rx = Math.floorDiv(x, REGION), rz = Math.floorDiv(z, REGION);
        if (r != null && rx == k.rx && rz == k.rz) return r.columns.get(index(x, z));
        RegionData other = regions.get(new Key(k.instance, k.dimension, k.layer, k.height, rx, rz));
        return other == null ? null : other.columns.get(index(x, z));
    }
    MapColumn nearby(Key k, RegionData r, RegionData north, RegionData west, int x, int z) {
        int rx = Math.floorDiv(x, REGION), rz = Math.floorDiv(z, REGION);
        if (rx == k.rx) {
            if (rz == k.rz) return r.columns.get(index(x, z));
            if (rz == k.rz - 1) return north == null ? null : north.columns.get(index(x, z));
        } else if (rx == k.rx - 1 && rz == k.rz) {
            return west == null ? null : west.columns.get(index(x, z));
        }
        RegionData other = regions.get(new Key(k.instance, k.dimension, k.layer, k.height, rx, rz));
        return other == null ? null : other.columns.get(index(x, z));
    }

    private void requestLoad(Key k) {
        AvailabilityStamp known = availability.get(k);
        if (known != null && (known.state() == Availability.EMPTY || known.state() == Availability.READONLY)) return;
        LoadFault fault = loadFaults.get(k);
        if (fault != null) { refreshLoadFaults(); fault = loadFaults.get(k); }
        if (fault != null && fault.generation() == generation.get()) return;
        if (coolingDown(loadRetryAt, k, System.nanoTime())) return;
        if (loading.size() < MAX_REGION_REQUESTS && loading.add(k)) { if(known != null && (known.state()==Availability.FAILED || known.state()==Availability.BUDGET)) { failed.remove(k); setAvailability(k,Availability.LOADING); } long gen = generation.get(); worker.execute(() -> { try { if (gen == generation.get()) loadNow(k, gen); } catch (RuntimeException ex) { /* loadNow records the failure */ } finally { synchronized (lock) {
            if (gen == generation.get()) {
                loading.remove(k);
                if (pendingLoadRetries.remove(k) && active(k, gen) && !regions.containsKey(k)) {
                    loadFaults.remove(k); failed.remove(k); readOnly.remove(k); loadRetryAt.remove(k); loadFailures.remove(k); availability.remove(k); requestLoad(k);
                }
            }
            evictRegions();
        } } }); }
    }
    boolean active(Key k, long gen) { return gen == generation.get() && k.instance.equals(instance) && k.height == layerHeight && !closed; }
    RegionData loadNow(Key k, long gen) {
        Path file = path(k); FileVersion version = fileVersion(file);
        CountDownLatch ownLatch = null;
        while (true) {
            CountDownLatch waitLatch;
            synchronized (lock) {
                if (!active(k, gen)) return null;
                LoadFault fault = loadFaults.get(k);
                if (fault != null && fault.generation() == gen && fault.version().equals(version)) return null;
                if (fault != null) tileFaults.clear();
                loadFaults.remove(k);
                RegionData cached = regions.get(k); if (cached != null) return cached;
                if (readOnly.contains(k) || coolingDown(loadRetryAt, k, System.nanoTime())) return null;
                if (failed.contains(k)) { if (saveFailed) return null; failed.remove(k); }
                waitLatch = inFlightLoads.get(k);
                if (waitLatch == null) {
                    ownLatch = new CountDownLatch(1);
                    inFlightLoads.put(k, ownLatch);
                    break;
                }
            }
            try {
                waitLatch.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        RegionData r = new RegionData();
        Object loadAccount = new Object();
        try {
        if (Files.exists(file)) {
            try {
                long paletteLimit = Math.min(REGION * REGION * 4L, Math.max(0, (cpuBudget - workReserve()) / 256));
                TerrainFiles.LoadGate gate = new TerrainFiles.LoadGate() {
                    public void reserve(long total) { if (!reserveLoadMemory(loadAccount, total)) throw new TerrainFiles.BudgetExceeded("palette exceeds available memory"); }
                    public boolean admit(long total) {
                        synchronized (lock) {
                            if (!active(k, gen)) return false;
                            if (!reserveLoadMemory(loadAccount, total)) throw new TerrainFiles.BudgetExceeded("region exceeds available memory");
                            return true;
                        }
                    }
                };
                switch (TerrainFiles.readRegion(file, k.rx, k.rz, paletteLimit, gate, r.columns, TerrainEngine::index)) {
                    case UNSUPPORTED_VERSION -> { synchronized (lock) { if (active(k, gen)) { readOnly.add(k); setAvailability(k, Availability.READONLY); message = translate("region_unsupported", file.getFileName().toString()); } } return null; }
                    case ABANDONED -> { return null; }
                    case OK -> { }
                }
            } catch (TerrainFiles.BudgetExceeded ex) { synchronized (lock) { if(active(k, gen)) { deferLoad(k,Availability.BUDGET); message=translate("memory_full"); } } return null;
            } catch (IOException ex) { synchronized (lock) { publishTerrain(); if (active(k, gen)) { failed.add(k); deferLoad(k, Availability.FAILED); message = translate("region_read_failed", file.getFileName().toString(), ex.getMessage()); } } return null; }
        }
        Summary loadedSummary = null;
        try { loadedSummary = readCurrentSummary(k, version); } catch (IOException ex) { message = translate("summary_read_failed", ex.getMessage()); }
        long stamp = loadedSummary == null ? summarize(r, 0).last() : loadedSummary.revision();
        r.revision = stamp;
        r.columns.markNonEmptyChunks(r.chunkRevisions, Math.max(1, stamp));
        Summary s = summarize(r, stamp);
        boolean shouldWriteSummary = false;
        long savedEpoch = 0;
        synchronized (lock) {
            if (!active(k, gen)) return null; RegionData existing = regions.get(k); if (existing != null) return existing;
            if (!admitLoaded(loadAccount, r.columns.bytes())) { deferLoad(k,Availability.BUDGET); message = translate("memory_full"); return null; }
            regions.put(k,r); regionRevisions.put(k, stamp); summaries.put(k, s); summaryBoundsDirty = true; summaryMissing.remove(k);
            publishTerrain();
            boolean recovered = loadFailures.containsKey(k);
            loadRetryAt.remove(k); loadFailures.remove(k); failed.remove(k);
            setAvailability(k, r.columns.isEmpty() ? Availability.EMPTY : Availability.DATA);
            if (recovered) touchTiles(k);
            shouldWriteSummary = loadedSummary == null && diskWrites;
            savedEpoch = renderEpoch;
        }
        if (shouldWriteSummary && Files.exists(file) && active(k, gen)) {
            long expectedEpoch = savedEpoch;
            try {
                writeSummaryIfValid(k, s, () -> diskWrites && active(k, gen) && renderEpoch == expectedEpoch && Files.exists(file));
            } catch (IOException ex) { synchronized (lock) { message = translate("summary_save_failed", ex.getMessage()); } }
        }
        return r;
        } catch (RuntimeException ex) {
            LOG.error("Terrain region load failed for {}", file, ex);
            synchronized (lock) { if (regions.get(k) == r) regions.remove(k); publishTerrain(); if (active(k, gen)) { loadFaults.put(k, new LoadFault(gen, version)); loadFaultCheckArmed = false; failed.add(k); setAvailability(k, Availability.FAILED); message = translate("region_read_failed", file.getFileName().toString(), ex.getMessage()); } }
            throw ex;
        } finally {
            CpuBudget.release(loadAccount);
            if (ownLatch != null) {
                synchronized (lock) { inFlightLoads.remove(k, ownLatch); }
                ownLatch.countDown();
            }
        }
    }
    private boolean reserveLoadMemory(Object account, long bytes) {
        synchronized (lock) {
            Iterator<Map.Entry<Key,RegionData>> it=regions.entrySet().iterator();
            while (!CpuBudget.reserve(account,bytes,null)) {
                boolean removed=false;
                while(it.hasNext()) {
                    var entry=it.next();
                    if(entry.getValue().dirty || regionPinned(entry.getKey())) continue;
                    it.remove(); evictionCount++; publishTerrain(); removed=true; break;
                }
                if(!removed) return false;
            }
            return true;
        }
    }
    private boolean admitLoaded(Object source, long extra) {
        long count = extra; for (RegionData r : regions.values()) count += r.columns.bytes();
        Iterator<Map.Entry<Key, RegionData>> it = regions.entrySet().iterator();
        while (!CpuBudget.transfer(source, terrainAccount, count + workReserve(), null)) {
            boolean removed = false;
            while (it.hasNext()) {
                Map.Entry<Key, RegionData> entry = it.next(); RegionData r = entry.getValue();
                if (r.dirty || regionPinned(entry.getKey())) continue;
                count -= r.columns.bytes(); it.remove(); evictionCount++; publishTerrain(); removed = true; break;
            }
            if (!removed) return false;
        }
        return true;
    }
    private boolean admit(RegionData protectedRegion, long extra) {
        long count = extra; for (RegionData r : regions.values()) count += r.columns.bytes();
        Iterator<Map.Entry<Key, RegionData>> it = regions.entrySet().iterator();
        while (!CpuBudget.reserve(terrainAccount, count + workReserve(), null) && it.hasNext()) {
            Map.Entry<Key, RegionData> entry = it.next(); RegionData r = entry.getValue(); if (r == protectedRegion || regionPinned(entry.getKey()) || r.dirty && !r.sessionOnly) continue;
            if (r.dirty) discardSessionRegion(entry.getKey());
            count -= r.columns.bytes(); it.remove(); evictionCount++;
        }
        if (CpuBudget.reserve(terrainAccount, count + workReserve(), null)) return true;
        publishTerrain(); return false;
    }
    private void publishTerrain() { long bytes = workReserve(); for (RegionData r : regions.values()) bytes += r.columns.bytes(); CpuBudget.reserve(terrainAccount, bytes, null); }
    void evictRegions() { evictRegions(Math.max(0, cpuBudget - workReserve())); }
    void evictRegions(long budget) {
        long count = 0; for (RegionData r : regions.values()) count += r.columns.bytes();
        Iterator<Map.Entry<Key,RegionData>> it = regions.entrySet().iterator();
        while ((count > Math.max(0, budget) || !CpuBudget.reserve(terrainAccount, count + workReserve(), null)) && it.hasNext()) {
            Map.Entry<Key,RegionData> e = it.next();
            if (regionPinned(e.getKey()) || e.getValue().dirty && !e.getValue().sessionOnly) continue;
            if (e.getValue().dirty) discardSessionRegion(e.getKey());
            count -= e.getValue().columns.bytes(); it.remove(); evictionCount++;
        }
        if (count > Math.max(0, budget)) { memoryPaused = true; message = translate("memory_full"); }
        publishTerrain();
    }
    private void discardSessionRegion(Key key) {
        availability.remove(key);
        summaries.remove(key);
        summaryBoundsDirty = true;
        regionRevisions.remove(key);
        summaryMissing.remove(key);
        touchTiles(key);
        droppedRegions++;
        message = translate("session_memory_discarded");
    }
    private void scheduleSave() {
        if (!diskWrites || closed || saveFailed || !saveQueued.compareAndSet(false, true)) return;
        try { ioWorker.execute(() -> { try { saveAll(); } finally { saveQueued.set(false); } }); }
        catch (RejectedExecutionException ex) { saveQueued.set(false); }
    }
    private SaveResult saveAll() {
        if (!diskWrites) return new SaveResult(true, 0, "");
        String error = "";
        List<Map.Entry<Key, RegionData>> entries;
        synchronized (lock) { entries = new ArrayList<>(regions.entrySet()); }
        for (Map.Entry<Key, RegionData> e : entries) {
            RegionData r = e.getValue(); RegionColumns.ChunkSnapshot[] chunkSnapshot; long savedRevision; Summary summary;
            synchronized (lock) {
                if (!r.dirty || r.sessionOnly || failed.contains(e.getKey()) || readOnly.contains(e.getKey())) continue;
                chunkSnapshot = r.columns.copyChunkSnapshots();
                savedRevision = r.revision;
                summary = summarize(r, savedRevision);
            }
            Path file = path(e.getKey());
            try {
                long[] savedEpoch = new long[1];
                TerrainFiles.replace(file, "region-", out -> TerrainFiles.writeRegionSnapshots(out, chunkSnapshot, summary.count()), move -> {
                    synchronized (diskIoLock) {
                        synchronized (lock) {
                            if (!diskWrites) { r.sessionOnly = true; throw new IOException(translate("disk_writes_disabled")); }
                        }
                        move.run();
                        renderTileCache.invalidateRegion(e.getKey());
                        synchronized (lock) {
                            boolean sameRevision = r.revision == savedRevision;
                            if (sameRevision) r.dirty = false;
                            summaries.put(e.getKey(), sameRevision ? summary : summarize(r, r.revision));
                            summaryBoundsDirty = true;
                            savedEpoch[0] = renderEpoch;
                            setAvailability(e.getKey(), r.columns.isEmpty() ? Availability.EMPTY : Availability.DATA);
                        }
                    }
                });
                boolean writeSum;
                synchronized (lock) { writeSum = diskWrites && !closed && r.revision == savedRevision && renderEpoch == savedEpoch[0]; }
                if (writeSum && Files.exists(file)) {
                    long expectedEpoch = savedEpoch[0];
                    writeSummaryIfValid(e.getKey(), summary, () -> diskWrites && !closed && r.revision == savedRevision && renderEpoch == expectedEpoch && Files.exists(file));
                    renderTileCache.invalidateRegion(e.getKey(), fileVersion(file), fileVersion(summaryPath(e.getKey())), summary.revision());
                }
            } catch (IOException | RuntimeException ex) { synchronized (lock) { r.dirty = true; if (diskWrites) { failed.add(e.getKey()); setAvailability(e.getKey(), Availability.FAILED); saveFailed = true; memoryPaused = true; } } error = translate("region_save_failed", file.getFileName().toString(), ex.getMessage()); }
        }
        synchronized (lock) { if (error.isEmpty() && !saveFailed) memoryPaused = false; evictRegions(); if (CpuBudget.usage().shrinkPending()) memoryPaused = true; }
        return pendingSaveResult(error);
    }
    public record SaveResult(boolean success, int pendingRegions, String error) { }
    private SaveResult pendingSaveResult(String error) {
        synchronized (lock) {
            int pending = 0; for (RegionData region : regions.values()) if (region.dirty && !region.sessionOnly) pending++;
            if (pending > 0 && error.isEmpty()) error = translate("partial_save");
            saveError = pending > 0 || !error.isEmpty() ? error : "";
            return new SaveResult(pending == 0 && error.isEmpty(), pending, saveError);
        }
    }
    /** Waits for queued work and reports whether all dirty regions were saved. */
    public SaveResult flushResult() { return flushResult(true); }
    private SaveResult flushResult(boolean drainRenderTiles) {
        if (closed) return pendingSaveResult(translate("engine_closed"));
        synchronized (lock) { for (var e : regions.entrySet()) if (e.getValue().dirty) failed.remove(e.getKey()); saveFailed = false; }
        try {
            sampleWorker.submit(() -> {}).get();
            worker.submit(() -> {}).get();
            return ioWorker.submit(() -> { if (drainRenderTiles) drainTileWrites(); return saveAll(); }).get();
        }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); return pendingSaveResult(translate("save_interrupted")); }
        catch (ExecutionException | RejectedExecutionException ex) { return pendingSaveResult(translate("save_failed", ex.getMessage())); }
    }
    public void flush() { flushResult(); }
    boolean isBackfillRegionComplete(String inst, String dim, int rx, int rz, long gen) {
        Key key;
        synchronized (lock) {
            if (gen != generation.get() || closed) return false;
            key = new Key(inst, dim, -1, layerHeight, rx, rz);
            RegionData region = regions.get(key);
            if (region != null) return region.columns.size() >= REGION * REGION;
            Summary cached = summaries.get(key);
            if (cached != null) return cached.count() >= REGION * REGION;
        }
        if (!diskWrites) return false;
        Path file = path(key);
        FileVersion fv = fileVersion(file);
        if (!fv.exists()) return false;
        try {
            Summary s = readCurrentSummary(key, fv);
            if (s != null) {
                synchronized (lock) { if (active(key, gen)) { summaries.put(key, s); summaryBoundsDirty = true; } }
                return s.count() >= REGION * REGION;
            }
        } catch (IOException ignored) { }
        return false;
    }
    boolean isBackfillChunkRecorded(String inst, String dim, int cx, int cz, long gen) {
        int rx = Math.floorDiv(cx, 32), rz = Math.floorDiv(cz, 32);
        int localIdx = Math.floorMod(cz, 32) * 32 + Math.floorMod(cx, 32);
        Key key;
        synchronized (lock) {
            if (gen != generation.get() || closed) return false;
            key = new Key(inst, dim, -1, layerHeight, rx, rz);
            RegionData region = regions.get(key);
            if (region != null) return hasChunkColumns(region, cx, cz);
            if (key.equals(backfillPresenceKey) && backfillPresenceBits != null) {
                return backfillPresenceBits.get(localIdx);
            }
        }
        if (!diskWrites || !Files.exists(path(key))) return false;
        RegionData loaded = loadNow(key, gen);
        if (loaded == null) return false;
        java.util.BitSet bits = new java.util.BitSet(1024);
        synchronized (lock) {
            if (gen != generation.get() || closed) return false;
            loaded.columns.fillPresentChunks(bits);
            backfillPresenceKey = key;
            backfillPresenceBits = bits;
        }
        return bits.get(localIdx);
    }
    private void clearBudgetCooldowns() {
        Iterator<Map.Entry<Key, Long>> it = loadRetryAt.entrySet().iterator();
        while (it.hasNext()) {
            Key k = it.next().getKey();
            AvailabilityStamp st = availability.get(k);
            if (st != null && st.state() == Availability.BUDGET) {
                it.remove();
                loadFailures.remove(k);
            }
        }
    }
    SaveResult flushBackfill() {
        if (closed) return pendingSaveResult(translate("engine_closed"));
        if (!diskWrites) {
            synchronized (lock) {
                evictRegions();
                clearBudgetCooldowns();
                if (!saveFailed) recheckMemory();
            }
            return new SaveResult(true, 0, "");
        }
        synchronized (lock) {
            if (saveFailed) return pendingSaveResult(saveError);
        }
        SaveResult res;
        try {
            res = ioWorker.submit(this::saveAll).get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return pendingSaveResult(translate("save_interrupted"));
        } catch (ExecutionException | RejectedExecutionException ex) {
            return pendingSaveResult(translate("save_failed", ex.getMessage()));
        }
        boolean hardFailure;
        synchronized (lock) {
            hardFailure = closed || saveFailed;
            if (!hardFailure) {
                clearBudgetCooldowns();
                if (memoryPaused) recheckMemory();
            }
        }
        return hardFailure ? res : new SaveResult(true, res.pendingRegions(), "");
    }
    Path path(Key k) { return TerrainLayout.regionFile(root, k.instance, k.dimension, k.layer, k.height, k.rx, k.rz); }
    private static String hash(String s) { return TerrainLayout.ownerHash(s); }
    private static int index(int x, int z) { return Math.floorMod(z, REGION) * REGION + Math.floorMod(x, REGION); }
    static long pack(int x, int z) { return (long)x << 32 | (z & 0xffffffffL); }

    public List<MapTile> tiles(double minX, double minZ, double maxX, double maxZ, double pixelsPerBlock, int layer) {
        return tiles(dimension, minX, minZ, maxX, maxZ, pixelsPerBlock, layer);
    }
    public List<MapTile> tilesForDimension(String dimension, double minX, double minZ, double maxX, double maxZ, double pixelsPerBlock, int layer) {
        return tiles(dimension, minX, minZ, maxX, maxZ, pixelsPerBlock, layer);
    }
    public List<MapTile> tiles(String dimension, double minX, double minZ, double maxX, double maxZ, double pixelsPerBlock, int layer) { return tiles(dimension, minX, minZ, maxX, maxZ, pixelsPerBlock, layer, defaultView()); }
    public List<MapTile> tiles(String dimension, double minX, double minZ, double maxX, double maxZ, double pixelsPerBlock, int layer, ViewRequest request) {
        Objects.requireNonNull(dimension); Objects.requireNonNull(request);
        if (closed || instance.isEmpty() || pixelsPerBlock <= 0 || !Double.isFinite(pixelsPerBlock) || !Double.isFinite(minX) || !Double.isFinite(minZ) || !Double.isFinite(maxX) || !Double.isFinite(maxZ)) return List.of();
        syncFlatRenderEpoch();
        uploadReady();
        if (minX < Integer.MIN_VALUE || maxX > Integer.MAX_VALUE || minZ < Integer.MIN_VALUE || maxZ > Integer.MAX_VALUE) return List.of();
        int lod = Math.max(0, Math.min(6, (int)Math.floor(Math.log(1 / pixelsPerBlock) / Math.log(2))));
        int size = TILE << lod;
        int x0 = (int)Math.floor(minX / size), x1 = (int)Math.floor(Math.nextDown(maxX) / size), z0 = (int)Math.floor(minZ / size), z1 = (int)Math.floor(Math.nextDown(maxZ) / size);
        long nx = (long)x1 - x0 + 1L, nz = (long)z1 - z0 + 1L;
        if (nx <= 0 || nz <= 0 || nx > 1024 || nz > 1024 || nx * nz > 1024) return List.of();
        List<MapTile> result = new ArrayList<>(), fallback = new ArrayList<>(); Set<TileKey> missingCoverage = new HashSet<>(); List<TileRequest> wanted = new ArrayList<>();
        ViewRequest slotRequest = request.cacheKey(lod);
        int countX = x1 - x0 + 1, countZ = z1 - z0 + 1, total = countX * countZ;
        TileKey[] keys = new TileKey[total];
        TextureEntry[] entries = new TextureEntry[total];
        long[] revs = new long[total];
        boolean[] empties = new boolean[total];
        int ki = 0;
        for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++, ki++) {
            TileKey key = new TileKey(dimension,layer,lod,x,z,slotRequest);
            keys[ki] = key;
            entries[ki] = textures.get(key);
        }
        synchronized (lock) {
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
                    || (entry.revision < rev || entry.draftColors && renderColorsReady(request))
                    && flatRefreshDue(key, entry.builtAt);
            if (stale) wanted.add(new TileRequest(key, rev, missing(entry)));
        }
        if (!missingCoverage.isEmpty()) addFallbacks(missingCoverage, fallback);
        // Missing tiles before stale ones, each nearest the player first (the view centre when the player is off-screen).
        double fx = focusX, fz = focusZ;
        if (!Double.isFinite(fx) || fx < minX || fx > maxX || fz < minZ || fz > maxZ) { fx = (minX + maxX) / 2; fz = (minZ + maxZ) / 2; }
        double cx = fx, cz = fz;
        wanted.sort(Comparator.comparing((TileRequest t) -> !t.missing).thenComparingDouble(t -> Math.hypot((t.key.x + .5) * size - cx, (t.key.z + .5) * size - cz)));
        for (TileRequest t : wanted) requestTile(t.key, request, t.revision);
        lastTileQuery = new TileQuery(lod, (x1 - x0 + 1) * (z1 - z0 + 1), result.size(), fallback.size());
        lastQueryHadWanted = !wanted.isEmpty();
        fallback.addAll(result); return List.copyOf(fallback);
    }

    private void addFallbacks(Set<TileKey> missingCoverage, List<MapTile> fallback) {
        if (textures.isEmpty()) return;
        int lod = missingCoverage.iterator().next().lod;
        Set<TileKey> subdivide = new HashSet<>();
        for (TileKey key : textures.keySet()) markFallbackAncestors(key, lod, missingCoverage, subdivide);
        Map<TileKey, TileKey> sources = new HashMap<>(missingCoverage.size() * 2);
        Set<TileKey> candidateEmpty = new HashSet<>();
        for (TileKey key : missingCoverage) {
            for (int level = lod + 1; level <= 6; level++) candidateEmpty.add(ancestor(key, level));
            if (subdivide.contains(key)) collectCandidateEmpty(key, subdivide, candidateEmpty);
        }
        Set<TileKey> empty = new HashSet<>();
        synchronized (lock) {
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
        int level = area.lod - 1;
        for (int dz = 0; dz < 2; dz++) for (int dx = 0; dx < 2; dx++) {
            TileKey child = new TileKey(area.dimension, area.layer, level, area.x * 2 + dx, area.z * 2 + dz, area.request);
            out.add(child);
            if (subdivide.contains(child)) collectCandidateEmpty(child, subdivide, out);
        }
    }

    private static void markFallbackAncestors(TileKey key, int lod, Set<TileKey> missing, Set<TileKey> subdivide) {
        if (key.lod >= lod || !missing.contains(ancestor(key, lod))) return;
        for (int level = key.lod + 1; level <= lod; level++) subdivide.add(ancestor(key, level));
    }

    private void collectFallback(TileKey area, TileKey source, Set<TileKey> subdivide, Set<TileKey> empty, List<MapTile> result) {
        if (empty.contains(area)) return;
        if (textures.containsKey(area)) source = area;
        if (subdivide.contains(area)) {
            int level = area.lod - 1;
            for (int dz = 0; dz < 2; dz++) for (int dx = 0; dx < 2; dx++)
                collectFallback(new TileKey(area.dimension, area.layer, level, area.x * 2 + dx, area.z * 2 + dz, area.request), source, subdivide, empty, result);
        } else if (source != null) {
            TextureEntry entry = textures.get(source);
            int size = TILE << area.lod, sourceSize = TILE << source.lod;
            result.add(new MapTile(entry.id, area.x * size, area.z * size, size, entry.uploadedContentRevision, entry.change,
                    source.x * sourceSize, source.z * sourceSize, sourceSize));
        }
    }

    private static TileKey ancestor(TileKey key, int lod) {
        int factor = 1 << (lod - key.lod);
        return new TileKey(key.dimension, key.layer, lod, Math.floorDiv(key.x, factor), Math.floorDiv(key.z, factor), key.request);
    }

    private static MapTile mapTile(TileKey key, TextureEntry entry) {
        int size = TILE << key.lod;
        return new MapTile(entry.id, key.x * size, key.z * size, size, entry.uploadedContentRevision, entry.change);
    }
    /** Last visible-tile query: requested LOD, visible tile count, exact hits, cached fallbacks drawn. */
    public record TileQuery(int lod, int visible, int hits, int fallbacks) { }
    /** Cumulative tile work since startup; diagnostics only. */
    public record TileStats(long requested, long built, long createdTextures, long updatedTextures, long released, int textures, int pins, long regionTouches, long colorInvalidations, TileQuery last) { }
    private volatile TileQuery lastTileQuery = new TileQuery(0, 0, 0, 0);
    private volatile boolean lastQueryHadWanted;
    private final java.util.concurrent.atomic.AtomicLong tilesRequested = new java.util.concurrent.atomic.AtomicLong(), tilesBuilt = new java.util.concurrent.atomic.AtomicLong();
    private long texturesCreated, texturesUpdated, texturesReleased;
    public TileStats tileStats() {
        long touches, invalidations;
        synchronized (lock) { touches = regionTouches; invalidations = colorInvalidations; }
        return new TileStats(tilesRequested.get(), tilesBuilt.get(), texturesCreated, texturesUpdated, texturesReleased,
                textures.size(), textures.values().stream().mapToInt(e -> e.pins).sum(), touches, invalidations, lastTileQuery);
    }
    private record TileRequest(TileKey key, long revision, boolean missing) { }
    private static boolean missing(TextureEntry entry) { return entry == null; }
    private boolean flatRefreshDue(TileKey key, long builtAt) {
        int size = TILE << key.lod, x = key.x * size, z = key.z * size;
        return System.nanoTime() - builtAt >= Math.max(500_000_000L << key.lod, renderRefreshNanos(key.dimension, x, z, x + size - 1, z + size - 1));
    }
    private TileSource flatTileSource(TileKey key) {
        int size = TILE << key.lod, x = key.x * size, z = key.z * size;
        boolean neighbours = key.request.shading() || key.request.contours();
        return renderTileSource("flat", key.dimension, key.layer, key.request.toString(), key.request, key.lod, key.x, key.z,
                neighbours && x > Integer.MIN_VALUE ? x - 1 : x, neighbours && z > Integer.MIN_VALUE ? z - 1 : z, x + size - 1, z + size - 1);
    }
    private void deferTile(TileKey key) {
        synchronized (lock) {
            if (!tileRetryAt.containsKey(key) && tileRetryAt.size() >= 4096) tileRetryAt.remove(tileRetryAt.keySet().iterator().next());
            tileRetryAt.put(key, System.nanoTime() + 1_000_000_000L);
        }
    }
    private int loadShadingNeighbour(Key key, long gen) {
        if (!Files.exists(path(key)) || loadNow(key, gen) != null) return 1;
        // Preserve unsupported files and avoid failing an entire tile when a border neighbour does not fit in a tight CPU budget.
        synchronized (lock) {
            if (!active(key, gen)) return 0;
            if (readOnly.contains(key)) return 1;
            AvailabilityStamp st = availability.get(key);
            return st != null && st.state() == Availability.BUDGET ? 2 : 0;
        }
    }
    private boolean tileBlockedByLoadFault(TileKey tile) {
        int size = TILE << tile.lod, startX = tile.x * size, startZ = tile.z * size;
        int minRx = Math.floorDiv(startX, REGION), maxRx = Math.floorDiv(startX + size - 1, REGION);
        int minRz = Math.floorDiv(startZ, REGION), maxRz = Math.floorDiv(startZ + size - 1, REGION);
        for (Key k : loadFaults.keySet()) {
            boolean neighbours = tile.request.shading() || tile.request.contours();
            boolean insideX = k.rx >= minRx && k.rx <= maxRx, insideZ = k.rz >= minRz && k.rz <= maxRz;
            if (k.instance.equals(instance) && k.dimension.equals(tile.dimension) && k.layer == tile.layer && k.height == layerHeight
                    && ((insideX && insideZ) || (neighbours && ((insideX && k.rz == minRz - 1) || (insideZ && k.rx == minRx - 1))))) return true;
        }
        return false;
    }
    private void queueRenderTileWrite(TileKey key, long buildRevision, TileSource source, int[] pixels, boolean current) {
        renderTileCache.queueWrite(key, buildRevision, source, pixels, null, current);
    }
    private void queueRenderTileWrite(TileKey key, long buildRevision, TileSource source, int[] pixels, byte[] lightMap, boolean current) {
        renderTileCache.queueWrite(key, buildRevision, source, pixels, lightMap, current);
    }
    private void drainTileWrites() {
        renderTileCache.drainWrites();
    }
    private void cacheFlatTile(TileKey key, long revision, long epoch, long colorStampValue, int lightingLevel, int[] pixels, boolean any, boolean draftColors, long[] subStamps) {
        cacheFlatTile(key, revision, epoch, colorStampValue, lightingLevel, pixels, any, draftColors, subStamps, null);
    }
    private void cacheFlatTile(TileKey key, long revision, long epoch, long colorStampValue, int lightingLevel, int[] pixels, boolean any, boolean draftColors, long[] subStamps, byte[] lightMap) {
        flatPixelMeta.put(key, new FlatTileMeta(revision, epoch, colorStampValue, lightingLevel, any, draftColors, subStamps, lightMap));
        if (any && pixels.length == TILE * TILE) {
            flatPixels.put(key, pixels);
            flatPixels.trimTo((int) Math.max(16, Math.min(256, cpuBudget / (4L * TILE * TILE * 4L))));
        } else flatPixels.remove(key);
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
    private static final int LIGHTING_RELIGHTABLE = -2;

    private record BuiltFlatTile(int[] pixels, byte[] lightMap, boolean any, boolean degraded, boolean draft, boolean partial, long[] subStamps) { }

    private static boolean usesRelightableCache(ViewRequest request) {
        return request != null && "color".equals(request.mode()) && request.lightingLevel() >= 0;
    }

    private boolean colorChunkBatch(ChunkBatchSnapshot batch, Key k, int startX, int startZ,
                                    ViewRequest renderRequest, boolean relightable, boolean surface,
                                    int[] pixels, byte[] lightMap) {
        int[] range = dimensionHeightRange(k.dimension);
        int minY = range[0], maxY = range[1];
        boolean openSky = isOpenSkyDimension(k.dimension);
        boolean[] any = new boolean[1];
        for (RegionColumns.ChunkSnapshot chunk : batch.body) {
            if (chunk == null) continue;
            chunk.forEach(c -> {
                int px = c.x() - startX, pz = c.z() - startZ;
                if (px < 0 || pz < 0 || px >= TILE || pz >= TILE) return;
                int off = pz * TILE + px;
                if (relightable) {
                    pixels[off] = blockColors.colorUnlit(c, k.layer, k.height, renderRequest, batch.neighbors, minY, maxY);
                    lightMap[off] = MapColumn.packLightByte(effectiveSurfaceLight(c.light(), k.layer, openSky), surface);
                } else {
                    MapColumn litCol = withEffectiveLight(c, k.layer, openSky);
                    pixels[off] = blockColors.color(litCol, k.layer, k.height, renderRequest, batch.neighbors, minY, maxY);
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
            synchronized (lock) { current = buildRevision == tileStamp(key); }
            boolean canWrite = (relightable || isDiskCanonicalLighting(key.dimension, renderRequest.lightingLevel()))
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
        if (gen != generation.get() || epoch != terrainEpoch()) return null;
        synchronized (lock) {
            if (tileBlockedByLoadFault(key)) return null;
        }
        if (key.lod == 0) {
            return buildLod0FlatTile(key, renderRequest, inst, height, gen, epoch, currentColorStamp, draftColors, relightable, persistDisk, coldBudget);
        }
        return buildPyramidFlatTile(key, renderRequest, inst, height, gen, epoch, currentColorStamp, draftColors, relightable, persistDisk, coldBudget);
    }

    private BuiltFlatTile buildLod0FlatTile(TileKey key, ViewRequest renderRequest, String inst, int height,
                                            long gen, long epoch, long currentColorStamp, boolean draftColors,
                                            boolean relightable, boolean persistDisk, int[] coldBudget) {
        long pendingBefore = blockColors.pendingHitCount();
        long buildRevision;
        synchronized (lock) { buildRevision = tileStamp(key); }
        TileSource source = flatTileSource(key);
        int startX = key.x * TILE, startZ = key.z * TILE;
        int rx = key.x, rz = key.z;
        boolean needsNeighbours = renderRequest.shading() || renderRequest.contours();
        Key k = new Key(inst, key.dimension, key.layer, height, rx, rz);
        Key northKey = needsNeighbours ? new Key(inst, key.dimension, key.layer, height, rx, rz - 1) : null;
        Key westKey = needsNeighbours ? new Key(inst, key.dimension, key.layer, height, rx - 1, rz) : null;
        int[] pixels = null;
        byte[] lightMap = null;
        boolean any = false;
        boolean neighbourDegraded = false;
        long[] subStamps = null;
        setTilePins(k, northKey, westKey);
        try {
            RegionData r;
            synchronized (lock) { r = regions.get(k); }
            if (r == null && Files.exists(path(k))) {
                r = loadNow(k, gen);
                if (r == null) { deferTile(key); return null; }
            } else if (r == null && key.layer < 0 && recording) {
                backfill.requestRegionPreview(inst, key.dimension, rx, rz, gen);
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
                synchronized (lock) {
                    RegionData north = needsNeighbours ? regions.get(northKey) : null;
                    RegionData west = needsNeighbours ? regions.get(westKey) : null;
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
                        synchronized (lock) { any = !region.columns.isEmpty(); }
                    } else {
                        pixels = Arrays.copyOf(prevPixels, TILE * TILE);
                        lightMap = relightable ? Arrays.copyOf(prevMeta.lightMap, TILE * TILE) : null;
                        boolean surface = k.layer < 0;
                        for (int sz = 0; sz < 8; sz++) {
                            for (int sx = 0; sx < 8; sx++) {
                                int subIdx = sz * 8 + sx;
                                if (currentSubStamps[subIdx] == prevMeta.subStamps[subIdx]) {
                                    subTilesSkipped.incrementAndGet();
                                    continue;
                                }
                                if (gen != generation.get() || source.epoch() != terrainEpoch()) return null;
                                subTilesRecolored.incrementAndGet();
                                int baseX = sx * 64, baseZ = sz * 64;
                                for (int z = baseZ; z < baseZ + 64; z++) {
                                    Arrays.fill(pixels, z * TILE + baseX, z * TILE + baseX + 64, 0);
                                    if (lightMap != null) Arrays.fill(lightMap, z * TILE + baseX, z * TILE + baseX + 64, (byte) 0);
                                }
                                ChunkBatchSnapshot batch;
                                synchronized (lock) {
                                    RegionData north = needsNeighbours ? regions.get(northKey) : null;
                                    RegionData west = needsNeighbours ? regions.get(westKey) : null;
                                    batch = ChunkBatchSnapshot.capture(k, region, north, west,
                                            sx * 4, sx * 4 + 3, sz * 4, sz * 4 + 3, needsNeighbours);
                                }
                                if (batch == null) continue;
                                colorChunkBatch(batch, k, startX, startZ, renderRequest, relightable, surface, pixels, lightMap);
                            }
                        }
                        synchronized (lock) { any = !region.columns.isEmpty(); }
                    }
                } else {
                    pixels = new int[TILE * TILE];
                    lightMap = relightable ? new byte[TILE * TILE] : null;
                    subTilesRecolored.addAndGet(64);
                    boolean surface = k.layer < 0;
                    for (int chunkStart = 0; chunkStart < 1024; chunkStart += 16) {
                        if (gen != generation.get() || source.epoch() != terrainEpoch()) return null;
                        int cz = chunkStart / 32, cx0 = chunkStart % 32, cx1 = cx0 + 15;
                        ChunkBatchSnapshot batch;
                        synchronized (lock) {
                            RegionData north = needsNeighbours ? regions.get(northKey) : null;
                            RegionData west = needsNeighbours ? regions.get(westKey) : null;
                            batch = ChunkBatchSnapshot.capture(k, region, north, west, cx0, cx1, cz, cz, needsNeighbours);
                        }
                        if (batch != null && colorChunkBatch(batch, k, startX, startZ, renderRequest, relightable, surface, pixels, lightMap)) {
                            any = true;
                        }
                    }
                }
            }
        } finally {
            clearTilePinsAndEvict();
        }
        boolean effectiveDraft = draftColors || blockColors.pendingHitCount() != pendingBefore;
        return finalizeBuiltFlatTile(key, buildRevision, currentColorStamp, renderRequest, relightable, persistDisk,
                pixels, lightMap, any, neighbourDegraded, effectiveDraft, subStamps);
    }

    private BuiltFlatTile buildPyramidFlatTile(TileKey key, ViewRequest renderRequest, String inst, int height,
                                               long gen, long epoch, long currentColorStamp, boolean draftColors,
                                               boolean relightable, boolean persistDisk, int[] coldBudget) {
        if (key.lod <= 0 || key.lod > MAX_LOD) return null;
        long buildRevision;
        synchronized (lock) {
            if (gen != generation.get() || epoch != terrainEpoch()) return null;
            buildRevision = tileStamp(key);
        }
        int[] pixels = null;
        byte[] lightMap = null;
        boolean any = false;
        boolean anyDegraded = false;
        boolean anyDraft = draftColors;
        boolean anyPartial = false;
        boolean opaque = renderRequest.opaqueCoverage();
        ViewRequest childSlotRequest = renderRequest.cacheKey(key.lod - 1);
        for (int cz = 0; cz < 2; cz++) {
            for (int cx = 0; cx < 2; cx++) {
                if (gen != generation.get() || epoch != terrainEpoch()) return null;
                TileKey childKey = new TileKey(key.dimension, key.layer, key.lod - 1, key.x * 2 + cx, key.z * 2 + cz, childSlotRequest);
                long childStamp;
                synchronized (lock) {
                    if (gen != generation.get() || epoch != terrainEpoch()) return null;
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
                    var raw = renderTileCache.readRenderTileRaw(childSource, false);
                    if (raw != null && raw.current()) {
                        if (raw.pixels().length == 0) {
                            childPixels = EMPTY_PIXELS;
                            cacheFlatTile(childKey, childStamp, epoch, currentColorStamp,
                                    relightable ? LIGHTING_RELIGHTABLE : renderRequest.lightingLevel(), EMPTY_PIXELS, false, false, null, null);
                        } else if (relightable && raw.lightMap() != null) {
                            childPixels = raw.pixels();
                            childLights = raw.lightMap();
                            childAny = true;
                        } else if (!relightable && isDiskCanonicalLighting(key.dimension, renderRequest.lightingLevel())) {
                            childPixels = raw.lightMap() != null
                                    ? BlockColors.relightPixels(raw.pixels(), raw.lightMap(), childKey.layer < 0,
                                            canonicalLightingLevel(key.dimension, 15))
                                    : raw.pixels();
                            childAny = true;
                        }
                    }
                }

                // 3. Fast empty check via DirIndex + in-memory regions.
                if (childPixels == null) {
                    int childSize = TILE << childKey.lod;
                    int cMinX = childKey.x * childSize, cMinZ = childKey.z * childSize;
                    if (!renderTileCache.hasAnyRegionInFootprint(inst, childKey.dimension, childKey.layer, height,
                            cMinX, cMinZ, cMinX + childSize - 1, cMinZ + childSize - 1)) {
                        childPixels = EMPTY_PIXELS;
                    }
                }

                // 4. Recursively build the missing child one quadrant at a time, yielding cooperatively when cold budget is spent.
                if (childPixels == null) {
                    if (key.lod >= 2 && coldBudget != null && coldBudget[0] <= 0) {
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
            return new ChunkBatchSnapshot(k.rx * REGION + cx0 * 16, k.rz * REGION + cz0 * 16, w, h, body, northStrip, westStrip);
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

    private void requestTile(TileKey key, long rev) {
        TileKey slotKey = key.request == null ? key : new TileKey(key.dimension, key.layer, key.lod, key.x, key.z, key.request.cacheKey(key.lod));
        requestTile(slotKey, key.request, rev);
    }
    private void requestTile(TileKey key, ViewRequest renderRequest, long rev) {
        boolean readDisk, coldRead, canonicalLighting, relightable;
        long epoch;
        synchronized (lock) {
            refreshLoadFaults();
            TileFault fault = tileFaults.get(key);
            if (fault != null && fault.generation() == generation.get() && fault.revision() == rev) return;
            tileFaults.remove(key);
            if (renderRequest != null) {
                for (TilePixels result : readyTiles) if (result.key.equals(key) && result.lightingLevel == renderRequest.lightingLevel()) return;
            }
            if (coolingDown(tileRetryAt, key, System.nanoTime()) || pendingTiles.size() + readyTiles.size() >= 8 || !pendingTiles.add(key)) return;
            tileRetryAt.remove(key);
            canonicalLighting = renderRequest != null && isDiskCanonicalLighting(key.dimension, renderRequest.lightingLevel());
            relightable = usesRelightableCache(renderRequest);
            TextureEntry resident = textures.get(key);
            coldRead = resident == null && !emptyTiles.containsKey(key);
            boolean lightingRestore = relightable && resident != null && resident.lightingLevel != renderRequest.lightingLevel();
            readDisk = coldRead || lightingRestore;
            epoch = terrainEpoch();
        }
        long gen = generation.get(); String inst = instance, dim = key.dimension; int height = layerHeight;
        tilesRequested.incrementAndGet();
        worker.execute(() -> {
            try {
                TileSource source = flatTileSource(key);
                if (source.epoch() != epoch) return;
                if (gen != generation.get() || source.epoch() != terrainEpoch()) return;
                long buildRevision, currentColorStamp;
                synchronized (lock) { buildRevision = tileStamp(key); currentColorStamp = colorStamp; }
                boolean draftColors = !renderColorsReady(renderRequest);

                // Fast RAM relight path: 0 region loads, 0 disk I/O for day/dusk/night changes.
                if (relightable) {
                    FlatTileMeta meta = flatPixelMeta.get(key);
                    if (isFlatMetaReusable(meta, source.epoch(), buildRevision, currentColorStamp, renderRequest, draftColors, true)) {
                        int[] basePx = meta.any ? flatPixels.get(key) : EMPTY_PIXELS;
                        if (basePx != null && (!meta.any || basePx.length == TILE * TILE)) {
                            int[] relit = meta.any
                                    ? BlockColors.relightPixels(basePx, meta.lightMap, key.layer < 0, renderRequest.lightingLevel())
                                    : EMPTY_PIXELS;
                            DynamicMapTexture.PreparedTile prepared = coldRead && meta.any ? prepareTileSafe(relit) : null;
                            synchronized (lock) {
                                if (gen == generation.get() && source.epoch() == terrainEpoch()) {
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
                    var raw = renderTileCache.readRenderTileRaw(source, false);
                    if (raw != null && raw.current()) {
                        boolean anyCached = raw.pixels().length != 0;
                        if (relightable && (!anyCached || raw.lightMap() != null)) {
                            cacheFlatTile(key, buildRevision, source.epoch(), currentColorStamp, LIGHTING_RELIGHTABLE, raw.pixels(), anyCached, false, null, raw.lightMap());
                            int[] relit = anyCached
                                    ? BlockColors.relightPixels(raw.pixels(), raw.lightMap(), key.layer < 0, renderRequest.lightingLevel())
                                    : EMPTY_PIXELS;
                            DynamicMapTexture.PreparedTile prepared = coldRead && anyCached ? prepareTileSafe(relit) : null;
                            synchronized (lock) {
                                if (gen == generation.get() && source.epoch() == terrainEpoch())
                                    readyTiles.add(new TilePixels(key, relit, buildRevision, gen, anyCached, false, source, false, renderRequest.lightingLevel(), prepared));
                            }
                            return;
                        }
                        int[] display = anyCached && raw.lightMap() != null
                                ? BlockColors.relightPixels(raw.pixels(), raw.lightMap(), key.layer < 0, canonicalLightingLevel(key.dimension, renderRequest.lightingLevel()))
                                : raw.pixels();
                        int restoredLighting = canonicalLighting ? renderRequest.lightingLevel() : canonicalLightingLevel(key.dimension, renderRequest.lightingLevel());
                        boolean needsRefresh = !canonicalLighting;
                        if (!relightable || !anyCached) {
                            cacheFlatTile(key, buildRevision, source.epoch(), currentColorStamp, restoredLighting,
                                    raw.pixels(), anyCached, false, null, raw.lightMap());
                        }
                        DynamicMapTexture.PreparedTile prepared = coldRead && anyCached ? prepareTileSafe(display) : null;
                        synchronized (lock) {
                            if (gen == generation.get() && source.epoch() == terrainEpoch())
                                readyTiles.add(new TilePixels(key, display, buildRevision, gen, anyCached, needsRefresh, source, false, restoredLighting, prepared));
                        }
                        return;
                    }
                }

                int[] coldBudget = new int[]{8};
                BuiltFlatTile built = buildFlatTileData(key, renderRequest, inst, height, gen, epoch, currentColorStamp, draftColors, relightable, true, coldBudget);
                if (built == null || (built.partial() && !built.any())) return;
                int[] outputPixels = (relightable && built.any())
                        ? BlockColors.relightPixels(built.pixels(), built.lightMap(), key.layer < 0, renderRequest.lightingLevel())
                        : built.pixels();
                DynamicMapTexture.PreparedTile prepared = coldRead && built.any() ? prepareTileSafe(outputPixels) : null;
                synchronized (lock) {
                    if (gen == generation.get() && source.epoch() == terrainEpoch()) {
                        readyTiles.add(new TilePixels(key, outputPixels, buildRevision, gen, built.any(), built.partial(), source, built.draft(), renderRequest.lightingLevel(), prepared));
                        tilesBuilt.incrementAndGet();
                    }
                    evictRegions();
                }
            } catch (RuntimeException ex) {
                LOG.error("Terrain tile build failed for {}", key, ex);
                synchronized (lock) { if (gen == generation.get() && epoch == terrainEpoch()) { tileFaults.put(key, new TileFault(gen, rev)); message = translate("tile_build_failed", key.dimension(), key.x(), key.z(), ex.getMessage()); } }
            }
            finally { synchronized (lock) { if (gen == generation.get() && epoch == terrainEpoch()) pendingTiles.remove(key); } }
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
    private void uploadReady() {
        GpuBudget.setLimit(gpuBudget);
        long deadline = System.nanoTime() + 1_500_000L; int bytes = 0;
        List<TilePixels> deferred = null;
        try {
            for (int count = 0, polled = 0; count < 6 && polled < 24 && bytes < (6 << 20) && (count == 0 || System.nanoTime() < deadline); polled++) {
                TilePixels p = readyTiles.poll(); if (p == null) break;
                if (p.generation != generation.get() || p.source.epoch() != terrainEpoch()) continue;
                TextureEntry old = textures.get(p.key);
                if (old != null && old.pins > 0) { if (deferred == null) deferred = new ArrayList<>(4); deferred.add(p); continue; }
                if (old != null && old.lightingLevel == p.lightingLevel && p.revision < old.revision) continue;
                count++;
                if (!p.any) {
                    synchronized (lock) {
                        if (p.revision != tileStamp(p.key)) continue;
                        emptyTiles.put(p.key, p.revision);
                    }
                    if (old != null) releaseTexture(p.key, old); continue;
                }
            synchronized (lock) { emptyTiles.remove(p.key); }
            if (old == null) {
                Object account = new Object(); TileKey key = p.key;
                GpuBudget.register(account, 1, () -> {
                    TextureEntry victim = textures.get(key);
                    if (victim != null && victim.account == account) releaseTexture(key, victim);
                    else GpuBudget.release(account);
                });
                if (!GpuBudget.reserve(account, DynamicMapTexture.estimatedGpuBytes(TILE, TILE, true))) { GpuBudget.release(account); deferTile(key); continue; }
                Identifier id = Identifier.fromNamespaceAndPath("yangworldmap", "tile/g" + p.generation + "/d" + hash(p.key.dimension) + "/v" + hash(p.key.request.toString()) + "/l" + signed(p.key.layer) + "/" + p.key.lod + "/" + signed(p.key.x) + "_" + signed(p.key.z));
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
                TextureEntry entry = new TextureEntry(id,p.revision,++uploadedContentSequence,texture,account);
                entry.needsRefresh = p.needsRefresh; entry.draftColors = p.draftColors; entry.lightingLevel = p.lightingLevel;
                textures.put(p.key,entry); textureAccounts.put(id,entry); bytes += TILE*TILE*4; texturesCreated++;
            } else {
                texturesUpdated++;
                if (old.texture.pixels() == null) { releaseTexture(p.key, old); continue; }
                int[] dirty = old.texture.updatePixelsDiff(p.pixels, TILE, TILE);
                if (dirty != null) {
                    int width = dirty[2] - dirty[0] + 1, height = dirty[3] - dirty[1] + 1;
                    old.change = new MapTile.Change(old.uploadedContentRevision, dirty[0], dirty[1], dirty[2] + 1, dirty[3] + 1, TILE, TILE);
                    old.uploadedContentRevision = ++uploadedContentSequence;
                    bytes += width * height * 4;
                }
                old.revision = p.revision; old.builtAt = System.nanoTime(); old.needsRefresh = p.needsRefresh; old.draftColors = p.draftColors; old.lightingLevel = p.lightingLevel;
            }
        }
        } finally { if (deferred != null) readyTiles.addAll(deferred); }
    }
    /** Pin returned tiles until the renderer has finished using the submitted draw commands. */
    public void pinTiles(List<MapTile> tiles) {
        for (MapTile tile : tiles) { TextureEntry entry = textureAccounts.get(tile.texture()); if (entry != null) { entry.pins++; GpuBudget.pin(entry.account); } }
    }
    /** Release one matching pin for each tile passed to pinTiles. */
    public void unpinTiles(List<MapTile> tiles) {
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
    private void releaseTexture(TileKey key, TextureEntry entry) { texturesReleased++;
        textures.remove(key); textureAccounts.remove(entry.id); DynamicMapTexture.release(entry.id); GpuBudget.release(entry.account);
    }
    private static String signed(int n) { return n < 0 ? "n" + -(long)n : "p" + n; }
    /** Called on the client thread after resource reload. */
    public void refreshColors() {
        StringBuilder sources = new StringBuilder();
        try (var packs = Minecraft.getInstance().getResourceManager().listPacks()) {
            packs.forEachOrdered(pack -> sources.append(pack.packId()).append('\n'));
        }
        String packs = sources.toString();
        blockColors.reset(packs);
        synchronized (lock) {
            renderPackKey = packs;
            renderEpoch++;
            revision++;
            colorStamp = ++contentStamp;
            colorInvalidations++;
        }
    }
    private void invalidateColors() { synchronized (lock) { revision++; colorStamp = ++contentStamp; colorInvalidations++; } }
    private void releaseTextures() {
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
    private void forceReleaseAllTextures() {
        textures.clear();
        for (TextureEntry e : List.copyOf(textureAccounts.values())) {
            texturesReleased++;
            DynamicMapTexture.release(e.id);
            GpuBudget.release(e.account);
        }
        textureAccounts.clear();
    }

    private void syncFlatRenderEpoch() {
        long epoch = renderEpoch;
        if (flatRenderEpoch == epoch) return;
        clearFlatTileState();
        releaseTextures();
        flatRenderEpoch = epoch;
    }
    public CpuBudget.Usage cpuBudgetUsage() { return CpuBudget.usage(); }
    public String status() { synchronized (lock) { BackfillProgress p = backfillProgress(); var budget = cpuBudgetUsage(); return message + (saveError.isEmpty() ? "" : translate("status_separator") + saveError) + (recording ? "" : translate("status_recording_paused")) + (diskWrites ? "" : translate("status_disk_writes_disabled")) + (memoryPaused ? translate("status_memory_paused") : "") + (budget.shrinkPending() ? translate("status_budget_pending", budget.usedBytes(), budget.requestedLimitBytes(), budget.effectiveLimitBytes()) : "") + translate("status_counts", droppedRegions, missedChunks, dirtyChunks.size(), unloadedChunks.size(), MAX_UNLOADED, failed.size(), readOnly.size()) + (p.running() ? translate("status_backfill", p.completed(), p.total()) : ""); } }
    /** Clears the active instance only. An unknown identity never means all instances. */
    public void clearCache() { clearCache(instance); }
    private void cancelExport() { exporter.cancel(); }
    public void clearCache(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) { message = translate("clear_identity_pending"); return; }
        cancelBackfill(); cancelExport();
        if (!flushResult().success()) return;
        boolean current = instanceId.equals(instance);
        if (current) {
            clearFlatPixelCache(); clearPendingTileWrites();
            synchronized (lock) { nextGeneration(); regions.clear(); availability.clear(); summaries.clear(); summaryBounds.clear(); summaryBoundsDirty = false; summaryMissing.clear(); summaryLoading.clear(); regionRevisions.clear(); unloadedChunks.clear(); deferredChunks.clear(); chunkFailures.clear(); samplingChunks.clear(); tileRetryAt.clear(); failed.clear(); readOnly.clear(); loading.clear(); pendingTiles.clear(); emptyTiles.clear(); tileStamps.clear(); evictedDimStamps.clear(); clearBackfillPresence(); colorStamp = ++contentStamp; dirtyChunks.clear(); enqueueLoaded(); revision++; publishTerrain(); }
            releaseTextures(); readyTiles.clear(); sampler.clearSnapshotBuilder();
        }
        Path terrain = TerrainLayout.terrainOwnerDir(root, instanceId);
        try {
            if (Files.exists(terrain)) try (var walk = Files.walk(terrain)) {
                for (Path p : walk.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().endsWith(".ywm")).toList()) {
                    try {
                        if (TerrainFiles.hasCurrentHeader(p)) {
                            Files.deleteIfExists(p);
                            String base = p.getFileName().toString().substring(0, p.getFileName().toString().length() - 4);
                            try (DirectoryStream<Path> sidecars = Files.newDirectoryStream(p.getParent(), base + ".h*.summary")) { for (Path sidecar : sidecars) Files.deleteIfExists(sidecar); }
                        }
                    } catch (EOFException ignored) { /* Preserve unrecognized data. */ }
                }
            }
        } catch (IOException ex) { message = translate("clear_failed", ex.getMessage()); }
        try { RenderTileFiles.clear(renderCache(instanceId)); }
        catch (IOException ex) { LOG.debug("Could not clear render tiles for {}", instanceId, ex); }
    }
    public record ExportProgress(boolean running, long completed, long total) { }
    public record ExportMarker(double x, double z, String label, int color) { }
    public record ExportArea(int minX, int minZ, int maxX, int maxZ, String label, int color) { }
    public record ExportPolyline(List<double[]> points, int color, float width) {
        public ExportPolyline {
            points = points == null ? List.of()
                    : points.stream().filter(p -> p != null && p.length >= 2).map(p -> new double[]{p[0], p[1]}).toList();
        }
    }
    public record ExportOptions(ViewRequest view, boolean chunkGrid, boolean regionGrid,
                                List<ExportMarker> waypoints, List<ExportArea> claims, List<ExportPolyline> polylines,
                                int blocksPerPixel) {
        public static final ExportOptions PLAIN = new ExportOptions(null, false, false, List.of(), List.of(), List.of(), 1);
        public ExportOptions(ViewRequest view, boolean chunkGrid, boolean regionGrid,
                             List<ExportMarker> waypoints, List<ExportArea> claims, List<ExportPolyline> polylines) {
            this(view, chunkGrid, regionGrid, waypoints, claims, polylines, 1);
        }
        public ExportOptions {
            waypoints = waypoints == null ? List.of() : List.copyOf(waypoints);
            claims = claims == null ? List.of() : List.copyOf(claims);
            polylines = polylines == null ? List.of() : List.copyOf(polylines);
            blocksPerPixel = normalizeExportScale(blocksPerPixel);
        }
    }
    public static final long MAX_EXPORT_PIXELS = 64_000_000L;
    public static int normalizeExportScale(int scale) {
        if (scale <= 1) return 1;
        if (scale <= 2) return 2;
        if (scale <= 4) return 4;
        return 8;
    }
    public ExportProgress exportProgress() { return exporter.progress(); }
    /** Inclusive horizontal block bounds covering recorded non-empty regions for the given dimension and layer, or null when empty. */
    public int[] recordedHorizontalBounds(String dim, int layer) { return exporter.recordedHorizontalBounds(dim, layer); }
    /** Async version of {@link #recordedHorizontalBounds(String, int)} running on the background I/O thread. */
    public CompletableFuture<int[]> recordedHorizontalBoundsAsync(String dim, int layer) { return exporter.recordedHorizontalBoundsAsync(dim, layer); }
    /** Exports recorded pixels asynchronously. Bounds are inclusive; progress counts processed block columns. */
    public CompletableFuture<Path> exportRegion(Path output, int layer, int minX, int minZ, int maxX, int maxZ) {
        return exportRegion(output, layer, minX, minZ, maxX, maxZ, ExportOptions.PLAIN);
    }
    /** Exports recorded pixels plus optional view styling and vector overlays asynchronously. */
    public CompletableFuture<Path> exportRegion(Path output, int layer, int minX, int minZ, int maxX, int maxZ, ExportOptions options) {
        return exporter.exportRegion(output, layer, minX, minZ, maxX, maxZ, options);
    }
    /** Attempts to save before shutdown. On failure the engine stays open so saving can be retried. */
    public SaveResult closeResult() {
        if (closed) return new SaveResult(true, 0, "");
        cancelBackfill(); cancelExport(); clearPendingTileWrites(); SaveResult saved = flushResult(false); if (!saved.success()) return saved;
        synchronized (lock) { closed = true; regionLeases.clear(); nextGeneration(); }
        clearFlatPixelCache(); clearPendingTileWrites();
        flatPixels.close();
        backfill.shutdown(); sampleWorker.shutdownNow(); worker.shutdownNow(); ioWorker.shutdownNow(); forceReleaseAllTextures(); readyTiles.clear(); CpuBudget.release(terrainAccount);
        return saved;
    }
    @Override public void close() { closeResult(); }

    record Key(String instance,String dimension,int layer,int height,int rx,int rz) { }
    private record BoundsKey(String instance, String dimension, int layer, int height) { }
    static final class RegionData { final RegionColumns columns = new RegionColumns(); final long[] chunkRevisions=new long[1024]; boolean dirty, sessionOnly; long revision; }
    record TileKey(String dimension,int layer,int lod,int x,int z,ViewRequest request) { }
    private static final class TextureEntry {
        final Identifier id; final DynamicMapTexture texture; final Object account; long revision, uploadedContentRevision, builtAt = System.nanoTime(); int pins, lightingLevel = -1; boolean needsRefresh, draftColors, retired; MapTile.Change change;
        TextureEntry(Identifier id, long revision, long uploadedContentRevision, DynamicMapTexture texture, Object account) { this.id=id; this.revision=revision; this.uploadedContentRevision=uploadedContentRevision; this.texture=texture; this.account=account; }
    }
    private record TilePixels(TileKey key, int[] pixels, long revision, long generation, boolean any, boolean needsRefresh, TileSource source, boolean draftColors, int lightingLevel, DynamicMapTexture.PreparedTile prepared) { }
}
