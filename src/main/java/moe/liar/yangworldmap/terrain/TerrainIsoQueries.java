package moe.liar.yangworldmap.terrain;

import moe.liar.yangworldmap.cache.CpuBudget;
import moe.liar.yangworldmap.core.MapProjection;
import moe.liar.yangworldmap.terrain.TerrainEngine.Availability;
import moe.liar.yangworldmap.terrain.TerrainEngine.AvailabilityStamp;
import moe.liar.yangworldmap.terrain.TerrainEngine.IsometricColumnTester;
import moe.liar.yangworldmap.terrain.TerrainEngine.Key;
import moe.liar.yangworldmap.terrain.TerrainEngine.RegionData;
import moe.liar.yangworldmap.terrain.TerrainEngine.RegionUnavailableException;
import moe.liar.yangworldmap.terrain.TerrainEngine.RenderWorkspaceException;
import moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;

/** Isometric ray-picking, depth-band streaming reads, and batched column coloring over TerrainEngine regions. */
final class TerrainIsoQueries {
    private static final int REGION = TerrainFiles.REGION;
    /** Columns colored per lock hold; the render thread waits at most one batch behind a render worker. */
    private static final int RENDER_COLOR_BATCH = 4096;

    private final TerrainEngine engine;

    TerrainIsoQueries(TerrainEngine engine) {
        this.engine = engine;
    }

