package moe.liar.yangworldmap.terrain;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** On-disk formats of the terrain store. Stateless; callers own locking and memory accounting. */
final class TerrainFiles {
    static final int MAGIC = 0x59574d54, VERSION = 2, REGION = 512;
    private static final int SIDECAR_VERSION = 1;
    private TerrainFiles() { }

    /** Recorded height range and newest sample of one region. */
    record Summary(int min, int max, long last, long revision, int count) { }
    @FunctionalInterface interface Body { void write(DataOutputStream out) throws IOException; }
    @FunctionalInterface interface Commit { void commit(IoAction move) throws IOException; }
    @FunctionalInterface interface IoAction { void run() throws IOException; }

    /** Writes into a temp file next to {@code target}, then lets {@code commit} perform the atomic replace. */
    static void replace(Path target, String prefix, Body body, Commit commit) throws IOException {
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), prefix, ".tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))) { body.write(out); }
            commit.commit(() -> {
                try { Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (java.nio.file.AtomicMoveNotSupportedException ex) { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); }
            });
        } finally { Files.deleteIfExists(temp); }
    }
    static void replace(Path target, String prefix, Body body) throws IOException { replace(target, prefix, body, IoAction::run); }

    /** True when the file starts with the header this build reads and writes. */
    static boolean hasCurrentHeader(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(Files.newInputStream(file))) { return in.readInt() == MAGIC && in.readInt() == VERSION; }
    }

    static void writeRegion(DataOutputStream out, Collection<MapColumn> columns) throws IOException {
        Map<String, Integer> palette = new LinkedHashMap<>();
        for (MapColumn c : columns) {
            palette.computeIfAbsent(c.block(), ignored -> palette.size());
            palette.computeIfAbsent(c.biome(), ignored -> palette.size());
            palette.computeIfAbsent(c.underwaterBlock(), ignored -> palette.size());
            palette.computeIfAbsent(c.stateKey(), ignored -> palette.size());
        }
        out.writeInt(MAGIC); out.writeInt(VERSION);
        GZIPOutputStream gzip = new GZIPOutputStream(out);
        DataOutputStream data = new DataOutputStream(gzip);
        data.writeInt(palette.size()); for (String value : palette.keySet()) data.writeUTF(value);
        data.writeInt(columns.size());
        for (MapColumn c : columns) {
            data.writeInt(c.x()); data.writeInt(c.z()); data.writeInt(c.height()); data.writeInt(palette.get(c.block())); data.writeInt(palette.get(c.biome()));
            data.writeInt(c.waterDepth()); data.writeInt(c.light()); data.writeLong(c.recordedAt()); data.writeInt(palette.get(c.underwaterBlock()));
            data.writeInt(c.baseColor()); data.writeInt(c.waterColor()); data.writeInt(c.mapColor()); data.writeInt(palette.get(c.stateKey()));
            data.writeInt(c.tintColor()); data.writeInt(c.caveDepth());
        }
        data.flush(); gzip.finish();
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
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC) throw new IOException("invalid magic");
            if (in.readInt() != VERSION) return ReadResult.UNSUPPORTED_VERSION;
            try (DataInputStream data = new DataInputStream(new GZIPInputStream(in))) {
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
                int count = data.readInt(); if (count < 0 || count > REGION * REGION) throw new IOException("invalid count");
                if (!gate.admit(temporary + 16384L + 1024L * 1100 + count * RegionColumns.COLUMN_BYTES)) return ReadResult.ABANDONED;
                for (int i = 0; i < count; i++) {
                    int x = data.readInt(), z = data.readInt(), h = data.readInt(); String b = paletteValue(palette, data.readInt()), bio = paletteValue(palette, data.readInt());
                    int depth = data.readInt(), light = data.readInt(); long time = data.readLong(); String under = paletteValue(palette, data.readInt());
                    int base = data.readInt(), water = data.readInt(), mapColor = data.readInt(); String stateKey = paletteValue(palette, data.readInt()); int tint = data.readInt(), caveDepth = data.readInt();
                    if (Math.floorDiv(x, REGION) != rx || Math.floorDiv(z, REGION) != rz) throw new IOException("invalid coordinate");
                    into.put(index.applyAsInt(x, z), new MapColumn(x, z, h, b, bio, depth, light, time, 0xff000000 | base, under, base, water, mapColor, stateKey, tint, caveDepth));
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
