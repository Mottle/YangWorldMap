package moe.liar.yangworldmap.terrain;

import net.minecraft.world.level.chunk.LevelChunk;
import java.util.*;

/** Owns chunk scheduling state. All state is guarded by the engine terrain lock. */
final class ChunkScheduler {
    static final int MAX_UNLOADED = 1024;
    private final TerrainEngine engine;
    private final Object lock;
    long nextDirtyScanAt;
    boolean dirtyScanArmed;
    int lastDirtyScanX = Integer.MIN_VALUE, lastDirtyScanZ = Integer.MIN_VALUE;
    final LinkedHashSet<Long> dirtyChunks = new LinkedHashSet<>();
    final LinkedHashMap<Long, Long> deferredChunks = new LinkedHashMap<>();
    final Map<Long, Integer> chunkFailures = new HashMap<>();
    final Set<Long> chunkFaults = new HashSet<>();
    final Set<Long> samplingChunks = new HashSet<>();
    final Set<Long> loadedChunks = new HashSet<>();
    final LinkedHashMap<Long, LevelChunk> unloadedChunks = new LinkedHashMap<>();
    final Map<Long, Long> lastChunkSamples = new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Long> entry) { return size() > TerrainEngine.MAX_CHUNKS; }
    };
    ChunkScheduler(TerrainEngine engine) { this.engine = engine; this.lock = engine.lock; }

    /** A small, tick-local shortlist. Entries stay dirty until actually selected. */
    final class BacklogBatch {
        private static final int LIMIT = 12;
        private final long[] positions = new long[LIMIT];
        private final long[] distances = new long[LIMIT];
        private final boolean[] unloaded = new boolean[LIMIT];
        private int count, next;
        private boolean prioritized, hasCooldown;
        private long earliestReadyAt;

        Long pick(int playerX, int playerZ, long now) {
            synchronized (lock) {
                boolean priority = unloadedChunks.size() > TerrainEngine.MAX_UNLOADED / 2;
                if (next < count && dirtyScanArmed && playerX == lastDirtyScanX && playerZ == lastDirtyScanZ
                        && priority == prioritized && (!hasCooldown || now - earliestReadyAt < 0)) {
                    long pos = positions[next];
                    boolean retained = unloadedChunks.containsKey(pos);
                    Long lastSample = lastChunkSamples.get(pos);
                    long dx = (int) (pos >> 32) - (long) playerX;
                    long dz = (int) pos - (long) playerZ;
                    if (dirtyChunks.contains(pos) && retained == unloaded[next]
                            && (retained || lastSample == null || now - (lastSample
                            + TerrainEngine.refreshNanos(16 * Math.max(Math.abs(dx), Math.abs(dz)))) >= 0)) {
                        next++;
                        dirtyChunks.remove(pos);
                        return pos;
                    }
                }
                count = next = 0;
                if (dirtyChunks.isEmpty()) return null;
                if (dirtyScanArmed && now - nextDirtyScanAt < 0
                        && playerX == lastDirtyScanX && playerZ == lastDirtyScanZ) return null;
                prioritized = priority;
                hasCooldown = false;
                for (Long candidate : dirtyChunks) {
                    long dx = (int) (candidate >> 32) - (long) playerX;
                    long dz = candidate.intValue() - (long) playerZ;
                    boolean retained = unloadedChunks.containsKey(candidate);
                    Long lastSample = lastChunkSamples.get(candidate);
                    if (lastSample != null && !retained) {
                        long readyAt = lastSample + TerrainEngine.refreshNanos(16 * Math.max(Math.abs(dx), Math.abs(dz)));
                        if (now - readyAt < 0) {
                            if (!hasCooldown || readyAt - earliestReadyAt < 0) earliestReadyAt = readyAt;
                            hasCooldown = true;
                            continue;
                        }
                    }
                    long distance = dx * dx + dz * dz;
                    if (count == LIMIT && !better(retained, distance, unloaded[LIMIT - 1], distances[LIMIT - 1])) continue;
                    int index = 0;
                    while (index < count && !better(retained, distance, unloaded[index], distances[index])) index++;
                    int end = Math.min(count, LIMIT - 1);
                    for (int i = end; i > index; i--) {
                        positions[i] = positions[i - 1];
                        distances[i] = distances[i - 1];
                        unloaded[i] = unloaded[i - 1];
                    }
                    positions[index] = candidate;
                    distances[index] = distance;
                    unloaded[index] = retained;
                    if (count < LIMIT) count++;
                }
                lastDirtyScanX = playerX;
                lastDirtyScanZ = playerZ;
                dirtyScanArmed = true;
                if (count == 0) {
                    nextDirtyScanAt = hasCooldown ? earliestReadyAt : now + TerrainEngine.refreshNanos(0);
                    return null;
                }
                // Enqueue and retention changes disarm this marker; an expired marker never delays a scan.
                nextDirtyScanAt = now;
                long pos = positions[next++];
                dirtyChunks.remove(pos);
                return pos;
            }
        }

        private boolean better(boolean aUnloaded, long aDistance, boolean bUnloaded, long bDistance) {
            if (prioritized && aUnloaded != bUnloaded) return aUnloaded;
            return aDistance < bDistance;
        }
    }

    private final BacklogBatch batch = new BacklogBatch();
    void resetBatch() { synchronized (lock) { batch.count = batch.next = 0; } }
    Long pick(int x, int z, long now) { return batch.pick(x, z, now); }
    void enqueueLoaded() {
        synchronized (lock) {
            dirtyScanArmed = false;
            for (long p : loadedChunks) {
                if (chunkFaults.contains(p)) continue;
                if (dirtyChunks.size() >= TerrainEngine.MAX_CHUNKS) { deferChunk(p, false); continue; }
                deferredChunks.remove(p);
                dirtyChunks.add(p);
            }
        }
    }
    void retryChunkFaults() {
        synchronized (lock) {
            chunkFaults.clear();
            lastChunkSamples.clear();
            dirtyScanArmed = false;
            enqueueLoaded();
            for (long p : unloadedChunks.keySet()) enqueueChunk(p);
        }
    }
    void deferChunk(long pos, boolean failure) {
        synchronized (lock) {
            if (!loadedChunks.contains(pos) && !unloadedChunks.containsKey(pos)) return;
            if (!deferredChunks.containsKey(pos) && deferredChunks.size() >= TerrainEngine.MAX_CHUNKS) { engine.missedChunks++; return; }
            dirtyChunks.remove(pos);
            dirtyScanArmed = false;
            int attempts = failure ? Math.min(5, chunkFailures.getOrDefault(pos, 0)) : 0;
            if (failure) chunkFailures.put(pos, attempts + 1);
            deferredChunks.put(pos, failure ? System.nanoTime() + Math.min(4_000_000_000L, 250_000_000L << attempts) : null);
        }
    }
    void enqueueChunk(long p) {
        synchronized (lock) {
            if (dirtyChunks.size() < TerrainEngine.MAX_CHUNKS || dirtyChunks.contains(p)) {
                deferredChunks.remove(p); dirtyChunks.add(p); dirtyScanArmed = false;
            } else {
                deferChunk(p, false); engine.message = TerrainEngine.translate("sample_queue_full");
            }
        }
    }
    void invalidate() {
        synchronized (lock) { lastChunkSamples.clear(); dirtyScanArmed = false; chunkFaults.clear(); }
    }
    void reset(boolean keepLoaded) {
        synchronized (lock) {
            dirtyScanArmed = false;
            dirtyChunks.clear(); deferredChunks.clear(); chunkFailures.clear(); samplingChunks.clear(); unloadedChunks.clear();
            if (keepLoaded) enqueueLoaded(); else loadedChunks.clear();
        }
    }
    void promoteDeferred(int pcx, int pcz, int radius, Set<Long> blockedRegions) {
        synchronized (lock) {
            long now = System.nanoTime();
            Iterator<Map.Entry<Long, Long>> it = deferredChunks.entrySet().iterator();
            while (it.hasNext() && dirtyChunks.size() < TerrainEngine.MAX_CHUNKS) {
                var entry = it.next(); long p = entry.getKey();
                if (chunkFaults.contains(p)) continue;
                if (!blockedRegions.isEmpty() && blockedRegions.contains(TerrainEngine.pack(
                        Math.floorDiv((int) (p >> 32), 32), Math.floorDiv((int) p, 32)))) continue;
                if ((entry.getValue() != null && now - entry.getValue() < 0) || (!unloadedChunks.containsKey(p) && (Math.abs((long)(int)(p >> 32) - pcx) > radius || Math.abs((long)(int)p - pcz) > radius))) continue;
                dirtyChunks.add(p); dirtyScanArmed = false; it.remove();
            }
        }
    }
    void onChunkLoaded(long p) {
        synchronized (lock) {
            chunkFaults.remove(p); unloadedChunks.remove(p); dirtyScanArmed = false;
            if (loadedChunks.size() < TerrainEngine.MAX_CHUNKS || loadedChunks.contains(p)) loadedChunks.add(p);
            if (engine.canRecord()) enqueueChunk(p);
        }
    }
    void discard(long p) {
        synchronized (lock) { loadedChunks.remove(p); dirtyChunks.remove(p); unloadedChunks.remove(p); deferredChunks.remove(p); chunkFailures.remove(p); chunkFaults.remove(p); dirtyScanArmed = false; }
    }
    void onChunkUnloaded(long p, LevelChunk chunk) {
        synchronized (lock) {
            loadedChunks.remove(p);
            if (engine.canRecord() && (dirtyChunks.contains(p) || deferredChunks.containsKey(p) || samplingChunks.contains(p))) {
                if (unloadedChunks.size() < MAX_UNLOADED || unloadedChunks.containsKey(p)) { unloadedChunks.put(p, chunk); dirtyScanArmed = false; }
                else { dirtyChunks.remove(p); deferredChunks.remove(p); chunkFailures.remove(p); chunkFaults.remove(p); dirtyScanArmed = false; engine.missedChunks++; engine.message = TerrainEngine.translate("unloaded_queue_full"); }
            } else if (!engine.canRecord()) {
                dirtyChunks.remove(p); deferredChunks.remove(p); chunkFailures.remove(p); unloadedChunks.remove(p); chunkFaults.remove(p); dirtyScanArmed = false;
            } else { unloadedChunks.remove(p); chunkFaults.remove(p); dirtyScanArmed = false; }
        }
    }
    void discovered(long[] positions, int count) {
        synchronized (lock) {
            for (int i = 0; i < count; i++) {
                long p = positions[i];
                if (loadedChunks.size() < TerrainEngine.MAX_CHUNKS && loadedChunks.add(p) && engine.canRecord()) enqueueChunk(p);
            }
        }
    }
    void markDirty(long p, boolean loadedOnly) {
        synchronized (lock) {
            if (engine.canRecord() && (!loadedOnly || loadedChunks.contains(p))) { chunkFaults.remove(p); enqueueChunk(p); }
        }
    }
    int backlogSize() { synchronized (lock) { return dirtyChunks.size() + unloadedChunks.size(); } }
    LevelChunk retained(long p) { synchronized (lock) { return unloadedChunks.get(p); } }
    void startSample(long p) { synchronized (lock) { samplingChunks.add(p); } }
    void cancelSample(long p) { synchronized (lock) { samplingChunks.remove(p); deferChunk(p, false); } }
    void skipSample(long p) { synchronized (lock) { unloadedChunks.remove(p); chunkFailures.remove(p); dirtyScanArmed = false; } }
    void snapshotFailed(long p, int layer, int browseLayer) {
        synchronized (lock) {
            samplingChunks.remove(p);
            if (!dirtyChunks.contains(p) && (loadedChunks.contains(p) || unloadedChunks.containsKey(p))) {
                if (layer != engine.sampleLayer || browseLayer != engine.layer) enqueueChunk(p);
                else chunkFaults.add(p);
            }
        }
    }
    void finishSample(long p, String instance, String dimension, long generation, int layer, int browseLayer,
                      boolean complete, boolean programFailure) {
        synchronized (lock) {
            if (!instance.equals(engine.instance) || !dimension.equals(engine.dimension) || engine.closed) return;
            samplingChunks.remove(p);
            if (complete && generation == engine.generation.get()) {
                if (layer == engine.sampleLayer && browseLayer == engine.layer) lastChunkSamples.put(p, System.nanoTime());
                chunkFailures.remove(p);
                if (!dirtyChunks.contains(p) && !deferredChunks.containsKey(p)) { unloadedChunks.remove(p); dirtyScanArmed = false; }
            } else if (programFailure && generation == engine.generation.get()) {
                if (!dirtyChunks.contains(p) && (loadedChunks.contains(p) || unloadedChunks.containsKey(p))) {
                    if (layer != engine.sampleLayer || browseLayer != engine.layer) enqueueChunk(p);
                    else if (!engine.hasChunkLoadFault(p)) chunkFaults.add(p);
                    else deferChunk(p, true);
                }
            } else if (generation == engine.generation.get() && engine.recording) deferChunk(p, true);
        }
    }
    boolean hasDeferred() { synchronized (lock) { return !deferredChunks.isEmpty(); } }
    int dirtyCount() { synchronized (lock) { return dirtyChunks.size(); } }
    int retainedCount() { synchronized (lock) { return unloadedChunks.size(); } }
    void retryRegion(int rx, int rz) {
        synchronized (lock) {
            Set<Long> candidates = new HashSet<>(loadedChunks);
            candidates.addAll(unloadedChunks.keySet());
            for (long p : candidates) if (Math.floorDiv((int) (p >> 32), 32) == rx && Math.floorDiv((int) p, 32) == rz) {
                chunkFaults.remove(p); enqueueChunk(p);
            }
        }
    }
    boolean refresh(long p) {
        synchronized (lock) {
            if (!loadedChunks.contains(p) && !unloadedChunks.containsKey(p)) return false;
            chunkFaults.remove(p); chunkFailures.remove(p); enqueueChunk(p); return true;
        }
    }
}
