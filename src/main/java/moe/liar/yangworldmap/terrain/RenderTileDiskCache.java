package moe.liar.yangworldmap.terrain;

import moe.liar.yangworldmap.terrain.TerrainEngine.FileVersion;
import moe.liar.yangworldmap.terrain.TerrainEngine.Key;
import moe.liar.yangworldmap.terrain.TerrainEngine.RegionData;
import moe.liar.yangworldmap.terrain.TerrainEngine.RenderTile;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileArea;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileKey;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileSource;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileStamp;
import moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest;
import moe.liar.yangworldmap.terrain.TerrainFiles.Summary;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

/** Persistent `.tile` render cache lookup, fast directory/summary stamp validation, and coalesced async writes for {@link TerrainEngine}. */
final class RenderTileDiskCache {
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();

    private record PendingTileWrite(TileKey key, long buildRevision, TileSource source, int[] pixels, byte[] lightMap) { }
    private record DirIndex(FileTime dirModified, Set<Long> existingRegions) { }
    private record SummaryCacheEntry(FileVersion regionVer, FileVersion summaryVer, long revision) { }

    private final TerrainEngine engine;
    private final Map<Path, PendingTileWrite> pendingTileWrites = new LinkedHashMap<>();
    private final Map<Path, DirIndex> dirIndices = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<Path, DirIndex> eldest) {
                    return size() > 512;
                }
            });
    private final AtomicLong dirIndexVersion = new AtomicLong();
    private final Map<Key, SummaryCacheEntry> summaryCache = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<Key, SummaryCacheEntry> eldest) {
                    return size() > 8192;
                }
            });
    private boolean tileWriteScheduled;

    RenderTileDiskCache(TerrainEngine engine) {
        this.engine = engine;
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
        summaryCache.clear();
    }

    void invalidateRegion(Key key) {
        summaryCache.remove(key);
        dirIndexVersion.incrementAndGet();
        Path dir = engine.path(key).getParent();
        if (dir != null) dirIndices.remove(dir);
    }

    void invalidateRegion(Key key, FileVersion regionVer, FileVersion summaryVer, long revision) {
        if (regionVer != null && summaryVer != null) {
            summaryCache.put(key, new SummaryCacheEntry(regionVer, summaryVer, revision));
        } else {
            summaryCache.remove(key);
        }
        dirIndexVersion.incrementAndGet();
        Path dir = engine.path(key).getParent();
        if (dir != null) dirIndices.remove(dir);
    }

    private DirIndex getDirIndex(Path dir) {
        if (dir == null) return null;
        long ver = dirIndexVersion.get();
        FileTime modified;
        try {
            if (!Files.isDirectory(dir)) {
                dirIndices.remove(dir);
                return null;
            }
            modified = Files.getLastModifiedTime(dir);
        } catch (IOException ex) {
            dirIndices.remove(dir);
            return null;
        }
        DirIndex cached = dirIndices.get(dir);
        if (cached != null && Objects.equals(cached.dirModified(), modified)) return cached;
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
        if (index == null || index.existingRegions().isEmpty()) return false;
        Set<Long> existing = index.existingRegions();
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
        return false;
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

    record RawRenderTile(int[] pixels, byte[] lightMap, boolean current) { }

    RawRenderTile readRenderTileRaw(TileSource source, boolean allowStale) {
        if (source.instance().isEmpty() || source.epoch() != engine.renderEpoch) return null;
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
        if (!current || !engine.diskWrites || engine.closed || source.instance().isEmpty() || source.epoch() != engine.renderEpoch) {
            return;
        }
        try {
            RenderTileFiles.write(engine.renderCacheRoot(), source.file(), stamp.revision(), stamp.palette(), pixels, lightMap, move -> {
                synchronized (engine.diskIoLock) {
                    boolean allowed;
                    synchronized (engine.lock) {
                        allowed = engine.diskWrites && !engine.closed && source.epoch() == engine.renderEpoch;
                    }
                    if (allowed) move.run();
                }
            });
        } catch (IOException ex) {
            LOG.debug("Could not save render tile {}", source.file(), ex);
        }
    }

    /** A file's saved summary uses the same revision as its in-memory data. Reading a cached tile need not load its columns. */
    TileStamp renderTileSourceStamp(TileSource source) {
        long stamp = 0xcbf29ce484222325L;
        Path dir = engine.path(new Key(source.instance(), source.dimension(), source.layer(), source.height(), 0, 0)).getParent();
        DirIndex dirIndex = getDirIndex(dir);
        Set<Long> existing = dirIndex == null ? null : dirIndex.existingRegions();
        for (int z = Math.floorDiv(source.minZ(), TerrainFiles.REGION); z <= Math.floorDiv(source.maxZ(), TerrainFiles.REGION); z++) {
            for (int x = Math.floorDiv(source.minX(), TerrainFiles.REGION); x <= Math.floorDiv(source.maxX(), TerrainFiles.REGION); x++) {
                Key key = new Key(source.instance(), source.dimension(), source.layer(), source.height(), x, z);
                long revision = renderSourceRegionRevision(key, existing);
                stamp = (stamp ^ revision) * 0x100000001b3L;
            }
        }
        return new TileStamp(stamp, source.usesPalette() ? engine.blockColors.paletteVersion() : 0);
    }

    private long renderSourceRegionRevision(Key key, Set<Long> existing) {
        synchronized (engine.lock) {
            RegionData region = engine.regions.get(key);
            if (region != null) return region.revision;
        }
        if (existing != null && !existing.contains(TerrainEngine.pack(key.rx(), key.rz()))) {
            return 0;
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
                    stamp = Math.max(stamp, engine.tileStamps.getOrDefault(new TileArea(source.dimension(), source.layer(), 0, x, z), 0L));
                }
            }
            return stamp;
        }
    }

    void queueWrite(TileKey key, long buildRevision, TileSource source, int[] pixels, boolean current) {
        queueWrite(key, buildRevision, source, pixels, null, current);
    }

    void queueWrite(TileKey key, long buildRevision, TileSource source, int[] pixels, byte[] lightMap, boolean current) {
        if (!current || !engine.diskWrites || engine.closed || source.instance().isEmpty() || source.epoch() != engine.renderEpoch) {
            return;
        }
        boolean shouldSubmit = false;
        synchronized (pendingTileWrites) {
            if (!pendingTileWrites.containsKey(source.file()) && pendingTileWrites.size() >= 256) {
                pendingTileWrites.remove(pendingTileWrites.keySet().iterator().next());
            }
            pendingTileWrites.put(source.file(), new PendingTileWrite(key, buildRevision, source, pixels, lightMap));
            if (!tileWriteScheduled) {
                tileWriteScheduled = true;
                shouldSubmit = true;
            }
        }
        if (shouldSubmit) {
            try {
                engine.ioWorker.execute(this::runTileWriteLoop);
            } catch (RejectedExecutionException ex) {
                synchronized (pendingTileWrites) { tileWriteScheduled = false; }
            }
        }
    }

    private void runTileWriteLoop() {
        try {
            while (true) {
                PendingTileWrite item;
                synchronized (pendingTileWrites) {
                    if (engine.closed || !engine.diskWrites) {
                        pendingTileWrites.clear();
                        tileWriteScheduled = false;
                        return;
                    }
                    Iterator<PendingTileWrite> it = pendingTileWrites.values().iterator();
                    if (!it.hasNext()) {
                        tileWriteScheduled = false;
                        return;
                    }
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

    void drainWrites() {
        while (true) {
            PendingTileWrite item;
            synchronized (pendingTileWrites) {
                if (engine.closed || !engine.diskWrites) {
                    pendingTileWrites.clear();
                    return;
                }
                Iterator<PendingTileWrite> it = pendingTileWrites.values().iterator();
                if (!it.hasNext()) return;
                item = it.next();
                it.remove();
            }
            writePendingTile(item);
        }
    }

    private void writePendingTile(PendingTileWrite item) {
        synchronized (engine.lock) {
            if (!engine.diskWrites || engine.closed || item.source().epoch() != engine.renderEpoch || item.buildRevision() != engine.tileStamp(item.key())) {
                return;
            }
        }
        TileStamp stamp = renderTileSourceStamp(item.source());
        try {
            RenderTileFiles.write(engine.renderCacheRoot(), item.source().file(), stamp.revision(), stamp.palette(), item.pixels(), item.lightMap(), move -> {
                synchronized (engine.diskIoLock) {
                    boolean allowed;
                    synchronized (engine.lock) {
                        allowed = engine.diskWrites && !engine.closed && item.source().epoch() == engine.renderEpoch
                                && item.buildRevision() == engine.tileStamp(item.key());
                    }
                    if (allowed) move.run();
                }
            });
        } catch (IOException ex) {
            LOG.debug("Could not save render tile {}", item.source().file(), ex);
        }
    }
}
