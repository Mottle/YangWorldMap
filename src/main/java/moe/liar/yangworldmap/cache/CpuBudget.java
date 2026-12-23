package moe.liar.yangworldmap.cache;

import java.util.IdentityHashMap;
import java.util.Map;

/** Shared retained CPU cache budget. Starts at zero until the terrain owner joins accounting. */
public final class CpuBudget {
    private static final class Entry {
        long bytes, touched;
        Runnable evict;
    }
    private static final Map<Object, Entry> ENTRIES = new IdentityHashMap<>();
    private static long limit, requestedLimit, used, clock;
    private CpuBudget() {}

    /** Configure the total shared limit; eviction callbacks must release their own reservations. */
    public static synchronized void setLimit(long bytes) {
        if (bytes < 0) throw new IllegalArgumentException();
        requestedLimit = bytes;
        while (used > bytes && evictOne(null)) { }
        limit = Math.max(bytes, used);
    }
    public static synchronized long usedBytes() { return used; }
    public static synchronized long reservedBytes(Object owner) { Entry entry=ENTRIES.get(owner); return entry==null ? 0 : entry.bytes; }
    public static synchronized long limitBytes() { return limit; }
    public record Usage(long usedBytes, long effectiveLimitBytes, long requestedLimitBytes, boolean shrinkPending) { }
    public static synchronized Usage usage() { return new Usage(used, limit, requestedLimit, limit > requestedLimit); }
    private static void settle() { if (limit > requestedLimit) limit = Math.max(requestedLimit, used); }
    /** Replace a reservation. A null callback makes the reservation non-evictable. */
    public static synchronized boolean reserve(Object owner, long bytes, Runnable evict) {
        if (owner == null || bytes < 0) throw new IllegalArgumentException();
        Entry entry = ENTRIES.get(owner);
        long old = entry == null ? 0 : entry.bytes;
        while (bytes > old && bytes > requestedLimit - (used - old)) if (!evictOne(owner)) return false;
        if (bytes == 0) { release(owner); return true; }
        if (entry == null) { entry = new Entry(); ENTRIES.put(owner, entry); }
        used += bytes - old;
        entry.bytes = bytes; entry.evict = evict; entry.touched = ++clock;
        settle();
        return true;
    }
    public static synchronized void touch(Object owner) {
        Entry entry = ENTRIES.get(owner); if (entry != null) entry.touched = ++clock;
    }
    public static synchronized void release(Object owner) {
        Entry entry = ENTRIES.remove(owner); if (entry != null) { used -= entry.bytes; settle(); }
    }
    /** Atomically replace both reservations with the target total; failure retains the source. */
    public static synchronized boolean transfer(Object source, Object target, long totalTargetBytes, Runnable evict) {
        if (source == null || target == null || source == target || totalTargetBytes < 0) throw new IllegalArgumentException();
        Entry from = ENTRIES.get(source), to = ENTRIES.get(target);
        long old = (from == null ? 0 : from.bytes) + (to == null ? 0 : to.bytes);
        while (totalTargetBytes > old && totalTargetBytes > requestedLimit - (used - old))
            if (!evictOne(source, target)) return false;
        if (from != null) { ENTRIES.remove(source); used -= from.bytes; }
        if (to != null) { ENTRIES.remove(target); used -= to.bytes; }
        if (totalTargetBytes != 0) {
            Entry entry = new Entry(); entry.bytes = totalTargetBytes; entry.evict = evict; entry.touched = ++clock;
            ENTRIES.put(target, entry); used += totalTargetBytes;
        }
        settle(); return true;
    }
    private static boolean evictOne(Object excluded) {
        return evictOne(excluded, null);
    }
    private static boolean evictOne(Object excluded, Object alsoExcluded) {
        Object victim = null; Entry best = null;
        for (var pair : ENTRIES.entrySet()) {
            Entry e = pair.getValue();
            if (pair.getKey() != excluded && pair.getKey() != alsoExcluded && e.evict != null && (best == null || e.touched < best.touched)) {
                victim = pair.getKey(); best = e;
            }
        }
        if (best == null) return false;
        long before = used;
        best.evict.run();
        return used < before || !ENTRIES.containsKey(victim);
    }
}
