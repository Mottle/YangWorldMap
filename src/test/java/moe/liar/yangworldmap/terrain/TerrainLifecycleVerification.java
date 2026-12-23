package moe.liar.yangworldmap.terrain;

import java.nio.file.Files;
import moe.liar.yangworldmap.core.AtomicFiles;

public final class TerrainLifecycleVerification {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("terrain-transition-");
        String dimension = "minecraft:overworld";
        var key = new TerrainEngine.Key("first", dimension, -1, 16, 0, 0);
        try {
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
}
