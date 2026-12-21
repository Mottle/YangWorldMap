package moe.liar.yangworldmap.terrain;

import moe.liar.yangworldmap.cache.CpuBudget;
import moe.liar.yangworldmap.core.AtomicFiles;
import moe.liar.yangworldmap.terrain.TerrainEngine.ExportOptions;
import moe.liar.yangworldmap.terrain.TerrainEngine.ExportProgress;
import moe.liar.yangworldmap.terrain.TerrainEngine.FileVersion;
import moe.liar.yangworldmap.terrain.TerrainEngine.Key;
import moe.liar.yangworldmap.terrain.TerrainEngine.RegionData;
import moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest;
import moe.liar.yangworldmap.terrain.TerrainFiles.Summary;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;

/** Computes recorded world bounds and exports terrain regions + overlays as PNG images. */
final class TerrainExporter {
    private final TerrainEngine engine;
    private volatile ExportProgress exportProgress = new ExportProgress(false, 0, 0);
    private volatile CompletableFuture<Path> activeExport;

    TerrainExporter(TerrainEngine engine) {
        this.engine = engine;
    }

    ExportProgress progress() {
        return exportProgress;
    }

    void cancel() {
        CompletableFuture<Path> f = activeExport;
        if (f != null) f.cancel(false);
    }

    CompletableFuture<int[]> recordedHorizontalBoundsAsync(String dim, int layer) {
        Objects.requireNonNull(dim);
        return CompletableFuture.supplyAsync(() -> recordedHorizontalBounds(dim, layer), engine.ioWorker);
    }

