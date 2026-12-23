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
    }
}
