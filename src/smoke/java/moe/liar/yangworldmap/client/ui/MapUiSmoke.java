package moe.liar.yangworldmap.client.ui;

/** Development smoke driver for the same view model used by the live map window. */
public final class MapUiSmoke {
    private MapUiSmoke() {}
    public static void view(boolean isometric, int orientation) {
        if (!Boolean.getBoolean("yangworldmap.worldSmoke")) throw new IllegalStateException("World smoke is disabled");
        var state = MapUi.viewState();
        state.showHelp = false;
        state.setIsometric(isometric);
        if (state.isometric != isometric) throw new IllegalStateException("Isometric unavailable: " + state.isometricDisabledReason());
        state.orientation = Math.floorMod(orientation, 4);
    }
    /** Zooms the shared map view without animation, as a player scrolling out before switching views would. */
    public static void zoom(double zoom) { MapUi.viewState().setZoom(zoom); }
}