    /** Inclusive horizontal block bounds covering recorded non-empty regions for the given dimension and layer, or null when empty. */
    int[] recordedHorizontalBounds(String dim, int layer) {
        Objects.requireNonNull(dim);
        String inst;
        int height;
        boolean useDisk;
        int minRx = Integer.MAX_VALUE, minRz = Integer.MAX_VALUE;
        int maxRx = Integer.MIN_VALUE, maxRz = Integer.MIN_VALUE;
        Set<Long> emptyInMemory = new HashSet<>();
        synchronized (engine.lock) {
            if (engine.closed || engine.instance.isEmpty()) return null;
            inst = engine.instance;
            height = engine.layerHeight;
            useDisk = engine.diskWrites;
            for (var entry : engine.regions.entrySet()) {
                Key k = entry.getKey();
                if (!k.instance().equals(inst) || !k.dimension().equals(dim) || k.layer() != layer || k.height() != height) {
                    continue;
                }
                if (entry.getValue().columns.isEmpty()) {
                    emptyInMemory.add(TerrainEngine.pack(k.rx(), k.rz()));
                    continue;
                }
                minRx = Math.min(minRx, k.rx());
                maxRx = Math.max(maxRx, k.rx());
                minRz = Math.min(minRz, k.rz());
                maxRz = Math.max(maxRz, k.rz());
            }
        }
        if (useDisk) {
            Path dir = engine.path(new Key(inst, dim, layer, height, 0, 0)).getParent();
            Set<Long> existing = dir == null ? null : engine.existingRegionsSnapshot(dir);
            List<int[]> candidates = new ArrayList<>();
            if (existing != null) {
                for (long packed : existing) {
                    int rx = (int) (packed >> 32), rz = (int) packed;
                    if (!emptyInMemory.contains(packed)) candidates.add(new int[]{rx, rz});
                }
            } else if (dir != null && Files.isDirectory(dir)) {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.ywm")) {
                    for (Path file : files) {
                        int[] coords = TerrainLayout.parseRegionFileName(file.getFileName().toString());
                        if (coords == null) continue;
                        if (!emptyInMemory.contains(TerrainEngine.pack(coords[0], coords[1]))) candidates.add(coords);
                    }
                } catch (IOException ignored) { }
            }
            // Only read summaries for candidate regions that can actually expand the current [min..max] box.
            candidates.sort((a, b) -> {
                long da = (long) Math.abs(a[0]) + Math.abs(a[1]);
                long db = (long) Math.abs(b[0]) + Math.abs(b[1]);
                return Long.compare(db, da);
            });
            for (int[] coords : candidates) {
                int rx = coords[0], rz = coords[1];
                if (rx >= minRx && rx <= maxRx && rz >= minRz && rz <= maxRz) continue;
                Key k = new Key(inst, dim, layer, height, rx, rz);
                try {
                    Summary summary = engine.readCurrentSummary(k, TerrainEngine.fileVersion(engine.path(k)));
                    if (summary != null && summary.count() == 0) continue;
                } catch (IOException ignored) { }
                minRx = Math.min(minRx, rx);
                maxRx = Math.max(maxRx, rx);
                minRz = Math.min(minRz, rz);
                maxRz = Math.max(maxRz, rz);
            }
        }
        if (minRx > maxRx || minRz > maxRz) return null;
        int minX = (int) Math.max(Integer.MIN_VALUE, (long) minRx * TerrainFiles.REGION);
        int minZ = (int) Math.max(Integer.MIN_VALUE, (long) minRz * TerrainFiles.REGION);
        int maxX = (int) Math.min(Integer.MAX_VALUE, (long) maxRx * TerrainFiles.REGION + TerrainFiles.REGION - 1L);
        int maxZ = (int) Math.min(Integer.MAX_VALUE, (long) maxRz * TerrainFiles.REGION + TerrainFiles.REGION - 1L);
        return new int[]{minX, minZ, maxX, maxZ};
    }

    /** Exports recorded pixels plus optional view styling, downsampling scale, and vector overlays asynchronously. */
    CompletableFuture<Path> exportRegion(Path output, int layer, int minX, int minZ, int maxX, int maxZ, ExportOptions options) {
        Objects.requireNonNull(output);
        ExportOptions opts = options == null ? ExportOptions.PLAIN : options;
        int scale = TerrainEngine.normalizeExportScale(opts.blocksPerPixel());
        long width = (long) maxX - minX + 1;
        long height = (long) maxZ - minZ + 1;
        long outW = (width + scale - 1) / scale;
        long outH = (height + scale - 1) / scale;
        if (width <= 0 || height <= 0 || outW <= 0 || outH <= 0 || outW > TerrainEngine.MAX_EXPORT_PIXELS || outH > TerrainEngine.MAX_EXPORT_PIXELS || outW * outH > TerrainEngine.MAX_EXPORT_PIXELS) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("export dimensions"));
        }
        long imageBytes = outW * outH * 4;
        // Reserve enough of the CPU cache budget for the output image plus region I/O overhead.
        long requiredExportBytes = imageBytes * 2 + TerrainEngine.WORK_RESERVE;
        if (requiredExportBytes > engine.cpuBudget || imageBytes > Runtime.getRuntime().maxMemory() / 8) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(TerrainEngine.translate("export_memory_limit")));
        }
        final long gen;
        final String inst, dim;
        final int regionHeight;
        final ViewRequest effectiveView;
        final Object exportAccount = new Object();
        CompletableFuture<Path> result = new CompletableFuture<>();
        synchronized (engine.lock) {
            if (engine.closed || engine.instance.isEmpty()) {
                return CompletableFuture.failedFuture(new IllegalStateException(TerrainEngine.translate("identity_or_closed")));
            }
            if (exportProgress.running()) {
                return CompletableFuture.failedFuture(new IllegalStateException(TerrainEngine.translate("export_running")));
            }
            long dirtyBytes = 0;
            for (RegionData r : engine.regions.values()) {
                if (r.dirty) dirtyBytes += r.columns.bytes();
            }
            if (dirtyBytes + requiredExportBytes > engine.cpuBudget) {
                return CompletableFuture.failedFuture(new IllegalStateException(TerrainEngine.translate("export_dirty_memory_limit")));
            }
            boolean wasPaused = engine.memoryPaused;
            engine.evictRegions(Math.max(0, engine.cpuBudget - requiredExportBytes));
            if (!CpuBudget.reserve(exportAccount, imageBytes * 2, null)) {
                engine.memoryPaused = wasPaused;
                return CompletableFuture.failedFuture(new IllegalStateException(TerrainEngine.translate("export_memory_limit")));
            }
            gen = engine.generation.get();
            inst = engine.instance;
            dim = engine.dimension;
            regionHeight = engine.layerHeight;
            effectiveView = opts.view() != null ? opts.view() : engine.defaultView();
            exportProgress = new ExportProgress(true, 0, width * height);
            activeExport = result;
        }
        int[] yRange = engine.dimensionHeightRange(dim);
        int dimMinY = yRange[0], dimMaxY = yRange[1];
        boolean openSky = engine.isOpenSkyDimension(dim);
        boolean needNeighbors = effectiveView.shading() || effectiveView.contours();
        try {
            engine.ioWorker.execute(() -> {
                Path temp = null;
                Throwable failure = null;
                try {
                    synchronized (engine.lock) { engine.evictRegions(); }
                    int imgW = (int) outW, imgH = (int) outH;
                    BufferedImage image = new BufferedImage(imgW, imgH, BufferedImage.TYPE_INT_ARGB);
                    DownsampleBuffer downsample = scale > 1 ? new DownsampleBuffer(minX, minZ, scale) : null;
                    int minRx = Math.floorDiv(minX, TerrainFiles.REGION);
                    int maxRx = Math.floorDiv(maxX, TerrainFiles.REGION);
                    int minRz = Math.floorDiv(minZ, TerrainFiles.REGION);
                    int maxRz = Math.floorDiv(maxZ, TerrainFiles.REGION);
                    for (int rz = minRz; rz <= maxRz; rz++) {
                        for (int rx = minRx; rx <= maxRx; rx++) {
                            if (result.isCancelled() || gen != engine.generation.get() || Thread.currentThread().isInterrupted()) {
                                throw new CancellationException();
                            }
                            Key k = new Key(inst, dim, layer, regionHeight, rx, rz);
                            Key northKey = needNeighbors ? new Key(inst, dim, layer, regionHeight, rx, rz - 1) : null;
                            Key westKey = needNeighbors ? new Key(inst, dim, layer, regionHeight, rx - 1, rz) : null;
                            RegionData r;
                            synchronized (engine.lock) { r = engine.regions.get(k); }
                            if (r == null) {
                                if (!Files.exists(engine.path(k))) {
                                    long x0 = Math.max((long) minX, (long) rx * TerrainFiles.REGION);
                                    long x1 = Math.min((long) maxX, (long) rx * TerrainFiles.REGION + TerrainFiles.REGION - 1);
                                    long z0 = Math.max((long) minZ, (long) rz * TerrainFiles.REGION);
                                    long z1 = Math.min((long) maxZ, (long) rz * TerrainFiles.REGION + TerrainFiles.REGION - 1);
                                    exportProgress = new ExportProgress(true, exportProgress.completed() + (x1 - x0 + 1) * (z1 - z0 + 1), width * height);
                                    continue;
                                }
                                r = loadRegionSync(k, gen);
                            }
                            if (r == null) {
                                if (result.isCancelled() || gen != engine.generation.get() || Thread.currentThread().isInterrupted()) {
                                    throw new CancellationException();
                                }
                                throw new IOException(TerrainEngine.translate("region_unreadable", rx, rz));
                            }
                            RegionData loadedNorth = needNeighbors ? ensureExportNeighbor(northKey, gen) : null;
                            RegionData loadedWest = needNeighbors ? ensureExportNeighbor(westKey, gen) : null;
                            RegionColumns.ChunkSnapshot[] body;
                            RegionColumns.ChunkSnapshot[] northRow = null;
                            RegionColumns.ChunkSnapshot[] westCol = null;
                            synchronized (engine.lock) {
                                if (!engine.active(k, gen) || result.isCancelled()) throw new CancellationException();
                                RegionData region = engine.regions.get(k);
                                if (region == null) region = r;
                                RegionData north = northKey == null ? null : engine.regions.getOrDefault(northKey, loadedNorth);
                                RegionData west = westKey == null ? null : engine.regions.getOrDefault(westKey, loadedWest);
                                body = region.columns.copyChunkSnapshots();
                                if (needNeighbors) {
                                    northRow = new RegionColumns.ChunkSnapshot[32];
                                    westCol = new RegionColumns.ChunkSnapshot[32];
                                    for (int i = 0; i < 32; i++) {
                                        northRow[i] = north == null ? null : north.columns.copyChunkSnapshot(31 * 32 + i);
                                        westCol[i] = west == null ? null : west.columns.copyChunkSnapshot(i * 32 + 31);
                                    }
                                }
                                engine.evictRegions();
                            }
                            // Color outside engine.lock so large exports never stall the render thread.
                            int regBaseX = rx * TerrainFiles.REGION, regBaseZ = rz * TerrainFiles.REGION;
                            RegionColumns.ChunkSnapshot[] nRow = northRow, wCol = westCol;
                            BlockColors.Neighbors lookup = (nx, nz) -> {
                                int lx = nx - regBaseX, lz = nz - regBaseZ;
                                if (lx >= 0 && lx < TerrainFiles.REGION && lz >= 0 && lz < TerrainFiles.REGION) {
                                    RegionColumns.ChunkSnapshot ch = body[(lz >> 4) * 32 + (lx >> 4)];
                                    return ch == null ? null : ch.columnAt((lz & 15) * 16 + (lx & 15));
                                }
                                if (lz == -1 && lx >= 0 && lx < TerrainFiles.REGION && nRow != null) {
                                    RegionColumns.ChunkSnapshot ch = nRow[lx >> 4];
                                    return ch == null ? null : ch.columnAt(15 * 16 + (lx & 15));
                                }
                                if (lx == -1 && lz >= 0 && lz < TerrainFiles.REGION && wCol != null) {
                                    RegionColumns.ChunkSnapshot ch = wCol[lz >> 4];
                                    return ch == null ? null : ch.columnAt((lz & 15) * 16 + 15);
                                }
                                return null;
                            };
                            long x0 = Math.max((long) minX, (long) regBaseX);
                            long x1 = Math.min((long) maxX, (long) regBaseX + TerrainFiles.REGION - 1);
                            long z0 = Math.max((long) minZ, (long) regBaseZ);
                            long z1 = Math.min((long) maxZ, (long) regBaseZ + TerrainFiles.REGION - 1);
                            if (downsample != null) downsample.beginRegion(x0, z0, x1, z1);
                            for (RegionColumns.ChunkSnapshot chunk : body) {
                                if (chunk == null) continue;
                                chunk.forEach(c -> {
                                    if (c.x() < minX || c.x() > maxX || c.z() < minZ || c.z() > maxZ) return;
                                    MapColumn litCol = TerrainEngine.withEffectiveLight(c, k.layer(), openSky);
                                    int argb = engine.blockColors.color(litCol, k.layer(), k.height(), effectiveView, lookup, dimMinY, dimMaxY);
                                    if (downsample == null) {
                                        image.setRGB(c.x() - minX, c.z() - minZ, argb);
                                    } else {
                                        downsample.accumulate(c.x(), c.z(), argb);
                                    }
                                });
                            }
                            if (downsample != null) downsample.flushRegion(image, regBaseX, regBaseZ);
                            exportProgress = new ExportProgress(true, exportProgress.completed() + (x1 - x0 + 1) * (z1 - z0 + 1), width * height);
                        }
                    }
                    if (downsample != null) downsample.flushEdges(image);
                    if (result.isCancelled() || gen != engine.generation.get() || Thread.currentThread().isInterrupted()) {
                        throw new CancellationException();
                    }
                    ExportOverlays.render(image, minX, minZ, maxX, maxZ, scale, opts);
                    Path absolute = output.toAbsolutePath();
                    if (absolute.getParent() != null) Files.createDirectories(absolute.getParent());
                    temp = Files.createTempFile(absolute.getParent(), ".ywm-export-", ".png");
                    if (!ImageIO.write(image, "PNG", temp.toFile())) throw new IOException("PNG writer unavailable");
                    if (result.isCancelled() || gen != engine.generation.get()) throw new CancellationException();
                    AtomicFiles.atomicMove(temp, absolute, true);
                } catch (Throwable ex) {
                    failure = ex;
                } finally {
                    if (temp != null) {
                        try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
                    }
                    CpuBudget.release(exportAccount);
                    synchronized (engine.lock) {
                        if (activeExport == result) activeExport = null;
                        engine.evictRegions();
                        exportProgress = new ExportProgress(false, exportProgress.completed(), exportProgress.total());
                    }
                }
                if (failure == null) {
                    result.complete(output);
                } else {
                    result.completeExceptionally(failure);
                    if (failure instanceof Error err) throw err;
                }
            });
        } catch (RejectedExecutionException ex) {
            CpuBudget.release(exportAccount);
            synchronized (engine.lock) {
                if (activeExport == result) activeExport = null;
                exportProgress = new ExportProgress(false, 0, width * height);
            }
            result.completeExceptionally(ex);
        }
        return result;
    }

    private static int averageArgb(int sumA, int sumR, int sumG, int sumB, int cnt) {
        int half = cnt / 2;
        return (((sumA + half) / cnt) << 24)
                | (((sumR + half) / cnt) << 16)
                | (((sumG + half) / cnt) << 8)
                | ((sumB + half) / cnt);
    }

    /** Region-scoped scratch accumulator for downsampled exports; only boundary pixels hit edgeAccum. */
    private static final class DownsampleBuffer {
        private final int minX, minZ, scale;
        private final int[] localA, localR, localG, localB;
        private final short[] localCounts;
        private final Map<Long, int[]> edgeAccum = new HashMap<>();
        private int ox0, oz0, localW, localH;

        DownsampleBuffer(int minX, int minZ, int scale) {
            this.minX = minX;
            this.minZ = minZ;
            this.scale = scale;
            int maxLocalSide = (TerrainFiles.REGION + scale - 1) / scale + 1;
            int cap = maxLocalSide * maxLocalSide;
            this.localA = new int[cap];
            this.localR = new int[cap];
            this.localG = new int[cap];
            this.localB = new int[cap];
            this.localCounts = new short[cap];
        }

        void beginRegion(long x0, long z0, long x1, long z1) {
            ox0 = (int) ((x0 - minX) / scale);
            oz0 = (int) ((z0 - minZ) / scale);
            localW = (int) ((x1 - minX) / scale) - ox0 + 1;
            localH = (int) ((z1 - minZ) / scale) - oz0 + 1;
        }

        void accumulate(int wx, int wz, int argb) {
            int ox = (int) (((long) wx - minX) / scale);
            int oz = (int) (((long) wz - minZ) / scale);
            int off = (oz - oz0) * localW + (ox - ox0);
            localA[off] += (argb >>> 24);
            localR[off] += (argb >> 16) & 255;
            localG[off] += (argb >> 8) & 255;
            localB[off] += argb & 255;
            localCounts[off]++;
        }

        void flushRegion(BufferedImage image, int regBaseX, int regBaseZ) {
            long regEndX = (long) regBaseX + TerrainFiles.REGION;
            long regEndZ = (long) regBaseZ + TerrainFiles.REGION;
            for (int lz = 0; lz < localH; lz++) {
                int oz = oz0 + lz;
                long pixZ0 = (long) minZ + (long) oz * scale;
                boolean zEdge = pixZ0 < regBaseZ || pixZ0 + scale > regEndZ;
                int row = lz * localW;
                for (int lx = 0; lx < localW; lx++) {
                    int off = row + lx;
                    int cnt = localCounts[off];
                    if (cnt == 0) continue;
                    int ox = ox0 + lx;
                    long pixX0 = (long) minX + (long) ox * scale;
                    boolean isEdge = zEdge || pixX0 < regBaseX || pixX0 + scale > regEndX;
                    int a = localA[off], r = localR[off], g = localG[off], b = localB[off];
                    localA[off] = 0;
                    localR[off] = 0;
                    localG[off] = 0;
                    localB[off] = 0;
                    localCounts[off] = 0;
                    if (isEdge) {
                        int[] acc = edgeAccum.computeIfAbsent(TerrainEngine.pack(ox, oz), ignored -> new int[5]);
                        acc[0] += a;
                        acc[1] += r;
                        acc[2] += g;
                        acc[3] += b;
                        acc[4] += cnt;
                    } else {
                        image.setRGB(ox, oz, averageArgb(a, r, g, b, cnt));
                    }
                }
            }
        }

        void flushEdges(BufferedImage image) {
            for (var entry : edgeAccum.entrySet()) {
                long packed = entry.getKey();
                int[] acc = entry.getValue();
                if (acc[4] == 0) continue;
                image.setRGB((int) (packed >> 32), (int) packed, averageArgb(acc[0], acc[1], acc[2], acc[3], acc[4]));
            }
        }
    }

    private RegionData loadRegionSync(Key k, long gen) throws Exception {
        try {
            return engine.worker.submit(() -> engine.loadNow(k, gen)).get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ex;
        } catch (ExecutionException ex) {
            throw ex.getCause() instanceof Exception cause ? cause : new IOException(ex.getCause());
        }
    }

    private RegionData ensureExportNeighbor(Key k, long gen) {
        if (k == null) return null;
        synchronized (engine.lock) {
            RegionData cached = engine.regions.get(k);
            if (cached != null) return cached;
        }
        if (!Files.exists(engine.path(k))) return null;
        try {
            return loadRegionSync(k, gen);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }
}
