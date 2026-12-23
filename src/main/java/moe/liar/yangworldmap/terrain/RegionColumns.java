package moe.liar.yangworldmap.terrain;

import java.util.AbstractCollection;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Sparse 16x16 chunks stored as Structure-of-Arrays primitives with per-chunk material
 * deduplication and region-scoped string interning.
 */
final class RegionColumns {
    static final long REGION_OVERHEAD_BYTES = 16384L;
    static final long CHUNK_OVERHEAD_BYTES = 2048L;
    /** Retained incremental estimate per populated column (primitive SoA slot + amortized material share). */
    static final long COLUMN_BYTES = 16L;
    static final long MATERIAL_BYTES = 64L;
    static final long PALETTE_ENTRY_BYTES = 64L;
    static final long SPAN_BYTES = 56L;
    static final long SPAN_LIST_OVERHEAD = 40L;

    private final ChunkStorage[] chunks = new ChunkStorage[1024];
    private final Map<String, PaletteEntry> palette = new HashMap<>();
    private int size, allocated;
    private long paletteBytes, spanBytes, materialBytes, extraArrayBytes;
    private int minHeight = Integer.MAX_VALUE, maxHeight = Integer.MIN_VALUE;
    private long lastRecordedAt;
    private boolean summaryDirty;

    private static final class PaletteEntry {
        final String value;
        int refs;
        PaletteEntry(String value) { this.value = value; }
    }

    private record MaterialKey(String block, String biome, String underwater, String stateKey,
                               int baseColor, int waterColor, int mapColor, int tintColor, int color) { }

    private static final class Material {
        final MaterialKey key;
        int refs;
        Material(MaterialKey key) { this.key = key; }

