package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.binding.ActionContext;
import dev.fallacy.lib.ui.client.WindowHostScreen;
import java.util.Objects;
import moe.liar.yangworldmap.client.MapClient;
import net.minecraft.client.input.KeyEvent;
import com.mojang.blaze3d.platform.InputConstants;

/** Opt-in world smoke: exercise the mounted canvas after a free-browse zoom and follow. */
public final class IsoFollowSmoke {
    public static final int COUNT = 16;
    private static final String MAP = "yangworldmap:world_map";
    private static MapViewState startedState;
    private static int startedScenario = -1;
    private static double expectedZoom;

    private IsoFollowSmoke() {}

    public static void start(WindowHostScreen host, int scenario) {
        if (!Boolean.getBoolean("yangworldmap.worldSmoke")) throw new IllegalStateException("World smoke is disabled");
        if (scenario < 0 || scenario >= COUNT) throw new IllegalArgumentException("Invalid follow scenario: " + scenario);
        var window = Objects.requireNonNull(host.window(MAP), "map window");
        var state = Objects.requireNonNull(window.bindings().service(MapViewState.class), "map view state");
        var player = Objects.requireNonNull(MapClient.get().currentPosition(), "player position");
        state.setIsometric(true);
        if (!state.isometric) throw new IllegalStateException("Isometric unavailable: " + state.isometricDisabledReason());
        state.orientation = scenario % 4;
        double zoom = (scenario / 4) % 2 == 0 ? .5 : 8;
        state.setZoom(zoom);
        state.center(player.x() + 1000, player.z() - 1000);
        state.zoomAround(zoom * 1.5, state.centerX + 20, state.centerZ - 10, 40, -20, true);
        state.advanceZoom();
        double beforeFollow = state.zoom;
        if (scenario < 8) {
            window.bindings().invoke("follow", new ActionContext("follow", "click", null));
        } else {
            window.view().requestFocus("canvas");
            if (!host.keyPressed(new KeyEvent(InputConstants.KEY_F, 0, 0)))
                throw new IllegalStateException("Canvas did not accept follow key");
        }
        if (!state.following || Math.abs(state.zoom - beforeFollow) > 1e-9)
            throw new IllegalStateException("Follow did not preserve the current zoom in scenario " + scenario);
        expectedZoom = beforeFollow;
        startedState = state;
        startedScenario = scenario;
    }

    /** Call after at least three rendered frames. */
    public static void check(WindowHostScreen host) {
        var window = Objects.requireNonNull(host.window(MAP), "map window");
        var state = Objects.requireNonNull(window.bindings().service(MapViewState.class), "map view state");
        if (startedScenario < 0 || state != startedState) throw new IllegalStateException("Follow scenario was not started for this map");
        if (!state.following || !state.isometric || state.orientation != startedScenario % 4)
            throw new IllegalStateException("Follow view changed in scenario " + startedScenario);
        if (Math.abs(state.zoom - expectedZoom) > 1e-9 || Math.abs(state.targetZoom() - expectedZoom) > 1e-9)
            throw new IllegalStateException("Zoom jumped after follow in scenario " + startedScenario + ": " + state.zoom + " target=" + state.targetZoom() + " expected=" + expectedZoom);
        var player = Objects.requireNonNull(MapClient.get().currentPosition(), "player position");
        var bounds = Objects.requireNonNull(window.view().screenBounds("canvas"), "map canvas");
        double[] projected = MapWidgets.project(bounds, state, player.x(), player.z(), player.y() == null ? 64 : player.y());
        double dx = projected[0] - (bounds.x() + bounds.width() / 2.0);
        double dy = projected[1] - (bounds.y() + bounds.height() / 2.0);
        if (Math.hypot(dx, dy) > 1)
            throw new IllegalStateException("Player is " + dx + "," + dy + " pixels from canvas center in scenario " + startedScenario);
        startedState = null;
        startedScenario = -1;
    }
}
