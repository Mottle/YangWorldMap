package moe.liar.yangworldmap.terrain;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import moe.liar.yangworldmap.cache.TilePixelCache;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileKey;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileSource;
import moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest;
import static moe.liar.yangworldmap.terrain.FlatTilePipeline.TILE;

/** One worker request and its child pyramid. Only complete, current bases enter the shared cache. */
final class FlatTileBuilder {
    private static final int[] EMPTY = new int[0];
    enum Mode { CACHE_ONLY, FIRST_VISIBLE, REFRESH }
    enum Status { READY, EMPTY, PARTIAL, WAITING, CANCELLED }
    record Session(String instance, int height, long generation, long epoch) {
        boolean current(TerrainEngine engine) {
            return generation == engine.generation.get() && epoch == engine.terrainEpoch();
        }
    }
    record Version(long epoch, long revision, long colors) {}
    record Metadata(Version version, boolean draft, long[] subStamps) {
        long bytes() { return subStamps == null ? 0 : (long) subStamps.length * Long.BYTES; }
    }
    record Result(Status status, int[] pixels, byte[] lightMap, boolean draft, boolean degraded) {
        static final Result WAITING = new Result(Status.WAITING, EMPTY, null, false, false);
        static final Result CANCELLED = new Result(Status.CANCELLED, EMPTY, null, false, false);
        static final Result MISSING = new Result(Status.PARTIAL, EMPTY, null, false, false);
        static final Result BLANK = new Result(Status.EMPTY, EMPTY, null, false, false);
        boolean hasPixels() { return pixels.length != 0; }
        boolean partial() { return status == Status.PARTIAL; }
        boolean complete() { return status == Status.READY || status == Status.EMPTY; }
    }

    static final class Cache {
        final TilePixelCache<TileKey, Metadata> entries = new TilePixelCache<>(Metadata::bytes);
        final AtomicLong recolored = new AtomicLong(), skipped = new AtomicLong();

        void put(TileKey key, Result tile, Metadata metadata, long cpuBudget) {
            entries.put(key, tile.pixels(), tile.lightMap(), metadata);
            entries.trimTo(Math.clamp(cpuBudget / (4L * TILE * TILE * Integer.BYTES), 16, 256));
        }
    }

    private final TerrainEngine engine;
    private final Cache cache;
    private final Session session;
    private final ViewRequest view;
    private final Mode mode;
    private final TileBuildBudget budget;
    private boolean expandedPreview;
    private final boolean relightable, draft;
    private final long colors;

    FlatTileBuilder(TerrainEngine engine, Cache cache, Session session, ViewRequest view, Mode mode) {
        this.engine = engine;
        this.cache = cache;
        this.session = session;
        this.view = Objects.requireNonNull(view);
        this.mode = mode;
        this.budget = new TileBuildBudget(switch (mode) {
            case CACHE_ONLY -> 0;
            case FIRST_VISIBLE -> 4;
            case REFRESH -> 8;
        });
        relightable = TileLighting.relightable(view);
        draft = !engine.renderColorsReady(view);
        colors = engine.currentColorStamp();
    }

    static TileSource source(TerrainEngine engine, TileKey key) {
        int size = TILE << key.lod(), x = key.x() * size, z = key.z() * size;
        boolean borders = key.request().shading() || key.request().contours();
        return engine.renderTileSource("flat", key.dimension(), key.layer(), key.request().toString(), key.request(),
                key.lod(), key.x(), key.z(), borders && x > Integer.MIN_VALUE ? x - 1 : x,
                borders && z > Integer.MIN_VALUE ? z - 1 : z, x + size - 1, z + size - 1);
    }

    private void retain(TileKey key, long revision, Result tile, long[] stamps) {
        var metadata = new Metadata(new Version(session.epoch(), revision, colors), tile.draft(), stamps);
        cache.put(key, tile, metadata, engine.cpuBudget);
    }

