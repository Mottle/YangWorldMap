package moe.liar.yangworldmap.client.ui;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import dev.fallacy.lib.ui.client.ClientUi;
import dev.fallacy.lib.ui.api.UiDocument;
import dev.fallacy.lib.ui.binding.BindingContext;
import dev.fallacy.lib.ui.binding.BindingSchema;
import dev.fallacy.lib.ui.binding.MutableValue;
import dev.fallacy.lib.ui.binding.ItemSource;
import dev.fallacy.lib.ui.binding.TreeSource;
import dev.fallacy.lib.ui.api.UiNode;
import dev.fallacy.lib.ui.event.RegisterUiEvent;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.render.MapViewState;
import moe.liar.yangworldmap.client.render.MapWidgets;
import moe.liar.yangworldmap.client.exploration.ExplorationUi;
import moe.liar.yangworldmap.core.Coordinates;
import moe.liar.yangworldmap.core.Waypoint;
import net.minecraft.network.chat.Component;

/** Client UI entry point. All UI calls and service access occur on the client thread. */
public final class MapUi {
    private static final String MAP = "yangworldmap:world_map";
    private static final MapViewState STATE = new MapViewState();
    private static final MapHud HUD = new MapHud(STATE);
    private static final com.google.gson.Gson PRETTY_GSON = new com.google.gson.GsonBuilder().setPrettyPrinting().create();
    private static final BindingSchema MAP_SCHEMA = mapSchema();
    private static BindingSchema mapSchema() {
        var builder = BindingSchema.builder()
            .value("status", String.class, false).value("admin", Boolean.class, false)
            .value("dimension", String.class, true).value("search", String.class, true)
            .value("sidebar", Boolean.class, false).value("help", Boolean.class, false).value("helpText", String.class, false)
            .value("modeSwitchEnabled",Boolean.class,false).value("mode",String.class,true)
            .value("isometric",Boolean.class,false).value("layersVisible",Boolean.class,false)
            .value("layersHidden",Boolean.class,false)
            .value("layerStatus",String.class,false).value("followStatus",String.class,false)
            .value("group",String.class,true).value("groupOptions",java.util.List.class,false)
            .value("quickWaypointsText",String.class,false).value("quickWaypointsTip",String.class,false)
            .value("quickRadarText",String.class,false).value("quickRadarTip",String.class,false)
            .value("quickGridText",String.class,false).value("quickGridTip",String.class,false)
            .value("quickLightingText",String.class,false).value("quickLightingTip",String.class,false)
            .action("follow").action("menu").action("searchCommit").action("rotateLeft").action("rotateRight")
            .action("layerUp").action("layerDown").action("followLayer").action("help")
            .action("selectResult").action("editResult").action("targetResult").action("sidebar")
            .action("closeMap").action("toggleWaypoints").action("toggleRadar").action("toggleGrid")
            .action("toggleLighting").action("openSettings");
        WaypointManagerUi.SCHEMA.values().values().forEach(v -> builder.value("wp_"+v.id(),v.type(),v.writable()));
        WaypointManagerUi.SCHEMA.actions().keySet().forEach(id -> builder.action("wp_"+id));
        WaypointManagerUi.SCHEMA.collections().values().forEach(builder::collection);
        return builder.build();
    }
    private MapUi() {}
    /** The view model shared by every map window; development drivers in this package steer it directly. */
    static MapViewState viewState() { return STATE; }
    static dev.fallacy.lib.ui.client.WindowHostScreen openDocument(String id, BindingContext bindings) {
        var doc = dev.fallacy.lib.ui.document.UiDocuments.resolve(id);
        if ("yangworldmap:settings_preset_preview".equals(id)) doc = doc.withRoot(SettingsUi.configure(doc.root()));
        var screen = ClientUi.open(FallacyContextMenuBinder.prepare(doc, bindings), bindings);
        if (screen != null) screen.pauseGame(false);
        return screen;
    }

