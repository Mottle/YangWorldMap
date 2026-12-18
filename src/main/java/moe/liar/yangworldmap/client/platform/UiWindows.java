package moe.liar.yangworldmap.client.platform;

import dev.fallacy.lib.ui.client.WindowHostScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

/** Unified window and screen closing respecting FallacyLib's multi-window host. */
public final class UiWindows {
    private UiWindows() {}

    public static void closeActive() {
        closeScreen(Minecraft.getInstance().gui.screen());
    }

    public static void closeWindow(String documentId) {
        if (Minecraft.getInstance().gui.screen() instanceof WindowHostScreen host) {
            var window = host.window(documentId);
            if (window != null) host.closeWindow(window);
        }
    }

    public static void closeScreen(Screen screen) {
        if (screen instanceof WindowHostScreen host && host.activeWindow() != null) {
            host.closeWindow(host.activeWindow());
        } else if (screen != null) {
            screen.onClose();
        }
    }
}