    /** A cache miss is the only null result. A known empty tile is a hit. */
    Result lookup(TileKey key, long revision, TileSource source, boolean readDisk, boolean preview) {
        var entry = cache.entries.get(key);
        if (entry != null && entry.meta().version().equals(new Version(session.epoch(), revision, colors))
                && (!entry.meta().draft() || draft)) {
            return entry.pixels().length == 0 ? Result.BLANK
                    : new Result(Status.READY, entry.pixels(), entry.lightMap(), entry.meta().draft(), false);
        }
        if (!readDisk || source.epoch() != session.epoch()) return null;
        var raw = engine.readRenderTileRaw(source, false);
        if (raw == null) return null;
        // The disk reader rejected terrain mismatches. Only matching terrain may preview an old palette.
        if (!raw.current() && !(preview && draft)) return null;
        if (raw.pixels().length == 0) {
            retain(key, revision, Result.BLANK, null);
            return Result.BLANK;
        }
        if (!TileLighting.compatible(raw, view)) {
            // Old files without lighting can still represent the canonical time of day.
            if (!preview || !TerrainEngine.isDiskCanonicalLighting(key.dimension(), view.lightingLevel())) return null;
            return new Result(Status.READY, raw.pixels(), null, !raw.current(), false);
        }
        var loaded = new Result(Status.READY, raw.pixels(), raw.lightMap(), !raw.current(), false);
        if (preview && raw.current()) retain(key, revision, loaded, null);
        return loaded;
    }

    Result build(TileKey key, long revision) {
        if (!session.current(engine)) return Result.CANCELLED;
        if (engine.tileBlockedByLoadFault(key)) return Result.WAITING;
        if (mode == Mode.CACHE_ONLY && key.lod() == 0) return Result.MISSING;
        return key.lod() == 0 ? base(key, revision) : pyramid(key, revision);
    }

    private Result finish(TileKey key, long revision, Result tile, long[] stamps) {
        if (!session.current(engine)) return Result.CANCELLED;
        if (!tile.complete() || tile.degraded() || engine.tileStamp(key) != revision) return tile;
        retain(key, revision, tile, stamps);
        if (mode != Mode.CACHE_ONLY && !tile.draft() && TileLighting.canPersist(key.dimension(), view)) {
            var source = source(engine, key);
            if (source.epoch() == session.epoch()) {
                engine.renderTileCache.queueWrite(key, revision, source, tile.pixels(), tile.lightMap(), true);
            }
        }
        return tile;
    }

    private Result base(TileKey key, long revision) {
        try (var reader = new FlatRegionReader(engine, key, session)) {
            var status = reader.load();
            if (status == FlatRegionReader.Status.WAITING) return Result.WAITING;
            if (status != FlatRegionReader.Status.MISSING) {
                budget.consumeBase();
                if (!reader.hasColumns()) return finish(key, revision, Result.BLANK, null);
                return rasterize(key, revision, reader, status == FlatRegionReader.Status.DEGRADED);
            }
        }
        if (key.layer() < 0 && engine.recording && session.current(engine)) {
            engine.backfill.requestRegionPreview(session.instance(), key.dimension(), key.x(), key.z(), session.generation());
        }
        return finish(key, revision, Result.BLANK, null);
    }

