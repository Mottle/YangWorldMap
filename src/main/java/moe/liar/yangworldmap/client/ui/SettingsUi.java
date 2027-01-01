package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.Ui;
import dev.fallacy.lib.ui.binding.*;
import dev.fallacy.lib.ui.event.RegisterUiEvent;
import dev.fallacy.lib.ui.widget.*;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.config.*;
import java.util.*;
import net.minecraft.network.chat.Component;
import net.minecraft.core.registries.BuiltInRegistries;

/** Searchable, typed editors; stable configuration keys remain an internal persistence detail. */
final class SettingsUi {
    private static final String ID="yangworldmap:settings", TARGET="yangworldmap:settings_values", CATEGORIES="setting_categories";
    private static final com.google.gson.Gson GSON = new com.google.gson.Gson();
    private static final String PREVIEW="yangworldmap:settings_preset_preview", PREVIEW_ROWS="preset_rows";
    private static final List<String> DISPLAY_CATEGORIES = List.of("minimap", "worldmap", "cave", "waypoint", "radar", "privacy", "accessibility", "performance");
    private static final Set<String> HIDDEN_KEYS = Set.of(
        "radar.entityOverrides", "mapType.dimensionModes",
        "minimap.showTargetArrow", "death.autoNavigate",
        "terrain.allowedDimensions", "terrain.writeCache", "terrain.recordingRadius",
        "performance.cacheSizeMb", "performance.gpuCacheSizeMb",
        "profile.confirmDimensionChange", "export.enabled",
        "mapType.surfaceEnabled", "mapType.caveEnabled",
        "navigation.enabled", "navigation.clearOnArrival", "navigation.arrivalDistance", "navigation.arrivalHeight",
        "navigation.measurement", "navigation.routes", "navigation.track"
    );
    private static boolean isHidden(String key) {
        return HIDDEN_KEYS.contains(key) || key.startsWith("minimap.preset.corner.") || key.startsWith("minimap.preset.large.");
    }
    private static String displayCategory(SettingDefinition d) {
        return switch (d.category()) {
            case "layers", "terrain" -> "worldmap";
            case "death", "navigation" -> "waypoint";
            case "player" -> "radar";
            default -> d.category();
        };
    }
    private static Object resolveChoice(SettingDefinition d, Object incoming) {
        if (d.choices().isEmpty() || incoming == null) return incoming;
        String text = String.valueOf(incoming);
        if (d.choices().contains(text)) return text;
        for (String choice : d.choices()) {
            if (UiLabels.choice(choice).equals(text)) return choice;
        }
        return text;
    }
    private static final BindingSchema PREVIEW_SCHEMA=BindingSchema.builder().value("status",String.class,false).action("confirm").action("cancel")
        .collection(PREVIEW_ROWS,MapSettings.PresetChange.class,"key").field(PREVIEW_ROWS,"key",String.class).field(PREVIEW_ROWS,"value",String.class).field(PREVIEW_ROWS,"note",String.class).build();
    private static final BindingSchema SCHEMA=BindingSchema.builder()
        .value("query",String.class,true).value("category",String.class,true).value("categories",List.class,false)
        .value("properties",Map.class,true).value("info",String.class,false).value("scope",String.class,false)
        .value("preset",String.class,true).value("entities",List.class,false).value("entity",String.class,true)
        .value("selectedKey",String.class,true).value("settingKeys",List.class,false)
        .value("presets",List.class,false).value("entityHidden",Boolean.class,false)
        .collection(CATEGORIES,String.class,"key").field(CATEGORIES,"key",String.class).field(CATEGORIES,"label",String.class)
        .action("scope").action("apply").action("reset").action("resetSelected").action("previewPreset").action("applyPreset")
        .action("entityToggle").action("minimapLayout").action("selectCategory").build();
    private static Component t(String key){return Component.translatable("yangworldmap.ui."+key);}
    static void register(RegisterUiEvent event){
        event.registerDefinition(BundledLayouts.load("settings"),SCHEMA);event.registerPreview(ID,()->bindings(false));
        event.registerDefinition(BundledLayouts.load("settings_preset_preview"),PREVIEW_SCHEMA);
        event.registerPreview(PREVIEW,()->presetPreview(List.of(),()->""));
    }
    static dev.fallacy.lib.ui.api.UiNode configure(dev.fallacy.lib.ui.api.UiNode node) {
        if ("changes".equals(node.id())) {
            var columns = List.of(
                    Map.of("field", "key", "label", t("setting").getString(), "width", -1),
                    Map.of("field", "value", "label", t("preset_col_value").getString(), "width", 80),
                    Map.of("field", "note", "label", t("preset_col_note").getString(), "width", 120));
            return node.withProperty("columns", columns);
        }
        return node.children().isEmpty() ? node : node.withChildren(node.children().stream().map(SettingsUi::configure).toList());
    }
    static void open(){MapUi.openDocument(ID,bindings(true));}
    private static BindingContext presetPreview(List<MapSettings.PresetChange> changes,java.util.function.Supplier<String> confirm){
        class Rows implements ItemSource<MapSettings.PresetChange>{public long version(){return 0;}public List<MapSettings.PresetChange> items(){return changes;}public String keyOf(MapSettings.PresetChange p){return p.key();}
            public Object field(MapSettings.PresetChange p,String name){var e=p.effective();return switch(name){
                case "key"->labelText(p.key());
                case "value"->UiLabels.settingValue(e.value());
                case "note"->{
                    if (e.locked()) yield t("setting_locked_reason").getString();
                    String range = e.min()!=null||e.max()!=null?"["+Objects.toString(e.min(),"−∞")+", "+Objects.toString(e.max(),"∞")+"] ":"";
                    String allowed = e.allowed().isEmpty()?"":e.allowed().stream().map(UiLabels::settingValue).collect(java.util.stream.Collectors.joining(" / "))+" ";
                    String reason = Objects.toString(e.reason(),"");
                    yield (range+allowed+reason).trim();
                }
                default->"";
            };}}
        String[] status={changes.stream().anyMatch(p->p.effective().locked())?t("setting_locked").getString():""};
        return BindingContext.builder(PREVIEW_SCHEMA).source(PREVIEW_ROWS,MapSettings.PresetChange.class,new Rows()).value("status",String.class,()->status[0])
            .action("confirm",a->{String error=confirm.get();if(error!=null&&!error.isEmpty()){status[0]=error;return;}moe.liar.yangworldmap.client.platform.UiWindows.closeActive();}).action("cancel",a->moe.liar.yangworldmap.client.platform.UiWindows.closeActive()).build();
    }
    static Object displayedValue(MapSettings settings, String key, boolean worldScope, String instanceId, String dimension) {
        var active = settings.effective(key, instanceId, dimension);
        if (active.locked()) return active.value();
        return settings.effective(key, worldScope ? instanceId : null, dimension).value();
    }
    private static String labelText(String key){String fallback=key.substring(key.indexOf('.')+1).replace('.', ' ').replaceAll("([a-z])([A-Z])","$1 $2");return Component.translatableWithFallback("yangworldmap.setting."+key,fallback).getString();}
    private static BindingContext bindings(boolean live){
        class State implements InspectorProperties {
            String query="", category="minimap", preset="standard", entity="", info="", selectedKey="", confirmResetCategory; boolean world; long categoryRevision;
            Map<String,Object> staged=new LinkedHashMap<>();
            String stagedWorld;
            final Map<String,String> names=new LinkedHashMap<>();
            MapClient client(){return live?MapClient.get():null;}
            boolean syncWorld(){String current=world&&live?client().instanceId():null;if(Objects.equals(stagedWorld,current))return false;staged.clear();stagedWorld=current;info="";confirmResetCategory=null;return true;}
            Map<String,SettingDefinition> registry(){return live?client().settings().registry():Map.of("minimap.enabled",new SettingDefinition("minimap.enabled",true,"minimap",null,null,List.of()));}
            String label(String key){return labelText(key);}
            Map<String,Object> values(){syncWorld();Map<String,Object> values=new LinkedHashMap<>();names.clear();for(var d:registry().values())if(matches(d)){
                String name=label(d.key());if(names.containsKey(name))name=name+" ("+d.key()+")";names.put(name,d.key());
                Object value=staged.containsKey(d.key())?staged.get(d.key()):live?displayedValue(client().settings(),d.key(),world,client().instanceId(),client().dimension()):d.defaultValue();
                if(!d.choices().isEmpty()&&value!=null)value=UiLabels.choice(String.valueOf(value));
                values.put(name,value);
            }return values;}
            List<String> visibleCategories(){
                Set<String> present=new HashSet<>();
                for(var d:registry().values()) if(!isHidden(d.key())) present.add(displayCategory(d));
                List<String> ordered=new ArrayList<>();
                for(String c:DISPLAY_CATEGORIES) if(present.contains(c)) ordered.add(c);
                return ordered;
            }
            String categoryLabel(){return Component.translatableWithFallback("yangworldmap.category."+category,category).getString();}
            String displayInfo(){
                String status=Objects.toString(info,"");
                if(query.isBlank())return status;
                String resetScope=t("reset_page").getString()+" · "+categoryLabel();
                return status.isBlank()?resetScope:resetScope+" · "+status;
            }
            boolean matches(SettingDefinition d){return !isHidden(d.key())&&(category.isEmpty()||!query.isBlank()||category.equals(displayCategory(d)))&&(query.isBlank()||(label(d.key())+" "+d.key()).toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT)));}
            @Override public List<PropertySpec> properties(String target){if(!TARGET.equals(target))return null;values();List<PropertySpec> specs=new ArrayList<>();for(var entry:names.entrySet()){
                var d=registry().get(entry.getValue());var e=live?client().settings().effective(d.key(),client().instanceId(),client().dimension()):null;
                // Players see why a value is locked or which range it accepts; sources and raw limits stay internal.
                String reasonSuffix = e != null && e.reason() != null && !e.reason().isBlank() ? " · " + e.reason() : "";
                String description;
                if (e != null && e.locked()) {
                    description = t("setting_locked_reason").getString() + reasonSuffix;
                } else if (d.min() != null && d.max() != null) {
                    description = Component.translatable("yangworldmap.ui.setting_range",
                            WaypointDraft.format(e != null && e.min() instanceof Number n ? n.doubleValue() : d.min()),
                            WaypointDraft.format(e != null && e.max() instanceof Number n ? n.doubleValue() : d.max())).getString() + reasonSuffix;
                } else if (e != null && !e.allowed().isEmpty() && !reasonSuffix.isEmpty()) {
                    description = e.reason();
                } else {
                    description = "";
                }
                PropertyKind kind=d.defaultValue() instanceof Boolean?PropertyKind.BOOLEAN:d.defaultValue() instanceof Integer?PropertyKind.INTEGER:d.defaultValue() instanceof Number?PropertyKind.DECIMAL:d.choices().isEmpty()?PropertyKind.STRING:PropertyKind.CHOICE;
                Object defaultVal=!d.choices().isEmpty()&&d.defaultValue()!=null?UiLabels.choice(String.valueOf(d.defaultValue())):d.defaultValue();
                var spec=PropertySpec.builder(entry.getKey(),kind).defaultValue(defaultVal).description(description);
                Double min=d.min(),max=d.max();
                if(e!=null&&e.min() instanceof Number bound)min=bound.doubleValue();
                if(e!=null&&e.max() instanceof Number bound)max=bound.doubleValue();
                if(min!=null&&max!=null)spec.range(min,max);
                if(!d.choices().isEmpty()){
                    var rawChoices=e!=null&&!e.allowed().isEmpty()?e.allowed().stream().map(String::valueOf).toList():d.choices();
                    spec.choices(rawChoices.stream().map(UiLabels::choice).toArray(String[]::new));
                }
                specs.add(spec.build());
            }return specs;}
            @Override public boolean writable(String target,String property){String key=names.get(property);return !live||key!=null&&!client().settings().effective(key,client().instanceId(),client().dimension()).locked();}
            /** Edits take effect immediately, like vanilla options; there is no separate apply step. */
            void write(Map value){if(syncWorld())return;Map<String,Object> pending=new LinkedHashMap<>();for(Object object:value.entrySet()){var e=(Map.Entry)object;String key=names.get(String.valueOf(e.getKey()));if(key!=null&&writable(TARGET,String.valueOf(e.getKey()))){Object resolved=resolveChoice(registry().get(key),e.getValue());if(!Objects.equals(current(key),resolved))pending.put(key,resolved);}}if(!pending.isEmpty()&&live)save(pending);}
            Object current(String key){syncWorld();return staged.containsKey(key)?staged.get(key):live?displayedValue(client().settings(),key,world,client().instanceId(),client().dimension()):registry().get(key).defaultValue();}
            void apply(){ save(staged); }
            boolean save(Map<String,Object> edits){
                var c=client();
                if(c==null)return false;
                syncWorld();
                try {
                    if(world&&c.instanceId()==null)throw new IllegalStateException(t("select_world").getString());
                    c.settings().saveEdits(world?c.instanceId():null,c.instanceId(),c.dimension(),edits);
                } catch(RuntimeException ex) {
                    if(edits!=staged)staged.putAll(edits);
                    String message=Objects.toString(ex.getMessage(),"");
                    info=registry().containsKey(message)?t("setting_locked").getString()+": "+label(message):message;
                    return false;
                }
                if(edits==staged)staged.clear();else staged.keySet().removeAll(edits.keySet());
                info=t("saved").getString();
                MapUi.refreshHud();
                return true;
            }
            void resetSelected() {
                var c = client();
                if (c == null || !registry().containsKey(selectedKey)) return;
                syncWorld();
                try {
                    if (world && c.instanceId() == null) {
                        throw new IllegalStateException(t("select_world").getString());
                    }
                    if (c.settings().effective(selectedKey, c.instanceId(), c.dimension()).locked()) {
                        throw new IllegalStateException(t("setting_locked").getString() + ": " + label(selectedKey));
                    }
                    c.settings().saveEdit(world ? c.instanceId() : null, c.instanceId(), c.dimension(), selectedKey, null, true);
                    staged.remove(selectedKey);
                    info = t("saved").getString();
                    MapUi.refreshHud();
                } catch (RuntimeException ex) {
                    info = Objects.toString(ex.getMessage(), "");
                }
            }

