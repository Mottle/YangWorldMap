package moe.liar.yangworldmap.client.render;

final class WorldMarkersVerification {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    static void verifyMarkerIndex() {
        var entries = new java.util.ArrayList<WorldMarkers.MarkerEntry>();
        var random = new java.util.Random(42);
        for (int i = 0; i < 300; i++) {
            var w = new moe.liar.yangworldmap.core.Waypoint();
            entries.add(new WorldMarkers.MarkerEntry(w, random.nextInt(-12, 13), random.nextInt(-12, 13), i % 2 == 0, i));
        }
        for (int targetIndex : new int[]{-1, 103}) {
            var target = targetIndex < 0 ? null : entries.get(targetIndex).waypoint();
            var indexed = new java.util.ArrayList<>(entries);
            WorldMarkers.index(indexed, target);
            for (int radius : new int[]{0, 1, 8, 100}) for (int limit : new int[]{1, 64, 512}) {
                for (double x : new double[]{-100, -2.5, 0, 7, 100}) {
                    var expected = entries.stream()
                            .filter(e -> e.waypoint() == target || radius == 0 || e.distanceSquared(x, 1) <= radius * radius)
                            .sorted(java.util.Comparator.<WorldMarkers.MarkerEntry>comparingInt(e -> e.waypoint() == target ? 0 : 1)
                                    .thenComparingDouble(e -> e.distanceSquared(x, 1)))
                            .limit(limit).toList();
                    check(expected.equals(WorldMarkers.nearest(indexed, target, x, 1, radius, limit)),
                            "Marker range, navigation priority and stable ties must match full sorting");
                }
            }
        }
    }
}
