package moe.liar.yangworldmap.client.render;

final class WaypointRenderVerification {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    static void verify() {
        var moving = new moe.liar.yangworldmap.core.Waypoint();
        moving.dimension = "minecraft:overworld";
        var before = MapOverlayRenderer.pointKey("world", moving.dimension, 1, 1, true, true, 1, moving);
        check(before.equals(MapOverlayRenderer.pointKey("world", moving.dimension, 1, 1, true, true, 1, moving)),
                "unchanged target reuses its waypoint layout");
        moving.x++;
        check(!before.equals(MapOverlayRenderer.pointKey("world", moving.dimension, 1, 1, true, true, 1, moving)),
                "a target moving in place invalidates the waypoint layout");
        moving.x--;
        moving.dimension = "minecraft:the_nether";
        check(!before.equals(MapOverlayRenderer.pointKey("world", "minecraft:overworld", 1, 1, true, true, 1, moving)),
                "a target changing dimension invalidates the waypoint layout");
        var deathWp = new moe.liar.yangworldmap.core.Waypoint(); deathWp.type = "death"; deathWp.name = "Death";
        var tempWp = new moe.liar.yangworldmap.core.Waypoint(); tempWp.type = "temporary"; tempWp.name = "Temp";
        var portalWp = new moe.liar.yangworldmap.core.Waypoint(); portalWp.type = "portal"; portalWp.name = "Nether";
        var baseWp = new moe.liar.yangworldmap.core.Waypoint(); baseWp.name = "home";
        var customWp = new moe.liar.yangworldmap.core.Waypoint(); customWp.name = "Base"; customWp.icon = "★";
        check("✕".equals(MapMarkerPrimitives.waypointBadgeSymbol(deathWp))
                && "◎".equals(MapMarkerPrimitives.waypointBadgeSymbol(tempWp))
                && "◈".equals(MapMarkerPrimitives.waypointBadgeSymbol(portalWp))
                && "H".equals(MapMarkerPrimitives.waypointBadgeSymbol(baseWp))
                && "★".equals(MapMarkerPrimitives.waypointBadgeSymbol(customWp)),
                "waypointBadgeSymbol returns typed glyph, uppercased initial or custom icon");
        for (int gs = 1; gs <= 4; gs++) {
            for (int drawSize : new int[]{11, 13}) {
                for (int sw : new int[]{5, 6, 7}) {
                    float[] base = MapMarkerPrimitives.waypointLayout(100.0, 200.0, drawSize, sw, gs);
                    float expectedDx = base[2] - base[0];
                    float expectedDy = base[3] - base[1];
                    for (int step = 1; step <= 40; step++) {
                        double x = 100.0 + step * 0.073;
                        double y = 200.0 - step * 0.061;
                        float[] layout = MapMarkerPrimitives.waypointLayout(x, y, drawSize, sw, gs);
                        check(Math.abs((layout[2] - layout[0]) - expectedDx) < 1e-5f
                                && Math.abs((layout[3] - layout[1]) - expectedDy) < 1e-5f,
                                "waypoint glyph offset relative to badge frame must stay constant for guiScale=" + gs);
                    }
                }
            }
        }
    }
}
