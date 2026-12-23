package moe.liar.yangworldmap.terrain;

import java.nio.file.Files;
import java.nio.file.Path;

/** Focused checks for the tick-local backlog shortlist. */
public final class ChunkSamplerVerification {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static long pos(int x) { return TerrainEngine.pack(x, 0); }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("chunk-sampler-");
        try (TerrainEngine engine = new TerrainEngine(root)) {
            ChunkScheduler scheduler = engine.scheduler;
            var batch = scheduler.new BacklogBatch();
            long now = 10_000_000_000L;

            for (int i = 30; i >= 1; i--) engine.enqueueChunk(pos(i));
            check(batch.pick(0, 0, now) == pos(1), "First selection is nearest");
            check(scheduler.dirtyChunks.size() == 29 && scheduler.dirtyChunks.contains(pos(2)), "Unselected shortlist entries remain queued");
            for (int i = 2; i <= 25; i++) {
                check(batch.pick(0, 0, now) == pos(i), "Nearest order across batches at " + i);
            }
            engine.enqueueChunk(pos(0));
            check(batch.pick(0, 0, now) == pos(0), "New work invalidates the shortlist");
            engine.enqueueChunk(pos(0));
            check(batch.pick(0, 0, now) == pos(0), "A chunk dirtied again after selection remains eligible");
            scheduler.dirtyChunks.clear(); scheduler.dirtyScanArmed = false;

            engine.enqueueChunk(pos(1)); engine.enqueueChunk(pos(2)); engine.enqueueChunk(pos(3));
            scheduler.lastChunkSamples.put(pos(1), now);
            check(batch.pick(0, 0, now) == pos(2), "Cooldown skips a nearer chunk");
            now += TerrainEngine.refreshNanos(16);
            check(batch.pick(0, 0, now) == pos(1), "Expired cooldown forces a fresh nearest selection");
            scheduler.dirtyChunks.clear(); scheduler.lastChunkSamples.clear(); scheduler.dirtyScanArmed = false;

            engine.enqueueChunk(pos(1));
            scheduler.lastChunkSamples.put(pos(1), now);
            check(batch.pick(0, 0, now) == null && scheduler.dirtyChunks.contains(pos(1)), "Cooldown-only work remains queued");
            engine.enqueueChunk(pos(2));
            check(batch.pick(0, 0, now) == pos(2), "New eligible work wakes a cooldown-only queue");
            scheduler.dirtyChunks.clear(); scheduler.lastChunkSamples.clear(); scheduler.dirtyScanArmed = false;

            for (int i = 0; i <= TerrainEngine.MAX_UNLOADED / 2; i++) scheduler.unloadedChunks.put(pos(1000 + i), null);
            engine.enqueueChunk(pos(1)); engine.enqueueChunk(pos(1000)); engine.enqueueChunk(pos(1001));
            check(batch.pick(0, 0, now) == pos(1000), "Retained chunks take priority above half capacity");
            scheduler.unloadedChunks.remove(pos(1001));
            check(batch.pick(0, 0, now) == pos(1), "Retention threshold changes invalidate the shortlist");
            check(batch.pick(0, 0, now) == pos(1001), "Remaining work is not lost");

            scheduler.reset(false);
            scheduler.onChunkLoaded(pos(7));
            scheduler.enqueueChunk(pos(7));
            scheduler.startSample(pos(7));
            scheduler.deferChunk(pos(7), true);
            scheduler.reset(true);
            check(scheduler.loadedChunks.contains(pos(7)) && scheduler.dirtyChunks.contains(pos(7)),
                    "Clearing the cache retains and requeues loaded chunks");
            check(scheduler.deferredChunks.isEmpty() && scheduler.samplingChunks.isEmpty() && scheduler.chunkFailures.isEmpty(),
                    "Clearing the cache drops pending sampling and failure state");
            scheduler.reset(false);
            check(scheduler.loadedChunks.isEmpty() && scheduler.dirtyChunks.isEmpty(),
                    "Changing instance discards loaded and queued chunks");
        } finally {
            Files.deleteIfExists(root);
        }
        System.out.println("Chunk sampler verification passed");
    }
}
