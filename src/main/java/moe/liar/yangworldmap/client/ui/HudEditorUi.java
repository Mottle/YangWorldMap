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
            .value("sizeLabel",String.class,false).value("opacityLabel",String.class,false)
            .value("panelHidden",Boolean.class,false).value("panelToggleLabel",String.class,false)
            .value("preset",String.class,true).value("scope",String.class,true).value("autoSize",Boolean.class,true).value("enlargeMode",String.class,true).value("status",String.class,false)
            .action("save").action("close").action("reset").action("togglePanel").action("topLeft").action("topRight").action("bottomLeft").action("bottomRight").build();
    private HudEditorUi() {}
    private static Component t(String key){return Component.translatable("yangworldmap.ui."+key);}
    private static Ui.NodeBuilder pinned(String id,String type,int width,int height){return Ui.node(id,type).size(width,height).property("position","absolute");}
    /** Full-screen transparent canvas: the preview maps 1:1 to the real HUD, controls float in a docked panel. */
    static void register(RegisterUiEvent event){
        var panel=Ui.column("controls").size(300,172).property("padding",6).property("gap",4).property("alignment","stretch")
                .property("paint",Map.of("type","color","color","#E0161B22")).bind("hidden","panelHidden")
                .child(Ui.row("header").size(288,20).property("gap",4)
                        .child(Ui.label("title").size(60,20).text(t("hud_editor")))
                        .child(Ui.node("preset","fallacy:dropdown").size(100,20).property("options",List.of(Map.of("value","none","label",Map.of("translate","yangworldmap.ui.hud_preset_none")),Map.of("value","corner","label",Map.of("translate","yangworldmap.ui.hud_preset_corner")),Map.of("value","large","label",Map.of("translate","yangworldmap.ui.hud_preset_large")))).bind("value","preset","write"))
                        .child(Ui.button("reset").size(56,20).text(t("restore_default")).action("reset"))
                        .child(Ui.button("close").size(60,20).text(t("close")).action("close")))
                .child(Ui.row("scope_row").size(288,20).property("gap",4)
                        .child(Ui.node("scope","fallacy:dropdown").size(200,20).property("options",List.of(Map.of("value","world","label",Map.of("translate","yangworldmap.ui.world_scope")),Map.of("value","global","label",Map.of("translate","yangworldmap.ui.global_scope")))).bind("value","scope","write")))
                .child(Ui.row("sizing_options").size(288,20).property("gap",4)
                        .child(Ui.node("auto_size","fallacy:toggle").size(140,20).property("text",Component.translatable("yangworldmap.setting.minimap.autoSize")).bind("value","autoSize","write"))
                        .child(Ui.node("enlarge_mode","fallacy:dropdown").size(144,20).property("options",List.of(Map.of("value","detail","label",Map.of("translate","yangworldmap.ui.hud_enlarge_detail")),Map.of("value","area","label",Map.of("translate","yangworldmap.ui.hud_enlarge_area")))).bind("value","enlargeMode","write")))
                .child(Ui.row("size_row").size(288,14).property("gap",4)
                        .child(Ui.label("size_label").size(76,14).bind("text","sizeLabel"))
                        .child(Ui.slider("size").size(208,14).property("min",32).property("max",1024).property("step",1).property("numberType","integer").bind("value","size","write")))
                .child(Ui.row("opacity_row").size(288,14).property("gap",4)
                        .child(Ui.label("opacity_label").size(76,14).bind("text","opacityLabel"))
                        .child(Ui.slider("opacity").size(208,14).property("min",0).property("max",1).property("step",0.01).bind("value","opacity","write")))
                .child(Ui.row("anchors").size(288,20).property("gap",4)
                        .child(Ui.button("tl").size(53,20).text(t("top_left")).action("topLeft"))
                        .child(Ui.button("tr").size(53,20).text(t("top_right")).action("topRight"))
                        .child(Ui.button("bl").size(53,20).text(t("bottom_left")).action("bottomLeft"))
                        .child(Ui.button("br").size(53,20).text(t("bottom_right")).action("bottomRight"))
                        .child(Ui.button("save").size(56,20).text(t("save")).action("save")))
                .child(Ui.node("status","fallacy:text_block").size(288,24).bind("text","status"));
        var content=Ui.column("editor_content").size(320,200).property("widthPercent",100).property("heightPercent",100).property("alignment","stretch")
                .child(pinned("preview","yangworldmap:hud_preview",320,200).property("left",0).property("right",0).property("top",0).property("bottom",0))
                .child(pinned("dock","fallacy:row",320,172).property("left",0).property("right",0).property("bottom",32).property("justifyContent","center").child(panel))
                .child(pinned("panel_toggle_bar","fallacy:row",320,20).property("left",0).property("right",0).property("bottom",8).property("justifyContent","center")
                        .child(Ui.button("toggle_panel").size(96,20).bind("text","panelToggleLabel").action("togglePanel")));
        var document=Ui.window(ID).title(t("hud_editor")).cellSize(1).viewportSized(true).minSize(1,1).contentSize(320,200)
                .window(WindowOptions.builder().fillHost(true).draggable(false).resizable(false).closable(true).modal(false).pauseGame(false).drawBackground(false).minSize(1,1).chrome(WindowOptions.Chrome.NONE).build())
                .root(Ui.node("root","fallacy:scroll_panel").size(320,200).property("showScrollbar",false).child(content).build()).build();
        event.registerDefinition(document,SCHEMA);event.registerPreview(ID,()->bindings(new MapViewState(),false));
    }
    private static void close(){
        if(Minecraft.getInstance().screen instanceof dev.fallacy.lib.ui.client.WindowHostScreen host){var window=host.window(ID);if(window!=null)host.closeWindow(window);}
    }
    static void open(MapViewState state){MapUi.openDocument(ID,bindings(state,true));}
    static final class Draft {
        final moe.liar.yangworldmap.config.MapSettings settings;
        final String instance, dimension;
        final MapViewState preview = new MapViewState();
        String scope="global", preset="none", anchor="top_left", status="";
        boolean presetChanged, autoSize, panelHidden, confirmDiscard; String enlargeMode="detail";
        double size=160, opacity=1;
        int width=320, height=200;
        /** Stored values as loaded, so saving writes only what the user changed. */
        private final Map<String,Object> loaded=new java.util.HashMap<>();
        /** Information text sampled once per frame; sizing below reuses it. */
        private String information="";
        private String fitKey; private MinimapSizing.Fit fit=new MinimapSizing.Fit(0,0);
        private String overriddenKey; private boolean overridden;
        Draft(moe.liar.yangworldmap.config.MapSettings settings, String instance, String dimension) {
            this.settings=settings; this.instance=instance; this.dimension=dimension;
            if(settings!=null && instance!=null && hasWorldOverride(settings,instance)) this.scope="world";
            if(settings!=null) preview.hudPreviewSetting=this::previewSetting;
        }
        private static boolean hasWorldOverride(moe.liar.yangworldmap.config.MapSettings settings, String instance) {
            var world=settings.worldValues(instance);
            for(String key:world.keySet()) {
                if(key.equals("minimap.preset.active")||key.equals("minimap.opacity")||key.equals("minimap.autoSize")
                        ||key.equals("minimap.enlargeMode")||key.equals("minimap.size")||key.equals("minimap.position")
                        ||key.startsWith("minimap.preset.")) return true;
            }
            return false;
        }
        void clearDiscard(){if(confirmDiscard){confirmDiscard=false;status="";}}
        boolean dirty(){return settings!=null && (presetChanged || !edits().isEmpty());}
        String scopeInstance(){return scope.equals("world")?instance:null;}
        String prefix(){return preset.equals("none")?"minimap.":"minimap.preset."+preset+".";}
        String offsets(){return preset.equals("none")?"minimap.preset.corner.":prefix();}
        /** The scope's own value before server limits, so a policy cap is never saved as the user's preference. */
        Object read(String key){return settings.effective(key,scopeInstance(),dimension).requested();}
        private Object remember(String key){Object value=read(key);loaded.put(key,value);return value;}
        Object previewSetting(String key){
            var policy=settings.effective(key,instance,dimension);
            if(policy.locked())return policy.value();
            Object value=switch(key){case "minimap.preset.active"->preset;case "minimap.enlargeMode"->enlargeMode;case "minimap.autoSize"->autoSize;default->read(key);};
            return !policy.allowed().isEmpty()&&!policy.allowed().contains(value)?policy.allowed().get(0):value;
        }
        void refreshInformation(){information=java.util.Objects.toString(preview.hudPreviewInfo.get(),"");}
        void load(){
            refreshInformation();
            if(settings==null){place();return;}
            loaded.clear();
            preset=(String)remember("minimap.preset.active"); autoSize=(Boolean)remember("minimap.autoSize"); enlargeMode=(String)remember("minimap.enlargeMode"); presetChanged=false; loadFields();
        }
        void loadFields(){
            if(settings!=null){size=((Number)remember(prefix()+"size")).doubleValue(); opacity=((Number)remember("minimap.opacity")).doubleValue();
                anchor=(String)remember(prefix()+"position"); preview.setHudPosition(((Number)remember(offsets()+"x")).intValue(),((Number)remember(offsets()+"y")).intValue());}
            place();
        }
        void selectPreset(String value){if(!List.of("none","corner","large").contains(value)||value.equals(preset))return;preset=value;presetChanged=true;loadFields();}
        /** Side and information band, recomputed only when an input changes. */
        private MinimapSizing.Fit fit(){
            if(settings==null)return new MinimapSizing.Fit(MinimapSizing.size((int)size,false,false,(int)size,null,null,List.of(),width,height,0),0);
            boolean enlarged=moe.liar.yangworldmap.client.MapKeys.ENLARGE.isDown();
            boolean automatic=(Boolean)previewSetting("minimap.autoSize");
            String key=(int)size+":"+automatic+":"+enlarged+":"+width+":"+height+":"+settings.revision()+":"+information;
            if(!key.equals(fitKey)){fitKey=key;fit=MinimapSizing.fit((int)size,automatic,enlarged,settings.effective("minimap.size",instance,dimension),width,height,information);}
            return fit;
        }
        int side(){return fit().size();}
        int infoHeight(){return fit().informationHeight();}
        void manualSize(double value){size=value;autoSize=false;place();}
        void reset(){var r=settings==null?null:settings.registry();size=r==null?160:((Number)r.get(prefix()+"size").defaultValue()).doubleValue();opacity=r==null?1:((Number)r.get("minimap.opacity").defaultValue()).doubleValue();anchor=r==null?"top_left":String.valueOf(r.get(prefix()+"position").defaultValue());autoSize=r!=null&&(Boolean)r.get("minimap.autoSize").defaultValue();enlargeMode=r==null?"detail":(String)r.get("minimap.enlargeMode").defaultValue();place();status="";}
        void clamp(){var f=fit();int side=f.size(); preview.hudPreviewSize=side;preview.hudPreviewInfoHeight=f.informationHeight();preview.hudPreviewOpacity=opacity;preview.hudX=Math.max(0,Math.min(Math.max(0,width-side),preview.hudX));preview.hudY=Math.max(0,Math.min(Math.max(0,height-side-f.informationHeight()),preview.hudY));}
        void place(){var f=fit();int side=f.size(),maxX=Math.max(0,width-side-4),maxY=Math.max(0,height-side-f.informationHeight()-4);switch(anchor){case "top_left"->preview.setHudPosition(4,4);case "top_right"->preview.setHudPosition(maxX,4);case "bottom_left"->preview.setHudPosition(4,maxY);case "bottom_right"->preview.setHudPosition(maxX,maxY);default->{}}clamp();}
        /** Every value the editor controls; offsets matter only for a custom position. */
        Map<String,Object> values(){var values=new java.util.LinkedHashMap<String,Object>();values.put(prefix()+"size",(int)size);values.put(prefix()+"position",anchor);if(anchor.equals("custom")){values.put(offsets()+"x",preview.hudX);values.put(offsets()+"y",preview.hudY);}values.put("minimap.opacity",opacity);values.put("minimap.autoSize",autoSize);values.put("minimap.enlargeMode",enlargeMode);return values;}
        private boolean unchanged(String key,Object value){
            if(!loaded.containsKey(key))return false;
            var definition=settings.registry().get(key);
            return java.util.Objects.equals(definition.normalize(loaded.get(key)),definition.normalize(value));
        }
        /** Only the values that differ from what was loaded, plus an explicit preset choice. */
        Map<String,Object> edits(){var edits=values();edits.entrySet().removeIf(e->unchanged(e.getKey(),e.getValue()));if(presetChanged)edits.put("minimap.preset.active",preset);return edits;}
        boolean overridden(){
            if(settings==null||instance==null||!scope.equals("global"))return false;
            String key=settings.revision()+":"+preset+":"+anchor;
            if(!key.equals(overriddenKey)){overriddenKey=key;var world=settings.worldValues(instance);overridden=values().keySet().stream().anyMatch(world::containsKey)||world.containsKey("minimap.preset.active");}
            return overridden;
        }
        void save(){
            clamp();var changes=edits();
            changes.entrySet().removeIf(e->{var effective=settings.effective(e.getKey(),instance,dimension);return effective.locked()&&java.util.Objects.equals(effective.value(),e.getValue());});
            if(!changes.isEmpty())settings.saveEdits(scopeInstance(),instance,dimension,changes);
            loaded.putAll(changes);presetChanged=false;
        }
    }
    private static BindingContext bindings(MapViewState state,boolean live){
        var c=live?MapClient.get():null;
        Draft d=new Draft(live?c.settings():null,live?c.instanceId():null,live?c.dimension():null);
        var mc=Minecraft.getInstance();if(mc!=null){var window=mc.getWindow();d.width=window.getGuiScaledWidth();d.height=window.getGuiScaledHeight();}
        d.preview.hudPreviewInfo=live?MapUi::hudInformation:()->"0 64 0 · NORTH";
        d.preview.hudPreviewRefresh=()->{var current=Minecraft.getInstance();if(current!=null){var w=current.getWindow();d.width=w.getGuiScaledWidth();d.height=w.getGuiScaledHeight();}d.refreshInformation();d.place();};
        d.preview.hudPreviewResize=d::manualSize;d.load();
        return BindingContext.builder(SCHEMA).service(MapViewState.class,d.preview)
            .listener("preview",dev.fallacy.lib.ui.event.UiEventType.POINTER_DRAG,e->{d.anchor="custom";d.clearDiscard();d.clamp();})
            .value("size",Double.class,MutableValue.of(()->d.size,v->{d.clearDiscard();d.manualSize(v);}))
            .value("sizeLabel",String.class,()->t("size").getString()+" "+Math.round(d.size)+"px")
            .value("autoSize",Boolean.class,MutableValue.of(()->d.autoSize,v->{d.autoSize=v;d.clearDiscard();d.place();}))
            .value("enlargeMode",String.class,MutableValue.of(()->d.enlargeMode,v->{if(List.of("detail","area").contains(v)){d.enlargeMode=v;d.clearDiscard();d.place();}}))
            .value("opacity",Double.class,MutableValue.of(()->d.opacity,v->{d.opacity=v;d.clearDiscard();d.clamp();}))
            .value("opacityLabel",String.class,()->t("opacity").getString()+" "+Math.round(d.opacity*100)+"%")
            .value("panelHidden",Boolean.class,()->d.panelHidden)
            .value("panelToggleLabel",String.class,()->t(d.panelHidden?"hud_show_panel":"hud_toggle_panel").getString())
            .value("preset",String.class,MutableValue.of(()->d.preset,v->{d.clearDiscard();d.selectPreset(v);}))
            .value("scope",String.class,MutableValue.of(()->d.scope,v->{if((v.equals("global")||v.equals("world")&&d.instance!=null)&&!v.equals(d.scope)){d.scope=v;d.status="";d.confirmDiscard=false;d.load();}}))
            .value("status",String.class,()->(d.status.isEmpty()?t("hud_editor_hint").getString():d.status)+(d.overridden()?" · "+t("hud_global_overridden").getString(): "")+(d.preview.hudX+d.side()>d.width-120&&d.preview.hudY<60?" · "+t("hud_overlap_warning").getString():""))
            .action("togglePanel",a->d.panelHidden=!d.panelHidden)
            .action("close",a->{if(!live)return;if(d.dirty()&&!d.confirmDiscard){d.confirmDiscard=true;d.status=t("hud_unsaved_close").getString();return;}close();})
            .action("reset",a->{d.confirmDiscard=false;d.reset();})
            .action("topLeft",a->{d.anchor="top_left";d.clearDiscard();d.place();}).action("topRight",a->{d.anchor="top_right";d.clearDiscard();d.place();})
            .action("bottomLeft",a->{d.anchor="bottom_left";d.clearDiscard();d.place();}).action("bottomRight",a->{d.anchor="bottom_right";d.clearDiscard();d.place();})
            .action("save",a->{if(!live)return;try{d.save();d.confirmDiscard=false;if(!d.overridden())state.setHudPosition(d.preview.hudX,d.preview.hudY);d.status=t("saved").getString();MapUi.refreshHud();}
                catch(RuntimeException e){String key=String.valueOf(e.getMessage());d.status=c.settings().registry().containsKey(key)?t("setting_locked").getString()+": "+Component.translatable("yangworldmap.setting."+key).getString():key;}}).build();
    }
}
