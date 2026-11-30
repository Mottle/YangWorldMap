package moe.liar.yangworldmap.client;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;
import moe.liar.yangworldmap.terrain.AnvilBackfill;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

/** Exercises backfill classification after Minecraft has initialized its registries. */
public final class TerrainRecoverySmoke {
    private TerrainRecoverySmoke() {}

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void run() throws Exception {
        Path root = Files.createTempDirectory("ywm-terrain-recovery-smoke-");
        TerrainEngine engine = new TerrainEngine(root);
        try {
            AnvilBackfill backfill = engine.backfill();
            ChunkPos pos = new ChunkPos(0, 0);
            Supplier<SerializableChunkData> corrupt = () -> { throw new SerializableChunkData.ChunkReadException("invalid palette"); };
            check(backfill.readChunk(pos, corrupt) == null && engine.backfillProgress().errors() == 1,
                    "Minecraft palette decoding failure is partial");

            CompoundTag tag = new CompoundTag();
            ListTag sections = new ListTag();
            CompoundTag section = new CompoundTag();
            section.putByteArray("BlockLight", new byte[1]);
            sections.add(section);
            tag.put("sections", sections);
            Supplier<SerializableChunkData> badLight = () -> AnvilBackfill.parseChunk(null, null, tag);
            check(backfill.readChunk(pos, badLight) == null && engine.backfillProgress().errors() == 2,
                    "Invalid Minecraft light array is partial");

            for (RuntimeException failure : List.of(new CancellationException(), new IllegalArgumentException("program error"), new IllegalStateException("program error"))) {
                Supplier<SerializableChunkData> broken = () -> { throw failure; };
                try { backfill.readChunk(pos, broken); throw new AssertionError("Unexpected exception must propagate"); }
                catch (RuntimeException ex) { check(ex == failure, "Cancellation and unexpected exceptions propagate unchanged"); }
            }
            check(engine.backfillProgress().errors() == 2, "Unexpected exceptions do not count as corrupt chunks");
        } finally {
            engine.close();
            try (var files = Files.walk(root)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
