package moe.liar.yangworldmap.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;

/** Pure-Java atomic file, tree deletion, and hashing helpers shared across modules. */
public final class AtomicFiles {
    private AtomicFiles() {}

    private static final System.Logger LOGGER = System.getLogger("yangworldmap");

    /** Moves a file or directory; afterwards {@code from} is gone, or the call fails with {@code to} untouched. */
    public static void atomicMove(Path from, Path to, boolean replace) throws IOException {
        move(from, to, replace, false);
    }

    /**
     * @param disposableSource {@code from} is a private temporary file: once the destination holds its content, a
     *        failure to unlink the source (for example a lock held by another process on Windows) is logged and the
     *        leftover is tolerated, instead of reporting a write that already succeeded as failed.
     */
    private static void move(Path from, Path to, boolean replace, boolean disposableSource) throws IOException {
        if (replace) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            }
            return;
        }
        if (Files.exists(to, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(to.toString());
        }
        if (Files.isRegularFile(from, LinkOption.NOFOLLOW_LINKS)) {
            boolean linked = false;
            try {
                Files.createLink(to, from);
                linked = true;
            } catch (FileAlreadyExistsException ex) {
                throw ex;
            } catch (UnsupportedOperationException | IOException ignored) {
                if (Files.exists(to, LinkOption.NOFOLLOW_LINKS)) {
                    throw new FileAlreadyExistsException(to.toString());
                }
            }
            if (linked) {
                try {
                    Files.deleteIfExists(from);
                } catch (IOException deleteEx) {
                    if (disposableSource) {
                        LOGGER.log(System.Logger.Level.WARNING, "Could not remove temporary file " + from + " after writing " + to, deleteEx);
                        return;
                    }
                    try {
                        Files.deleteIfExists(to);
                    } catch (IOException rollbackEx) {
                        deleteEx.addSuppressed(rollbackEx);
                    }
                    throw deleteEx;
                }
                return;
            }
        }
        // POSIX rename(2) with ATOMIC_MOVE silently replaces an existing file or empty directory.
        Files.move(from, to);
    }

    /** Creates a temporary file in {@code dir}, creating missing parent directories only on {@link NoSuchFileException}. */
    public static Path createTempFile(Path dir, String prefix, String suffix) throws IOException {
        try {
            return Files.createTempFile(dir, prefix, suffix);
        } catch (NoSuchFileException missing) {
            Files.createDirectories(dir);
            return Files.createTempFile(dir, prefix, suffix);
        }
    }

    /** Moves {@code from} to {@code to}, creating missing parent directories only when needed. */
    public static void atomicMoveEnsuringParent(Path from, Path to, boolean replace) throws IOException {
        try {
            atomicMove(from, to, replace);
        } catch (NoSuchFileException missing) {
            Path parent = to.toAbsolutePath().getParent();
            if (parent != null && Files.exists(from, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(parent)) {
                Files.createDirectories(parent);
                atomicMove(from, to, replace);
            } else {
                throw missing;
            }
        }
    }

    public static void writeAtomic(Path path, byte[] bytes, boolean fsync, boolean replace) throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        if (parent == null) throw new IOException("Target path has no parent directory: " + path);
        Path tmp = createTempFile(parent, ".ywm-", ".tmp");
        boolean moved = false;
        Throwable primary = null;
        try {
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) channel.write(buf);
                if (fsync) channel.force(true);
            }
            move(tmp, path, replace, true);
            moved = true;
        } catch (Throwable ex) {
            primary = ex;
            throw ex;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException cleanup) {
                    if (primary != null) primary.addSuppressed(cleanup);
                    else throw cleanup;
                }
            }
        }
    }

    public static void copyAtomic(Path source, Path target, boolean fsync) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        if (parent == null) throw new IOException("Target path has no parent directory: " + target);
        Path tmp = createTempFile(parent, ".ywm-copy-", ".tmp");
        boolean moved = false;
        Throwable primary = null;
        try {
            Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING);
            if (fsync) {
                try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                    channel.force(true);
                }
            }
            atomicMove(tmp, target, true);
            moved = true;
        } catch (Throwable ex) {
            primary = ex;
            throw ex;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException cleanup) {
                    if (primary != null) primary.addSuppressed(cleanup);
                    else throw cleanup;
                }
            }
        }
    }

    public static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    public static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