    private Result rasterize(TileKey key, long revision, FlatRegionReader reader, boolean degraded) {
        long pendingBefore = engine.blockColors.pendingHitCount();
        long[] stamps = reader.subStamps();
        var previous = cache.entries.get(key);
        Metadata meta = previous == null ? null : previous.meta();
        boolean patch = meta != null && meta.version().epoch() == session.epoch() && meta.version().colors() == colors
                && meta.draft() == draft && meta.subStamps() != null && !degraded;
        if (patch && Arrays.equals(stamps, meta.subStamps())) {
            cache.skipped.addAndGet(64);
            return finish(key, revision, new Result(Status.READY, previous.pixels(), previous.lightMap(), draft, false), stamps);
        }
        int[] pixels = patch ? previous.pixels().clone() : new int[TILE * TILE];
        byte[] lights = !relightable ? null : patch ? previous.lightMap().clone() : new byte[TILE * TILE];
        var raster = new FlatTileRasterizer(engine.blockColors, reader.key(), view, engine.isOpenSkyDimension(key.dimension()),
                engine.dimensionHeightRange(key.dimension()), pixels, lights);
        boolean any = false;
        for (int index = 0; index < 64; index++) {
            if (!session.current(engine)) return Result.CANCELLED;
            if (patch && stamps[index] == meta.subStamps()[index]) {
                cache.skipped.incrementAndGet();
                continue;
            }
            cache.recolored.incrementAndGet();
            if (patch) {
                int x = (index % 8) * 64, z = (index / 8) * 64;
                for (int row = z; row < z + 64; row++) {
                    int offset = row * TILE + x;
                    Arrays.fill(pixels, offset, offset + 64, 0);
                    if (lights != null) Arrays.fill(lights, offset, offset + 64, (byte) 0);
                }
                raster.draw(reader.capture(x / 16, z / 16, 4, 4));
            } else {
                any |= raster.draw(reader.capture(index % 2 * 16, index / 2, 16, 1));
            }
        }
        if (!(patch ? reader.hasColumns() : any)) return finish(key, revision, Result.BLANK, null);
        boolean provisional = draft || engine.blockColors.pendingHitCount() != pendingBefore;
        return finish(key, revision, new Result(Status.READY, pixels, lights, provisional, degraded), stamps);
    }

    private Result child(TileKey key) {
        long revision = engine.tileStamp(key);
        var source = source(engine, key);
        Result hit = lookup(key, revision, source, true, false);
        if (hit != null) return hit;
        int size = TILE << key.lod(), x = key.x() * size, z = key.z() * size;
        if (!engine.renderTileCache.hasAnyRegionInFootprint(session.instance(), key.dimension(), key.layer(), session.height(),
                x, z, x + size - 1, z + size - 1)) return Result.BLANK;
        if (mode == Mode.CACHE_ONLY) {
            // Recover one missing quadrant from four grandchildren. Never start a raw region read
            // or walk the entire pyramid while a visible request may be waiting.
            if (expandedPreview || !engine.renderTileCache.hasPyramidLevel(source, key.lod() - 1)) {
                return Result.MISSING;
            }
            expandedPreview = true;
        } else if (budget.shouldYield(key.lod() + 1)) return Result.MISSING;
        return build(key, revision);
    }

    private Result pyramid(TileKey key, long revision) {
        int[] pixels = null;
        byte[] lights = null;
        boolean any = false, partial = false, degraded = false, provisional = draft;
        int lod = key.lod() - 1;
        ViewRequest slot = view.cacheKey(lod);
        for (int z = 0; z < 2; z++) for (int x = 0; x < 2; x++) {
            if (!session.current(engine)) return Result.CANCELLED;
            Result child = child(new TileKey(key.dimension(), key.layer(), lod, key.x() * 2 + x, key.z() * 2 + z, slot));
            if (child.status() == Status.CANCELLED || child.status() == Status.WAITING) return child;
            partial |= child.partial();
            degraded |= child.degraded();
            provisional |= child.draft();
            if (!child.hasPixels()) continue;
            if (pixels == null) {
                pixels = new int[TILE * TILE];
                if (relightable) lights = new byte[TILE * TILE];
            }
            any |= BlockColors.downsampleQuadrant(child.pixels(), child.lightMap(), pixels, lights,
                    TILE, x * (TILE / 2), z * (TILE / 2), view.opaqueCoverage());
        }
        Result tile = any ? new Result(partial ? Status.PARTIAL : Status.READY, pixels, lights, provisional, degraded)
                : partial ? Result.MISSING : Result.BLANK;
        return finish(key, revision, tile, null);
    }
}
