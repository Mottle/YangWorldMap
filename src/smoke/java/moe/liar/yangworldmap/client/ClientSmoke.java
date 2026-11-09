package moe.liar.yangworldmap.client;

import dev.fallacy.lib.ui.Ui;
import dev.fallacy.lib.ui.api.UiDocument;
import dev.fallacy.lib.ui.document.UiDocuments;
import moe.liar.yangworldmap.YangWorldMap;
import java.nio.file.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.TitleScreen;

/** Opt-in development check: -PywmSmoke=true. Never runs in a normal game. */
final class ClientSmoke {
    private static List<String> windows;
    private static int ticks, index;
    private static boolean started, finished;
    private static final List<String> results = new ArrayList<>();
    private ClientSmoke() {}
    static void tick() {
        if (!Boolean.getBoolean("yangworldmap.smoke") || finished) return;
        Minecraft mc = Minecraft.getInstance();
        if (!started) {
            if (mc.getOverlay() != null) return;
            if (mc.screen instanceof net.minecraft.client.gui.screens.AccessibilityOnboardingScreen) { mc.setScreen(new TitleScreen()); return; }
            if (!(mc.screen instanceof TitleScreen)) return;
            started = true;
            try {
                for (var failure : UiDocuments.failures().entrySet()) if (failure.getKey().startsWith("yangworldmap:")) throw new IllegalStateException(failure.toString());
                windows = UiDocuments.all().keySet().stream().filter(id -> id.startsWith("yangworldmap:")).sorted().toList();
                if (windows.size() < 10) throw new IllegalStateException("Missing map UI documents: " + windows);
                for (String id : windows) {
                    UiDocuments.prepare(UiDocuments.resolve(id),UiDocuments.schema(id));
                    if (UiDocuments.preview(id) == null) throw new IllegalStateException("Missing preview " + id);
                    results.add("validated " + id);
                }
                windows = windows.stream().filter(id -> UiDocument.SURFACE_WINDOW.equals(UiDocuments.resolve(id).surface())).toList();
            } catch (RuntimeException ex) { finish(ex); return; }
        }
        if (ticks++ % 20 != 0) return;
        try {
            if (index > 0) {
                String id = windows.get(index - 1);
                Path output = Path.of(System.getProperty("yangworldmap.smoke.output"));
                Screenshot.grab(output.getParent().toFile(),"ui-" + id.substring(id.indexOf(':')+1) + ".png",mc.getMainRenderTarget(),1,c -> {});
                results.add("rendered " + id);
            }
            if (index == windows.size()) { finish(null); return; }
            String id = windows.get(index++);
            if (Ui.open(id,UiDocuments.preview(id).get()) == null) throw new IllegalStateException("Failed opening " + id);
        } catch (RuntimeException ex) { finish(ex); }
    }
    private static void finish(Exception failure) {
        finished = true;
        if (failure != null) { YangWorldMap.LOGGER.error("Client UI verification failed",failure); results.add("FAILED: " + failure); }
        else results.add("PASS");
        try {
            Path path = Path.of(System.getProperty("yangworldmap.smoke.output")); Files.createDirectories(path.getParent()); Files.write(path,results);
        } catch (Exception ex) { YangWorldMap.LOGGER.error("Cannot write verification result",ex); }
        Minecraft.getInstance().stop();
    }
}
