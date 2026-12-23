package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.binding.*;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.WaypointService;
import moe.liar.yangworldmap.core.Waypoint;
import net.minecraft.network.chat.Component;
import java.util.*;
import static moe.liar.yangworldmap.client.ui.WaypointManagerUi.*;

final class WaypointListModel implements ItemSource<Waypoint> {
    final boolean live, mapOrder;
    final Runnable selectionCleared;
    WaypointListModel(boolean live, boolean mapOrder, Runnable selectionCleared) { this.live=live; this.mapOrder=mapOrder; this.selectionCleared=selectionCleared; }
    String query="", group="", filter="", selected, message="", path="";
    boolean trash, fileOpen, portalNeeded, sortByDistance;
    long revision;
    long observed = Long.MIN_VALUE;
    final Set<String> checked=new LinkedHashSet<>(), deleted=new LinkedHashSet<>();
    List<Waypoint> cache=List.of();
    WaypointService.Snapshot undoSnapshot;
    private List<Waypoint> journey;
    private String instance;
    private List<String> groupNames = List.of(ALL_GROUPS);
    private final Map<String, Waypoint> visible = new HashMap<>();

    void refresh() {
        revision++;
        if (!live) return;
        var client = MapClient.get();
        boolean switched = journey != client.waypoints() || !Objects.equals(instance, client.instanceId());
        if (journey != null && switched) {
            clearSelection();
            deleted.clear();
            undoSnapshot = null;
            portalNeeded = false;
            filter = group = "";
        }
        journey = client.waypoints();
        instance = client.instanceId();
        if (switched || observed != client.personalWaypointRevision()) {
            observed = client.personalWaypointRevision();
            groupNames = groups(client);
        }
        String q = query.toLowerCase(Locale.ROOT);
        var matching = journey.stream().filter(p -> (p.deletedAt != 0) == trash)
                .filter(p -> filter.isEmpty() || Objects.equals(filter, p.group));
        if (!q.isEmpty()) {
            matching = matching.filter(p -> (Objects.toString(p.name, "") + " " + Objects.toString(p.group, "")
                    + " " + UiLabels.group(p.group) + " " + Objects.toString(p.note, "")).toLowerCase(Locale.ROOT).contains(q));
        }
        if (sortByDistance) {
            var pos = client.currentPosition();
            matching = matching.sorted(Comparator
                    .comparingInt((Waypoint p) -> Objects.equals(pos.dimension(), p.dimension) ? 0 : 1)
                    .thenComparingDouble(p -> Math.hypot(p.x - pos.x(), p.z - pos.z())));
        } else if (mapOrder) {
            matching = matching.sorted(Comparator.comparing((Waypoint p) -> Objects.toString(p.group, ""))
                    .thenComparing(p -> Objects.toString(p.name, "")));
        }
        cache = matching.toList();
        visible.clear();
        for (Waypoint point : cache) visible.put(point.id, point);
        checked.retainAll(visible.keySet());
        if (selected != null && !visible.containsKey(selected)) clearSelection();
    }
    void clearSelection() { selected=null; checked.clear(); selectionCleared.run(); }
    public long version() {
        if (live && observed != MapClient.get().personalWaypointRevision()) refresh();
        return revision;
    }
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
    public List<String> roots() { version(); return groupNames; }
    private static List<String> groups(MapClient client) {
        Set<String> names=new TreeSet<>();
        client.groups().forEach(g -> { if(g.name!=null && !g.name.isBlank()) names.add(g.name); });
        client.waypoints().stream().filter(p -> p.deletedAt==0 && p.group!=null && !p.group.isBlank()).forEach(p -> names.add(p.group));
        names.remove(ALL_GROUPS);
        var groups=new ArrayList<String>(); groups.add(ALL_GROUPS); groups.addAll(names);
        return List.copyOf(groups);
    }
    public Object groupField(String item,String name) {
        if (name.equals("key")) return item;
        boolean enabled=!live || MapClient.get().groups().stream().filter(g -> Objects.equals(g.name,item)).findFirst().map(g -> g.enabled).orElse(true);
        return (item.equals(ALL_GROUPS) ? "" : enabled ? "☑ " : "☐ ")+(item.equals(ALL_GROUPS) ? t("all_groups").getString() : UiLabels.group(item));
    }
    Waypoint selected() { return visible.get(selected); }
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
    void result(MapClient.SaveResult result) {
        message = result == MapClient.SaveResult.SAVED ? "" : t(result == MapClient.SaveResult.REJECTED ? "save_failed" : "save_failed_retry").getString();
        refresh();
    }
    boolean writable(WaypointService service, WaypointService.Snapshot snapshot) {
        if (service.writable(snapshot)) return true;
        message=t("save_failed").getString();
        return false;
    }
    void select(String id, boolean multi) {
        if (!visible.containsKey(id)) return;
        selected=id; portalNeeded=false;
        if (multi) { if (!checked.add(id)) checked.remove(id); }
        else { checked.clear(); if (!id.isEmpty()) checked.add(id); }
        revision++;
    }
    BindingContext context;
    void menu(String id, dev.fallacy.lib.ui.binding.ActionContext action) {
        switch(id) {
            case "file" -> fileOpen=!fileOpen;
            case "sortDistance" -> { sortByDistance = !sortByDistance; refresh(); }
            default -> { if (context != null) context.invoke(id, action); }
        }
    }
}
