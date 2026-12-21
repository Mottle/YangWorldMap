package moe.liar.yangworldmap.terrain;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import moe.liar.yangworldmap.core.AtomicFiles;

/** Disposable render output. The terrain region files remain the source of truth. */
final class RenderTileFiles {
    private static final int MAGIC = 0x59575059;
    static final String FORMAT = "v6";
    private static final int PIXELS = 512 * 512;
    private static final int CHUNK_INTS = 16384; // 64 KiB bulk buffer
    private static final int CHUNK_BYTES = CHUNK_INTS * 4;

    record Tile(long sourceStamp, long paletteStamp, int[] pixels, byte[] lightMap) { }

    private RenderTileFiles() {}

    static Tile read(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
        try (var file = Files.newInputStream(path);
             var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(file, 32768), 32768))) {
            if (in.readInt() != MAGIC) throw new IOException("Invalid render tile header");
            long stamp = in.readLong();
            long palette = in.readLong();
            int length = in.readInt();
            if (length != 0 && length != PIXELS) throw new IOException("Invalid render tile size");
            int hasLight = in.readUnsignedByte();
            if (hasLight != 0 && hasLight != 1) throw new IOException("Invalid render tile light flag");
            int[] pixels = new int[length];
            if (length > 0) {
                byte[] buf = new byte[CHUNK_BYTES];
                IntBuffer ints = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN).asIntBuffer();
                int offset = 0;
                while (offset < length) {
                    int n = Math.min(CHUNK_INTS, length - offset);
                    in.readFully(buf, 0, n * 4);
                    ints.position(0);
                    ints.get(pixels, offset, n);
                    offset += n;
                }
            }
            byte[] lightMap = null;
            if (hasLight == 1) {
                if (length != PIXELS) throw new IOException("Unexpected lightmap on empty tile");
                lightMap = new byte[PIXELS];
                in.readFully(lightMap);
            }
            if (in.read() != -1) throw new IOException("Trailing render tile data");
            return new Tile(stamp, palette, pixels, lightMap);
        }
    }

    private static GZIPOutputStream fastGzip(OutputStream out) throws IOException {
        return new GZIPOutputStream(out, 32768) {
            { def.setLevel(Deflater.BEST_SPEED); }
        };
    }

    static void write(Path staging, Path path, long stamp, long palette, int[] pixels, byte[] lightMap, TerrainFiles.Commit commit) throws IOException {
        Path temp = AtomicFiles.createTempFile(staging, "tile-", ".tmp");
        try {
            boolean writeLight = lightMap != null && pixels.length == PIXELS && lightMap.length == PIXELS;
            try (var out = Files.newOutputStream(temp);
                 var data = new DataOutputStream(new BufferedOutputStream(fastGzip(out), 32768))) {
                data.writeInt(MAGIC);
                data.writeLong(stamp);
                data.writeLong(palette);
                data.writeInt(pixels.length);
                data.writeByte(writeLight ? 1 : 0);
                if (pixels.length > 0) {
                    byte[] buf = new byte[CHUNK_BYTES];
                    IntBuffer ints = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN).asIntBuffer();
                    int offset = 0;
                    while (offset < pixels.length) {
                        int n = Math.min(CHUNK_INTS, pixels.length - offset);
                        ints.position(0);
                        ints.put(pixels, offset, n);
                        data.write(buf, 0, n * 4);
                        offset += n;
                    }
                }
                if (writeLight) {
                    data.write(lightMap);
                }
            }
            commit.commit(() -> AtomicFiles.atomicMoveEnsuringParent(temp, path, true));
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static void clear(Path directory) throws IOException {
        AtomicFiles.deleteTree(directory);
    }
}
