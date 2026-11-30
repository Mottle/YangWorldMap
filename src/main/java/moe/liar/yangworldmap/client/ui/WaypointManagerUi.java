package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.Ui;
import dev.fallacy.lib.ui.api.UiDocument;
import dev.fallacy.lib.ui.api.UiNode;
import dev.fallacy.lib.ui.binding.*;
import dev.fallacy.lib.ui.event.RegisterUiEvent;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.exploration.ExplorationUi;
import moe.liar.yangworldmap.client.render.MapViewState;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.core.WaypointManager;
import moe.liar.yangworldmap.storage.WaypointExchange;
import java.util.*;
import net.minecraft.client.Minecraft;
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
    private static Component t(String key) { return Component.translatable("yangworldmap.ui." + key); }
    static void register(RegisterUiEvent event) {
        event.registerDefinition(document(), SCHEMA);
        event.registerPreview(ID, () -> bindings(false));
        event.registerDefinition(Ui.window(CONFIRM).title(t("delete")).cellSize(6).contentSize(54,24)
                .add(Ui.node("message","fallacy:text_block").at(1,1).size(52,13).bind("text","message"))
                .add(Ui.button("confirm").at(1,17).size(20,5).text(t("delete")).action("confirm"))
                .add(Ui.button("cancel").at(23,17).size(20,5).text(t("cancel")).action("cancel")).build(), CONFIRM_SCHEMA);
        event.registerPreview(CONFIRM, () -> confirm(1, "Preview", () -> {}, () -> {}));
        event.registerDefinition(Ui.window(IMPORT).title(t("import_preview")).cellSize(6).contentSize(70,22)
                .add(Ui.node("summary","fallacy:text_block").at(1,1).size(68,10).bind("text","summary"))
                .add(Ui.button("unique").at(1,13).size(21,5).text(t("skip_duplicates")).action("unique"))
                .add(Ui.button("all").at(24,13).size(21,5).text(t("include_duplicates")).action("all"))
                .add(Ui.button("cancel").at(47,13).size(21,5).text(t("cancel")).action("cancel")).build(), IMPORT_SCHEMA);
        event.registerPreview(IMPORT, () -> importConfirmation("Preview", ignored -> {}, () -> {}));
    }
    static void purgeExpired() {
        MapClient c = MapClient.get();
        if (c != null && c.active() && !c.dataReadOnly() && new WaypointManager(c.waypoints()).purge(System.currentTimeMillis()) > 0) {
            c.markWaypointsChanged(); c.saveAllWaypoints();
        }
    }
    /** Localized table columns and the "more" menu are set when the window opens. */
    static UiNode configure(UiNode node) {
        UiNode configured = switch (node.id()) {
            case "table" -> node.withProperty("columns", columns());
            case "more" -> node.withProperty("items", menuItems());
            default -> node;
        };
        return configured.children().isEmpty() ? configured : configured.withChildren(configured.children().stream().map(WaypointManagerUi::configure).toList());
    }
    private static List<Map<String,Object>> columns() {
        // The group tree and editor provide the other details; share remaining width between name and coordinates.
        return List.of(column("checked",12), column("name",-1), column("coords",-1));
    }
    private static Map<String,Object> column(String field, int width) {
        return Map.of("field",field,"label",field.equals("checked") ? "" : t("column."+field).getString(),"width",width);
    }
    static List<Map<String,Object>> sidebarMenuItems() { return menuItems(); }
    private static List<Map<String,Object>> menuItems() { return menuItems(false); }
    private static List<Map<String,Object>> menuItems(boolean trash) {
        var items = new ArrayList<Map<String,Object>>();
        for (String id : List.of("selectAll","clear","undo","-","cancelNavigation","teleport","-","trash","toggle","move","toggleGroup","file","-","processed","archive","permanent","retry"))
            items.add(id.equals("-") ? Map.of("separator",true) : Map.of("id",id,"label",t(switch(id) { case "trash" -> trash ? "back_to_waypoints" : "recycle_bin"; case "toggle" -> "toggle_visible"; case "move" -> "move_short"; default -> "menu."+id; }).getString()));
        return items;
    }
    static boolean controlDown() {
        var window = Minecraft.getInstance().getWindow();
        return com.mojang.blaze3d.platform.InputConstants.isKeyDown(window, org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_CONTROL)
                || com.mojang.blaze3d.platform.InputConstants.isKeyDown(window, org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT_CONTROL)
                || com.mojang.blaze3d.platform.InputConstants.isKeyDown(window, org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_SUPER)
                || com.mojang.blaze3d.platform.InputConstants.isKeyDown(window, org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT_SUPER);
    }
    private static String distance(double metres) {
        return metres < 1000 ? Math.round(metres)+" m" : String.format(Locale.ROOT,"%.1f km",metres/1000);
    }
    private static void close() { if (Minecraft.getInstance().screen != null) Minecraft.getInstance().screen.onClose(); }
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
        class State implements ItemSource<Waypoint> {
            String query="", group="", filter="", selected, message="", path="";
            boolean trash, fileOpen, portalNeeded;
            long revision;
            long observed = Long.MIN_VALUE;
            final Set<String> checked=new LinkedHashSet<>(), deleted=new LinkedHashSet<>();
            List<Waypoint> cache=List.of();
            void refresh() {
                revision++;
                observed=live && MapClient.get()!=null ? MapClient.get().waypointRevision() : 0;
                if (!live || MapClient.get()==null) { cache=List.of(); return; }
                String q=query.toLowerCase(Locale.ROOT);
                var matching=MapClient.get().waypoints().stream().filter(p -> (p.deletedAt != 0)==trash)
                        .filter(p -> filter.isEmpty() || Objects.equals(filter,p.group))
                        .filter(p -> (Objects.toString(p.name,"")+" "+Objects.toString(p.group,"")+" "+UiLabels.group(p.group)+" "+Objects.toString(p.note,"")).toLowerCase(Locale.ROOT).contains(q));
                if(mapOrder) matching=matching.sorted(Comparator.comparing((Waypoint p) -> Objects.toString(p.group,"")).thenComparing(p -> Objects.toString(p.name,"")));
                cache=matching.toList();
                if (selected != null && selected()==null) clearSelection();
            }
            void clearSelection() { selected=null; checked.clear(); selectionCleared.run(); }
            public long version() { if (live && MapClient.get()!=null && observed != MapClient.get().waypointRevision()) refresh(); return revision; }
            public List<Waypoint> items() { return cache; }
            public String keyOf(Waypoint p) { return p.id; }
            public Object field(Waypoint p, String name) {
                return switch(name) {
                    case "id" -> p.id;
                    case "checked" -> checked.contains(p.id) ? "✔" : "";
                    case "name" -> (p.enabled ? "" : "◌ ")+("death".equals(p.type) && p.processed ? "✓ " : "")+(p.icon==null || p.icon.isEmpty() ? "" : p.icon+" ")+Objects.toString(p.name,"");
                    case "group" -> UiLabels.group(p.group);
                    case "coords" -> live && MapClient.get().enabled("privacy.hideCoordinates") ? "" : WaypointDraft.format(Math.floor(p.x))+", "+(p.y==null ? "?" : WaypointDraft.format(Math.floor(p.y)))+", "+WaypointDraft.format(Math.floor(p.z));
                    case "distance" -> { var pos=live ? MapClient.get().currentPosition() : null; yield pos==null || !Objects.equals(pos.dimension(),p.dimension) ? "—" : distance(Math.hypot(p.x-pos.x(),p.z-pos.z())); }
                    case "info" -> trash && p.deletedAt != 0 ? t("deleted_at").getString()+" "+new java.text.SimpleDateFormat("MM-dd HH:mm").format(new Date(p.deletedAt)) : UiLabels.dimension(p.dimension);
                    default -> "";
                };
            }
            public List<String> roots() {
                if (!live || MapClient.get()==null) return List.of(ALL_GROUPS);
                Set<String> names=new TreeSet<>();
                MapClient.get().groups().forEach(g -> { if(g.name!=null && !g.name.isBlank()) names.add(g.name); });
                MapClient.get().waypoints().stream().filter(p -> p.deletedAt==0 && p.group!=null && !p.group.isBlank()).forEach(p -> names.add(p.group));
                names.remove(ALL_GROUPS);
                var groups=new ArrayList<String>(); groups.add(ALL_GROUPS); groups.addAll(names);
                return List.copyOf(groups);
            }
            public String keyOf(String item) { return item; }
            public List<String> children(String item) { return List.of(); }
            public boolean expanded(String item) { return false; }
            public Object groupField(String item,String name) {
                if (name.equals("key")) return item;
                boolean enabled=!live || MapClient.get().groups().stream().filter(g -> Objects.equals(g.name,item)).findFirst().map(g -> g.enabled).orElse(true);
                return (item.equals(ALL_GROUPS) ? "" : enabled ? "☑ " : "☐ ")+(item.equals(ALL_GROUPS) ? t("all_groups").getString() : UiLabels.group(item));
            }
            Waypoint selected() { return cache.stream().filter(p -> Objects.equals(p.id,selected)).findFirst().orElse(null); }
            String selectionHint() { return t(trash ? "trash_hint" : "multi_select_hint").getString(); }
            String selectedDetails() {
                Waypoint p=selected();
                if(p==null) return "";
                String coords=WaypointDraft.format(p.x)+", "+(p.y==null ? "?" : WaypointDraft.format(p.y))+", "+WaypointDraft.format(p.z);
                String details=t("current_waypoint").getString()+": "+Objects.toString(p.name,"")
                        +(live && MapClient.get().enabled("privacy.hideCoordinates") ? "" : "\n"+t("column.coords").getString()+": "+coords)
                        +"\n"+t("column.info").getString()+": "+UiLabels.dimension(p.dimension)
                        +"\n"+t("column.group").getString()+": "+UiLabels.group(p.group)
                        +"\n"+t("column.distance").getString()+": "+field(p,"distance");
                if("death".equals(p.type) && p.processed) details+="\n"+t("status_processed").getString();
                if(trash && p.deletedAt!=0) details+="\n"+t("deleted_at").getString()+": "+new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(p.deletedAt));
                return details;
            }
            String sidebarHint() {
                if(portalNeeded) return t("exploration.portal_route_missing").getString();
                String details=selectedDetails();
                return details.isEmpty()?selectionHint():details+"\n\n"+selectionHint();
            }
            void persist() {
                MapClient c=MapClient.get(); c.markWaypointsChanged();
                message=c.saveAllWaypoints() ? "" : t("save_failed_retry").getString();
                refresh();
            }
            void groups() { MapClient.get().markGroupsChanged(); MapClient.get().saveJourney(); revision++; }
            boolean writable(MapClient client, String instance) {
                if (client == MapClient.get() && instance != null && Objects.equals(instance, client.instanceId()) && client.active() && !client.dataReadOnly()) return true;
                message=t("save_failed").getString();
                return false;
            }
            BindingContext context;
            void menu(String id, dev.fallacy.lib.ui.binding.ActionContext action) {
                switch(id) {
                    case "file" -> fileOpen=!fileOpen;
                    default -> { if (context != null) context.invoke(id, action); }
                }
            }
        }
        State s=new State(); s.refresh();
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
                .action("select",a -> { String id=Objects.toString(a.value(),""); s.selected=id; s.portalNeeded=false; if(controlDown()) { if(!s.checked.add(id)) s.checked.remove(id); } else { s.checked.clear(); s.checked.add(id); } s.revision++; })
                .action("selectSingle",a -> { s.selected=Objects.toString(a.value(),""); s.checked.clear(); if(!s.selected.isEmpty()) s.checked.add(s.selected); s.portalNeeded=false; s.revision++; })
                .value("fileHidden",Boolean.class,() -> !s.fileOpen)
                .value("moveTargets",List.class,() -> s.roots().stream().filter(g -> !g.equals(ALL_GROUPS)).map(g -> Map.<String,Object>of("value",g,"label",UiLabels.group(g))).toList())
                .action("menu",a -> { String id=a.value() instanceof Map<?,?> m ? Objects.toString(m.get("id"),"") : Objects.toString(a.value(),""); s.menu(id,a); })
                .action("selectGroup",a -> { String g=Objects.toString(a.value(),""); s.filter=g.equals(ALL_GROUPS) ? "" : g; if(!s.filter.isEmpty()) s.group=s.filter; s.clearSelection(); s.portalNeeded=false; s.refresh(); })
                .action("trash",a -> { s.trash=!s.trash; if(live && s.trash) purgeExpired(); s.clearSelection(); s.portalNeeded=false; s.refresh(); })
                .action("selectAll",a -> { s.cache.forEach(p -> s.checked.add(p.id)); s.revision++; })
                .action("clear",a -> { s.clearSelection(); s.revision++; })
                .action("edit",a -> { if(a.value()!=null && !Objects.toString(a.value(),"").isEmpty()) s.selected=Objects.toString(a.value(),""); Waypoint p=s.selected(); if(p==null) { s.message=t("select_waypoint_first").getString(); return; } if(!s.trash) { if(live && MapClient.get().readOnly()) s.message=Objects.toString(MapClient.get().readOnlyReason(),t("save_failed").getString()); else { s.message=""; edit.accept(p); } } })
                .action("add",a -> { if (!live || !MapClient.get().active() || MapClient.get().dataReadOnly()) return; var c=MapClient.get(); var pos=c.currentPosition(); if(pos==null) { s.message=t("select_world").getString(); return; } Waypoint p=c.newWaypoint(Math.floor(pos.x()),pos.y()==null?null:Math.floor(pos.y()),Math.floor(pos.z()),pos.dimension(),"player"); p.name=Component.translatable("yangworldmap.ui.default_waypoint",c.waypoints().size()+1).getString(); edit.accept(p); })
                .action("navigate",a -> { Waypoint p=s.selected(); s.portalNeeded=false; if(p==null) { s.message=t("select_waypoint_first").getString(); return; } if(live && !s.trash) { var c=MapClient.get(); if (!c.active()) s.message=t("select_world").getString(); else if (!c.enabled("navigation.enabled")) s.message=t("disabled").getString(); else if (c.navigateViaPortal(p)) s.message=""; else { s.portalNeeded=!Objects.equals(c.dimension(),p.dimension); s.message=t("exploration.portal_route_missing").getString(); } } })
                .action("cancelNavigation",a -> { if(live && MapClient.get()!=null) { MapClient.get().cancelNavigation(); s.portalNeeded=false; s.message=t("cancel_navigation").getString(); } })
                .action("teleport",a -> { if(!live || MapClient.get()==null) return; Waypoint p=s.selected(); if(p==null) { s.message=t("select_waypoint_first").getString(); } else if(!MapClient.get().canTeleport(p)) { s.message=t("disabled").getString(); } else if(MapClient.get().teleportTo(p)) { MapClient.get().notify("yangworldmap.ui.exploration.teleported",p.name,"success"); dismiss.run(); } })
                .action("portals",a -> { if (s.portalNeeded) portals.run(); })
                .action("permanent",a -> { if(live) { s.message=MapClient.get().saveTemporaryTarget() ? "" : t("save_failed_retry").getString(); s.refresh(); } })
                .action("retry",a -> { if(live) s.persist(); })
                .action("processed",a -> { if(!live || s.trash || MapClient.get().dataReadOnly()) return; Waypoint p=s.selected(); if(p==null) { s.message=t("select_waypoint_first").getString(); return; } if(!"death".equals(p.type)) { s.message=t("death_waypoint_only").getString(); return; } p.processed=!p.processed; p.updatedAt=System.currentTimeMillis(); s.persist(); })
                .action("archive",a -> { if(!live || s.trash || MapClient.get().dataReadOnly()) return; Waypoint p=s.selected(); if(p==null) { s.message=t("select_waypoint_first").getString(); return; } if(!"death".equals(p.type)) { s.message=t("death_waypoint_only").getString(); return; } p.group=WaypointManager.GROUP_ARCHIVED_DEATHS.equals(p.group) ? WaypointManager.GROUP_DEATHS : WaypointManager.GROUP_ARCHIVED_DEATHS; boolean visible=WaypointManager.GROUP_DEATHS.equals(p.group); p.globalVisible=p.minimapVisible=p.worldVisible=visible; p.updatedAt=System.currentTimeMillis(); s.persist(); })
                .action("toggle",a -> { if(!live || s.trash || MapClient.get().readOnly()) return; if(s.checked.isEmpty()) { s.message=t("select_waypoint_first").getString(); return; } long now=System.currentTimeMillis(); boolean show=s.cache.stream().filter(p -> s.checked.contains(p.id)).noneMatch(p -> p.enabled); s.cache.stream().filter(p -> s.checked.contains(p.id)).forEach(p -> { p.enabled=show; p.updatedAt=now; }); s.persist(); })
                .action("toggleGroup",a -> { if(!live || MapClient.get().readOnly()) return; if(s.filter.isEmpty()) { s.message=t("select_group_first").getString(); return; } var c=MapClient.get(); var g=c.groups().stream().filter(x -> Objects.equals(x.name,s.filter)).findFirst().orElse(null); if(g==null) { g=new WaypointManager.Group(s.filter); c.groups().add(g); } g.enabled=!g.enabled; s.groups(); })
                .action("delete",a -> { if(!live) return; if(s.trash) { if(s.checked.isEmpty()) { s.message=t("select_waypoint_first").getString(); return; } if(!MapClient.get().dataReadOnly()) { new WaypointManager(MapClient.get().waypoints()).restore(s.checked,System.currentTimeMillis()); s.clearSelection(); s.persist(); } return; }
                    if(s.checked.isEmpty()) { s.message=t("select_waypoint_first").getString(); return; } var client=MapClient.get(); String instance=client.instanceId(); if(!s.writable(client,instance)) return; Set<String> ids=Set.copyOf(s.checked); String names=s.cache.stream().filter(p -> ids.contains(p.id)).limit(5).map(p -> Objects.toString(p.name,"")).collect(java.util.stream.Collectors.joining(t("list_separator").getString())); open.accept(CONFIRM,confirm(ids.size(),names,() -> { if(!s.writable(client,instance)) return; new WaypointManager(client.waypoints()).delete(ids,System.currentTimeMillis()); s.deleted.clear(); s.deleted.addAll(ids); s.clearSelection(); s.persist(); },dismiss)); })
                .action("undo",a -> { if(!live || MapClient.get().dataReadOnly()) return; if(s.deleted.isEmpty()) { s.message=t("no_deleted_undo").getString(); return; } new WaypointManager(MapClient.get().waypoints()).restore(s.deleted,System.currentTimeMillis()); s.deleted.clear(); s.persist(); })
                .action("restore",a -> { if(!live || MapClient.get().dataReadOnly() || !s.trash) return; if(s.checked.isEmpty()) { s.message=t("select_waypoint_first").getString(); return; } new WaypointManager(MapClient.get().waypoints()).restore(s.checked,System.currentTimeMillis()); s.clearSelection(); s.persist(); })
                .action("move",a -> { if(!live || MapClient.get().dataReadOnly() || s.trash) return; if(s.checked.isEmpty()) { s.message=t("select_waypoint_first").getString(); return; } if(s.group.isBlank()) { s.message=t("select_group_first").getString(); return; } new WaypointManager(MapClient.get().waypoints()).move(s.checked,s.group.trim(),System.currentTimeMillis()); s.persist(); })
                .action("export",a -> { if(!live) return; if(s.path.isBlank()) { s.message=t("path_required").getString(); return; } try {
                    var path=java.nio.file.Path.of(s.path); boolean csv=s.path.toLowerCase(Locale.ROOT).endsWith(".csv");
                    if (!csv && !s.path.toLowerCase(Locale.ROOT).endsWith(".json")) throw new java.io.IOException(t("invalid_file_type").getString());
                    try (var out=java.nio.file.Files.newBufferedWriter(path,java.nio.charset.StandardCharsets.UTF_8,java.nio.file.StandardOpenOption.CREATE_NEW)) {
                        var points=new WaypointManager(MapClient.get().waypoints()).active(); if(csv) WaypointExchange.exportCsv(points,out); else WaypointExchange.exportJson(points,out);
                    } s.message=t("export_done").getString();
                } catch(java.nio.file.FileAlreadyExistsException e) { s.message=t("file_exists").getString(); } catch(Exception e) { s.message=t("export_failed").getString()+": "+Objects.toString(e.getMessage(),""); } })
                .action("import",a -> { if(!live) return; if(s.path.isBlank()) { s.message=t("path_required").getString(); return; } var client=MapClient.get(); String instance=client.instanceId(); if(!s.writable(client,instance)) return; try {
                    boolean csv=s.path.toLowerCase(Locale.ROOT).endsWith(".csv");
                    if (!csv && !s.path.toLowerCase(Locale.ROOT).endsWith(".json")) throw new java.io.IOException(t("invalid_file_type").getString());
                    WaypointExchange.Preview preview;
                    try(var in=java.nio.file.Files.newBufferedReader(java.nio.file.Path.of(s.path),java.nio.charset.StandardCharsets.UTF_8)) {
                        preview=WaypointExchange.preview(csv ? WaypointExchange.importCsv(in) : WaypointExchange.importJson(in),client.waypoints());
                    }
                    String names=preview.points().stream().limit(5).map(p -> Objects.toString(p.name,"")).collect(java.util.stream.Collectors.joining(t("list_separator").getString()));
                    String summary=Component.translatable("yangworldmap.ui.import_summary",preview.points().size(),preview.duplicateRows().size()).getString()+"\n"+names;
                    open.accept(IMPORT,importConfirmation(summary,include -> {
                        if(!s.writable(client,instance)) return;
                        try {
                            var latest=WaypointExchange.preview(preview.points(),client.waypoints());
                            Set<Integer> duplicate=new HashSet<>(latest.duplicateRows());
                            var rows=java.util.stream.IntStream.range(0,latest.points().size()).filter(i -> include || !duplicate.contains(i)).boxed().toList();
                            WaypointExchange.append(latest,rows,client.waypoints()); s.persist();
                        } catch(Exception e) { s.message=t("import_failed").getString()+": "+Objects.toString(e.getMessage(),""); }
                    },dismiss));
                } catch(Exception e) { s.message=t("import_failed").getString()+": "+Objects.toString(e.getMessage(),""); } })
                .build();
        s.context=context;
        return context;
    }
}
