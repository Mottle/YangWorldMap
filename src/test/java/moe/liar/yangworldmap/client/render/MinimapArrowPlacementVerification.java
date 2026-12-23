package moe.liar.yangworldmap.client.render;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Run with assertions independent of Minecraft or a display. */
public final class MinimapArrowPlacementVerification {
    public static void main(String[] args) {
        Random random = new Random(0x79776dL);
        for (boolean circle : new boolean[]{false, true}) {
            for (boolean showNorth : new boolean[]{false, true}) {
                for (int scenario = 0; scenario < 32; scenario++) {
                    double limit = new double[]{0, 0.5, 20, 63, 250, 1000, 5000, 50000}[scenario % 8];
                    double cx = scenario % 2 == 0 ? -103.5 : 125.0;
                    double cy = scenario % 3 == 0 ? -20.0 : 71.5;
                    double rotation = random.nextDouble() * 2 * Math.PI;
                    int northX = (int) Math.round(cx + Math.sin(rotation) * limit);
                    int northY = (int) Math.round(cy - Math.cos(rotation) * limit);
                    MinimapArrowPlacement actual = new MinimapArrowPlacement(limit, circle, cx, cy, showNorth, northX, northY);
                    List<double[]> previous = new ArrayList<>();
                    for (int i = 0; i < 1000; i++) {
                        // Repeated bearings force collisions and exhaustion; other bearings cover the whole rim.
                        double direction = i % 3 == 0 ? rotation : random.nextDouble() * 2 * Math.PI - Math.PI + rotation;
                        if (i % 7 == 0) {
                            double boundary = Math.toRadians((i % 720) * 0.5 - 180);
                            direction = i % 2 == 0 ? Math.nextUp(boundary) : Math.nextDown(boundary);
                        }
                        double[] expected = oldPlace(previous, direction, limit, circle, cx, cy, showNorth, northX, northY);
                        double[] result = actual.place(direction);
                        if ((expected == null) != (result == null)
                                || (expected != null && (Double.doubleToLongBits(expected[0]) != Double.doubleToLongBits(result[0])
                                || Double.doubleToLongBits(expected[1]) != Double.doubleToLongBits(result[1])))) {
                            throw new AssertionError("Placement differs: circle=" + circle + ", north=" + showNorth
                                    + ", scenario=" + scenario + ", waypoint=" + i);
                        }
                    }
                }
            }
        }
        System.out.println("Minimap arrow placement matches the original algorithm");
    }

    private static double[] oldPlace(List<double[]> previous, double direction, double limit, boolean circle,
                                     double cx, double cy, boolean showNorth, int northX, int northY) {
        for (int attempt = 0; attempt <= 50; attempt++) {
            double a = direction + (attempt == 0 ? 0 : ((attempt + 1) / 2) * (attempt % 2 == 0 ? -1 : 1) * Math.PI / 180);
            double vx = Math.cos(a), vy = Math.sin(a);
            double radius = circle ? limit : limit / Math.max(Math.abs(vx), Math.abs(vy));
            double x = cx + vx * radius, y = cy + vy * radius;
            if (showNorth && Math.hypot(x - northX, y - northY) < 11) continue;
            boolean collision = false;
            for (double[] used : previous) {
                if (Math.hypot(x - used[0], y - used[1]) < 10) { collision = true; break; }
            }
            if (!collision) {
                double[] position = {x, y};
                previous.add(position);
                return position;
            }
        }
        return null;
    }
}
