package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.runtime.UiView;
import moe.liar.yangworldmap.terrain.MapTile;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;

import java.util.List;

/** Read-only diagnostics used by the opt-in graphical integration exercise. */
public final class RenderSmokeProbe {
    private RenderSmokeProbe() {}
    /** Snapshot for Main's cold-load instrumentation. Durations use nanoseconds. */
    public record Diagnostics(long evictionCount, int protectedRegionCount, int waitingCount,
                              long failureCount, long loadFailureCount, long maxWaitNanos, String lastFailure) { }
    public static Diagnostics diagnostics(UiView view, moe.liar.yangworldmap.terrain.TerrainEngine terrain) {
        Object cache=view == null ? null : view.state("canvas","map.isoCache");
        var regions=terrain.renderDiagnostics();
        if(cache instanceof IsometricCache iso) {
            var d=iso.snapshotDiagnostics();
            return new Diagnostics(regions.evictionCount(),regions.protectedRegionCount(),d.waitingCount(),d.failureCount(),regions.loadFailureCount(),d.maxWaitNanos(),d.lastFailure());
        }
        return new Diagnostics(regions.evictionCount(),regions.protectedRegionCount(),0,0,regions.loadFailureCount(),0,"none");
    }
    public static boolean isometricReady(UiView view) {
        Object cache=view.state("canvas","map.isoCache");
        return cache instanceof IsometricCache iso && iso.readyForTesting();
    }
    public static String isometricDiagnostics(UiView view) {
        Object cache=view.state("canvas","map.isoCache");
        return cache instanceof IsometricCache iso ? iso.diagnostics() : "isometric cache absent";
    }
    /** Identity changes when the canvas submits a new list of flat tiles. */
    public static Object flatTerrainFrame(UiView view) {
        Object pins=view.state("canvas","map.flatPins");
        if(pins==null)return null;
        try {
            var field=pins.getClass().getDeclaredField("tiles");
            field.setAccessible(true);
            return field.get(pins);
        } catch(ReflectiveOperationException ex) { throw new IllegalStateException("Cannot inspect rendered flat tiles",ex); }
    }
    /** Coverage of nine fixed positions around the player in the submitted flat frame. */
    public static boolean flatTerrainCovered(Object frame, double x, double z) {
        if (!(frame instanceof List<?> tiles)) return false;
        for (int row = 0; row < 3; row++) for (int col = 0; col < 3; col++) {
            if (!flatTerrainAt(tiles, x + (col - 1) * 8, z + (row - 1) * 8)) return false;
        }
        return true;
    }

    private static boolean flatTerrainAt(List<?> tiles, double x, double z) {
        for (Object value : tiles) {
            var tile = (MapTile) value;
            if (x < tile.x() || x >= tile.x() + (double) tile.size() || z < tile.z() || z >= tile.z() + (double) tile.size()) continue;
            var texture = Minecraft.getInstance().getTextureManager().getTexture(tile.texture());
            if (!(texture instanceof DynamicTexture dynamic) || dynamic.getPixels() == null) continue;
            var image = dynamic.getPixels();
            int u = (int) ((x - tile.sourceX()) * image.getWidth() / tile.sourceSize());
            int v = (int) ((z - tile.sourceZ()) * image.getHeight() / tile.sourceSize());
            if ((image.getPixel(u, v) >>> 24) != 0) return true;
        }
        return false;
    }
    /** Whether the minimap pixel under the player is filled. */
    public static boolean minimapCenterFilled() {
        var hud=dev.fallacy.lib.ui.client.UiClientIntegration.hud();
        if(hud==null)return false;
        for(var handle:hud.huds(dev.fallacy.lib.ui.client.HudHost.ABOVE_HOTBAR)) {
            Object state=handle.view().state("minimap","map.minimapCache");
            if(state instanceof MinimapCache minimap && minimap.centerFilledForTesting())return true;
        }
        return false;
    }
    public static boolean minimapTerrainReady() {
        var hud=dev.fallacy.lib.ui.client.UiClientIntegration.hud();
        if(hud==null)return false;
        for(var handle:hud.huds(dev.fallacy.lib.ui.client.HudHost.ABOVE_HOTBAR)) {
            Object state=handle.view().state("minimap","map.minimapCache");
            if(state instanceof MinimapCache minimap && minimap.hasTerrainForTesting())return true;
        }
        return false;
    }
}
