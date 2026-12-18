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
import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;

/** Persistent `.tile` render cache lookup, stamp validation, and coalesced async writes for {@link TerrainEngine}. */
final class RenderTileDiskCache {
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();

    private record PendingTileWrite(TileKey key, long buildRevision, TileSource source, int[] pixels) { }

    private final TerrainEngine engine;
    private final Map<Path, PendingTileWrite> pendingTileWrites = new LinkedHashMap<>();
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

    RenderTile readRenderTile(TileSource source, boolean allowStale) {
        if (source.instance().isEmpty() || source.epoch() != engine.renderEpoch) return null;
        try {
            RenderTileFiles.Tile tile = RenderTileFiles.read(source.file());
            if (tile == null) return null;
            boolean paletteReady = engine.blockColors.complete();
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
            LOG.debug("Could not read cached render tile {}", source.file(), ex);
            return null;
        }
    }

    void writeRenderTile(TileSource source, TileStamp stamp, int[] pixels, boolean current) {
        if (!current || !engine.diskWrites || engine.closed || source.instance().isEmpty() || source.epoch() != engine.renderEpoch) {
            return;
        }
        try {
            RenderTileFiles.write(engine.renderCacheRoot(), source.file(), stamp.revision(), stamp.palette(), pixels, move -> {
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
        for (int z = Math.floorDiv(source.minZ(), TerrainFiles.REGION); z <= Math.floorDiv(source.maxZ(), TerrainFiles.REGION); z++) {
            for (int x = Math.floorDiv(source.minX(), TerrainFiles.REGION); x <= Math.floorDiv(source.maxX(), TerrainFiles.REGION); x++) {
                Key key = new Key(source.instance(), source.dimension(), source.layer(), source.height(), x, z);
                long revision = renderSourceRegionRevision(key);
                stamp = (stamp ^ revision) * 0x100000001b3L;
            }
        }
        return new TileStamp(stamp, source.usesPalette() ? engine.blockColors.paletteVersion() : 0);
    }

    private long renderSourceRegionRevision(Key key) {
        synchronized (engine.lock) {
            RegionData region = engine.regions.get(key);
            if (region != null) return region.revision;
        }
        FileVersion version = TerrainEngine.fileVersion(engine.path(key));
        if (!version.exists()) return 0;
        try {
            Summary summary = engine.readCurrentSummary(key, version);
            if (summary != null) return summary.revision();
        } catch (IOException ignored) { /* The terrain reader can recreate the summary. */ }
        return Long.MIN_VALUE ^ version.modified().toMillis() ^ version.size();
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
        if (!current || !engine.diskWrites || engine.closed || source.instance().isEmpty() || source.epoch() != engine.renderEpoch) {
            return;
        }
        boolean shouldSubmit = false;
        synchronized (pendingTileWrites) {
            if (!pendingTileWrites.containsKey(source.file()) && pendingTileWrites.size() >= 256) {
                pendingTileWrites.remove(pendingTileWrites.keySet().iterator().next());
            }
            pendingTileWrites.put(source.file(), new PendingTileWrite(key, buildRevision, source, pixels));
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
            RenderTileFiles.write(engine.renderCacheRoot(), item.source().file(), stamp.revision(), stamp.palette(), item.pixels(), move -> {
                synchronized (engine.lock) {
                    if (engine.diskWrites && !engine.closed && item.source().epoch() == engine.renderEpoch
                            && item.buildRevision() == engine.tileStamp(item.key())) {
                        move.run();
                    }
                }
            });
        } catch (IOException ex) {
            LOG.debug("Could not save render tile {}", item.source().file(), ex);
        }
    }
}
