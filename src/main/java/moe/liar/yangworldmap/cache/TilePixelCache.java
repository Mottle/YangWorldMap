package moe.liar.yangworldmap.cache;

import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.ToLongFunction;

/** Retains immutable pixel bases, lighting and associated metadata as one evictable unit. */
public final class TilePixelCache<K, M> implements AutoCloseable {
    public record Entry<M>(int[] pixels, byte[] lightMap, M meta, long bytes) {}

    private final LinkedHashMap<K, Entry<M>> entries = new LinkedHashMap<>(32, .75f, true);
    private final ToLongFunction<M> metadataBytes;
    private long bytes;
    private boolean closed;

    public TilePixelCache() { this(meta -> 0); }
    public TilePixelCache(ToLongFunction<M> metadataBytes) { this.metadataBytes = metadataBytes; }

    public Entry<M> get(K key) {
        synchronized (CpuBudget.class) {
            var entry = entries.get(key);
            if (entry != null) CpuBudget.touch(this);
            return entry;
        }
    }

    public boolean put(K key, int[] pixels, byte[] lightMap, M meta) {
        Objects.requireNonNull(key);
        if (lightMap != null && lightMap.length != pixels.length) throw new IllegalArgumentException("light map size");
        // Charge array payloads plus an allowance for the key, metadata and LRU node, including empty tiles.
        long weight = 128L + (long) pixels.length * Integer.BYTES + (lightMap == null ? 0 : lightMap.length)
                + metadataBytes.applyAsLong(meta);
        synchronized (CpuBudget.class) {
            if (closed) return false;
            var previous = entries.remove(key);
            if (previous != null) release(previous);
            while (!CpuBudget.reserve(this, bytes + weight, this::evictOne)) {
                if (entries.isEmpty()) return false;
                evictOne();
            }
            entries.put(key, new Entry<>(pixels, lightMap, meta, weight));
            bytes += weight;
            return true;
        }
    }

    // Budget callbacks run under the same monitor as insertions. Shrinking a reservation cannot evict another owner.
    private void release(Entry<M> entry) {
        bytes -= entry.bytes();
        CpuBudget.reserve(this, bytes, this::evictOne);
    }

    private void evictOne() { release(entries.pollFirstEntry().getValue()); }

    public int size() { synchronized (CpuBudget.class) { return entries.size(); } }

    public void trimTo(int count) {
        synchronized (CpuBudget.class) {
            while (entries.size() > Math.max(0, count)) evictOne();
        }
    }

    public void clear() {
        synchronized (CpuBudget.class) {
            entries.clear();
            bytes = 0;
            CpuBudget.release(this);
        }
    }

    @Override public void close() {
        synchronized (CpuBudget.class) {
            closed = true;
            clear();
        }
    }
}
