package moe.liar.yangworldmap.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.lang.reflect.Type;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import moe.liar.yangworldmap.core.AtomicFiles;
import moe.liar.yangworldmap.cache.MapFrameBudget;

/** User settings and a transient, transport-independent server policy snapshot. */
public final class MapSettings {
    public record Effective(Object value, Object requested, String source, boolean locked, String reason,
                            Object min, Object max, List<Object> allowed) {}
    public record PresetChange(String key, Object before, Object after, Effective effective) {}
    /** Raw local overrides and the revision at which they were captured. */
    public record LocalSnapshot(long revision, Map<String, Object> values) {
        public LocalSnapshot { values = Collections.unmodifiableMap(new LinkedHashMap<>(values)); }
    }
    private record CacheKey(String key, String instance, String dimension, String player,
                            Set<String> permissions, int operatorLevel) {}
    private static final System.Logger LOG = System.getLogger(MapSettings.class.getName());
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Map<String, SettingDefinition> REGISTRY = createRegistry();
    private static final Map<String, Map<String, Object>> PRESETS = createPresets();
    private final Path file;
    private final Map<String, Object> global = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> worlds = new LinkedHashMap<>();
    // Hot path for the current client view. Policy and player changes invalidate both caches.
    private final Map<String, Effective> viewSettings = new HashMap<>();
    private String viewInstance, viewDimension;
    private final Map<CacheKey, Effective> effectiveCache = new LinkedHashMap<>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<CacheKey, Effective> eldest) { return size() > 2048; }
    };
    private long revision;
    private ServerPolicy policy = new ServerPolicy();
    private boolean readOnly;
    private String player;
    private Set<String> permissions = Set.of();
    private int operatorLevel;

    public MapSettings(Path root) {
        file = Objects.requireNonNull(root).resolve("settings.json");
        load();
    }

    public static Map<String, SettingDefinition> definitions() { return REGISTRY; }
    public Map<String, SettingDefinition> registry() { return REGISTRY; }
    public Set<String> presets() { return PRESETS.keySet(); }
    public synchronized Object get(String key, String instance, String dimension) { return effective(key, instance, dimension).value(); }
    public synchronized <T> T get(SettingKey<T> key, String instance, String dimension) { return key.type().cast(get(key.id(), instance, dimension)); }
    public boolean bool(String key, String instance, String dimension) { return (Boolean) get(key, instance, dimension); }
    public int integer(String key, String instance, String dimension) { return (Integer) get(key, instance, dimension); }
    public double decimal(String key, String instance, String dimension) { return ((Number) get(key, instance, dimension)).doubleValue(); }
    public String text(String key, String instance, String dimension) { return (String) get(key, instance, dimension); }
    public synchronized boolean isReadOnly() { return readOnly; }
    public synchronized long revision() { return revision; }
    public synchronized Map<String,Object> globalValues() { return new LinkedHashMap<>(global); }
    public synchronized Map<String,Object> worldValues(String instance) { return new LinkedHashMap<>(worlds.getOrDefault(instance,Map.of())); }
    /** Null instance selects global overrides; otherwise selects that world's overrides. */
    public synchronized LocalSnapshot localSnapshot(String instance) {
        return new LocalSnapshot(revision, instance == null ? global : worlds.getOrDefault(instance, Map.of()));
    }
    /** Returns the raw override, or null if this scope has no override for the key. */
    public synchronized Object localValue(String instance, String key) {
        definition(key);
        return instance == null ? global.get(key) : worlds.getOrDefault(instance, Map.of()).get(key);
    }
    public synchronized void setLocal(String instance, String key, Object value) {
        if (instance == null) setGlobal(key, value); else setWorld(instance, key, value);
    }
    public synchronized <T> void setLocal(String instance, SettingKey<T> key, T value) {
        setLocal(instance, key.id(), value);
    }
    public synchronized void resetLocal(String instance, String key) {
        if (instance == null) resetGlobal(key); else resetWorld(instance, key);
    }
    private void invalidate() { revision++; effectiveCache.clear(); viewSettings.clear(); }
    public synchronized void setGlobal(String key, Object value) {
        Object normalized = definition(key).normalize(value);
        if (!Objects.equals(global.put(key, normalized), normalized)) invalidate();
    }
    public synchronized <T> void setGlobal(SettingKey<T> key, T value) { setGlobal(key.id(), value); }
    public synchronized void setWorld(String instance, String key, Object value) {
        Objects.requireNonNull(instance, "instance");
        Object normalized = definition(key).normalize(value);
        if (!Objects.equals(worlds.computeIfAbsent(instance, ignored -> new LinkedHashMap<>()).put(key, normalized), normalized)) invalidate();
    }
    public synchronized <T> void setWorld(String instance, SettingKey<T> key, T value) { setWorld(instance, key.id(), value); }
    public synchronized void resetWorld(String instance, String key) {
        definition(key);
        Map<String, Object> values = worlds.get(instance);
        if (values != null) { if (values.remove(key) != null) invalidate(); if (values.isEmpty()) worlds.remove(instance); }
    }
    public synchronized void resetWorld(String instance, SettingKey<?> key) { resetWorld(instance, key.id()); }
    public synchronized void resetGlobal(String key) { definition(key); if (global.remove(key) != null) invalidate(); }
    public synchronized void resetGlobal(SettingKey<?> key) { resetGlobal(key.id()); }

    /** Persist a UI edit atomically with respect to the in-memory settings. */
    public synchronized void saveEdit(String instance, String dimension, String key, Object value, boolean reset) {
        saveEdit(instance, instance, dimension, key, value, reset);
    }
    public synchronized void saveEdit(String instance, String policyInstance, String dimension, String key, Object value, boolean reset) {
        if (effective(key, policyInstance, dimension).locked()) throw new IllegalStateException("Setting locked by server: " + key);
        transaction(() -> {
            if (instance == null) {
                if (reset) resetGlobal(key); else setGlobal(key, value);
            } else {
                if (reset) resetWorld(instance, key); else setWorld(instance, key, value);
            }
        });
    }

    /** Save a group of local overrides as one transaction, checking policy in the active world. */
    public synchronized void saveEdits(String scopeInstance, String policyInstance, String dimension, Map<String, Object> edits) {
        for (String key : edits.keySet()) {
            if (effective(key, policyInstance, dimension).locked()) throw new IllegalStateException(key);
        }
        transaction(() -> edits.forEach((key, value) -> setLocal(scopeInstance, key, value)));
    }

    /** Reset the requested keys in one transaction, leaving policy-locked keys alone. */
    public synchronized void saveResets(String scopeInstance, String policyInstance, String dimension, Collection<String> keys) {
        List<String> unlocked = new ArrayList<>();
        for (String key : keys) if (!effective(key, policyInstance, dimension).locked()) unlocked.add(key);
        transaction(() -> unlocked.forEach(key -> resetLocal(scopeInstance, key)));
    }

    /** Persist only preset entries that are not forced by the current server policy. */
    public synchronized void savePreset(String preset, String instance, String dimension) {
        transaction(() -> {
            for (var entry : preset(preset).entrySet()) {
                if (effective(entry.getKey(), instance, dimension).locked()) continue;
                if (instance == null) setGlobal(entry.getKey(), entry.getValue());
                else setWorld(instance, entry.getKey(), entry.getValue());
            }
        });
    }

    private void transaction(Runnable edit) {
        Map<String, Object> oldGlobal = new LinkedHashMap<>(global);
        Map<String, Map<String, Object>> oldWorlds = new LinkedHashMap<>();
        worlds.forEach ( (key, values) -> oldWorlds.put(key, new LinkedHashMap<>(values)) );
        try {
            edit.run();
            save();
        } catch (RuntimeException failure) {
            global.clear(); global.putAll(oldGlobal);
            worlds.clear(); worlds.putAll(oldWorlds);
            invalidate();
            throw failure;
        }
    }

    /** Set the identity supplied by the caller's permission system. Null player means unknown. */
    public synchronized void setPolicyContext(String player, Collection<String> permissions) {
        setPolicyContext(player, permissions, 0);
    }
    public synchronized void setPolicyContext(String player, Collection<String> permissions, int operatorLevel) {
        Set<String> newPermissions = permissions == null ? Set.of() : Set.copyOf(permissions);
        if (!Objects.equals(this.player, player) || !this.permissions.equals(newPermissions) || this.operatorLevel != operatorLevel) invalidate();
        this.player = player;
        this.permissions = newPermissions;
        this.operatorLevel = operatorLevel;
    }
    public synchronized void setServerPolicy(ServerPolicy snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        ServerPolicy copy = new ServerPolicy();
        copy.version = snapshot.version;
        copy.exemptOperators = snapshot.exemptOperators;
        if (snapshot.rules == null) throw new IllegalArgumentException("Missing policy rules");
        for (ServerPolicy.Rule r : snapshot.rules) {
            if (r == null || r.key == null || r.mode == null) throw new IllegalArgumentException("Invalid policy rule");
            if (!ServerPolicyValidator.isApplicable(r, REGISTRY)) {
                LOG.log(System.Logger.Level.DEBUG, "Ignoring unknown policy key or mode: " + r.key + " / " + r.mode);
                continue;
            }
            var rule = r.copy();
            migrateLegacyBudget(rule);
            if (!validRule(rule)) throw new IllegalArgumentException("Invalid policy rule for " + r.key);
            copy.rules.add(rule);
        }
        validateIntersections(copy.rules);
        policy = copy;
        invalidate();
    }
    private record LimitScope(String key, int rank, String dimension, String player) {}
    private record Limits(Double min, Double max, List<Object> allowed, String reason) {}

    public static void validateIntersections(List<ServerPolicy.Rule> rules) {
        Map<LimitScope, List<ServerPolicy.Rule>> groups = new HashMap<>();
        for (ServerPolicy.Rule r : rules) if ("limit".equals(r.mode))
            groups.computeIfAbsent(new LimitScope(r.key, rank(r), r.dimension, r.player), ignored -> new ArrayList<>()).add(r);
        groups.forEach((scope, limits) -> intersectLimits(definition(scope.key()), limits));
    }

    private static Limits intersectLimits(SettingDefinition def, List<ServerPolicy.Rule> rules) {
        Double min = def.min(), max = def.max();
        List<Object> allowed = null;
        String reason = null;
        for (ServerPolicy.Rule r : rules) {
            if (r.reason != null && !r.reason.isBlank()) reason = r.reason;
            if (r.min != null) min = min == null ? number(r.min) : Math.max(min, number(r.min));
            if (r.max != null) max = max == null ? number(r.max) : Math.min(max, number(r.max));
            if (r.allowed != null) {
                List<Object> values = new ArrayList<>();
                for (Object v : r.allowed) values.add(def.normalize(v));
                if (allowed == null) allowed = values; else allowed.retainAll(values);
            }
        }
        if (def.defaultValue() instanceof Integer) {
            if (min != null) min = Math.ceil(min);
            if (max != null) max = Math.floor(max);
        }
        if (min != null && max != null && min > max) throw new IllegalArgumentException("Empty limit for " + def.key());
        if (allowed != null) {
            final Double low = min, high = max;
            allowed.removeIf(v -> v instanceof Number n && ((low != null && n.doubleValue() < low) || (high != null && n.doubleValue() > high)));
            if (allowed.isEmpty()) throw new IllegalArgumentException("Empty allowed values for " + def.key());
        }
        return new Limits(min, max, allowed == null ? List.of() : List.copyOf(allowed), reason);
    }
    private static boolean validRule(ServerPolicy.Rule r) {
        return ServerPolicyValidator.validateRule(r, REGISTRY, false, false) == null;
    }
    public synchronized void clearServerPolicy() { policy = new ServerPolicy(); player = null; permissions = Set.of(); operatorLevel = 0; invalidate(); }
    public synchronized long serverPolicyVersion() { return policy.version; }

    public synchronized Effective effective(String key, String instance, String dimension) {
        if (!Objects.equals(instance, viewInstance) || !Objects.equals(dimension, viewDimension)) {
            viewSettings.clear();
            viewInstance = instance;
            viewDimension = dimension;
        }
        Effective value = viewSettings.get(key);
        if (value == null) {
            value = cachedEffective(key, instance, dimension, player, permissions, operatorLevel);
            viewSettings.put(key, value);
        }
        return value;
    }
    public synchronized Effective effective(SettingKey<?> key, String instance, String dimension) {
        return effective(key.id(), instance, dimension);
    }
    /** Evaluate for an explicit server-side identity without changing shared context. */
    public synchronized Effective effective(String key, String instance, String dimension, String player, Collection<String> permissions) {
        return cachedEffective(key, instance, dimension, player, permissions == null ? Set.of() : Set.copyOf(permissions), 0);
    }
    public synchronized Effective effective(String key, String instance, String dimension, String player, Collection<String> permissions, int operatorLevel) {
        return cachedEffective(key, instance, dimension, player, permissions == null ? Set.of() : Set.copyOf(permissions), operatorLevel);
    }
    private Effective cachedEffective(String key, String instance, String dimension, String player, Set<String> permissions, int operatorLevel) {
        CacheKey cacheKey = new CacheKey(key, instance, dimension, player, permissions, operatorLevel);
        return effectiveCache.computeIfAbsent(cacheKey, ignored -> evaluate(key, instance, dimension, player, permissions, operatorLevel));
    }
    private Effective evaluate(String key, String instance, String dimension, String player, Set<String> permissions, int operatorLevel) {
        return evaluateWithOverride(key, instance, dimension, player, permissions, operatorLevel, null, false, null);
    }

    private Effective evaluateWithOverride(String key, String instance, String dimension,
                                           String player, Set<String> permissions, int operatorLevel,
                                           String overrideInstance, boolean hasOverride, Object overrideValue) {
        SettingDefinition def = definition(key);
        Object requested = def.defaultValue();
        String source = "builtin";
        List<ServerPolicy.Rule> rules = new ArrayList<>();
        for (ServerPolicy.Rule r : policy.rules) {
            if (r != null && key.equals(r.key) && (r.dimension == null || r.dimension.equals(dimension))
                    && (r.player == null || r.player.equals(player))
                    && (r.permission == null || permissions.contains(r.permission))
                    && !(policy.exemptOperators && operatorLevel >= 2 && ("force".equalsIgnoreCase(r.mode) || "limit".equalsIgnoreCase(r.mode)))) rules.add(r);
        }
        ServerPolicy.Rule recommended = best(rules, "default");
        if (recommended != null) { requested = def.normalize(recommended.value); source = "server_default"; }
        boolean overrideGlobal = hasOverride && overrideInstance == null;
        boolean overrideWorld = hasOverride && overrideInstance != null && overrideInstance.equals(instance);
        if (overrideGlobal) { requested = overrideValue; source = "global"; }
        else if (global.containsKey(key)) { requested = global.get(key); source = "global"; }
        if (overrideWorld) { requested = overrideValue; source = "world"; }
        else {
            Map<String, Object> world = worlds.get(instance);
            if (world != null && world.containsKey(key)) { requested = world.get(key); source = "world"; }
        }
        ServerPolicy.Rule force = best(rules, "force");
        if (force != null) return new Effective(def.normalize(force.value), requested, "server_force", true, force.reason, null, null, List.of());
        Object value = requested;
        int limitRank = rules.stream().filter(r -> "limit".equals(r.mode)).mapToInt(MapSettings::rank).max().orElse(-1);
        if (limitRank < 0) return new Effective(value, requested, source, false, null, null, null, List.of());
        Limits limits;
        try {
            limits = intersectLimits(def, rules.stream().filter(r -> "limit".equals(r.mode) && rank(r) == limitRank).toList());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid accepted policy for " + key, ex);
        }
        if (value instanceof Number n) {
            double d = n.doubleValue();
            if (limits.min() != null) d = Math.max(d, limits.min());
            if (limits.max() != null) d = Math.min(d, limits.max());
            value = def.defaultValue() instanceof Integer ? (Object) (int) d : d;
        }
        if (!limits.allowed().isEmpty() && !limits.allowed().contains(value)) value = limits.allowed().getFirst();
        if (!value.equals(requested)) source = "server_limit";
        return new Effective(value, requested, source, false, limits.reason(), limits.min(), limits.max(), limits.allowed());
    }
    private static double number(Object value) {
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue())) throw new IllegalArgumentException("Invalid policy bound: " + value);
        return n.doubleValue();
    }
    // Permission scope outranks dimension; an explicit player is more specific than a permission group.
    private static int rank(ServerPolicy.Rule r) { return (r.player != null ? 4 : r.permission != null ? 2 : 0) + (r.dimension != null ? 1 : 0); }
    private static ServerPolicy.Rule best(List<ServerPolicy.Rule> rules, String mode) {
        ServerPolicy.Rule best = null;
        for (ServerPolicy.Rule r : rules) if (mode.equalsIgnoreCase(r.mode) && (best == null || rank(r) > rank(best))) best = r;
        return best;
    }
    private static SettingDefinition definition(String key) {
        SettingDefinition def = REGISTRY.get(key);
        if (def == null) throw new IllegalArgumentException("Unknown setting: " + key);
        return def;
    }

    /** Preview local changes and their current effective result, including server control. */
    public synchronized List<PresetChange> previewPreset(String preset, String instance, String dimension) {
        return previewPreset(preset, instance, instance, dimension);
    }
    public synchronized List<PresetChange> previewPreset(String preset, String instance, String policyInstance, String dimension) {
        Map<String, Object> values = preset(preset);
        List<PresetChange> changes = new ArrayList<>();
        for (var entry : values.entrySet()) {
            Object before = instance == null
                    ? global.get(entry.getKey())
                    : worlds.getOrDefault(instance, Map.of()).get(entry.getKey());
            Object proposed = definition(entry.getKey()).normalize(entry.getValue());
            if (!Objects.equals(before, proposed)) {
                Effective result = evaluateWithOverride(
                        entry.getKey(), policyInstance, dimension, player, permissions, operatorLevel,
                        instance, true, proposed);
                changes.add(new PresetChange(entry.getKey(), before, proposed, result));
            }
        }
        return List.copyOf(changes);
    }
    public synchronized void applyPreset(String preset, String instance) {
        for (var entry : preset(preset).entrySet()) {
            if (instance == null) setGlobal(entry.getKey(), entry.getValue()); else setWorld(instance, entry.getKey(), entry.getValue());
        }
    }
    private static Map<String, Object> preset(String name) {
        Map<String, Object> p = PRESETS.get(name);
        if (p == null) throw new IllegalArgumentException("Unknown preset: " + name);
        return p;
    }

    private void load() {
        if (!Files.exists(file)) return;
        try {
            readDocument(file);
        } catch (JsonParseException | IllegalArgumentException | ClassCastException ex) {
            global.clear(); worlds.clear(); readOnly = false;
            try {
                Path corrupt = Files.createTempFile(file.toAbsolutePath().getParent(), "settings-corrupt-", ".json");
                Files.move(file, corrupt, StandardCopyOption.REPLACE_EXISTING);
                LOG.log(System.Logger.Level.WARNING, "Corrupt settings preserved at " + corrupt + ": " + ex.getMessage());
                Path backup = file.resolveSibling(file.getFileName() + ".bak");
                if (Files.exists(backup)) {
                    try {
                        readDocument(backup);
                        AtomicFiles.copyAtomic(backup, file, true);
                    } catch (JsonParseException | IllegalArgumentException | ClassCastException invalid) {
                        global.clear(); worlds.clear(); readOnly = false;
                        LOG.log(System.Logger.Level.WARNING, "Cannot restore settings backup: " + invalid.getMessage());
                    }
                }
            } catch (IOException io) { throw new UncheckedIOException("Cannot preserve corrupt settings " + file, io); }
        }
    }
    private void readDocument(Path source) {
        Type type = new TypeToken<Map<String, Object>>() {}.getType();
        try {
            if (Files.size(source) > 64L * 1024 * 1024) throw new JsonParseException("Settings file too large: " + source);
            try (Reader reader = Files.newBufferedReader(source, StandardCharsets.UTF_8)) {
                Map<String, Object> document = GSON.fromJson(reader, type);
                if (document == null) throw new JsonParseException("Empty settings file");
                Object version = document.get("version");
                if (version != null && (!(version instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue() < 1 || n.doubleValue() != Math.rint(n.doubleValue()))) throw new JsonParseException("Invalid settings version: " + version);
                readOnly = version instanceof Number n && n.doubleValue() > 1;
                readValues(document.get("global"), global, readOnly);
                Object all = document.get("worlds");
                if (all != null) {
                    if (!(all instanceof Map<?, ?>)) {
                        if (readOnly) return;
                        throw new JsonParseException("worlds must be an object");
                    }
                    Map<?, ?> map = (Map<?, ?>) all;
                    for (var entry : map.entrySet()) {
                        if (readOnly && !(entry.getValue() instanceof Map<?, ?>)) continue;
                        Map<String, Object> values = new LinkedHashMap<>();
                        readValues(entry.getValue(), values, readOnly);
                        worlds.put((String) entry.getKey(), values);
                    }
                }
            }
        } catch (CharacterCodingException e) { throw new JsonParseException("Invalid UTF-8 settings file: " + source, e); }
        catch (IOException e) { throw new UncheckedIOException("Cannot load " + source, e); }
    }
    /** Older servers and saved profiles allowed up to 1000 ms, always capped at 4 by the renderer. */
    public static void migrateLegacyBudget(ServerPolicy.Rule rule) {
        if (rule == null || !"performance.updateBudget".equals(rule.key)) return;
        rule.value = migrateBudgetValue(rule.value);
        rule.min = migrateBudgetValue(rule.min);
        rule.max = migrateBudgetValue(rule.max);
        if (rule.allowed != null) rule.allowed.replaceAll(MapSettings::migrateBudgetValue);
    }

    private static Object migrateBudgetValue(Object value) {
        if (value instanceof Number n && n.doubleValue() > MapFrameBudget.MAX_UPDATE_MILLIS
                && n.doubleValue() <= 1000 && n.doubleValue() == Math.rint(n.doubleValue())) {
            return MapFrameBudget.MAX_UPDATE_MILLIS;
        }
        return value;
    }

    private static void readValues(Object raw, Map<String, Object> target, boolean tolerant) {
        if (raw == null) return;
        if (!(raw instanceof Map<?, ?> map)) { if (tolerant) return; throw new JsonParseException("Settings must be an object"); }
        for (var entry : map.entrySet()) {
            SettingDefinition def = REGISTRY.get(entry.getKey());
            if (def != null) {
                Object value = entry.getValue();
                if (def.key().equals("performance.updateBudget")) value = migrateBudgetValue(value);
                // Older releases exposed ranges wider than the recorder supports.
                if(value instanceof Number number && Double.isFinite(number.doubleValue()) && number.doubleValue()==Math.rint(number.doubleValue())) {
                    double oldMaximum=def.key().equals("terrain.recordingRadius")?4096:def.key().equals("performance.cacheSizeMb")?65536:-1;
                    if(oldMaximum>=0 && number.doubleValue()>=0 && number.doubleValue()<=oldMaximum)
                        value=(int)Math.max(def.min(),Math.min(def.max(),number.doubleValue()));
                }
                try { target.put(def.key(), def.normalize(value)); }
                catch (IllegalArgumentException | NullPointerException ex) { if (!tolerant) throw new JsonParseException("Invalid setting: " + def.key(), ex); }
            }
        }
    }
    public synchronized void save() {
        if (readOnly) throw new IllegalStateException("Cannot save settings from a newer version: " + file);
        try {
            byte[] data = GSON.toJson(Map.of("version", 1, "global", global, "worlds", worlds)).getBytes(StandardCharsets.UTF_8);
            if (Files.exists(file)) AtomicFiles.copyAtomic(file, file.resolveSibling(file.getFileName() + ".bak"), true);
            AtomicFiles.writeAtomic(file, data, true, true);
        } catch (IOException e) { throw new UncheckedIOException("Cannot save " + file, e); }
    }

    private static Map<String, SettingDefinition> createRegistry() {
        Map<String, SettingDefinition> m = new LinkedHashMap<>();
        add(m,"minimap", true, "enabled", "showCoordinates", "showBiome", "hideWithDebug", "showTargetArrow", "showFrame", "showNorth");
        add(m,"minimap", false, "autoSize", "showDirection", "showDimension", "showTime", "showLight", "showConvertedCoordinates", "showAllWaypointArrows", "rotate", "syncMapType", "chunkGrid", "slimeChunks", "showSlimeChunk", "showWeather");
        integer(m,"minimap.size",160,32,1024); integer(m,"minimap.coverage",128,16,4096); decimal(m,"minimap.opacity",1,0,1);
        choice(m,"minimap.position","top_left","top_left","top_right","bottom_left","bottom_right","custom");
        choice(m,"minimap.shape","square","square","circle"); choice(m,"minimap.mapType","auto","auto","surface","cave");
        choice(m,"minimap.chatVisibility","show","show","hide","fade");
        choice(m,"minimap.enlargeMode","detail","detail","area","center");
        choice(m,"minimap.preset.active","none","none","corner","large");
        for (String name : List.of("corner", "large")) {
            integer(m,"minimap.preset."+name+".size",name.equals("corner") ? 160 : 320,32,1024);
            integer(m,"minimap.preset."+name+".coverage",name.equals("corner") ? 128 : 256,16,4096);
            choice(m,"minimap.preset."+name+".position","top_left","top_left","top_right","bottom_left","bottom_right","custom");
            choice(m,"minimap.preset."+name+".shape","square","square","circle"); add(m,"minimap.preset."+name,false,"rotate");
            integer(m,"minimap.preset."+name+".x",0,-10000,10000); integer(m,"minimap.preset."+name+".y",0,-10000,10000);
        }
        add(m,"worldmap",true,"enabled","showPlayer","heightShading","smoothZoom","lighting"); add(m,"worldmap",false,"chunkGrid","regionGrid","isometric");
        decimal(m,"worldmap.isometric.heightScale",1.0,0.5,2.0);
        choice(m,"worldmap.mapType","auto","auto","surface","cave"); choice(m,"worldmap.colorMode","texture","texture","vanilla");
        add(m,"mapType",true,"surfaceEnabled","caveEnabled");
        put(m,"mapType.dimensionModes","{}",null,null,List.of());
        add(m,"radar",true,"enabled","showHeightDifference","showAvatars"); add(m,"radar",false,"showNames","showFacing","showSneaking","showInvisible","showSpectators");
        add(m,"radar.category",true,"player","hostile","friendly","villager","pet"); add(m,"radar.category",false,"item","other");
        integer(m,"radar.horizontalRange",128,0,4096); integer(m,"radar.verticalRange",16,0,4096); choice(m,"radar.heightMode","range","range","layer","all");
        add(m,"player",true,"showOthers","showNames","showCoordinates","showDirection"); add(m,"player",false,"showSneaking","showInvisible","teamPositions");
        add(m,"cave",true,"enabled","auto","netherEnabled","followLayer"); integer(m,"cave.minY",-2048,-2048,2048); integer(m,"cave.maxY",2048,-2048,2048); integer(m,"cave.layerHeight",16,1,256);
        add(m,"terrain",true,"recording","writeCache"); put(m,"terrain.allowedDimensions","*",null,null,List.of()); integer(m,"terrain.recordingRadius",0,0,128);
        put(m,"radar.entityOverrides","",null,null,List.of());
        add(m,"waypoint",true,"enabled","showOnMap","showOnMinimap","worldMarkers","sharing","recognizeCoordinates","crossDimension"); add(m,"waypoint",false,"beams","showAllNames"); integer(m,"waypoint.maxDisplayDistance",1024,0,1000000);
        decimal(m,"waypoint.nameAngleDegrees",5,0,180); integer(m,"waypoint.maxWorldMarkers",64,1,4096);
        add(m,"death",true,"autoCreate"); add(m,"death",false,"autoNavigate"); integer(m,"death.keepCount",10,0,10000);
        add(m,"navigation",true,"enabled","clearOnArrival"); add(m,"navigation",false,"measurement","routes","track","teleport"); integer(m,"navigation.arrivalDistance",5,0,1024); integer(m,"navigation.arrivalHeight",4,0,1024);
        add(m,"layers",false,"slimeChunks","height","biome","light","unlit"); add(m,"export",true,"enabled");
        add(m,"performance",true,"persistentCache");
        integer(m,"performance.updateBudget",4,1,MapFrameBudget.MAX_UPDATE_MILLIS);
        integer(m,"performance.cacheSizeMb",(int)(Math.max(64L << 20, Math.min(512L << 20, Runtime.getRuntime().maxMemory() / 100 * 15)) >> 20),64,1024);
        integer(m,"performance.gpuCacheSizeMb",256,1,65536);
        add(m,"profile",false,"confirmDimensionChange"); add(m,"privacy",false,"hideCoordinates","hideServerName");
        add(m,"accessibility",true,"tooltips"); choice(m,"accessibility.language","auto","auto","zh_cn","en_us");
        return Collections.unmodifiableMap(m);
    }
    private static void add(Map<String, SettingDefinition> m, String group, boolean value, String... keys) {
        for (String key : keys) put(m, group+"."+key, value, null, null, List.of());
    }
    private static void integer(Map<String, SettingDefinition> m, String key, int value, int min, int max) { put(m,key,value,(double)min,(double)max,List.of()); }
    private static void decimal(Map<String, SettingDefinition> m, String key, double value, double min, double max) { put(m,key,value,min,max,List.of()); }
    private static void choice(Map<String, SettingDefinition> m, String key, String value, String... choices) { put(m,key,value,null,null,List.of(choices)); }
    private static void put(Map<String, SettingDefinition> m, String key, Object value, Double min, Double max, List<String> choices) {
        m.put(key, new SettingDefinition(key,value,key.substring(0,key.indexOf('.')),min,max,choices));
    }
    private static Map<String, Map<String, Object>> createPresets() {
        Map<String, Map<String, Object>> p = new LinkedHashMap<>();
        Map<String, Object> standard = new LinkedHashMap<>();
        for (var e : REGISTRY.entrySet()) standard.put(e.getKey(), e.getValue().defaultValue());
        p.put("standard", Collections.unmodifiableMap(standard));
        p.put("minimal_hud", Map.of("minimap.showBiome",false,"minimap.showCoordinates",false,"radar.enabled",false));
        p.put("low_performance", Map.of("minimap.coverage",64,"radar.enabled",false,"cave.enabled",false,"performance.updateBudget",2,"worldmap.heightShading",false));
        p.put("fair_play", Map.of("radar.enabled",false,"cave.enabled",false,"mapType.caveEnabled",false));
        return Collections.unmodifiableMap(p);
    }
}
