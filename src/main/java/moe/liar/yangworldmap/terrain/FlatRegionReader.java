package moe.liar.yangworldmap.terrain;

import java.nio.file.Files;
import moe.liar.yangworldmap.terrain.TerrainEngine.Availability;
import moe.liar.yangworldmap.terrain.TerrainEngine.Key;
import moe.liar.yangworldmap.terrain.TerrainEngine.RegionData;
import moe.liar.yangworldmap.terrain.TerrainEngine.TileKey;
import static moe.liar.yangworldmap.terrain.TerrainFiles.REGION;

/** The single flat worker pins one region and its two shading borders for a build.
 * Only immutable batches leave the region lock. File reads and shading run outside it. */
final class FlatRegionReader implements AutoCloseable {
    enum Status { READY, MISSING, WAITING, DEGRADED }
    private final TerrainEngine engine;
    private final Key key, north, west;
    private final long generation;
    private RegionData region;

    FlatRegionReader(TerrainEngine engine, TileKey tile, FlatTileBuilder.Session session) {
        this.engine = engine;
        generation = session.generation();
        key = new Key(session.instance(), tile.dimension(), tile.layer(), session.height(), tile.x(), tile.z());
        boolean borders = tile.request().shading() || tile.request().contours();
        north = borders ? new Key(key.instance(), key.dimension(), key.layer(), key.height(), key.rx(), key.rz() - 1) : null;
        west = borders ? new Key(key.instance(), key.dimension(), key.layer(), key.height(), key.rx() - 1, key.rz()) : null;
        engine.setTilePins(key, north, west);
    }

    Status load() {
        synchronized (engine.lock) { region = engine.regions.get(key); }
        if (region == null) {
            if (!Files.exists(engine.path(key))) return Status.MISSING;
            region = engine.loadNow(key, generation);
            if (region == null) return Status.WAITING;
        }
        if (north == null) return Status.READY;
        Status n = border(north);
        if (n == Status.WAITING) return n;
        Status w = border(west);
        return w == Status.READY ? n : w;
    }

    private Status border(Key border) {
        if (!Files.exists(engine.path(border)) || engine.loadNow(border, generation) != null) return Status.READY;
        synchronized (engine.lock) {
            if (!engine.active(border, generation)) return Status.WAITING;
            if (engine.readOnly.contains(border)) return Status.READY;
            var stamp = engine.availability.get(border);
            return stamp != null && stamp.state() == Availability.BUDGET ? Status.DEGRADED : Status.WAITING;
        }
    }

    Key key() { return key; }
    boolean hasColumns() { synchronized (engine.lock) { return !region.columns.isEmpty(); } }
    long[] subStamps() {
        synchronized (engine.lock) {
            return computeSubStamps(region, engine.regions.get(north), engine.regions.get(west), north != null);
        }
    }
    ChunkBatchSnapshot capture(int firstX, int firstZ, int width, int height) {
        synchronized (engine.lock) {
            return ChunkBatchSnapshot.capture(key, region, engine.regions.get(north), engine.regions.get(west),
                    firstX, firstX + width - 1, firstZ, firstZ + height - 1, north != null);
        }
    }
    @Override public void close() { engine.clearTilePinsAndEvict(); }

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

    static final class ChunkBatchSnapshot {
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
}
