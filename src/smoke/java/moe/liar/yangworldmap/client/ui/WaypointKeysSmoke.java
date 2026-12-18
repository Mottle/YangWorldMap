package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.binding.ActionContext;
import dev.fallacy.lib.ui.client.WindowHostScreen;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.core.Waypoint;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.gui.screens.Screen;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;
import com.mojang.blaze3d.platform.InputConstants;

/** Client-thread smoke entry point for integration into the opt-in world smoke driver. */
public final class WaypointKeysSmoke {
    private record Pending(Screen previous, WindowHostScreen host, AtomicInteger saves) {}
    private static Pending pending;
    private WaypointKeysSmoke() {}

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    // Mirror NeoForge's pre-event dispatch before delivering the key to the real screen.
    private static boolean key(WindowHostScreen host, int code, int modifiers) {
        var input = new KeyEvent(code, 0, modifiers);
        var pre = new ScreenEvent.KeyPressed.Pre(host, input);
        NeoForge.EVENT_BUS.post(pre);
        if (!pre.isCanceled()) host.keyPressed(input);
        return pre.isCanceled();
    }

    private static WindowHostScreen open(AtomicInteger saves) {
        WaypointEditor.open(new Waypoint(), point -> { saves.incrementAndGet(); return true; }, () -> null);
        require(Minecraft.getInstance().gui.screen() instanceof WindowHostScreen, "Waypoint editor did not open");
        var host = (WindowHostScreen) Minecraft.getInstance().gui.screen();
        require(host.window(WaypointEditor.ID) != null, "Waypoint editor window missing");
        return host;
    }

