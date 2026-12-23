package moe.liar.yangworldmap.terrain;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class TileWriteQueueVerification {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static TileWriteQueue.Entry<String, String> entry(String key, int lod, long revision, long bytes) {
        return new TileWriteQueue.Entry<>(key, lod, revision, bytes, key + revision);
    }

    private static void verifyQueue() {
        var queue = new TileWriteQueue<String, String>();
        queue.offer(entry("old", 0, 1, 4), 12, 3);
        queue.offer(entry("overview", 4, 1, 4), 12, 3);
        queue.offer(entry("new", 0, 1, 4), 12, 3);
        queue.offer(entry("latest", 0, 1, 4), 12, 3);
        check(queue.size() == 3 && queue.bytes() == 12, "count and byte limits");
        var first = queue.poll();
        check(first.key().equals("overview"), "overview has first priority");
        queue.done(first);
        var second = queue.poll();
        check(second.key().equals("latest"), "newest equal-priority entry survives and runs first");
        queue.done(second);
        check(queue.poll().key().equals("new"), "oldest low-priority entry was evicted");
        queue.clear();

        var active = entry("same", 1, 5, 5);
        queue.offer(active, 20, 4);
        check(queue.poll() == active && queue.current(active), "active entry is current");
        check(!queue.offer(entry("same", 1, 4, 5), 20, 4) && queue.current(active), "older revision cannot supersede");
        queue.offer(entry("same", 1, 6, 8), 20, 4);
        check(!queue.current(active), "replacement invalidates in-flight write");
        queue.done(active);
        check(queue.bytes() == 8 && queue.size() == 1, "replacement accounting");
        check(!queue.offer(entry("same", 1, 7, 21), 20, 4) && queue.isEmpty(), "oversized newest write removes stale pending write");
        queue.offer(entry("a", 0, 1, 7), 20, 4);
        queue.offer(entry("b", 2, 1, 7), 20, 4);
        queue.trim(7, 4);
        check(queue.size() == 1 && queue.poll().key().equals("b"), "budget shrink keeps overview");
        queue.clear();
        queue.offer(active, 20, 4);
        check(queue.poll() == active, "active before reset");
        queue.clear();
        check(!queue.current(active), "reset invalidates in-flight write");
        queue.done(active);
    }

    private static void verifyLifecycle() throws Exception {
        Path root = Files.createTempDirectory("tile-queue-");
        TerrainEngine engine = new TerrainEngine(root);
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        try {
            engine.ioWorker.execute(() -> {
                started.countDown();
                try { release.await(); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            });
            check(started.await(5, TimeUnit.SECONDS), "I/O worker started");
            var source = new TerrainEngine.TileSource("world", "dim", 0, 0, 0, 0, 0, 0,
                    root.resolve("one.tile"), engine.renderEpoch, false);
            engine.renderTileCache.queueSourceWrite(1, 0, source, new int[100], new byte[100], true);
            var cache = engine.renderTileCache;
            check(cache.pendingCount() == 1 && cache.pendingBytes() == 500, "pixel and light bytes counted");
            engine.renderTileCache.setEnabled(false);
            check(cache.pendingCount() == 0 && cache.pendingBytes() == 0, "disable clears queue");
            engine.renderTileCache.setEnabled(true);
            engine.renderTileCache.queueSourceWrite(1, 0, source, new int[100], null, false);
            check(cache.pendingCount() == 0, "noncurrent builds are ignored");
            for (int i = 0; i < 3; i++) {
                var next = new TerrainEngine.TileSource("world", "dim", 0, 0, 0, 0, 0, 0,
                        root.resolve("queued-" + i + ".tile"), engine.renderEpoch, false);
                engine.renderTileCache.queueSourceWrite(1, -1, next, new int[0], null, true);
            }
            AtomicInteger remainingAtBarrier = new AtomicInteger(-1);
            var barrier = engine.ioWorker.submit(() -> {
                remainingAtBarrier.set(cache.pendingCount());
            });
            release.countDown();
            barrier.get(5, TimeUnit.SECONDS);
            check(remainingAtBarrier.get() == 2, "drain yields to already queued I/O after one write");
            check(!Files.exists(root.resolve("queued-2.tile")), "stale build is not written");
            engine.renderTileCache.setEnabled(false);
            engine.ioWorker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            engine.renderTileCache.setEnabled(true);
            var stamp = engine.renderTileCache.renderTileSourceStamp(source);
            long revision = engine.renderTileRevision(source);
            int[] pixels = new int[512 * 512];
            byte[] lights = new byte[pixels.length];
            pixels[7] = 0x12345678;
            lights[7] = 42;
            engine.renderTileCache.queueSourceWrite(1, revision, source, pixels, lights, true);
            engine.ioWorker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            var tile = RenderTileFiles.read(source.file());
            check(tile != null && tile.sourceStamp() == stamp.revision() && tile.paletteStamp() == stamp.palette()
                    && tile.pixels()[7] == pixels[7] && tile.lightMap()[7] == lights[7], "disk format and stamps preserved");
            var rejected = new RenderTileDiskCache(engine, task -> {
                throw new java.util.concurrent.RejectedExecutionException();
            });
            rejected.queueSourceWrite(1, 0, source, new int[100], null, true);
            check(rejected.pendingCount() == 0, "rejected execution releases queued memory");
            for (int i = 0; i < 8; i++) {
                var next = new TerrainEngine.TileSource("world", "dim", 0, 0, 0, 0, 0, 0,
                        root.resolve("flush-" + i + ".tile"), engine.renderEpoch, false);
                cache.queueSourceWrite(1, revision, next, pixels, lights, true);
            }
            check(engine.closeResult().success(), "Close releases the engine budget");
            for (int i = 0; i < 8; i++) check(Files.isRegularFile(root.resolve("flush-" + i + ".tile")),
                    "Close drains all queued images before advancing the generation");
        } finally {
            release.countDown();
            engine.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        verifyQueue();
        verifyLifecycle();
        System.out.println("Tile write queue verification passed");
    }
}
