package moe.liar.yangworldmap.terrain;

import moe.liar.yangworldmap.terrain.FlatTileBuilder.Mode;
import moe.liar.yangworldmap.terrain.FlatTileBuilder.Session;
import moe.liar.yangworldmap.cache.GpuBudget;
import moe.liar.yangworldmap.client.platform.DynamicMapTexture;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileKey;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileQuery;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileSource;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileStats;
import moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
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

/** Schedules visible and speculative flat tiles and owns their render-thread textures. */
final class FlatTilePipeline {
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();
    static final int TILE = TerrainFiles.REGION;
    private static final long TEXTURE_BYTES = DynamicMapTexture.estimatedGpuBytes(TILE, TILE, true);
    static final int MAX_LOD = 6;

    private final TerrainEngine engine;
    final LinkedHashMap<TileKey, TextureEntry> textures = new LinkedHashMap<>(32, .75f, true);
    private final Map<Identifier, TextureEntry> textureAccounts = new HashMap<>();
    // One worker ticket per queued key. The worker selects priority at dispatch, so flush barriers
    // still wait for all earlier submissions and promoting a prefetch never submits a second ticket.
    private static final int MAX_PENDING = 8;
    private final LinkedHashMap<TileKey, TileJob> visible = new LinkedHashMap<>();
    private final LinkedHashMap<TileKey, TileJob> previews = new LinkedHashMap<>();
    private TileJob running;
    final Map<TileKey, Long> emptyTiles = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<TileKey, Long> entry) { return size() > 4096; }
    };
    final FlatTileBuilder.Cache cache = new FlatTileBuilder.Cache();
    private final FlatTileFallback fallbackPlanner = new FlatTileFallback(textures, this::knownEmpty);
    final LinkedHashMap<TileKey, Long> tileRetryAt = new LinkedHashMap<>();
    private record TileFault(long generation, long revision) { }
    final Map<TileKey, TileFault> tileFaults = new HashMap<>();
    final ConcurrentLinkedQueue<TilePixels> readyTiles = new ConcurrentLinkedQueue<>();
    final ConcurrentLinkedQueue<TilePixels> readyPreviews = new ConcurrentLinkedQueue<>();
    private long uploadedContentSequence;
    private long flatRenderEpoch;
    private volatile TileQuery lastTileQuery = new TileQuery(0, 0, 0, 0);
    private volatile boolean lastQueryHadWanted;
    private final AtomicLong tilesRequested = new AtomicLong(), tilesBuilt = new AtomicLong();
    private long texturesCreated, texturesUpdated, texturesReleased;

    FlatTilePipeline(TerrainEngine engine) {
        this.engine = engine;
    }

    boolean hasReadyTiles() { return !readyTiles.isEmpty() || !readyPreviews.isEmpty(); }
    boolean lastQueryIncomplete() { return lastQueryHadWanted; }

    /** Clear flat tile bookkeeping when the render source changes. Call on the render thread. */
    void clearFlatTileState() {
        cache.entries.clear();
        synchronized (engine.lock) {
            visible.clear();
            previews.clear();
            emptyTiles.clear();
            tileRetryAt.clear();
            tileFaults.clear();
            readyTiles.clear();
            readyPreviews.clear();
        }
    }

    void clearTileFaults() {
        tileFaults.clear();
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
        // Bounds are half-open. Dividing nextDown(0) by the tile size underflows to -0.0.
        int x0 = (int) Math.floor(minX / size), x1 = (int) Math.ceil(maxX / size) - 1;
        int z0 = (int) Math.floor(minZ / size), z1 = (int) Math.ceil(maxZ / size) - 1;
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
                long rev = engine.versions.stamp(keys[i]);
                revs[i] = rev;
                empties[i] = Objects.equals(emptyTiles.get(keys[i]), rev);
            }
        }
        for (int i = 0; i < total; i++) {
            if (empties[i]) continue;
            TileKey key = keys[i];
            TextureEntry entry = entries[i];
            long rev = revs[i];
            if (entry != null && !entry.needsRefresh) result.add(mapTile(key, entry));
            else missingCoverage.add(key);
            boolean lightingMismatch = entry != null && entry.lightingLevel != request.lightingLevel();
            boolean stale = entry == null || lightingMismatch || entry.needsRefresh
                    || (entry.revision < rev || entry.draftColors && engine.renderColorsReady(request))
                    && flatRefreshDue(key, entry.builtAt);
            if (stale) wanted.add(new TileRequest(key, rev, entry == null));
        }
        if (!missingCoverage.isEmpty()) fallbackPlanner.addFallbacks(missingCoverage, request, fallback);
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

    private Set<TileKey> knownEmpty(Set<TileKey> candidates) {
        Set<TileKey> empty = new HashSet<>();
        synchronized (engine.lock) {
            for (TileKey key : candidates) {
                Long rev = emptyTiles.get(key);
                if (rev != null && rev == engine.versions.stamp(key)) empty.add(key);
            }
        }
        return empty;
    }

    private static MapTile mapTile(TileKey key, TextureEntry entry) {
        int size = TILE << key.lod();
        return new MapTile(entry.id, key.x() * size, key.z() * size, size, entry.uploadedContentRevision, entry.change);
    }

    TileStats tileStats() {
        long touches, invalidations;
        synchronized (engine.lock) { touches = engine.versions.touches(); invalidations = engine.versions.invalidations(); }
        return new TileStats(tilesRequested.get(), tilesBuilt.get(), texturesCreated, texturesUpdated, texturesReleased,
                textures.size(), textures.values().stream().mapToInt(e -> e.pins).sum(), touches, invalidations, lastTileQuery);
    }

    private record TileRequest(TileKey key, long revision, boolean missing) { }

    private boolean flatRefreshDue(TileKey key, long builtAt) {
        int size = TILE << key.lod(), x = key.x() * size, z = key.z() * size;
        return System.nanoTime() - builtAt >= Math.max(500_000_000L << key.lod(), engine.renderRefreshNanos(key.dimension(), x, z, x + size - 1, z + size - 1));
    }

    private void deferTile(TileKey key) {
        synchronized (engine.lock) {
            if (!tileRetryAt.containsKey(key) && tileRetryAt.size() >= 4096) tileRetryAt.remove(tileRetryAt.keySet().iterator().next());
            tileRetryAt.put(key, System.nanoTime() + 1_000_000_000L);
        }
    }

    boolean preloadOverview(double x, double z, ViewRequest request) {
        syncFlatRenderEpoch();
        // Admit a batch together. Retrying a partially accepted batch would repeatedly read misses.
        synchronized (engine.lock) {
            if (backlog() > MAX_PENDING - 4 || !previews.isEmpty() || !readyPreviews.isEmpty()
                    || running != null && running.mode() == Mode.CACHE_ONLY) return false;
        }
        // Four nearest 4096-block tiles cover the player even at a quadrant boundary.
        int lod = 3, size = TILE << lod;
        int x0 = (int) Math.floor(x / size - .5), z0 = (int) Math.floor(z / size - .5);
        ViewRequest slot = request.cacheKey(lod);
        for (int dz = 0; dz < 2; dz++) for (int dx = 0; dx < 2; dx++) {
            TileKey key = new TileKey(engine.dimension, -1, lod, x0 + dx, z0 + dz, slot);
            if (textures.containsKey(key)) continue;
            long rev;
            synchronized (engine.lock) { rev = engine.versions.stamp(key); }
            schedule(key, request, rev, true);
        }
        return true;
    }

    void requestTile(TileKey key, ViewRequest view, long revision) {
        schedule(key, view, revision, false);
    }

    private int backlog() {
        return visible.size() + previews.size() + (running == null ? 0 : 1) + readyTiles.size() + readyPreviews.size();
    }

    private void schedule(TileKey key, ViewRequest view, long revision, boolean preload) {
        synchronized (engine.lock) {
            engine.refreshLoadFaults();
            TileFault fault = tileFaults.get(key);
            if (fault != null && fault.generation() == engine.generation.get() && fault.revision() == revision) return;
            tileFaults.remove(key);
            if (visible.containsKey(key) || running != null && running.key().equals(key) && running.session().current(engine)) return;
            boolean queued = previews.containsKey(key);
            if (queued && preload) return;
            if (!queued && (backlog() >= MAX_PENDING || TerrainEngine.coolingDown(tileRetryAt, key, System.nanoTime()))) return;
            if (alreadyReady(readyTiles, key, view) || alreadyReady(readyPreviews, key, view)) return;
            tileRetryAt.remove(key);
            TextureEntry resident = textures.get(key);
            Mode mode = preload ? Mode.CACHE_ONLY : resident == null ? Mode.FIRST_VISIBLE : Mode.REFRESH;
            boolean readDisk = resident == null || resident.draftColors || resident.lightingLevel != view.lightingLevel();
            var session = new Session(engine.instance, engine.layerHeight, engine.generation.get(), engine.terrainEpoch());
            var job = new TileJob(session, key, view, revision, mode, readDisk);
            if (queued) previews.remove(key);
            var queue = preload ? previews : visible;
            queue.put(key, job);
            if (queued) return;
            try {
                engine.worker.execute(this::runNext);
                tilesRequested.incrementAndGet();
            } catch (java.util.concurrent.RejectedExecutionException ex) {
                queue.remove(key);
                if (!engine.closed) throw ex;
            }
        }
    }

    private static boolean alreadyReady(ConcurrentLinkedQueue<TilePixels> queue, TileKey key, ViewRequest view) {
        for (TilePixels ready : queue) {
            if (ready.key.equals(key) && ready.lightingLevel == view.lightingLevel()) return true;
        }
        return false;
    }

    private record TileJob(Session session, TileKey key, ViewRequest view, long revision, Mode mode, boolean readDisk) {}

    private void runNext() {
        TileJob job;
        synchronized (engine.lock) {
            var next = (visible.isEmpty() ? previews : visible).pollFirstEntry();
            if (next == null) return; // Cleared while this ticket was waiting on the worker.
            running = job = next.getValue();
        }
        TileKey key = job.key();
        Session session = job.session();
        try {
            if (!session.current(engine)) return;
            var source = FlatTileBuilder.source(engine, key);
            long revision = engine.tileStamp(key);
            var builder = new FlatTileBuilder(engine, cache, session, job.view(), job.mode());
            boolean cold = job.mode() != Mode.REFRESH;
            var result = builder.lookup(key, revision, source, job.readDisk(), cold);
            boolean rebuilt = result == null;
            if (rebuilt) {
                if (job.mode() == Mode.CACHE_ONLY && !engine.renderTileCache.hasPyramidLevel(source, key.lod() - 1)
                        && !engine.renderTileCache.hasPyramidLevel(source, key.lod() - 2)) return;
                result = builder.build(key, revision);
                switch (result.status()) {
                    case WAITING -> {
                        if (job.mode() != Mode.CACHE_ONLY && session.current(engine)) deferTile(key);
                        return;
                    }
                    case CANCELLED -> { return; }
                    case PARTIAL -> { if (!result.hasPixels()) return; }
                    case EMPTY -> { if (job.mode() == Mode.CACHE_ONLY) return; }
                    case READY -> { }
                }
            }
            if (!session.current(engine)) return;
            int[] display = TileLighting.display(result.pixels(), result.lightMap(), key.layer() < 0, job.view());
            var prepared = cold && result.hasPixels()
                    ? DynamicMapTexture.prepareFromPixels(TILE, TILE, display, true, false) : null;
            synchronized (engine.lock) {
                if (!session.current(engine)) return;
                var ready = job.mode() == Mode.CACHE_ONLY ? readyPreviews : readyTiles;
                ready.add(new TilePixels(key, display, revision, session.generation(), result.hasPixels(),
                        result.partial(), source, result.draft(), job.view().lightingLevel(), prepared));
                if (rebuilt) tilesBuilt.incrementAndGet();
            }
        } catch (RuntimeException ex) {
            LOG.error("Terrain tile build failed for {} ({})", key, job.mode(), ex);
            synchronized (engine.lock) {
                if (job.mode() != Mode.CACHE_ONLY && session.current(engine)) {
                    tileFaults.put(key, new TileFault(session.generation(), job.revision()));
                    engine.message = TerrainEngine.translate("tile_build_failed", key.dimension(), key.x(), key.z(), ex.getMessage());
                }
            }
        } finally {
            synchronized (engine.lock) { running = null; }
        }
    }

    void uploadReady() {
        if (!hasReadyTiles()) return;
        GpuBudget.setLimit(engine.gpuBudget);
        var budget = engine.frameBudget().flat();
        long start = System.nanoTime();
        long deadline = budget.deadline(start);
        List<TilePixels> deferred = null;
        try {
            for (int count = 0, polled = 0; count < 6 && polled < 24 && (count == 0 || System.nanoTime() < deadline); polled++) {
                // Workers only append. Leave the next unpinned tile at the head when this frame is full.
                var queue = readyTiles.isEmpty() ? readyPreviews : readyTiles;
                TilePixels p = queue.peek();
                if (p == null) break;
                if (p.generation != engine.generation.get() || p.source.epoch() != engine.terrainEpoch()) {
                    queue.remove();
                    continue;
                }
                TextureEntry old = textures.get(p.key);
                if (queue == readyPreviews && old != null) {
                    queue.remove();
                    continue;
                }
                if (old != null && old.pins > 0) {
                    if (deferred == null) deferred = new ArrayList<>(4);
                    deferred.add(queue.remove());
                    continue;
                }
                if (old != null && (p.needsRefresh && !old.needsRefresh
                        || old.lightingLevel == p.lightingLevel && p.revision < old.revision)) {
                    queue.remove();
                    continue;
                }
                if (p.any && !budget.tryStart(TEXTURE_BYTES, System.nanoTime(), deadline)) break;
                queue.remove();
                count++;
                if (!p.any) {
                    synchronized (engine.lock) {
                        if (p.revision != engine.versions.stamp(p.key)) continue;
                        emptyTiles.put(p.key, p.revision);
                    }
                    if (old != null) releaseTexture(p.key, old);
                    continue;
                }
                synchronized (engine.lock) { emptyTiles.remove(p.key); }
                if (old == null) {
                    // A refresh prepared only a diff. If its texture was evicted in flight,
                    // the next visible request prepares a full image on the worker.
                    if (p.prepared == null) continue;
                    Object account = new Object();
                    TileKey key = p.key;
                    GpuBudget.register(account, 1, () -> {
                        TextureEntry victim = textures.get(key);
                        if (victim != null && victim.account == account) releaseTexture(key, victim);
                        else GpuBudget.release(account);
                    });
                    if (!GpuBudget.reserve(account, TEXTURE_BYTES)) {
                        GpuBudget.release(account);
                        if (queue == readyTiles) deferTile(key);
                        continue;
                    }
                    Identifier id = Identifier.fromNamespaceAndPath("yangworldmap",
                            "tile/g" + p.generation + "/d" + TerrainEngine.hash(p.key.dimension())
                                    + "/v" + TerrainEngine.hash(p.key.request().toString())
                                    + "/l" + signed(p.key.layer()) + "/" + p.key.lod() + "/" + signed(p.key.x()) + "_" + signed(p.key.z()));
                    DynamicMapTexture texture;
                    try {
                        texture = DynamicMapTexture.wrapPrepared(id, p.prepared, true);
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
        clearFlatTileState();
        cache.entries.close();
        forceReleaseAllTextures();
    }

    static final class TextureEntry {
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

    record TilePixels(TileKey key, int[] pixels, long revision, long generation, boolean any,
                              boolean needsRefresh, TileSource source, boolean draftColors,
                              int lightingLevel, DynamicMapTexture.PreparedTile prepared) { }
}