    /** Single-lock top-to-bottom isometric ray pick with region lookup caching and depth-order early exit. */
    double[] pickIsometric(String dim, int minY, int maxY, double centerX, double centerZ,
                           double dx, double dy, int orientation, double heightScale,
                           IsometricColumnTester tester) {
        if (engine.closed || engine.instance.isEmpty() || dim == null) return null;
        double bestDepth = Double.NEGATIVE_INFINITY;
        double bestY = Double.NEGATIVE_INFINITY;
        double[] best = null;
        synchronized (engine.lock) {
            final int height = engine.layerHeight;
            final String inst = engine.instance;
            final int[] lastRx = {Integer.MIN_VALUE};
            final int[] lastRz = {Integer.MIN_VALUE};
            final RegionData[] lastRegion = {null};
            BiFunction<Integer, Integer, MapColumn> lookup = (x, z) -> {
                int rx = Math.floorDiv(x, REGION);
                int rz = Math.floorDiv(z, REGION);
                RegionData r;
                if (rx == lastRx[0] && rz == lastRz[0]) {
                    r = lastRegion[0];
                } else {
                    r = engine.regions.get(new Key(inst, dim, -1, height, rx, rz));
                    lastRx[0] = rx;
                    lastRz[0] = rz;
                    lastRegion[0] = r;
                }
                return r == null ? null : r.columns.get(TerrainEngine.index(x, z));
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

    /**
     * Snapshot, reserve, then color. The snapshot visits only the 16x16 chunks that intersect the window in a single pass;
     * the reservation evicts nothing inside the window, and coloring takes the lock again in short batches. Columns are
     * immutable, so a terrain update between batches only makes neighbour shading newer; revisions schedule the redraw.
     */
    List<MapColumn> renderColumns(String dim, int layer, int minX, int minZ, int maxX, int maxZ,
                                  ViewRequest request, Object workspace, long fixedBytes,
                                  int orientation, long firstDepth, long lastDepth) {
        int rx0 = Math.floorDiv(minX, REGION), rx1 = Math.floorDiv(maxX, REGION);
        int rz0 = Math.floorDiv(minZ, REGION), rz1 = Math.floorDiv(maxZ, REGION);
        if (maxX < minX || maxZ < minZ || ((long) rx1 - rx0 + 1) * ((long) rz1 - rz0 + 1) > 1024) {
            throw new IllegalArgumentException("invalid render region");
        }
        List<MapColumn> result = new ArrayList<>();
        List<Key> keys = new ArrayList<>();
        synchronized (engine.lock) {
            for (int rz = rz0; rz <= rz1; rz++) for (int rx = rx0; rx <= rx1; rx++) {
                Key key = new Key(engine.instance, dim, layer, engine.layerHeight, rx, rz);
                if (engine.regions.get(key) == null) {
                    AvailabilityStamp stamp = engine.availability.get(key);
                    if (stamp == null || stamp.state() != Availability.EMPTY) {
                        engine.requestLoad(key);
                        throw new RegionUnavailableException("region unavailable: " + rx + "," + rz);
                    }
                }
            }
            for (int rz = rz0; rz <= rz1; rz++) for (int rx = rx0; rx <= rx1; rx++) {
                Key key = new Key(engine.instance, dim, layer, engine.layerHeight, rx, rz);
                RegionData region = engine.regions.get(key);
                if (region == null) continue;
                int bx = rx * REGION, bz = rz * REGION, from = result.size();
                region.columns.collectDepthBand(Math.max(minX, bx) - bx, Math.max(minZ, bz) - bz,
                        Math.min(maxX, bx + REGION - 1) - bx, Math.min(maxZ, bz + REGION - 1) - bz,
                        bx, bz, orientation, firstDepth, lastDepth, result::add);
                for (int i = from; i < result.size(); i++) keys.add(key);
            }
        }
        long spanBytes = 0;
        for (MapColumn c : result) spanBytes += RegionColumns.spansBytes(c.spans());
        long bytes = Math.addExact(Math.addExact(fixedBytes, Math.multiplyExact((long) result.size(), 256L)), spanBytes);
        if (!engine.reserveRenderWorkspace(workspace, bytes, dim, layer, minX, minZ, maxX, maxZ)) {
            throw new RenderWorkspaceException("workspace reservation failed: " + bytes + " " + CpuBudget.usage());
        }
        colorRenderColumns(result, keys, request);
        return result;
    }

    /**
     * Streaming isometric depth-band reader: visits only regions intersecting both the footprint and depth band,
     * leasing and loading at most one region at a time so large saves never deadlock waiting for all regions in RAM.
     */
    List<MapColumn> renderIsoDepthBatch(String dim, int layer, int minX, int minZ, int maxX, int maxZ,
                                        ViewRequest request, Object workspace, long fixedBytes,
                                        int orientation, long firstDepth, long lastDepth,
                                        long expectedEpoch, BooleanSupplier cancelled) {
        if (maxX < minX || maxZ < minZ) return List.of();
        int rx0 = Math.floorDiv(minX, REGION), rx1 = Math.floorDiv(maxX, REGION);
        int rz0 = Math.floorDiv(minZ, REGION), rz1 = Math.floorDiv(maxZ, REGION);
        if (((long) rx1 - rx0 + 1) * ((long) rz1 - rz0 + 1) > 1024) throw new IllegalArgumentException("invalid render region");
        List<MapColumn> result = new ArrayList<>();
        long totalSpanBytes = 0;
        String inst;
        int height;
        long gen;
        synchronized (engine.lock) {
            if (engine.closed || engine.instance.isEmpty() || expectedEpoch != engine.renderEpoch) throw new CancellationException();
            inst = engine.instance;
            height = engine.layerHeight;
            gen = engine.generation.get();
        }
        for (int rz = rz0; rz <= rz1; rz++) {
            for (int rx = rx0; rx <= rx1; rx++) {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                int bx = rx * REGION, bz = rz * REGION;
                int x0 = Math.max(minX, bx), z0 = Math.max(minZ, bz);
                int x1 = Math.min(maxX, bx + REGION - 1), z1 = Math.min(maxZ, bz + REGION - 1);
                if (!MapProjection.depthBandIntersects(x0, z0, x1, z1, orientation, firstDepth, lastDepth)) continue;

                Key key = new Key(inst, dim, layer, height, rx, rz);
                for (int attempt = 0; attempt < 2; attempt++) {
                    RegionData region;
                    Availability state;
                    synchronized (engine.lock) {
                        if (engine.closed || !engine.active(key, gen) || expectedEpoch != engine.renderEpoch) throw new CancellationException();
                        region = engine.regions.get(key);
                        AvailabilityStamp stamp = engine.availability.get(key);
                        state = stamp == null ? null : stamp.state();
                    }
                    if (region == null) {
                        if (attempt == 0) {
                            if (state == Availability.EMPTY || state == Availability.READONLY || state == Availability.FAILED) break;
                            if (!engine.renderTileCache.hasAnyRegionInFootprint(inst, dim, layer, height, bx, bz, bx + REGION - 1, bz + REGION - 1)) break;
                        }
                        if (loadRegionForIsoBatch(key, gen, cancelled) == null) break;
                    }
                    engine.leaseRenderRegions(workspace, dim, layer, bx, bz, bx + REGION - 1, bz + REGION - 1, true);
                    try {
                        List<MapColumn> slice = null;
                        synchronized (engine.lock) {
                            RegionData current = engine.regions.get(key);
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
                        if (!engine.reserveRenderWorkspace(workspace, bytes, dim, layer, bx, bz, bx + REGION - 1, bz + REGION - 1)) {
                            throw new RenderWorkspaceException("workspace reservation failed: " + bytes + " " + CpuBudget.usage());
                        }
                        colorRenderColumns(slice, Collections.nCopies(slice.size(), key), request);
                        result.addAll(slice);
                        break;
                    } finally {
                        engine.releaseRenderRegions(workspace);
                    }
                }
            }
        }
        return result;
    }

    private RegionData loadRegionForIsoBatch(Key key, long gen, BooleanSupplier cancelled) {
        RegionData loaded = engine.loadNow(key, gen);
        if (cancelled.getAsBoolean()) throw new CancellationException();
        if (loaded == null) {
            synchronized (engine.lock) {
                AvailabilityStamp stamp = engine.availability.get(key);
                if (stamp != null && stamp.state() == Availability.BUDGET) {
                    throw new RegionUnavailableException("region budget unavailable: " + key.rx() + "," + key.rz());
                }
            }
        }
        return loaded;
    }

    private void colorRenderColumns(List<MapColumn> result, List<Key> keys, ViewRequest request) {
        for (int from = 0; from < result.size(); from += RENDER_COLOR_BATCH) synchronized (engine.lock) {
            Key lastKey = null;
            RegionData lastRegion = null;
            int[] yRange = null;
            boolean openSky = true;
            for (int i = from, end = Math.min(result.size(), from + RENDER_COLOR_BATCH); i < end; i++) {
                Key k = keys.get(i);
                if (!k.equals(lastKey)) {
                    if (yRange == null || !k.dimension().equals(lastKey.dimension())) {
                        yRange = engine.dimensionHeightRange(k.dimension());
                        openSky = engine.isOpenSkyDimension(k.dimension());
                    }
                    lastKey = k;
                    lastRegion = engine.regions.get(k);
                }
                RegionData region = lastRegion;
                MapColumn c = result.get(i);
                MapColumn litCol = TerrainEngine.withEffectiveLight(c, k.layer(), openSky);
                int topColor = engine.blockColors.color(litCol, k.layer(), k.height(), request,
                        (x, z) -> engine.nearby(k, region, x, z), yRange[0], yRange[1]);
                if (!c.hasSpans()) {
                    result.set(i, litCol.withColor(topColor));
                } else {
                    List<MapColumn.Span> rawSpans = c.spans();
                    List<MapColumn.Span> coloredSpans = new ArrayList<>(rawSpans.size());
                    for (int j = 0; j < rawSpans.size(); j++) {
                        MapColumn.Span span = rawSpans.get(j);
                        if (j == 0) {
                            coloredSpans.add(span.withColor(topColor));
                        } else {
                            boolean underOverhang = rawSpans.get(j - 1).bottomY() > span.topY() + 1;
                            coloredSpans.add(span.withColor(engine.blockColors.colorSpan(litCol, span, underOverhang,
                                    k.layer(), k.height(), request, yRange[0], yRange[1])));
                        }
                    }
                    result.set(i, litCol.withColor(topColor, coloredSpans));
                }
            }
        }
    }
}
