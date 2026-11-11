package moe.liar.yangworldmap.client;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

/** Exercises backfill classification after Minecraft has initialized its registries. */
public final class TerrainRecoverySmoke {
    private TerrainRecoverySmoke() {}

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Method method(String name, Class<?>... types) throws ReflectiveOperationException {
        Method method = TerrainEngine.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method;
    }

    public static void run() throws Exception {
        Path root = Files.createTempDirectory("ywm-terrain-recovery-smoke-");
        TerrainEngine engine = new TerrainEngine(root);
        try {
            Method read = method("readBackfillChunk", ChunkPos.class, Supplier.class);
            ChunkPos pos = new ChunkPos(0, 0);
            Supplier<Object> corrupt = () -> { throw new SerializableChunkData.ChunkReadException("invalid palette"); };
            check(read.invoke(engine, pos, corrupt) == null && engine.backfillProgress().errors() == 1,
                    "Minecraft palette decoding failure is partial");

            CompoundTag tag = new CompoundTag();
            ListTag sections = new ListTag();
            CompoundTag section = new CompoundTag();
            section.putByteArray("BlockLight", new byte[1]);
            sections.add(section);
            tag.put("sections", sections);
            Method parse = method("parseBackfillChunk", LevelHeightAccessor.class, PalettedContainerFactory.class, CompoundTag.class);
            Supplier<Object> badLight = () -> {
                try { return parse.invoke(null, null, null, tag); }
                catch (InvocationTargetException ex) { throw (RuntimeException) ex.getCause(); }
                catch (ReflectiveOperationException ex) { throw new AssertionError(ex); }
            };
            check(read.invoke(engine, pos, badLight) == null && engine.backfillProgress().errors() == 2,
                    "Invalid Minecraft light array is partial");

            for (RuntimeException failure : List.of(new CancellationException(), new IllegalArgumentException("program error"), new IllegalStateException("program error"))) {
                Supplier<Object> broken = () -> { throw failure; };
                try { read.invoke(engine, pos, broken); throw new AssertionError("Unexpected exception must propagate"); }
                catch (InvocationTargetException ex) { check(ex.getCause() == failure, "Cancellation and unexpected exceptions propagate unchanged"); }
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