    private static void popup(WindowHostScreen host) {
        var window = Objects.requireNonNull(host.window(WaypointEditor.ID));
        require(host.activeWindow() == window, "Waypoint editor window is not active");
        var view = window.view();
        view.tick();
        view.relayout();
        var bounds = Objects.requireNonNull(view.screenBounds("icon_field"), "Icon dropdown bounds missing");
        require(bounds.width() > 0 && bounds.height() > 0, "Icon dropdown has empty bounds: " + bounds);
        double x = bounds.x() + bounds.width() / 2.0, y = bounds.y() + bounds.height() / 2.0;
        String hit = view.nodeAt(x, y);
        require("icon_field".equals(hit), "Icon dropdown center hit " + hit + " at " + x + "," + y + " in " + bounds + ", viewport " + view.viewport());
        var click = new MouseButtonEvent(x, y, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
        require(host.mouseClicked(click, false), "Icon dropdown did not accept click");
        require(view.popups().blocksInput(), "Icon dropdown popup did not open on press; bounds " + bounds
                + ", focus " + view.focusedNodeId() + ", options property "
                + view.resolveBound(Objects.requireNonNull(view.definition("icon_field")), "options", null)
                + ", bound icons " + window.bindings().read("icons", java.util.List.class));
        host.mouseReleased(click);
        require(view.popups().blocksInput(), "Icon dropdown popup did not remain open after release");
    }

    /** Open the editor on the client thread, then allow at least one client render before runAfterMount(). */
    public static void start() {
        if (!Boolean.getBoolean("yangworldmap.worldSmoke")) throw new IllegalStateException("World smoke is disabled");
        var mc = Minecraft.getInstance();
        require(mc.isSameThread(), "Waypoint key smoke must run on the client thread");
        require(MapClient.get().active() && !MapClient.get().readOnly(), "Waypoint key smoke requires an active writable world");
        require(pending == null, "Waypoint key smoke already started");
        var previous = mc.gui.screen();
        var saves = new AtomicInteger();
        try {
            var host = open(saves);
            pending = new Pending(previous, host, saves);
        } catch (RuntimeException | Error failure) {
            if (mc.gui.screen() != previous) mc.gui.setScreen(previous);
            throw failure;
        }
    }

    /** Exercise the rendered editor on the client thread, then restore the previous screen. */
    public static void runAfterMount() {
        var mc = Minecraft.getInstance();
        require(mc.isSameThread(), "Waypoint key smoke must run on the client thread");
        Pending state = Objects.requireNonNull(pending, "Call WaypointKeysSmoke.start() before rendering and runAfterMount()");
        pending = null;
        Screen previous = state.previous();
        var saves = state.saves();
        try {
            var host = state.host();
            require(mc.gui.screen() == host, "Waypoint editor was replaced before key smoke");
            var view = Objects.requireNonNull(host.window(WaypointEditor.ID)).view();
            host.window(WaypointEditor.ID).bindings().write("name", "Keyboard smoke draft");

            popup(host);
            require(!key(host, InputConstants.KEY_ESCAPE, 0), "Popup Escape was intercepted");
            require(!view.popups().blocksInput() && mc.gui.screen() == host && saves.get() == 0,
                    "Popup Escape must close only the popup");

            popup(host);
            require(!key(host, InputConstants.KEY_RETURN, 0), "Popup Enter was intercepted");
            require(mc.gui.screen() == host && saves.get() == 0, "Popup Enter saved or closed the editor");
            if (view.popups().blocksInput()) key(host, InputConstants.KEY_ESCAPE, 0);

            popup(host);
            require(!key(host, InputConstants.KEY_NUMPADENTER, InputConstants.MOD_CONTROL), "Popup shortcut was intercepted");
            require(mc.gui.screen() == host && saves.get() == 0, "Popup shortcut saved or closed the editor");
            if (view.popups().blocksInput()) key(host, InputConstants.KEY_ESCAPE, 0);

            view.requestFocus("cancel_button");
            if ("cancel_button".equals(view.focusedNodeId())) {
                require(!key(host, InputConstants.KEY_RETURN, 0), "Cancel Enter was intercepted");
                require(saves.get() == 0, "Cancel Enter saved the draft");
                require(mc.gui.screen() instanceof WindowHostScreen && mc.gui.screen() != host, "Cancel Enter did not open unsaved confirmation");
            } else {
                require(key(host, InputConstants.KEY_ESCAPE, 0), "Dirty Escape did not open confirmation");
                require(mc.gui.screen() instanceof WindowHostScreen && mc.gui.screen() != host && saves.get() == 0,
                        "Dirty Escape did not preserve the draft");
            }
            var confirmation = (WindowHostScreen) mc.gui.screen();
            var confirmWindow = Objects.requireNonNull(confirmation.window("yangworldmap:waypoint_unsaved"), "Unsaved confirmation missing");
            confirmWindow.bindings().invoke("cancel", new ActionContext("cancel", "click", null));
            require(mc.gui.screen() == host, "Confirmation cancel did not return to editor");
            require(key(host, InputConstants.KEY_ESCAPE, 0), "Dirty Escape did not open confirmation");
            require(mc.gui.screen() instanceof WindowHostScreen && mc.gui.screen() != host && saves.get() == 0,
                    "Dirty Escape did not preserve the draft");
            confirmation = (WindowHostScreen) mc.gui.screen();
            confirmWindow = Objects.requireNonNull(confirmation.window("yangworldmap:waypoint_unsaved"), "Unsaved confirmation missing");
            confirmWindow.bindings().invoke("cancel", new ActionContext("cancel", "click", null));
            require(mc.gui.screen() == host, "Confirmation cancel did not return to editor");
            view.requestFocus("name_field");
            require("name_field".equals(view.focusedNodeId()), "Name field did not receive focus");
            require(key(host, InputConstants.KEY_RETURN, 0), "Text field Enter was not intercepted");
            require(saves.get() == 1 && mc.gui.screen() != host, "Text field Enter did not save and close");

            host = open(saves);
            require(key(host, InputConstants.KEY_RETURN, InputConstants.MOD_CONTROL), "Ctrl+Enter was not intercepted");
            require(saves.get() == 2 && mc.gui.screen() != host, "Ctrl+Enter did not save and close");

            host = open(saves);
            require(key(host, InputConstants.KEY_NUMPADENTER, InputConstants.MOD_SUPER), "Cmd+keypad Enter was not intercepted");
            require(saves.get() == 3 && mc.gui.screen() != host, "Cmd+keypad Enter did not save and close");
        } finally {
            if (mc.gui.screen() != previous) mc.gui.setScreen(previous);
        }
    }
}
