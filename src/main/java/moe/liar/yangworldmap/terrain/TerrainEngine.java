package moe.liar.yangworldmap.terrain;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import moe.liar.yangworldmap.cache.CpuBudget;
import moe.liar.yangworldmap.cache.GpuBudget;
import moe.liar.yangworldmap.core.AtomicFiles;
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
    private static final int REGION = TerrainFiles.REGION;
    volatile long cpuBudget = Math.max(64L << 20, Math.min(512L << 20, Runtime.getRuntime().maxMemory() / 100 * 15));
    private final Object terrainAccount = new Object();
    volatile long gpuBudget = 256L << 20;
    final Path root;
    final ExecutorService worker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "yangworldmap-terrain"); t.setDaemon(true); return t; });
    final ExecutorService sampleWorker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "yangworldmap-sample"); t.setDaemon(true); return t; });
    final ExecutorService ioWorker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "yangworldmap-io"); t.setDaemon(true); return t; });
    final Object lock = new Object();
    /** Serializes disk commits independently of {@link #lock}. Always acquire before {@link #lock} if both are needed. */
    final Object diskIoLock = new Object();
    final LinkedHashMap<Key, RegionData> regions = new LinkedHashMap<>(32, .75f, true);
    final Map<Key, Long> regionRevisions = new LinkedHashMap<>(256, .75f, true) { @Override protected boolean removeEldestEntry(Map.Entry<Key, Long> entry) { return size() > 32_768; } };
    enum Availability { DATA, EMPTY, FAILED, BUDGET, LOADING, READONLY }
    private final Map<Key, Long> loadRetryAt = new LinkedHashMap<>(64, .75f, true) { @Override protected boolean removeEldestEntry(Map.Entry<Key, Long> entry) { return size() > 4_096; } };
    private final Map<Key, Integer> loadFailures = new LinkedHashMap<>(64, .75f, true) { @Override protected boolean removeEldestEntry(Map.Entry<Key, Integer> entry) { return size() > 4_096; } };
    record FileVersion(boolean exists, long size, java.nio.file.attribute.FileTime modified, Object fileKey) { }
    record LoadFault(long generation, FileVersion version) { }
    final Map<Key, LoadFault> loadFaults = new HashMap<>();
    private long nextLoadFaultCheck;
    private boolean loadFaultCheckArmed;
    static <K> boolean coolingDown(Map<K, Long> map, K key, long now) { Long at = map.get(key); return at != null && now - at < 0; }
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
    record AvailabilityStamp(Availability state, long revision) { }
    final Map<Key, AvailabilityStamp> availability = new LinkedHashMap<>(256, .75f, true) { @Override protected boolean removeEldestEntry(Map.Entry<Key, AvailabilityStamp> entry) { return size() > 16_384; } };
    private long availabilitySequence, evictionCount, loadFailureCount;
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
    void setTilePins(Key region, Key north, Key west) {
        synchronized (lock) { pinnedTileRegion = region; pinnedTileNorth = north; pinnedTileWest = west; }
    }
    void clearTilePinsAndEvict() {
        synchronized (lock) { pinnedTileRegion = null; pinnedTileNorth = null; pinnedTileWest = null; evictRegions(); }
    }
    public record RenderDiagnostics(long evictionCount, int protectedRegionCount, long loadFailureCount) { }
    public RenderDiagnostics renderDiagnostics() {
        synchronized (lock) { int count = 0; for (Key key : regions.keySet()) if (protectedRegion(key)) count++; return new RenderDiagnostics(evictionCount, count, loadFailureCount); }
    }
    final TerrainMetadataIndex metadata = new TerrainMetadataIndex(this);
    long nextDirtyScanAt;
    boolean dirtyScanArmed;
    int lastDirtyScanX = Integer.MIN_VALUE, lastDirtyScanZ = Integer.MIN_VALUE;
    private final Set<Key> loading = new HashSet<>(), failed = new HashSet<>();
    final Set<Key> readOnly = new HashSet<>();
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
    final FlatTilePipeline flatTiles = new FlatTilePipeline(this);
    private final TerrainIsoQueries isoQueries = new TerrainIsoQueries(this);
    private void clearFlatPixelCache() { flatTiles.clearFlatPixelCache(); }
    private void clearPendingTileWrites() { renderTileCache.clearPendingWrites(); }
    /** Content stamp per tile area (any view request); a tile is current when built at or after this stamp. */
    record TileArea(String dimension, int layer, int lod, int x, int z) { }
    long colorStamp;
    /** Marks every LOD tile showing this region stale; east and south neighbours shade against it. */
    private void touchTiles(Key k) { flatTiles.touchTiles(k); }
    long tileStamp(TileKey key) { return flatTiles.tileStamp(key); }
    final AtomicLong generation = new AtomicLong();
    volatile long renderEpoch;
    public long terrainEpoch() { return renderEpoch; }
    private void nextGeneration() { generation.incrementAndGet(); renderEpoch++; lastChunkSamples.clear(); dirtyScanArmed = false; loadFaultCheckArmed = false; loadFaults.clear(); pendingLoadRetries.clear(); flatTiles.clearTileFaults(); chunkFaults.clear(); }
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
    volatile double focusX = Double.NaN, focusZ = Double.NaN;
    final Map<Long, Long> lastChunkSamples = new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Long> entry) { return size() > MAX_CHUNKS; }
    };
    /** Cell indices of a (2r+1)^2 square, row-major, sorted by distance from the centre cell. */
    public static int[] spiralOrder(int radius) { return ChunkSampler.spiralOrder(radius); }
    private final ChunkSampler sampler = new ChunkSampler(this);
    final RenderTileDiskCache renderTileCache = new RenderTileDiskCache(this);
    private final TerrainExporter exporter = new TerrainExporter(this);
    private volatile String style = "texture", view = "color";
    private volatile boolean shading = true;
    final AnvilBackfill backfill = new AnvilBackfill(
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
    volatile long revision;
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
        synchronized (lock) { nextGeneration(); regionLeases.clear(); loadRetryAt.clear(); loadFailures.clear(); memoryPaused = !saved.success(); saveFailed = !saved.success(); metadataDimension = ""; availability.clear(); regionRevisions.clear(); metadata.clearAll(); unloadedChunks.clear(); clearBackfillPresence(); this.instance = instance; this.dimension = dimension; regions.entrySet().removeIf(e -> !e.getValue().dirty || e.getValue().sessionOnly); loading.clear(); failed.clear(); readOnly.clear(); dirtyChunks.clear(); loadedChunks.clear(); flatTiles.clearOnReset(); revision++; publishTerrain(); }
        releaseTextures(); flatTiles.clearReadyTiles();
        sampler.clearSnapshotBuilder(); synchronized (lock) { deferredChunks.clear(); chunkFailures.clear(); samplingChunks.clear(); flatTiles.clearTileRetryAt(); } sampler.resetDiscovery(!instance.isEmpty());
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
    void refreshLoadFaults() {
        long now = System.nanoTime();
        if (loadFaults.isEmpty() || (loadFaultCheckArmed && now - nextLoadFaultCheck < 0)) return;
        nextLoadFaultCheck = now + 1_000_000_000L; loadFaultCheckArmed = true;
        boolean changed = loadFaults.entrySet().removeIf(e -> e.getValue().generation() != generation.get() || !e.getValue().version().equals(fileVersion(path(e.getKey()))));
        if (changed) flatTiles.clearTileFaults();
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
        synchronized (lock) { nextGeneration(); regionLeases.clear(); loadRetryAt.clear(); loadFailures.clear(); layerHeight = height; regions.clear(); availability.clear(); metadata.clearSummariesOnly(); regionRevisions.clear(); loading.clear(); failed.clear(); readOnly.clear(); flatTiles.clearOnReset(); enqueueLoaded(); revision++; publishTerrain(); }
        releaseTextures(); flatTiles.clearReadyTiles(); cancelSnapshot();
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
                cancelSnapshot(); nextGeneration(); flatTiles.clearPendingAndRetry(); loading.clear(); metadata.clearLoading(); flatTiles.clearReadyTiles(); enqueueLoaded();
                diskWrites = enabled;
                if (enabled) {
                    regions.entrySet().removeIf(e -> e.getValue().sessionOnly);
                    publishTerrain();
                    availability.clear(); metadata.clearSummariesNoLoading(); regionRevisions.clear();
                    clearBackfillPresence();
                    flatTiles.invalidateEmptyAndColors();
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
            synchronized (lock) { metadata.putDimension(dimension, meta); }
        }
        if (!metadataDimension.equals(dimension) && diskWrites) {
            String inst = instance, dim = dimension;
            DimensionMetadata meta = lastTickBounds;
            metadataDimension = dim;
            try {
                ioWorker.execute(() -> {
                    try { metadata.writeDimensionMetadataFile(inst, dim, meta); }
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
                    metadata.putSummary(key, summarize(region, region.revision)); revision++; touchTiles(key); changed = true;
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
            Summary s = metadata.getSummary(key); if (s == null) metadata.requestSummary(key);
            RegionState state = failed.contains(key) ? RegionState.ERROR : readOnly.contains(key) ? RegionState.READONLY : s != null && s.count() > 0 ? RegionState.RECORDED : loading.contains(key) || metadata.isSummaryLoading(key) ? RegionState.LOADING : RegionState.UNKNOWN;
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
        return metadata.regionLastRecord(dim, layer, rx, rz);
    }
    private Summary summarize(RegionData r, long rev) { return r.columns.summary(rev); }
    Path summaryPath(Key k) { return metadata.summaryPath(k); }
    Summary readCurrentSummary(Key k, FileVersion region) throws IOException { return metadata.readCurrentSummary(k, region); }
    private void writeSummaryIfValid(Key k, Summary s, java.util.function.BooleanSupplier canCommit) throws IOException { metadata.writeSummaryIfValid(k, s, canCommit); }
    public RegionState regionState(String dim, int layer, int rx, int rz) { return regionInfo(dim, layer, rx, rz).state(); }
    /** Retry a failed read or write without replacing the original file. */
    public void retryRegion(String dim, int layer, int rx, int rz) {
        Key key = new Key(instance, dim, layer, layerHeight, rx, rz);
        synchronized (lock) { loadFaults.remove(key); flatTiles.clearTileFaults(); retryChunkFaults(); touchTiles(key);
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
                        regions.remove(key); publishTerrain(); failed.remove(key); loadFaults.remove(key); loadRetryAt.remove(key); loadFailures.remove(key); pendingLoadRetries.remove(key); availability.remove(key); metadata.removeSummary(key); regionRevisions.merge(key, 1L, Long::sum); revision++; touchTiles(key);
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
                            metadata.putSummary(key, summarize(region, region.revision));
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
        this.metadata.setDimensionMetadata(dim, metadata);
    }
    boolean isOpenSkyDimension(String dim) { return metadata.isOpenSkyDimension(dim); }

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

    int[] dimensionHeightRange(String dim) { return metadata.dimensionHeightRange(dim); }
    Set<Long> existingRegionsSnapshot(Path dir) {
        return renderTileCache.existingRegionsSnapshot(dir);
    }
    public DimensionMetadata dimensionMetadata(String dim) {
        return metadata.dimensionMetadata(dim);
    }
    public long dataRevision() { synchronized (lock) { return revision; } }
    public boolean hasReadyTiles() { return flatTiles.hasReadyTiles(); }
    public boolean lastQueryIncomplete() { return flatTiles.lastQueryIncomplete(); }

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
        return metadata.recordedHeightBounds(dim, layer);
    }
    @FunctionalInterface
    public interface IsometricColumnTester {
        double test(int wx, int wz, MapColumn col, java.util.function.BiFunction<Integer, Integer, MapColumn> neighborLookup);
    }

    /** Single-lock top-to-bottom isometric ray pick with region lookup caching and depth-order early exit. */
    public double[] pickIsometric(String dim, int minY, int maxY, double centerX, double centerZ,
                                  double dx, double dy, int orientation, double heightScale,
                                  IsometricColumnTester tester) {
        return isoQueries.pickIsometric(dim, minY, maxY, centerX, centerZ, dx, dy, orientation, heightScale, tester);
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
    public List<MapColumn> renderColumns(String dim, int layer, int minX, int minZ, int maxX, int maxZ,
                                         ViewRequest request, Object workspace, long fixedBytes,
                                         int orientation, long firstDepth, long lastDepth) {
        return isoQueries.renderColumns(dim, layer, minX, minZ, maxX, maxZ, request, workspace, fixedBytes, orientation, firstDepth, lastDepth);
    }

    public List<MapColumn> renderIsoDepthBatch(String dim, int layer, int minX, int minZ, int maxX, int maxZ,
                                               ViewRequest request, Object workspace, long fixedBytes,
                                               int orientation, long firstDepth, long lastDepth,
                                               long expectedEpoch, java.util.function.BooleanSupplier cancelled) {
        return isoQueries.renderIsoDepthBatch(dim, layer, minX, minZ, maxX, maxZ, request, workspace, fixedBytes, orientation, firstDepth, lastDepth, expectedEpoch, cancelled);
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
    MapColumn nearby(Key k, RegionData r, int x, int z) {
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

    void requestLoad(Key k) {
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
                if (fault != null) flatTiles.clearTileFaults();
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
            regions.put(k,r); regionRevisions.put(k, stamp); metadata.putSummary(k, s);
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
        metadata.removeSummary(key);
        regionRevisions.remove(key);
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
                            metadata.putSummaryKeepMissing(e.getKey(), sameRevision ? summary : summarize(r, r.revision));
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
            Summary cached = metadata.getSummary(key);
            if (cached != null) return cached.count() >= REGION * REGION;
        }
        if (!diskWrites) return false;
        Path file = path(key);
        FileVersion fv = fileVersion(file);
        if (!fv.exists()) return false;
        try {
            Summary s = readCurrentSummary(key, fv);
            if (s != null) {
                synchronized (lock) { if (active(key, gen)) { metadata.putSummaryKeepMissing(key, s); } }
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
    static String hash(String s) { return TerrainLayout.ownerHash(s); }
    static int index(int x, int z) { return Math.floorMod(z, REGION) * REGION + Math.floorMod(x, REGION); }
    static long pack(int x, int z) { return (long)x << 32 | (z & 0xffffffffL); }

    public List<MapTile> tiles(double minX, double minZ, double maxX, double maxZ, double pixelsPerBlock, int layer) {
        return tiles(dimension, minX, minZ, maxX, maxZ, pixelsPerBlock, layer);
    }
    public List<MapTile> tilesForDimension(String dimension, double minX, double minZ, double maxX, double maxZ, double pixelsPerBlock, int layer) {
        return tiles(dimension, minX, minZ, maxX, maxZ, pixelsPerBlock, layer);
    }
    public List<MapTile> tiles(String dimension, double minX, double minZ, double maxX, double maxZ, double pixelsPerBlock, int layer) { return tiles(dimension, minX, minZ, maxX, maxZ, pixelsPerBlock, layer, defaultView()); }
    public List<MapTile> tiles(String dimension, double minX, double minZ, double maxX, double maxZ, double pixelsPerBlock, int layer, ViewRequest request) {
        return flatTiles.tiles(dimension, minX, minZ, maxX, maxZ, pixelsPerBlock, layer, request);
    }
    /** Last visible-tile query: requested LOD, visible tile count, exact hits, cached fallbacks drawn. */
    public record TileQuery(int lod, int visible, int hits, int fallbacks) { }
    /** Cumulative tile work since startup; diagnostics only. */
    public record TileStats(long requested, long built, long createdTextures, long updatedTextures, long released, int textures, int pins, long regionTouches, long colorInvalidations, TileQuery last) { }
    public TileStats tileStats() { return flatTiles.tileStats(); }
    private void drainTileWrites() { renderTileCache.drainWrites(); }
    /** Pin returned tiles until the renderer has finished using the submitted draw commands. */
    public void pinTiles(List<MapTile> tiles) { flatTiles.pinTiles(tiles); }
    /** Release one matching pin for each tile passed to pinTiles. */
    public void unpinTiles(List<MapTile> tiles) { flatTiles.unpinTiles(tiles); }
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
            flatTiles.recordColorInvalidation();
        }
    }
    private void invalidateColors() { flatTiles.invalidateColors(); }
    private void releaseTextures() { flatTiles.releaseTextures(); }
    public CpuBudget.Usage cpuBudgetUsage() { return CpuBudget.usage(); }
    public String status() {
        synchronized (lock) {
            BackfillProgress p = backfillProgress();
            var budget = cpuBudgetUsage();
            StringBuilder sb = new StringBuilder(message);
            if (!saveError.isEmpty()) sb.append(translate("status_separator")).append(saveError);
            if (!recording) sb.append(translate("status_recording_paused"));
            if (!diskWrites) sb.append(translate("status_disk_writes_disabled"));
            if (memoryPaused) sb.append(translate("status_memory_paused"));
            if (budget.shrinkPending()) {
                sb.append(translate("status_budget_pending", budget.usedBytes(), budget.requestedLimitBytes(), budget.effectiveLimitBytes()));
            }
            sb.append(translate("status_counts", droppedRegions, missedChunks, dirtyChunks.size(), unloadedChunks.size(), MAX_UNLOADED, failed.size(), readOnly.size()));
            if (p.running()) sb.append(translate("status_backfill", p.completed(), p.total()));
            return sb.toString();
        }
    }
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
            synchronized (lock) { nextGeneration(); regions.clear(); availability.clear(); metadata.clearSummariesOnly(); regionRevisions.clear(); unloadedChunks.clear(); deferredChunks.clear(); chunkFailures.clear(); samplingChunks.clear(); flatTiles.clearTileRetryAt(); failed.clear(); readOnly.clear(); loading.clear(); flatTiles.clearOnReset(); clearBackfillPresence(); dirtyChunks.clear(); enqueueLoaded(); revision++; publishTerrain(); }
            releaseTextures(); flatTiles.clearReadyTiles(); sampler.clearSnapshotBuilder();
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
        clearPendingTileWrites();
        backfill.shutdown(); sampleWorker.shutdownNow(); worker.shutdownNow(); ioWorker.shutdownNow(); flatTiles.close(); CpuBudget.release(terrainAccount);
        return saved;
    }
    @Override public void close() { closeResult(); }

    record Key(String instance,String dimension,int layer,int height,int rx,int rz) { }
    static final class RegionData { final RegionColumns columns = new RegionColumns(); final long[] chunkRevisions=new long[1024]; boolean dirty, sessionOnly; long revision; }
    record TileKey(String dimension,int layer,int lod,int x,int z,ViewRequest request) { }
}
