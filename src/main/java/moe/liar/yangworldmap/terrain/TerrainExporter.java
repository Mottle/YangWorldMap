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
import java.util.HashSet;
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
                            if (emptyInMemory.contains(TerrainEngine.pack(rx, rz))) continue;
                            try {
                                Summary summary = engine.readCurrentSummary(
                                        new Key(inst, dim, layer, height, rx, rz), TerrainEngine.fileVersion(file));
                                if (summary != null && summary.count() == 0) continue;
                            } catch (IOException ignored) { }
                            minRx = Math.min(minRx, rx);
                            maxRx = Math.max(maxRx, rx);
                            minRz = Math.min(minRz, rz);
                            maxRz = Math.max(maxRz, rz);
                        } catch (NumberFormatException ignored) { }
                    }
                } catch (IOException ignored) { }
            }
        }
        if (minRx > maxRx || minRz > maxRz) return null;
        int minX = (int) Math.max(Integer.MIN_VALUE, (long) minRx * TerrainFiles.REGION);
        int minZ = (int) Math.max(Integer.MIN_VALUE, (long) minRz * TerrainFiles.REGION);
        int maxX = (int) Math.min(Integer.MAX_VALUE, (long) maxRx * TerrainFiles.REGION + TerrainFiles.REGION - 1L);
        int maxZ = (int) Math.min(Integer.MAX_VALUE, (long) maxRz * TerrainFiles.REGION + TerrainFiles.REGION - 1L);
        return new int[]{minX, minZ, maxX, maxZ};
    }

    /** Exports recorded pixels plus optional view styling and vector overlays asynchronously. */
    CompletableFuture<Path> exportRegion(Path output, int layer, int minX, int minZ, int maxX, int maxZ, ExportOptions options) {
        long width = (long) maxX - minX + 1;
        long height = (long) maxZ - minZ + 1;
        if (width <= 0 || height <= 0 || width > 64_000_000L || height > 64_000_000L || width * height > 64_000_000L) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("export dimensions"));
        }
        long imageBytes = width * height * 4;
        // Reserve enough of the CPU cache budget for the output image plus region I/O overhead.
        long requiredExportBytes = imageBytes * 2 + TerrainEngine.WORK_RESERVE;
        if (requiredExportBytes > engine.cpuBudget || imageBytes > Runtime.getRuntime().maxMemory() / 8) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(TerrainEngine.translate("export_memory_limit")));
        }
        Objects.requireNonNull(output);
        ExportOptions opts = options == null ? ExportOptions.PLAIN : options;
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
        boolean needNeighbors = effectiveView.shading() || effectiveView.contours();
        try {
            engine.ioWorker.execute(() -> {
                Path temp = null;
                Throwable failure = null;
                try {
                    synchronized (engine.lock) { engine.evictRegions(); }
                    BufferedImage image = new BufferedImage((int) width, (int) height, BufferedImage.TYPE_INT_ARGB);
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
                            synchronized (engine.lock) {
                                if (!engine.active(k, gen) || result.isCancelled()) throw new CancellationException();
                                RegionData region = engine.regions.get(k);
                                if (region == null) region = r;
                                RegionData north = northKey == null ? null : engine.regions.getOrDefault(northKey, loadedNorth);
                                RegionData west = westKey == null ? null : engine.regions.getOrDefault(westKey, loadedWest);
                                RegionData current = region;
                                for (MapColumn c : current.columns.values()) {
                                    if (c.x() >= minX && c.x() <= maxX && c.z() >= minZ && c.z() <= maxZ) {
                                        image.setRGB(c.x() - minX, c.z() - minZ,
                                                engine.blockColors.color(c, k.layer(), k.height(), effectiveView,
                                                        (x, z) -> engine.nearby(k, current, north, west, x, z)));
                                    }
                                }
                                long x0 = Math.max((long) minX, (long) rx * TerrainFiles.REGION);
                                long x1 = Math.min((long) maxX, (long) rx * TerrainFiles.REGION + TerrainFiles.REGION - 1);
                                long z0 = Math.max((long) minZ, (long) rz * TerrainFiles.REGION);
                                long z1 = Math.min((long) maxZ, (long) rz * TerrainFiles.REGION + TerrainFiles.REGION - 1);
                                exportProgress = new ExportProgress(true, exportProgress.completed() + (x1 - x0 + 1) * (z1 - z0 + 1), width * height);
                                engine.evictRegions();
                            }
                        }
                    }
                    if (result.isCancelled() || gen != engine.generation.get() || Thread.currentThread().isInterrupted()) {
                        throw new CancellationException();
                    }
                    ExportOverlays.render(image, minX, minZ, maxX, maxZ, opts);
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
