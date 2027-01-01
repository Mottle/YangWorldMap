package moe.liar.yangworldmap.client.ui;

import com.google.gson.*;
import dev.fallacy.lib.ui.Ui;
import dev.fallacy.lib.ui.binding.*;
import dev.fallacy.lib.ui.event.RegisterUiEvent;
import dev.fallacy.lib.ui.widget.*;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.platform.UiWindows;
import moe.liar.yangworldmap.config.*;
import moe.liar.yangworldmap.network.ClientBridge;
import moe.liar.yangworldmap.network.Network;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import java.util.*;

final class PolicyUi {
    private static final String ID="yangworldmap:policy", CONFIRM="yangworldmap:policy_confirm", TARGET="yangworldmap:policy_rule";
    private static final Gson GSON=new GsonBuilder().setPrettyPrinting().create();
    private static final Gson COMPACT_GSON=new Gson();
    private static final BindingSchema SCHEMA=BindingSchema.builder().value("category",String.class,true).value("categories",List.class,false)
            .value("key",String.class,true).value("keys",List.class,false).value("selected",String.class,true).value("rules",List.class,false)
            .value("properties",Map.class,true).value("status",String.class,false).value("version",String.class,false).value("exemptOperators",Boolean.class,true)
            .action("add").action("remove").action("refresh").action("submit").build();
    private static final BindingSchema CONFIRM_SCHEMA=BindingSchema.builder().value("preview",String.class,false).action("confirm").action("cancel").build();
    private PolicyUi() {}
    private static Component t(String key){return Component.translatable("yangworldmap.ui."+key);}
    static void register(RegisterUiEvent event){
        event.registerDefinition(BundledLayouts.load("policy"),SCHEMA); event.registerPreview(ID,()->bindings(false));
        event.registerDefinition(BundledLayouts.load("policy_confirm"),CONFIRM_SCHEMA);
        event.registerPreview(CONFIRM,()->confirmation(null,null,0,()->{},ignored->{}));
    }
    private static BindingContext confirmation(String preview,String wirePayload,long version,Runnable onSubmitted,java.util.function.Consumer<String> onError){
        return BindingContext.builder(CONFIRM_SCHEMA).value("preview",String.class,()->t("policy_confirm").getString()+"\n"+(preview==null?"":preview))
                .action("confirm",a->{
                    if(wirePayload!=null && MapClient.get().canManagePolicy()) {
                        if(MapClient.get().adminPolicyVersion()!=version) {
                            onError.accept(t("policy_version_changed").getString());
                        } else {
                            try { ClientBridge.updatePolicy(wirePayload); onSubmitted.run(); }
                            catch(RuntimeException ex) { onError.accept(Objects.toString(ex.getMessage(),"Policy submit failed")); }
                        }
                    }
                    UiWindows.closeActive();
                })
                .action("cancel",a->UiWindows.closeActive()).build();
    }
    static void open(){if(!MapClient.get().canManagePolicy())return;ClientBridge.requestPolicy();MapUi.openDocument(ID,bindings(true));}
    private static String label(String key){String fallback=key.replace('.',' ').replaceAll("([a-z])([A-Z])","$1 $2");return Component.translatableWithFallback("yangworldmap.setting."+key,fallback).getString();}
    private static BindingContext bindings(boolean live){
        class State implements InspectorProperties {
            ServerPolicy policy=live?MapClient.get().adminPolicy():new ServerPolicy(); String category="minimap", key="", selected="", status=""; boolean dirty, submitting; long submittedErrorSeq;
            Map<String,SettingDefinition> registry(){return live?MapClient.get().settings().registry():Map.of("minimap.enabled",new SettingDefinition("minimap.enabled",true,"minimap",null,null,List.of()));}
            ServerPolicy.Rule current() {
                try {
                    int i = Integer.parseInt(selected);
                    return i >= 0 && i < policy.rules.size() ? policy.rules.get(i) : null;
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            String field(String name){return Component.translatableWithFallback("yangworldmap.ui.policy_field_"+name,name).getString();}
            String text(String s){return s==null?"":s;}
            Object displayValue(SettingDefinition d, Object raw) {
                if (raw == null) return d.defaultValue();
                try {
                    return d.normalize(raw);
                } catch (RuntimeException ex) {
                    return raw;
                }
            }
            String formatAllowedNumber(SettingDefinition d, Object value) {
                if (value instanceof Number n) {
                    double num = n.doubleValue();
                    if (d.defaultValue() instanceof Integer && Double.isFinite(num) && num == Math.rint(num)) {
                        return Integer.toString((int) num);
                    }
                    return WaypointDraft.format(num);
                }
                return String.valueOf(value);
            }
            Map<String,Object> values(){Map<String,Object> m=new LinkedHashMap<>();var r=current();if(r==null)return m;var d=registry().get(r.key);if(d==null)return m;
                m.put(field("key"),label(r.key));m.put(field("mode"),text(r.mode));m.put(field("value"),displayValue(d,r.value));
                if(d.defaultValue() instanceof Number){m.put(field("use_min"),r.min!=null);m.put(field("min"),r.min==null?Objects.requireNonNullElse(d.min(),0.0):r.min);m.put(field("use_max"),r.max!=null);m.put(field("max"),r.max==null?Objects.requireNonNullElse(d.max(),0.0):r.max);}
                if(d.defaultValue() instanceof Number)m.put(field("allowed"),r.allowed==null?"":r.allowed.stream().map(v->formatAllowedNumber(d,v)).collect(java.util.stream.Collectors.joining(", ")));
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
            String nullable(Object o){if(o==null)return null;String s=String.valueOf(o).trim();return s.isEmpty()?null:s;}
            void write(Map m) {
                var r = current();
                if (r == null) return;
                try {
                    var d = registry().get(r.key);
                    Object value = d.normalize(m.get(field("value")));
                    Object min = Boolean.TRUE.equals(m.get(field("use_min"))) ? m.get(field("min")) : null;
                    Object max = Boolean.TRUE.equals(m.get(field("use_max"))) ? m.get(field("max")) : null;
                    List<Object> allowed = new ArrayList<>();
                    for (Object choice : choices(d)) {
                        if (Boolean.TRUE.equals(m.get(field("allowed") + " · " + UiLabels.choice(String.valueOf(choice))))) {
                            allowed.add(choice);
                        }
                    }
                    if (d.defaultValue() instanceof Number) {
                        String input = Objects.toString(m.get(field("allowed")), "").trim();
                        if (!input.isEmpty()) {
                            for (String part : input.split(",")) {
                                allowed.add(d.normalize(Double.parseDouble(part.trim())));
                            }
                        }
                    }
                    r.mode = String.valueOf(m.get(field("mode")));
                    if ("limit".equals(r.mode)) {
                        r.value = null;
                        r.min = min;
                        r.max = max;
                        r.allowed = d.defaultValue() instanceof Number
                                ? (allowed.isEmpty() ? null : allowed)
                                : (allowed.size() == choices(d).size() ? null : allowed);
                    } else {
                        r.value = value;
                        r.min = null;
                        r.max = null;
                        r.allowed = null;
                    }
                    r.reason = nullable(m.get(field("reason")));
                    r.dimension = nullable(m.get(field("dimension")));
                    r.player = nullable(m.get(field("player")));
                    r.permission = nullable(m.get(field("permission")));
                    dirty = true;
                    submitting = false;
                    status = "";
                } catch (RuntimeException e) {
                    status = Objects.toString(e.getMessage(), "");
                }
            }
            void validate(){
                if (policy.rules.size() > 128 || COMPACT_GSON.toJson(policy).length() > Network.MAX_POLICY_JSON) {
                    throw new IllegalArgumentException(t("policy_too_large").getString());
                }
                List<ServerPolicy.Rule> applicableRules = new ArrayList<>();
                for(var r:policy.rules){
                    if (r == null || r.key == null || r.mode == null) throw new IllegalArgumentException(t("policy_invalid_mode").getString());
                    if (r.reason != null && r.reason.length() > 256) throw new IllegalArgumentException(t("policy_reason_too_long").getString());
                    if (r.dimension != null && (r.dimension.length() > 128 || Identifier.tryParse(r.dimension) == null)) {
                        throw new IllegalArgumentException(t("policy_invalid_dimension").getString());
                    }
                    if (r.player != null) {
                        try {
                            r.player = UUID.fromString(r.player).toString();
                        } catch (IllegalArgumentException ex) {
                            throw new IllegalArgumentException(t("policy_invalid_player").getString());
                        }
                    }
                    if (r.permission != null && r.permission.length() > 128) {
                        throw new IllegalArgumentException(t("policy_invalid_permission").getString());
                    }
                    // Preserve unknown keys/modes from newer server versions instead of blocking other edits.
                    if (!ServerPolicyValidator.isApplicable(r, registry())) continue;
                    String error=ServerPolicyValidator.validateRule(r,registry(),true,true);
                    if(error==null) {
                        applicableRules.add(r);
                        continue;
                    }
                    throw new IllegalArgumentException(switch(error){
                        case "unknown_key" -> Component.translatable("yangworldmap.ui.policy_unknown_key",r.key).getString();
                        case "invalid_mode", "invalid_rule" -> t("policy_invalid_mode").getString();
                        case "empty_limit" -> t("policy_empty_limit").getString();
                        case "bounds_numeric" -> t("policy_bounds_numeric").getString();
                        case "invalid_value", "invalid_allowed" -> Component.translatableWithFallback("yangworldmap.ui.policy_invalid_value","Invalid setting value").getString();
                        default -> t("policy_invalid_bounds").getString();
                    });
                }
                MapSettings.validateIntersections(applicableRules);
            }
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
            .value("exemptOperators",Boolean.class,MutableValue.of(()->s.policy.exemptOperators,v->{s.policy.exemptOperators=v;s.dirty=true;s.submitting=false;}))
            .value("version",String.class,()->{
                if (live) {
                    MapClient client = MapClient.get();
                    if (s.submitting && client.policyErrorSequence() != s.submittedErrorSeq) {
                        s.submitting = false;
                        s.status = client.lastPolicyError();
                    } else if (client.adminPolicyVersion() != s.policy.version && (!s.dirty || s.submitting)) {
                        s.policy = client.adminPolicy();
                        if (s.policy.rules == null) s.policy.rules = new ArrayList<>();
                        if (s.current() == null) s.selected = "";
                        s.dirty = false;
                        s.submitting = false;
                        s.status = "";
                    }
                }
                return t("policy_version").getString() + ": " + s.policy.version;
            })
            .action("add",a->{if(!s.registry().containsKey(s.key))return;var r=new ServerPolicy.Rule();r.key=s.key;r.mode="force";r.value=s.registry().get(s.key).defaultValue();s.policy.rules.add(r);s.selected=String.valueOf(s.policy.rules.size()-1);s.dirty=true;s.submitting=false;})
            .action("remove",a->{try{int i=Integer.parseInt(s.selected);if(i>=0&&i<s.policy.rules.size()){s.policy.rules.remove(i);s.selected="";s.dirty=true;s.submitting=false;}}catch(NumberFormatException ignored){}})
            .action("refresh",a->{if(live&&MapClient.get().canManagePolicy()){s.policy=MapClient.get().adminPolicy();if(s.policy.rules==null)s.policy.rules=new ArrayList<>();s.dirty=false;s.submitting=false;s.status="";s.selected="";ClientBridge.requestPolicy();}})
            .action("submit",a->{if(!live||!MapClient.get().canManagePolicy())return;try{s.validate();if(s.policy.version!=MapClient.get().adminPolicyVersion())throw new IllegalStateException(t("policy_version_changed").getString());MapUi.openDocument(CONFIRM,confirmation(GSON.toJson(s.policy),COMPACT_GSON.toJson(s.policy),s.policy.version,()->{s.submitting=true;s.submittedErrorSeq=MapClient.get().policyErrorSequence();s.status=t("policy_sent").getString();},msg->s.status=msg));}catch(RuntimeException e){s.status=String.valueOf(e.getMessage());}}).build();
    }
}
