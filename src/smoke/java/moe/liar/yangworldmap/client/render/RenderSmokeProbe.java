package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.runtime.UiView;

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
