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
}