    public static void register(RegisterUiEvent event) {
        MapWidgets.register(event);
        WaypointEditor.register(event);
        WaypointManagerUi.register(event);
        SettingsUi.register(event);
        ProfilesUi.register(event);
        HudEditorUi.register(event);
        PolicyUi.register(event);
        SharedPreviewUi.register(event);
        ExplorationUi.register(event);
        event.registerDefinition(mapDocument(), MAP_SCHEMA);
        event.registerPreview(MAP, () -> mapBindings(false));
        HUD.register(event);
    }

    private static Component text(String key) { return Component.translatable("yangworldmap.ui." + key); }
    private static UiDocument mapDocument() { return BundledLayouts.load("world_map"); }
    private static final class MapScreenState {
        boolean previewSidebar;
        String dimension;
        String search = "";
        String message = "";
        String group = "";
        long messageExpiresAt;
        boolean hasMessageExpiry;
        Object selectionView;

        MapScreenState(String initialDimension) {
            this.dimension = initialDimension;
        }

        void setMessage(String text) {
            message = java.util.Objects.toString(text, "");
            hasMessageExpiry = !message.isEmpty();
            if (hasMessageExpiry) messageExpiresAt = System.nanoTime() + 4_000_000_000L;
        }

        String activeMessage() {
            if (!message.isEmpty()) {
                if (hasMessageExpiry && System.nanoTime() - messageExpiresAt >= 0) {
                    message = "";
                    hasMessageExpiry = false;
                } else {
                    return message;
                }
            }
            return null;
        }
    }