        MapColumn toColumn(int x, int z, int h, int depth, int lightVal, long time, int caveDepthVal, List<MapColumn.Span> colSpans) {
            return new MapColumn(x, z, h, key.block, key.biome, depth, lightVal, time, key.color,
                    key.underwater, key.baseColor, key.waterColor, key.mapColor, key.stateKey, key.tintColor, caveDepthVal, colSpans);
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static boolean isPresent(long[] present, int si) {
        return (present[si >>> 6] & (1L << (si & 63))) != 0;
    }

    private static void forEachPresent(long[] present, IntConsumer sink) {
        for (int wi = 0; wi < 4; wi++) {
            long word = present[wi];
            while (word != 0) {
                int bit = Long.numberOfTrailingZeros(word);
                word &= word - 1;
                sink.accept((wi << 6) | bit);
            }
        }
    }

    private static MapColumn buildColumn(int baseX, int baseZ, int si, Material m,
                                         short[] height, short[] light, byte[] waterDepth,
                                         short[] caveDepth, long chunkRecordedAt, long[] recordedAtOverrides,
                                         Map<Integer, List<MapColumn.Span>> spans) {
        long time = recordedAtOverrides != null ? recordedAtOverrides[si] : chunkRecordedAt;
        int cd = caveDepth != null ? caveDepth[si] : 0;
        List<MapColumn.Span> s = spans == null ? List.of() : spans.getOrDefault(si, List.of());
        return m.toColumn(baseX + (si & 15), baseZ + (si >>> 4), height[si], waterDepth[si], light[si], time, cd, s);
    }

    private static final class ChunkStorage {
        final int baseX, baseZ;
        final long[] present;
        final short[] height, matIdx, light;
        final byte[] waterDepth;
        short[] caveDepth;
        long chunkRecordedAt;
        long[] recordedAtOverrides;
        Map<Integer, List<MapColumn.Span>> spans;
        final ArrayList<Material> materials = new ArrayList<>(4);
        final Map<MaterialKey, Integer> materialIndex = new HashMap<>(4);
        final ArrayDeque<Integer> freeSlots = new ArrayDeque<>();
        int count;
        long extraBytes;
        int minHeight = Integer.MAX_VALUE, maxHeight = Integer.MIN_VALUE;
        long lastRecordedAt;
        boolean summaryDirty;

        ChunkStorage(int baseX, int baseZ, long initialRecordedAt) {
            this(baseX, baseZ, initialRecordedAt, new long[4], new short[256], new short[256], new short[256], new byte[256]);
        }

        ChunkStorage(int baseX, int baseZ, long initialRecordedAt, long[] present, short[] height,
                     short[] matIdx, short[] light, byte[] waterDepth) {
            this.present = present;
            this.height = height;
            this.matIdx = matIdx;
            this.light = light;
            this.waterDepth = waterDepth;
            this.baseX = baseX;
            this.baseZ = baseZ;
            this.chunkRecordedAt = initialRecordedAt;
        }

        void ensureSummary() {
            if (!summaryDirty) return;
            int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
            long last = 0;
            for (int wi = 0; wi < 4; wi++) {
                long word = present[wi];
                while (word != 0) {
                    int bit = Long.numberOfTrailingZeros(word);
                    word &= word - 1;
                    int si = (wi << 6) | bit;
                    int h = height[si];
                    int lo = h;
                    if (spans != null) {
                        List<MapColumn.Span> s = spans.get(si);
                        if (s != null && !s.isEmpty()) lo = s.getLast().bottomY();
                    }
                    if (lo < min) min = lo;
                    if (h > max) max = h;
                    long t = recordedAt(si);
                    if (t > last) last = t;
                }
            }
            minHeight = min;
            maxHeight = max;
            lastRecordedAt = last;
            summaryDirty = false;
        }

        long recordedAt(int si) {
            return recordedAtOverrides != null ? recordedAtOverrides[si] : chunkRecordedAt;
        }

        List<MapColumn.Span> spansAt(int si) {
            return spans == null ? List.of() : spans.getOrDefault(si, List.of());
        }

        MapColumn columnAt(int si) {
            if (!isPresent(present, si)) return null;
            return buildColumn(baseX, baseZ, si, materials.get(matIdx[si] & 0xffff),
                    height, light, waterDepth, caveDepth, chunkRecordedAt, recordedAtOverrides, spans);
        }

        long recomputeExtraBytes() {
            long b = 0;
            if (caveDepth != null) b += 512L;
            if (recordedAtOverrides != null) b += 2048L;
            if (spans != null && !spans.isEmpty()) b += 64L + spans.size() * 48L;
            return b;
        }

        ChunkSnapshot snapshot() {
            return new ChunkSnapshot(
                    baseX, baseZ,
                    present.clone(),
                    height.clone(),
                    matIdx.clone(),
                    light.clone(),
                    waterDepth.clone(),
                    caveDepth == null ? null : caveDepth.clone(),
                    chunkRecordedAt,
                    recordedAtOverrides == null ? null : recordedAtOverrides.clone(),
                    spans == null || spans.isEmpty() ? null : new HashMap<>(spans),
                    materials.toArray(new Material[0]));
        }
    }

    /** Lightweight immutable chunk snapshot for off-lock rendering and saving. */
    static final class ChunkSnapshot {
        private final int baseX, baseZ;
        private final long[] present;
        private final short[] height;
        private final short[] matIdx;
        private final short[] light;
        private final byte[] waterDepth;
        private final short[] caveDepth;
        private final long chunkRecordedAt;
        private final long[] recordedAtOverrides;
        private final Map<Integer, List<MapColumn.Span>> spans;
        private final Material[] materials;

        ChunkSnapshot(int baseX, int baseZ, long[] present, short[] height, short[] matIdx, short[] light,
                      byte[] waterDepth, short[] caveDepth, long chunkRecordedAt, long[] recordedAtOverrides,
                      Map<Integer, List<MapColumn.Span>> spans, Material[] materials) {
            this.baseX = baseX;
            this.baseZ = baseZ;
            this.present = present;
            this.height = height;
            this.matIdx = matIdx;
            this.light = light;
            this.waterDepth = waterDepth;
            this.caveDepth = caveDepth;
            this.chunkRecordedAt = chunkRecordedAt;
            this.recordedAtOverrides = recordedAtOverrides;
            this.spans = spans;
            this.materials = materials;
        }

        MapColumn columnAt(int si) {
            if (!isPresent(present, si)) return null;
            return buildColumn(baseX, baseZ, si, materials[matIdx[si] & 0xffff],
                    height, light, waterDepth, caveDepth, chunkRecordedAt, recordedAtOverrides, spans);
        }

        // Flat maps need only the surface arrays, not per-column objects or vertical spans.
        int height(int slot) { return height[slot]; }
        int depth(int slot) { return waterDepth[slot]; }
        int light(int slot) { return light[slot]; }
        int material(int slot) { return matIdx[slot] & 0xffff; }
        long presentWord(int word) { return present[word]; }
        int slopeHeight(int slot, boolean bed, int fallback) {
            if (!isPresent(present, slot)) return fallback;
            return height[slot] - (bed ? Math.max(0, waterDepth[slot]) : 0);
        }

        void forEach(Consumer<MapColumn> sink) {
            forEachPresent(present, si -> sink.accept(columnAt(si)));
        }

        void collectPalette(Map<String, Integer> palette) {
            for (Material m : materials) {
                if (m == null) continue;
                palette.computeIfAbsent(m.key.block, ignored -> palette.size());
                palette.computeIfAbsent(m.key.biome, ignored -> palette.size());
                palette.computeIfAbsent(m.key.underwater, ignored -> palette.size());
                palette.computeIfAbsent(m.key.stateKey, ignored -> palette.size());
            }
            if (spans != null) {
                for (List<MapColumn.Span> colSpans : spans.values()) {
                    for (MapColumn.Span s : colSpans) {
                        palette.computeIfAbsent(s.block(), ignored -> palette.size());
                        palette.computeIfAbsent(s.stateKey(), ignored -> palette.size());
                    }
                }
            }
        }

        void writeV4(java.io.DataOutputStream data, int chunkIndex, Map<String, Integer> palette) throws java.io.IOException {
            data.writeShort(chunkIndex);
            data.writeInt(baseX);
            data.writeInt(baseZ);
            data.writeLong(chunkRecordedAt);
            for (int wi = 0; wi < 4; wi++) data.writeLong(present[wi]);
            int matCount = materials.length;
            data.writeShort(matCount);
            for (Material m : materials) {
                if (m == null) {
                    data.writeBoolean(false);
                } else {
                    data.writeBoolean(true);
                    data.writeInt(palette.get(m.key.block));
                    data.writeInt(palette.get(m.key.biome));
                    data.writeInt(palette.get(m.key.underwater));
                    data.writeInt(palette.get(m.key.stateKey));
                    data.writeInt(m.key.baseColor);
                    data.writeInt(m.key.waterColor);
                    data.writeInt(m.key.mapColor);
                    data.writeInt(m.key.tintColor);
                }
            }
            int flags = (caveDepth != null ? 1 : 0) | (recordedAtOverrides != null ? 2 : 0)
                    | (spans != null && !spans.isEmpty() ? 4 : 0);
            data.writeByte(flags);
            for (int wi = 0; wi < 4; wi++) {
                long word = present[wi];
                while (word != 0) {
                    int bit = Long.numberOfTrailingZeros(word);
                    word &= word - 1;
                    int si = (wi << 6) | bit;
                    data.writeShort(height[si]);
                    data.writeShort(matIdx[si]);
                    data.writeShort(light[si]);
                    data.writeByte(waterDepth[si]);
                    if ((flags & 1) != 0) data.writeShort(caveDepth[si]);
                    if ((flags & 2) != 0) data.writeLong(recordedAtOverrides[si]);
                }
            }
            if ((flags & 4) != 0) {
                data.writeShort(spans.size());
                for (var entry : spans.entrySet()) {
                    int si = entry.getKey();
                    List<MapColumn.Span> colSpans = entry.getValue();
                    data.writeByte(si);
                    data.writeByte(colSpans.size());
                    for (MapColumn.Span s : colSpans) {
                        data.writeInt(s.topY());
                        data.writeInt(s.bottomY());
                        data.writeInt(palette.get(s.block()));
                        data.writeInt(palette.get(s.stateKey()));
                        data.writeInt(s.baseColor());
                        data.writeInt(s.mapColor());
                        data.writeInt(s.tintColor());
                        data.writeInt(s.waterDepth());
                        data.writeInt(s.waterColor());
                        data.writeByte(s.grounded() ? 1 : 0);
                    }
                }
            }
        }
    }

    private static int chunk(int i) { return (i / 512 / 16) * 32 + (i % 512 / 16); }
    private static int slot(int i) { return (i / 512 % 16) * 16 + (i % 16); }

    static long stringBytes(String s) { return 112L + 2L * s.length(); }
    static long columnBytes(MapColumn c) { return COLUMN_BYTES + spansBytes(c.spans()); }
    static long spansBytes(List<MapColumn.Span> spans) { return spans.isEmpty() ? 0L : SPAN_LIST_OVERHEAD + spans.size() * SPAN_BYTES; }

    long bytes() {
        return REGION_OVERHEAD_BYTES + allocated * CHUNK_OVERHEAD_BYTES + materialBytes + extraArrayBytes + paletteBytes + spanBytes;
    }

    MapColumn get(int i) {
        ChunkStorage c = chunks[chunk(i)];
        return c == null ? null : c.columnAt(slot(i));
    }

    boolean containsKey(int i) {
        ChunkStorage c = chunks[chunk(i)];
        return c != null && isPresent(c.present, slot(i));
    }

    boolean hasChunk(int ci) {
        return chunks[ci] != null;
    }

    int size() { return size; }
    boolean isEmpty() { return size == 0; }

    private String retain(String s) {
        PaletteEntry e = palette.get(s);
        if (e == null) {
            e = new PaletteEntry(s);
            palette.put(s, e);
            paletteBytes += stringBytes(s) + PALETTE_ENTRY_BYTES;
        }
        e.refs++;
        return e.value;
    }

    private void release(String s) {
        PaletteEntry e = palette.get(s);
        if (--e.refs == 0) {
            palette.remove(s);
            paletteBytes -= stringBytes(s) + PALETTE_ENTRY_BYTES;
        }
    }

    private int retainMaterial(ChunkStorage cs, MapColumn c) {
        MaterialKey lookupKey = new MaterialKey(
                c.block(), c.biome(), c.underwaterBlock(), c.stateKey(),
                c.baseColor(), c.waterColor(), c.mapColor(), c.tintColor(), c.color());
        Integer existing = cs.materialIndex.get(lookupKey);
        if (existing != null) {
            cs.materials.get(existing).refs++;
            return existing;
        }
        MaterialKey canonical = new MaterialKey(
                retain(c.block()), retain(c.biome()), retain(c.underwaterBlock()), retain(c.stateKey()),
                c.baseColor(), c.waterColor(), c.mapColor(), c.tintColor(), c.color());
        Material mat = new Material(canonical);
        mat.refs = 1;
        int idx;
        if (!cs.freeSlots.isEmpty()) {
            idx = cs.freeSlots.pop();
            cs.materials.set(idx, mat);
        } else {
            idx = cs.materials.size();
            cs.materials.add(mat);
        }
        cs.materialIndex.put(canonical, idx);
        materialBytes += MATERIAL_BYTES;
        return idx;
    }

    private void releaseMaterial(ChunkStorage cs, int idx) {
        Material mat = cs.materials.get(idx);
        if (--mat.refs == 0) {
            cs.materialIndex.remove(mat.key);
            cs.materials.set(idx, null);
            cs.freeSlots.push(idx);
            materialBytes -= MATERIAL_BYTES;
            release(mat.key.block);
            release(mat.key.biome);
            release(mat.key.underwater);
            release(mat.key.stateKey);
        }
    }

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

    private void updateExtraBytes(ChunkStorage cs) {
        long next = cs.recomputeExtraBytes();
        extraArrayBytes += next - cs.extraBytes;
        cs.extraBytes = next;
    }

    private void writeScalars(ChunkStorage cs, int si, MapColumn c) {
        cs.height[si] = (short) clamp(c.height(), Short.MIN_VALUE, Short.MAX_VALUE);
        cs.light[si] = (short) c.light();
        cs.waterDepth[si] = (byte) clamp(c.waterDepth(), Byte.MIN_VALUE, Byte.MAX_VALUE);
        int cd = clamp(c.caveDepth(), Short.MIN_VALUE, Short.MAX_VALUE);
        if (cd != 0 || cs.caveDepth != null) {
            if (cs.caveDepth == null) cs.caveDepth = new short[256];
            cs.caveDepth[si] = (short) cd;
        }
        long t = c.recordedAt();
        if (cs.recordedAtOverrides != null) {
            cs.recordedAtOverrides[si] = t;
        } else if (t != cs.chunkRecordedAt) {
            cs.recordedAtOverrides = new long[256];
            Arrays.fill(cs.recordedAtOverrides, cs.chunkRecordedAt);
            cs.recordedAtOverrides[si] = t;
        }
    }

    void remove(int i) {
        int ci = chunk(i), si = slot(i);
        ChunkStorage cs = chunks[ci];
        if (cs == null || !isPresent(cs.present, si)) return;
        int prevLow = cs.height[si];
        int prevHigh = prevLow;
        List<MapColumn.Span> prevSpans = cs.spansAt(si);
        if (!prevSpans.isEmpty()) prevLow = prevSpans.getLast().bottomY();
        long prevTime = cs.recordedAt(si);

        cs.present[si >>> 6] &= ~(1L << (si & 63));
        cs.count--;
        size--;
        releaseMaterial(cs, cs.matIdx[si] & 0xffff);
        if (cs.spans != null) {
            List<MapColumn.Span> removedSpans = cs.spans.remove(si);
            if (removedSpans != null) {
                releaseSpans(removedSpans);
                spanBytes -= spansBytes(removedSpans);
            }
            if (cs.spans.isEmpty()) cs.spans = null;
        }
        if (size == 0) {
            minHeight = Integer.MAX_VALUE;
            maxHeight = Integer.MIN_VALUE;
            lastRecordedAt = 0;
            summaryDirty = false;
        } else if (!summaryDirty && (prevLow == minHeight || prevHigh == maxHeight || prevTime == lastRecordedAt)) {
            summaryDirty = true;
        }
        if (cs.count == 0) {
            extraArrayBytes -= cs.extraBytes;
            chunks[ci] = null;
            allocated--;
        } else {
            if (!cs.summaryDirty && (prevLow == cs.minHeight || prevHigh == cs.maxHeight || prevTime == cs.lastRecordedAt)) {
                cs.summaryDirty = true;
            }
            updateExtraBytes(cs);
        }
    }

    void put(int i, MapColumn c) {
        int ci = chunk(i), si = slot(i);
        ChunkStorage cs = chunks[ci];
        if (cs == null) {
            cs = new ChunkStorage(c.x() - (si & 15), c.z() - (si >>> 4), c.recordedAt());
            chunks[ci] = cs;
            allocated++;
        }
        boolean existed = isPresent(cs.present, si);
        int prevLow = 0, prevHigh = 0, prevMat = 0;
        long prevTime = 0;
        List<MapColumn.Span> prevSpans = List.of();
        if (existed) {
            prevLow = prevHigh = cs.height[si];
            prevSpans = cs.spansAt(si);
            if (!prevSpans.isEmpty()) prevLow = prevSpans.getLast().bottomY();
            prevTime = cs.recordedAt(si);
            prevMat = cs.matIdx[si] & 0xffff;
        }

        // Retain new material and spans BEFORE releasing previous ones to avoid transient palette/byte churn.
        List<MapColumn.Span> newSpans = retainSpans(c.spans());
        int newMat = retainMaterial(cs, c);
        if (existed) {
            if (!prevSpans.isEmpty()) {
                releaseSpans(prevSpans);
                spanBytes -= spansBytes(prevSpans);
            }
            releaseMaterial(cs, prevMat);
        }
        cs.matIdx[si] = (short) newMat;
        writeScalars(cs, si, c);
        if (!newSpans.isEmpty()) {
            if (cs.spans == null) cs.spans = new HashMap<>(4);
            cs.spans.put(si, newSpans);
            spanBytes += spansBytes(newSpans);
        } else if (cs.spans != null) {
            cs.spans.remove(si);
            if (cs.spans.isEmpty()) cs.spans = null;
        }
        if (!existed) {
            cs.present[si >>> 6] |= (1L << (si & 63));
            cs.count++;
            size++;
        }
        updateExtraBytes(cs);
        int lo = c.lowestY();
        if (!cs.summaryDirty) {
            if (existed && ((prevLow == cs.minHeight && lo > cs.minHeight)
                    || (prevHigh == cs.maxHeight && c.height() < cs.maxHeight)
                    || (prevTime == cs.lastRecordedAt && c.recordedAt() < cs.lastRecordedAt))) {
                cs.summaryDirty = true;
            } else {
                if (lo < cs.minHeight) cs.minHeight = lo;
                if (c.height() > cs.maxHeight) cs.maxHeight = c.height();
                if (c.recordedAt() > cs.lastRecordedAt) cs.lastRecordedAt = c.recordedAt();
            }
        }
        if (!summaryDirty) {
            if (existed && ((prevLow == minHeight && lo > minHeight)
                    || (prevHigh == maxHeight && c.height() < maxHeight)
                    || (prevTime == lastRecordedAt && c.recordedAt() < lastRecordedAt))) {
                summaryDirty = true;
            } else {
                if (lo < minHeight) minHeight = lo;
                if (c.height() > maxHeight) maxHeight = c.height();
                if (c.recordedAt() > lastRecordedAt) lastRecordedAt = c.recordedAt();
            }
        }
    }

    /** Takes ownership of the decoder's per-chunk arrays and updates region memory accounting. */
    int putChunkV4(int ci, int baseX, int baseZ, long chunkRecordedAt, long[] present,
                   MaterialKeyRaw[] rawMats, short[] height, short[] matIdx, short[] light, byte[] waterDepth,
                   short[] caveDepth, long[] recordedAtOverrides, Map<Integer, List<MapColumn.Span>> colSpans) {
        ChunkStorage cs = new ChunkStorage(baseX, baseZ, chunkRecordedAt, present, height, matIdx, light, waterDepth);
        cs.caveDepth = caveDepth;
        cs.recordedAtOverrides = recordedAtOverrides;
        for (MaterialKeyRaw raw : rawMats) {
            if (raw == null) {
                cs.materials.add(null);
                cs.freeSlots.push(cs.materials.size() - 1);
                continue;
            }
            MaterialKey canonical = new MaterialKey(
                    retain(raw.block()), retain(raw.biome()), retain(raw.underwater()), retain(raw.stateKey()),
                    raw.baseColor(), raw.waterColor(), raw.mapColor(), raw.tintColor(), 0xff000000 | raw.baseColor());
            Material mat = new Material(canonical);
            int idx = cs.materials.size();
            cs.materials.add(mat);
            cs.materialIndex.put(canonical, idx);
            materialBytes += MATERIAL_BYTES;
        }
        int added = 0;
        for (int wi = 0; wi < 4; wi++) {
            long word = cs.present[wi];
            while (word != 0) {
                int bit = Long.numberOfTrailingZeros(word);
                word &= word - 1;
                int si = (wi << 6) | bit;
                Material m = cs.materials.get(cs.matIdx[si] & 0xffff);
                m.refs++;
                int h = cs.height[si];
                int lo = h;
                if (colSpans != null) {
                    List<MapColumn.Span> s = colSpans.get(si);
                    if (s != null && !s.isEmpty()) lo = s.getLast().bottomY();
                }
                if (lo < cs.minHeight) cs.minHeight = lo;
                if (h > cs.maxHeight) cs.maxHeight = h;
                long t = cs.recordedAt(si);
                if (t > cs.lastRecordedAt) cs.lastRecordedAt = t;
                if (lo < minHeight) minHeight = lo;
                if (h > maxHeight) maxHeight = h;
                if (t > lastRecordedAt) lastRecordedAt = t;
                added++;
            }
        }
        for (int mi = 0; mi < cs.materials.size(); mi++) {
            Material m = cs.materials.get(mi);
            if (m != null && m.refs == 0) {
                cs.materialIndex.remove(m.key, mi);
                cs.materials.set(mi, null);
                cs.freeSlots.push(mi);
                materialBytes -= MATERIAL_BYTES;
                release(m.key.block);
                release(m.key.biome);
                release(m.key.underwater);
                release(m.key.stateKey);
            }
        }
        if (colSpans != null && !colSpans.isEmpty()) {
            Map<Integer, List<MapColumn.Span>> retained = new HashMap<>(colSpans.size() * 2);
            for (var entry : colSpans.entrySet()) {
                List<MapColumn.Span> rs = retainSpans(entry.getValue());
                retained.put(entry.getKey(), rs);
                spanBytes += spansBytes(rs);
            }
            cs.spans = retained;
        }
        cs.count = added;
        cs.extraBytes = cs.recomputeExtraBytes();
        extraArrayBytes += cs.extraBytes;
        chunks[ci] = cs;
        allocated++;
        size += added;
        return added;
    }

    record MaterialKeyRaw(String block, String biome, String underwater, String stateKey,
                          int baseColor, int waterColor, int mapColor, int tintColor) { }

    TerrainFiles.Summary summary(long revision) {
        if (summaryDirty) {
            int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
            long last = 0;
            for (ChunkStorage cs : chunks) {
                if (cs == null || cs.count == 0) continue;
                cs.ensureSummary();
                if (cs.minHeight < min) min = cs.minHeight;
                if (cs.maxHeight > max) max = cs.maxHeight;
                if (cs.lastRecordedAt > last) last = cs.lastRecordedAt;
            }
            minHeight = min;
            maxHeight = max;
            lastRecordedAt = last;
            summaryDirty = false;
        }
        return new TerrainFiles.Summary(minHeight, maxHeight, lastRecordedAt, revision, size);
    }

    ChunkSnapshot copyChunkSnapshot(int ci) {
        ChunkStorage cs = chunks[ci];
        return cs == null ? null : cs.snapshot();
    }

    ChunkSnapshot[] copyChunkSnapshots() {
        ChunkSnapshot[] copy = new ChunkSnapshot[chunks.length];
        for (int ci = 0; ci < chunks.length; ci++) {
            ChunkStorage cs = chunks[ci];
            if (cs != null) copy[ci] = cs.snapshot();
        }
        return copy;
    }

    /** Visits non-null columns in chunks {@code [chunkStart, chunkEnd)}. */
    void forEachChunk(int chunkStart, int chunkEnd, Consumer<MapColumn> sink) {
        int end = Math.min(chunks.length, chunkEnd);
        for (int ci = Math.max(0, chunkStart); ci < end; ci++) {
            ChunkStorage cs = chunks[ci];
            if (cs != null) forEachPresent(cs.present, si -> sink.accept(cs.columnAt(si)));
        }
    }

    /** Marks every populated 16x16 chunk revision slot without scanning columns. */
    void markNonEmptyChunks(long[] chunkRevisions, long value) {
        for (int ci = 0; ci < chunks.length; ci++) {
            if (chunks[ci] != null) chunkRevisions[ci] = value;
        }
    }

    /** Sets one bit per populated 16x16 chunk index (ci = cz * 32 + cx). */
    void fillPresentChunks(java.util.BitSet bits) {
        for (int ci = 0; ci < chunks.length; ci++) {
            if (chunks[ci] != null) bits.set(ci);
        }
    }

    /** Visits columns inside the inclusive local rectangle, touching only the chunks it intersects. */
    void collect(int lx0, int lz0, int lx1, int lz1, Consumer<MapColumn> sink) {
        for (int cz = lz0 >> 4; cz <= lz1 >> 4; cz++) {
            for (int cx = lx0 >> 4; cx <= lx1 >> 4; cx++) {
                ChunkStorage cs = chunks[cz * 32 + cx];
                if (cs == null) continue;
                int x0 = Math.max(lx0, cx << 4) & 15, x1 = Math.min(lx1, (cx << 4) + 15) & 15;
                int z0 = Math.max(lz0, cz << 4) & 15, z1 = Math.min(lz1, (cz << 4) + 15) & 15;
                for (int z = z0; z <= z1; z++) {
                    for (int x = x0; x <= x1; x++) {
                        int si = z * 16 + x;
                        if (isPresent(cs.present, si)) sink.accept(cs.columnAt(si));
                    }
                }
            }
        }
    }

    /** Visits columns inside the inclusive local rectangle whose rotated isometric depth falls within {@code [firstDepth, lastDepth]}. */
    void collectDepthBand(int lx0, int lz0, int lx1, int lz1, int regionBaseX, int regionBaseZ,
                          int orientation, long firstDepth, long lastDepth, Consumer<MapColumn> sink) {
        for (int cz = lz0 >> 4; cz <= lz1 >> 4; cz++) {
            int wz0 = regionBaseZ + (cz << 4);
            int wz1 = wz0 + 15;
            for (int cx = lx0 >> 4; cx <= lx1 >> 4; cx++) {
                ChunkStorage cs = chunks[cz * 32 + cx];
                if (cs == null) continue;
                int wx0 = regionBaseX + (cx << 4);
                int wx1 = wx0 + 15;
                if (!moe.liar.yangworldmap.core.MapProjection.depthBandIntersects(wx0, wz0, wx1, wz1, orientation, firstDepth, lastDepth)) continue;
                int x0 = Math.max(lx0, cx << 4) & 15, x1 = Math.min(lx1, (cx << 4) + 15) & 15;
                int z0 = Math.max(lz0, cz << 4) & 15, z1 = Math.min(lz1, (cz << 4) + 15) & 15;
                for (int z = z0; z <= z1; z++) {
                    int wz = wz0 + z;
                    for (int x = x0; x <= x1; x++) {
                        int si = z * 16 + x;
                        if (!isPresent(cs.present, si)) continue;
                        long depth = moe.liar.yangworldmap.core.MapProjection.isometricDepth(wx0 + x, wz, orientation);
                        if (depth >= firstDepth && depth <= lastDepth) sink.accept(cs.columnAt(si));
                    }
                }
            }
        }
    }

    Collection<MapColumn> values() {
        return new AbstractCollection<>() {
            @Override public int size() { return RegionColumns.this.size; }

            @Override public Iterator<MapColumn> iterator() {
                return new Iterator<>() {
                    int ci, wi;
                    long word;
                    MapColumn next;

                    private void advance() {
                        while (next == null && ci < chunks.length) {
                            ChunkStorage cs = chunks[ci];
                            if (cs == null) { ci++; wi = 0; word = 0; continue; }
                            if (word == 0) {
                                while (wi < 4 && (word = cs.present[wi]) == 0) wi++;
                                if (wi >= 4) { ci++; wi = 0; continue; }
                                wi++;
                            }
                            int bit = Long.numberOfTrailingZeros(word);
                            word &= word - 1;
                            next = cs.columnAt(((wi - 1) << 6) | bit);
                        }
                    }

                    @Override public boolean hasNext() { advance(); return next != null; }

                    @Override public MapColumn next() {
                        advance();
                        if (next == null) throw new NoSuchElementException();
                        MapColumn value = next;
                        next = null;
                        return value;
                    }
                };
            }
        };
    }
}
