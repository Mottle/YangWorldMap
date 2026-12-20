package moe.liar.yangworldmap.terrain;

import com.mojang.logging.LogUtils;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.ReportedException;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtException;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;

/** Singleplayer Anvil (.mca) region backfill isolated from {@link TerrainEngine}'s cache/rendering logic. */
public final class AnvilBackfill {
    private static final Logger LOG = LogUtils.getLogger();
    private static final int MAX_CHUNKS = 100_000;
    private static final int REGION_HEADER_BYTES = 4096;
    private static final int MAX_SAMPLE_ATTEMPTS = 3;
    private static final int MAX_FAILED_LOGS = 10;

    @FunctionalInterface
    interface Translator {
        String translate(String key, Object... args);
    }

    @FunctionalInterface
    interface ChunkPresence {
        boolean isRecorded(String inst, String dim, int cx, int cz, long gen);
    }

    @FunctionalInterface
    interface Sampler {
        TerrainEngine.SampleResult sample(ColumnScanner.Snapshot snapshot, String inst, String dim,
                                          long gen, CompletableFuture<Void> job) throws Exception;
    }

    record RegionBatch(int rx, int rz, List<ChunkPos> chunks) { }

    enum ChunkOutcome { OK, REGION_OVER_BUDGET, FAILED }

    private static final class InvalidChunkLight extends RuntimeException {
        InvalidChunkLight(String message) { super(message); }
    }

