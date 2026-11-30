package moe.liar.yangworldmap.terrain;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Disposable render output. The terrain region files remain the source of truth. */
final class RenderTileFiles {
    private static final int MAGIC = 0x59575058;
    static final String FORMAT = "v3";
    private static final int PIXELS = 512 * 512;

    record Tile(long sourceStamp, long paletteStamp, int[] pixels) {}

    private RenderTileFiles() {}

    static Tile read(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
        try (var file = Files.newInputStream(path);
             var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(file, 8192)))) {
            if (in.readInt() != MAGIC) throw new IOException("Invalid render tile header");
            long stamp = in.readLong();
            long palette = in.readLong();
            int length = in.readInt();
            if (length != 0 && length != PIXELS) throw new IOException("Invalid render tile size");
            int[] pixels = new int[length];
            for (int i = 0; i < length; i++) pixels[i] = in.readInt();
            if (in.read() != -1) throw new IOException("Trailing render tile data");
            return new Tile(stamp, palette, pixels);
        }
    }

    static void write(Path staging, Path path, long stamp, long palette, int[] pixels, TerrainFiles.Commit commit) throws IOException {
        Files.createDirectories(staging);
        Path temp = Files.createTempFile(staging, "tile-", ".tmp");
        try {
            try (var out = Files.newOutputStream(temp);
                 var data = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(out, 8192)))) {
                data.writeInt(MAGIC);
                data.writeLong(stamp);
                data.writeLong(palette);
                data.writeInt(pixels.length);
                for (int pixel : pixels) data.writeInt(pixel);
            }
            commit.commit(() -> {
                Files.createDirectories(path.getParent());
                try { Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (java.nio.file.AtomicMoveNotSupportedException ex) { Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING); }
            });
        } finally { Files.deleteIfExists(temp); }
    }

    static void clear(Path directory) throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

}
