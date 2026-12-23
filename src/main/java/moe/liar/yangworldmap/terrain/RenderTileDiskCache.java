package moe.liar.yangworldmap.terrain;

import moe.liar.yangworldmap.terrain.TerrainEngine.FileVersion;
import moe.liar.yangworldmap.terrain.TerrainEngine.Key;
import moe.liar.yangworldmap.terrain.TerrainEngine.RawRenderTile;
import moe.liar.yangworldmap.terrain.TerrainEngine.RegionData;
import moe.liar.yangworldmap.terrain.TerrainEngine.RenderTile;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileKey;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileSource;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileStamp;
import moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest;
import moe.liar.yangworldmap.terrain.TerrainFiles.Summary;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/** Persistent `.tile` render cache lookup, fast directory/summary stamp validation, and coalesced async writes for {@link TerrainEngine}. */
final class RenderTileDiskCache {
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();
    static final long DEFAULT_MAX_CACHE_BYTES = 1024L << 20;
    private static final int MAX_PENDING_WRITES = 1024;
    private static final int MAX_BRANCH_LEVEL = 6;
    private static final int MAX_BRANCH_NODES = 16_384;
    private static final long FNV_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    private record PendingTileWrite(TileKey key, int lod, long buildRevision, TileSource source, int[] pixels, byte[] lightMap) { }
    private static final class DirIndex {
        volatile FileTime dirModified;
        final Set<Long> existingRegions;
        DirIndex(FileTime dirModified, Set<Long> existingRegions) {
            this.dirModified = dirModified;
            this.existingRegions = Collections.synchronizedSet(existingRegions);
        }
    }
    private record SummaryCacheEntry(FileVersion regionVer, FileVersion summaryVer, long revision) { }
    private record BranchKey(int level, int bx, int bz) { }
    private static <K, V> Map<K, V> synchronizedLruMap(int initialCapacity, int maxEntries) {
        return Collections.synchronizedMap(new LinkedHashMap<>(initialCapacity, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > maxEntries;
            }
        });
    }

    private static final class BranchCache {
        volatile FileTime dirModified;
        final Map<BranchKey, Long> nodes = synchronizedLruMap(256, MAX_BRANCH_NODES);
        BranchCache(FileTime dirModified) { this.dirModified = dirModified; }
    }

    private final TerrainEngine engine;
    private final Executor io;
    private final TileWriteQueue<Path, PendingTileWrite> pendingTileWrites = new TileWriteQueue<>();
    private final Map<Path, DirIndex> dirIndices = synchronizedLruMap(64, 512);
    private final Map<Path, BranchCache> branchCaches = synchronizedLruMap(64, 512);
    private final AtomicLong dirIndexVersion = new AtomicLong();
    private final Map<Key, SummaryCacheEntry> summaryCache = synchronizedLruMap(256, 32_768);
    private boolean tileWriteScheduled;
    private volatile boolean enabled = true;

    /** Affects only derived .tile files. Recorded columns and their metadata have a separate policy. */
    void setEnabled(boolean value) {
        if (enabled == value) return;
        synchronized (engine.diskIoLock) {
            enabled = value;
        }
        if (!value) {
            synchronized (pendingTileWrites) { pendingTileWrites.clear(); }
        }
    }

    private boolean writable() { return enabled && engine.diskWrites && !engine.closed; }
    private boolean writable(TileSource source) {
        return writable() && !source.instance().isEmpty() && source.epoch() == engine.renderEpoch;
    }

    RenderTileDiskCache(TerrainEngine engine, Executor io) {
        this.engine = engine;
        this.io = io;
    }

    static boolean usesPalette(ViewRequest request) {
        return "color".equals(request.mode())
                && !"map".equalsIgnoreCase(request.style())
                && !"vanilla".equalsIgnoreCase(request.style());
    }

    void clearPendingWrites() {
        synchronized (pendingTileWrites) {
            pendingTileWrites.clear();
        }
        dirIndexVersion.incrementAndGet();
        dirIndices.clear();
        branchCaches.clear();
        summaryCache.clear();
    }

    private void invalidateBranchAncestors(Path dir, int rx, int rz) {
        BranchCache cache = branchCaches.get(dir);
        if (cache == null) return;
        for (int level = 1; level <= MAX_BRANCH_LEVEL; level++) {
            cache.nodes.remove(new BranchKey(level, Math.floorDiv(rx, 1 << level), Math.floorDiv(rz, 1 << level)));
        }
    }

    private void updateDirIndexIncrementally(Path dir, Key key, FileVersion regionVer) {
        DirIndex index = dirIndices.get(dir);
        if (index != null) {
            long packed = TerrainEngine.pack(key.rx(), key.rz());
            if (regionVer != null && !regionVer.exists()) {
                index.existingRegions.remove(packed);
            } else {
                index.existingRegions.add(packed);
            }
            try {
                FileTime mtime = Files.getLastModifiedTime(dir);
                index.dirModified = mtime;
                BranchCache bc = branchCaches.get(dir);
                if (bc != null) bc.dirModified = mtime;
            } catch (IOException ignored) { }
        }
        invalidateBranchAncestors(dir, key.rx(), key.rz());
    }

    void invalidateRegion(Key key) {
        summaryCache.remove(key);
        Path dir = engine.path(key).getParent();
        if (dir != null) {
            if (dirIndices.get(dir) == null) dirIndexVersion.incrementAndGet();
            FileVersion ver = TerrainEngine.fileVersion(engine.path(key));
            updateDirIndexIncrementally(dir, key, ver);
        } else {
            dirIndexVersion.incrementAndGet();
        }
    }

    void invalidateRegion(Key key, FileVersion regionVer, FileVersion summaryVer, long revision) {
        if (regionVer != null && summaryVer != null) {
            summaryCache.put(key, new SummaryCacheEntry(regionVer, summaryVer, revision));
        } else {
            summaryCache.remove(key);
        }
        Path dir = engine.path(key).getParent();
        if (dir != null) {
            if (dirIndices.get(dir) == null) dirIndexVersion.incrementAndGet();
            updateDirIndexIncrementally(dir, key, regionVer);
        } else {
            dirIndexVersion.incrementAndGet();
        }
    }

    private DirIndex getDirIndex(Path dir) {
        if (dir == null) return null;
        long ver = dirIndexVersion.get();
        FileTime modified;
        try {
            if (!Files.isDirectory(dir)) {
                dirIndices.remove(dir);
                branchCaches.remove(dir);
                return null;
            }
            modified = Files.getLastModifiedTime(dir);
        } catch (IOException ex) {
            dirIndices.remove(dir);
            branchCaches.remove(dir);
            return null;
        }
        DirIndex cached = dirIndices.get(dir);
        if (cached != null && Objects.equals(cached.dirModified, modified)) return cached;
        Set<Long> regions = new HashSet<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.ywm")) {
            for (Path file : stream) {
                int[] coords = TerrainLayout.parseRegionFileName(file.getFileName().toString());
                if (coords != null) regions.add(TerrainEngine.pack(coords[0], coords[1]));
            }
        } catch (IOException ex) {
            return null;
        }
        DirIndex fresh = new DirIndex(modified, regions);
        if (dirIndexVersion.get() == ver) {
            dirIndices.put(dir, fresh);
            BranchCache bc = branchCaches.get(dir);
            if (bc != null && !Objects.equals(bc.dirModified, modified)) {
                bc.nodes.clear();
                bc.dirModified = modified;
            }
        }
        return fresh;
    }

    /** Fast check whether any region in the inclusive world block rectangle exists in memory or on disk. */
    boolean hasAnyRegionInFootprint(String inst, String dim, int layer, int height,
                                    int minX, int minZ, int maxX, int maxZ) {
        int rx0 = Math.floorDiv(minX, TerrainFiles.REGION);
        int rx1 = Math.floorDiv(maxX, TerrainFiles.REGION);
        int rz0 = Math.floorDiv(minZ, TerrainFiles.REGION);
        int rz1 = Math.floorDiv(maxZ, TerrainFiles.REGION);
        synchronized (engine.lock) {
            for (int rz = rz0; rz <= rz1; rz++) {
                for (int rx = rx0; rx <= rx1; rx++) {
                    Key k = new Key(inst, dim, layer, height, rx, rz);
                    RegionData r = engine.regions.get(k);
                    if (r != null && !r.columns.isEmpty()) return true;
                }
            }
        }
        Path dir = engine.path(new Key(inst, dim, layer, height, 0, 0)).getParent();
        DirIndex index = getDirIndex(dir);
        if (index == null || index.existingRegions.isEmpty()) return false;
        Set<Long> existing = index.existingRegions;
        synchronized (existing) {
            if ((long) (rx1 - rx0 + 1) * (rz1 - rz0 + 1) <= existing.size()) {
                for (int rz = rz0; rz <= rz1; rz++) {
                    for (int rx = rx0; rx <= rx1; rx++) {
                        if (existing.contains(TerrainEngine.pack(rx, rz))) return true;
                    }
                }
                return false;
            }
            for (long packed : existing) {
                int rx = (int) (packed >> 32);
                int rz = (int) packed;
                if (rx >= rx0 && rx <= rx1 && rz >= rz0 && rz <= rz1) return true;
            }
        }
        return false;
    }

    /** Fast check whether a single region file is known to exist in {@link DirIndex}. */
    Set<Long> existingRegionsSnapshot(Path dir) {
        DirIndex index = getDirIndex(dir);
        if (index == null) return null;
        synchronized (index.existingRegions) {
            return new HashSet<>(index.existingRegions);
        }
    }

    TileSource renderTileSource(String kind, String dim, int layer, String variant, ViewRequest request,
                                int lod, int x, int z, int minX, int minZ, int maxX, int maxZ) {
        String owner, packs;
        int height;
        long epoch;
        boolean usesPalette = usesPalette(request);
        synchronized (engine.lock) {
            owner = engine.instance;
            packs = usesPalette ? engine.renderPackKey : "";
            height = engine.layerHeight;
            epoch = engine.renderEpoch;
        }
        Path file = engine.renderCache(owner).resolve(TerrainLayout.ownerHash(dim)).resolve(RenderTileFiles.FORMAT)
                .resolve(TerrainLayout.ownerHash(kind + "\n" + layer + "\n" + height + "\n" + variant + "\n" + packs))
                .resolve(Integer.toString(lod)).resolve(x + "_" + z + ".tile");
        return new TileSource(owner, dim, layer, height, minX, minZ, maxX, maxZ, file, epoch, usesPalette);
    }

    RawRenderTile readRenderTileRaw(TileSource source, boolean allowStale) {
        if (!enabled || source.instance().isEmpty() || source.epoch() != engine.renderEpoch) return null;
        try {
            RenderTileFiles.Tile tile = RenderTileFiles.read(source.file());
            if (tile == null) return null;
            boolean paletteReady = engine.blockColors.complete();
            TileStamp stamp = renderTileSourceStamp(source);
            boolean sourceCurrent = tile.sourceStamp() == stamp.revision();
            if (!sourceCurrent) {
                if (!allowStale || tile.pixels().length == 0) return null;
                return new RawRenderTile(tile.pixels(), tile.lightMap(), false);
            }
            boolean current = tile.pixels().length == 0 || !source.usesPalette()
                    || paletteReady && tile.paletteStamp() == stamp.palette();
            // Old colors can preview identical terrain while its texture colors are rebuilt.
            return new RawRenderTile(tile.pixels(), tile.lightMap(), current);
        } catch (IOException ex) {
            LOG.debug("Could not read cached render tile {}", source.file(), ex);
            return null;
        }
    }

    RenderTile readRenderTile(TileSource source, boolean allowStale) {
        RawRenderTile raw = readRenderTileRaw(source, allowStale);
        if (raw == null) return null;
        int[] pixels = raw.pixels();
        if (raw.lightMap() != null && pixels.length > 0) {
            pixels = BlockColors.relightPixels(pixels, raw.lightMap(), source.layer() < 0,
                    TerrainEngine.canonicalLightingLevel(source.dimension(), 15));
        }
        return new RenderTile(pixels, raw.current());
    }

    void writeRenderTile(TileSource source, TileStamp stamp, int[] pixels, byte[] lightMap, boolean current) {
        if (current && writable(source)) commitTile(source, stamp, pixels, lightMap, null);
    }

    private void commitTile(TileSource source, TileStamp stamp, int[] pixels, byte[] lightMap, TileWriteQueue.Entry<Path, PendingTileWrite> pending) {
        try {
            RenderTileFiles.write(engine.renderCacheRoot(), source.file(), stamp.revision(), stamp.palette(), pixels, lightMap, move -> {
                synchronized (engine.diskIoLock) {
                    synchronized (engine.lock) {
                        if (!writable(source) || (pending != null && (!isWriteCurrent(pending.value()) || !isQueuedWriteCurrent(pending)))) return;
                    }
                    move.run();
                }
            });
        } catch (IOException ex) {
            LOG.debug("Could not save render tile {}", source.file(), ex);
        }
    }

    /**
     * A file's saved summary uses the same revision as its in-memory data.
     * Small footprints (<= 4 regions, LOD 0) stat directly so in-place external edits are caught immediately.
     * Larger footprints (LOD >= 1) use a hierarchical O(4) quadtree branch stamp cache bounded by DirIndex mtime.
     */
    TileStamp renderTileSourceStamp(TileSource source) {
        int rx0 = Math.floorDiv(source.minX(), TerrainFiles.REGION);
        int rx1 = Math.floorDiv(source.maxX(), TerrainFiles.REGION);
        int rz0 = Math.floorDiv(source.minZ(), TerrainFiles.REGION);
        int rz1 = Math.floorDiv(source.maxZ(), TerrainFiles.REGION);
        long regionCount = (long) (rx1 - rx0 + 1) * (rz1 - rz0 + 1);
        Path dir = engine.path(new Key(source.instance(), source.dimension(), source.layer(), source.height(), 0, 0)).getParent();
        DirIndex dirIndex = getDirIndex(dir);
        Set<Long> existing = dirIndex == null ? null : dirIndex.existingRegions;
        long stamp = FNV_OFFSET;
        if (regionCount <= 4 || dirIndex == null) {
            for (int z = rz0; z <= rz1; z++) {
                for (int x = rx0; x <= rx1; x++) {
                    Key key = new Key(source.instance(), source.dimension(), source.layer(), source.height(), x, z);
                    long revision = renderSourceRegionRevision(key, existing, false);
                    stamp = (stamp ^ revision) * FNV_PRIME;
                }
            }
        } else {
            BranchCache branchCache = branchCaches.computeIfAbsent(dir, ignored -> new BranchCache(dirIndex.dirModified));
            if (!Objects.equals(branchCache.dirModified, dirIndex.dirModified)) {
                branchCache.nodes.clear();
                branchCache.dirModified = dirIndex.dirModified;
            }
            // Snapshot all matching resident regions in the box once so recursion never acquires engine.lock.
            Map<Long, Long> residentInBox = null;
            synchronized (engine.lock) {
                if (!engine.regions.isEmpty()) {
                    for (var entry : engine.regions.entrySet()) {
                        Key k = entry.getKey();
                        if (k.instance().equals(source.instance()) && k.dimension().equals(source.dimension())
                                && k.layer() == source.layer() && k.height() == source.height()
                                && k.rx() >= rx0 && k.rx() <= rx1 && k.rz() >= rz0 && k.rz() <= rz1) {
                            if (residentInBox == null) residentInBox = new HashMap<>();
                            residentInBox.put(TerrainEngine.pack(k.rx(), k.rz()), entry.getValue().revision);
                        }
                    }
                }
            }
            // Fold in-memory dirty/resident overrides deterministically on top of aligned quadtree branch stamps.
            for (int z = rz0; z <= rz1; ) {
                int zSpan = maxAlignedSpan(z, rz1);
                for (int x = rx0; x <= rx1; ) {
                    int xSpan = maxAlignedSpan(x, rx1);
                    int block = Math.min(xSpan, zSpan);
                    int level = Integer.numberOfTrailingZeros(block);
                    if (level > MAX_BRANCH_LEVEL) {
                        level = MAX_BRANCH_LEVEL;
                        block = 1 << level;
                    }
                    for (int dz = 0; dz < zSpan; dz += block) {
                        for (int dx = 0; dx < xSpan; dx += block) {
                            long part = branchNodeStamp(branchCache, source, existing, residentInBox, level, (x + dx) >> level, (z + dz) >> level);
                            stamp = (stamp ^ part) * FNV_PRIME;
                        }
                    }
                    x += xSpan;
                }
                z += zSpan;
            }
        }
        return new TileStamp(stamp, source.usesPalette() ? engine.blockColors.paletteVersion() : 0);
    }

    private static int maxAlignedSpan(int start, int maxInclusive) {
        int remaining = maxInclusive - start + 1;
        int align = start == 0 ? (1 << MAX_BRANCH_LEVEL) : Integer.lowestOneBit(start);
        int span = Math.min(align, 1 << MAX_BRANCH_LEVEL);
        while (span > remaining) span >>>= 1;
        return Math.max(1, span);
    }

    private static boolean hasResidentInRange(Map<Long, Long> residentInBox, int rx0, int rz0, int size) {
        if (residentInBox == null || residentInBox.isEmpty()) return false;
        int rx1 = rx0 + size, rz1 = rz0 + size;
        for (long packed : residentInBox.keySet()) {
            int rx = (int) (packed >> 32);
            int rz = (int) packed;
            if (rx >= rx0 && rx < rx1 && rz >= rz0 && rz < rz1) return true;
        }
        return false;
    }

    private long branchNodeStamp(BranchCache cache, TileSource source, Set<Long> existing,
                                 Map<Long, Long> residentInBox, int level, int bx, int bz) {
        if (level == 0) {
            if (residentInBox != null) {
                Long rev = residentInBox.get(TerrainEngine.pack(bx, bz));
                if (rev != null) return rev;
            }
            Key key = new Key(source.instance(), source.dimension(), source.layer(), source.height(), bx, bz);
            return renderDiskRegionRevision(key, existing, true);
        }
        BranchKey bkey = new BranchKey(level, bx, bz);
        Long cached = cache.nodes.get(bkey);
        int rx0 = bx << level, rz0 = bz << level;
        int size = 1 << level;
        boolean anyResident = hasResidentInRange(residentInBox, rx0, rz0, size);
        if (cached != null && !anyResident) return cached;
        // Combine 4 direct child branches (O(4)).
        long h = FNV_OFFSET ^ level;
        h = (h ^ branchNodeStamp(cache, source, existing, residentInBox, level - 1, bx * 2, bz * 2)) * FNV_PRIME;
        h = (h ^ branchNodeStamp(cache, source, existing, residentInBox, level - 1, bx * 2 + 1, bz * 2)) * FNV_PRIME;
        h = (h ^ branchNodeStamp(cache, source, existing, residentInBox, level - 1, bx * 2, bz * 2 + 1)) * FNV_PRIME;
        h = (h ^ branchNodeStamp(cache, source, existing, residentInBox, level - 1, bx * 2 + 1, bz * 2 + 1)) * FNV_PRIME;
        if (!anyResident) cache.nodes.put(bkey, h);
        return h;
    }

    private long renderSourceRegionRevision(Key key, Set<Long> existing, boolean trustSummaryCache) {
        synchronized (engine.lock) {
            RegionData region = engine.regions.get(key);
            if (region != null) return region.revision;
        }
        return renderDiskRegionRevision(key, existing, trustSummaryCache);
    }

    private long renderDiskRegionRevision(Key key, Set<Long> existing, boolean trustSummaryCache) {
        if (existing != null && !existing.contains(TerrainEngine.pack(key.rx(), key.rz()))) {
            return 0;
        }
        if (trustSummaryCache) {
            SummaryCacheEntry cached = summaryCache.get(key);
            if (cached != null) return cached.revision();
        }
        Path regionFile = engine.path(key);
        FileVersion version = TerrainEngine.fileVersion(regionFile);
        if (!version.exists()) return 0;
        Path summaryFile = engine.summaryPath(key);
        FileVersion sumVer = TerrainEngine.fileVersion(summaryFile);
        SummaryCacheEntry cached = summaryCache.get(key);
        if (cached != null && cached.regionVer().equals(version) && cached.summaryVer().equals(sumVer)) {
            return cached.revision();
        }
        long revision;
        try {
            Summary summary = (sumVer.exists() && sumVer.modified().compareTo(version.modified()) >= 0)
                    ? TerrainFiles.readSummary(summaryFile, key.height())
                    : null;
            revision = summary != null
                    ? summary.revision()
                    : Long.MIN_VALUE ^ version.modified().toMillis() ^ version.size();
        } catch (IOException ignored) {
            revision = Long.MIN_VALUE ^ version.modified().toMillis() ^ version.size();
        }
        summaryCache.put(key, new SummaryCacheEntry(version, sumVer, revision));
        return revision;
    }

    /** In-process render invalidation only tracks actual changes, independent of region residency. */
    long renderTileRevision(TileSource source) {
        synchronized (engine.lock) {
            long stamp = engine.colorStamp;
            for (int z = Math.floorDiv(source.minZ(), TerrainFiles.REGION); z <= Math.floorDiv(source.maxZ(), TerrainFiles.REGION); z++) {
                for (int x = Math.floorDiv(source.minX(), TerrainFiles.REGION); x <= Math.floorDiv(source.maxX(), TerrainFiles.REGION); x++) {
                    stamp = Math.max(stamp, engine.flatTiles.lod0Stamp(source.dimension(), source.layer(), x, z));
                }
            }
            return stamp;
        }
    }

    void queueWrite(TileKey key, long buildRevision, TileSource source, int[] pixels, boolean current) {
        queueWrite(key, buildRevision, source, pixels, null, current);
    }

    void queueWrite(TileKey key, long buildRevision, TileSource source, int[] pixels, byte[] lightMap, boolean current) {
        queueWriteInternal(key, key.lod(), buildRevision, source, pixels, lightMap, current);
    }

    void queueSourceWrite(int lod, long buildRevision, TileSource source, int[] pixels, byte[] lightMap, boolean current) {
        queueWriteInternal(null, lod, buildRevision, source, pixels, lightMap, current);
    }

    int pendingCount() { synchronized (pendingTileWrites) { return pendingTileWrites.size(); } }
    long pendingBytes() { synchronized (pendingTileWrites) { return pendingTileWrites.bytes(); } }
    void trimPending() {
        synchronized (pendingTileWrites) { pendingTileWrites.trim(pendingByteLimit(), pendingCountLimit()); }
    }

    private long pendingByteLimit() { return Math.max(0, engine.cpuBudget / 16); }
    private int pendingCountLimit() { return (int) Math.max(1, Math.min(MAX_PENDING_WRITES, pendingByteLimit() / (64L << 10))); }

    private void queueWriteInternal(TileKey key, int entryLod, long buildRevision, TileSource source, int[] pixels, byte[] lightMap, boolean current) {
        if (!current || !writable(source)) return;
        boolean shouldSubmit = false;
        synchronized (pendingTileWrites) {
            if (!writable(source)) return;
            long bytes = (long) pixels.length * Integer.BYTES + (lightMap == null ? 0L : lightMap.length);
            var item = new PendingTileWrite(key, entryLod, buildRevision, source, pixels, lightMap);
            pendingTileWrites.offer(new TileWriteQueue.Entry<>(source.file(), entryLod, buildRevision, bytes, item),
                    pendingByteLimit(), pendingCountLimit());
            if (!pendingTileWrites.isEmpty() && !tileWriteScheduled) {
                tileWriteScheduled = true;
                shouldSubmit = true;
            }
        }
        if (shouldSubmit) submitTileWrite();
    }

    private void submitTileWrite() {
        try {
            io.execute(this::runTileWriteLoop);
        } catch (RejectedExecutionException ex) {
            synchronized (pendingTileWrites) {
                tileWriteScheduled = false;
                pendingTileWrites.clear();
            }
        }
    }

    // One write per executor turn lets region saves and flushes make progress under continuous load.
    private void runTileWriteLoop() {
        try {
            writeNext();
        } finally {
            boolean again;
            synchronized (pendingTileWrites) {
                if (!writable()) pendingTileWrites.clear();
                again = !pendingTileWrites.isEmpty();
                if (!again) tileWriteScheduled = false;
            }
            if (again) submitTileWrite();
        }
    }

    // Explicit flushes drain the bounded backlog observed at the barrier, even if producers stay busy.
    void drainWrites() {
        int remaining;
        synchronized (pendingTileWrites) { remaining = pendingTileWrites.size(); }
        for (int i = 0; i < remaining; i++) writeNext();
    }

    private void writeNext() {
        TileWriteQueue.Entry<Path, PendingTileWrite> entry;
        synchronized (pendingTileWrites) {
            if (!writable()) {
                pendingTileWrites.clear();
                return;
            }
            pendingTileWrites.trim(pendingByteLimit(), pendingCountLimit());
            entry = pendingTileWrites.poll();
        }
        if (entry == null) return;
        try {
            writePendingTile(entry);
        } finally {
            synchronized (pendingTileWrites) { pendingTileWrites.done(entry); }
        }
    }

    private boolean isQueuedWriteCurrent(TileWriteQueue.Entry<Path, PendingTileWrite> entry) {
        synchronized (pendingTileWrites) { return pendingTileWrites.current(entry); }
    }

    private boolean isWriteCurrent(PendingTileWrite item) {
        return item.key() != null
                ? item.buildRevision() == engine.tileStamp(item.key())
                : item.buildRevision() == engine.renderTileRevision(item.source());
    }

    private void writePendingTile(TileWriteQueue.Entry<Path, PendingTileWrite> entry) {
        PendingTileWrite item = entry.value();
        synchronized (engine.lock) {
            if (!writable(item.source()) || !isWriteCurrent(item)) return;
        }
        commitTile(item.source(), renderTileSourceStamp(item.source()), item.pixels(), item.lightMap(), entry);
    }

    /** Removes obsolete format directories and enforces a disk quota (LRU by lastModifiedTime) asynchronously on ioWorker. */
    void pruneRenderCacheAsync(String ownerId, long maxBytes) {
        if (ownerId == null || ownerId.isEmpty() || maxBytes <= 0 || !writable()) return;
        Path ownerDir = engine.renderCache(ownerId);
        try {
            io.execute(() -> pruneRenderCache(ownerDir, maxBytes));
        } catch (RejectedExecutionException ignored) { }
    }

    private void pruneRenderCache(Path ownerDir, long maxBytes) {
        if (!writable() || !Files.isDirectory(ownerDir)) return;
        try {
            try (DirectoryStream<Path> dims = Files.newDirectoryStream(ownerDir)) {
                for (Path dimDir : dims) {
                    if (!Files.isDirectory(dimDir)) continue;
                    try (DirectoryStream<Path> formats = Files.newDirectoryStream(dimDir)) {
                        for (Path fmt : formats) {
                            if (Files.isDirectory(fmt) && !RenderTileFiles.FORMAT.equals(fmt.getFileName().toString())) {
                                moe.liar.yangworldmap.core.AtomicFiles.deleteTree(fmt);
                            }
                        }
                    } catch (IOException ignored) { }
                }
            }
            record TileFile(Path path, long size, FileTime modified) { }
            List<TileFile> files = new ArrayList<>();
            long totalBytes = 0;
            try (Stream<Path> walk = Files.walk(ownerDir)) {
                for (Path p : walk.filter(f -> f.getFileName().toString().endsWith(".tile")).toList()) {
                    try {
                        BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class);
                        if (attrs.isRegularFile()) {
                            files.add(new TileFile(p, attrs.size(), attrs.lastModifiedTime()));
                            totalBytes += attrs.size();
                        }
                    } catch (IOException ignored) { }
                }
            }
            if (totalBytes <= maxBytes) return;
            long target = maxBytes * 4 / 5;
            files.sort(Comparator.comparing(TileFile::modified));
            for (TileFile tf : files) {
                if (totalBytes <= target || engine.closed) break;
                try {
                    if (Files.deleteIfExists(tf.path())) totalBytes -= tf.size();
                } catch (IOException ignored) { }
            }
        } catch (IOException ex) {
            LOG.debug("Render tile cache prune failed for {}", ownerDir, ex);
        }
    }
}
