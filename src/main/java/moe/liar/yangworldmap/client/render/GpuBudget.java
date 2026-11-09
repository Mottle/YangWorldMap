package moe.liar.yangworldmap.client.render;

import java.util.IdentityHashMap;
import java.util.Map;

/** Render-thread texture accounting shared by all map caches. */
public final class GpuBudget {
    public static final long LIMIT = 128L * 1024 * 1024;
    private static final class Entry {
        long bytes, touched;
        int priority, pins;
        Runnable evict;
    }
    private static final Map<Object, Entry> ACCOUNTS = new IdentityHashMap<>();
    private static long used, limit = LIMIT, clock;
    private GpuBudget() {}

    /** Register an eviction callback. Higher priorities are retained before lower ones. */
    public static synchronized void register(Object owner, int priority, Runnable evict) {
        if (owner == null || evict == null) throw new IllegalArgumentException();
        Entry e = ACCOUNTS.computeIfAbsent(owner, ignored -> new Entry());
        e.priority = priority; e.evict = evict; e.touched = ++clock;
    }
    public static synchronized void registerOwner(Object owner, int priority, Runnable evict) { register(owner, priority, evict); }
    public static synchronized void touch(Object owner) { Entry e = ACCOUNTS.get(owner); if (e != null) e.touched = ++clock; }
    public static synchronized void pin(Object owner) { Entry e = ACCOUNTS.get(owner); if (e != null) { e.pins++; e.touched = ++clock; } }
    public static synchronized void unpin(Object owner) { Entry e = ACCOUNTS.get(owner); if (e != null && e.pins > 0) e.pins--; }

    /** Atomically replaces an owner's reservation, evicting unpinned LRU entries as needed. */
    public static synchronized boolean reserve(Object owner, long bytes) {
        if (owner == null || bytes < 0) throw new IllegalArgumentException();
        Entry e = ACCOUNTS.computeIfAbsent(owner, ignored -> new Entry());
        long old = e.bytes;
        while (bytes > limit - (used - old)) {
            if (!evictOne(owner)) { if (old == 0 && e.evict == null) ACCOUNTS.remove(owner); return false; }
        }
        used += bytes - old; e.bytes = bytes; e.touched = ++clock;
        if (bytes == 0 && e.evict == null) ACCOUNTS.remove(owner);
        return true;
    }
    private static boolean evictOne(Object excluded) {
        Object victim = null; Entry best = null;
        for (var pair : ACCOUNTS.entrySet()) {
            Entry e = pair.getValue();
            if (pair.getKey() == excluded || e.bytes == 0 || e.pins != 0 || e.evict == null) continue;
            if (best == null || e.priority < best.priority || e.priority == best.priority && e.touched < best.touched) { victim = pair.getKey(); best = e; }
        }
        if (best == null) return false;
        long before = used; best.evict.run();
        // A callback must release its own reservation; avoid looping forever on a broken owner.
        return used < before || !ACCOUNTS.containsKey(victim);
    }
    public static boolean registerExternal(Object owner, long bytes) { return reserve(owner, bytes); }
    public static synchronized void release(Object owner) { Entry e = ACCOUNTS.remove(owner); if (e != null) used -= e.bytes; }
    public static synchronized long usedBytes() { return used; }
    public static synchronized long limitBytes() { return limit; }
    public static synchronized void setLimit(long bytes) {
        limit = Math.max(0, bytes);
        while (used > limit && evictOne(null)) { }
    }
}
