package moe.liar.yangworldmap.terrain;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/** Incremental client-thread chunk discovery and snapshot submission for {@link TerrainEngine}. */
final class ChunkSampler {
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();

    private final TerrainEngine engine;
    private final AtomicInteger pendingSnapshots = new AtomicInteger();
    private int discoveryIndex, discoveryCenterX, discoveryCenterZ, discoveryRadius;
    private int[] discoveryOrder = new int[0];
    private int discoveryOrderRadius = -1;
    private boolean discoveryPending;
    private boolean loggedSectionLimit;
    private final long[] discoveredBatch = new long[128];
    private SnapshotBuilder snapshotBuilder;

    ChunkSampler(TerrainEngine engine) {
        this.engine = engine;
    }

    /** Chunk offsets within a square radius, nearest first: discovery spreads out from the player. */
    private int[] discoveryOrder(int radius) {
        if (discoveryOrderRadius != radius) {
            discoveryOrder = spiralOrder(radius);
            discoveryOrderRadius = radius;
        }
        return discoveryOrder;
    }

    /** Cell indices of a (2r+1)^2 square, row-major, sorted by distance from the centre cell. */
    static int[] spiralOrder(int radius) {
        int diameter = 2 * radius + 1;
        Integer[] order = new Integer[diameter * diameter];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, Comparator.comparingLong(i -> {
            long dx = i % diameter - radius;
            long dz = i / diameter - radius;
            return dx * dx + dz * dz;
        }));
        return Arrays.stream(order).mapToInt(Integer::intValue).toArray();
    }

    void resetDiscovery(boolean pending) {
        discoveryPending = pending;
        discoveryIndex = 0;
    }

    void cancelSnapshot() {
        SnapshotBuilder b = snapshotBuilder;
        snapshotBuilder = null;
        if (b != null) {
            synchronized (engine.lock) {
                engine.samplingChunks.remove(TerrainEngine.pack(b.cx, b.cz));
                engine.deferChunk(TerrainEngine.pack(b.cx, b.cz), false);
            }
        }
    }

    void clearSnapshotBuilder() {
        snapshotBuilder = null;
        loggedSectionLimit = false;
    }

    /** Visits loaded chunks in spiral order around the player to ensure pre-loaded chunks enter the queue. */
    void stepDiscovery(ClientLevel level, LocalPlayer player) {
        if (!discoveryPending && (discoveryCenterX != (player.blockPosition().getX() >> 4)
                || discoveryCenterZ != (player.blockPosition().getZ() >> 4))) {
            discoveryPending = true;
            discoveryIndex = 0;
        }
        if (!discoveryPending) return;
        if (discoveryIndex == 0) {
            discoveryCenterX = player.blockPosition().getX() >> 4;
            discoveryCenterZ = player.blockPosition().getZ() >> 4;
            discoveryRadius = engine.recordingRadius == 0
                    ? Minecraft.getInstance().options.getEffectiveRenderDistance()
                    : engine.recordingRadius;
        }
        int diameter = 2 * discoveryRadius + 1;
        int total = diameter * diameter;
        int[] order = discoveryOrder(discoveryRadius);
        int found = 0;
        for (int n = 0; n < 128 && discoveryIndex < total; n++, discoveryIndex++) {
            int cell = order[discoveryIndex];
            int cx = discoveryCenterX - discoveryRadius + cell % diameter;
            int cz = discoveryCenterZ - discoveryRadius + cell / diameter;
            if (level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) != null) {
                discoveredBatch[found++] = TerrainEngine.pack(cx, cz);
            }
        }
        if (found > 0) {
            synchronized (engine.lock) {
                for (int i = 0; i < found; i++) {
                    long pos = discoveredBatch[i];
                    if (engine.loadedChunks.size() < TerrainEngine.MAX_CHUNKS
                            && engine.loadedChunks.add(pos)
                            && engine.canRecord()) {
                        engine.enqueueChunk(pos);
                    }
                }
            }
        }
        if (discoveryIndex >= total) discoveryPending = false;
    }

    /** Copies chunk sections and block-light layers incrementally within a dynamic 0.5–1.5 ms per-tick budget. */
    void stepSampling(ClientLevel level, LocalPlayer player, int playerChunkX, int playerChunkZ) {
        if (!engine.recording || engine.memoryPaused) return;
        int backlog;
        synchronized (engine.lock) {
            backlog = engine.dirtyChunks.size() + engine.unloadedChunks.size();
        }
        long budgetNanos = backlog > 64 ? 1_500_000L : 500_000L;
        long deadline = System.nanoTime() + budgetNanos;
        do {
            if (pendingSnapshots.get() >= 12) break;
            if (snapshotBuilder == null) {
                Long pos;
                // Nearest pending chunk first; prefer unloaded chunks when the retention buffer exceeds half capacity.
                synchronized (engine.lock) {
                    if (engine.dirtyChunks.isEmpty()) break;
                    long now = System.nanoTime();
                    if (engine.dirtyScanArmed && now - engine.nextDirtyScanAt < 0
                            && playerChunkX == engine.lastDirtyScanX && playerChunkZ == engine.lastDirtyScanZ) {
                        break;
                    }
                    boolean prioritizeUnloaded = engine.unloadedChunks.size() > TerrainEngine.MAX_UNLOADED / 2;
                    long best = 0;
                    long bestDistance = Long.MAX_VALUE;
                    boolean bestUnloaded = false;
                    long earliestReadyAt = 0;
                    boolean hasCooldown = false;
                    for (long candidate : engine.dirtyChunks) {
                        long dx = (int) (candidate >> 32) - (long) playerChunkX;
                        long dz = (int) candidate - (long) playerChunkZ;
                        boolean isUnloaded = engine.unloadedChunks.containsKey(candidate);
                        Long lastSample = engine.lastChunkSamples.get(candidate);
                        if (lastSample != null && !isUnloaded) {
                            long readyAt = lastSample + TerrainEngine.refreshNanos(16 * Math.max(Math.abs(dx), Math.abs(dz)));
                            if (now - readyAt < 0) {
                                if (!hasCooldown || readyAt - earliestReadyAt < 0) {
                                    earliestReadyAt = readyAt;
                                    hasCooldown = true;
                                }
                                continue;
                            }
                        }
                        long distance = dx * dx + dz * dz;
                        boolean better;
                        if (prioritizeUnloaded && isUnloaded != bestUnloaded) {
                            better = isUnloaded;
                        } else {
                            better = distance < bestDistance;
                        }
                        if (better) {
                            bestDistance = distance;
                            bestUnloaded = isUnloaded;
                            best = candidate;
                            if (distance == 0 && (!prioritizeUnloaded || isUnloaded)) break;
                        }
                    }
                    if (bestDistance == Long.MAX_VALUE) {
                        engine.nextDirtyScanAt = hasCooldown ? earliestReadyAt : now + TerrainEngine.refreshNanos(0);
                        engine.dirtyScanArmed = true;
                        engine.lastDirtyScanX = playerChunkX;
                        engine.lastDirtyScanZ = playerChunkZ;
                        break;
                    }
                    engine.dirtyScanArmed = false;
                    pos = best;
                    engine.dirtyChunks.remove(best);
                }
                int cx = (int) (pos >> 32);
                int cz = (int) (long) pos;
                LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
                boolean retained = false;
                if (chunk == null) {
                    synchronized (engine.lock) { chunk = engine.unloadedChunks.get(pos); }
                    retained = chunk != null;
                }
                int pcx = player.blockPosition().getX() >> 4;
                int pcz = player.blockPosition().getZ() >> 4;
                int radius = engine.recordingRadius == 0
                        ? Minecraft.getInstance().options.getEffectiveRenderDistance()
                        : engine.recordingRadius;
                if (!retained && (Math.abs((long) cx - pcx) > radius || Math.abs((long) cz - pcz) > radius)) {
                    engine.deferChunk(pos, false);
                    continue;
                }
                if (chunk == null) {
                    engine.deferChunk(pos, true);
                    continue;
                }
                if (chunk.getSections().length > TerrainEngine.MAX_SECTIONS) {
                    if (!loggedSectionLimit) {
                        loggedSectionLimit = true;
                        LOG.warn("Skipping chunk {}, {} with {} sections (limit {})", cx, cz, chunk.getSections().length, TerrainEngine.MAX_SECTIONS);
                    }
                    synchronized (engine.lock) {
                        engine.unloadedChunks.remove(pos);
                        engine.chunkFailures.remove(pos);
                        engine.missedChunks++;
                        engine.message = TerrainEngine.translate("chunk_sample_failed", "too many sections");
                    }
                    continue;
                }
                snapshotBuilder = new SnapshotBuilder(
                        cx, cz, chunk, retained, engine.sampleLayer, engine.layer, engine.layerHeight,
                        player.blockPosition().getY(), level.dimensionType().hasCeiling(), level.dimensionType().logicalHeight(),
                        level.dimensionType().hasSkyLight(),
                        level.getChunkSource().getChunk(cx, cz - 1, ChunkStatus.FULL, false),
                        level.getChunkSource().getChunk(cx, cz + 1, ChunkStatus.FULL, false),
                        level.getChunkSource().getChunk(cx - 1, cz, ChunkStatus.FULL, false),
                        level.getChunkSource().getChunk(cx + 1, cz, ChunkStatus.FULL, false));
                synchronized (engine.lock) { engine.samplingChunks.add(pos); }
            }
            SnapshotBuilder b = snapshotBuilder;
            try {
                int i = b.next++;
                var section = b.chunk.getSections()[i];
                if (section != null && (b.layer >= 0 || b.browseLayer >= 0 || !section.hasOnlyAir())) {
                    b.sections[i] = section.copy();
                    b.copyBiomeBorder(i);
                }
                boolean needBlockLight = b.sections[i] != null || (i > 0 && b.sections[i - 1] != null)
                        || (b.layer >= 0 && i * 16L <= (b.layer + 2L) * b.height + 1 && (i + 1L) * 16 >= Math.max(0L, b.layer - 1L) * b.height)
                        || (b.browseLayer >= 0 && i * 16L <= (b.browseLayer + 1L) * b.height + 1 && (i + 1L) * 16 >= (long) b.browseLayer * b.height);
                if (needBlockLight) {
                    var lightEngine = level.getChunkSource().getLightEngine();
                    SectionPos sectionPos = SectionPos.of(b.cx, Math.floorDiv(b.minY, 16) + i, b.cz);
                    DataLayer blockData = lightEngine.getLayerListener(LightLayer.BLOCK)
                            .getDataLayerData(sectionPos);
                    if (blockData != null) b.lights[i] = blockData.copy();
                    boolean skyLightReady = b.hasSkyLight && !b.retained
                            && lightEngine.lightOnInColumn(SectionPos.getZeroNode(b.cx, b.cz));
                    if (skyLightReady) {
                        DataLayer skyData = lightEngine.getLayerListener(LightLayer.SKY)
                                .getDataLayerData(sectionPos);
                        if (skyData != null && !skyData.isDefinitelyFilledWith(0)) {
                            b.lights[b.sections.length + i] = skyData.copy();
                        }
                    }
                }
                if (b.next == b.sections.length) {
                    snapshotBuilder = null;
                    long gen = engine.generation.get();
                    String inst = engine.instance;
                    String dim = engine.dimension;
                    ColumnScanner.Snapshot snapshot = new ColumnScanner.Snapshot(
                            b.cx, b.cz, b.minY, b.sections, b.lights, b.layer, b.browseLayer, b.height,
                            b.reference, System.currentTimeMillis(), b.hasCeiling, b.logicalHeight, b.biomeBorder());
                    pendingSnapshots.incrementAndGet();
                    try {
                        engine.sampleWorker.execute(() -> {
                            boolean complete = false;
                            boolean programFailure = false;
                            try {
                                complete = engine.sample(snapshot, inst, dim, gen, null).complete();
                            } catch (RuntimeException ex) {
                                programFailure = true;
                                LOG.error("Terrain chunk sampling failed at {}, {}", b.cx, b.cz, ex);
                                engine.message = TerrainEngine.translate("chunk_sample_failed", ex.getMessage());
                            } finally {
                                synchronized (engine.lock) {
                                    if (inst.equals(engine.instance) && dim.equals(engine.dimension) && !engine.closed) {
                                        long pos = TerrainEngine.pack(b.cx, b.cz);
                                        engine.samplingChunks.remove(pos);
                                        if (complete && gen == engine.generation.get()) {
                                            if (b.layer == engine.sampleLayer && b.browseLayer == engine.layer) {
                                                engine.lastChunkSamples.put(pos, System.nanoTime());
                                            }
                                            engine.chunkFailures.remove(pos);
                                            if (!engine.dirtyChunks.contains(pos) && !engine.deferredChunks.containsKey(pos)) {
                                                engine.unloadedChunks.remove(pos);
                                            }
                                        } else if (programFailure && gen == engine.generation.get()) {
                                            if (!engine.dirtyChunks.contains(pos)
                                                    && (engine.loadedChunks.contains(pos) || engine.unloadedChunks.containsKey(pos))) {
                                                if (b.layer != engine.sampleLayer || b.browseLayer != engine.layer) {
                                                    engine.enqueueChunk(pos);
                                                } else if (!engine.hasChunkLoadFault(pos)) {
                                                    engine.chunkFaults.add(pos);
                                                } else {
                                                    engine.deferChunk(pos, true);
                                                }
                                            }
                                        } else if (gen == engine.generation.get() && engine.recording) {
                                            engine.deferChunk(pos, true);
                                        }
                                    }
                                }
                                pendingSnapshots.decrementAndGet();
                            }
                        });
                    } catch (RejectedExecutionException ex) {
                        pendingSnapshots.decrementAndGet();
                        throw ex;
                    }
                }
            } catch (RuntimeException ex) {
                snapshotBuilder = null;
                LOG.error("Terrain chunk snapshot failed at {}, {}", b.cx, b.cz, ex);
                synchronized (engine.lock) {
                    long pos = TerrainEngine.pack(b.cx, b.cz);
                    engine.samplingChunks.remove(pos);
                    if (!engine.dirtyChunks.contains(pos)
                            && (engine.loadedChunks.contains(pos) || engine.unloadedChunks.containsKey(pos))) {
                        if (b.layer != engine.sampleLayer || b.browseLayer != engine.layer) engine.enqueueChunk(pos);
                        else engine.chunkFaults.add(pos);
                    }
                }
                engine.message = TerrainEngine.translate("chunk_sample_failed", ex.getMessage());
            }
        } while (System.nanoTime() < deadline);
    }

    private static final class SnapshotBuilder {
        final int cx, cz, minY, layer, browseLayer, height, reference, logicalHeight;
        final boolean retained, hasCeiling, hasSkyLight;
        final LevelChunk chunk;
        final LevelChunk northChunk, southChunk, westChunk, eastChunk;
        final LevelChunkSection[] sections;
        final DataLayer[] lights;
        net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] northBiomes, southBiomes, westBiomes, eastBiomes;
        int next;

        SnapshotBuilder(int cx, int cz, LevelChunk chunk, boolean retained, int layer, int browseLayer, int height,
                        int reference, boolean hasCeiling, int logicalHeight, boolean hasSkyLight,
                        LevelChunk northChunk, LevelChunk southChunk, LevelChunk westChunk, LevelChunk eastChunk) {
            this.cx = cx;
            this.cz = cz;
            this.chunk = chunk;
            this.retained = retained;
            this.minY = chunk.getMinY();
            this.layer = layer;
            this.browseLayer = browseLayer;
            this.height = height;
            this.reference = reference;
            this.hasCeiling = hasCeiling;
            this.hasSkyLight = hasSkyLight;
            this.logicalHeight = logicalHeight;
            this.northChunk = northChunk;
            this.southChunk = southChunk;
            this.westChunk = westChunk;
            this.eastChunk = eastChunk;
            this.sections = new LevelChunkSection[chunk.getSections().length];
            this.lights = new DataLayer[sections.length * 2];
        }

        @SuppressWarnings("unchecked")
        private net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] allocBorder() {
            return new net.minecraft.core.Holder[sections.length * 16];
        }

        void copyBiomeBorder(int i) {
            int base = i * 16;
            if (northChunk != null && i < northChunk.getSections().length && northChunk.getSections()[i] != null) {
                if (northBiomes == null) northBiomes = allocBorder();
                var s = northChunk.getSections()[i];
                for (int qy = 0; qy < 4; qy++) for (int qx = 0; qx < 4; qx++) northBiomes[base + qy * 4 + qx] = s.getNoiseBiome(qx, qy, 3);
            }
            if (southChunk != null && i < southChunk.getSections().length && southChunk.getSections()[i] != null) {
                if (southBiomes == null) southBiomes = allocBorder();
                var s = southChunk.getSections()[i];
                for (int qy = 0; qy < 4; qy++) for (int qx = 0; qx < 4; qx++) southBiomes[base + qy * 4 + qx] = s.getNoiseBiome(qx, qy, 0);
            }
            if (westChunk != null && i < westChunk.getSections().length && westChunk.getSections()[i] != null) {
                if (westBiomes == null) westBiomes = allocBorder();
                var s = westChunk.getSections()[i];
                for (int qy = 0; qy < 4; qy++) for (int qz = 0; qz < 4; qz++) westBiomes[base + qy * 4 + qz] = s.getNoiseBiome(3, qy, qz);
            }
            if (eastChunk != null && i < eastChunk.getSections().length && eastChunk.getSections()[i] != null) {
                if (eastBiomes == null) eastBiomes = allocBorder();
                var s = eastChunk.getSections()[i];
                for (int qy = 0; qy < 4; qy++) for (int qz = 0; qz < 4; qz++) eastBiomes[base + qy * 4 + qz] = s.getNoiseBiome(0, qy, qz);
            }
        }

        ColumnScanner.BiomeBorder biomeBorder() {
            if (northBiomes == null && southBiomes == null && westBiomes == null && eastBiomes == null) return null;
            return new ColumnScanner.BiomeBorder(northBiomes, southBiomes, westBiomes, eastBiomes);
        }
    }
}
