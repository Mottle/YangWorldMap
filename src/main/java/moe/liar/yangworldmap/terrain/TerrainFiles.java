package moe.liar.yangworldmap.terrain;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import moe.liar.yangworldmap.core.AtomicFiles;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** On-disk formats of the terrain store. Stateless; callers own locking and memory accounting. */
final class TerrainFiles {
    static final int MAGIC = 0x59574d54, MIN_VERSION = 2, VERSION = 4, REGION = 512;
    private static final int SIDECAR_VERSION = 1, IO_BUFFER_BYTES = 16384;
    private TerrainFiles() { }

    /** Recorded height range and newest sample of one region. */
    record Summary(int min, int max, long last, long revision, int count) { }
    @FunctionalInterface interface Body { void write(DataOutputStream out) throws IOException; }
    @FunctionalInterface interface Commit { void commit(IoAction move) throws IOException; }
    @FunctionalInterface interface IoAction { void run() throws IOException; }

    /** Writes into a temp file next to {@code target}, then lets {@code commit} perform the atomic replace. */
    static void replace(Path target, String prefix, Body body, Commit commit) throws IOException {
        Path temp = AtomicFiles.createTempFile(target.getParent(), prefix, ".tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp), IO_BUFFER_BYTES))) { body.write(out); }
            commit.commit(() -> AtomicFiles.atomicMove(temp, target, true));
        } finally { Files.deleteIfExists(temp); }
    }
    static void replace(Path target, String prefix, Body body) throws IOException { replace(target, prefix, body, IoAction::run); }

