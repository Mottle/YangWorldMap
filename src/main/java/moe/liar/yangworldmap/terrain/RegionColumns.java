package moe.liar.yangworldmap.terrain;

import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Consumer;

/** Sparse 16x16 chunks; strings are canonical only for the lifetime of this region. */
final class RegionColumns {
    private static final int REGION = 512;
    private final MapColumn[][] chunks = new MapColumn[1024][];
    private final Map<String, PaletteEntry> palette = new HashMap<>();
    private int size, allocated;
    private long paletteBytes, spanBytes;
    private int minHeight = Integer.MAX_VALUE, maxHeight = Integer.MIN_VALUE;
    private long lastRecordedAt;
    private boolean summaryDirty;
    private static final class PaletteEntry { final String value; int refs; PaletteEntry(String value) { this.value = value; } }
    private static int chunk(int i) { return (i / 512 / 16) * 32 + (i % 512 / 16); }
    private static int slot(int i) { return (i / 512 % 16) * 16 + (i % 16); }
    MapColumn get(int i) { MapColumn[] a = chunks[chunk(i)]; return a == null ? null : a[slot(i)]; }
    boolean containsKey(int i) { return get(i) != null; }
    int size() { return size; }
    boolean isEmpty() { return size == 0; }
    static long stringBytes(String s) { return 112L + 2L * s.length(); }
    /** Retained size of one column object; its strings are shared through the palette and counted there once. */
    static final long COLUMN_BYTES = 96L, PALETTE_ENTRY_BYTES = 64L, SPAN_BYTES = 56L, SPAN_LIST_OVERHEAD = 40L;
    static long columnBytes(MapColumn c) { return COLUMN_BYTES + spansBytes(c.spans()); }
    static long spansBytes(List<MapColumn.Span> spans) { return spans.isEmpty() ? 0L : SPAN_LIST_OVERHEAD + spans.size() * SPAN_BYTES; }
    long bytes() { return 16384L + allocated * 1100L + size * COLUMN_BYTES + paletteBytes + spanBytes; }
    private String retain(String s) { PaletteEntry e = palette.get(s); if (e == null) { e = new PaletteEntry(s); palette.put(s, e); paletteBytes += stringBytes(s) + PALETTE_ENTRY_BYTES; } e.refs++; return e.value; }
    private void release(String s) { PaletteEntry e = palette.get(s); if (--e.refs == 0) { palette.remove(s); paletteBytes -= stringBytes(s) + PALETTE_ENTRY_BYTES; } }
    private String replaceString(String prev, String next) { if (prev.equals(next)) return prev; release(prev); return retain(next); }
    private List<MapColumn.Span> retainSpans(List<MapColumn.Span> spans) {
        if (spans.isEmpty()) return List.of();
        List<MapColumn.Span> result = new ArrayList<>(spans.size());
        for (MapColumn.Span s : spans) {
            result.add(new MapColumn.Span(s.topY(), s.bottomY(), retain(s.block()), retain(s.stateKey()),
                    s.baseColor(), s.mapColor(), s.tintColor(), s.waterDepth(), s.waterColor(), s.grounded(), s.color()));
        }
        return List.copyOf(result);
    }
    private void releaseSpans(List<MapColumn.Span> spans) {
        for (MapColumn.Span s : spans) {
            release(s.block());
            release(s.stateKey());
        }
    }
    void remove(int i) {
        int ci = chunk(i), si = slot(i); MapColumn[] a = chunks[ci]; if (a == null || a[si] == null) return;
        MapColumn c = a[si]; a[si] = null; size--;
        release(c.block()); release(c.biome()); release(c.underwaterBlock()); release(c.stateKey());
        releaseSpans(c.spans());
        spanBytes -= spansBytes(c.spans());
        if (size == 0) { minHeight = Integer.MAX_VALUE; maxHeight = Integer.MIN_VALUE; lastRecordedAt = 0; summaryDirty = false; }
        else if (!summaryDirty && (c.lowestY() == minHeight || c.height() == maxHeight || c.recordedAt() == lastRecordedAt)) summaryDirty = true;
        boolean empty = true; for (MapColumn value : a) if (value != null) { empty = false; break; }
        if (empty) { chunks[ci] = null; allocated--; }
    }
    void put(int i, MapColumn c) {
        int ci = chunk(i), si = slot(i); MapColumn[] a = chunks[ci];
        if (a == null) { chunks[ci] = a = new MapColumn[256]; allocated++; }
        MapColumn prev = a[si];
        if (prev == null) {
            List<MapColumn.Span> newSpans = retainSpans(c.spans());
            spanBytes += spansBytes(newSpans);
            c = new MapColumn(c.x(), c.z(), c.height(), retain(c.block()), retain(c.biome()), c.waterDepth(), c.light(), c.recordedAt(), c.color(), retain(c.underwaterBlock()), c.baseColor(), c.waterColor(), c.mapColor(), retain(c.stateKey()), c.tintColor(), c.caveDepth(), newSpans);
            a[si] = c; size++;
            if (!summaryDirty) {
                if (c.lowestY() < minHeight) minHeight = c.lowestY();
                if (c.height() > maxHeight) maxHeight = c.height();
                if (c.recordedAt() > lastRecordedAt) lastRecordedAt = c.recordedAt();
            }
            return;
        }
        // Retain new spans before releasing previous spans to avoid transient palette churn on identical updates.
        List<MapColumn.Span> newSpans = retainSpans(c.spans());
        releaseSpans(prev.spans());
        spanBytes += spansBytes(newSpans) - spansBytes(prev.spans());
        c = new MapColumn(c.x(), c.z(), c.height(), replaceString(prev.block(), c.block()), replaceString(prev.biome(), c.biome()), c.waterDepth(), c.light(), c.recordedAt(), c.color(), replaceString(prev.underwaterBlock(), c.underwaterBlock()), c.baseColor(), c.waterColor(), c.mapColor(), replaceString(prev.stateKey(), c.stateKey()), c.tintColor(), c.caveDepth(), newSpans);
        a[si] = c;
        if (!summaryDirty) {
            if ((prev.lowestY() == minHeight && c.lowestY() > minHeight) || (prev.height() == maxHeight && c.height() < maxHeight) || (prev.recordedAt() == lastRecordedAt && c.recordedAt() < lastRecordedAt)) summaryDirty = true;
            else {
                if (c.lowestY() < minHeight) minHeight = c.lowestY();
                if (c.height() > maxHeight) maxHeight = c.height();
                if (c.recordedAt() > lastRecordedAt) lastRecordedAt = c.recordedAt();
            }
        }
    }
    TerrainFiles.Summary summary(long revision) {
        if (summaryDirty) {
            int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE; long last = 0;
            for (MapColumn[] a : chunks) {
                if (a == null) continue;
                for (MapColumn c : a) {
                    if (c == null) continue;
                    if (c.lowestY() < min) min = c.lowestY();
                    if (c.height() > max) max = c.height();
                    if (c.recordedAt() > last) last = c.recordedAt();
                }
            }
            minHeight = min; maxHeight = max; lastRecordedAt = last; summaryDirty = false;
        }
        return new TerrainFiles.Summary(minHeight, maxHeight, lastRecordedAt, revision, size);
    }
    /** Returns a shallow snapshot of one 16x16 chunk array (immutable columns), or null if empty. */
    MapColumn[] copyChunk(int ci) {
        MapColumn[] a = chunks[ci];
        return a == null ? null : a.clone();
    }
    /** Returns a shallow snapshot of all populated 16x16 chunk arrays (immutable columns). */
    MapColumn[][] copyChunkArrays() {
        MapColumn[][] copy = new MapColumn[chunks.length][];
        for (int ci = 0; ci < chunks.length; ci++) {
            MapColumn[] a = chunks[ci];
            if (a != null) copy[ci] = a.clone();
        }
        return copy;
    }
    /** Visits non-null columns in chunks {@code [chunkStart, chunkEnd)}. */
    void forEachChunk(int chunkStart, int chunkEnd, Consumer<MapColumn> sink) {
        int end = Math.min(chunks.length, chunkEnd);
        for (int ci = Math.max(0, chunkStart); ci < end; ci++) {
            MapColumn[] a = chunks[ci];
            if (a == null) continue;
            for (MapColumn c : a) if (c != null) sink.accept(c);
        }
    }
    /** Marks every populated 16x16 chunk revision slot without scanning columns. */
    void markNonEmptyChunks(long[] chunkRevisions, long value) {
        for (int ci = 0; ci < chunks.length; ci++) if (chunks[ci] != null) chunkRevisions[ci] = value;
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
                int ci, si; MapColumn next;
                private void advance() {
                    while (next == null && ci < chunks.length) {
                        MapColumn[] a = chunks[ci];
                        if (a == null) { ci++; si = 0; continue; }
                        while (si < a.length && a[si] == null) si++;
                        if (si < a.length) next = a[si++];
                        else { ci++; si = 0; }
                    }
                }
                public boolean hasNext() { advance(); return next != null; }
                public MapColumn next() { advance(); if (next == null) throw new NoSuchElementException(); MapColumn value = next; next = null; return value; }
            }; }
        };
    }
}
