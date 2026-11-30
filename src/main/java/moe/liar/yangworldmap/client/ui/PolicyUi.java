package moe.liar.yangworldmap.client.ui;

import com.google.gson.*;
import dev.fallacy.lib.ui.Ui;
import dev.fallacy.lib.ui.binding.*;
import dev.fallacy.lib.ui.event.RegisterUiEvent;
import dev.fallacy.lib.ui.widget.*;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.config.*;
import moe.liar.yangworldmap.network.ClientBridge;
import net.minecraft.network.chat.Component;
import java.util.*;

final class PolicyUi {
    private static final String ID="yangworldmap:policy", CONFIRM="yangworldmap:policy_confirm", TARGET="yangworldmap:policy_rule";
    private static final Gson GSON=new GsonBuilder().setPrettyPrinting().create();
    private static final BindingSchema SCHEMA=BindingSchema.builder().value("category",String.class,true).value("categories",List.class,false)
            .value("key",String.class,true).value("keys",List.class,false).value("selected",String.class,true).value("rules",List.class,false)
            .value("properties",Map.class,true).value("status",String.class,false).value("version",String.class,false).value("exemptOperators",Boolean.class,true)
            .action("add").action("remove").action("refresh").action("submit").build();
    private static final BindingSchema CONFIRM_SCHEMA=BindingSchema.builder().value("preview",String.class,false).action("confirm").action("cancel").build();
    private PolicyUi() {}
    private static Component t(String key){return Component.translatable("yangworldmap.ui."+key);}
    static void register(RegisterUiEvent event){
        var b=Ui.window(ID).title(t("policy")).cellSize(4).contentSize(96,52);
        b.add(Ui.label("version").at(0,0).size(48,5).bind("text","version"));
        b.add(Ui.node("exempt_operators","fallacy:toggle").at(49,0).size(47,5).property("text",t("policy_exempt_operators")).bind("value","exemptOperators","write"));
        b.add(Ui.node("category","fallacy:dropdown").at(0,6).size(30,5).bind("options","categories").bind("value","category","write"));
        b.add(Ui.node("key","fallacy:dropdown").at(31,6).size(65,5).bind("options","keys").bind("value","key","write"));
        b.add(Ui.node("rules","fallacy:dropdown").at(0,12).size(65,5).bind("options","rules").bind("value","selected","write"));
        b.add(Ui.button("add").at(66,12).size(14,5).text(t("policy_add_rule")).action("add"));
        b.add(Ui.button("remove").at(81,12).size(15,5).text(t("policy_remove_rule")).action("remove"));
        b.add(Ui.node("inspector","fallacy:property_inspector").at(0,18).size(96,22).property("targetType",TARGET).bind("value","properties","write"));
        b.add(Ui.label("status").at(0,41).size(96,4).bind("text","status"));
        b.add(Ui.button("refresh").at(0,46).size(28,5).text(t("refresh")).action("refresh"));
        b.add(Ui.button("submit").at(30,46).size(30,5).text(t("policy_preview")).action("submit"));
        event.registerDefinition(b.build(),SCHEMA); event.registerPreview(ID,()->bindings(false));
        event.registerDefinition(Ui.window(CONFIRM).title(t("policy")).cellSize(4).contentSize(80,50)
                .add(Ui.node("preview","fallacy:text_block").at(1,1).size(78,41).bind("text","preview"))
                .add(Ui.button("confirm").at(1,44).size(30,5).text(t("submit_policy")).action("confirm"))
                .add(Ui.button("cancel").at(33,44).size(24,5).text(t("cancel")).action("cancel")).build(),CONFIRM_SCHEMA);
        event.registerPreview(CONFIRM,()->confirmation(null,0));
    }
    private static BindingContext confirmation(String payload,long version){
        return BindingContext.builder(CONFIRM_SCHEMA).value("preview",String.class,()->t("policy_confirm").getString()+"\n"+(payload==null?"":payload))
                .action("confirm",a->{if(payload!=null && MapClient.get()!=null && MapClient.get().administrator() && MapClient.get().adminPolicy().version==version) ClientBridge.updatePolicy(payload); if(net.minecraft.client.Minecraft.getInstance().screen!=null)net.minecraft.client.Minecraft.getInstance().screen.onClose();})
                .action("cancel",a->{if(net.minecraft.client.Minecraft.getInstance().screen!=null)net.minecraft.client.Minecraft.getInstance().screen.onClose();}).build();
    }
    static void open(){if(MapClient.get()==null||!MapClient.get().administrator())return;ClientBridge.requestPolicy();MapUi.openDocument(ID,bindings(true));}
    private static String label(String key){String fallback=key.replace('.',' ').replaceAll("([a-z])([A-Z])","$1 $2");return Component.translatableWithFallback("yangworldmap.setting."+key,fallback).getString();}
    private static BindingContext bindings(boolean live){
        class State implements InspectorProperties {
            ServerPolicy policy=live?MapClient.get().adminPolicy():new ServerPolicy(); String category="minimap", key="", selected="", status=""; boolean dirty;
            Map<String,SettingDefinition> registry(){return live?MapClient.get().settings().registry():Map.of("minimap.enabled",new SettingDefinition("minimap.enabled",true,"minimap",null,null,List.of()));}
            ServerPolicy.Rule current(){try{int i=Integer.parseInt(selected);return i>=0&&i<policy.rules.size()?policy.rules.get(i):null;}catch(RuntimeException e){return null;}}
            String field(String name){return Component.translatableWithFallback("yangworldmap.ui.policy_field_"+name,name).getString();}
            String json(Object o){return o==null?"":GSON.toJson(o);}
            String text(String s){return s==null?"":s;}
            Map<String,Object> values(){Map<String,Object> m=new LinkedHashMap<>();var r=current();if(r==null)return m;var d=registry().get(r.key);if(d==null)return m;
                m.put(field("key"),label(r.key));m.put(field("mode"),text(r.mode));m.put(field("value"),r.value==null?d.defaultValue():r.value);
                if(d.defaultValue() instanceof Number){m.put(field("use_min"),r.min!=null);m.put(field("min"),r.min==null?Objects.requireNonNullElse(d.min(),0.0):r.min);m.put(field("use_max"),r.max!=null);m.put(field("max"),r.max==null?Objects.requireNonNullElse(d.max(),0.0):r.max);}
                if(d.defaultValue() instanceof Number)m.put(field("allowed"),r.allowed==null?"":r.allowed.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", ")));
                for(Object choice:choices(d))m.put(field("allowed")+" · "+UiLabels.choice(String.valueOf(choice)),r.allowed==null||r.allowed.contains(choice));
                m.put(field("reason"),text(r.reason));m.put(field("dimension"),text(r.dimension));m.put(field("player"),text(r.player));m.put(field("permission"),text(r.permission));return m;}
            List<?> choices(SettingDefinition d){return d.defaultValue() instanceof Boolean?List.of(false,true):d.choices();}
            public List<PropertySpec> properties(String target){if(!TARGET.equals(target))return null;var r=current();if(r==null||!registry().containsKey(r.key))return List.of();var d=registry().get(r.key);List<PropertySpec> specs=new ArrayList<>();
                specs.add(PropertySpec.builder(field("key"),PropertyKind.STRING).defaultValue("").build());specs.add(PropertySpec.builder(field("mode"),PropertyKind.CHOICE).defaultValue("force").choices("force","limit","default").build());
                PropertyKind kind=d.defaultValue() instanceof Boolean?PropertyKind.BOOLEAN:d.defaultValue() instanceof Integer?PropertyKind.INTEGER:d.defaultValue() instanceof Number?PropertyKind.DECIMAL:d.choices().isEmpty()?PropertyKind.STRING:PropertyKind.CHOICE;
                var value=PropertySpec.builder(field("value"),kind).defaultValue(d.defaultValue());if(d.min()!=null&&d.max()!=null)value.range(d.min(),d.max());if(!d.choices().isEmpty())value.choices(d.choices().toArray(String[]::new));specs.add(value.build());
                if(d.defaultValue() instanceof Number)for(String n:List.of("min","max")){specs.add(PropertySpec.builder(field("use_"+n),PropertyKind.BOOLEAN).defaultValue(false).build());var bound=PropertySpec.builder(field(n),PropertyKind.DECIMAL).defaultValue(0.0);if(d.min()!=null&&d.max()!=null)bound.range(d.min(),d.max());specs.add(bound.build());}
                if(d.defaultValue() instanceof Number)specs.add(PropertySpec.builder(field("allowed"),PropertyKind.STRING).defaultValue("").build());
                for(Object choice:choices(d))specs.add(PropertySpec.builder(field("allowed")+" · "+UiLabels.choice(String.valueOf(choice)),PropertyKind.BOOLEAN).defaultValue(true).build());
                for(String n:List.of("reason","dimension","player","permission"))specs.add(PropertySpec.builder(field(n),PropertyKind.STRING).defaultValue("").build());return specs;}
            public boolean writable(String target,String property){return !property.equals(field("key"));}
            String nullable(Object o){String s=String.valueOf(o).trim();return s.isEmpty()?null:s;}
            Object parse(Object o){String s=nullable(o);return s==null?null:GSON.fromJson(s,Object.class);}
            void write(Map m){var r=current();if(r==null)return;try{var d=registry().get(r.key);Object value=d.normalize(m.get(field("value")));Object min=Boolean.TRUE.equals(m.get(field("use_min")))?m.get(field("min")):null,max=Boolean.TRUE.equals(m.get(field("use_max")))?m.get(field("max")):null;List<Object> allowed=new ArrayList<>();for(Object choice:choices(d))if(Boolean.TRUE.equals(m.get(field("allowed")+" · "+UiLabels.choice(String.valueOf(choice)))))allowed.add(choice);if(d.defaultValue() instanceof Number){String input=Objects.toString(m.get(field("allowed")),"").trim();if(!input.isEmpty())for(String part:input.split(","))allowed.add(d.normalize(Double.parseDouble(part.trim())));}r.mode=String.valueOf(m.get(field("mode")));r.value=value;r.min=min;r.max=max;r.allowed=d.defaultValue() instanceof Number?(allowed.isEmpty()?null:allowed):(allowed.size()==choices(d).size()?null:allowed);r.reason=nullable(m.get(field("reason")));r.dimension=nullable(m.get(field("dimension")));r.player=nullable(m.get(field("player")));r.permission=nullable(m.get(field("permission")));dirty=true;status="";}catch(RuntimeException e){status=Objects.toString(e.getMessage(),"");}}
            void validate(){for(var r:policy.rules){var d=registry().get(r.key);if(d==null)throw new IllegalArgumentException(Component.translatable("yangworldmap.ui.policy_unknown_key",r.key).getString());if(!List.of("force","limit","default").contains(r.mode))throw new IllegalArgumentException(t("policy_invalid_mode").getString());if(!r.mode.equals("limit"))d.normalize(r.value);else{if(r.min==null&&r.max==null&&(r.allowed==null||r.allowed.isEmpty()))throw new IllegalArgumentException(t("policy_empty_limit").getString());if(r.allowed!=null&&r.allowed.isEmpty())throw new IllegalArgumentException(t("policy_empty_limit").getString());if((r.min!=null||r.max!=null)&&!(d.defaultValue() instanceof Number))throw new IllegalArgumentException(t("policy_bounds_numeric").getString());double min=r.min==null?Double.NEGATIVE_INFINITY:((Number)r.min).doubleValue(),max=r.max==null?Double.POSITIVE_INFINITY:((Number)r.max).doubleValue();if(Double.isNaN(min)||Double.isNaN(max)||min>max)throw new IllegalArgumentException(t("policy_invalid_bounds").getString());if(r.allowed!=null)for(Object value:r.allowed)d.normalize(value);}}MapSettings.validateIntersections(policy.rules);}
        }
        State s=new State();if(s.policy.rules==null)s.policy.rules=new ArrayList<>();
        return BindingContext.builder(SCHEMA).service(InspectorProperties.class,s)
            .value("category",String.class,MutableValue.of(()->s.category,v->{String next=Objects.toString(v,"");if(!Objects.equals(s.category,next)){s.category=next;s.key="";}}))
            .value("categories",List.class,()->s.registry().values().stream().map(SettingDefinition::category).distinct().map(v->Map.of("value",v,"label",Component.translatableWithFallback("yangworldmap.category."+v,v))).toList())
            .value("key",String.class,MutableValue.of(()->s.key,v->{String next=Objects.toString(v,"");if(Objects.equals(s.key,next))return;s.key=next;var r=s.current();if(r!=null&&s.registry().containsKey(next)&&!Objects.equals(r.key,next)){r.key=next;r.value=s.registry().get(next).defaultValue();r.min=null;r.max=null;r.allowed=null;s.dirty=true;}}))
            .value("keys",List.class,()->s.registry().values().stream().filter(d->d.category().equals(s.category)).map(d->Map.of("value",d.key(),"label",Component.literal(label(d.key())))).toList())
            .value("selected",String.class,MutableValue.of(()->s.selected,v->{String next=Objects.toString(v,"");if(Objects.equals(s.selected,next))return;s.selected=next;var r=s.current();if(r!=null){s.key=r.key;var d=s.registry().get(r.key);if(d!=null)s.category=d.category();}}))
            .value("rules",List.class,()->{List<Map<String,Object>> rows=new ArrayList<>();for(int i=0;i<s.policy.rules.size();i++){var r=s.policy.rules.get(i);rows.add(Map.of("value",String.valueOf(i),"label",Component.literal((i+1)+". "+label(r.key)+" · "+UiLabels.choice(r.mode))));}return rows;})
            .value("properties",Map.class,MutableValue.of(s::values,s::write)).value("status",String.class,()->s.status)
            .value("exemptOperators",Boolean.class,MutableValue.of(()->s.policy.exemptOperators,v->{s.policy.exemptOperators=v;s.dirty=true;}))
            .value("version",String.class,()->{if(live&&!s.dirty&&MapClient.get().adminPolicy().version!=s.policy.version)s.policy=MapClient.get().adminPolicy();return t("policy_version").getString()+": "+s.policy.version;})
            .action("add",a->{if(!s.registry().containsKey(s.key))return;var r=new ServerPolicy.Rule();r.key=s.key;r.mode="force";r.value=s.registry().get(s.key).defaultValue();s.policy.rules.add(r);s.selected=String.valueOf(s.policy.rules.size()-1);s.dirty=true;})
            .action("remove",a->{var r=s.current();if(r!=null){s.policy.rules.remove(r);s.selected="";s.dirty=true;}})
            .action("refresh",a->{if(live&&MapClient.get().administrator()){s.policy=MapClient.get().adminPolicy();s.dirty=false;s.selected="";ClientBridge.requestPolicy();}})
            .action("submit",a->{if(!live||!MapClient.get().administrator())return;try{s.validate();if(s.policy.version!=MapClient.get().adminPolicy().version)throw new IllegalStateException(t("policy_version_changed").getString());MapUi.openDocument(CONFIRM,confirmation(GSON.toJson(s.policy),s.policy.version));}catch(RuntimeException e){s.status=String.valueOf(e.getMessage());}}).build();
    }
}