            void reset() {
                var c = client();
                if (c == null) return;
                syncWorld();
                if (!Objects.equals(confirmResetCategory, category)) {
                    confirmResetCategory = category;
                    info = t("reset_confirm").getString() + (query.isBlank() ? "" : " · " + categoryLabel());
                    return;
                }
                confirmResetCategory = null;
                try {
                    if (world && c.instanceId() == null) {
                        throw new IllegalStateException(t("select_world").getString());
                    }
                    var keys = new ArrayList<>(registry().values().stream()
                            .filter(d -> !isHidden(d.key()) && category.equals(displayCategory(d)))
                            .map(SettingDefinition::key).toList());
                    if ("radar".equals(category)) keys.add("radar.entityOverrides");
                    c.settings().saveResets(world ? c.instanceId() : null, c.instanceId(), c.dimension(), keys);
                    staged.clear();
                    info = t("saved").getString() + (query.isBlank() ? "" : " · " + categoryLabel());
                    MapUi.refreshHud();
                } catch (RuntimeException ex) {
                    info = Objects.toString(ex.getMessage(), "");
                }
            }

        }
        State s=new State();
        Runnable preview=()->{
            if(!live)return;
            var c=s.client();
            boolean world=s.world;
            String preset=s.preset, policyInstance=c.instanceId(), dimension=c.dimension();
            if(world&&policyInstance==null){s.info=t("select_world").getString();return;}
            String instance=world?policyInstance:null;
            var changes=c.settings().previewPreset(preset,instance,policyInstance,dimension);
            MapUi.openDocument(PREVIEW,presetPreview(changes,()->{
                String conflict=t("preset_changed_or_locked").getString();
                if(world!=s.world||!Objects.equals(policyInstance,c.instanceId())||!Objects.equals(dimension,c.dimension()))return conflict;
                var current=c.settings().previewPreset(preset,instance,policyInstance,dimension);
                if(!current.equals(changes)||current.stream().anyMatch(p->p.effective().locked()))return conflict;
                var edits=new LinkedHashMap<String,Object>();
                for(var change:current)edits.put(change.key(),change.after());
                return s.save(edits)?"":s.info;
            }));
        };
        TreeSource<String> categories=new TreeSource<>(){
            public long version(){return s.categoryRevision;}
            public List<String> roots(){return s.visibleCategories();}
            public String keyOf(String item){return item;} public List<String> children(String item){return List.of();} public boolean expanded(String item){return false;}
            public Object field(String item,String name){return name.equals("key")?item:(item.equals(s.category)?"» ":"   ")+Component.translatableWithFallback("yangworldmap.category."+item,item).getString();}
        };
        return BindingContext.builder(SCHEMA).service(InspectorProperties.class,s).treeSource(CATEGORIES,String.class,categories)
            .value("presets",List.class,()->java.util.stream.Stream.of("standard","minimal_hud","low_performance","fair_play").map(p->Map.<String,Object>of("value",p,"label",t("preset."+p).getString())).toList())
            .value("entityHidden",Boolean.class,()->!"radar".equals(s.category))
            .action("selectCategory",a->{String k=Objects.toString(a.value(),"");if(!k.isEmpty()){s.category=k;s.categoryRevision++;s.query="";s.info="";s.confirmResetCategory=null;}})
            // Searching looks across every category.
            .value("query",String.class,MutableValue.of(()->s.query,v->{if(!Objects.equals(s.query,v)){s.query=v;s.info="";s.confirmResetCategory=null;}}))
            .value("category",String.class,MutableValue.of(()->s.category,v->{if(!Objects.equals(s.category,v)){s.category=v;s.categoryRevision++;s.info="";s.confirmResetCategory=null;}}))
            .value("categories",List.class,()->s.visibleCategories().stream().map(k->Map.of("value",k,"label",Component.translatableWithFallback("yangworldmap.category."+k,k))).toList())
            .value("properties",Map.class,MutableValue.of(s::values,s::write)).value("info",String.class,s::displayInfo)
            .value("scope",String.class,()->t(s.world?"world_scope":"global_scope").getString())
            .value("preset",String.class,MutableValue.of(()->s.preset,v->s.preset=v))
            .value("selectedKey",String.class,MutableValue.of(()->s.selectedKey,v->s.selectedKey=v))
            .value("settingKeys",List.class,()->s.registry().values().stream().filter(s::matches).map(d->Map.of("value",d.key(),"label",Component.literal(s.label(d.key())))).toList())
            .value("entity",String.class,MutableValue.of(()->s.entity,v->s.entity=v))
            .value("entities",List.class,()->BuiltInRegistries.ENTITY_TYPE.entrySet().stream().map(e->Map.of("value",e.getKey().identifier().toString(),"label",e.getValue().getDescription())).toList())
            .action("scope",a->{s.world=!s.world;s.staged.clear();s.syncWorld();})
            .action("apply",a->s.apply()).action("reset",a->s.reset()).action("resetSelected",a->s.resetSelected())
            .action("previewPreset",a->preview.run())
            .action("minimapLayout",a->{if(live)MapUi.openHudEditor();})
            .action("applyPreset",a->preview.run())
            .action("entityToggle", a -> {
                if (!live || s.entity.isBlank()) return;
                try {
                    String key = "radar.entityOverrides";
                    String raw = Objects.toString(s.current(key), "");
                    var object = com.google.gson.JsonParser.parseString(raw.isBlank() ? "{}" : raw).getAsJsonObject();
                    boolean visible = !object.has(s.entity)
                            || !object.get(s.entity).isJsonPrimitive()
                            || !object.get(s.entity).getAsJsonPrimitive().isBoolean()
                            || object.get(s.entity).getAsBoolean();
                    object.addProperty(s.entity, !visible);
                    if (s.save(Map.of(key, GSON.toJson(object)))) {
                        String label = BuiltInRegistries.ENTITY_TYPE.entrySet().stream()
                                .filter(e -> e.getKey().identifier().toString().equals(s.entity))
                                .findFirst()
                                .map(e -> e.getValue().getDescription().getString())
                                .orElse(s.entity);
                        s.info = Component.translatable(
                                !visible ? "yangworldmap.ui.entity_shown" : "yangworldmap.ui.entity_hidden",
                                label).getString();
                    }
                } catch (RuntimeException ex) {
                    s.info = ex.getMessage();
                }
            }).build();
    }
}
