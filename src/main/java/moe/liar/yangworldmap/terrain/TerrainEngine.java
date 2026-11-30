package moe.liar.yangworldmap.terrain;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.Identifier;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import moe.liar.yangworldmap.terrain.TerrainFiles.Summary;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.*;

/** Client terrain recorder. Call tick and tiles on the client/render thread. */
public final class TerrainEngine implements AutoCloseable {
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();
    private static final int MAX_CHUNKS = 8192, MAX_REGION_REQUESTS = 256;
    private static final long MAX_CPU = 256L << 20, WORK_RESERVE = 32L << 20;
    private static final int REGION = TerrainFiles.REGION, TILE = 512;
    private static final int[] EMPTY_PIXELS = new int[0];
    private static final Map<String, String> HASH_CACHE = new ConcurrentHashMap<>();
    private volatile long cpuBudget = Math.max(64L << 20, Math.min(256L << 20, Runtime.getRuntime().maxMemory() / 100 * 15));
    private final Object terrainAccount = new Object();
    private long gpuBudget = 128L << 20;
    private final Path root;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "yangworldmap-terrain"); t.setDaemon(true); return t; });
    private final ExecutorService backfillWorker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "yangworldmap-backfill"); t.setDaemon(true); return t; });
    private final ExecutorService ioWorker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "yangworldmap-io"); t.setDaemon(true); return t; });
    private final Object lock = new Object();
    private final LinkedHashMap<Key, RegionData> regions = new LinkedHashMap<>(32, .75f, true);
    private final Map<Key, Long> regionRevisions = new LinkedHashMap<>(256, .75f, true) { @Override protected boolean removeEldestEntry(Map.Entry<Key, Long> entry) { return size() > 8192; } };
    private enum Availability { DATA, EMPTY, FAILED, BUDGET, LOADING, READONLY }
    private final Map<Key, Long> loadRetryAt = new HashMap<>();
    private final Map<Key, Integer> loadFailures = new HashMap<>();
    private record FileVersion(boolean exists, long size, java.nio.file.attribute.FileTime modified, Object fileKey) { }
    private record LoadFault(long generation, FileVersion version) { }
    private final Map<Key, LoadFault> loadFaults = new HashMap<>();
    private long nextLoadFaultCheck;
    private boolean loadFaultCheckArmed;
    private static <K> boolean coolingDown(Map<K, Long> map, K key, long now) { Long at = map.get(key); return at != null && now - at < 0; }
    private static void atomicMove(Path from, Path to, boolean replace) throws IOException {
        try {
            if (replace) Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            else Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            if (replace) Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            else Files.move(from, to);
        }
    }
    private static FileVersion fileVersion(Path file) {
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
    private final Map<Key, AvailabilityStamp> availability = new HashMap<>();
    private long availabilitySequence, uploadedContentSequence, evictionCount, loadFailureCount;
    private static final long VIEW_LEASE_NANOS = 2_000_000_000L;
    private record RegionLease(String instance, String dimension, int layer, int height, int x0, int z0, int x1, int z1, long expires) { }
    private final Map<Object, RegionLease> regionLeases = new IdentityHashMap<>();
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
    public record RenderDiagnostics(long evictionCount, int protectedRegionCount, long loadFailureCount) { }
    public RenderDiagnostics renderDiagnostics() {
        synchronized (lock) { int count = 0; for (Key key : regions.keySet()) if (protectedRegion(key)) count++; return new RenderDiagnostics(evictionCount, count, loadFailureCount); }
    }
    private final LinkedHashMap<Key, Summary> summaries = new LinkedHashMap<>(256, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Key, Summary> e) {
            if (size() <= 8192) return false;
            summaryBoundsDirty = true;
            return true;
        }
    };
    private final Map<BoundsKey, int[]> summaryBounds = new HashMap<>();
    private boolean summaryBoundsDirty;
    private long nextDirtyScanAt;
    private boolean dirtyScanArmed;
    private int lastDirtyScanX = Integer.MIN_VALUE, lastDirtyScanZ = Integer.MIN_VALUE;
    private final Set<Key> summaryLoading = new HashSet<>(), summaryMissing = new HashSet<>();
    private final Map<String, DimensionMetadata> dimensionBounds = new HashMap<>();
    private final Map<BoundsKey, int[]> recordedBounds = new HashMap<>();
    private final Set<BoundsKey> boundsLoading = new HashSet<>(), boundsKnown = new HashSet<>();
    private final Set<Key> loading = new HashSet<>(), failed = new HashSet<>(), readOnly = new HashSet<>();
    private final Set<Key> pendingLoadRetries = new HashSet<>();
    private final LinkedHashSet<Long> dirtyChunks = new LinkedHashSet<>();
    private final LinkedHashMap<Long, Long> deferredChunks = new LinkedHashMap<>();
    private final Map<Long, Integer> chunkFailures = new HashMap<>();
    private final Set<Long> chunkFaults = new HashSet<>();
    private final Set<Long> samplingChunks = new HashSet<>();
    private final Set<Long> loadedChunks = new HashSet<>();
    private final LinkedHashMap<Long, LevelChunk> unloadedChunks = new LinkedHashMap<>();
    private static final int MAX_UNLOADED = 64;
    private final LinkedHashMap<TileKey, TextureEntry> textures = new LinkedHashMap<>(32, .75f, true);
    private final Map<Identifier, TextureEntry> textureAccounts = new HashMap<>();
    private final Set<TileKey> pendingTiles = new HashSet<>();
    private final Map<TileKey, Long> emptyTiles = new HashMap<>();
    private record FlatTileMeta(long revision, long epoch, long colorStamp, int lightingLevel, boolean any, boolean draftColors, long[] subStamps) { }
    private final moe.liar.yangworldmap.client.render.CpuBudget.Pixels<TileKey> flatPixels = new moe.liar.yangworldmap.client.render.CpuBudget.Pixels<>();
    private final Map<TileKey, FlatTileMeta> flatPixelMeta = Collections.synchronizedMap(new HashMap<>());
    private final AtomicLong subTilesRecolored = new AtomicLong(), subTilesSkipped = new AtomicLong();
    long subTilesRecolored() { return subTilesRecolored.get(); }
    long subTilesSkipped() { return subTilesSkipped.get(); }
    private record PendingTileWrite(TileKey key, long buildRevision, TileSource source, int[] pixels) { }
    private final Map<Path, PendingTileWrite> pendingTileWrites = new LinkedHashMap<>();
    private boolean tileWriteScheduled;
    private void clearFlatPixelCache() { flatPixels.clear(); flatPixelMeta.clear(); }
    private void clearPendingTileWrites() { synchronized (pendingTileWrites) { pendingTileWrites.clear(); } }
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
    private record TileArea(String dimension, int layer, int lod, int x, int z) { }
    private final Map<TileArea, Long> tileStamps = new HashMap<>();
    private long contentStamp, colorStamp;
    private static final int MAX_LOD = 6;
    /** Marks every LOD tile showing this region stale; east and south neighbours shade against it. */
    private long regionTouches, colorInvalidations;
    private void touchTiles(Key k) {
        regionTouches++;
        long stamp = ++contentStamp;
        if (tileStamps.size() > 200_000) { tileStamps.clear(); colorStamp = stamp; }
        for (int[] d : new int[][]{{0,0},{1,0},{0,1}}) for (int lod = 0; lod <= MAX_LOD; lod++)
            tileStamps.put(new TileArea(k.dimension, k.layer, lod, Math.floorDiv(k.rx + d[0], 1 << lod), Math.floorDiv(k.rz + d[1], 1 << lod)), stamp);
    }
    private long tileStamp(TileKey key) { return Math.max(colorStamp, tileStamps.getOrDefault(new TileArea(key.dimension, key.layer, key.lod, key.x, key.z), 0L)); }
    private final ConcurrentLinkedQueue<TilePixels> readyTiles = new ConcurrentLinkedQueue<>();
    private final AtomicLong generation = new AtomicLong();
    private volatile long renderEpoch;
    private long flatRenderEpoch;
    public long terrainEpoch() { return renderEpoch; }
    private void nextGeneration() { generation.incrementAndGet(); renderEpoch++; lastChunkSamples.clear(); dirtyScanArmed = false; loadFaultCheckArmed = false; loadFaults.clear(); pendingLoadRetries.clear(); tileFaults.clear(); chunkFaults.clear(); }
    private final AtomicInteger pendingSnapshots = new AtomicInteger();
    private final java.util.concurrent.atomic.AtomicBoolean saveQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean saveFailed;
    private final BlockColors blockColors = new BlockColors();
    private String renderPackKey = "";
    private volatile String instance = "", dimension = "", message = translate("inactive"), saveError = "";
    private volatile ExportProgress exportProgress = new ExportProgress(false, 0, 0);
    private volatile boolean recording = true, diskWrites = true, closed;
    private volatile int layer = -1, sampleLayer = -1, recordingRadius = 32;
    private volatile boolean memoryPaused;
    private String metadataDimension = "";
    private long droppedRegions, missedChunks;
    private volatile int layerHeight = 16;
    private int discoveryIndex, discoveryCenterX, discoveryCenterZ, discoveryRadius;
    /** Last known player block position; tile generation starts here and grows outward. */
    private volatile double focusX = Double.NaN, focusZ = Double.NaN;
    private final Map<Long, Long> lastChunkSamples = new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Long> entry) { return size() > MAX_CHUNKS; }
    };
    private int[] discoveryOrder = new int[0]; private int discoveryOrderRadius = -1;
    /** Chunk offsets within a square radius, nearest first: discovery spreads out from the player. */
    private int[] discoveryOrder(int radius) {
        if (discoveryOrderRadius != radius) { discoveryOrder = spiralOrder(radius); discoveryOrderRadius = radius; }
        return discoveryOrder;
    }
    /** Cell indices of a (2r+1)^2 square, row-major, sorted by distance from the centre cell. */
    public static int[] spiralOrder(int radius) {
        int diameter = 2 * radius + 1;
        Integer[] order = new Integer[diameter * diameter];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, Comparator.comparingLong(i -> { long dx = i % diameter - radius, dz = i / diameter - radius; return dx * dx + dz * dz; }));
        return Arrays.stream(order).mapToInt(Integer::intValue).toArray();
    }
    private boolean discoveryPending;
    private SnapshotBuilder snapshotBuilder;
    private volatile String style = "texture", view = "color";
    private volatile boolean shading = true;
    private volatile CompletableFuture<Void> backfill;
    private volatile CompletableFuture<Path> activeExport;
    private volatile int backfillTotal, backfillDone, backfillImported, backfillErrors;
    private long lastSave = System.currentTimeMillis(), revision;
    private long lastMemoryCheck = System.nanoTime() - 5_000_000_000L;

    private static String translate(String key, Object... args) { return Component.translatable("yangworldmap.terrain." + key, args).getString(); }

    public TerrainEngine(Path root) { this.root = Objects.requireNonNull(root).toAbsolutePath().normalize(); moe.liar.yangworldmap.client.render.CpuBudget.setLimit(cpuBudget); moe.liar.yangworldmap.client.render.CpuBudget.reserve(terrainAccount, WORK_RESERVE, null); }

    public void setCacheBudgets(int cpuMiB, int gpuMiB) {
        long requestedCpu=Math.max(64L << 20, Math.min(MAX_CPU, (long)cpuMiB << 20));
        long requestedGpu=(long)gpuMiB << 20;
        if(cpuBudget==requestedCpu && gpuBudget==requestedGpu)return;
        cpuBudget = requestedCpu;
        moe.liar.yangworldmap.client.render.CpuBudget.setLimit(cpuBudget);
        synchronized (lock) { evictRegions(); if (moe.liar.yangworldmap.client.render.CpuBudget.usage().shrinkPending()) memoryPaused = true; }
        if (moe.liar.yangworldmap.client.render.CpuBudget.usage().shrinkPending()) scheduleSave();
        gpuBudget = requestedGpu;
    }

    public void activate(String instance, String dimension) { activateResult(instance, dimension); }
    public SaveResult activateResult(String instance, String dimension) {
        instance = instance == null ? "" : instance; Objects.requireNonNull(dimension);
        if (instance.equals(this.instance) && dimension.equals(this.dimension)) return new SaveResult(true, 0, "");
        cancelBackfill(); cancelExport(); SaveResult saved = flushResult();
        clearFlatPixelCache(); clearPendingTileWrites();
        synchronized (lock) { nextGeneration(); regionLeases.clear(); loadRetryAt.clear(); loadFailures.clear(); memoryPaused = !saved.success(); saveFailed = !saved.success(); metadataDimension = ""; availability.clear(); regionRevisions.clear(); summaries.clear(); summaryBounds.clear(); summaryBoundsDirty = false; summaryLoading.clear(); summaryMissing.clear(); dimensionBounds.clear(); dimensionLoading.clear(); dimensionMissing.clear(); recordedBounds.clear(); boundsLoading.clear(); boundsKnown.clear(); unloadedChunks.clear(); this.instance = instance; this.dimension = dimension; regions.entrySet().removeIf(e -> !e.getValue().dirty || e.getValue().sessionOnly); loading.clear(); failed.clear(); readOnly.clear(); dirtyChunks.clear(); loadedChunks.clear(); pendingTiles.clear(); emptyTiles.clear(); tileStamps.clear(); colorStamp = ++contentStamp; revision++; }
        synchronized (lock) { publishTerrain(); }
        releaseTextures(); readyTiles.clear();
        snapshotBuilder = null; synchronized (lock) { deferredChunks.clear(); chunkFailures.clear(); samplingChunks.clear(); tileRetryAt.clear(); } discoveryPending = !instance.isEmpty(); discoveryIndex = 0;
        message = !saved.success() ? translate("previous_save_failed") : instance.isEmpty() ? translate("identity_pending") : translate("active");
        return saved;
    }
    public void setLayer(int layer) { if (layer < -1) throw new IllegalArgumentException("layer"); if (this.layer != layer) { this.layer = layer; synchronized (lock) { retryChunkFaults(); } } }
    /** Player sampling layer, independent of the layer selected for browsing. */
    public void setSampleLayer(int layer) { if (layer < -1) throw new IllegalArgumentException("layer"); if (sampleLayer != layer) { sampleLayer = layer; cancelSnapshot(); synchronized (lock) { retryChunkFaults(); } } }
    /** Radius in chunks. */
    public void setRecordingRadius(int radius) { if (radius < 0 || radius > 128) throw new IllegalArgumentException("radius"); if (recordingRadius != radius) { recordingRadius = radius; discoveryPending = true; discoveryIndex = 0; } }
    private void enqueueLoaded() { dirtyScanArmed = false; for (long p : loadedChunks) { if (chunkFaults.contains(p)) continue; if (dirtyChunks.size() >= MAX_CHUNKS) { deferChunk(p, false); continue; } deferredChunks.remove(p); dirtyChunks.add(p); } }
    private void retryChunkFaults() {
        chunkFaults.clear();
        lastChunkSamples.clear();
        dirtyScanArmed = false;
        enqueueLoaded();
        for (long p : unloadedChunks.keySet()) enqueueChunk(p);
    }
    private void deferChunk(long pos, boolean failure) {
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
        if (sampleLayer >= 0) { if (sampleLayer > 0) layers.add(sampleLayer - 1); layers.add(sampleLayer); layers.add(sampleLayer + 1); }
        if (layer >= 0) layers.add(layer);
        return layers;
    }
    private boolean hasChunkLoadFault(long pos) {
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
            long terrainBytes = WORK_RESERVE;
            for (RegionData region : regions.values()) terrainBytes += region.columns.bytes();
            Object probe = new Object();
            boolean available = terrainBytes <= cpuBudget && !moe.liar.yangworldmap.client.render.CpuBudget.usage().shrinkPending()
                    && moe.liar.yangworldmap.client.render.CpuBudget.reserve(probe, 65536, null);
            moe.liar.yangworldmap.client.render.CpuBudget.release(probe);
            if (available) memoryPaused = false;
        }
    }
    private void cancelSnapshot() {
        SnapshotBuilder b = snapshotBuilder; snapshotBuilder = null;
        if (b != null) synchronized (lock) { samplingChunks.remove(pack(b.cx, b.cz)); deferChunk(pack(b.cx, b.cz), false); }
    }
    public void setLayerHeight(int height) { setLayerHeightResult(height); }
    public SaveResult setLayerHeightResult(int height) {
        if (height < 1 || height > 256) throw new IllegalArgumentException("layer height");
        if (height == layerHeight) return new SaveResult(true, 0, "");
        cancelBackfill(); cancelExport(); SaveResult saved = flushResult(); if (!saved.success()) return saved;
        clearFlatPixelCache(); clearPendingTileWrites();
        synchronized (lock) { nextGeneration(); regionLeases.clear(); loadRetryAt.clear(); loadFailures.clear(); layerHeight = height; regions.clear(); availability.clear(); summaries.clear(); summaryBounds.clear(); summaryBoundsDirty = false; summaryLoading.clear(); summaryMissing.clear(); regionRevisions.clear(); loading.clear(); failed.clear(); readOnly.clear(); pendingTiles.clear(); emptyTiles.clear(); tileStamps.clear(); colorStamp = ++contentStamp; enqueueLoaded(); revision++; }
        synchronized (lock) { publishTerrain(); }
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
                discoveryPending = true; discoveryIndex = 0;
            }
            recording = enabled;
        }
    }
    public void setDiskWrites(boolean enabled) {
        if (enabled == diskWrites) return;
        if (!enabled) { flushResult(); clearPendingTileWrites(); }
        clearFlatPixelCache();
        synchronized (lock) {
            cancelSnapshot(); nextGeneration(); pendingTiles.clear(); tileRetryAt.clear(); loading.clear(); summaryLoading.clear(); boundsLoading.clear(); dimensionLoading.clear(); readyTiles.clear(); enqueueLoaded();
            diskWrites = enabled;
            if (enabled) {
                regions.entrySet().removeIf(e -> e.getValue().sessionOnly);
                publishTerrain();
                availability.clear(); summaries.clear(); summaryBounds.clear(); summaryBoundsDirty = false; summaryMissing.clear(); regionRevisions.clear();
                emptyTiles.clear(); colorStamp = ++contentStamp;
                if (!saveFailed) memoryPaused = false; enqueueLoaded(); revision++;
                message = translate("session_discarded");
            }
        }
    }
    public void setStyle(String style) { if (!Objects.equals(this.style, style)) { this.style = Objects.requireNonNull(style); invalidateColors(); } }
    public void setHeightShading(boolean enabled) { if (shading != enabled) { shading = enabled; invalidateColors(); } }
    public void setLayerView(String mode) { if (!Set.of("color", "height", "biome", "light").contains(mode)) throw new IllegalArgumentException("mode"); if (!view.equals(mode)) { view = mode; invalidateColors(); } }
    private void enqueueChunk(long p) {
        if (dirtyChunks.size() < MAX_CHUNKS || dirtyChunks.contains(p)) { deferredChunks.remove(p); dirtyChunks.add(p); dirtyScanArmed = false; }
        else { deferChunk(p, false); message = translate("sample_queue_full"); }
    }
    public void markDirty(int chunkX, int chunkZ) {
        if (!canRecord()) return;
        synchronized (lock) { if (canRecord()) { long p = pack(chunkX, chunkZ); chunkFaults.remove(p); enqueueChunk(p); } }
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
        long p = pack(chunk.getPos().x, chunk.getPos().z);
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
        synchronized (lock) { dimensionBounds.put(dimension, new DimensionMetadata(level.getMinY(), level.getMinY() + level.getHeight() - 1, level.dimensionType().coordinateScale(), level.dimensionType().hasCeiling()?"cave":"surface")); }
        if (!metadataDimension.equals(dimension) && diskWrites) {
            try {
                setDimensionMetadata(dimension, new DimensionMetadata(level.getMinY(), level.getMinY() + level.getHeight() - 1,
                        level.dimensionType().coordinateScale(), level.dimensionType().hasCeiling() ? "cave" : "surface"));
                metadataDimension = dimension;
            } catch (IOException | RuntimeException ex) { metadataDimension = dimension; message = translate("dimension_save_failed", ex.getMessage()); }
        }
        focusX = player.getX(); focusZ = player.getZ();
        if (!blockColors.initialized()) refreshColors();
        blockColors.step();
        // Loads can precede identity activation. Revisit the loaded window after
        // movement; loadedChunks keeps this from resampling completed chunks.
        if (!discoveryPending && (discoveryCenterX != (player.blockPosition().getX() >> 4) || discoveryCenterZ != (player.blockPosition().getZ() >> 4))) {
            discoveryPending = true; discoveryIndex = 0;
        }
        if (discoveryPending) {
            if (discoveryIndex == 0) { discoveryCenterX = player.blockPosition().getX() >> 4; discoveryCenterZ = player.blockPosition().getZ() >> 4; discoveryRadius = recordingRadius == 0 ? Minecraft.getInstance().options.getEffectiveRenderDistance() : recordingRadius; }
            int diameter = 2 * discoveryRadius + 1, total = diameter * diameter; int[] order = discoveryOrder(discoveryRadius);
            for (int n = 0; n < 128 && discoveryIndex < total; n++, discoveryIndex++) {
                int cell = order[discoveryIndex];
                int cx = discoveryCenterX - discoveryRadius + cell % diameter, cz = discoveryCenterZ - discoveryRadius + cell / diameter;
                if (level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) != null) {
                    synchronized (lock) {
                        long pos = pack(cx, cz);
                        if (loadedChunks.size() < MAX_CHUNKS && loadedChunks.add(pos) && canRecord()) enqueueChunk(pos);
                    }
                }
            }
            if (discoveryIndex >= total) discoveryPending = false;
        }
        int playerChunkX = player.blockPosition().getX() >> 4, playerChunkZ = player.blockPosition().getZ() >> 4;
        int currentRadius = recordingRadius == 0 ? Minecraft.getInstance().options.getEffectiveRenderDistance() : recordingRadius;
        promoteDeferred(playerChunkX, playerChunkZ, currentRadius);
        if (memoryPaused && System.nanoTime() - lastMemoryCheck >= 5_000_000_000L) { lastMemoryCheck = System.nanoTime(); recheckMemory(); }
        if (recording && !memoryPaused) {
            long deadline = System.nanoTime() + 500_000L;
            do {
                if (pendingSnapshots.get() >= 1) break;
                if (snapshotBuilder == null) {
                    Long pos;
                    // Nearest pending chunk first, so the map fills outward from the player.
                    synchronized (lock) {
                        if (dirtyChunks.isEmpty()) break;
                        long now = System.nanoTime();
                        if (dirtyScanArmed && now - nextDirtyScanAt < 0 && playerChunkX == lastDirtyScanX && playerChunkZ == lastDirtyScanZ) break;
                        long best = 0, bestDistance = Long.MAX_VALUE, earliestReadyAt = 0; boolean hasCooldown = false;
                        for (long candidate : dirtyChunks) {
                            long dx = (int)(candidate >> 32) - (long)playerChunkX, dz = (int)candidate - (long)playerChunkZ;
                            Long lastSample = lastChunkSamples.get(candidate);
                            if (lastSample != null && !unloadedChunks.containsKey(candidate)) {
                                long readyAt = lastSample + refreshNanos(16 * Math.max(Math.abs(dx), Math.abs(dz)));
                                if (now - readyAt < 0) {
                                    if (!hasCooldown || readyAt - earliestReadyAt < 0) { earliestReadyAt = readyAt; hasCooldown = true; }
                                    continue;
                                }
                            }
                            long distance = dx * dx + dz * dz;
                            if (distance < bestDistance) { bestDistance = distance; best = candidate; if (distance == 0) break; }
                        }
                        if (bestDistance == Long.MAX_VALUE) {
                            nextDirtyScanAt = hasCooldown ? earliestReadyAt : now + 350_000_000L;
                            dirtyScanArmed = true;
                            lastDirtyScanX = playerChunkX; lastDirtyScanZ = playerChunkZ;
                            break;
                        }
                        dirtyScanArmed = false;
                        pos = best; dirtyChunks.remove(best);
                    }
                    int cx = (int)(pos >> 32), cz = (int)(long)pos;
                    LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
                    boolean retained = false;
                    if (chunk == null) { synchronized (lock) { chunk = unloadedChunks.get(pos); } retained = chunk != null; }
                    int pcx = player.blockPosition().getX() >> 4, pcz = player.blockPosition().getZ() >> 4;
                    int radius = recordingRadius == 0 ? Minecraft.getInstance().options.getEffectiveRenderDistance() : recordingRadius;
                    if (!retained && (Math.abs((long)cx - pcx) > radius || Math.abs((long)cz - pcz) > radius)) { deferChunk(pos, false); continue; }
                    if (chunk == null) { deferChunk(pos, true); continue; }
                    if (chunk.getSections().length > 48) { synchronized (lock) { unloadedChunks.remove(pos); chunkFailures.remove(pos); } missedChunks++; message = translate("chunk_sample_failed", "too many sections"); continue; }
                    snapshotBuilder = new SnapshotBuilder(cx, cz, chunk, sampleLayer, layer, layerHeight, player.blockPosition().getY(),
                            level.dimensionType().hasCeiling(), level.dimensionType().logicalHeight());
                    synchronized (lock) { samplingChunks.add(pos); }
                }
                SnapshotBuilder b = snapshotBuilder;
                try {
                int i = b.next++;
                var section = b.chunk.getSections()[i];
                if (section != null && (b.layer >= 0 || b.browseLayer >= 0 || !section.hasOnlyAir())) b.sections[i] = section.copy();
                boolean needBlockLight = b.sections[i] != null || (i > 0 && b.sections[i - 1] != null)
                        || (b.layer >= 0 && i * 16L <= (b.layer + 2L) * b.height + 1 && (i + 1L) * 16 >= Math.max(0L, b.layer - 1L) * b.height)
                        || (b.browseLayer >= 0 && i * 16L <= (b.browseLayer + 1L) * b.height + 1 && (i + 1L) * 16 >= (long) b.browseLayer * b.height);
                if (needBlockLight) {
                    DataLayer data = level.getChunkSource().getLightEngine().getLayerListener(LightLayer.BLOCK)
                            .getDataLayerData(SectionPos.of(b.cx, Math.floorDiv(b.minY, 16) + i, b.cz));
                    if (data != null) b.lights[i] = data.copy();
                }
                if (b.next == b.sections.length) {
                    snapshotBuilder = null; long gen = generation.get(); String inst = instance, dim = dimension;
                    ColumnScanner.Snapshot snapshot = new ColumnScanner.Snapshot(b.cx, b.cz, b.minY, b.sections, b.lights, b.layer, b.browseLayer, b.height, b.reference, System.currentTimeMillis(), b.hasCeiling, b.logicalHeight);
                    pendingSnapshots.incrementAndGet();
                    try { worker.execute(() -> {
                        boolean complete = false, programFailure = false;
                        try { complete = sample(snapshot, inst, dim, gen, null).complete(); }
                        catch (RuntimeException ex) { programFailure = true; LOG.error("Terrain chunk sampling failed at {}, {}", b.cx, b.cz, ex); message = translate("chunk_sample_failed", ex.getMessage()); }
                        finally {
                            synchronized (lock) {
                                if (inst.equals(instance) && dim.equals(dimension) && !closed) {
                                    long pos = pack(b.cx, b.cz);
                                    samplingChunks.remove(pos);
                                    if (complete && gen == generation.get()) {
                                        if (b.layer == sampleLayer && b.browseLayer == layer) lastChunkSamples.put(pos, System.nanoTime());
                                        chunkFailures.remove(pos);
                                        if (!dirtyChunks.contains(pos) && !deferredChunks.containsKey(pos)) unloadedChunks.remove(pos);
                                    }
                                    else if (programFailure && gen == generation.get()) { if (!dirtyChunks.contains(pos) && (loadedChunks.contains(pos) || unloadedChunks.containsKey(pos))) { if (b.layer != sampleLayer || b.browseLayer != layer) enqueueChunk(pos); else if (!hasChunkLoadFault(pos)) chunkFaults.add(pos); else deferChunk(pos, true); } }
                                    else deferChunk(pos, true);
                                }
                            }
                            pendingSnapshots.decrementAndGet();
                        }
                    }); } catch (RejectedExecutionException ex) { pendingSnapshots.decrementAndGet(); throw ex; }
                }
                } catch (RuntimeException ex) { snapshotBuilder = null; LOG.error("Terrain chunk snapshot failed at {}, {}", b.cx, b.cz, ex); synchronized (lock) { long pos = pack(b.cx, b.cz); samplingChunks.remove(pos); if (!dirtyChunks.contains(pos) && (loadedChunks.contains(pos) || unloadedChunks.containsKey(pos))) { if (b.layer != sampleLayer || b.browseLayer != layer) enqueueChunk(pos); else chunkFaults.add(pos); } } message = translate("chunk_sample_failed", ex.getMessage()); }
            } while (System.nanoTime() < deadline);
        }
        if (System.currentTimeMillis() - lastSave >= 5000) { lastSave = System.currentTimeMillis(); scheduleSave(); }
    }

    private record SampleResult(boolean complete, boolean changed) { }
    private SampleResult sample(ColumnScanner.Snapshot s, String inst, String dim, long gen, CompletableFuture<Void> backfillJob) {
        if (gen != generation.get() || !recording || memoryPaused || (backfillJob != null && backfillJob.isCancelled())) return new SampleResult(false, false);
        boolean changed = false, complete = true;
        Set<Integer> layers = new LinkedHashSet<>(); layers.add(-1);
        if (s.layer() >= 0) { if (s.layer() > 0) layers.add(s.layer() - 1); layers.add(s.layer()); layers.add(s.layer() + 1); }
        if (s.browseLayer() >= 0) layers.add(s.browseLayer());
        IdentityHashMap<BlockState, String[]> stateStrings = new IdentityHashMap<>();
        IdentityHashMap<Holder<Biome>, String> biomeStrings = new IdentityHashMap<>();
        for (int l : layers) {
            if (l < -1 || (l >= 0 && (long) l * s.layerHeight() >= (long) s.sections().length * 16)) continue;
            Key key = new Key(inst, dim, l, s.layerHeight(), Math.floorDiv(s.cx(), 32), Math.floorDiv(s.cz(), 32));
            RegionData region = loadNow(key, gen);
            if (region == null || gen != generation.get()) { complete = false; continue; }
            synchronized (lock) {
                if (gen != generation.get() || !recording || memoryPaused || (backfillJob != null && backfillJob.isCancelled())) return new SampleResult(false, changed);
                if (regions.get(key) != region) { complete = false; continue; }
                if (!diskWrites && region.dirty && !region.sessionOnly) { complete = false; message = translate("pending_region_no_writes"); continue; }
                if (backfillJob != null) {
                    boolean exists = false;
                    for (int i = 0; i < 256 && !exists; i++) exists = region.columns.containsKey(index(s.cx() * 16 + (i & 15), s.cz() * 16 + (i >> 4)));
                    if (exists) continue;
                }
            }
            MapColumn[] cols = new MapColumn[256];
            for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) cols[z * 16 + x] = ColumnScanner.scan(s, l, x, z, stateStrings, biomeStrings);
            synchronized (lock) {
                if (gen != generation.get() || !recording || memoryPaused || (backfillJob != null && backfillJob.isCancelled())) return new SampleResult(false, changed);
                if (regions.get(key) != region) { complete = false; continue; }
                if (backfillJob != null) {
                    boolean exists = false;
                    for (int i = 0; i < 256 && !exists; i++) exists = region.columns.containsKey(index(s.cx() * 16 + (i & 15), s.cz() * 16 + (i >> 4)));
                    if (exists) continue;
                }
                // Re-sampling an unchanged chunk must not dirty the region or invalidate its tiles.
                boolean same = true;
                for (int i = 0; i < 256 && same; i++) same = sameContent(region.columns.get(index(s.cx() * 16 + (i & 15), s.cz() * 16 + (i >> 4))), cols[i]);
                if (same) continue;
                long extra = 1100;
                for (MapColumn col : cols) if (col != null) extra += RegionColumns.columnBytes(col);
                if (!admit(region, extra)) { memoryPaused = true; message = translate("memory_full"); return new SampleResult(false, changed); }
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
        }
        return new SampleResult(complete, changed);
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
    private Path dimensionPath(String inst, String dim) { return root.resolve("terrain").resolve(hash(inst)).resolve(hash(dim)).resolve("dimension.meta"); }
    private Path summaryPath(Key k) { return path(k).resolveSibling(k.rx + "_" + k.rz + ".h" + k.height + ".summary"); }
    private Summary readSummary(Key k) throws IOException { return TerrainFiles.readSummary(summaryPath(k), k.height); }
    private Summary readCurrentSummary(Key k, FileVersion region) throws IOException {
        if (!region.exists) return null;
        FileVersion summary = fileVersion(summaryPath(k));
        return summary.exists && summary.modified.compareTo(region.modified) >= 0 ? readSummary(k) : null;
    }
    private void writeSummary(Key k, Summary s) throws IOException {
        TerrainFiles.writeSummary(summaryPath(k), k.height, s);
        if (s.count() > 0) updateRecordedBounds(k, s.min(), s.max());
    }
    private void writeSummaryIfValid(Key k, Summary s, java.util.function.BooleanSupplier canCommit) throws IOException {
        boolean[] committed = new boolean[1];
        TerrainFiles.writeSummary(summaryPath(k), k.height, s, move -> {
            synchronized (lock) {
                if (canCommit.getAsBoolean()) { committed[0] = true; move.run(); }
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
            synchronized (lock) { if (active(k, gen)) { summaryLoading.remove(k); if (s == null) { if (summaryMissing.size() >= 8192) summaryMissing.clear(); summaryMissing.add(k); } else if (!summaries.containsKey(k)) { summaries.put(k, s); summaryBoundsDirty = true; regionRevisions.put(k, s.revision()); } } }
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
                synchronized (lock) {
                    if (!active(key, gen) || !diskWrites) throw new CancellationException();
                    if (readOnly.contains(key)) throw new IOException(translate("unsupported_rebuild"));
                    RegionData current = regions.get(key);
                    if (current != null && current.dirty) throw new IOException(translate("region_unsaved"));
                    if (Files.exists(file) && !TerrainFiles.hasCurrentHeader(file)) throw new IOException(translate("unsupported_rebuild"));
                    if (Files.exists(file)) atomicMove(file, file.resolveSibling(file.getFileName() + ".backup-" + UUID.randomUUID()), false);
                    renderEpoch++;
                    Files.deleteIfExists(summaryPath(key));
                    regions.remove(key); publishTerrain(); failed.remove(key); loadFaults.remove(key); loadRetryAt.remove(key); loadFailures.remove(key); pendingLoadRetries.remove(key); availability.remove(key); summaries.remove(key); summaryBoundsDirty = true; summaryMissing.remove(key); regionRevisions.merge(key, 1L, Long::sum); revision++; touchTiles(key);
                    if (key.dimension.equals(dimension)) {
                        Set<Long> candidates = new HashSet<>(loadedChunks); candidates.addAll(unloadedChunks.keySet());
                        for (long p : candidates) if (Math.floorDiv((int)(p >> 32), 32) == key.rx && Math.floorDiv((int)p, 32) == key.rz) { chunkFaults.remove(p); enqueueChunk(p); }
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
                    if (needLoad && Files.exists(path(key))) loadNow(key, gen);
                    synchronized (lock) {
                        if (!active(key, gen)) throw new CancellationException();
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
                            renderEpoch++;
                            setAvailability(key, region.columns.isEmpty() ? Availability.EMPTY : Availability.DATA);
                            summaries.put(key, summarize(region, region.revision));
                            summaryBoundsDirty = true;
                            summaryMissing.remove(key);
                            regionRevisions.merge(key, 1L, Long::sum);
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
        TerrainFiles.writeDimension(dimensionPath(instance, dim), metadata, move -> { synchronized (lock) { if (diskWrites) move.run(); } });
    }
    public DimensionMetadata dimensionMetadata(String dim) throws IOException {
        if (instance.isEmpty()) return null;
        synchronized(lock) { DimensionMetadata known=dimensionBounds.get(dim); if(known!=null)return known; }
        requestDimensionBounds(dim);return null;
    }
    public long dataRevision() { synchronized (lock) { return revision; } }

    public record TileSource(String instance, String dimension, int layer, int height,
                             int minX, int minZ, int maxX, int maxZ, Path file, long epoch, boolean usesPalette) {}
    public record RenderTile(int[] pixels, boolean current) {}
    public record TileStamp(long revision, long palette) {}

    public boolean renderColorsReady(ViewRequest request) {
        return !usesPalette(request) || blockColors.complete();
    }

    private static boolean usesPalette(ViewRequest request) {
        return "color".equals(request.mode()) && !"map".equalsIgnoreCase(request.style()) && !"vanilla".equalsIgnoreCase(request.style());
    }

    public TileSource renderTileSource(String kind, String dim, int layer, String variant, ViewRequest request, int lod, int x, int z,
                                       int minX, int minZ, int maxX, int maxZ) {
        String owner, packs;
        int height;
        long epoch;
        boolean usesPalette = usesPalette(request);
        synchronized (lock) {
            owner = instance; packs = usesPalette ? renderPackKey : ""; height = layerHeight;
            epoch = renderEpoch;
        }
        Path file = renderCache(owner).resolve(hash(dim)).resolve(RenderTileFiles.FORMAT)
                .resolve(hash(kind + "\n" + layer + "\n" + height + "\n" + variant + "\n" + packs))
                .resolve(Integer.toString(lod)).resolve(x + "_" + z + ".tile");
        return new TileSource(owner, dim, layer, height, minX, minZ, maxX, maxZ, file, epoch, usesPalette);
    }

    private Path renderCacheRoot() { return root.resolve("render-tiles"); }
    private Path renderCache(String owner) { return renderCacheRoot().resolve(hash(owner)); }

    public RenderTile readRenderTile(TileSource source) {
        return readRenderTile(source, false);
    }

    public RenderTile readRenderTile(TileSource source, boolean allowStale) {
        if (source.instance.isEmpty() || source.epoch != renderEpoch) return null;
        try {
            RenderTileFiles.Tile tile = RenderTileFiles.read(source.file);
            if (tile == null) return null;
            boolean paletteReady = blockColors.complete();
            TileStamp stamp = renderTileSourceStamp(source);
            boolean sourceCurrent = tile.sourceStamp() == stamp.revision();
            if (!sourceCurrent) {
                if (!allowStale || tile.pixels().length == 0) return null;
                return new RenderTile(tile.pixels(), false);
            }
            boolean current = tile.pixels().length == 0 || !source.usesPalette()
                    || paletteReady && tile.paletteStamp() == stamp.palette();
            // Old colors can preview identical terrain while its texture colors are rebuilt.
            return new RenderTile(tile.pixels(), current);
        } catch (IOException ex) {
            LOG.debug("Could not read cached render tile {}", source.file, ex);
            return null;
        }
    }

    public void writeRenderTile(TileSource source, TileStamp stamp, int[] pixels, boolean current) {
        if (!current || !diskWrites || closed || source.instance.isEmpty() || source.epoch != renderEpoch) return;
        try {
            RenderTileFiles.write(renderCacheRoot(), source.file, stamp.revision(), stamp.palette(), pixels, move -> {
                synchronized (lock) {
                    if (diskWrites && !closed && source.epoch == renderEpoch) move.run();
                }
            });
        } catch (IOException ex) { LOG.debug("Could not save render tile {}", source.file, ex); }
    }

    /** A file's saved summary uses the same revision as its in-memory data. Reading a cached tile need not load its columns. */
    public TileStamp renderTileSourceStamp(TileSource source) {
        long stamp = 0xcbf29ce484222325L;
        for (int z = Math.floorDiv(source.minZ, REGION); z <= Math.floorDiv(source.maxZ, REGION); z++) {
            for (int x = Math.floorDiv(source.minX, REGION); x <= Math.floorDiv(source.maxX, REGION); x++) {
                Key key = new Key(source.instance, source.dimension, source.layer, source.height, x, z);
                long revision = renderSourceRegionRevision(key);
                stamp = (stamp ^ revision) * 0x100000001b3L;
            }
        }
        return new TileStamp(stamp, source.usesPalette() ? blockColors.paletteVersion() : 0);
    }

    private long renderSourceRegionRevision(Key key) {
        synchronized (lock) {
            RegionData region = regions.get(key);
            if (region != null) return region.revision;
        }
        FileVersion version = fileVersion(path(key));
        if (!version.exists) return 0;
        try {
            Summary summary = readCurrentSummary(key, version);
            if (summary != null) return summary.revision();
        } catch (IOException ignored) { /* The terrain reader can recreate the summary. */ }
        return Long.MIN_VALUE ^ version.modified.toMillis() ^ version.size;
    }

    /** In-process render invalidation only tracks actual changes, independent of region residency. */
    public long renderTileRevision(TileSource source) {
        synchronized (lock) {
            long stamp = colorStamp;
            for (int z = Math.floorDiv(source.minZ, REGION); z <= Math.floorDiv(source.maxZ, REGION); z++) {
                for (int x = Math.floorDiv(source.minX, REGION); x <= Math.floorDiv(source.maxX, REGION); x++) {
                    stamp = Math.max(stamp, tileStamps.getOrDefault(new TileArea(source.dimension, source.layer, 0, x, z), 0L));
                }
            }
            return stamp;
        }
    }

    public long renderRefreshNanos(String dim, int minX, int minZ, int maxX, int maxZ) {
        if (!dimension.equals(dim) || !Double.isFinite(focusX)) return 30_000_000_000L;
        double dx = Math.max(0, Math.max(minX - focusX, focusX - maxX));
        double dz = Math.max(0, Math.max(minZ - focusZ, focusZ - maxZ));
        return refreshNanos(Math.max(dx, dz));
    }

    private static long refreshNanos(double distance) {
        if (distance <= 128) return 350_000_000L;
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
        RegionData r;
        synchronized (lock) { r = regions.get(k); if (r == null) { requestLoad(k); return null; } }
        synchronized (lock) { MapColumn c = r.columns.get(index(x, z)); return c == null ? null : c.withColor(color(c, k, r, request)); }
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
            while (!moe.liar.yangworldmap.client.render.CpuBudget.reserve(workspace,bytes,null)) {
                boolean removed=false;
                while (it.hasNext()) {
                    var entry=it.next(); Key key=entry.getKey(); RegionData region=entry.getValue();
                    if (region.dirty || protectedRegion(key) || key.instance.equals(instance) && key.dimension.equals(dim)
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
                region.columns.collect(Math.max(minX,bx)-bx, Math.max(minZ,bz)-bz, Math.min(maxX,bx+REGION-1)-bx, Math.min(maxZ,bz+REGION-1)-bz, c -> {
                    long depth=renderDepth(c,orientation);
                    if(depth>=firstDepth && depth<=lastDepth) result.add(c);
                });
                for(int i=from;i<result.size();i++) keys.add(key);
            }
        }
        long bytes=Math.addExact(fixedBytes,Math.multiplyExact((long)result.size(),256L));
        if(!reserveRenderWorkspace(workspace,bytes,dim,layer,minX,minZ,maxX,maxZ)) throw new RenderWorkspaceException("workspace reservation failed: "+bytes+" "+moe.liar.yangworldmap.client.render.CpuBudget.usage());
        for(int from=0;from<result.size();from+=RENDER_COLOR_BATCH) synchronized (lock) {
            Key lastKey=null; RegionData lastRegion=null;
            for(int i=from, end=Math.min(result.size(),from+RENDER_COLOR_BATCH);i<end;i++) {
                Key k=keys.get(i);
                if (!k.equals(lastKey)) { lastKey = k; lastRegion = regions.get(k); }
                MapColumn c=result.get(i); result.set(i,c.withColor(color(c,k,lastRegion,request)));
            }
        }
        return result;
    }
    private static long renderDepth(MapColumn c,int orientation) {
        return switch (Math.floorMod(orientation,4)) {
            case 1 -> (long)c.x()-c.z(); case 2 -> -(long)c.x()-c.z();
            case 3 -> (long)c.z()-c.x(); default -> (long)c.x()+c.z();
        };
    }
    public record BackfillProgress(boolean running, int completed, int total, int imported, int errors) { }

    /** Reads generated chunks through the integrated server's existing asynchronous storage. */
    public synchronized CompletableFuture<Void> startBackfill() {
        if (backfill != null && !backfill.isDone()) return backfill;
        Minecraft client = Minecraft.getInstance();
        IntegratedServer server = client.getSingleplayerServer();
        if (server == null || client.level == null || closed || instance.isEmpty() || !recording)
            return CompletableFuture.failedFuture(new IllegalStateException(translate("backfill_world_required")));
        ServerLevel level = server.getLevel(client.level.dimension());
        if (level == null || !client.level.dimension().identifier().toString().equals(dimension))
            return CompletableFuture.failedFuture(new IllegalStateException(translate("dimension_unavailable")));
        Path regionDirectory = DimensionType.getStorageFolder(level.dimension(), server.getWorldPath(LevelResource.ROOT)).resolve("region");
        long gen = generation.get(); String inst = instance, dim = dimension;
        CompletableFuture<Void> result = new CompletableFuture<>();
        backfill = result; backfillDone = backfillTotal = backfillImported = backfillErrors = 0;
        backfillWorker.execute(() -> {
            try {
                List<ChunkPos> positions = new ArrayList<>();
                if (Files.isDirectory(regionDirectory)) try (DirectoryStream<Path> files = Files.newDirectoryStream(regionDirectory, "r.*.*.mca")) {
                    for (Path file : files) {
                        if (result.isCancelled() || gen != generation.get()) throw new CancellationException();
                        String[] parts = file.getFileName().toString().split("\\.");
                        if (parts.length != 4) continue;
                        try (DataInputStream input = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
                            int rx = Integer.parseInt(parts[1]), rz = Integer.parseInt(parts[2]);
                            for (int i = 0; i < 1024; i++) if (input.readInt() != 0) {
                                if (positions.size() >= 100_000) throw new IOException(translate("backfill_limit"));
                                positions.add(new ChunkPos(Math.addExact(Math.multiplyExact(rx, 32), i & 31), Math.addExact(Math.multiplyExact(rz, 32), i >> 5)));
                            }
                        } catch (IOException | IllegalArgumentException | ArithmeticException ex) { backfillErrors++; message = translate("backfill_region_failed", ex.getMessage()); if (positions.size() >= 100_000) break; }
                    }
                }
                backfillTotal = positions.size();
                for (ChunkPos pos : positions) {
                    if (result.isCancelled() || gen != generation.get() || !recording) throw new CancellationException();
                    try {
                        var tag = awaitBackfill(level.getChunkSource().chunkMap.read(pos));
                        if (tag.isPresent()) {
                            SerializableChunkData data = readBackfillChunk(pos, () -> {
                                var upgraded = level.getChunkSource().chunkMap.upgradeChunkTag(tag.get().copy(), -1,
                                        net.minecraft.server.level.ChunkMap.getChunkDataFixContextTag(level.dimension(), Optional.empty()));
                                return parseBackfillChunk(level, level.palettedContainerFactory(), upgraded);
                            });
                            if (data != null && data.chunkPos().equals(pos) && data.chunkStatus().isOrAfter(ChunkStatus.FULL)) {
                                if (level.getSectionsCount() > 48) { backfillErrors++; message = translate("backfill_chunk_failed", pos.toString(), "too many sections"); backfillDone++; continue; }
                                LevelChunkSection[] sections = new LevelChunkSection[level.getSectionsCount()];
                                DataLayer[] lights = new DataLayer[sections.length];
                                for (int i = 0; i < sections.length; i++) sections[i] = new LevelChunkSection(level.palettedContainerFactory());
                                for (SerializableChunkData.SectionData section : data.sectionData()) {
                                    int i = section.y() - level.getMinSectionY();
                                    if (i >= 0 && i < sections.length) {
                                        if (section.chunkSection() != null) sections[i] = section.chunkSection();
                                        lights[i] = section.blockLight();
                                    }
                                }
                                ColumnScanner.Snapshot snapshot = new ColumnScanner.Snapshot(pos.x, pos.z, level.getMinY(), sections, lights, -1, -1, layerHeight, level.getMinY(), System.currentTimeMillis(),
                                        level.dimensionType().hasCeiling(), level.dimensionType().logicalHeight());
                                SampleResult sampled;
                                try { sampled = awaitBackfill(worker.submit(() -> sample(snapshot, inst, dim, gen, result))); }
                                catch (IOException ex) { throw new CompletionException(ex); }
                                if (sampled.changed()) backfillImported++;
                                if (!sampled.complete()) backfillErrors++;
                            }
                        }
                    } catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new CancellationException(); }
                    catch (IOException ex) { backfillErrors++; message = translate("backfill_chunk_failed", pos.toString(), ex.getMessage()); }
                    backfillDone++;
                    if (backfillDone % 64 == 0) scheduleSave();
                }
                if (result.isCancelled() || gen != generation.get() || !recording) throw new CancellationException();
                scheduleSave(); message = backfillErrors == 0 ? translate("backfill_complete") : translate("backfill_partial"); result.complete(null);
            } catch (CancellationException ex) { result.cancel(false); message = translate("backfill_cancelled"); }
            catch (Throwable ex) { if (result.isCancelled()) { message = translate("backfill_cancelled"); } else { Throwable failure = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex; LOG.error("Terrain backfill failed", failure); message = translate("backfill_failed", failure.getMessage()); result.completeExceptionally(failure); } }
        });
        return result;
    }
    private static final class InvalidChunkLight extends RuntimeException {
        InvalidChunkLight(String message) { super(message); }
    }
    private SerializableChunkData readBackfillChunk(ChunkPos pos, java.util.function.Supplier<SerializableChunkData> read) {
        try { return read.get(); }
        catch (SerializableChunkData.ChunkReadException | InvalidChunkLight ex) {
            LOG.warn("Backfill skipped unreadable chunk {}", pos, ex); backfillErrors++; message = translate("backfill_chunk_failed", pos.toString(), ex.getMessage()); return null;
        }
    }
    private static SerializableChunkData parseBackfillChunk(net.minecraft.world.level.LevelHeightAccessor level, net.minecraft.world.level.chunk.PalettedContainerFactory factory, net.minecraft.nbt.CompoundTag tag) {
        // DataLayer's constructor throws a generic IllegalArgumentException for corrupt light arrays.
        // Check those arrays explicitly so unrelated IllegalArgumentExceptions still propagate.
        for (net.minecraft.nbt.CompoundTag section : tag.getList("sections").stream().flatMap(net.minecraft.nbt.ListTag::compoundStream).toList()) {
            for (String name : List.of("BlockLight", "SkyLight")) section.getByteArray(name).ifPresent(bytes -> {
                if (bytes.length != DataLayer.SIZE) throw new InvalidChunkLight(name + " has " + bytes.length + " bytes");
            });
        }
        return SerializableChunkData.parse(level, factory, tag);
    }
    private static <T> T awaitBackfill(Future<T> future) throws Exception {
        try { return future.get(); }
        catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Exception failure) throw failure;
            if (cause instanceof Error failure) throw failure;
            throw ex;
        }
    }
    public BackfillProgress backfillProgress() { CompletableFuture<Void> f = backfill; return new BackfillProgress(f != null && !f.isDone(), backfillDone, backfillTotal, backfillImported, backfillErrors); }
    public void cancelBackfill() { CompletableFuture<Void> f = backfill; if (f != null) f.cancel(false); }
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
    private ViewRequest defaultView() { return new ViewRequest(style, view, shading, false, false); }
    private int color(MapColumn c, Key k, RegionData r) { return color(c, k, r, defaultView()); }
    private int color(MapColumn c, Key k, RegionData r, ViewRequest request) { return blockColors.color(c, k.layer, k.height, request, (x, z) -> nearby(k, r, x, z)); }
    /** Equal map content; the sampling time alone is not a change. */
    private static boolean sameContent(MapColumn a, MapColumn b) {
        if (a == null || b == null) return a == b;
        return a.x() == b.x() && a.z() == b.z() && a.height() == b.height() && a.block().equals(b.block()) && a.biome().equals(b.biome())
                && a.waterDepth() == b.waterDepth() && a.light() == b.light() && a.color() == b.color() && a.underwaterBlock().equals(b.underwaterBlock())
                && a.baseColor() == b.baseColor() && a.waterColor() == b.waterColor() && a.mapColor() == b.mapColor() && a.stateKey().equals(b.stateKey())
                && a.tintColor() == b.tintColor() && a.caveDepth() == b.caveDepth();
    }
    private MapColumn nearby(Key k, RegionData r, int x, int z) {
        int rx = Math.floorDiv(x, REGION), rz = Math.floorDiv(z, REGION);
        if (r != null && rx == k.rx && rz == k.rz) return r.columns.get(index(x, z));
        RegionData other = regions.get(new Key(k.instance, k.dimension, k.layer, k.height, rx, rz));
        return other == null ? null : other.columns.get(index(x, z));
    }
    private MapColumn nearby(Key k, RegionData r, RegionData north, RegionData west, int x, int z) {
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
    private boolean active(Key k, long gen) { return gen == generation.get() && k.instance.equals(instance) && k.height == layerHeight && !closed; }
    private RegionData loadNow(Key k, long gen) {
        Path file = path(k); FileVersion version = fileVersion(file);
        synchronized (lock) {
            if (!active(k, gen)) return null;
            LoadFault fault = loadFaults.get(k);
            if (fault != null && fault.generation() == gen && fault.version().equals(version)) return null;
            if (fault != null) tileFaults.clear();
            loadFaults.remove(k);
            RegionData cached = regions.get(k); if (cached != null) return cached;
            if (readOnly.contains(k) || coolingDown(loadRetryAt, k, System.nanoTime())) return null;
            if (failed.contains(k)) { if (saveFailed) return null; failed.remove(k); }
        }
        RegionData r = new RegionData();
        Object loadAccount = new Object();
        try {
        if (Files.exists(file)) {
            try {
                long paletteLimit = Math.min(REGION * REGION * 4L, Math.max(0, (cpuBudget - WORK_RESERVE) / 256));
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
        } finally { moe.liar.yangworldmap.client.render.CpuBudget.release(loadAccount); }
    }
    private boolean reserveLoadMemory(Object account, long bytes) {
        synchronized (lock) {
            Iterator<Map.Entry<Key,RegionData>> it=regions.entrySet().iterator();
            while (!moe.liar.yangworldmap.client.render.CpuBudget.reserve(account,bytes,null)) {
                boolean removed=false;
                while(it.hasNext()) {
                    var entry=it.next();
                    if(entry.getValue().dirty || protectedRegion(entry.getKey())) continue;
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
        while (!moe.liar.yangworldmap.client.render.CpuBudget.transfer(source, terrainAccount, count + WORK_RESERVE, null)) {
            boolean removed = false;
            while (it.hasNext()) {
                Map.Entry<Key, RegionData> entry = it.next(); RegionData r = entry.getValue();
                if (r.dirty || protectedRegion(entry.getKey())) continue;
                count -= r.columns.bytes(); it.remove(); evictionCount++; publishTerrain(); removed = true; break;
            }
            if (!removed) return false;
        }
        return true;
    }
    private boolean admit(RegionData protectedRegion, long extra) {
        long count = extra; for (RegionData r : regions.values()) count += r.columns.bytes();
        Iterator<Map.Entry<Key, RegionData>> it = regions.entrySet().iterator();
        while (!moe.liar.yangworldmap.client.render.CpuBudget.reserve(terrainAccount, count + WORK_RESERVE, null) && it.hasNext()) {
            Map.Entry<Key, RegionData> entry = it.next(); RegionData r = entry.getValue(); if (r == protectedRegion || protectedRegion(entry.getKey()) || r.dirty && !r.sessionOnly) continue;
            if (r.dirty) discardSessionRegion(entry.getKey());
            count -= r.columns.bytes(); it.remove(); evictionCount++;
        }
        if (moe.liar.yangworldmap.client.render.CpuBudget.reserve(terrainAccount, count + WORK_RESERVE, null)) return true;
        publishTerrain(); return false;
    }
    private void publishTerrain() { long bytes = WORK_RESERVE; for (RegionData r : regions.values()) bytes += r.columns.bytes(); moe.liar.yangworldmap.client.render.CpuBudget.reserve(terrainAccount, bytes, null); }
    private void evictRegions() { evictRegions(Math.max(0, cpuBudget - WORK_RESERVE)); }
    private void evictRegions(long budget) {
        long count = 0; for (RegionData r : regions.values()) count += r.columns.bytes();
        Iterator<Map.Entry<Key,RegionData>> it = regions.entrySet().iterator();
        while ((count > Math.max(0, budget) || !moe.liar.yangworldmap.client.render.CpuBudget.reserve(terrainAccount, count + WORK_RESERVE, null)) && it.hasNext()) {
            Map.Entry<Key,RegionData> e = it.next();
            if (protectedRegion(e.getKey()) || e.getValue().dirty && !e.getValue().sessionOnly) continue;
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
            RegionData r = e.getValue(); List<MapColumn> copy; long savedRevision; Summary summary;
            synchronized (lock) {
                if (!r.dirty || r.sessionOnly || failed.contains(e.getKey()) || readOnly.contains(e.getKey())) continue;
                copy = new ArrayList<>(r.columns.values());
                savedRevision = r.revision;
                summary = summarize(r, savedRevision);
            }
            Path file = path(e.getKey());
            try {
                long[] savedEpoch = new long[1];
                TerrainFiles.replace(file, "region-", out -> TerrainFiles.writeRegion(out, copy), move -> {
                    synchronized (lock) {
                        if (!diskWrites) { r.sessionOnly = true; throw new IOException(translate("disk_writes_disabled")); }
                        move.run();
                        boolean sameRevision = r.revision == savedRevision;
                        if (sameRevision) r.dirty = false;
                        summaries.put(e.getKey(), sameRevision ? summary : summarize(r, r.revision));
                        summaryBoundsDirty = true;
                        savedEpoch[0] = renderEpoch;
                        setAvailability(e.getKey(), r.columns.isEmpty() ? Availability.EMPTY : Availability.DATA);
                    }
                });
                boolean writeSum;
                synchronized (lock) { writeSum = diskWrites && !closed && r.revision == savedRevision && renderEpoch == savedEpoch[0]; }
                if (writeSum && Files.exists(file)) {
                    long expectedEpoch = savedEpoch[0];
                    writeSummaryIfValid(e.getKey(), summary, () -> diskWrites && !closed && r.revision == savedRevision && renderEpoch == expectedEpoch && Files.exists(file));
                }
            } catch (IOException | RuntimeException ex) { synchronized (lock) { r.dirty = true; if (diskWrites) { failed.add(e.getKey()); setAvailability(e.getKey(), Availability.FAILED); saveFailed = true; memoryPaused = true; } } error = translate("region_save_failed", file.getFileName().toString(), ex.getMessage()); }
        }
        synchronized (lock) { if (error.isEmpty() && !saveFailed) memoryPaused = false; evictRegions(); if (moe.liar.yangworldmap.client.render.CpuBudget.usage().shrinkPending()) memoryPaused = true; }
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
    public SaveResult flushResult() {
        if (closed) return pendingSaveResult(translate("engine_closed"));
        synchronized (lock) { for (var e : regions.entrySet()) if (e.getValue().dirty) failed.remove(e.getKey()); saveFailed = false; }
        try {
            worker.submit(() -> {}).get();
            return ioWorker.submit(() -> { drainTileWrites(); return saveAll(); }).get();
        }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); return pendingSaveResult(translate("save_interrupted")); }
        catch (ExecutionException | RejectedExecutionException ex) { return pendingSaveResult(translate("save_failed", ex.getMessage())); }
    }
    public void flush() { flushResult(); }
    private Path path(Key k) { return root.resolve("terrain").resolve(hash(k.instance)).resolve(hash(k.dimension)).resolve(k.layer == -1 ? "surface" : "layer_" + k.layer + "_h" + k.height).resolve(k.rx + "_" + k.rz + ".ywm"); }
    private static String hash(String s) {
        String cached = HASH_CACHE.get(s);
        if (cached != null) return cached;
        try {
            String hex = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            if (HASH_CACHE.size() > 1024) HASH_CACHE.clear();
            HASH_CACHE.putIfAbsent(s, hex);
            return hex;
        } catch (Exception ex) { throw new IllegalStateException(ex); }
    }
    private static int index(int x, int z) { return Math.floorMod(z, REGION) * REGION + Math.floorMod(x, REGION); }
    private static long pack(int x, int z) { return (long)x << 32 | (z & 0xffffffffL); }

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
        ViewRequest slotRequest = request.cacheKey();
        for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
            TileKey key = new TileKey(dimension,layer,lod,x,z,slotRequest); TextureEntry entry = textures.get(key);
            long rev; boolean knownEmpty;
            synchronized (lock) { rev = tileStamp(key); knownEmpty = Objects.equals(emptyTiles.get(key), rev); }
            if (knownEmpty) continue;
            if (entry != null) result.add(mapTile(key, entry));
            else missingCoverage.add(key);
            boolean lightingMismatch = entry != null && entry.lightingLevel != request.lightingLevel();
            boolean stale = entry == null || lightingMismatch || (entry.revision < rev || entry.needsRefresh || entry.draftColors && renderColorsReady(request))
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
        fallback.addAll(result); return List.copyOf(fallback);
    }

    private void addFallbacks(Set<TileKey> missingCoverage, List<MapTile> fallback) {
        int lod = missingCoverage.iterator().next().lod;
        Set<TileKey> subdivide = new HashSet<>(), empty = new HashSet<>();
        synchronized (lock) {
            for (var e : emptyTiles.entrySet()) {
                TileKey key = e.getKey();
                if (key.lod < lod && missingCoverage.contains(ancestor(key, lod)) && Objects.equals(e.getValue(), tileStamp(key))) empty.add(key);
            }
        }
        for (TileKey key : textures.keySet()) markFallbackAncestors(key, lod, missingCoverage, subdivide);
        for (TileKey key : empty) markFallbackAncestors(key, lod, missingCoverage, subdivide);
        for (TileKey key : missingCoverage) {
            TileKey source = null;
            for (int level = lod + 1; level <= 6; level++) {
                TileKey parent = ancestor(key, level);
                synchronized (lock) { if (Objects.equals(emptyTiles.get(parent), tileStamp(parent))) break; }
                if (textures.containsKey(parent)) { source = parent; break; }
            }
            collectFallback(key, source, subdivide, empty, fallback);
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
    private final java.util.concurrent.atomic.AtomicLong tilesRequested = new java.util.concurrent.atomic.AtomicLong(), tilesBuilt = new java.util.concurrent.atomic.AtomicLong();
    private long texturesCreated, texturesUpdated, texturesReleased;
    public TileStats tileStats() { return new TileStats(tilesRequested.get(), tilesBuilt.get(), texturesCreated, texturesUpdated, texturesReleased, textures.size(), textures.values().stream().mapToInt(e -> e.pins).sum(), regionTouches, colorInvalidations, lastTileQuery); }
    private record TileRequest(TileKey key, long revision, boolean missing) { }
    private static boolean missing(TextureEntry entry) { return entry == null; }
    private boolean flatRefreshDue(TileKey key, long builtAt) {
        int size = TILE << key.lod, x = key.x * size, z = key.z * size;
        return System.nanoTime() - builtAt >= Math.max(250_000_000L << key.lod, renderRefreshNanos(key.dimension, x, z, x + size - 1, z + size - 1));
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
    private boolean loadShadingNeighbour(Key key, long gen) {
        if (!Files.exists(path(key)) || loadNow(key, gen) != null) return true;
        // Preserve unsupported files and render the valid area without this neighbour.
        synchronized (lock) { return active(key, gen) && readOnly.contains(key); }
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
        if (!current || !diskWrites || closed || source.instance.isEmpty() || source.epoch != renderEpoch) return;
        boolean shouldSubmit = false;
        synchronized (pendingTileWrites) {
            if (!pendingTileWrites.containsKey(source.file) && pendingTileWrites.size() >= 256)
                pendingTileWrites.remove(pendingTileWrites.keySet().iterator().next());
            pendingTileWrites.put(source.file, new PendingTileWrite(key, buildRevision, source, pixels));
            if (!tileWriteScheduled) { tileWriteScheduled = true; shouldSubmit = true; }
        }
        if (shouldSubmit) {
            try { ioWorker.execute(this::runTileWriteLoop); }
            catch (RejectedExecutionException ex) { synchronized (pendingTileWrites) { tileWriteScheduled = false; } }
        }
    }
    private void runTileWriteLoop() {
        try {
            while (true) {
                PendingTileWrite item;
                synchronized (pendingTileWrites) {
                    if (closed || !diskWrites) { pendingTileWrites.clear(); tileWriteScheduled = false; return; }
                    Iterator<PendingTileWrite> it = pendingTileWrites.values().iterator();
                    if (!it.hasNext()) { tileWriteScheduled = false; return; }
                    item = it.next();
                    it.remove();
                }
                writePendingTile(item);
            }
        } catch (Throwable t) {
            synchronized (pendingTileWrites) { tileWriteScheduled = false; }
            throw t;
        }
    }
    private void drainTileWrites() {
        while (true) {
            PendingTileWrite item;
            synchronized (pendingTileWrites) {
                if (closed || !diskWrites) { pendingTileWrites.clear(); return; }
                Iterator<PendingTileWrite> it = pendingTileWrites.values().iterator();
                if (!it.hasNext()) return;
                item = it.next();
                it.remove();
            }
            writePendingTile(item);
        }
    }
    private void writePendingTile(PendingTileWrite item) {
        synchronized (lock) {
            if (!diskWrites || closed || item.source.epoch != renderEpoch || item.buildRevision != tileStamp(item.key)) return;
        }
        TileStamp stamp = renderTileSourceStamp(item.source);
        try {
            RenderTileFiles.write(renderCacheRoot(), item.source.file, stamp.revision(), stamp.palette(), item.pixels, move -> {
                synchronized (lock) {
                    if (diskWrites && !closed && item.source.epoch == renderEpoch && item.buildRevision == tileStamp(item.key)) move.run();
                }
            });
        } catch (IOException ex) { LOG.debug("Could not save render tile {}", item.source.file, ex); }
    }
    private void cacheFlatTile(TileKey key, long revision, long epoch, long colorStampValue, int lightingLevel, int[] pixels, boolean any, boolean draftColors, long[] subStamps) {
        if (flatPixelMeta.size() >= 4096) flatPixelMeta.clear();
        flatPixelMeta.put(key, new FlatTileMeta(revision, epoch, colorStampValue, lightingLevel, any, draftColors, subStamps));
        if (any && pixels.length == TILE * TILE) {
            flatPixels.put(key, pixels);
            flatPixels.trimTo((int) Math.max(4, Math.min(24, cpuBudget / (4L * TILE * TILE * 4L))));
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
    private boolean tryDownsampleFlatTile(TileKey key, ViewRequest renderRequest, long gen, long epoch, long buildRevision, TileSource source, boolean draftColors) {
        if (key.lod <= 0 || key.lod > MAX_LOD || (key.lod >= 2 && renderRequest.opaqueCoverage())) return false;
        int[][] children = new int[4][];
        boolean anyChild = false;
        for (int cz = 0; cz < 2; cz++) for (int cx = 0; cx < 2; cx++) {
            TileKey childKey = new TileKey(key.dimension, key.layer, key.lod - 1, key.x * 2 + cx, key.z * 2 + cz, key.request);
            long childStamp;
            synchronized (lock) {
                if (gen != generation.get() || epoch != terrainEpoch()) return true;
                childStamp = tileStamp(childKey);
            }
            FlatTileMeta meta = flatPixelMeta.get(childKey);
            if (meta == null || meta.epoch != epoch || meta.revision != childStamp || meta.lightingLevel != renderRequest.lightingLevel() || (meta.draftColors && !draftColors)) return false;
            if (!meta.any) { children[cz * 2 + cx] = EMPTY_PIXELS; continue; }
            int[] px = flatPixels.get(childKey);
            if (px == null || px.length != TILE * TILE) return false;
            children[cz * 2 + cx] = px;
            anyChild = true;
        }
        int[] pixels = anyChild ? new int[TILE * TILE] : EMPTY_PIXELS;
        boolean any = false;
        if (anyChild) {
            boolean opaque = renderRequest.opaqueCoverage();
            for (int cz = 0; cz < 2; cz++) for (int cx = 0; cx < 2; cx++) {
                int[] src = children[cz * 2 + cx];
                if (src.length == 0) continue;
                int dstBaseX = cx * 256, dstBaseZ = cz * 256;
                for (int lz = 0; lz < 256; lz++) {
                    int dstRow = (dstBaseZ + lz) * TILE + dstBaseX;
                    int r0 = (lz * 2) * TILE, r1 = r0 + TILE;
                    for (int lx = 0; lx < 256; lx++) {
                        int sx = lx * 2;
                        int p0 = src[r0 + sx], p1 = src[r0 + sx + 1], p2 = src[r1 + sx], p3 = src[r1 + sx + 1];
                        int a0 = p0 >>> 24, a1 = p1 >>> 24, a2 = p2 >>> 24, a3 = p3 >>> 24;
                        int sumA = a0 + a1 + a2 + a3;
                        if (sumA == 0) continue;
                        int r = ((p0 >> 16 & 255) * a0 + (p1 >> 16 & 255) * a1 + (p2 >> 16 & 255) * a2 + (p3 >> 16 & 255) * a3 + sumA / 2) / sumA;
                        int g = ((p0 >> 8 & 255) * a0 + (p1 >> 8 & 255) * a1 + (p2 >> 8 & 255) * a2 + (p3 >> 8 & 255) * a3 + sumA / 2) / sumA;
                        int b = ((p0 & 255) * a0 + (p1 & 255) * a1 + (p2 & 255) * a2 + (p3 & 255) * a3 + sumA / 2) / sumA;
                        int alpha = opaque ? 255 : Math.max(1, (sumA + 2) / 4);
                        pixels[dstRow + lx] = alpha << 24 | r << 16 | g << 8 | b;
                        any = true;
                    }
                }
            }
        }
        long currentColorStamp;
        synchronized (lock) { currentColorStamp = colorStamp; }
        cacheFlatTile(key, buildRevision, source.epoch(), currentColorStamp, renderRequest.lightingLevel(), any ? pixels : EMPTY_PIXELS, any, draftColors, null);
        boolean current;
        synchronized (lock) {
            if (gen == generation.get() && source.epoch() == terrainEpoch()) {
                readyTiles.add(new TilePixels(key, any ? pixels : EMPTY_PIXELS, buildRevision, gen, any, false, source, draftColors, renderRequest.lightingLevel()));
                tilesBuilt.incrementAndGet();
            }
            current = buildRevision == tileStamp(key);
            evictRegions();
        }
        boolean canonicalLighting = isDiskCanonicalLighting(key.dimension, renderRequest.lightingLevel());
        queueRenderTileWrite(key, buildRevision, source, any ? pixels : EMPTY_PIXELS, canonicalLighting && current && (!any || !draftColors));
        return true;
    }
    private void requestTile(TileKey key, long rev) {
        TileKey slotKey = key.request == null ? key : new TileKey(key.dimension, key.layer, key.lod, key.x, key.z, key.request.cacheKey());
        requestTile(slotKey, key.request, rev);
    }
    private void requestTile(TileKey key, ViewRequest renderRequest, long rev) {
        boolean readDisk;
        long epoch;
        synchronized (lock) {
            refreshLoadFaults();
            TileFault fault = tileFaults.get(key);
            if (fault != null && fault.generation() == generation.get() && fault.revision() == rev) return;
            tileFaults.remove(key);
            for (TilePixels result : readyTiles) if (result.key.equals(key)) return;
            if (coolingDown(tileRetryAt, key, System.nanoTime()) || pendingTiles.size() + readyTiles.size() >= 4 || !pendingTiles.add(key)) return;
            tileRetryAt.remove(key);
            readDisk = !textures.containsKey(key) && !emptyTiles.containsKey(key);
            epoch = terrainEpoch();
        }
        long gen = generation.get(); String inst = instance, dim = key.dimension; int height = layerHeight;
        tilesRequested.incrementAndGet();
        worker.execute(() -> {
            try {
                TileSource source = flatTileSource(key);
                if (source.epoch() != epoch) return;
                if (gen != generation.get() || source.epoch() != terrainEpoch()) return;
                boolean canonicalLighting = isDiskCanonicalLighting(key.dimension, renderRequest.lightingLevel());
                if (readDisk) {
                    RenderTile cached = readRenderTile(source);
                    if (cached != null) {
                        boolean anyCached = cached.pixels().length != 0;
                        int restoredLighting = canonicalLighting ? renderRequest.lightingLevel() : canonicalLightingLevel(key.dimension, renderRequest.lightingLevel());
                        boolean needsRefresh = !cached.current() || !canonicalLighting;
                        long cachedColorStamp;
                        synchronized (lock) { cachedColorStamp = colorStamp; }
                        if (cached.current()) cacheFlatTile(key, rev, source.epoch(), cachedColorStamp, restoredLighting, cached.pixels(), anyCached, false, null);
                        synchronized (lock) {
                            if (gen == generation.get() && source.epoch() == terrainEpoch())
                                readyTiles.add(new TilePixels(key, cached.pixels(), rev, gen, anyCached, needsRefresh, source, false, restoredLighting));
                        }
                        return;
                    }
                }
                synchronized (lock) { if (tileBlockedByLoadFault(key)) return; }
                long buildRevision, currentColorStamp;
                synchronized (lock) { buildRevision = tileStamp(key); currentColorStamp = colorStamp; }
                boolean draftColors = !renderColorsReady(renderRequest);
                if (tryDownsampleFlatTile(key, renderRequest, gen, epoch, buildRevision, source, draftColors)) return;
                int size = TILE << key.lod, step = 1 << key.lod, startX = key.x * size, startZ = key.z * size;
                int minRx = Math.floorDiv(startX, REGION), maxRx = Math.floorDiv(startX + size - 1, REGION), minRz = Math.floorDiv(startZ, REGION), maxRz = Math.floorDiv(startZ + size - 1, REGION);
                if ((long)(maxRx-minRx+1)*(maxRz-minRz+1) > 4096) return;
                boolean needsNeighbours = renderRequest.shading() || renderRequest.contours();
                int[] pixels = key.lod == 0 ? new int[TILE * TILE] : null;
                int[] red = key.lod == 0 ? null : new int[TILE * TILE];
                int[] green = key.lod == 0 ? null : new int[TILE * TILE];
                int[] blue = key.lod == 0 ? null : new int[TILE * TILE];
                int[] counts = key.lod == 0 ? null : new int[TILE * TILE];
                boolean[] anyHolder = new boolean[1];
                long[] subStamps = null;
                for (int rz = minRz; rz <= maxRz; rz++) for (int rx = minRx; rx <= maxRx; rx++) {
                    if (gen != generation.get() || source.epoch() != terrainEpoch()) return;
                    Key k = new Key(inst,dim,key.layer,height,rx,rz); RegionData r;
                    synchronized (lock) { r = regions.get(k); }
                    if (r == null && Files.exists(path(k))) { r = loadNow(k, gen); if (r == null) { deferTile(key); return; } }
                    if (r == null) continue;
                    final RegionData region = r;
                    Key northKey = needsNeighbours ? new Key(inst, dim, key.layer, height, rx, rz - 1) : null;
                    Key westKey = needsNeighbours ? new Key(inst, dim, key.layer, height, rx - 1, rz) : null;
                    if (needsNeighbours && (!loadShadingNeighbour(northKey, gen) || !loadShadingNeighbour(westKey, gen))) { deferTile(key); return; }
                    if (key.lod == 0) {
                        long[] currentSubStamps;
                        synchronized (lock) {
                            RegionData north = needsNeighbours ? regions.get(northKey) : null;
                            RegionData west = needsNeighbours ? regions.get(westKey) : null;
                            currentSubStamps = computeSubStamps(region, north, west, needsNeighbours);
                        }
                        subStamps = currentSubStamps;
                        FlatTileMeta prevMeta = flatPixelMeta.get(key);
                        int[] prevPixels = prevMeta != null ? flatPixels.get(key) : null;
                        if (prevMeta != null && prevMeta.epoch == source.epoch() && prevMeta.colorStamp == currentColorStamp
                                && prevMeta.lightingLevel == renderRequest.lightingLevel()
                                && prevMeta.draftColors == draftColors && prevMeta.subStamps != null
                                && prevPixels != null && prevPixels.length == TILE * TILE) {
                            pixels = Arrays.copyOf(prevPixels, TILE * TILE);
                            for (int sz = 0; sz < 8; sz++) {
                                for (int sx = 0; sx < 8; sx++) {
                                    int subIdx = sz * 8 + sx;
                                    if (currentSubStamps[subIdx] == prevMeta.subStamps[subIdx]) {
                                        subTilesSkipped.incrementAndGet();
                                        continue;
                                    }
                                    if (gen != generation.get() || source.epoch() != terrainEpoch()) return;
                                    subTilesRecolored.incrementAndGet();
                                    int baseX = sx * 64, baseZ = sz * 64;
                                    for (int z = baseZ; z < baseZ + 64; z++) Arrays.fill(pixels, z * TILE + baseX, z * TILE + baseX + 64, 0);
                                    final int[] patchPixels = pixels;
                                    synchronized (lock) {
                                        RegionData north = needsNeighbours ? regions.get(northKey) : null;
                                        RegionData west = needsNeighbours ? regions.get(westKey) : null;
                                        BlockColors.Neighbors neighbors = (x, z) -> nearby(k, region, north, west, x, z);
                                        for (int dz = 0; dz < 4; dz++) for (int dx = 0; dx < 4; dx++) {
                                            int ci = (sz * 4 + dz) * 32 + (sx * 4 + dx);
                                            region.columns.forEachChunk(ci, ci + 1, c -> {
                                                int px = c.x() - startX, pz = c.z() - startZ;
                                                if (px < 0 || pz < 0 || px >= TILE || pz >= TILE) return;
                                                int rgb = blockColors.color(c, k.layer, k.height, renderRequest, neighbors);
                                                patchPixels[pz * TILE + px] = 0xff000000 | rgb;
                                            });
                                        }
                                    }
                                }
                            }
                            synchronized (lock) { anyHolder[0] = !region.columns.isEmpty(); evictRegions(); }
                            continue;
                        }
                        subTilesRecolored.addAndGet(64);
                    }
                    for (int chunkStart = 0; chunkStart < 1024; chunkStart += 16) {
                        if (gen != generation.get() || source.epoch() != terrainEpoch()) return;
                        synchronized (lock) {
                            RegionData north = needsNeighbours ? regions.get(northKey) : null;
                            RegionData west = needsNeighbours ? regions.get(westKey) : null;
                            BlockColors.Neighbors neighbors = (x, z) -> nearby(k, region, north, west, x, z);
                            if (key.lod == 0) {
                                final int[] fullPixels = pixels;
                                region.columns.forEachChunk(chunkStart, chunkStart + 16, c -> {
                                    int px = c.x() - startX, pz = c.z() - startZ;
                                    if (px < 0 || pz < 0 || px >= TILE || pz >= TILE) return;
                                    int rgb = blockColors.color(c, k.layer, k.height, renderRequest, neighbors);
                                    fullPixels[pz * TILE + px] = 0xff000000 | rgb;
                                    anyHolder[0] = true;
                                });
                            } else {
                                region.columns.forEachChunk(chunkStart, chunkStart + 16, c -> {
                                    int px = (c.x() - startX) / step, pz = (c.z() - startZ) / step;
                                    if (px < 0 || pz < 0 || px >= TILE || pz >= TILE) return;
                                    int i = pz * TILE + px, rgb = blockColors.color(c, k.layer, k.height, renderRequest, neighbors);
                                    counts[i]++; red[i] += rgb >> 16 & 255; green[i] += rgb >> 8 & 255; blue[i] += rgb & 255;
                                });
                            }
                            if (chunkStart + 16 >= 1024) evictRegions();
                        }
                    }
                }
                boolean any = anyHolder[0];
                int[] finalPixels;
                if (key.lod == 0) {
                    finalPixels = any ? pixels : EMPTY_PIXELS;
                } else {
                    finalPixels = new int[TILE * TILE];
                    boolean opaque = renderRequest.opaqueCoverage();
                    int stepArea = step * step;
                    for (int i = 0; i < finalPixels.length; i++) if (counts[i] != 0) {
                        int count = counts[i], alpha = opaque ? 255 : Math.max(1, (int)(255L * count / stepArea));
                        finalPixels[i] = alpha << 24 | (red[i]/count) << 16 | (green[i]/count) << 8 | (blue[i]/count); any = true;
                    }
                    if (!any) finalPixels = EMPTY_PIXELS;
                }
                cacheFlatTile(key, buildRevision, source.epoch(), currentColorStamp, renderRequest.lightingLevel(), finalPixels, any, draftColors, key.lod == 0 && any ? subStamps : null);
                boolean current;
                synchronized (lock) {
                    // The stamp read before building: changes made meanwhile leave the tile stale and rebuild it.
                    if (gen == generation.get() && source.epoch() == terrainEpoch()) {
                        readyTiles.add(new TilePixels(key, finalPixels, buildRevision, gen, any, false, source, draftColors, renderRequest.lightingLevel())); tilesBuilt.incrementAndGet();
                    }
                    current = buildRevision == tileStamp(key);
                    evictRegions();
                }
                queueRenderTileWrite(key, buildRevision, source, finalPixels, canonicalLighting && current && (!any || !draftColors));
            } catch (RuntimeException ex) {
                LOG.error("Terrain tile build failed for {}", key, ex);
                synchronized (lock) { if (gen == generation.get() && epoch == terrainEpoch()) { tileFaults.put(key, new TileFault(gen, rev)); message = translate("tile_build_failed", key.dimension(), key.x(), key.z(), ex.getMessage()); } }
            }
            finally { synchronized (lock) { if (gen == generation.get() && epoch == terrainEpoch()) pendingTiles.remove(key); } }
        });
    }
    private void uploadReady() {
        moe.liar.yangworldmap.client.render.GpuBudget.setLimit(gpuBudget);
        long deadline = System.nanoTime() + 1_000_000L; int bytes = 0;
        List<TilePixels> deferred = null;
        try {
            for (int count = 0, polled = 0; count < 4 && polled < 16 && bytes < (4 << 20) && (count == 0 || System.nanoTime() < deadline); polled++) {
                TilePixels p = readyTiles.poll(); if (p == null) break;
                if (p.generation != generation.get() || p.source.epoch() != terrainEpoch()) continue;
                TextureEntry old = textures.get(p.key);
                if (old != null && old.pins > 0) { if (deferred == null) deferred = new ArrayList<>(4); deferred.add(p); continue; }
                count++;
                if (!p.any) {
                    synchronized (lock) {
                        if (p.revision != tileStamp(p.key)) continue;
                        if (emptyTiles.size() >= 4096) emptyTiles.clear();
                        emptyTiles.put(p.key, p.revision);
                    }
                    if (old != null) releaseTexture(p.key, old); continue;
                }
            synchronized (lock) { emptyTiles.remove(p.key); }
            if (old == null) {
                Object account = new Object(); TileKey key = p.key;
                moe.liar.yangworldmap.client.render.GpuBudget.registerOwner(account, 1, () -> {
                    TextureEntry victim = textures.get(key);
                    if (victim != null && victim.account == account) releaseTexture(key, victim);
                    else moe.liar.yangworldmap.client.render.GpuBudget.release(account);
                });
                if (!moe.liar.yangworldmap.client.render.GpuBudget.reserve(account,(long)TILE*TILE*4)) { moe.liar.yangworldmap.client.render.GpuBudget.release(account); deferTile(key); continue; }
                NativeImage image = new NativeImage(TILE,TILE,false); for (int z=0; z<TILE; z++) for (int x=0; x<TILE; x++) image.setPixel(x,z,p.pixels[z*TILE+x]);
                Identifier id = Identifier.fromNamespaceAndPath("yangworldmap", "tile/g" + p.generation + "/d" + hash(p.key.dimension) + "/v" + hash(p.key.request.toString()) + "/l" + signed(p.key.layer) + "/" + p.key.lod + "/" + signed(p.key.x) + "_" + signed(p.key.z));
                DynamicTexture texture = new moe.liar.yangworldmap.client.render.FilterableDynamicTexture(() -> id.toString(), image); Minecraft.getInstance().getTextureManager().register(id,texture);
                TextureEntry entry = new TextureEntry(id,p.revision,++uploadedContentSequence,texture,account);
                entry.needsRefresh = p.needsRefresh; entry.draftColors = p.draftColors; entry.lightingLevel = p.lightingLevel;
                textures.put(p.key,entry); textureAccounts.put(id,entry); bytes += TILE*TILE*4; texturesCreated++;
            } else {
                NativeImage image = old.texture.getPixels(); texturesUpdated++;
                if (image == null) { releaseTexture(p.key, old); continue; }
                int minX=TILE, minZ=TILE, maxX=-1, maxZ=-1;
                for (int z=0; z<TILE; z++) for (int x=0; x<TILE; x++) {
                    int value=p.pixels[z*TILE+x]; if (image.getPixel(x,z) == value) continue;
                    image.setPixel(x,z,value); minX=Math.min(minX,x); minZ=Math.min(minZ,z); maxX=Math.max(maxX,x); maxZ=Math.max(maxZ,z);
                }
                if (maxX >= minX) {
                    int width=maxX-minX+1, height=maxZ-minZ+1;
                    RenderSystem.getDevice().createCommandEncoder().writeToTexture(old.texture.getTexture(),image,0,0,minX,minZ,width,height,minX,minZ);
                    old.change = new MapTile.Change(old.uploadedContentRevision, minX, minZ, maxX+1, maxZ+1, TILE, TILE);
                    old.uploadedContentRevision = ++uploadedContentSequence;
                    bytes += width*height*4;
                }
                old.revision = p.revision; old.builtAt = System.nanoTime(); old.needsRefresh = p.needsRefresh; old.draftColors = p.draftColors; old.lightingLevel = p.lightingLevel;
            }
        }
        } finally { if (deferred != null) readyTiles.addAll(deferred); }
    }
    /** Pin returned tiles until the renderer has finished using the submitted draw commands. */
    public void pinTiles(List<MapTile> tiles) {
        for (MapTile tile : tiles) { TextureEntry entry = textureAccounts.get(tile.texture()); if (entry != null) { entry.pins++; moe.liar.yangworldmap.client.render.GpuBudget.pin(entry.account); } }
    }
    /** Release one matching pin for each tile passed to pinTiles. */
    public void unpinTiles(List<MapTile> tiles) {
        for (MapTile tile : tiles) { TextureEntry entry = textureAccounts.get(tile.texture()); if (entry != null && entry.pins > 0) { entry.pins--; moe.liar.yangworldmap.client.render.GpuBudget.unpin(entry.account); } }
    }
    private void releaseTexture(TileKey key, TextureEntry entry) { texturesReleased++;
        textures.remove(key); textureAccounts.remove(entry.id); Minecraft.getInstance().getTextureManager().release(entry.id); moe.liar.yangworldmap.client.render.GpuBudget.release(entry.account);
    }
    private static String signed(int n) { return n < 0 ? "n" + -(long)n : "p" + n; }
    /** Called on the client thread after resource reload. */
    public void refreshColors() {
        StringBuilder sources = new StringBuilder();
        try (var packs = Minecraft.getInstance().getResourceManager().listPacks()) {
            packs.forEachOrdered(pack -> sources.append(pack.packId()).append('\n'));
        }
        String packs = sources.toString();
        synchronized (lock) {
            renderPackKey = packs;
            renderEpoch++;
        }
        blockColors.reset(packs);
        invalidateColors();
    }
    private void invalidateColors() { synchronized (lock) { revision++; colorStamp = ++contentStamp; colorInvalidations++; } }
    private void releaseTextures() { for (TextureEntry e : textures.values()) { Minecraft.getInstance().getTextureManager().release(e.id); moe.liar.yangworldmap.client.render.GpuBudget.release(e.account); } textures.clear(); textureAccounts.clear(); }

    private void syncFlatRenderEpoch() {
        long epoch = renderEpoch;
        if (flatRenderEpoch == epoch) return;
        clearFlatTileState();
        releaseTextures();
        flatRenderEpoch = epoch;
    }
    public moe.liar.yangworldmap.client.render.CpuBudget.Usage cpuBudgetUsage() { return moe.liar.yangworldmap.client.render.CpuBudget.usage(); }
    public String status() { synchronized (lock) { BackfillProgress p = backfillProgress(); var budget = cpuBudgetUsage(); return message + (saveError.isEmpty() ? "" : translate("status_separator") + saveError) + (recording ? "" : translate("status_recording_paused")) + (diskWrites ? "" : translate("status_disk_writes_disabled")) + (memoryPaused ? translate("status_memory_paused") : "") + (budget.shrinkPending() ? translate("status_budget_pending", budget.usedBytes(), budget.requestedLimitBytes(), budget.effectiveLimitBytes()) : "") + translate("status_counts", droppedRegions, missedChunks, dirtyChunks.size(), unloadedChunks.size(), MAX_UNLOADED, failed.size(), readOnly.size()) + (p.running() ? translate("status_backfill", p.completed(), p.total()) : ""); } }
    /** Clears the active instance only. An unknown identity never means all instances. */
    public void clearCache() { clearCache(instance); }
    private void cancelExport() { CompletableFuture<Path> f = activeExport; if (f != null) f.cancel(false); }
    public void clearCache(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) { message = translate("clear_identity_pending"); return; }
        cancelBackfill(); cancelExport();
        if (!flushResult().success()) return;
        boolean current = instanceId.equals(instance);
        if (current) {
            clearFlatPixelCache(); clearPendingTileWrites();
            synchronized (lock) { nextGeneration(); regions.clear(); availability.clear(); summaries.clear(); summaryBounds.clear(); summaryBoundsDirty = false; summaryMissing.clear(); summaryLoading.clear(); regionRevisions.clear(); unloadedChunks.clear(); deferredChunks.clear(); chunkFailures.clear(); tileRetryAt.clear(); failed.clear(); readOnly.clear(); loading.clear(); pendingTiles.clear(); emptyTiles.clear(); tileStamps.clear(); colorStamp = ++contentStamp; dirtyChunks.clear(); enqueueLoaded(); revision++; }
            synchronized (lock) { publishTerrain(); }
            releaseTextures(); readyTiles.clear(); snapshotBuilder = null;
        }
        Path terrain = root.resolve("terrain").resolve(hash(instanceId));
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
                                List<ExportMarker> waypoints, List<ExportArea> claims, List<ExportPolyline> polylines) {
        public static final ExportOptions PLAIN = new ExportOptions(null, false, false, List.of(), List.of(), List.of());
        public ExportOptions {
            waypoints = waypoints == null ? List.of() : List.copyOf(waypoints);
            claims = claims == null ? List.of() : List.copyOf(claims);
            polylines = polylines == null ? List.of() : List.copyOf(polylines);
        }
    }
    public ExportProgress exportProgress() { return exportProgress; }
    /** Inclusive horizontal block bounds covering recorded non-empty regions for the given dimension and layer, or null when empty. */
    public int[] recordedHorizontalBounds(String dim, int layer) {
        Objects.requireNonNull(dim);
        String inst; int height; boolean useDisk;
        int minRx = Integer.MAX_VALUE, minRz = Integer.MAX_VALUE, maxRx = Integer.MIN_VALUE, maxRz = Integer.MIN_VALUE;
        Set<Long> emptyInMemory = new HashSet<>();
        synchronized (lock) {
            if (closed || instance.isEmpty()) return null;
            inst = instance; height = layerHeight; useDisk = diskWrites;
            for (var entry : regions.entrySet()) {
                Key k = entry.getKey();
                if (!k.instance.equals(inst) || !k.dimension.equals(dim) || k.layer != layer || k.height != height) continue;
                if (entry.getValue().columns.isEmpty()) { emptyInMemory.add(pack(k.rx, k.rz)); continue; }
                minRx = Math.min(minRx, k.rx); maxRx = Math.max(maxRx, k.rx);
                minRz = Math.min(minRz, k.rz); maxRz = Math.max(maxRz, k.rz);
            }
        }
        if (useDisk) {
            Path dir = path(new Key(inst, dim, layer, height, 0, 0)).getParent();
            if (dir != null && Files.isDirectory(dir)) {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.ywm")) {
                    for (Path file : files) {
                        String name = file.getFileName().toString();
                        int dot = name.lastIndexOf('.');
                        int sep = name.indexOf('_');
                        if (sep <= 0 || dot <= sep + 1) continue;
                        try {
                            int rx = Integer.parseInt(name.substring(0, sep));
                            int rz = Integer.parseInt(name.substring(sep + 1, dot));
                            if (emptyInMemory.contains(pack(rx, rz))) continue;
                            try {
                                Summary summary = readCurrentSummary(new Key(inst, dim, layer, height, rx, rz), fileVersion(file));
                                if (summary != null && summary.count() == 0) continue;
                            } catch (IOException ignored) { }
                            minRx = Math.min(minRx, rx); maxRx = Math.max(maxRx, rx);
                            minRz = Math.min(minRz, rz); maxRz = Math.max(maxRz, rz);
                        } catch (NumberFormatException ignored) { }
                    }
                } catch (IOException ignored) { }
            }
        }
        if (minRx > maxRx || minRz > maxRz) return null;
        int minX = (int) Math.max(Integer.MIN_VALUE, (long) minRx * REGION);
        int minZ = (int) Math.max(Integer.MIN_VALUE, (long) minRz * REGION);
        int maxX = (int) Math.min(Integer.MAX_VALUE, (long) maxRx * REGION + REGION - 1L);
        int maxZ = (int) Math.min(Integer.MAX_VALUE, (long) maxRz * REGION + REGION - 1L);
        return new int[]{minX, minZ, maxX, maxZ};
    }
    /** Exports recorded pixels asynchronously. Bounds are inclusive; progress counts processed block columns. */
    public CompletableFuture<Path> exportRegion(Path output, int layer, int minX, int minZ, int maxX, int maxZ) {
        return exportRegion(output, layer, minX, minZ, maxX, maxZ, ExportOptions.PLAIN);
    }
    /** Exports recorded pixels plus optional view styling and vector overlays asynchronously. */
    public CompletableFuture<Path> exportRegion(Path output, int layer, int minX, int minZ, int maxX, int maxZ, ExportOptions options) {
        long width = (long)maxX - minX + 1, height = (long)maxZ - minZ + 1;
        if (width <= 0 || height <= 0 || width > 64_000_000L || height > 64_000_000L || width * height > 64_000_000L)
            return CompletableFuture.failedFuture(new IllegalArgumentException("export dimensions"));
        long imageBytes = width * height * 4;
        // Reserve at least half the CPU cache budget for region data and PNG encoding.
        if (imageBytes > Math.min(cpuBudget / 2, Runtime.getRuntime().maxMemory() / 8))
            return CompletableFuture.failedFuture(new IllegalArgumentException(translate("export_memory_limit")));
        Objects.requireNonNull(output);
        ExportOptions opts = options == null ? ExportOptions.PLAIN : options;
        final long gen; final String inst, dim; final int regionHeight;
        final ViewRequest effectiveView;
        final Object exportAccount = new Object();
        CompletableFuture<Path> result = new CompletableFuture<>();
        synchronized (lock) {
            if (closed || instance.isEmpty()) return CompletableFuture.failedFuture(new IllegalStateException(translate("identity_or_closed")));
            if (exportProgress.running()) return CompletableFuture.failedFuture(new IllegalStateException(translate("export_running")));
            long dirtyBytes = 0; for (RegionData r : regions.values()) if (r.dirty) dirtyBytes += r.columns.bytes();
            if (dirtyBytes + imageBytes * 2 + WORK_RESERVE > cpuBudget) return CompletableFuture.failedFuture(new IllegalStateException(translate("export_dirty_memory_limit")));
            evictRegions(Math.max(0, cpuBudget - WORK_RESERVE - imageBytes * 2));
            if (!moe.liar.yangworldmap.client.render.CpuBudget.reserve(exportAccount, imageBytes * 2, null)) return CompletableFuture.failedFuture(new IllegalStateException(translate("export_memory_limit")));
            gen = generation.get(); inst = instance; dim = dimension; regionHeight = layerHeight;
            effectiveView = opts.view() != null ? opts.view() : defaultView();
            exportProgress = new ExportProgress(true, 0, width * height);
            activeExport = result;
        }
        boolean needNeighbors = effectiveView.shading() || effectiveView.contours();
        try { ioWorker.execute(() -> {
            Path temp = null; Throwable failure = null;
            try {
                synchronized (lock) { evictRegions(); }
                BufferedImage image = new BufferedImage((int)width,(int)height,BufferedImage.TYPE_INT_ARGB);
                for (int rz=Math.floorDiv(minZ,REGION); rz<=Math.floorDiv(maxZ,REGION); rz++) for (int rx=Math.floorDiv(minX,REGION); rx<=Math.floorDiv(maxX,REGION); rx++) {
                    if (result.isCancelled() || gen != generation.get() || Thread.currentThread().isInterrupted()) throw new CancellationException();
                    Key k=new Key(inst,dim,layer,regionHeight,rx,rz); RegionData r;
                    Key northKey = needNeighbors ? new Key(inst, dim, layer, regionHeight, rx, rz - 1) : null;
                    Key westKey = needNeighbors ? new Key(inst, dim, layer, regionHeight, rx - 1, rz) : null;
                    synchronized (lock) { r = regions.get(k); }
                    if (r == null) r = loadRegionSync(k, gen);
                    if (r == null) throw new IOException(translate("region_unreadable", rx, rz));
                    RegionData loadedNorth = needNeighbors ? ensureExportNeighbor(northKey, gen) : null;
                    RegionData loadedWest = needNeighbors ? ensureExportNeighbor(westKey, gen) : null;
                    synchronized (lock) {
                        if (!active(k, gen) || result.isCancelled()) throw new CancellationException();
                        RegionData region = regions.get(k);
                        if (region == null) region = r;
                        RegionData north = northKey == null ? null : regions.getOrDefault(northKey, loadedNorth);
                        RegionData west = westKey == null ? null : regions.getOrDefault(westKey, loadedWest);
                        RegionData current = region;
                        for (MapColumn c : current.columns.values()) if (c.x()>=minX && c.x()<=maxX && c.z()>=minZ && c.z()<=maxZ)
                            image.setRGB(c.x()-minX,c.z()-minZ,blockColors.color(c,k.layer,k.height,effectiveView,(x,z)->nearby(k,current,north,west,x,z)));
                        long x0 = Math.max((long)minX, (long)rx * REGION), x1 = Math.min((long)maxX, (long)rx * REGION + REGION - 1);
                        long z0 = Math.max((long)minZ, (long)rz * REGION), z1 = Math.min((long)maxZ, (long)rz * REGION + REGION - 1);
                        exportProgress = new ExportProgress(true, exportProgress.completed() + (x1 - x0 + 1) * (z1 - z0 + 1), width * height);
                        evictRegions();
                    }
                }
                if (result.isCancelled() || gen != generation.get() || Thread.currentThread().isInterrupted()) throw new CancellationException();
                ExportOverlays.render(image, minX, minZ, maxX, maxZ, opts);
                Path absolute = output.toAbsolutePath();
                if (absolute.getParent() != null) Files.createDirectories(absolute.getParent());
                temp = Files.createTempFile(absolute.getParent(), ".ywm-export-", ".png");
                if (!ImageIO.write(image,"PNG",temp.toFile())) throw new IOException("PNG writer unavailable");
                if (result.isCancelled() || gen != generation.get()) throw new CancellationException();
                atomicMove(temp, absolute, true);
            } catch (Throwable ex) { failure = ex; }
            finally {
                if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
                moe.liar.yangworldmap.client.render.CpuBudget.release(exportAccount);
                synchronized (lock) {
                    if (activeExport == result) activeExport = null;
                    evictRegions();
                    exportProgress = new ExportProgress(false, exportProgress.completed(), exportProgress.total());
                }
            }
            if (failure == null) result.complete(output);
            else {
                result.completeExceptionally(failure);
                if (failure instanceof Error err) throw err;
            }
        }); } catch (RejectedExecutionException ex) {
            moe.liar.yangworldmap.client.render.CpuBudget.release(exportAccount);
            synchronized (lock) { if (activeExport == result) activeExport = null; exportProgress = new ExportProgress(false, 0, width * height); }
            result.completeExceptionally(ex);
        }
        return result;
    }
    private RegionData loadRegionSync(Key k, long gen) throws Exception {
        try { return worker.submit(() -> loadNow(k, gen)).get(); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw ex; }
        catch (ExecutionException ex) { throw ex.getCause() instanceof Exception cause ? cause : new IOException(ex.getCause()); }
    }
    private RegionData ensureExportNeighbor(Key k, long gen) {
        if (k == null) return null;
        synchronized (lock) {
            RegionData cached = regions.get(k);
            if (cached != null) return cached;
        }
        if (!Files.exists(path(k))) return null;
        try { return loadRegionSync(k, gen); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); return null; }
        catch (Exception ignored) { return null; }
    }
    /** Attempts to save before shutdown. On failure the engine stays open so saving can be retried. */
    public SaveResult closeResult() {
        if (closed) return new SaveResult(true, 0, "");
        cancelBackfill(); cancelExport(); SaveResult saved = flushResult(); if (!saved.success()) return saved;
        synchronized (lock) { closed = true; regionLeases.clear(); nextGeneration(); }
        clearFlatPixelCache(); clearPendingTileWrites();
        flatPixels.close();
        backfillWorker.shutdownNow(); worker.shutdownNow(); ioWorker.shutdownNow(); releaseTextures(); readyTiles.clear(); moe.liar.yangworldmap.client.render.CpuBudget.release(terrainAccount);
        return saved;
    }
    @Override public void close() { closeResult(); }

    private record Key(String instance,String dimension,int layer,int height,int rx,int rz) { }
    private record BoundsKey(String instance, String dimension, int layer, int height) { }
    private static final class RegionData { final RegionColumns columns = new RegionColumns(); final long[] chunkRevisions=new long[1024]; boolean dirty, sessionOnly; long revision; }
    private static final class SnapshotBuilder {
        final int cx, cz, minY, layer, browseLayer, height, reference, logicalHeight; final boolean hasCeiling; final LevelChunk chunk; final LevelChunkSection[] sections; final DataLayer[] lights; int next;
        SnapshotBuilder(int cx, int cz, LevelChunk chunk, int layer, int browseLayer, int height, int reference, boolean hasCeiling, int logicalHeight) {
            this.cx=cx; this.cz=cz; this.chunk=chunk; this.minY=chunk.getMinY(); this.layer=layer; this.browseLayer=browseLayer; this.height=height; this.reference=reference;
            this.hasCeiling=hasCeiling; this.logicalHeight=logicalHeight;
            sections=new LevelChunkSection[chunk.getSections().length]; lights=new DataLayer[sections.length];
        }
    }
    private record TileKey(String dimension,int layer,int lod,int x,int z,ViewRequest request) { }
    private static final class TextureEntry {
        final Identifier id; final DynamicTexture texture; final Object account; long revision, uploadedContentRevision, builtAt = System.nanoTime(); int pins, lightingLevel = -1; boolean needsRefresh, draftColors; MapTile.Change change;
        TextureEntry(Identifier id, long revision, long uploadedContentRevision, DynamicTexture texture, Object account) { this.id=id; this.revision=revision; this.uploadedContentRevision=uploadedContentRevision; this.texture=texture; this.account=account; }
    }
    private record TilePixels(TileKey key,int[] pixels,long revision,long generation,boolean any,boolean needsRefresh,TileSource source,boolean draftColors,int lightingLevel) { }
}
