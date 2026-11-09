package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.Ui;
import dev.fallacy.lib.ui.api.WindowOptions;
import dev.fallacy.lib.ui.binding.*;
import dev.fallacy.lib.ui.event.RegisterUiEvent;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.render.MapViewState;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import java.util.List;
import java.util.Map;

final class HudEditorUi {
    private static final String ID="yangworldmap:hud_editor";
    private static final BindingSchema SCHEMA=BindingSchema.builder().value("size",Double.class,true).value("opacity",Double.class,true)
            .value("preset",String.class,true).value("status",String.class,false)
            .action("save").action("close").action("reset").action("topLeft").action("topRight").action("bottomLeft").action("bottomRight").build();
    private HudEditorUi() {}
    private static Component t(String key){return Component.translatable("yangworldmap.ui."+key);}
    private static Ui.NodeBuilder pinned(String id,String type,int width,int height){return Ui.node(id,type).size(width,height).property("position","absolute");}
    /** Full-screen transparent canvas: the preview maps 1:1 to the real HUD, controls float in a docked panel. */
    static void register(RegisterUiEvent event){
        var panel=Ui.column("controls").size(300,124).property("padding",6).property("gap",4).property("alignment","stretch")
                .property("paint",Map.of("type","color","color","#E0161B22"))
                .child(Ui.row("header").size(288,20).property("gap",4)
                        .child(Ui.label("title").size(60,20).text(t("hud_editor")))
                        .child(Ui.node("preset","fallacy:dropdown").size(100,20).property("options",List.of(Map.of("value","corner","label",Map.of("translate","yangworldmap.ui.hud_preset_corner")),Map.of("value","large","label",Map.of("translate","yangworldmap.ui.hud_preset_large")))).bind("value","preset","write"))
                        .child(Ui.button("reset").size(56,20).text(t("restore_default")).action("reset"))
                        .child(Ui.button("close").size(60,20).text(t("close")).action("close")))
                .child(Ui.row("size_row").size(288,14).property("gap",4)
                        .child(Ui.label("size_label").size(60,14).text(t("size")))
                        .child(Ui.slider("size").size(224,14).property("min",32).property("max",1024).property("step",1).property("numberType","integer").bind("value","size","write")))
                .child(Ui.row("opacity_row").size(288,14).property("gap",4)
                        .child(Ui.label("opacity_label").size(60,14).text(t("opacity")))
                        .child(Ui.slider("opacity").size(224,14).property("min",0).property("max",1).property("step",0.01).bind("value","opacity","write")))
                .child(Ui.row("anchors").size(288,20).property("gap",4)
                        .child(Ui.button("tl").size(53,20).text(t("top_left")).action("topLeft"))
                        .child(Ui.button("tr").size(53,20).text(t("top_right")).action("topRight"))
                        .child(Ui.button("bl").size(53,20).text(t("bottom_left")).action("bottomLeft"))
                        .child(Ui.button("br").size(53,20).text(t("bottom_right")).action("bottomRight"))
                        .child(Ui.button("save").size(56,20).text(t("save")).action("save")))
                .child(Ui.label("status").size(288,24).bind("text","status"));
        var content=Ui.column("editor_content").size(320,200).property("widthPercent",100).property("heightPercent",100).property("alignment","stretch")
                .child(pinned("preview","yangworldmap:hud_preview",320,200).property("left",0).property("right",0).property("top",0).property("bottom",0))
                .child(pinned("dock","fallacy:row",320,124).property("left",0).property("right",0).property("bottom",40).property("justifyContent","center").child(panel));
        var document=Ui.window(ID).title(t("hud_editor")).cellSize(1).viewportSized(true).minSize(1,1).contentSize(320,200)
                .window(new WindowOptions("center",0,0,0,0,0,0,true,false,false,true,false,false,false,1,1,WindowOptions.Chrome.NONE))
                .root(Ui.node("root","fallacy:scroll_panel").size(320,200).property("showScrollbar",false).child(content).build()).build();
        event.registerDefinition(document,SCHEMA);event.registerPreview(ID,()->bindings(new MapViewState(),false));
    }
    private static void close(){
        if(Minecraft.getInstance().screen instanceof dev.fallacy.lib.ui.client.WindowHostScreen host){var window=host.window(ID);if(window!=null)host.closeWindow(window);}
    }
    static void open(MapViewState state){MapUi.openDocument(ID,bindings(state,true));}
    private static BindingContext bindings(MapViewState state,boolean live){
        class Draft {
            double size=160,opacity=1;String preset="corner",anchor="top_left",status="";MapViewState preview=new MapViewState();
            int width(){return Minecraft.getInstance().getWindow().getGuiScaledWidth();} int height(){return Minecraft.getInstance().getWindow().getGuiScaledHeight();}
            int side(){return Math.max(0,Math.min((int)size,Math.min(width()-8,height()-32)));}
            void clamp(){preview.hudPreviewSize=size;preview.hudPreviewOpacity=opacity;preview.hudX=Math.max(0,Math.min(Math.max(0,width()-side()),preview.hudX));preview.hudY=Math.max(0,Math.min(Math.max(0,height()-side()-24),preview.hudY));}
            void place(){int maxX=Math.max(0,width()-side()-4),maxY=Math.max(0,height()-side()-28);switch(anchor){case "top_left"->preview.setHudPosition(4,4);case "top_right"->preview.setHudPosition(maxX,4);case "bottom_left"->preview.setHudPosition(4,maxY);case "bottom_right"->preview.setHudPosition(maxX,maxY);default->clamp();}clamp();}
            void load(){if(!live)return;var c=MapClient.get();String p="minimap.preset."+preset+".";size=c.settings().integer(p+"size",c.instanceId(),c.dimension());opacity=c.settings().decimal("minimap.opacity",c.instanceId(),c.dimension());anchor=c.settings().text(p+"position",c.instanceId(),c.dimension());preview.setHudPosition(c.settings().integer(p+"x",c.instanceId(),c.dimension()),c.settings().integer(p+"y",c.instanceId(),c.dimension()));place();}
            String message(){String base=status.isEmpty()?t("hud_editor_hint").getString():status;boolean overlap=preview.hudX+side()>width()-120&&preview.hudY<60;return base+(overlap?" · "+t("hud_overlap_warning").getString():"");}
        }
        Draft d=new Draft();d.preview.hudPreviewResize=v->{d.size=v;d.place();};d.preview.hudPreviewInfo=live?MapUi::hudInformation:()->"0 64 0 · NORTH";if(live){String active=MapClient.get().settings().text("minimap.preset.active",MapClient.get().instanceId(),MapClient.get().dimension());d.preset=active.equals("large")?"large":"corner";d.load();}
        return BindingContext.builder(SCHEMA).service(MapViewState.class,d.preview)
            .listener("preview",dev.fallacy.lib.ui.event.UiEventType.POINTER_DRAG,e->{d.anchor="custom";d.clamp();})
            .value("size",Double.class,MutableValue.of(()->d.size,v->{d.size=v;d.place();}))
            .value("opacity",Double.class,MutableValue.of(()->d.opacity,v->{d.opacity=v;d.clamp();}))
            .value("preset",String.class,MutableValue.of(()->d.preset,v->{if(!v.equals(d.preset)&&(v.equals("corner")||v.equals("large"))){d.preset=v;d.load();}}))
            .value("status",String.class,d::message)
            .action("close",a->{if(live)close();})
            .action("reset",a->{var r=live?MapClient.get().settings().registry():null;String p="minimap.preset."+d.preset+".";
                d.size=r==null?160:((Number)r.get(p+"size").defaultValue()).doubleValue();d.opacity=r==null?1:((Number)r.get("minimap.opacity").defaultValue()).doubleValue();
                d.anchor=r==null?"top_left":String.valueOf(r.get(p+"position").defaultValue());if(d.anchor.equals("custom"))d.anchor="top_left";d.place();d.status="";})
            .action("topLeft",a->{d.anchor="top_left";d.place();}).action("topRight",a->{d.anchor="top_right";d.place();})
            .action("bottomLeft",a->{d.anchor="bottom_left";d.place();}).action("bottomRight",a->{d.anchor="bottom_right";d.place();})
            .action("save",a->{if(!live)return;try{var c=MapClient.get();var settings=c.settings();String p="minimap.preset."+d.preset+".";d.clamp();
                for(String key:List.of(p+"size",p+"position",p+"x",p+"y","minimap.opacity","minimap.preset.active"))if(settings.effective(key,c.instanceId(),c.dimension()).locked())throw new IllegalStateException("Setting locked by server: "+key);
                settings.registry().get(p+"size").normalize((int)d.size);settings.registry().get("minimap.opacity").normalize(d.opacity);
                settings.setGlobal(p+"size",(int)d.size);settings.setGlobal("minimap.opacity",d.opacity);settings.setGlobal(p+"position",d.anchor);settings.setGlobal(p+"x",d.preview.hudX);settings.setGlobal(p+"y",d.preview.hudY);settings.setGlobal("minimap.preset.active",d.preset);settings.save();state.setHudPosition(d.preview.hudX,d.preview.hudY);d.status=t("saved").getString();MapUi.refreshHud();
            }catch(RuntimeException e){d.status=String.valueOf(e.getMessage());}}).build();
    }
}
