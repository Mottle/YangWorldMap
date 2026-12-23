package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.Ui;
import dev.fallacy.lib.ui.api.UiDocument;
import dev.fallacy.lib.ui.binding.*;
import dev.fallacy.lib.ui.event.RegisterUiEvent;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.exploration.ExplorationUi;
import moe.liar.yangworldmap.client.render.MapViewState;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.core.WaypointManager;
import moe.liar.yangworldmap.storage.WaypointExchange;
import java.util.*;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.network.chat.Component;

final class WaypointManagerUi {
    private static final String ID = "yangworldmap:waypoints", CONFIRM = "yangworldmap:waypoint_delete";
    private static final String TABLE = "waypoint_rows", TREE = "waypoint_groups";
    static final String ALL_GROUPS = "__ywm_all_groups__";
    private static final BindingSchema CONFIRM_SCHEMA = BindingSchema.builder().value("message", String.class, false).action("confirm").action("cancel").build();
    private static final String IMPORT = "yangworldmap:waypoint_import_confirm";
    private static final BindingSchema IMPORT_SCHEMA = BindingSchema.builder().value("summary",String.class,false)
            .action("unique").action("all").action("cancel").build();
    static final BindingSchema SCHEMA = BindingSchema.builder()
            .value("query", String.class, true).value("group", String.class, true)
            .value("status", String.class, false).value("selectedDetails", String.class, false).value("trashLabel", String.class, false).value("path",String.class,true)
            .value("selectionHint", String.class, false).value("sidebarHint", String.class, false).value("menuItems", List.class, false).value("portalHidden", Boolean.class, false).value("inTrash",Boolean.class,false)
            .action("select").action("selectSingle").action("selectGroup").action("edit").action("navigate").action("cancelNavigation").action("teleport").action("add").action("processed").action("archive").action("permanent").action("retry")
            .action("delete").action("undo").action("move").action("toggle").action("portals")
            .action("toggleGroup").action("trash").action("restore").action("selectAll").action("clear").action("import").action("export").action("menu")
            .value("moveTargets", List.class, false).value("deleteLabel", String.class, false).value("fileHidden", Boolean.class, false)
            .collection(TABLE, Waypoint.class, "id").field(TABLE, "id", String.class)
            .field(TABLE, "name", String.class).field(TABLE, "checked", String.class).field(TABLE, "group", String.class)
            .field(TABLE, "coords", String.class).field(TABLE, "distance", String.class).field(TABLE, "info", String.class)
            .collection(TREE, String.class, "key").field(TREE, "key", String.class).field(TREE, "label", String.class)
            .build();
    private WaypointManagerUi() {}
    static Component t(String key) { return Component.translatable("yangworldmap.ui." + key); }
    static void register(RegisterUiEvent event) {
        event.registerDefinition(document(), SCHEMA);
        event.registerPreview(ID, () -> bindings(false));
        event.registerDefinition(BundledLayouts.load("waypoint_delete"), CONFIRM_SCHEMA);
        event.registerPreview(CONFIRM, () -> confirm(1, "Preview", () -> {}, () -> {}));
        event.registerDefinition(BundledLayouts.load("waypoint_import_confirm"), IMPORT_SCHEMA);
        event.registerPreview(IMPORT, () -> importConfirmation("Preview", ignored -> {}, () -> {}));
    }
    static void purgeExpired() {
        MapClient c = MapClient.get();
        c.waypointService().purgeExpired(System.currentTimeMillis());
    }
    static List<Map<String,Object>> sidebarMenuItems() { return menuItems(); }
    private static List<Map<String,Object>> menuItems() { return menuItems(false); }
    private static List<Map<String,Object>> menuItems(boolean trash) {
        var items = new ArrayList<Map<String,Object>>();
        for (String id : List.of("selectAll","clear","undo","sortDistance","-","teleport","-","trash","toggle","toggleGroup"))
            items.add(id.equals("-") ? Map.of("separator",true) : Map.of("id",id,"label",t(switch(id) { case "trash" -> trash ? "back_to_waypoints" : "recycle_bin"; case "toggle" -> "toggle_visible"; case "move" -> "move_short"; default -> "menu."+id; }).getString()));
        return items;
    }
    static boolean controlDown() {
        return InputConstants.isKeyDown(InputConstants.KEY_LCONTROL)
                || InputConstants.isKeyDown(InputConstants.KEY_RCONTROL)
                || InputConstants.isKeyDown(InputConstants.KEY_LGUI)
                || InputConstants.isKeyDown(InputConstants.KEY_RGUI);
    }
    static String distance(double metres) {
        return metres < 1000 ? Math.round(metres)+" m" : String.format(Locale.ROOT,"%.1f km",metres/1000);
    }
    private static void close() { moe.liar.yangworldmap.client.platform.UiWindows.closeActive(); }
    private static BindingContext confirm(int count, String names, Runnable apply, Runnable dismiss) {
        String text = Component.translatable("yangworldmap.ui.delete_confirm_count", count, names).getString();
        return BindingContext.builder(CONFIRM_SCHEMA).value("message",String.class,() -> text).action("confirm", a -> { apply.run(); dismiss.run(); })
                .action("cancel", a -> dismiss.run()).build();
    }
    private static BindingContext importConfirmation(String summary, java.util.function.Consumer<Boolean> apply, Runnable dismiss) {
        return BindingContext.builder(IMPORT_SCHEMA).value("summary",String.class,() -> summary)
                .action("unique",a -> { apply.accept(false); dismiss.run(); })
                .action("all",a -> { apply.accept(true); dismiss.run(); }).action("cancel",a -> dismiss.run()).build();
    }
    private static UiDocument document() { return BundledLayouts.load("waypoints"); }
    static BindingContext bindings(boolean live) {
        return bindings(live, MapUi::openDocument, WaypointManagerUi::close);
    }
    static BindingContext bindings(boolean live, java.util.function.BiConsumer<String, BindingContext> open, Runnable dismiss) {
        return bindings(live, open, dismiss, MapUi::editWaypoint, () -> ExplorationUi.openPortals(MapUi.viewState()));
    }
    static BindingContext bindings(boolean live, java.util.function.BiConsumer<String, BindingContext> open, Runnable dismiss,
                                   java.util.function.Consumer<Waypoint> edit, Runnable portals) {
        return bindings(live, open, dismiss, edit, portals, () -> {});
    }
    static BindingContext bindings(boolean live, java.util.function.BiConsumer<String, BindingContext> open, Runnable dismiss,
                                   java.util.function.Consumer<Waypoint> edit, Runnable portals, Runnable selectionCleared) {
        return bindings(live,open,dismiss,edit,portals,selectionCleared,false);
    }
    static BindingContext bindings(boolean live, java.util.function.BiConsumer<String, BindingContext> open, Runnable dismiss,
                                   java.util.function.Consumer<Waypoint> edit, Runnable portals, Runnable selectionCleared, boolean mapOrder) {
        WaypointListModel s=new WaypointListModel(live,mapOrder,selectionCleared); s.refresh();
        BindingContext context=BindingContext.builder(SCHEMA).source(TABLE,Waypoint.class,s).treeSource(TREE,String.class,new TreeSource<String>() { public long version() { return s.version(); } public List<String> roots() { return s.roots(); } public String keyOf(String item) { return item; } public List<String> children(String item) { return List.of(); } public boolean expanded(String item) { return false; } public Object field(String item, String name) { return s.groupField(item,name); } })
                .value("query",String.class,MutableValue.of(() -> s.query,v -> { String next=Objects.toString(v,""); if (!next.equals(s.query)) { s.query=next; s.clearSelection(); s.refresh(); } }))
                .value("group",String.class,MutableValue.of(() -> s.group,v -> s.group=Objects.toString(v,"")))
                .value("path",String.class,MutableValue.of(() -> s.path,v -> s.path=Objects.toString(v,"")))
                .value("status",String.class,() -> s.portalNeeded ? t("portal_route_missing_short").getString() : (s.message.isEmpty() ? "" : s.message+"  ·  ")+Component.translatable("yangworldmap.ui.selection_count",s.checked.size(),s.cache.size()).getString()
                        +(s.selected()==null ? "" : "\n"+t("current_waypoint").getString()+": "+Objects.toString(s.selected().name,"")))
                .value("selectedDetails",String.class,s::selectedDetails)
                .value("sidebarHint",String.class,s::sidebarHint)
                .value("selectionHint",String.class,s::selectionHint)
                .value("menuItems",List.class,() -> menuItems(s.trash))
                .value("portalHidden",Boolean.class,() -> !s.portalNeeded)
                .value("inTrash",Boolean.class,() -> s.trash)
                .value("trashLabel",String.class,() -> t(s.trash ? "back_to_waypoints" : "recycle_bin").getString())
                .value("deleteLabel",String.class,() -> t(s.trash ? "restore" : "delete").getString())
                // A click selects one row; Ctrl/Cmd-click adds or removes rows for batch actions.
                .action("select",a -> { s.version(); s.select(Objects.toString(a.value(),""),controlDown()); })
                .action("selectSingle",a -> { s.version(); s.select(Objects.toString(a.value(),""),false); })
                .value("fileHidden",Boolean.class,() -> !s.fileOpen)
                .value("moveTargets",List.class,() -> s.roots().stream().filter(g -> !g.equals(ALL_GROUPS)).map(g -> Map.<String,Object>of("value",g,"label",UiLabels.group(g))).toList())
                .action("menu",a -> { String id=a.value() instanceof Map<?,?> m ? Objects.toString(m.get("id"),"") : Objects.toString(a.value(),""); s.menu(id,a); })
                .action("selectGroup",a -> { String g=Objects.toString(a.value(),""); s.filter=g.equals(ALL_GROUPS) ? "" : g; if(!s.filter.isEmpty()) s.group=s.filter; s.clearSelection(); s.portalNeeded=false; s.refresh(); })
                .action("trash",a -> { s.trash=!s.trash; if(live && s.trash) purgeExpired(); s.clearSelection(); s.portalNeeded=false; s.refresh(); })
                .action("selectAll",a -> { s.version(); s.cache.forEach(p -> s.checked.add(p.id)); s.revision++; })
                .action("clear",a -> { s.clearSelection(); s.revision++; })
                .action("edit",a -> { s.version(); if(a.value()!=null && !Objects.toString(a.value(),"").isEmpty()) s.selected=Objects.toString(a.value(),""); Waypoint p=s.selected(); if(p==null) { s.message=t("select_waypoint_first").getString(); return; } if(!s.trash) { if(live && MapClient.get().readOnly()) s.message=Objects.toString(MapClient.get().readOnlyReason(),t("save_failed").getString()); else { s.message=""; edit.accept(p); } } })
                .action("add",a -> { if (!live || !MapClient.get().active() || MapClient.get().dataReadOnly()) return; var c=MapClient.get(); var pos=c.currentPosition(); Waypoint p=c.newWaypoint(Math.floor(pos.x()),pos.y()==null?null:Math.floor(pos.y()),Math.floor(pos.z()),pos.dimension(),"player"); p.name=Component.translatable("yangworldmap.ui.default_waypoint",c.waypoints().size()+1).getString(); edit.accept(p); })
                .action("navigate",a -> { s.version(); Waypoint p=s.selected(); s.portalNeeded=false; if(p==null) { s.message=t("select_waypoint_first").getString(); return; } if(live && !s.trash) { var c=MapClient.get(); if (!c.active()) s.message=t("select_world").getString(); else if (!c.enabled("navigation.enabled")) s.message=t("disabled").getString(); else if (c.navigateViaPortal(p)) s.message=""; else { s.portalNeeded=!Objects.equals(c.dimension(),p.dimension); s.message=t("exploration.portal_route_missing").getString(); } } })
                .action("cancelNavigation",a -> { if(live) { MapClient.get().cancelNavigation(); s.portalNeeded=false; s.message=t("cancel_navigation").getString(); } })
                .action("teleport",a -> { s.version(); if(!live) return; Waypoint p=s.selected(); if(p==null) { s.message=t("select_waypoint_first").getString(); } else if(!MapClient.get().canTeleport(p)) { s.message=t("disabled").getString(); } else if(MapClient.get().teleportTo(p)) { MapClient.get().notify("yangworldmap.ui.exploration.teleported",p.name,"success"); dismiss.run(); } })
                .action("portals",a -> { if (s.portalNeeded) portals.run(); })
                .action("permanent",a -> { if(live) { s.message=MapClient.get().saveTemporaryTarget() ? "" : t("save_failed_retry").getString(); s.refresh(); } })
                .action("retry",a -> { if(live) s.result(MapClient.get().waypointService().retry()); })
                .action("processed",a -> { s.version(); if(!live || s.trash || !MapClient.get().waypointService().writable()) return; Waypoint p=s.selected(); if(p==null) { s.message=t("select_waypoint_first").getString(); return; } if(!"death".equals(p.type)) { s.message=t("death_waypoint_only").getString(); return; } s.result(MapClient.get().waypointService().toggleProcessed(p.id,System.currentTimeMillis())); })
                .action("archive",a -> { s.version(); if(!live || s.trash || !MapClient.get().waypointService().writable()) return; Waypoint p=s.selected(); if(p==null) { s.message=t("select_waypoint_first").getString(); return; } if(!"death".equals(p.type)) { s.message=t("death_waypoint_only").getString(); return; } s.result(MapClient.get().waypointService().toggleArchive(p.id,System.currentTimeMillis())); })
                .action("toggle",a -> { s.version(); if(!live || s.trash || !MapClient.get().waypointService().writable()) return; if(s.checked.isEmpty()) { s.message=t("select_waypoint_first").getString(); return; } s.result(MapClient.get().waypointService().toggle(s.checked,System.currentTimeMillis())); })
                .action("toggleGroup",a -> { s.version(); if(!live || !MapClient.get().waypointService().writable()) return; if(s.filter.isEmpty()) { s.message=t("select_group_first").getString(); return; } s.result(MapClient.get().waypointService().toggleGroup(s.filter)); })
                .action("delete",a -> { s.version(); if(!live) return; if(s.checked.isEmpty()) { s.message=t("select_waypoint_first").getString(); return; }
                    var service=MapClient.get().waypointService(); var snapshot=service.snapshot(); if(!s.writable(service,snapshot)) return;
                    if(s.trash) { var result=service.restore(s.checked,System.currentTimeMillis()); if(result!=MapClient.SaveResult.REJECTED) s.clearSelection(); s.result(result); return; }
                    Set<String> ids=Set.copyOf(s.checked); String names=s.cache.stream().filter(p -> ids.contains(p.id)).limit(5).map(p -> Objects.toString(p.name,"")).collect(java.util.stream.Collectors.joining(t("list_separator").getString()));
                    open.accept(CONFIRM,confirm(ids.size(),names,() -> { if(!s.writable(service,snapshot)) return; var result=service.delete(snapshot,ids,System.currentTimeMillis()); if(result!=MapClient.SaveResult.REJECTED) { s.deleted.clear(); s.deleted.addAll(ids); s.clearSelection(); } s.result(result); if(result!=MapClient.SaveResult.REJECTED) s.undoSnapshot=service.snapshot(); },dismiss)); })
                .action("undo",a -> { s.version(); if(!live) return; if(s.deleted.isEmpty()) { s.message=t("no_deleted_undo").getString(); return; } var service=MapClient.get().waypointService(); if(!s.writable(service,s.undoSnapshot)) return; var result=service.restore(s.undoSnapshot,s.deleted,System.currentTimeMillis()); if(result!=MapClient.SaveResult.REJECTED) { s.deleted.clear(); s.undoSnapshot=null; } s.result(result); })
                .action("restore",a -> { s.version(); if(!live || !MapClient.get().waypointService().writable() || !s.trash) return; if(s.checked.isEmpty()) { s.message=t("select_waypoint_first").getString(); return; } var result=MapClient.get().waypointService().restore(s.checked,System.currentTimeMillis()); if(result!=MapClient.SaveResult.REJECTED) s.clearSelection(); s.result(result); })
                .action("move",a -> { s.version(); if(!live || !MapClient.get().waypointService().writable() || s.trash) return; if(s.checked.isEmpty()) { s.message=t("select_waypoint_first").getString(); return; } if(s.group.isBlank()) { s.message=t("select_group_first").getString(); return; } s.result(MapClient.get().waypointService().move(s.checked,s.group,System.currentTimeMillis())); })
                .action("export",a -> { if(!live) return; if(s.path.isBlank()) { s.message=t("path_required").getString(); return; } try {
                    var path=java.nio.file.Path.of(s.path); boolean csv=s.path.toLowerCase(Locale.ROOT).endsWith(".csv");
                    if (!csv && !s.path.toLowerCase(Locale.ROOT).endsWith(".json")) throw new java.io.IOException(t("invalid_file_type").getString());
                    try (var out=java.nio.file.Files.newBufferedWriter(path,java.nio.charset.StandardCharsets.UTF_8,java.nio.file.StandardOpenOption.CREATE_NEW)) {
                        var points=new WaypointManager(MapClient.get().waypoints()).active(); if(csv) WaypointExchange.exportCsv(points,out); else WaypointExchange.exportJson(points,out);
                    } s.message=t("export_done").getString();
                } catch(java.nio.file.FileAlreadyExistsException e) { s.message=t("file_exists").getString(); } catch(Exception e) { s.message=t("export_failed").getString()+": "+Objects.toString(e.getMessage(),""); } })
                .action("import",a -> { if(!live) return; if(s.path.isBlank()) { s.message=t("path_required").getString(); return; } var client=MapClient.get(); var service=client.waypointService(); var snapshot=service.snapshot(); if(!s.writable(service,snapshot)) return; try {
                    boolean csv=s.path.toLowerCase(Locale.ROOT).endsWith(".csv");
                    if (!csv && !s.path.toLowerCase(Locale.ROOT).endsWith(".json")) throw new java.io.IOException(t("invalid_file_type").getString());
                    WaypointExchange.Preview preview;
                    try(var in=java.nio.file.Files.newBufferedReader(java.nio.file.Path.of(s.path),java.nio.charset.StandardCharsets.UTF_8)) {
                        preview=WaypointExchange.preview(csv ? WaypointExchange.importCsv(in) : WaypointExchange.importJson(in),client.waypoints());
                    }
                    String names=preview.points().stream().limit(5).map(p -> Objects.toString(p.name,"")).collect(java.util.stream.Collectors.joining(t("list_separator").getString()));
                    String summary=Component.translatable("yangworldmap.ui.import_summary",preview.points().size(),preview.duplicateRows().size()).getString()+"\n"+names;
                    open.accept(IMPORT,importConfirmation(summary,include -> {
                        s.result(service.importPoints(snapshot, preview, include));
                    },dismiss));
                } catch(Exception e) { s.message=t("import_failed").getString()+": "+Objects.toString(e.getMessage(),""); } })
                .build();
        s.context=context;
        return context;
    }
}