    private static final class ChunkReadIoException extends RuntimeException {
        ChunkReadIoException(IOException cause) { super(cause.getMessage(), cause); }
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "yangworldmap-backfill");
        t.setDaemon(true);
        return t;
    });
    private final LongSupplier generation;
    private final BooleanSupplier activeRecording;
    private final IntSupplier layerHeight;
    private final ChunkPresence chunkPresence;
    private final Sampler sampler;
    private final Supplier<TerrainEngine.SaveResult> flush;
    private final Consumer<String> messageSink;
    private final Translator translator;
    private final Object stateLock = new Object();
    private volatile boolean closed;
    private volatile CompletableFuture<Void> active;
    private volatile int total, done, imported, errors;
    private volatile String lastMessage = "";
    private boolean dirtySinceFlush;
    private int failedLogs;

    AnvilBackfill(LongSupplier generation, BooleanSupplier activeRecording, IntSupplier layerHeight,
                  ChunkPresence chunkPresence, Sampler sampler, Supplier<TerrainEngine.SaveResult> flush,
                  Consumer<String> messageSink, Translator translator) {
        this.generation = generation;
        this.activeRecording = activeRecording;
        this.layerHeight = layerHeight;
        this.chunkPresence = chunkPresence;
        this.sampler = sampler;
        this.flush = flush;
        this.messageSink = messageSink;
        this.translator = translator;
    }

    public String lastMessage() {
        return lastMessage;
    }

    private void reportMessage(String message) {
        lastMessage = message;
        messageSink.accept(message);
    }

    CompletableFuture<Void> start(String instance, String dimension, boolean engineClosed) {
        synchronized (stateLock) {
            if (closed || engineClosed) {
                return CompletableFuture.failedFuture(new IllegalStateException(translator.translate("backfill_world_required")));
            }
            if (active != null && !active.isDone()) return active;
            Minecraft client = Minecraft.getInstance();
            IntegratedServer server = client.getSingleplayerServer();
            if (server == null || client.level == null || instance.isEmpty() || !activeRecording.getAsBoolean()) {
                return CompletableFuture.failedFuture(new IllegalStateException(translator.translate("backfill_world_required")));
            }
            ServerLevel level = server.getLevel(client.level.dimension());
            if (level == null || !client.level.dimension().identifier().toString().equals(dimension)) {
                return CompletableFuture.failedFuture(new IllegalStateException(translator.translate("dimension_unavailable")));
            }
            Path regionDirectory = DimensionType.getStorageFolder(level.dimension(), server.getWorldPath(LevelResource.ROOT)).resolve("region");
            long gen = generation.getAsLong();
            int height = layerHeight.getAsInt();
            CompletableFuture<Void> result = new CompletableFuture<>();
            active = result;
            try {
                worker.execute(() -> run(result, level, regionDirectory, instance, dimension, gen, height));
            } catch (RejectedExecutionException ex) {
                if (active == result) active = null;
                result.completeExceptionally(ex);
            }
            return result;
        }
    }

    private void checkActive(CompletableFuture<Void> result, long gen) {
        if (result.isCancelled() || closed || gen != generation.getAsLong() || !activeRecording.getAsBoolean()) {
            throw new CancellationException();
        }
    }

    private void flushOrFail(CompletableFuture<Void> result, long gen) throws IOException {
        checkActive(result, gen);
        TerrainEngine.SaveResult saved = flush.get();
        checkActive(result, gen);
        if (!saved.success()) {
            String detail = saved.error() == null || saved.error().isEmpty()
                    ? translator.translate("partial_save")
                    : saved.error();
            throw new IOException(detail);
        }
        dirtySinceFlush = false;
    }

    ChunkOutcome sampleWithBackpressure(ColumnScanner.Snapshot snapshot, ChunkPos pos, String inst, String dim,
                                        long gen, CompletableFuture<Void> result) throws Exception {
        for (int attempt = 0; ; attempt++) {
            boolean canRetry = attempt + 1 < MAX_SAMPLE_ATTEMPTS;
            checkActive(result, gen);
            TerrainEngine.SampleResult sampled = sampler.sample(snapshot, inst, dim, gen, result);
            if (sampled.changed()) {
                imported++;
                dirtySinceFlush = true;
            }
            switch (sampled.status()) {
                case OK -> {
                    return ChunkOutcome.OK;
                }
                case ABORTED -> throw new CancellationException();
                case RETRY_EVICTED -> {
                    if (canRetry) {
                        if (attempt == 1) flushOrFail(result, gen);
                        continue;
                    }
                    if (failedLogs < MAX_FAILED_LOGS) {
                        failedLogs++;
                        LOG.warn("Backfill chunk {} in region ({}, {}) evicted repeatedly during sampling",
                                pos, pos.getRegionX(), pos.getRegionZ());
                    }
                    errors++;
                    reportMessage(translator.translate("backfill_chunk_failed", pos.toString(), "region evicted during sampling"));
                    return ChunkOutcome.FAILED;
                }
                case MEMORY_FULL -> {
                    if (canRetry) {
                        flushOrFail(result, gen);
                        continue;
                    }
                    LOG.warn("Backfill could not fit region ({}, {}) within CPU cache budget; skipping remaining chunks in this region",
                            pos.getRegionX(), pos.getRegionZ());
                    reportMessage(translator.translate("memory_full"));
                    return ChunkOutcome.REGION_OVER_BUDGET;
                }
                case FAILED -> {
                    if (failedLogs < MAX_FAILED_LOGS) {
                        failedLogs++;
                        LOG.warn("Backfill failed to sample chunk {} in region ({}, {}): terrain region unavailable",
                                pos, pos.getRegionX(), pos.getRegionZ());
                    }
                    errors++;
                    reportMessage(translator.translate("backfill_chunk_failed", pos.toString(), "terrain region unavailable"));
                    return ChunkOutcome.FAILED;
                }
            }
        }
    }

    private List<RegionBatch> scanRegionBatches(Path regionDirectory, CompletableFuture<Void> result, long gen) throws IOException {
        List<RegionBatch> batches = new ArrayList<>();
        int scannedTotal = 0;
        if (!Files.isDirectory(regionDirectory)) return batches;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(regionDirectory, "r.*.*.mca")) {
            for (Path file : files) {
                if (result.isCancelled() || gen != generation.getAsLong()) throw new CancellationException();
                String[] parts = file.getFileName().toString().split("\\.");
                if (parts.length != 4) continue;
                try {
                    long size = Files.size(file);
                    if (size == 0) continue;
                    if (size < REGION_HEADER_BYTES) {
                        throw new IOException("truncated region header (" + size + " bytes)");
                    }
                    int rx = Integer.parseInt(parts[1]), rz = Integer.parseInt(parts[2]);
                    List<ChunkPos> batch = new ArrayList<>();
                    try (DataInputStream input = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
                        for (int i = 0; i < 1024; i++) {
                            if (input.readInt() != 0) {
                                if (scannedTotal >= MAX_CHUNKS) {
                                    if (!batch.isEmpty()) batches.add(new RegionBatch(rx, rz, batch));
                                    throw new IOException(translator.translate("backfill_limit"));
                                }
                                batch.add(new ChunkPos(Math.addExact(Math.multiplyExact(rx, 32), i & 31),
                                        Math.addExact(Math.multiplyExact(rz, 32), i >> 5)));
                                scannedTotal++;
                            }
                        }
                    }
                    if (!batch.isEmpty()) batches.add(new RegionBatch(rx, rz, batch));
                } catch (IOException | IllegalArgumentException | ArithmeticException ex) {
                    errors++;
                    String reason = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    reportMessage(translator.translate("backfill_region_failed", reason));
                    if (scannedTotal >= MAX_CHUNKS) break;
                }
            }
        }
        return batches;
    }

    private SerializableChunkData loadAndParseChunk(ServerLevel level, ChunkPos pos, int currentDataVersion,
                                                    Optional<Identifier> generatorId) {
        Optional<CompoundTag> tag;
        try {
            tag = await(level.getChunkSource().chunkMap.read(pos));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        } catch (IOException ex) {
            throw new ChunkReadIoException(ex);
        } catch (CancellationException | NbtException | ReportedException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new CompletionException(ex);
        }
        if (tag.isEmpty()) return null;
        CompoundTag raw = tag.get();
        CompoundTag upgraded;
        if (NbtUtils.getDataVersion(raw, -1) >= currentDataVersion) {
            upgraded = raw;
        } else {
            var server = level.getServer();
            if (server == null || server.isStopped()) throw new CancellationException();
            try {
                upgraded = await(server.submit(() -> level.getChunkSource().chunkMap.upgradeChunkTag(
                        raw.copy(), -1, ChunkMap.getChunkDataFixContextTag(level.dimension(), generatorId),
                        currentDataVersion)));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new CancellationException();
            } catch (CancellationException | ReportedException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new CompletionException(ex);
            }
        }
        return parseChunk(level, level.palettedContainerFactory(), upgraded);
    }

    private void run(CompletableFuture<Void> result, ServerLevel level, Path regionDirectory,
                     String inst, String dim, long gen, int height) {
        try {
            if (active != result) throw new CancellationException();
            checkActive(result, gen);
            done = total = imported = errors = 0;
            lastMessage = "";
            dirtySinceFlush = false;
            failedLogs = 0;
            List<RegionBatch> batches = scanRegionBatches(regionDirectory, result, gen);
            int planned = 0;
            for (RegionBatch batch : batches) planned += batch.chunks().size();
            total = planned;
            int currentDataVersion = SharedConstants.getCurrentVersion().dataVersion().version();
            Optional<Identifier> generatorId = level.getChunkSource().getGenerator().getTypeNameForDataFixer();
            for (RegionBatch batch : batches) {
                List<ChunkPos> chunks = batch.chunks();
                for (int idx = 0; idx < chunks.size(); idx++) {
                    ChunkPos pos = chunks.get(idx);
                    checkActive(result, gen);
                    if (chunkPresence.isRecorded(inst, dim, pos.x(), pos.z(), gen)) {
                        done++;
                        continue;
                    }
                    SerializableChunkData data = readChunk(pos,
                            () -> loadAndParseChunk(level, pos, currentDataVersion, generatorId));
                    if (data != null && data.chunkPos().equals(pos) && data.chunkStatus().isOrAfter(ChunkStatus.FULL)) {
                        if (level.getSectionsCount() > TerrainEngine.MAX_SECTIONS) {
                            errors++;
                            reportMessage(translator.translate("backfill_chunk_failed", pos.toString(), "too many sections"));
                            done++;
                            continue;
                        }
                        LevelChunkSection[] sections = new LevelChunkSection[level.getSectionsCount()];
                        boolean hasSkyLight = level.dimensionType().hasSkyLight();
                        DataLayer[] lights = new DataLayer[hasSkyLight ? sections.length * 2 : sections.length];
                        for (int i = 0; i < sections.length; i++) sections[i] = new LevelChunkSection(level.palettedContainerFactory());
                        for (SerializableChunkData.SectionData section : data.sectionData()) {
                            int i = section.y() - level.getMinSectionY();
                            if (i >= 0 && i < sections.length) {
                                if (section.chunkSection() != null) sections[i] = section.chunkSection();
                                lights[i] = section.blockLight();
                                if (hasSkyLight) lights[sections.length + i] = section.skyLight();
                            }
                        }
                        ColumnScanner.Snapshot snapshot = new ColumnScanner.Snapshot(pos.x(), pos.z(), level.getMinY(), sections, lights,
                                -1, -1, height, level.getMinY(), System.currentTimeMillis(),
                                level.dimensionType().hasCeiling(), level.dimensionType().logicalHeight());
                        ChunkOutcome outcome = sampleWithBackpressure(snapshot, pos, inst, dim, gen, result);
                        if (outcome == ChunkOutcome.REGION_OVER_BUDGET) {
                            int remaining = chunks.size() - idx;
                            errors += remaining;
                            done += remaining;
                            flushOrFail(result, gen);
                            break;
                        }
                    }
                    done++;
                }
                if (dirtySinceFlush) flushOrFail(result, gen);
            }
            if (dirtySinceFlush) flushOrFail(result, gen);
            reportMessage(errors == 0 ? translator.translate("backfill_complete") : translator.translate("backfill_partial"));
            result.complete(null);
        } catch (CancellationException ex) {
            result.cancel(false);
            if (active == result) reportMessage(translator.translate("backfill_cancelled"));
        } catch (Throwable ex) {
            if (result.isCancelled()) {
                if (active == result) reportMessage(translator.translate("backfill_cancelled"));
            } else {
                Throwable failure = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
                LOG.error("Terrain backfill failed", failure);
                String reason = failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName();
                if (active == result) reportMessage(translator.translate("backfill_failed", reason));
                result.completeExceptionally(failure);
            }
        }
    }

    public SerializableChunkData readChunk(ChunkPos pos, Supplier<SerializableChunkData> read) {
        try {
            return read.get();
        } catch (NbtException | InvalidChunkLight | ReportedException | ChunkReadIoException ex) {
            LOG.warn("Backfill skipped unreadable chunk {}", pos, ex);
            errors++;
            String reason = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            reportMessage(translator.translate("backfill_chunk_failed", pos.toString(), reason));
            return null;
        }
    }

    public static SerializableChunkData parseChunk(LevelHeightAccessor level, PalettedContainerFactory factory, CompoundTag tag) {
        // DataLayer's constructor throws a generic IllegalArgumentException for corrupt light arrays.
        // Check those arrays explicitly so unrelated IllegalArgumentExceptions still propagate.
        for (CompoundTag section : tag.getList("sections").stream().flatMap(ListTag::compoundStream).toList()) {
            for (String name : List.of("BlockLight", "SkyLight")) {
                section.getByteArray(name).ifPresent(bytes -> {
                    if (bytes.length != DataLayer.SIZE) throw new InvalidChunkLight(name + " has " + bytes.length + " bytes");
                });
            }
        }
        return SerializableChunkData.parse(level, factory, tag);
    }

    public static <T> T await(Future<T> future) throws Exception {
        try {
            return future.get();
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Exception failure) throw failure;
            if (cause instanceof Error failure) throw failure;
            throw ex;
        }
    }

    public TerrainEngine.BackfillProgress progress() {
        CompletableFuture<Void> f = active;
        return new TerrainEngine.BackfillProgress(f != null && !f.isDone(), done, total, imported, errors);
    }

    public void cancel() {
        CompletableFuture<Void> f = active;
        if (f != null) f.cancel(false);
    }

    public void shutdown() {
        synchronized (stateLock) {
            closed = true;
            CompletableFuture<Void> f = active;
            if (f != null) f.cancel(false);
            worker.shutdownNow();
        }
    }
}