    private static BindingContext mapBindings(boolean live) {
        MapViewState view = live ? STATE : new MapViewState();
        MapScreenState uiState = new MapScreenState(
                live && STATE.dimension != null ? STATE.dimension : live ? MapClient.get().dimension() : "minecraft:overworld");
        if(live) { STATE.selectedWaypoint=null; STATE.hoveredWaypointId=null; if (STATE.showHelp) STATE.sidebarOpen = false; }
        BindingContext manager=WaypointManagerUi.bindings(live, MapUi::openDocument,
                moe.liar.yangworldmap.client.platform.UiWindows::closeActive,
                MapUi::editWaypoint, () -> ExplorationUi.openPortals(STATE), () -> {
                    if(live) { STATE.selectedWaypoint=null; STATE.hoveredWaypointId=null; FallacyTableView.select(uiState.selectionView,"results",null); }
                }, true);
        @SuppressWarnings("unchecked") ItemSource<Waypoint> results=(ItemSource<Waypoint>)manager.source("waypoint_rows");
        @SuppressWarnings("unchecked") TreeSource<String> managerGroups=(TreeSource<String>)manager.treeSource("waypoint_groups");
        if(live) STATE.canvasSelection=(point,ui) -> {
            var current=net.minecraft.client.Minecraft.getInstance().gui.screen();
            if(!(current instanceof dev.fallacy.lib.ui.client.WindowHostScreen host) || host.window(MAP)==null || host.window(MAP).view()!=ui) return;
            uiState.selectionView=ui;
            var client=MapClient.get();
            boolean personal=point!=null && point.deletedAt==0 && client!=null && client.waypoints().contains(point);
            if(!personal) {
                manager.invoke("clear",new dev.fallacy.lib.ui.binding.ActionContext(ui,"canvas","select",null,null));
                STATE.selectedWaypoint=point;
                return;
            }
            results.version();
            if(results.items().stream().noneMatch(p -> java.util.Objects.equals(p.id,point.id))) {
                if(manager.read("inTrash",Boolean.class)) manager.invoke("trash",new dev.fallacy.lib.ui.binding.ActionContext(ui,"canvas","select",null,null));
                uiState.search=""; manager.write("query",""); uiState.group="";
                manager.invoke("selectGroup",new dev.fallacy.lib.ui.binding.ActionContext(ui,"groups","select",WaypointManagerUi.ALL_GROUPS,null));
            }
            manager.invoke("selectSingle",new dev.fallacy.lib.ui.binding.ActionContext(ui,"canvas","select",point.id,null));
            STATE.selectedWaypoint=point;
            FallacyTableView.select(ui,"results",point.id);
            FallacyTableView.scrollToKey(ui,"results",point.id,results);
        };
        java.util.function.BiConsumer<Waypoint,Object> select=(p,ui) -> {
            uiState.selectionView=ui;
            manager.invoke("select",new dev.fallacy.lib.ui.binding.ActionContext(ui,"results","select",p.id,null));
            if(p.deletedAt==0 && !WaypointManagerUi.controlDown()) { STATE.setDimension(p.dimension); STATE.selectedWaypoint=p; STATE.center(p.x,p.z); }
            else if(p.deletedAt!=0) STATE.selectedWaypoint=null;
            FallacyTableView.select(ui,"results",p.id);
        };
        FallacyTableView.HoverRows hoverRows=new FallacyTableView.HoverRows();
        var builder=BindingContext.builder(MAP_SCHEMA).service(MapViewState.class, view).source("waypoint_rows",Waypoint.class,results)
                .treeSource("waypoint_groups",String.class,managerGroups);
        addManagerBindings(builder,manager);
        return builder
                .listener("root", dev.fallacy.lib.ui.event.UiEventType.KEY_DOWN, e -> {
                    if(!live) return;
                    String focused=e.view().focusedNodeId();
                    boolean textFocus="search".equals(focused);
                    if(e.original().isEscape()) {
                        String activeDim = STATE.dimension != null ? STATE.dimension : MapClient.get().dimension();
                        if(textFocus) e.view().requestFocus("canvas");
                        else if(STATE.showHelp) dismissHelp();
                        else if(STATE.hasChunkSelection(activeDim)) STATE.clearChunkSelection();
                        else if (STATE.sidebarOpen) setSidebarOpen(false);
                        else return;
                        e.preventDefault();
                    } else if(!textFocus && !e.view().popups().blocksInput() && moe.liar.yangworldmap.client.MapKeys.matches("map",e.original())) {
                        moe.liar.yangworldmap.client.platform.UiWindows.closeActive();
                        e.preventDefault();
                    } else if(!textFocus && !e.view().popups().blocksInput() && moe.liar.yangworldmap.client.MapKeys.matches("manager",e.original())) {
                        setSidebarOpen(!STATE.sidebarOpen);
                        e.preventDefault();
                    } else if(!textFocus && !"canvas".equals(focused) && !e.view().popups().blocksInput()
                            && MapWidgets.handleCanvasKey(e.view(), e.original(), STATE)) {
                        e.preventDefault();
                    }
                })
                .listener("canvas", dev.fallacy.lib.ui.event.UiEventType.KEY_DOWN, e -> { if(live && moe.liar.yangworldmap.client.MapKeys.matchesWithControl("jump", e.original())) { e.view().requestFocus("search"); e.preventDefault(); } })
                .listener("results", dev.fallacy.lib.ui.event.UiEventType.POINTER_MOVE, e -> { if(live) STATE.hoveredWaypointId=FallacyTableView.rowAt(e.view(),"results",e.x(),e.y(),results,hoverRows); })
                .listener("results", dev.fallacy.lib.ui.event.UiEventType.POINTER_LEAVE, e -> { if(live) STATE.hoveredWaypointId=null; })
                .value("status", String.class, () -> {
                    MapClient c = live ? MapClient.get() : null;
                    if (c == null) return "Preview";
                    String profile = c.enabled("privacy.hideServerName") ? "" : c.profile() == null ? "?" : c.profile().name;
                    String instance = c.instance() == null ? "?" : c.instance().name;
                    String activeMsg = uiState.activeMessage();
                    if (activeMsg != null) return activeMsg;
                    String cursor = STATE.status;
                    if (!cursor.isEmpty()) return cursor;
                    return profile.isEmpty() ? instance : profile + " / " + instance;
                })
                .value("admin", Boolean.class, () -> live && MapClient.get().administrator())
                .value("dimension",String.class,MutableValue.of(() -> live && STATE.dimension != null ? STATE.dimension : uiState.dimension,v -> { uiState.dimension=v; if(live && v!=null) { STATE.setDimension(v); uiState.setMessage(""); } }))
                .value("search",String.class,MutableValue.of(() -> uiState.search,v -> {
                    uiState.search=java.util.Objects.toString(v,"");manager.write("query",uiState.search);
                    // Typing a place name reveals the results; coordinates (and partial coordinates) wait for commit.
                    boolean coordInput = uiState.search.trim().matches("[-+]?\\d+([.,\\s]+[-+]?\\d*)*");
                    if(live && !uiState.search.isBlank() && !coordInput && Coordinates.parse(uiState.search).isEmpty()) { setSidebarOpen(true); }
                }))
                .value("sidebar",Boolean.class,() -> live ? STATE.sidebarOpen : uiState.previewSidebar)
                .value("modeSwitchEnabled",Boolean.class,()->!view.isometric)
                .value("mode",String.class,MutableValue.of(() -> { if(live) { view.synchronize(); view.setIsometric(view.isometric); } return view.isometric ? "isometric" : view.mode; }, v -> {
                    if(v==null) return;
                    if(!live) { view.isometric="isometric".equals(v); if(!view.isometric) view.mode=v; return; }
                    if("isometric".equals(v)) {
                        String reason=STATE.isometricDisabledReason();
                        if(!reason.isEmpty()) { uiState.setMessage(reason); return; }
                        STATE.setIsometric(true);
                    } else if(java.util.Set.of("auto","surface","cave").contains(v)) {
                        var isoPolicy=MapClient.get().settings().effective("worldmap.isometric",MapClient.get().instanceId(),STATE.dimension==null?MapClient.get().dimension():STATE.dimension);
                        if(STATE.isometric && isoPolicy.locked() && Boolean.TRUE.equals(isoPolicy.value())) { uiState.setMessage(text("setting_locked").getString()); return; }
                        if (!STATE.setMode(v)) { uiState.setMessage(text("setting_locked").getString()); return; }
                        STATE.setIsometric(false);
                        if(STATE.isometric) { uiState.setMessage(text("setting_locked").getString()); return; }
                    } else return;
                    uiState.setMessage("");
                }))
                .value("isometric",Boolean.class,()->view.isometric)
                .value("layersVisible",Boolean.class,()->!view.isometric&&!"surface".equals(view.mode))
                .value("layersHidden",Boolean.class,()->view.isometric||"surface".equals(view.mode))
                .value("followStatus",String.class,()->text(view.following?"following_player":"free_browsing").getString())
                .value("layerStatus",String.class,()->layerStatus(view,live))
                .value("help",Boolean.class,() -> view.showHelp)
                .value("helpText",String.class,() -> !live ? "Help" : text("help_intro").getString()
                        + "\n\n[" + text("help_canvas_keys").getString() + "]\n"
                        + java.util.stream.Stream.of("map","create","follow","help","rotate_left","rotate_right","layer_up","layer_down","zoom_in","zoom_out","pan_left","pan_right","pan_up","pan_down","names")
                                .map(k -> Component.translatable("key.yangworldmap."+k).getString()+": "+moe.liar.yangworldmap.client.MapKeys.get(k).getTranslatedKeyMessage().getString()).collect(java.util.stream.Collectors.joining("\n"))
                        + "\n" + Component.translatable("yangworldmap.ui.help_jump_ctrl",moe.liar.yangworldmap.client.MapKeys.get("jump").getTranslatedKeyMessage()).getString()
                        + "\n\n[" + text("help_hud_keys").getString() + "]\n"
                        + java.util.stream.Stream.of("manager","enlarge","range_up","range_down","hide","mode","preset","instant","layout")
                                .map(k -> Component.translatable("key.yangworldmap."+k).getString()+": "+moe.liar.yangworldmap.client.MapKeys.get(k).getTranslatedKeyMessage().getString()).collect(java.util.stream.Collectors.joining("\n")))
                .action("selectResult",a -> {if(!live)return;String id=java.util.Objects.toString(a.value(),"");results.items().stream().filter(p->java.util.Objects.equals(p.id,id)).findFirst().ifPresent(p -> select.accept(p,a.view()));})
                .action("targetResult",a -> {if(live) manager.invoke("navigate",a);})
                .action("editResult",a -> {if(live) manager.invoke("edit",a);})
                .value("group",String.class,MutableValue.of(() -> uiState.group.isEmpty()?"\u0001all":uiState.group,v -> {
                    uiState.group="\u0001all".equals(v)?"":java.util.Objects.toString(v,"");
                    manager.invoke("selectGroup",new dev.fallacy.lib.ui.binding.ActionContext(null,"groups","select",uiState.group.isEmpty()?WaypointManagerUi.ALL_GROUPS:uiState.group,null));
                }))
                .value("groupOptions",java.util.List.class,()->managerGroups.roots().stream().map(g->java.util.Map.of(
                        "value",g.equals(WaypointManagerUi.ALL_GROUPS)?"\u0001all":g,"label",managerGroups.field(g,"label"))).toList())
                .action("menu",a -> { if(live && a.value() instanceof java.util.Map<?,?> chosen) menu(java.util.Objects.toString(chosen.get("id"),"")); })
                .action("searchCommit",a -> {
                    if(!live || uiState.search.isBlank()) return;
                    var position=Coordinates.parse(uiState.search);
                    if(position.isPresent()) { var p=position.get(); if(p.dimension()!=null) STATE.setDimension(p.dimension()); STATE.center(p.x(),p.z()); uiState.setMessage(""); if(a.view() instanceof dev.fallacy.lib.ui.runtime.UiView v) v.requestFocus("canvas"); return; }
                    if(uiState.search.trim().matches("[-+]?\\d+([.,\\s]+[-+]?\\d*)*") && results.items().isEmpty()) { uiState.setMessage(text("invalid_coordinates").getString()); return; }
                    setSidebarOpen(true);
                    results.items().stream().findFirst().ifPresent(p -> select.accept(p,a.view()));
                    FallacyTableView.scrollToStart(a.view(),"results");
                })
                .action("sidebar",a -> { if(live) { setSidebarOpen(!STATE.sidebarOpen); } else uiState.previewSidebar=!uiState.previewSidebar; })
                .action("closeMap",a -> {if(live)closeMap();})
                .action("follow", a -> { if (live) { STATE.followPlayer(); uiState.setMessage(""); } })
                .action("rotateLeft",a -> { if(live && STATE.isometric) STATE.rotate(-1); })
                .action("rotateRight",a -> { if(live && STATE.isometric) STATE.rotate(1); })
                .action("layerUp",a -> { if(live) STATE.stepLayer(1); })
                .action("layerDown",a -> { if(live) STATE.stepLayer(-1); })
                .action("followLayer",a -> { if(live) STATE.followHeight(); })
                .action("help",a -> {if(live) toggleHelp(); else view.showHelp=!view.showHelp;})
                .value("quickWaypointsText",String.class,() -> view.showWaypoints ? "⚑" : "⚐")
                .value("quickWaypointsTip",String.class,() -> quickTip("quick_waypoints", view.showWaypoints))
                .value("quickRadarText",String.class,() -> view.showRadar ? "◎" : "○")
                .value("quickRadarTip",String.class,() -> quickTip("quick_radar", view.showRadar))
                .value("quickGridText",String.class,() -> gridActive(view, live) ? "#" : "□")
                .value("quickGridTip",String.class,() -> quickTip("quick_grid", gridActive(view, live)))
                .value("quickLightingText",String.class,() -> lightingActive(view, live) ? "☀" : "☾")
                .value("quickLightingTip",String.class,() -> quickTip("quick_lighting", lightingActive(view, live)))
                .action("toggleWaypoints",a -> { if(live) view.showWaypoints = !view.showWaypoints; })
                .action("toggleRadar",a -> { if(live) view.showRadar = !view.showRadar; })
                .action("toggleGrid",a -> {
                    if(!live) return;
                    if (saveQuickBool("worldmap.chunkGrid", !gridActive(view, true), activeDim(view), uiState::setMessage)) {
                        view.chunkGrid = false;
                    }
                })
                .action("toggleLighting",a -> {
                    if(!live) return;
                    saveQuickBool("worldmap.lighting", !lightingActive(view, true), activeDim(view), uiState::setMessage);
                })
                .action("openSettings",a -> { if(live) openSettings(); }).build();
    }
    private static String activeDim(MapViewState view) {
        MapClient c = MapClient.get();
        return view.dimension != null ? view.dimension : c.dimension();
    }
    private static boolean gridActive(MapViewState view, boolean live) {
        return view.chunkGrid || (live && MapClient.get().settings().bool("worldmap.chunkGrid", MapClient.get().instanceId(), activeDim(view)));
    }
    private static boolean lightingActive(MapViewState view, boolean live) {
        return !live || MapClient.get().settings().bool("worldmap.lighting", MapClient.get().instanceId(), activeDim(view));
    }
    private static String quickTip(String key, boolean active) {
        return Component.translatable("yangworldmap.ui." + key, UiLabels.choice(active ? "on" : "off")).getString();
    }
    private static boolean saveQuickBool(String key, boolean value, String dim, java.util.function.Consumer<String> setMessage) {
        MapClient c = MapClient.get();
        if (c.settings().effective(key, c.instanceId(), dim).locked()) {
            setMessage.accept(text("setting_locked").getString());
            return false;
        }
        if (c.settings().isReadOnly()) {
            setMessage.accept(text("save_failed").getString());
            return false;
        }
        try {
            c.settings().saveEdit(c.instanceId(), c.instanceId(), dim, key, value, false);
            return true;
        } catch (RuntimeException ex) {
            setMessage.accept(text("save_failed").getString());
            return false;
        }
    }
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void addManagerBindings(BindingContext.Builder builder, BindingContext manager) {
        WaypointManagerUi.SCHEMA.values().values().forEach(v -> {
            Class type=v.type(); String id=v.id();
            if(v.writable()) builder.value("wp_"+id,type,MutableValue.of(() -> manager.read(id,type), value -> manager.write(id,value)));
            else builder.value("wp_"+id,type,() -> manager.read(id,type));
        });
        WaypointManagerUi.SCHEMA.actions().keySet().forEach(id -> builder.action("wp_"+id,a -> manager.invoke(id,a)));
    }
    private static String layerStatus(MapViewState view, boolean live) {
        MapClient c=live?MapClient.get():null;
        if(c==null || view.displayedLayer()<0) return "";
        var metadata=view.dimensionMetadata(); if(metadata==null) return "";
        String d=view.dimension==null?c.dimension():view.dimension;
        int height=c.settings().integer("cave.layerHeight",c.instanceId(),d);
        int low=Math.max(metadata.minY()+view.layer*height,c.settings().integer("cave.minY",c.instanceId(),d));
        int high=Math.min(Math.min(metadata.maxY(),c.settings().integer("cave.maxY",c.instanceId(),d)),metadata.minY()+(view.layer+1)*height-1);
        boolean following=java.util.Objects.equals(d,c.dimension()) && !c.fixedLayer();
        return Component.translatable("yangworldmap.ui.cave_layer_status",low,high,text(following?"layer_following":"layer_fixed")).getString();
    }
    public static String convertedCoordinates(MapClient c, Coordinates.Position p) {
        String target = moe.liar.yangworldmap.core.MapProjection.counterpartDimension(p.dimension());
        if (target == null) return "";
        String label = UiLabels.dimension(target);
        var metadata = c.terrain().dimensionMetadata(target);
        if (metadata == null) return label + ": ?";
        double factor = c.coordinateScale() / metadata.coordinateScale();
        return label + ": " + String.format(java.util.Locale.ROOT, "%d, %d",
                (long) Math.floor(p.x() * factor), (long) Math.floor(p.z() * factor));
    }
    static String hudInformation() { return MapHud.information(MapClient.get()); }
    /** Entries of the map's "more" menu. Built when the map opens, so admin-only rows follow the connection. */
    private static java.util.List<java.util.Map<String,Object>> menuItems(MapClient client) {
        var items=new java.util.ArrayList<java.util.Map<String,Object>>();
        items.add(java.util.Map.of("id","fit_explored","label",text("fit_explored").getString()));
        items.add(java.util.Map.of("id","profiles","label",text("profiles").getString()));
        items.add(java.util.Map.of("id","tools","label",text("tools").getString()));
        items.add(java.util.Map.of("id","settings","label",text("settings").getString()));
        if(client!=null && client.administrator()) items.add(java.util.Map.of("id","policy","label",text("policy").getString()));
        items.add(java.util.Map.of("separator",true));
        items.add(java.util.Map.of("id","help","label",text("shortcuts").getString()));
        return items;
    }
    private static void menu(String id) {
        switch(id) {
            case "fit_explored" -> {
                MapClient c = MapClient.get();
                if (c != null && c.active()) {
                    String instId = c.instanceId();
                    String dim = STATE.dimension == null ? c.dimension() : STATE.dimension;
                    int layer = STATE.displayedLayer();
                    c.terrain().recordedHorizontalBoundsAsync(dim, layer).whenComplete((bounds, err) -> net.minecraft.client.Minecraft.getInstance().execute(() -> {
                        MapClient current = MapClient.getIfInitialized();
                        String activeDim = STATE.dimension == null ? (current == null ? null : current.dimension()) : STATE.dimension;
                        if (current == null || !current.active() || !java.util.Objects.equals(instId, current.instanceId())
                                || !java.util.Objects.equals(dim, activeDim) || layer != STATE.displayedLayer()) {
                            return;
                        }
                        if (err != null || bounds == null) c.notify("yangworldmap.ui.exploration.no_explored_bounds", "", "info");
                        else STATE.fitBounds(bounds[0], bounds[1], bounds[2], bounds[3], STATE.canvasBounds);
                    }));
                }
            }
            case "profiles" -> openProfiles();
            case "tools" -> ExplorationUi.open(STATE);
            case "settings" -> openSettings();
            case "policy" -> PolicyUi.open();
            case "help" -> toggleHelp();
            default -> { }
        }
    }
    private static void setSidebarOpen(boolean open) {
        STATE.sidebarOpen = open;
        STATE.hoveredWaypointId = null;
        if (open && STATE.showHelp) dismissHelp();
    }
    public static void toggleHelp() {
        if(STATE.showHelp) dismissHelp();
        else { setSidebarOpen(false); STATE.showHelp=true; }
    }
    private static JsonObject readUiState(Path file) throws IOException {
        try (var reader = Files.newBufferedReader(file)) {
            var state = JsonParser.parseReader(reader);
            if (!state.isJsonObject()) throw new JsonParseException("Invalid map UI state");
            return state.getAsJsonObject();
        } catch (NoSuchFileException missing) {
            return new JsonObject();
        }
    }
    private static void dismissHelp() {
        STATE.showHelp = false;
        Path file = MapClient.get().root().resolve("ui-state.json");
        try {
            JsonObject state = readUiState(file);
            var section = state.get("worldmap");
            JsonObject worldmap = section != null && section.isJsonObject() ? section.getAsJsonObject() : new JsonObject();
            worldmap.addProperty("firstHelpSeen", true);
            state.add("worldmap", worldmap);
            Files.createDirectories(file.getParent());
            moe.liar.yangworldmap.core.AtomicFiles.writeAtomic(file,
                    PRETTY_GSON.toJson(state).getBytes(java.nio.charset.StandardCharsets.UTF_8), false, true);
        } catch (IOException | JsonParseException ex) {
            moe.liar.yangworldmap.YangWorldMap.LOGGER.warn("Could not save map help state: {}", ex.getMessage());
        }
    }
    private static boolean firstHelpSeen(MapClient client) {
        try {
            var section = readUiState(client.root().resolve("ui-state.json")).get("worldmap");
            if (section == null || !section.isJsonObject()) return false;
            var seen = section.getAsJsonObject().get("firstHelpSeen");
            return seen != null && seen.isJsonPrimitive() && seen.getAsBoolean();
        } catch (IOException | JsonParseException ex) {
            moe.liar.yangworldmap.YangWorldMap.LOGGER.warn("Could not read map help state: {}", ex.getMessage());
            return false;
        }
    }
    public static void openMap() {
        MapClient c = MapClient.get();
        if (!firstHelpSeen(c)) { setSidebarOpen(false); STATE.showHelp=true; }
        UiDocument doc=dev.fallacy.lib.ui.document.UiDocuments.resolve(MAP);
        var bindings=mapBindings(true);
        var screen=ClientUi.open(FallacyContextMenuBinder.prepare(configureMapDocument(doc,c),bindings),bindings);
        if(screen!=null) { screen.pauseGame(false); if(screen.activeWindow()!=null) screen.activeWindow().view().requestFocus("canvas"); }
    }
    /** Reports the actual mounted viewport and grid dimensions for live resize diagnostics. */
    public static String hostBoundsDiagnostic() {
        var mc = net.minecraft.client.Minecraft.getInstance();
        if (!(mc.gui.screen() instanceof dev.fallacy.lib.ui.client.WindowHostScreen host)) return "map host absent";
        var window = host.window(MAP);
        if (window == null) return "map window absent";
        var bounds = window.view().viewport();
        int width = mc.getWindow().getGuiScaledWidth(), height = mc.getWindow().getGuiScaledHeight();
        boolean full = bounds.x() == 0 && bounds.y() == 0 && bounds.width() == width && bounds.height() == height;
        boolean gridMatches = window.columns() == Math.max(1, width / host.cellSize())
                && window.rows() == Math.max(1, height / host.cellSize());
        return "viewport=" + bounds + " screen=" + width + "x" + height + " cells="
                + window.columns() + "x" + window.rows() + " full=" + full + " gridMatches=" + gridMatches;
    }
    public static UiDocument configureMapDocument(UiDocument document, MapClient client) {
        return document.withRoot(configureMapNodes(document.root(),client));
    }
    private static UiNode configureMapNodes(UiNode node,MapClient client) {
        if(node.id().equals("dimension_input"))node=node.withProperty("options",(client==null?java.util.List.of("minecraft:overworld"):client.dimensions()).stream().map(id->java.util.Map.<String,Object>of("value",id,"label",UiLabels.dimension(id))).toList());
        if(node.id().equals("more_menu"))node=node.withProperty("items",menuItems(client));
        if(node.id().equals("manager_more")) node=node.withProperty("items",WaypointManagerUi.sidebarMenuItems());
        if(node.id().equals("results")) node=node.withProperty("columns",java.util.List.of(
                java.util.Map.of("field","checked","label","","width",12),
                java.util.Map.of("field","name","label",text("column.name").getString(),"width",-1),
                java.util.Map.of("field","coords","label",text("column.coords").getString(),"width",-1)));
        return node.withChildren(node.children().stream().map(child->configureMapNodes(child,client)).toList());
    }
    private static void closeMap() {
        var current=net.minecraft.client.Minecraft.getInstance().gui.screen();
        if(current instanceof dev.fallacy.lib.ui.client.WindowHostScreen host && host.activeWindow()!=null && MAP.equals(host.activeWindow().document().id()))
            moe.liar.yangworldmap.client.platform.UiWindows.closeActive();
    }
    public static void editWaypoint(Waypoint point) {
        WaypointEditor.open(point, p -> MapClient.get().acceptWaypoint(p) != MapClient.SaveResult.REJECTED, () -> MapClient.get().currentPosition());
    }
    public static void openWaypoints() {
        setSidebarOpen(true);
        WaypointManagerUi.purgeExpired();
        var current=net.minecraft.client.Minecraft.getInstance().gui.screen();
        if (!(current instanceof dev.fallacy.lib.ui.client.WindowHostScreen host) || host.window(MAP)==null) openMap();
    }
    public static void openSettings() { SettingsUi.open(); }
    public static void openProfiles() { ProfilesUi.open(); }
    public static void openHudEditor() { HudEditorUi.open(STATE); }
    public static void preview(Waypoint point) { SharedPreviewUi.open(point); }
    static void viewLocation(Waypoint point) { STATE.setDimension(point.dimension); STATE.center(point.x, point.z); openMap(); }
    public static void tick() {
        if (net.minecraft.client.Minecraft.getInstance().gui.screen() instanceof dev.fallacy.lib.ui.client.WindowHostScreen host) {
            FallacyContextMenuBinder.refresh(host);
        }
        HUD.tick(MapClient.get());
    }
    public static void disconnect() {
        refreshHud();
        WaypointEditor.disconnect();
        STATE.reset();
        MapWidgets.closeMinimapCache();
        MapWidgets.closeIsometricCache();
    }
    public static void refreshHud() { HUD.close(); }
}
