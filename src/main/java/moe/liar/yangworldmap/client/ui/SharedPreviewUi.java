package moe.liar.yangworldmap.client.ui;

import com.google.gson.Gson;
import dev.fallacy.lib.ui.Ui;
import dev.fallacy.lib.ui.binding.*;
import dev.fallacy.lib.ui.event.RegisterUiEvent;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.core.Waypoint;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

final class SharedPreviewUi {
    private static final Gson GSON=new Gson();
    private static final String ID="yangworldmap:shared_preview";
    private static final BindingSchema SCHEMA=BindingSchema.builder().value("details",String.class,false)
            .value("group",String.class,true).value("newGroup",String.class,true).value("groups",java.util.List.class,false).value("status",String.class,false).action("save").action("view").build();
    private SharedPreviewUi(){}
    private static Component t(String s){return Component.translatable("yangworldmap.ui."+s);}
    static void register(RegisterUiEvent event){
        var b=Ui.window(ID).title(t("shared_preview")).cellSize(6).contentSize(64,30);
        b.add(Ui.node("details","fallacy:text_block").at(1,1).size(62,10).bind("text","details"));
        b.add(Ui.node("group","fallacy:dropdown").at(1,12).size(30,5).bind("options","groups").bind("value","group","write"));
        b.add(Ui.textField("newGroup").at(32,12).size(31,5).property("placeholder",t("new_group")).bind("value","newGroup","write"));
        b.add(Ui.label("status").at(1,18).size(62,4).bind("text","status"));
        b.add(Ui.button("save").at(1,23).size(20,5).text(t("save")).action("save"));
        b.add(Ui.button("view").at(23,23).size(25,5).text(t("view_map")).action("view"));
        event.registerDefinition(b.build(),SCHEMA); event.registerPreview(ID,() -> bindings(new Waypoint(),false));
    }
    static void open(Waypoint waypoint){MapUi.openDocument(ID,bindings(waypoint,true));}
    static BindingContext bindings(Waypoint source,boolean live){
        return bindings(source,live,() -> { if(Minecraft.getInstance().screen!=null) Minecraft.getInstance().screen.onClose(); });
    }
    static BindingContext bindings(Waypoint source,boolean live,Runnable dismiss){
        Waypoint copy=GSON.fromJson(GSON.toJson(source),Waypoint.class); copy.id=UUID.randomUUID().toString();
        String[] group={copy.group}, newGroup={""}, status={""};
        String instance=live?MapClient.get().instanceId():null;
        return BindingContext.builder(SCHEMA).value("details",String.class,() -> {
                    var c = live ? MapClient.get() : null;
                    boolean hideCoords = c != null && c.enabled("privacy.hideCoordinates");
                    String coords = hideCoords ? "" : "\n" + "X " + WaypointDraft.format(copy.x) + " Y " + (copy.y == null ? "?" : WaypointDraft.format(copy.y)) + " Z " + WaypointDraft.format(copy.z);
                    return copy.name + "\n" + UiLabels.dimension(copy.dimension) + coords;
                })
                .value("group",String.class,MutableValue.of(() -> group[0],v -> group[0]=v))
                .value("newGroup",String.class,MutableValue.of(() -> newGroup[0],v -> newGroup[0]=v))
                .value("groups",java.util.List.class,() -> { var names=new java.util.TreeSet<String>(); names.add(""); if (copy.group != null) names.add(copy.group); if(live && MapClient.get()!=null) { MapClient.get().groups().forEach(g -> { if(g.name!=null) names.add(g.name); }); MapClient.get().waypoints().forEach(p -> { if(p.group!=null) names.add(p.group); }); } return names.stream().map(g -> java.util.Map.<String, Object>of("value", g, "label", g.isEmpty() ? t("group_none").getString() : UiLabels.group(g))).toList(); })
                .value("status",String.class,() -> status[0])
                .action("save",a -> { if(!live)return; var c=MapClient.get(); if(instance==null || !java.util.Objects.equals(instance,c.instanceId()) || !c.active() || c.readOnly()) { status[0]=t("save_failed").getString(); return; } Waypoint submission=GSON.fromJson(GSON.toJson(copy),Waypoint.class); submission.group=newGroup[0] == null || newGroup[0].isBlank() ? group[0] : newGroup[0].trim(); var result=c.acceptWaypoint(submission); if(result==MapClient.SaveResult.SAVED) dismiss.run(); else status[0]=t("save_failed").getString(); })
                .action("view",a -> { if(live) MapUi.viewLocation(copy); }).build();
    }
}
