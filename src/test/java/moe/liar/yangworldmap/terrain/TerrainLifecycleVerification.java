package moe.liar.yangworldmap.terrain;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import moe.liar.yangworldmap.cache.CpuBudget;
import moe.liar.yangworldmap.core.AtomicFiles;

public final class TerrainLifecycleVerification {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        verifyPixelBudget();
        var root = Files.createTempDirectory("terrain-transition-");
        String dimension = "minecraft:overworld";
        var key = new TerrainEngine.Key("first", dimension, -1, 16, 0, 0);
        try {
            verifyOverviewPriority(root.resolve("priority"), dimension);
            try (var engine = new TerrainEngine(root)) {
                engine.activate("first", dimension);
                var data = new TerrainEngine.RegionData();
                data.columns.put(0, new MapColumn(0, 0, 64, "stone", "plains", 0, 15, 123L,
                        0xffabcdef, "stone", 0xabcdef, 0, 0xabcdef, "stone", 0xffffff, 0));
                data.dirty = true;
                data.revision = 123;
                engine.regions.put(key, data);
                var blocker = Files.writeString(root.resolve("terrain"), "not a directory");
                try {
                    var disabled = engine.setDiskWritesResult(false);
                    check(!disabled.success() && disabled.pendingRegions() == 1 && engine.diskWrites,
                            "A failed flush must leave persistent recording enabled");
                    check(!engine.setLayerHeightResult(32).success() && engine.layerHeight == 16,
                            "Layer change must wait for a successful save");
                    check(!engine.closeResult().success() && !engine.closed && data.needsSave(),
                            "Failed close leaves the region available for retry");
                    check(!engine.activateResult("second", dimension).success() && engine.cachedColumn(dimension, -1, 0, 0) == null,
                            "A new instance must not expose the previous instance's retained data");
                    check(!engine.activateResult("second", dimension).success() && engine.regions.get(key) == data,
                            "Repeated activation cannot report a failed save as successful");
                } finally {
                    Files.delete(blocker);
                }
                check(engine.activateResult("second", dimension).success() && Files.isRegularFile(engine.path(key)),
                        "Retry writes the retained region under its original owner");
                check(engine.setDiskWritesResult(false).success() && !engine.diskWrites, "Disk writes can now be disabled");
            }
            try (var reopened = new TerrainEngine(root)) {
                reopened.activate("first", dimension);
                reopened.prefetchRegion(dimension, -1, 0, 0);
                reopened.flushResult();
                check(Integer.valueOf(64).equals(reopened.cachedHeight(dimension, -1, 0, 0)), "Recovered data survives reopening");
            }
        } finally {
            AtomicFiles.deleteTree(root);
        }
    }

    private static void verifyOverviewPriority(Path root, String dimension) throws Exception {
        try (var engine = new TerrainEngine(root)) {
            engine.activate("priority", dimension);
            engine.setRecording(false);
            var day = new TerrainEngine.ViewRequest("map", "color", false, false, false, true, 15);
            var night = new TerrainEngine.ViewRequest("map", "color", false, false, false, true, 4);
            var release = new CountDownLatch(1);
            var blocked = engine.worker.submit(() -> release.await(5, TimeUnit.SECONDS));
            var flat = engine.flatTiles;
            try {
                check(engine.preloadOverview(0, 0, day), "Idle worker accepts the four overview reads");
                // This barrier runs after exactly four worker dispatches, before any later tickets.
                var firstFour = engine.worker.submit(() -> List.copyOf(flat.readyTiles));
                var promoted = new TerrainEngine.TileKey(dimension, -1, 3, 0, 0, night.cacheKey(3));
                flat.requestTile(promoted, night, engine.tileStamp(promoted));
                for (int x = 0; x < 5; x++) {
                    var detail = new TerrainEngine.TileKey(dimension, -1, 0, x, 0, night.cacheKey(0));
                    flat.requestTile(detail, night, engine.tileStamp(detail));
                }
                check(engine.tileStats().requested() == 8, "Promotion reuses a ticket and the total queue stays bounded");
                check(!engine.preloadOverview(8192, 8192, day), "No partial prefetch batch while busy");
                release.countDown();
                check(blocked.get(5, TimeUnit.SECONDS), "Worker resumed before timeout");
                var dispatched = firstFour.get(5, TimeUnit.SECONDS);
                check(dispatched.size() == 4 && dispatched.getFirst().key().equals(promoted)
                                && dispatched.stream().allMatch(tile -> tile.lightingLevel() == 4),
                        "Visible requests take priority and promotion uses the current light level");
                check(engine.flushResult().success() && flat.readyTiles.size() == 5 && flat.readyPreviews.isEmpty(),
                        "Flush includes all visible jobs, and missing previews publish no empty coverage");
                for (int frame = 0; frame < 5 && engine.hasReadyTiles(); frame++) {
                    engine.frameBudget().beginFrame(System.nanoTime(), 4);
                    flat.uploadReady();
                }
                check(!engine.hasReadyTiles() && flat.emptyTiles.size() == 5, "Only visible empty tiles are committed");
            } finally {
                release.countDown();
            }
        }
    }

    private static void verifyPixelBudget() {
        long previousLimit = CpuBudget.usage().requestedLimitBytes();
        long limit = 64L << 20;
        CpuBudget.setLimit(limit);
        long baseline = CpuBudget.usedBytes();
        var cache = new FlatTileBuilder.Cache();
        var view = new TerrainEngine.ViewRequest("map", "color", true, false, false, false, 15);
        var version = new FlatTileBuilder.Version(1, 1, 1);
        try (var entries = cache.entries) {
            for (int i = 0; i < 320; i++) {
                var key = new TerrainEngine.TileKey("dim", -1, 0, i, 0, view);
                var tile = new FlatTileBuilder.Result(FlatTileBuilder.Status.READY, new int[512 * 512],
                        new byte[512 * 512], false, false);
                cache.put(key, tile, new FlatTileBuilder.Metadata(version, false, new long[64]), limit);
            }
            long retained = CpuBudget.reservedBytes(entries);
            check(entries.size() == 16 && retained >= 16L * (512 * 512 * 5 + 64 * Long.BYTES),
                    "Pixel, light and revision arrays share the same bounded entry");
            check(CpuBudget.usedBytes() == baseline + retained && CpuBudget.usedBytes() <= limit,
                    "All retained arrays count against the shared CPU limit");
            System.out.println("Flat tile budget: 320 inserted, " + entries.size() + " retained, " + retained + " bytes");
            CpuBudget.setLimit(baseline);
            check(entries.size() == 0 && CpuBudget.reservedBytes(entries) == 0, "Shrink releases entire entries");
        } finally {
            CpuBudget.setLimit(previousLimit);
        }
    }
}
