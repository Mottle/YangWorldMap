package moe.liar.yangworldmap.core;

import java.io.IOException;
import java.util.regex.Pattern;

/** Single source of truth for waypoint coordinate, dimension, and payload invariants. */
public final class WaypointValidator {
    private static final Pattern DIMENSION_PATTERN = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");

    private WaypointValidator() {}

    public static boolean isValidDimension(String dimension) {
        return dimension != null
                && !dimension.isBlank()
                && dimension.length() <= 128
                && DIMENSION_PATTERN.matcher(dimension).matches();
    }

    public static boolean isFiniteCoordinates(double x, Double y, double z) {
        return Double.isFinite(x) && Double.isFinite(z) && (y == null || Double.isFinite(y));
    }

    public static void validateStored(Waypoint p) throws IOException {
        if (p == null || p.id == null || p.id.isBlank() || p.name == null
                || p.dimension == null || p.dimension.isBlank() || p.group == null
                || p.deletedAt < 0 || !isFiniteCoordinates(p.x, p.y, p.z)) {
            throw new IOException("Invalid waypoint");
        }
    }

    public static boolean isValidAccepted(Waypoint p) {
        return p != null && p.id != null && !p.id.isBlank()
                && p.name != null && !p.name.isBlank()
                && p.dimension != null && !p.dimension.isBlank()
                && p.group != null && isFiniteCoordinates(p.x, p.y, p.z);
    }

    public static boolean isValidPublicPoint(String id, String name, String dimension,
                                             double x, Double y, double z, boolean checkLengths) {
        if (id == null || id.isBlank() || name == null || !isValidDimension(dimension) || !isFiniteCoordinates(x, y, z)) {
            return false;
        }
        return !checkLengths || (id.length() <= 128 && name.length() <= 128);
    }
}
