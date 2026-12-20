package moe.liar.yangworldmap.terrain;

import moe.liar.yangworldmap.core.AtomicFiles;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Single source of truth for world instance, terrain, and render-tile disk layout. */
public final class TerrainLayout {
    public static final String INSTANCE_ID_PATTERN = "[A-Za-z0-9_-]{1,128}";
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern LAYER_DIR = Pattern.compile("layer_([0-9]+)_h([0-9]+)");
    private static final Pattern BOUNDS_FILE = Pattern.compile("bounds\\.h([0-9]+)\\.summary");
    private static final Pattern REGION_FILE = Pattern.compile("(-?[0-9]+)_(-?[0-9]+)(?:\\.ywm|\\.h([0-9]+)\\.summary)");
    private static final Pattern REGION_BACKUP_FILE = Pattern.compile("(-?[0-9]+)_(-?[0-9]+)\\.ywm\\.backup-[0-9a-fA-F-]+");
    private static final Map<String, String> HASH_CACHE = new ConcurrentHashMap<>();

    private TerrainLayout() {}

    public static String requireInstanceId(String id) {
        if (id == null || !id.matches(INSTANCE_ID_PATTERN)) throw new IllegalArgumentException("Invalid internal ID");
        return id;
    }

    public static String ownerHash(String value) {
        String cached = HASH_CACHE.get(value);
        if (cached != null) return cached;
        String hex = AtomicFiles.sha256Hex(value);
        if (HASH_CACHE.size() > 1024) HASH_CACHE.clear();
        HASH_CACHE.putIfAbsent(value, hex);
        return hex;
    }

    public static Path instanceDir(Path root, String instanceId) {
        return root.resolve("instances").resolve(requireInstanceId(instanceId));
    }

    public static Path terrainOwnerDir(Path root, String ownerId) {
        return root.resolve("terrain").resolve(ownerHash(ownerId));
    }

    public static Path renderTilesOwnerDir(Path root, String ownerId) {
        return root.resolve("render-tiles").resolve(ownerHash(ownerId));
    }

    public static Path dimensionDir(Path root, String ownerId, String dimension) {
        return terrainOwnerDir(root, ownerId).resolve(ownerHash(dimension));
    }

    public static Path layerDir(Path dimDir, int layer, int height) {
        return dimDir.resolve(layer == -1 ? "surface" : "layer_" + layer + "_h" + height);
    }

    public static int[] parseRegionFileName(String fileName) {
        if (fileName == null || !fileName.endsWith(".ywm")) return null;
        int dot = fileName.length() - 4;
        int sep = fileName.indexOf('_');
        if (sep <= 0 || dot <= sep + 1) return null;
        try {
            return new int[]{Integer.parseInt(fileName.substring(0, sep)), Integer.parseInt(fileName.substring(sep + 1, dot))};
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static Path regionFile(Path root, String ownerId, String dimension, int layer, int height, int rx, int rz) {
        return layerDir(dimensionDir(root, ownerId, dimension), layer, height).resolve(rx + "_" + rz + ".ywm");
    }

    private static boolean canonicalInt(String value, boolean nonnegative) {
        try {
            int n = Integer.parseInt(value);
            return (!nonnegative || n >= 0) && Integer.toString(n).equals(value);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isValidLayerDir(String dir) {
        if ("surface".equals(dir)) return true;
        Matcher m = LAYER_DIR.matcher(dir);
        if (!m.matches() || !canonicalInt(m.group(1), true) || !canonicalInt(m.group(2), true)) return false;
        int height = Integer.parseInt(m.group(2));
        return height >= 1 && height <= 256;
    }

    public static boolean isTerrainBackupEntry(String name) {
        String[] p = name.split("/", -1);
        if (p.length != 5 || !p[0].equals("terrain") || !HASH.matcher(p[1]).matches() || !HASH.matcher(p[2]).matches()) return false;
        if (!isValidLayerDir(p[3])) return false;
        Matcher m = REGION_BACKUP_FILE.matcher(p[4]);
        return m.matches() && canonicalInt(m.group(1), false) && canonicalInt(m.group(2), false);
    }

    public static boolean isValidTerrainArchiveEntry(String name) {
        String[] p = name.split("/", -1);
        if (p.length == 4 && p[0].equals("terrain") && HASH.matcher(p[1]).matches() && HASH.matcher(p[2]).matches()) {
            return p[3].equals("dimension.meta");
        }
        if (p.length != 5 || !p[0].equals("terrain") || !HASH.matcher(p[1]).matches() || !HASH.matcher(p[2]).matches()) return false;
        if (!isValidLayerDir(p[3])) return false;
        Matcher bounds = BOUNDS_FILE.matcher(p[4]);
        if (bounds.matches()) {
            if (!canonicalInt(bounds.group(1), true)) return false;
            int height = Integer.parseInt(bounds.group(1));
            return height >= 1 && height <= 256 && (p[3].equals("surface") || p[3].endsWith("_h" + height));
        }
        Matcher m = REGION_FILE.matcher(p[4]);
        if (!m.matches() || !canonicalInt(m.group(1), false) || !canonicalInt(m.group(2), false)) return false;
        if (m.group(3) == null) return true;
        if (!canonicalInt(m.group(3), true)) return false;
        int height = Integer.parseInt(m.group(3));
        return height >= 1 && height <= 256 && (p[3].equals("surface") || p[3].endsWith("_h" + height));
    }
}
