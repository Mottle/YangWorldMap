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
        Path root=Path.of("src/main/resources/assets/yangworldmap/fallacy/ui");
        Widgets.registerBuiltins();
        for(Path p:files(root.resolve("themes"),".json")) UiThemes.register(UiThemeDefinition.fromJson(JsonParser.parseString(Files.readString(p)).getAsJsonObject()));
        for(Path p:files(root.resolve("styles"),".fss")) {
            String name=root.resolve("styles").relativize(p).toString().replace('\\','/');
            var sheet=UiStyleSheets.register("yangworldmap:"+name.substring(0,name.length()-4),Files.readString(p));
            if(!sheet.diagnostics().isEmpty())throw new IllegalStateException(p+": "+sheet.diagnostics());
        }
        MapUi.register(new RegisterUiEvent());
        Path defaults=Path.of("build/ui-defaults");Files.createDirectories(defaults);
        Set<String> seen=new HashSet<>();
        for(Path p:files(root.resolve("layouts"),".json")) {
            var document=UiDocumentCodec.decode(Files.readString(p),p.toString());
            var schema=UiDocuments.schema(document.id());
            if(schema==null)throw new IllegalStateException("Missing schema: "+document.id());
            document=UiDocuments.prepare(document,schema);seen.add(document.id());
            if(UiDocuments.preview(document.id())==null)throw new IllegalStateException("Missing preview: "+document.id());
            var preview=UiDocuments.preview(document.id()).get();
            preview.validateImplementations(document);
            if(document.id().equals("yangworldmap:world_map"))
                preview.validateImplementations(UiDocuments.prepare(
                        moe.liar.yangworldmap.client.ui.FallacyContextMenuBinder.prepare(document,preview),schema));
            if(document.id().equals("yangworldmap:settings")) {
                var properties=preview.service(dev.fallacy.lib.ui.widget.InspectorProperties.class);
                if(properties==null||properties.properties("yangworldmap:settings_values")==null)throw new AssertionError("Settings preview must provide renderable property metadata, including unbounded values");
            }
            if(document.id().equals("yangworldmap:world_map")) for(int[] size:List.of(new int[]{320,200},new int[]{427,180},new int[]{427,220},new int[]{320,240},new int[]{427,240},new int[]{600,400},new int[]{854,1080},new int[]{1920,1080})) for(boolean sidebar:List.of(true,false)) for(boolean iso:List.of(true,false)) for(boolean layers:List.of(true,false)) for(boolean portal:List.of(true,false)) {
                int width=size[0],height=size[1];
                var projected=document.withRoot(projectMapVisibility(document.root(),sidebar,iso,layers,portal));
                projected=UiDocuments.prepare(projected,schema);
                preview.validateImplementations(projected);
                if(!projected.viewportSized()||!projected.window().fillHost()||projected.window().draggable()||projected.window().resizable()||projected.window().chrome()!=dev.fallacy.lib.ui.api.WindowOptions.Chrome.NONE)throw new AssertionError("World map must be a frameless, non-floating full-host viewport");
                var layout=dev.fallacy.lib.ui.layout.LayoutEngine.layout(projected.root(),width,height,
                        type->Widgets.require(type).layoutKind(),type->Widgets.require(type).acceptsAllocatedSize());
                var canvas=findCanvas(layout,0,0);
                if(canvas==null||canvas.column()!=0||canvas.row()!=0||canvas.columnSpan()!=width||canvas.rowSpan()!=height)throw new AssertionError("Map canvas must cover the entire viewport at "+width+"x"+height+": "+canvas);
                var panel=findBox(layout,"sidebar_panel");
                if(panel==null||!Boolean.valueOf(sidebar).equals(panel.node().props().get("visible")))throw new AssertionError("Sidebar visibility must actually be projected into each test case");
                int expected=Math.max(164,Math.min(280,(int)Math.round(width*.48)));
                if(Math.abs(panel.grid().columnSpan()-expected)>1)throw new AssertionError("Sidebar width must follow the viewport and clamp at 164–280: "+panel.grid());
                var left=findAbsolute(layout,"top_left",0,0);
                var right=findAbsolute(layout,"top_right",0,0);
                var search=findAbsolute(layout,"search",0,0);
                var dimension=findAbsolute(layout,"dimension_input",0,0);
                var toolbar=findAbsolute(layout,"toolbar",0,0);
                if(dimension.columnSpan()<48 || dimension.columnSpan()>80 || search.columnSpan()<50 || search.columnSpan()>150
                        || search.column()<left.column() || search.column()+search.columnSpan()>left.column()+left.columnSpan())
                    throw new AssertionError("Toolbar must retain a compact dimension selector and a complete search field: "+width+" "+left+" "+search);
                if(left.column()<0 || right.column()<0 || left.column()+left.columnSpan()>width || right.column()+right.columnSpan()>width
                        || left.column()<right.column()+right.columnSpan() && right.column()<left.column()+left.columnSpan()
                        && left.row()<right.row()+right.rowSpan() && right.row()<left.row()+left.rowSpan())
                    throw new AssertionError("Toolbar groups must fit without overlap: "+width+" "+left+" "+right);
                if(left.row()!=right.row() || toolbar.rowSpan()!=22 || right.column()+right.columnSpan()!=width-8)
                    throw new AssertionError("Toolbar must stay on one row with right controls anchored right: "+width+" "+iso+" "+left+" "+right);
                if(sidebar && findAbsolute(layout,"sidebar_panel",0,0).row()<toolbar.row()+toolbar.rowSpan())
                    throw new AssertionError("Sidebar must remain below the toolbar at "+width);
                var actions=findAbsolute(layout,"selected_actions",0,0);
                var sidebarBounds=findAbsolute(layout,"sidebar_panel",0,0);
                var resultsBounds=findAbsolute(layout,"results",0,0);
                var sidebarScroll=findAbsolute(layout,"sidebar_scroll",0,0);
                if(sidebar && (!contains(new dev.fallacy.lib.ui.api.GridRect(0,0,width,height),sidebarBounds)
                        || !contains(sidebarBounds,sidebarScroll)
                        || sidebarScroll.column()<sidebarBounds.column()+8
                        || sidebarScroll.row()<sidebarBounds.row()+8))
                    throw new AssertionError("Sidebar scroll viewport must fit with padding: "+width+"x"+height+" "+sidebarBounds+" "+sidebarScroll);
                if(sidebar) {
                    List<String> stackedIds=new ArrayList<>(List.of("manager_header","groups","results","selected_actions"));
                    if(portal) stackedIds.add("manager_portals");
                    stackedIds.addAll(List.of("manager_status","manager_move_target"));
                    for(int i=0;i+1<stackedIds.size();i++) {
                        var first=findAbsolute(layout,stackedIds.get(i),0,0);
                        var second=findAbsolute(layout,stackedIds.get(i+1),0,0);
                        if(second.row()-(first.row()+first.rowSpan())<5)
                            throw new AssertionError("Sidebar controls too cramped between "+stackedIds.get(i)+" and "+stackedIds.get(i+1)+": "+first+" "+second);
                    }
                    var bTarget=findAbsolute(layout,"result_target",0,0);
                    var bEdit=findAbsolute(layout,"result_edit",0,0);
                    var bDelete=findAbsolute(layout,"manager_delete",0,0);
                    if(bEdit.column()-(bTarget.column()+bTarget.columnSpan())<4 || bDelete.column()-(bEdit.column()+bEdit.columnSpan())<4)
                        throw new AssertionError("Sidebar action buttons must keep comfortable horizontal spacing: "+bTarget+" "+bEdit+" "+bDelete);
                }
                for(String id:List.of("result_target","result_edit","manager_delete")) {
                    var button=findAbsolute(layout,id,0,0);
                    if(!contains(actions,button) || button.columnSpan()<40)throw new AssertionError("Sidebar action clipped: "+width+" "+id+" "+button);
                }
                if(sidebar && width==427 && height==240) {
                    var managerStatus=findAbsolute(layout,"manager_status",0,0);
                    var portalButton=findAbsolute(layout,"manager_portals",0,0);
                    if(resultsBounds.rowSpan()<56 || managerStatus.rowSpan()<20
                            || portal && portalButton.rowSpan()<20
                            || overlaps(actions,managerStatus) || portal && (overlaps(actions,portalButton) || overlaps(portalButton,managerStatus)))
                        throw new AssertionError("Navigation feedback and recovery must not overlap: "+actions+" "+portalButton+" "+managerStatus);
                }
                if(sidebar && width==600 && height==400) {
                    var managerStatus=findAbsolute(layout,"manager_status",0,0);
                    var portalButton=findAbsolute(layout,"manager_portals",0,0);
                    if(resultsBounds.rowSpan()<56 || !contains(sidebarScroll,resultsBounds) || !contains(sidebarScroll,actions) || !contains(sidebarScroll,managerStatus) || managerStatus.rowSpan()<20
                            || portal && (!contains(sidebarScroll,portalButton) || portalButton.rowSpan()<20)
                            || overlaps(actions,managerStatus) || portal && (overlaps(actions,portalButton) || overlaps(portalButton,managerStatus)))
                        throw new AssertionError("Navigation feedback and recovery must fit at 600x400 without scrolling or overlap: "+sidebarScroll+" "+actions+" "+portalButton+" "+managerStatus);
                }
                int fixedColumnWidth=0,flexColumns=0;
                for(Object raw:(List<?>)findBox(layout,"results").node().props().get("columns")) {
                    int columnWidth=((Number)((Map<?,?>)raw).get("width")).intValue();
                    if(columnWidth>0)fixedColumnWidth+=columnWidth;else flexColumns++;
                }
                if(flexColumns<1 || fixedColumnWidth+flexColumns>resultsBounds.columnSpan())
                    throw new AssertionError("Sidebar columns must fit available table width");
                var help=findAbsolute(layout,"help_panel",0,0);
                var close=findAbsolute(layout,"help_close",0,0);
                var controls=findAbsolute(layout,"map_controls",0,0);
                if(sidebar && overlaps(sidebarBounds,controls))
                    throw new AssertionError("Waypoint sidebar must not overlap map controls: "+sidebarBounds+" "+controls);
                var status=findAbsolute(layout,"status_bar",0,0);
                var statusText=findAbsolute(layout,"status",0,0);
                if(sidebar && overlaps(sidebarBounds,status))
                    throw new AssertionError("Waypoint sidebar must not overlap the map status bar: "+sidebarBounds+" "+status);
                if(!contains(status,statusText) || statusText.column()<status.column()+8
                        || statusText.column()+statusText.columnSpan()>status.column()+status.columnSpan()-8)
                    throw new AssertionError("Map status text must respect its background and padding: "+statusText+" in "+status);
                if(!contains(new dev.fallacy.lib.ui.api.GridRect(0,0,width,height),help) || !contains(help,close)
                        || overlaps(help,controls) || overlaps(help,status))throw new AssertionError("Help must fit and keep its close control clear: "+width+" "+help+" "+close);
                var follow=findAbsolute(layout,"follow",0,0);
                var layerControls=findAbsolute(layout,"layer_controls",0,0);
                if(!contains(controls,follow) || follow.columnSpan()<132)
                    throw new AssertionError("Follow controls must fit their parent: "+controls);
                if(layers && (layerControls==null || !contains(controls,layerControls)))
                    throw new AssertionError("Visible layer controls must fit their parent: "+controls);
                if(layers) {
                    var layerStatus=findAbsolute(layout,"layer_status",0,0);
                    var buttons=findAbsolute(layout,"layer_buttons",0,0);
                    if(!contains(layerControls,layerStatus) || !contains(layerControls,buttons))
                        throw new AssertionError("Layer status and buttons must fit their parent: "+layerControls);
                    for(String id:List.of("layer_up","layer_down","follow_layer")) {
                        var button=findAbsolute(layout,id,0,0);
                        if(!contains(buttons,button) || button.columnSpan()<28 || button.rowSpan()<22)
                            throw new AssertionError("Layer button clipped: "+id+" "+button);
                    }
                }
                int top=layers?layerControls.row():follow.row();
                if(controls.row()!=top || controls.row()+controls.rowSpan()!=follow.row()+follow.rowSpan())
                    throw new AssertionError("Collapsed controls must not reserve pointer-blocking space: "+controls);
            }
            if(document.id().equals("yangworldmap:waypoints") || document.id().equals("yangworldmap:settings")) {
                for(int width:List.of(280,304,411)) for(int height:List.of(170,210)) {
                    var layout=dev.fallacy.lib.ui.layout.LayoutEngine.layout(document.root(),width,height,
                            type->Widgets.require(type).layoutKind(),type->Widgets.require(type).acceptsAllocatedSize());
                    checkActionBounds(layout);
                    if(document.id().equals("yangworldmap:waypoints")) {
                        var table=findBox(layout,"table");
                        var columns=(List<?>)table.node().props().get("columns");
                        int fixed=0,flexible=0;
                        for(Object raw:columns) {
                            int columnWidth=((Number)((Map<?,?>)raw).get("width")).intValue();
                            if(columnWidth>0)fixed+=columnWidth;else flexible++;
                        }
                        int available=table.grid().columnSpan();
                        if(flexible==0 || fixed+flexible>available || (available-fixed)/flexible<60)
                            throw new AssertionError("Waypoint table must retain readable flexible columns without overflow: "+available);
                        if(!Boolean.FALSE.equals(table.node().props().get("resizableColumns")))
                            throw new AssertionError("Fixed dragged column widths must not defeat responsive waypoint columns");
                    }
                }
            }
            if(document.id().equals("yangworldmap:hud_editor")) {
                if(!document.viewportSized()||!document.window().fillHost()||document.window().draggable()||document.window().resizable()||document.window().drawBackground()||document.window().chrome()!=dev.fallacy.lib.ui.api.WindowOptions.Chrome.NONE)
                    throw new AssertionError("HUD editor must be a frameless, transparent full-host canvas");
                for(int[] size:List.of(new int[]{320,200},new int[]{320,240},new int[]{854,480},new int[]{1920,1080})) {
                    var layout=dev.fallacy.lib.ui.layout.LayoutEngine.layout(document.root(),size[0],size[1],
                            type->Widgets.require(type).layoutKind(),type->Widgets.require(type).acceptsAllocatedSize());
                    checkActionBounds(layout);
                    var previewRect=findAbsolute(layout,"preview",0,0);
                    if(previewRect==null||!previewRect.equals(new dev.fallacy.lib.ui.api.GridRect(0,0,size[0],size[1])))
                        throw new AssertionError("HUD preview must map 1:1 to the screen at "+size[0]+"x"+size[1]+": "+previewRect);
                    var controls=findAbsolute(layout,"controls",0,0);
                    if(controls==null||controls.column()<0||controls.column()+controls.columnSpan()>size[0]||controls.row()<0||controls.row()+controls.rowSpan()>size[1])
                        throw new AssertionError("HUD editor controls must stay on screen at "+size[0]+"x"+size[1]+": "+controls);
                }
            }
            if(document.id().equals("yangworldmap:exploration")) {
                var exportDoc = document.withRoot(projectExplorationPage(document.root(), "export"));
                for(int[] size:List.of(new int[]{360,170},new int[]{420,224},new int[]{427,220})) {
                    for (var doc : List.of(document, exportDoc)) {
                        var layout=dev.fallacy.lib.ui.layout.LayoutEngine.layout(doc.root(),size[0],size[1],
                                type->Widgets.require(type).layoutKind(),type->Widgets.require(type).acceptsAllocatedSize());
                        checkActionBounds(layout);
                    }
                }
            }
            if(document.id().equals("yangworldmap:profiles")) {
                for(int[] size:List.of(new int[]{320,180},new int[]{420,214},new int[]{427,220})) {
                    var layout=dev.fallacy.lib.ui.layout.LayoutEngine.layout(document.root(),size[0],size[1],
                            type->Widgets.require(type).layoutKind(),type->Widgets.require(type).acceptsAllocatedSize());
                    checkActionBounds(layout);
                }
            }
            if(document.id().equals("yangworldmap:waypoint_editor")) {
                for(int[] size:List.of(new int[]{320,170},new int[]{320,224},new int[]{427,220})) {
                    var layout=dev.fallacy.lib.ui.layout.LayoutEngine.layout(document.root(),size[0],size[1],
                            type->Widgets.require(type).layoutKind(),type->Widgets.require(type).acceptsAllocatedSize());
                    checkActionBounds(layout);
                }
            }
            if(document.id().equals("yangworldmap:policy")) {
                for(int[] size:List.of(new int[]{340,180},new int[]{420,230},new int[]{427,220})) {
                    var layout=dev.fallacy.lib.ui.layout.LayoutEngine.layout(document.root(),size[0],size[1],
                            type->Widgets.require(type).layoutKind(),type->Widgets.require(type).acceptsAllocatedSize());
                    checkActionBounds(layout);
                }
            }
            if(document.id().equals("yangworldmap:settings_preset_preview")) {
                for(int[] size:List.of(new int[]{340,170},new int[]{420,214},new int[]{427,220})) {
                    var layout=dev.fallacy.lib.ui.layout.LayoutEngine.layout(document.root(),size[0],size[1],
                            type->Widgets.require(type).layoutKind(),type->Widgets.require(type).acceptsAllocatedSize());
                    checkActionBounds(layout);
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
            Path langPath = Path.of("src/main/resources/assets/yangworldmap/lang/"+locale+".json");
            String rawLang = Files.readString(langPath);
            Set<String> langKeys = new HashSet<>();
            try(var reader = new com.google.gson.stream.JsonReader(new java.io.StringReader(rawLang))) {
                reader.beginObject();
                while(reader.hasNext()) {
                    String k = reader.nextName();
                    if(!langKeys.add(k)) throw new AssertionError(locale+" contains duplicate key: "+k);
                    reader.skipValue();
                }
                reader.endObject();
            }
            var language=JsonParser.parseString(rawLang).getAsJsonObject();
            List<String> missing=settings.keySet().stream().filter(k->!language.has("yangworldmap.setting."+k)).toList();
            if(!missing.isEmpty())throw new IllegalStateException(locale+" missing setting labels: "+missing);
        }
        System.out.println("YangWorldMap: "+seen.size()+" resource layouts and "+UiDocuments.defaults().size()+" Java defaults validated without a graphics context.");
    }
    private static dev.fallacy.lib.ui.api.GridRect findCanvas(dev.fallacy.lib.ui.layout.LayoutBox box,int x,int y) {
        return findAbsolute(box,"canvas",x,y);
    }
    /** Absolute rectangle of a node; layout boxes are relative to their parent. */
    private static dev.fallacy.lib.ui.api.GridRect findAbsolute(dev.fallacy.lib.ui.layout.LayoutBox box,String id,int x,int y) {
        x+=box.grid().column();y+=box.grid().row();
        if(box.node().id().equals(id))return new dev.fallacy.lib.ui.api.GridRect(x,y,box.grid().columnSpan(),box.grid().rowSpan());
        for(var child:box.children()){var found=findAbsolute(child,id,x,y);if(found!=null)return found;}
        return null;
    }
    private static dev.fallacy.lib.ui.api.UiNode projectExplorationPage(dev.fallacy.lib.ui.api.UiNode node, String activePage) {
        if ("point_row".equals(node.id())) {
            var bindings = new HashMap<>(node.bindingRefs()); bindings.remove("collapsed");
            boolean show = Set.of("measure", "route", "portal").contains(activePage);
            node = node.withBindingRefs(bindings).withProperty("collapsed", !show);
        }
        if (node.id().startsWith("page_")) {
            String page = node.id().substring("page_".length());
            var bindings = new HashMap<>(node.bindingRefs()); bindings.remove("collapsed");
            node = node.withBindingRefs(bindings).withProperty("collapsed", !page.equals(activePage));
        }
        return node.withChildren(node.children().stream().map(child -> projectExplorationPage(child, activePage)).toList());
    }
    private static dev.fallacy.lib.ui.api.UiNode projectMapVisibility(dev.fallacy.lib.ui.api.UiNode node,boolean visible,boolean iso,boolean layers,boolean portal) {
        if(node.id().equals("sidebar_panel")) {
            var bindings=new HashMap<>(node.bindingRefs());bindings.remove("visible");
            node=node.withBindingRefs(bindings).withProperty("visible",visible);
        }
        if(node.id().equals("rotate_left") || node.id().equals("rotate_right")) {
            var bindings=new HashMap<>(node.bindingRefs());bindings.remove("visible");bindings.remove("collapsed");
            node=node.withBindingRefs(bindings).withProperty("visible",iso).withProperty("collapsed",!iso);
        }
        if(node.id().equals("layer_controls")) {
            var bindings=new HashMap<>(node.bindingRefs());bindings.remove("visible");bindings.remove("collapsed");
            node=node.withBindingRefs(bindings).withProperty("visible",layers).withProperty("collapsed",!layers);
        }
        if(node.id().equals("help_panel")) {
            var bindings=new HashMap<>(node.bindingRefs());bindings.remove("visible");
            node=node.withBindingRefs(bindings).withProperty("visible",true);
        }
        if(node.id().equals("manager_portals")) {
            var bindings=new HashMap<>(node.bindingRefs());bindings.remove("collapsed");
            node=node.withBindingRefs(bindings).withProperty("collapsed",!portal);
        }
        return node.withChildren(node.children().stream().map(child->projectMapVisibility(child,visible,iso,layers,portal)).toList());
    }
    private static boolean contains(dev.fallacy.lib.ui.api.GridRect outer,dev.fallacy.lib.ui.api.GridRect inner) {
        return inner.column()>=outer.column() && inner.row()>=outer.row()
                && inner.column()+inner.columnSpan()<=outer.column()+outer.columnSpan() && inner.row()+inner.rowSpan()<=outer.row()+outer.rowSpan();
    }
    private static boolean overlaps(dev.fallacy.lib.ui.api.GridRect a,dev.fallacy.lib.ui.api.GridRect b) {
        return a.column()<b.column()+b.columnSpan() && b.column()<a.column()+a.columnSpan()
                && a.row()<b.row()+b.rowSpan() && b.row()<a.row()+a.rowSpan();
    }
    private static void checkActionBounds(dev.fallacy.lib.ui.layout.LayoutBox box) {
        var bounds=new dev.fallacy.lib.ui.api.GridRect(0,0,box.grid().columnSpan(),box.grid().rowSpan());
        for(var child:box.children()) {
            if((child.node().type().equals("fallacy:button") || child.node().type().equals("fallacy:dropdown") || child.node().type().equals("fallacy:text_field") || child.node().type().equals("fallacy:toggle"))
                    && !contains(bounds,child.grid()))throw new AssertionError("Control clipped by "+box.node().id()+": "+child.node().id()+" "+child.grid()+" in "+bounds);
            checkActionBounds(child);
        }
    }
    private static dev.fallacy.lib.ui.layout.LayoutBox findBox(dev.fallacy.lib.ui.layout.LayoutBox box,String id) {
        if(box.node().id().equals(id))return box;
        for(var child:box.children()){var found=findBox(child,id);if(found!=null)return found;}
        return null;
    }
}
