package moe.liar.yangworldmap.terrain;

import java.util.Map;
import java.util.Set;

/** Test fixtures for scheduling scenarios that cannot be produced without a client level. */
public final class SchedulerTestAccess {
    private SchedulerTestAccess() { }
    public static Set<Long> dirty(TerrainEngine engine) { return engine.scheduler.dirtyChunks; }
    public static Set<Long> faults(TerrainEngine engine) { return engine.scheduler.chunkFaults; }
    public static Map<Long, Long> deferred(TerrainEngine engine) { return engine.scheduler.deferredChunks; }
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static Map<Long, Object> retained(TerrainEngine engine) { return (Map) engine.scheduler.unloadedChunks; }
}
