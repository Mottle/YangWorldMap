package moe.liar.yangworldmap.terrain;

import com.mojang.logging.LogUtils;
import net.minecraft.SharedConstants;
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
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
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

    @FunctionalInterface
    interface Translator {
        String translate(String key, Object... args);
    }

    @FunctionalInterface
    interface Sampler {
        TerrainEngine.SampleResult sample(ColumnScanner.Snapshot snapshot, String inst, String dim,
                                          long gen, CompletableFuture<Void> job) throws Exception;
    }

    private static final class InvalidChunkLight extends RuntimeException {
        InvalidChunkLight(String message) { super(message); }
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "yangworldmap-backfill");
        t.setDaemon(true);
        return t;
    });
    private final LongSupplier generation;
    private final BooleanSupplier activeRecording;
    private final IntSupplier layerHeight;
    private final Sampler sampler;
    private final Runnable scheduleSave;
    private final Consumer<String> messageSink;
    private final Translator translator;
    private final Object stateLock = new Object();
    private volatile boolean closed;
    private volatile CompletableFuture<Void> active;
    private volatile int total, done, imported, errors;

    AnvilBackfill(LongSupplier generation, BooleanSupplier activeRecording, IntSupplier layerHeight,
                  Sampler sampler, Runnable scheduleSave, Consumer<String> messageSink, Translator translator) {
        this.generation = generation;
        this.activeRecording = activeRecording;
        this.layerHeight = layerHeight;
        this.sampler = sampler;
        this.scheduleSave = scheduleSave;
        this.messageSink = messageSink;
        this.translator = translator;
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

    private void run(CompletableFuture<Void> result, ServerLevel level, Path regionDirectory,
                     String inst, String dim, long gen, int height) {
        try {
            if (result.isCancelled() || active != result || closed || gen != generation.getAsLong() || !activeRecording.getAsBoolean()) {
                throw new CancellationException();
            }
            done = total = imported = errors = 0;
            List<ChunkPos> positions = new ArrayList<>();
            if (Files.isDirectory(regionDirectory)) try (DirectoryStream<Path> files = Files.newDirectoryStream(regionDirectory, "r.*.*.mca")) {
                for (Path file : files) {
                    if (result.isCancelled() || gen != generation.getAsLong()) throw new CancellationException();
                    String[] parts = file.getFileName().toString().split("\\.");
                    if (parts.length != 4) continue;
                    try (DataInputStream input = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
                        int rx = Integer.parseInt(parts[1]), rz = Integer.parseInt(parts[2]);
                        for (int i = 0; i < 1024; i++) if (input.readInt() != 0) {
                            if (positions.size() >= 100_000) throw new IOException(translator.translate("backfill_limit"));
                            positions.add(new ChunkPos(Math.addExact(Math.multiplyExact(rx, 32), i & 31), Math.addExact(Math.multiplyExact(rz, 32), i >> 5)));
                        }
                    } catch (IOException | IllegalArgumentException | ArithmeticException ex) {
                        errors++;
                        messageSink.accept(translator.translate("backfill_region_failed", ex.getMessage()));
                        if (positions.size() >= 100_000) break;
                    }
                }
            }
            total = positions.size();
            for (ChunkPos pos : positions) {
                if (result.isCancelled() || gen != generation.getAsLong() || !activeRecording.getAsBoolean()) throw new CancellationException();
                try {
                    var tag = await(level.getChunkSource().chunkMap.read(pos));
                    if (tag.isPresent()) {
                        SerializableChunkData data = readChunk(pos, () -> {
                            var server = level.getServer();
                            if (server == null || server.isStopped()) throw new CancellationException();
                            CompoundTag upgraded;
                            try {
                                upgraded = await(server.submit(() -> level.getChunkSource().chunkMap.upgradeChunkTag(
                                        tag.get().copy(), -1, ChunkMap.getChunkDataFixContextTag(level.dimension(), Optional.empty()),
                                        SharedConstants.getCurrentVersion().dataVersion().version())));
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                                throw new CancellationException();
                            } catch (CancellationException | ReportedException ex) {
                                throw ex;
                            } catch (Exception ex) {
                                throw new CompletionException(ex);
                            }
                            return parseChunk(level, level.palettedContainerFactory(), upgraded);
                        });
                        if (data != null && data.chunkPos().equals(pos) && data.chunkStatus().isOrAfter(ChunkStatus.FULL)) {
                            if (level.getSectionsCount() > TerrainEngine.MAX_SECTIONS) {
                                errors++;
                                messageSink.accept(translator.translate("backfill_chunk_failed", pos.toString(), "too many sections"));
                                done++;
                                continue;
                            }
                            LevelChunkSection[] sections = new LevelChunkSection[level.getSectionsCount()];
                            DataLayer[] lights = new DataLayer[sections.length];
                            for (int i = 0; i < sections.length; i++) sections[i] = new LevelChunkSection(level.palettedContainerFactory());
                            for (SerializableChunkData.SectionData section : data.sectionData()) {
                                int i = section.y() - level.getMinSectionY();
                                if (i >= 0 && i < sections.length) {
                                    if (section.chunkSection() != null) sections[i] = section.chunkSection();
                                    lights[i] = section.blockLight();
                                }
                            }
                            ColumnScanner.Snapshot snapshot = new ColumnScanner.Snapshot(pos.x(), pos.z(), level.getMinY(), sections, lights,
                                    -1, -1, height, level.getMinY(), System.currentTimeMillis(),
                                    level.dimensionType().hasCeiling(), level.dimensionType().logicalHeight());
                            TerrainEngine.SampleResult sampled = sampler.sample(snapshot, inst, dim, gen, result);
                            if (sampled.changed()) imported++;
                            if (!sampled.complete()) errors++;
                        }
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException();
                } catch (IOException ex) {
                    errors++;
                    messageSink.accept(translator.translate("backfill_chunk_failed", pos.toString(), ex.getMessage()));
                }
                done++;
                if (done % 64 == 0) scheduleSave.run();
            }
            if (result.isCancelled() || gen != generation.getAsLong() || !activeRecording.getAsBoolean()) throw new CancellationException();
            scheduleSave.run();
            messageSink.accept(errors == 0 ? translator.translate("backfill_complete") : translator.translate("backfill_partial"));
            result.complete(null);
        } catch (CancellationException ex) {
            result.cancel(false);
            if (active == result) messageSink.accept(translator.translate("backfill_cancelled"));
        } catch (Throwable ex) {
            if (result.isCancelled()) {
                if (active == result) messageSink.accept(translator.translate("backfill_cancelled"));
            } else {
                Throwable failure = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
                LOG.error("Terrain backfill failed", failure);
                if (active == result) messageSink.accept(translator.translate("backfill_failed", failure.getMessage()));
                result.completeExceptionally(failure);
            }
        }
    }

    public SerializableChunkData readChunk(ChunkPos pos, Supplier<SerializableChunkData> read) {
        try {
            return read.get();
        } catch (SerializableChunkData.ChunkReadException | InvalidChunkLight | ReportedException ex) {
            LOG.warn("Backfill skipped unreadable chunk {}", pos, ex);
            errors++;
            messageSink.accept(translator.translate("backfill_chunk_failed", pos.toString(), ex.getMessage()));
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
