package moe.liar.yangworldmap.terrain;

import java.util.AbstractCollection;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Consumer;

/** Sparse 16x16 chunks; strings are canonical only for the lifetime of this region. */
final class RegionColumns {
    private static final int REGION = 512;
    private final MapColumn[][] chunks = new MapColumn[1024][];
    private final Map<String, PaletteEntry> palette = new HashMap<>();
    private int size, allocated;
    private long paletteBytes;
    private static final class PaletteEntry { final String value; int refs; PaletteEntry(String value) { this.value = value; } }
    private static int chunk(int i) { return (i / 512 / 16) * 32 + (i % 512 / 16); }
    private static int slot(int i) { return (i / 512 % 16) * 16 + (i % 16); }
    MapColumn get(int i) { MapColumn[] a = chunks[chunk(i)]; return a == null ? null : a[slot(i)]; }
    boolean containsKey(int i) { return get(i) != null; }
    int size() { return size; }
    boolean isEmpty() { return size == 0; }
    static long stringBytes(String s) { return 112L + 2L * s.length(); }
    /** Retained size of one column object; its strings are shared through the palette and counted there once. */
    static final long COLUMN_BYTES = 96L, PALETTE_ENTRY_BYTES = 64L;
    static long columnBytes(MapColumn c) { return COLUMN_BYTES; }
    long bytes() { return 16384L + allocated * 1100L + size * COLUMN_BYTES + paletteBytes; }
    private String retain(String s) { PaletteEntry e = palette.get(s); if (e == null) { e = new PaletteEntry(s); palette.put(s, e); paletteBytes += stringBytes(s) + PALETTE_ENTRY_BYTES; } e.refs++; return e.value; }
    private void release(String s) { PaletteEntry e = palette.get(s); if (--e.refs == 0) { palette.remove(s); paletteBytes -= stringBytes(s) + PALETTE_ENTRY_BYTES; } }
    void remove(int i) {
        int ci = chunk(i), si = slot(i); MapColumn[] a = chunks[ci]; if (a == null || a[si] == null) return;
        MapColumn c = a[si]; a[si] = null; size--;
        release(c.block()); release(c.biome()); release(c.underwaterBlock()); release(c.stateKey());
        boolean empty = true; for (MapColumn value : a) if (value != null) { empty = false; break; }
        if (empty) { chunks[ci] = null; allocated--; }
    }
    void put(int i, MapColumn c) {
        remove(i); int ci = chunk(i); MapColumn[] a = chunks[ci];
        if (a == null) { chunks[ci] = a = new MapColumn[256]; allocated++; }
        c = new MapColumn(c.x(), c.z(), c.height(), retain(c.block()), retain(c.biome()), c.waterDepth(), c.light(), c.recordedAt(), c.color(), retain(c.underwaterBlock()), c.baseColor(), c.waterColor(), c.mapColor(), retain(c.stateKey()), c.tintColor(), c.caveDepth());
        a[slot(i)] = c; size++;
    }
    /** Visits columns inside the inclusive local rectangle, touching only the chunks it intersects. */
    void collect(int lx0, int lz0, int lx1, int lz1, Consumer<MapColumn> sink) {
        for (int cz = lz0 >> 4; cz <= lz1 >> 4; cz++) for (int cx = lx0 >> 4; cx <= lx1 >> 4; cx++) {
            MapColumn[] a = chunks[cz * 32 + cx]; if (a == null) continue;
            int x0 = Math.max(lx0, cx << 4) & 15, x1 = Math.min(lx1, (cx << 4) + 15) & 15;
            int z0 = Math.max(lz0, cz << 4) & 15, z1 = Math.min(lz1, (cz << 4) + 15) & 15;
            for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) { MapColumn c = a[z * 16 + x]; if (c != null) sink.accept(c); }
        }
    }
    Collection<MapColumn> values() {
        return new AbstractCollection<>() {
            public int size() { return RegionColumns.this.size; }
            public Iterator<MapColumn> iterator() { return new Iterator<>() {
                int index; MapColumn next;
                private void advance() { while (next == null && index < REGION * REGION) next = get(index++); }
                public boolean hasNext() { advance(); return next != null; }
                public MapColumn next() { advance(); if (next == null) throw new NoSuchElementException(); MapColumn value = next; next = null; return value; }
            }; }
        };
    }
}
