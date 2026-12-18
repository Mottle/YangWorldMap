package moe.liar.yangworldmap.client;

import dev.fallacy.lib.ui.client.ClientUi;
import dev.fallacy.lib.ui.api.UiDocument;
import dev.fallacy.lib.ui.binding.ActionContext;
import dev.fallacy.lib.ui.binding.BindingContext;
import moe.liar.yangworldmap.client.ui.MapUi;
import dev.fallacy.lib.ui.client.WindowHostScreen;
import dev.fallacy.lib.ui.document.UiDocuments;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.runtime.UiView;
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
            if (mc.gui.overlay() != null) return;
            if (mc.gui.screen() instanceof net.minecraft.client.gui.screens.AccessibilityOnboardingScreen) { mc.gui.setScreen(new TitleScreen()); return; }
            if (!(mc.gui.screen() instanceof TitleScreen)) return;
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
                checkEditorLiteralView();
                windows = windows.stream().filter(id -> UiDocument.SURFACE_WINDOW.equals(UiDocuments.resolve(id).surface())).toList();
            } catch (RuntimeException ex) { finish(ex); return; }
        }
        if (ticks++ % 20 != 0) return;
        try {
            if (index > 0) {
                String id = windows.get(index - 1);
                if(List.of("yangworldmap:settings","yangworldmap:profiles","yangworldmap:waypoint_editor","yangworldmap:exploration").contains(id)) {
                    if(!(mc.gui.screen() instanceof WindowHostScreen titleHost) || titleHost.activeWindow()==null
                            || !dev.fallacy.lib.ui.render.UiText.component(titleHost.activeWindow().document().titleText()).getString().startsWith(" "))
                        throw new IllegalStateException("Window title inset missing: "+id);
                }
                if (id.equals("yangworldmap:world_map")) checkMapPreview(mc);
                Path output = Path.of(System.getProperty("yangworldmap.smoke.output"));
                Screenshot.grab(output.getParent().toFile(),"ui-" + id.substring(id.indexOf(':')+1) + ".png",mc.gameRenderer.mainRenderTarget(),1,c -> {});
                results.add("rendered " + id);
            }
            if (index == windows.size()) { finish(null); return; }
            String id = windows.get(index++);
            var preview = UiDocuments.preview(id).get();
            if (id.equals("yangworldmap:world_map")) {
                UiDocument document = UiDocuments.resolve(id);
                document = MapUi.configureMapDocument(document, null);
                preview.invoke("sidebar", new ActionContext("sidebar", "click", null));
                preview.invoke("help", new ActionContext("help", "click", null));
                preview.write("mode", "isometric");
                if (ClientUi.open(moe.liar.yangworldmap.client.ui.FallacyContextMenuBinder.prepare(document,preview), preview) == null) throw new IllegalStateException("Failed opening " + id);
            } else if (ClientUi.open(moe.liar.yangworldmap.client.ui.FallacyContextMenuBinder.prepare(UiDocuments.resolve(id),preview), preview) == null) throw new IllegalStateException("Failed opening " + id);
        } catch (RuntimeException ex) { finish(ex); }
    }
    private static void checkEditorLiteralView() {
        try {
            // Use the actual 0.10.0 edit-mode projector and empty binding context.
            Class<?> projector=Class.forName("dev.fallacy.lib.ui.editor.EditorDocumentProjector");
            var project=projector.getDeclaredMethod("project",UiDocument.class,int.class,int.class,Set.class);
            project.setAccessible(true);
            UiDocument document=(UiDocument)project.invoke(null,UiDocuments.resolve("yangworldmap:world_map"),320,240,Set.of());
            UiView view=new UiView(document,BindingContext.empty());
            try {
                view.mount(0,0,320,240);
                if(view.inspect("canvas")==null || view.failureReported())
                    throw new IllegalStateException("Editor literal view did not mount the map canvas");
            } finally { view.close(); }
            if(view.failureReported()) throw new IllegalStateException("Editor literal view failed while closing the map canvas");
            results.add("world_map editor literal view mounted and closed with empty bindings");
        } catch(ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct FallacyLib editor literal view",e);
        }
    }
    private static void checkMapPreview(Minecraft mc) {
        if (!(mc.gui.screen() instanceof WindowHostScreen host) || host.activeWindow() == null
                || !host.activeWindow().document().id().equals("yangworldmap:world_map"))
            throw new IllegalStateException("World map preview is not the active window");
        UiView view = host.activeWindow().view();
        for (String id : List.of("sidebar_panel", "help_panel", "layer_controls")) {
            var node = view.inspect(id);
            boolean show = !id.equals("layer_controls");
            if (!show && node == null) continue;
            Objects.requireNonNull(node, "Missing inspection: " + id);
            if (node.visible() != show || node.collapsed() == show)
                throw new IllegalStateException("Unexpected preview visibility: " + id + " " + node);
        }
        PixelRect actions = bounds(view, "selected_actions"), edit = bounds(view, "result_edit");
        if (!contains(actions, edit)) throw new IllegalStateException("Edit button outside selected_actions: " + edit + " in " + actions);
        PixelRect close = bounds(view, "help_close"), viewport = view.viewport();
        if (!contains(viewport, close)) throw new IllegalStateException("Help close outside viewport: " + close + " in " + viewport);
        double closeX = close.x() + close.width() / 2.0, closeY = close.y() + close.height() / 2.0;
        String closeHit = view.nodeAt(closeX, closeY);
        if (!"help_close".equals(closeHit)) throw new IllegalStateException("Help close center hit " + closeHit + " at " + closeX + "," + closeY);
        PixelRect follow = bounds(view, "follow");
        PixelRect resultBounds = bounds(view, "results");
        if(resultBounds.height()<16+2*20)throw new IllegalStateException("Sidebar has no room for two waypoint rows: "+resultBounds);
        PixelRect controls = bounds(view, "map_controls");
        double gapX = follow.x() + follow.width() / 2.0, gapY = controls.y() - 8;
        if (gapX < viewport.x() || gapX >= viewport.right() || gapY < viewport.y() || gapY >= viewport.bottom())
            throw new IllegalStateException("Point above follow outside viewport: " + gapX + "," + gapY + " in " + viewport);
        String gapHit = view.nodeAt(gapX, gapY);
        if (!"canvas".equals(gapHit)) throw new IllegalStateException("Point above follow hit " + gapHit + " at " + gapX + "," + gapY);
        var bindings=host.activeWindow().bindings();
        bindings.invoke("sidebar", new ActionContext("sidebar", "click", null));
        bindings.invoke("help", new ActionContext("help", "click", null));
        bindings.write("mode", "auto");
        view.tick(); view.relayout();
        for(String id:List.of("sidebar_panel","help_panel")) {
            var node=view.inspect(id);
            if(node!=null && node.visible())
                throw new IllegalStateException("Binding did not hide " + id + ": " + node);
        }
        var layers=view.inspect("layer_controls");
        if(layers==null || !layers.visible() || layers.collapsed())
            throw new IllegalStateException("Binding did not reveal layer controls: " + layers);
        bindings.invoke("sidebar", new ActionContext("sidebar", "click", null));
        bindings.invoke("help", new ActionContext("help", "click", null));
        bindings.write("mode", "isometric");
        view.tick(); view.relayout();
        results.add("world_map preview: viewport=" + viewport + " actions=" + actions + " edit=" + edit
                + " help_close=" + close + " hit=" + closeHit + " above_follow=" + gapX + "," + gapY + " hit=" + gapHit);
    }
    private static PixelRect bounds(UiView view, String id) {
        PixelRect bounds = Objects.requireNonNull(view.screenBounds(id), "Missing bounds: " + id);
        if (bounds.width() <= 0 || bounds.height() <= 0) throw new IllegalStateException("Empty bounds: " + id + " " + bounds);
        return bounds;
    }
    private static boolean contains(PixelRect outer, PixelRect inner) {
        return inner.x() >= outer.x() && inner.y() >= outer.y()
                && inner.right() <= outer.right() && inner.bottom() <= outer.bottom();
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
