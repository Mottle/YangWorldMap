package moe.liar.yangworldmap.terrain;

import java.util.LinkedHashMap;

/** Queue operations are guarded by the queue's monitor; callers must not hold it during I/O. */
final class TileWriteQueue<K, V> {
    record Entry<K, V>(K key, int lod, long revision, long bytes, V value) { }

    private final LinkedHashMap<K, Entry<K, V>> pending = new LinkedHashMap<>();
    private Entry<K, V> active;
    private long bytes;
    private long generation;
    private long activeGeneration;
    private boolean activeSuperseded;

    boolean offer(Entry<K, V> item, long byteLimit, int countLimit) {
        Entry<K, V> previous = pending.get(item.key());
        if ((previous != null && previous.revision() > item.revision())
                || (active != null && active.key().equals(item.key()) && active.revision() > item.revision())) return false;
        if (active != null && active.key().equals(item.key())) activeSuperseded = true;
        if (previous != null) remove(previous);
        if (item.bytes() > byteLimit || countLimit <= 0) return false;
        pending.put(item.key(), item);
        bytes += item.bytes();
        trim(byteLimit, countLimit);
        return pending.get(item.key()) == item;
    }

    void trim(long byteLimit, int countLimit) {
        while (bytes > byteLimit || pending.size() > countLimit) {
            Entry<K, V> victim = null;
            for (Entry<K, V> entry : pending.values()) {
                if (victim == null || entry.lod() < victim.lod()) victim = entry;
            }
            if (victim == null) break;
            remove(victim);
        }
    }

    private void remove(Entry<K, V> entry) {
        pending.remove(entry.key());
        bytes -= entry.bytes();
    }

    Entry<K, V> poll() {
        Entry<K, V> best = null;
        for (Entry<K, V> entry : pending.values()) {
            // Later entries win ties, keeping the most recently requested tiles responsive.
            if (best == null || entry.lod() >= best.lod()) best = entry;
        }
        if (best != null) {
            remove(best);
            active = best;
            activeGeneration = generation;
            activeSuperseded = false;
        }
        return best;
    }

    boolean current(Entry<K, V> entry) {
        return active == entry && activeGeneration == generation && !activeSuperseded;
    }

    void done(Entry<K, V> entry) { if (active == entry) active = null; }
    boolean isEmpty() { return pending.isEmpty(); }
    int size() { return pending.size(); }
    long bytes() { return bytes; }
    void clear() { pending.clear(); bytes = 0; generation++; }
}
