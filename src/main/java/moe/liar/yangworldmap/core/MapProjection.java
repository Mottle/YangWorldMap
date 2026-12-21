package moe.liar.yangworldmap.core;

/** Shared planar and isometric projection math kept consistent across terrain, view state, and rendering. */
public final class MapProjection {
    public static final double REFERENCE_Y = 64.0;

    private MapProjection() {}

    public static double[] rotate(double x, double z, int orientation) {
        return switch (Math.floorMod(orientation, 4)) {
            case 1 -> new double[]{-z, x};
            case 2 -> new double[]{-x, -z};
            case 3 -> new double[]{z, -x};
            default -> new double[]{x, z};
        };
    }

    public static double[] unrotate(double x, double z, int orientation) {
        return rotate(x, z, -orientation);
    }

    public static long isometricDepth(int x, int z, int orientation) {
        return switch (Math.floorMod(orientation, 4)) {
            case 1 -> (long) x - z;
            case 2 -> -(long) x - z;
            case 3 -> (long) z - x;
            default -> (long) x + z;
        };
    }

    public static double isometricDepthDouble(double dx, double dz, int orientation) {
        return switch (Math.floorMod(orientation, 4)) {
            case 1 -> dx - dz;
            case 2 -> -dx - dz;
            case 3 -> dz - dx;
            default -> dx + dz;
        };
    }

    /** Returns whether any corner of {@code [x0..x1] x [z0..z1]} overlaps the isometric depth interval {@code [firstDepth, lastDepth]}. */
    public static boolean depthBandIntersects(int x0, int z0, int x1, int z1, int orientation, long firstDepth, long lastDepth) {
        long d00 = isometricDepth(x0, z0, orientation);
        long d10 = isometricDepth(x1, z0, orientation);
        long d01 = isometricDepth(x0, z1, orientation);
        long d11 = isometricDepth(x1, z1, orientation);
        long minDepth = Math.min(Math.min(d00, d10), Math.min(d01, d11));
        long maxDepth = Math.max(Math.max(d00, d10), Math.max(d01, d11));
        return !(maxDepth < firstDepth || minDepth > lastDepth);
    }

    public static double[] projectIso(double screenCenterX, double screenCenterY,
                                      double centerX, double centerZ,
                                      double zoom, double heightScale,
                                      int orientation, double x, double z, double h) {
        double[] p = rotate(x - centerX, z - centerZ, orientation);
        return new double[]{
                screenCenterX + (p[0] - p[1]) * 2.0 * zoom,
                screenCenterY + (p[0] + p[1] - (h - REFERENCE_Y) * 2.0 * heightScale) * zoom
        };
    }

    /** World-plane intersection on Y = {@link #REFERENCE_Y} given viewport pixel offsets from center. */
    public static double[] isoZoomFallback(double centerX, double centerZ, double zoom, int orientation, double dx, double dy) {
        double horizontal = dx / (2.0 * zoom);
        double vertical = dy / zoom;
        double[] offset = unrotate((vertical + horizontal) / 2.0, (vertical - horizontal) / 2.0, orientation);
        return new double[]{centerX + offset[0], centerZ + offset[1]};
    }

    public static double fallbackCoordinateScale(String dimension) {
        return "minecraft:the_nether".equals(dimension) ? 8.0 : 1.0;
    }

    /** Returns the counterpart dimension for Overworld/Nether 1:8 coordinate mapping, or {@code null}. */
    public static String counterpartDimension(String dimension) {
        if ("minecraft:the_nether".equals(dimension)) return "minecraft:overworld";
        if ("minecraft:overworld".equals(dimension)) return "minecraft:the_nether";
        return null;
    }
}