    /** True when the file starts with a header version this build reads and writes. */
    static boolean hasCurrentHeader(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(Files.newInputStream(file))) {
            if (in.readInt() != MAGIC) return false;
            int version = in.readInt();
            return version >= MIN_VERSION && version <= VERSION;
        }
    }

    private static GZIPOutputStream fastGzip(OutputStream out) throws IOException {
        return new GZIPOutputStream(out, IO_BUFFER_BYTES) {
            { def.setLevel(Deflater.BEST_SPEED); }
        };
    }

    @FunctionalInterface
    private interface ColumnWriter {
        void write(DataOutputStream data, Map<String, Integer> palette) throws IOException;
    }

    private static void writeRegionStream(DataOutputStream out, Map<String, Integer> palette, int count, ColumnWriter writer) throws IOException {
        out.writeInt(MAGIC); out.writeInt(VERSION);
        try (DataOutputStream data = new DataOutputStream(new BufferedOutputStream(fastGzip(out), IO_BUFFER_BYTES))) {
            data.writeInt(palette.size()); for (String value : palette.keySet()) data.writeUTF(value);
            data.writeInt(count);
            writer.write(data, palette);
        }
    }

    static void writeRegionSnapshots(DataOutputStream out, RegionColumns.ChunkSnapshot[] snapshots, int count) throws IOException {
        Map<String, Integer> palette = new LinkedHashMap<>();
        int chunkCount = 0;
        for (RegionColumns.ChunkSnapshot chunk : snapshots) {
            if (chunk != null) {
                chunk.collectPalette(palette);
                chunkCount++;
            }
        }
        int finalChunks = chunkCount;
        writeRegionStream(out, palette, finalChunks, (data, pal) -> {
            data.writeInt(count);
            for (int ci = 0; ci < snapshots.length; ci++) {
                RegionColumns.ChunkSnapshot chunk = snapshots[ci];
                if (chunk != null) chunk.writeV4(data, ci, pal);
            }
        });
    }

    static void writeRegion(DataOutputStream out, Collection<MapColumn> columns) throws IOException {
        RegionColumns packed = new RegionColumns();
        int expectedRx = 0, expectedRz = 0;
        boolean hasRegion = false;
        for (MapColumn c : columns) {
            int crx = Math.floorDiv(c.x(), REGION), crz = Math.floorDiv(c.z(), REGION);
            if (!hasRegion) {
                expectedRx = crx;
                expectedRz = crz;
                hasRegion = true;
            } else if (crx != expectedRx || crz != expectedRz) {
                throw new IllegalArgumentException("columns span multiple regions");
            }
            packed.put(Math.floorMod(c.z(), REGION) * REGION + Math.floorMod(c.x(), REGION), c);
        }
        writeRegionSnapshots(out, packed.copyChunkSnapshots(), packed.size());
    }

    /** Thrown by a {@link LoadGate} when a region does not fit the memory budget. */
    static final class BudgetExceeded extends RuntimeException { BudgetExceeded(String message) { super(message); } }
    /** Memory admission for a region read. Totals passed in are cumulative for this read. */
    interface LoadGate {
        void reserve(long totalBytes) throws BudgetExceeded;
        /** Final reservation before columns are decoded; false abandons the read without an error. */
        boolean admit(long totalBytes) throws BudgetExceeded;
    }
    enum ReadResult { OK, UNSUPPORTED_VERSION, ABANDONED }

    static ReadResult readRegion(Path file, int rx, int rz, long paletteLimit, LoadGate gate, RegionColumns into, java.util.function.IntBinaryOperator index) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), IO_BUFFER_BYTES))) {
            if (in.readInt() != MAGIC) throw new IOException("invalid magic");
            int version = in.readInt();
            if (version < MIN_VERSION || version > VERSION) return ReadResult.UNSUPPORTED_VERSION;
            try (DataInputStream data = new DataInputStream(new BufferedInputStream(new GZIPInputStream(in, IO_BUFFER_BYTES), IO_BUFFER_BYTES))) {
                int paletteSize = data.readInt();
                if (paletteSize < 0 || paletteSize > paletteLimit) throw new IOException("invalid or oversized palette");
                long temporary = 32L + 8L * paletteSize;
                gate.reserve(temporary);
                String[] palette = new String[paletteSize];
                PaletteUtfReader utfStream = new PaletteUtfReader();
                DataInputStream utfData = new DataInputStream(utfStream);
                for (int i = 0; i < paletteSize; i++) {
                    int length = data.readUnsignedShort();
                    temporary += 128L + 6L * length;
                    gate.reserve(temporary);
                    utfStream.reset(data, length);
                    palette[i] = utfData.readUTF();
                }
                if (version >= 4) {
                    int chunkCount = data.readInt();
                    if (chunkCount < 0 || chunkCount > 1024) throw new IOException("invalid chunk count");
                    int totalCols = data.readInt();
                    if (totalCols < 0 || totalCols > REGION * REGION) throw new IOException("invalid count");
                    long decodedBytes = temporary + RegionColumns.REGION_OVERHEAD_BYTES
                            + Math.max(1L, chunkCount) * (RegionColumns.CHUNK_OVERHEAD_BYTES + RegionColumns.MATERIAL_BYTES * 2);
                    if (!gate.admit(decodedBytes)) return ReadResult.ABANDONED;
                    long lastReserved = decodedBytes;
                    int readCols = 0;
                    // Each v4 column has 7 fixed bytes and optional depth (2) and time (8).
                    // One bulk read per chunk avoids millions of synchronized stream operations.
                    ByteBuffer columns = ByteBuffer.allocate(256 * (7 + 2 + 8));
                    for (int n = 0; n < chunkCount; n++) {
                        int ci = data.readUnsignedShort();
                        if (ci >= 1024) throw new IOException("invalid chunk index");
                        if (into.hasChunk(ci)) throw new IOException("duplicate chunk index");
                        int baseX = data.readInt(), baseZ = data.readInt();
                        int expectedX = rx * REGION + (ci & 31) * 16;
                        int expectedZ = rz * REGION + (ci >>> 5) * 16;
                        if (baseX != expectedX || baseZ != expectedZ) throw new IOException("invalid coordinate");
                        long chunkTime = data.readLong();
                        long[] present = new long[4];
                        int count = 0;
                        for (int wi = 0; wi < 4; wi++) {
                            present[wi] = data.readLong();
                            count += Long.bitCount(present[wi]);
                        }
                        int matCount = data.readUnsignedShort();
                        if (matCount > 512) throw new IOException("invalid material count");
                        int nonNullMats = 0;
                        RegionColumns.MaterialKeyRaw[] mats = new RegionColumns.MaterialKeyRaw[matCount];
                        for (int mi = 0; mi < matCount; mi++) {
                            if (data.readBoolean()) {
                                nonNullMats++;
                                mats[mi] = new RegionColumns.MaterialKeyRaw(
                                        paletteValue(palette, data.readInt()),
                                        paletteValue(palette, data.readInt()),
                                        paletteValue(palette, data.readInt()),
                                        paletteValue(palette, data.readInt()),
                                        data.readInt(), data.readInt(), data.readInt(), data.readInt());
                            }
                        }
                        int flags = data.readUnsignedByte();
                        decodedBytes += Math.max(0, nonNullMats - 2) * RegionColumns.MATERIAL_BYTES
                                + ((flags & 1) != 0 ? 512L : 0L)
                                + ((flags & 2) != 0 ? 2048L : 0L);
                        if (decodedBytes - lastReserved >= 65536L) {
                            gate.reserve(decodedBytes);
                            lastReserved = decodedBytes;
                        }
                        short[] height = new short[256];
                        short[] matIdx = new short[256];
                        short[] light = new short[256];
                        byte[] waterDepth = new byte[256];
                        short[] caveDepth = (flags & 1) != 0 ? new short[256] : null;
                        long[] timeOverrides = (flags & 2) != 0 ? new long[256] : null;
                        int stride = 7 + (caveDepth == null ? 0 : 2) + (timeOverrides == null ? 0 : 8);
                        columns.clear().limit(count * stride);
                        data.readFully(columns.array(), 0, columns.limit());
                        for (int wi = 0; wi < 4; wi++) {
                            long word = present[wi];
                            while (word != 0) {
                                int bit = Long.numberOfTrailingZeros(word);
                                word &= word - 1;
                                int si = (wi << 6) | bit;
                                height[si] = columns.getShort();
                                short mIdx = columns.getShort();
                                int mInt = mIdx & 0xffff;
                                if (mInt >= matCount || mats[mInt] == null) throw new IOException("invalid material index");
                                matIdx[si] = mIdx;
                                light[si] = columns.getShort();
                                waterDepth[si] = columns.get();
                                if (caveDepth != null) caveDepth[si] = columns.getShort();
                                if (timeOverrides != null) timeOverrides[si] = columns.getLong();
                            }
                        }
                        Map<Integer, List<MapColumn.Span>> colSpans = null;
                        if ((flags & 4) != 0) {
                            int spanEntries = data.readUnsignedShort();
                            if (spanEntries > 256) throw new IOException("invalid span entries");
                            colSpans = new java.util.HashMap<>(spanEntries * 2);
                            for (int se = 0; se < spanEntries; se++) {
                                int si = data.readUnsignedByte();
                                if ((present[si >>> 6] & (1L << (si & 63))) == 0) throw new IOException("span for absent column");
                                if (colSpans.containsKey(si)) throw new IOException("duplicate span entry");
                                int spanCount = data.readUnsignedByte();
                                if (spanCount < 1 || spanCount > MapColumn.MAX_SPANS) throw new IOException("invalid span count");
                                List<MapColumn.Span> readSpans = readSpans(data, palette, height[si], spanCount);
                                decodedBytes += RegionColumns.spansBytes(readSpans);
                                colSpans.put(si, readSpans);
                            }
                            if (decodedBytes - lastReserved >= 65536L) {
                                gate.reserve(decodedBytes);
                                lastReserved = decodedBytes;
                            }
                        }
                        readCols += into.putChunkV4(ci, baseX, baseZ, chunkTime, present, mats, height, matIdx, light, waterDepth, caveDepth, timeOverrides, colSpans);
                    }
                    if (readCols != totalCols) throw new IOException("column count mismatch");
                    if (decodedBytes > lastReserved) gate.reserve(decodedBytes);
                    if (data.read() != -1) throw new IOException("unexpected trailing region data");
                    return ReadResult.OK;
                }
                int count = data.readInt(); if (count < 0 || count > REGION * REGION) throw new IOException("invalid count");
                long estimatedChunks = Math.min(1024L, Math.max(1L, (count + 255L) / 256L));
                long decodedBytes = temporary + RegionColumns.REGION_OVERHEAD_BYTES
                        + estimatedChunks * (RegionColumns.CHUNK_OVERHEAD_BYTES + RegionColumns.MATERIAL_BYTES * 2);
                if (!gate.admit(decodedBytes)) return ReadResult.ABANDONED;
                long lastReserved = decodedBytes;
                for (int i = 0; i < count; i++) {
                    int x = data.readInt(), z = data.readInt(), h = data.readInt(); String b = paletteValue(palette, data.readInt()), bio = paletteValue(palette, data.readInt());
                    int depth = data.readInt(), light = data.readInt(); long time = data.readLong(); String under = paletteValue(palette, data.readInt());
                    int base = data.readInt(), water = data.readInt(), mapColor = data.readInt(); String stateKey = paletteValue(palette, data.readInt()); int tint = data.readInt(), caveDepth = data.readInt();
                    if (Math.floorDiv(x, REGION) != rx || Math.floorDiv(z, REGION) != rz) throw new IOException("invalid coordinate");
                    List<MapColumn.Span> spans = List.of();
                    if (version >= 3) {
                        int spanCount = data.readUnsignedByte();
                        if (spanCount > MapColumn.MAX_SPANS) throw new IOException("invalid span count");
                        if (spanCount > 0) {
                            List<MapColumn.Span> readSpans = readSpans(data, palette, h, spanCount);
                            decodedBytes += RegionColumns.spansBytes(readSpans);
                            if (decodedBytes - lastReserved >= 65536L) {
                                gate.reserve(decodedBytes);
                                lastReserved = decodedBytes;
                            }
                            spans = readSpans;
                        }
                    }
                    into.put(index.applyAsInt(x, z), new MapColumn(x, z, h, b, bio, depth, light, time, 0xff000000 | base, under, base, water, mapColor, stateKey, tint, caveDepth, spans));
                }
                if (decodedBytes > lastReserved) {
                    gate.reserve(decodedBytes);
                }
                if (data.read() != -1) throw new IOException("unexpected trailing region data");
            }
        }
        return ReadResult.OK;
    }
    private static final class PaletteUtfReader extends InputStream {
        private byte[] buf = new byte[256];
        private int pos, limit;
        void reset(DataInputStream in, int utfLen) throws IOException {
            int total = utfLen + 2;
            if (buf.length < total) buf = new byte[Math.max(total, buf.length * 2)];
            buf[0] = (byte) (utfLen >>> 8); buf[1] = (byte) utfLen;
            in.readFully(buf, 2, utfLen);
            pos = 0; limit = total;
        }
        @Override public int read() { return pos < limit ? buf[pos++] & 0xff : -1; }
        @Override public int read(byte[] b, int off, int len) {
            int n = Math.min(len, limit - pos);
            if (n <= 0) return -1;
            System.arraycopy(buf, pos, b, off, n);
            pos += n;
            return n;
        }
    }
    private static List<MapColumn.Span> readSpans(DataInputStream data, String[] palette, int columnHeight, int spanCount) throws IOException {
        List<MapColumn.Span> readSpans = new ArrayList<>(spanCount);
        int prevBottomY = 0;
        for (int sIdx = 0; sIdx < spanCount; sIdx++) {
            int topY = data.readInt();
            int bottomY = data.readInt();
            if (bottomY > topY) throw new IOException("invalid span bounds");
            if (sIdx == 0 && topY > columnHeight) throw new IOException("span exceeds column height");
            if (sIdx > 0 && topY >= prevBottomY) throw new IOException("overlapping or unordered spans");
            String spanBlock = paletteValue(palette, data.readInt());
            String spanStateKey = paletteValue(palette, data.readInt());
            int spanBase = data.readInt();
            int spanMapColor = data.readInt();
            int spanTint = data.readInt();
            int spanWaterDepth = data.readInt();
            int spanWaterColor = data.readInt();
            boolean grounded = data.readUnsignedByte() != 0;
            if (grounded && sIdx != spanCount - 1) throw new IOException("non-terminal grounded span");
            readSpans.add(new MapColumn.Span(topY, bottomY, spanBlock, spanStateKey,
                    spanBase, spanMapColor, spanTint, spanWaterDepth, spanWaterColor,
                    grounded, 0xff000000 | spanBase));
            prevBottomY = bottomY;
        }
        return readSpans;
    }

    private static String paletteValue(String[] palette, int index) throws IOException {
        if (index < 0 || index >= palette.length) throw new IOException("invalid palette index");
        return palette[index];
    }

    static Summary readSummary(Path p, int height) throws IOException {
        if (!Files.exists(p)) return null;
        try (DataInputStream in = new DataInputStream(Files.newInputStream(p))) {
            if (in.readInt() != SIDECAR_VERSION || in.readInt() != height) throw new IOException("unsupported terrain summary");
            Summary s = new Summary(in.readInt(), in.readInt(), in.readLong(), in.readLong(), in.readInt());
            if (s.count < 0 || s.count > REGION * REGION || s.count > 0 && s.min > s.max || in.read() != -1) throw new IOException("invalid terrain summary");
            return s;
        }
    }
    static void writeSummary(Path p, int height, Summary s) throws IOException {
        writeSummary(p, height, s, IoAction::run);
    }
    static void writeSummary(Path p, int height, Summary s, Commit commit) throws IOException {
        replace(p, "summary-", out -> { out.writeInt(SIDECAR_VERSION); out.writeInt(height); out.writeInt(s.min); out.writeInt(s.max); out.writeLong(s.last); out.writeLong(s.revision); out.writeInt(s.count); }, commit);
    }

    static int[] readBounds(Path p, int height) throws IOException {
        if (!Files.exists(p)) return null;
        try (DataInputStream in = new DataInputStream(Files.newInputStream(p))) {
            if (in.readInt() != SIDECAR_VERSION || in.readInt() != height) throw new IOException("unsupported height bounds");
            int min = in.readInt(), max = in.readInt(); if (min > max || in.read() != -1) throw new IOException("invalid height bounds"); return new int[]{min, max};
        }
    }
    static void writeBounds(Path p, int height, int min, int max) throws IOException {
        replace(p, "bounds-", out -> { out.writeInt(SIDECAR_VERSION); out.writeInt(height); out.writeInt(min); out.writeInt(max); });
    }

    static TerrainEngine.DimensionMetadata readDimension(Path p) throws IOException {
        if (!Files.exists(p)) return null;
        try (DataInputStream in = new DataInputStream(Files.newInputStream(p))) {
            return in.readInt() == SIDECAR_VERSION ? new TerrainEngine.DimensionMetadata(in.readInt(), in.readInt(), in.readDouble(), in.readUTF()) : null;
        }
    }
    static void writeDimension(Path p, TerrainEngine.DimensionMetadata m, Commit commit) throws IOException {
        replace(p, "dimension-", out -> { out.writeInt(SIDECAR_VERSION); out.writeInt(m.minY()); out.writeInt(m.maxY()); out.writeDouble(m.coordinateScale()); out.writeUTF(m.defaultMode()); }, commit);
    }
}
