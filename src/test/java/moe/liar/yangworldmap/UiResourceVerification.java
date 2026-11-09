package moe.liar.yangworldmap;

import com.google.gson.JsonParser;
import dev.fallacy.lib.ui.document.UiDocumentCodec;
import dev.fallacy.lib.ui.document.UiDocuments;
import dev.fallacy.lib.ui.event.RegisterUiEvent;
import dev.fallacy.lib.ui.style.UiStyleSheets;
import dev.fallacy.lib.ui.theme.UiThemeDefinition;
import dev.fallacy.lib.ui.theme.UiThemes;
import dev.fallacy.lib.ui.widget.Widgets;
import moe.liar.yangworldmap.client.ui.MapUi;
import java.nio.file.*;
import java.util.*;

/** Real library decoding and binding validation; creates no Minecraft window or graphics context. */
public final class UiResourceVerification {
    private static List<Path> files(Path directory,String suffix) throws Exception {
        try(var paths=Files.walk(directory)){return paths.filter(Files::isRegularFile).filter(p->p.toString().endsWith(suffix)).sorted().toList();}
    }
    public static void main(String[] args) throws Exception {
        Path settingsRoot=Files.createTempDirectory("ywm-settings-range-");
        try {
            Files.writeString(settingsRoot.resolve("settings.json"),"{\"version\":1,\"global\":{\"performance.cacheSizeMb\":0,\"terrain.recordingRadius\":4096,\"minimap.opacity\":0.5},\"worlds\":{\"test\":{\"performance.cacheSizeMb\":65536}}}");
            var settings=new moe.liar.yangworldmap.config.MapSettings(settingsRoot);
            if(settings.integer("performance.cacheSizeMb",null,null)!=64 || settings.integer("performance.cacheSizeMb","test",null)!=256
                    || settings.integer("terrain.recordingRadius",null,null)!=128 || settings.decimal("minimap.opacity",null,null)!=0.5)
                throw new AssertionError("Legacy recorder ranges migrate without resetting unrelated settings");
            if(!Files.exists(settingsRoot.resolve("settings.json")))throw new AssertionError("Previously valid settings must not be quarantined as corrupt");
        } finally { try(var files=Files.walk(settingsRoot)){for(Path p:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);} }
        if(!moe.liar.yangworldmap.network.Network.negotiate("{\"protocol\":1,\"capabilities\":[\"policy\"]}").isEmpty())throw new AssertionError("Policy cannot operate without identity context");
        if(!moe.liar.yangworldmap.network.Network.negotiate("{\"protocol\":1,\"capabilities\":[\"identity\",\"policy\"]}").contains("policy"))throw new AssertionError("Compatible policy and identity must be negotiated");
        if(moe.liar.yangworldmap.network.Network.negotiate("{\"protocol\":999,\"capabilities\":[\"identity\"]}")!=null)throw new AssertionError("Incompatible protocol must not negotiate features");
        if(moe.liar.yangworldmap.network.Network.negotiate("1").contains("public_points_page"))throw new AssertionError("Legacy hello must not claim paging support");
        if(!moe.liar.yangworldmap.network.Network.negotiate("{\"protocol\":1,\"capabilities\":[\"identity\",\"public_points_page\",\"claims_page\"]}").containsAll(java.util.Set.of("public_points_page","claims_page")))throw new AssertionError("Paged map layers must be explicitly negotiated");
        Path root=Path.of("src/main/resources/assets/yangworldmap/fallacy/ui");
        try(var sources=Files.list(Path.of("src/main/java/moe/liar/yangworldmap/mixin"))) {
            for(Path source:sources.filter(p->p.toString().endsWith(".java")).toList())
                if(!Files.readString(source).contains("@Mixin("))throw new AssertionError("Ordinary classes must not reside in the Mixin-owned package: "+source);
        }
        Widgets.registerBuiltins();
        for(Path p:files(root.resolve("themes"),".json")) UiThemes.register(UiThemeDefinition.fromJson(JsonParser.parseString(Files.readString(p)).getAsJsonObject()));
        for(Path p:files(root.resolve("styles"),".fss")) {
            String name=root.resolve("styles").relativize(p).toString().replace('\\','/');
            var sheet=UiStyleSheets.register("yangworldmap:"+name.substring(0,name.length()-4),Files.readString(p));
            if(!sheet.diagnostics().isEmpty())throw new IllegalStateException(p+": "+sheet.diagnostics());
        }
        MapUi.register(new RegisterUiEvent());
        Path defaults=Path.of("build/ui-defaults");Files.createDirectories(defaults);
        for(var entry:UiDocuments.defaults().entrySet())if(entry.getKey().startsWith("yangworldmap:"))
            Files.writeString(defaults.resolve(entry.getKey().split(":",2)[1]+".json"),UiDocumentCodec.encode(entry.getValue()));
        Set<String> seen=new HashSet<>();
        for(Path p:files(root.resolve("layouts"),".json")) {
            var document=UiDocumentCodec.decode(Files.readString(p),p.toString());
            var schema=UiDocuments.schema(document.id());
            if(schema==null)throw new IllegalStateException("Missing schema: "+document.id());
            UiDocuments.prepare(document,schema);seen.add(document.id());
            if(UiDocuments.preview(document.id())==null)throw new IllegalStateException("Missing preview: "+document.id());
            var preview=UiDocuments.preview(document.id()).get();
            preview.validate(document);
            if(document.id().equals("yangworldmap:settings")) {
                var properties=preview.service(dev.fallacy.lib.ui.widget.InspectorProperties.class);
                if(properties==null||properties.properties("yangworldmap:settings_values")==null)throw new AssertionError("Settings preview must provide renderable property metadata, including unbounded values");
            }
            if(document.id().equals("yangworldmap:world_map")) for(int width:List.of(320,600,1920)) for(boolean sidebar:List.of(true,false)) {
                var projected=document.withRoot(projectSidebarVisibility(document.root(),sidebar));
                UiDocuments.prepare(projected,schema);
                UiDocuments.preview(document.id()).get().validate(projected);
                if(!projected.viewportSized()||!projected.window().fillHost()||projected.window().draggable()||projected.window().resizable()||projected.window().chrome()!=dev.fallacy.lib.ui.api.WindowOptions.Chrome.NONE)throw new AssertionError("World map must be a frameless, non-floating full-host viewport");
                int height=width==320?240:width==600?400:1080;
                var layout=dev.fallacy.lib.ui.layout.LayoutEngine.layout(projected.root(),width,height,
                        type->Widgets.require(type).layoutKind(),type->Widgets.require(type).acceptsAllocatedSize());
                var canvas=findCanvas(layout,0,0);
                if(canvas==null||canvas.column()!=0||canvas.row()!=0||canvas.columnSpan()!=width||canvas.rowSpan()!=height)throw new AssertionError("Map canvas must cover the entire viewport at "+width+"x"+height+": "+canvas);
                var panel=findBox(layout,"sidebar_panel");
                if(panel==null||!Boolean.valueOf(sidebar).equals(panel.node().props().get("visible")))throw new AssertionError("Sidebar visibility must actually be projected into each test case");
                int expected=Math.max(120,Math.min(220,(int)Math.round(width*.32)));
                if(Math.abs(panel.grid().columnSpan()-expected)>1)throw new AssertionError("Sidebar width must follow the viewport and clamp at 120–220: "+panel.grid());
            }
            if(document.id().equals("yangworldmap:hud_editor")) {
                if(!document.viewportSized()||!document.window().fillHost()||document.window().draggable()||document.window().resizable()||document.window().drawBackground()||document.window().chrome()!=dev.fallacy.lib.ui.api.WindowOptions.Chrome.NONE)
                    throw new AssertionError("HUD editor must be a frameless, transparent full-host canvas");
                for(int[] size:List.of(new int[]{320,240},new int[]{854,480},new int[]{1920,1080})) {
                    var layout=dev.fallacy.lib.ui.layout.LayoutEngine.layout(document.root(),size[0],size[1],
                            type->Widgets.require(type).layoutKind(),type->Widgets.require(type).acceptsAllocatedSize());
                    var previewRect=findAbsolute(layout,"preview",0,0);
                    if(previewRect==null||!previewRect.equals(new dev.fallacy.lib.ui.layout.GridRect(0,0,size[0],size[1])))
                        throw new AssertionError("HUD preview must map 1:1 to the screen at "+size[0]+"x"+size[1]+": "+previewRect);
                    var controls=findAbsolute(layout,"controls",0,0);
                    if(controls==null||controls.column()<0||controls.column()+controls.columnSpan()>size[0]||controls.row()<0||controls.row()+controls.rowSpan()>size[1])
                        throw new AssertionError("HUD editor controls must stay on screen at "+size[0]+"x"+size[1]+": "+controls);
                }
            }
            System.out.println("Validated "+document.id());
        }
        for(var entry:UiDocuments.defaults().entrySet()) if(entry.getKey().startsWith("yangworldmap:")) {
            if(!seen.contains(entry.getKey()))throw new IllegalStateException("Missing resource layout for "+entry.getKey());
            Files.writeString(defaults.resolve(entry.getKey().split(":",2)[1]+".json"),UiDocumentCodec.encode(entry.getValue()));
        }
        var settings=new moe.liar.yangworldmap.config.MapSettings(Path.of("build/ui-check-settings")).registry();
        Files.write(Path.of("build/setting-keys.txt"),settings.keySet());
        for(String locale:List.of("zh_cn","en_us")) {
            var language=JsonParser.parseString(Files.readString(Path.of("src/main/resources/assets/yangworldmap/lang/"+locale+".json"))).getAsJsonObject();
            List<String> missing=settings.keySet().stream().filter(k->!language.has("yangworldmap.setting."+k)).toList();
            if(!missing.isEmpty())throw new IllegalStateException(locale+" missing setting labels: "+missing);
        }
        System.out.println("YangWorldMap: "+seen.size()+" resource layouts and "+UiDocuments.defaults().size()+" Java defaults validated without a graphics context.");
        TerrainVerification.run();
        moe.liar.yangworldmap.client.render.MinimapPlanningVerification.run();
    }
    private static dev.fallacy.lib.ui.layout.GridRect findCanvas(dev.fallacy.lib.ui.layout.LayoutBox box,int x,int y) {
        return findAbsolute(box,"canvas",x,y);
    }
    /** Absolute rectangle of a node; layout boxes are relative to their parent. */
    private static dev.fallacy.lib.ui.layout.GridRect findAbsolute(dev.fallacy.lib.ui.layout.LayoutBox box,String id,int x,int y) {
        x+=box.grid().column();y+=box.grid().row();
        if(box.node().id().equals(id))return new dev.fallacy.lib.ui.layout.GridRect(x,y,box.grid().columnSpan(),box.grid().rowSpan());
        for(var child:box.children()){var found=findAbsolute(child,id,x,y);if(found!=null)return found;}
        return null;
    }
    private static dev.fallacy.lib.ui.api.UiNode projectSidebarVisibility(dev.fallacy.lib.ui.api.UiNode node,boolean visible) {
        if(node.id().equals("sidebar_panel")) {
            var bindings=new HashMap<>(node.bindingRefs());bindings.remove("visible");
            node=node.withBindingRefs(bindings).withProperty("visible",visible);
        }
        return node.withChildren(node.children().stream().map(child->projectSidebarVisibility(child,visible)).toList());
    }
    private static dev.fallacy.lib.ui.layout.LayoutBox findBox(dev.fallacy.lib.ui.layout.LayoutBox box,String id) {
        if(box.node().id().equals(id))return box;
        for(var child:box.children()){var found=findBox(child,id);if(found!=null)return found;}
        return null;
    }
}
