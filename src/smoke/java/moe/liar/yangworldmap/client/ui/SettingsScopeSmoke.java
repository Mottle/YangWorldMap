package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.binding.ActionContext;
import dev.fallacy.lib.ui.binding.BindingContext;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.config.ServerPolicy;
import moe.liar.yangworldmap.core.MapInstance;
import net.minecraft.network.chat.Component;

/** Invoked on the client thread by the opt-in world smoke driver. */
public final class SettingsScopeSmoke {
    private SettingsScopeSmoke() {}

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
    private static void invoke(BindingContext context, String action) {
        context.invoke(action, new ActionContext(action, "click", null));
    }
    private static String label(String key) {
        String fallback = key.substring(key.indexOf('.') + 1).replace('.', ' ').replaceAll("([a-z])([A-Z])", "$1 $2");
        return Component.translatableWithFallback("yangworldmap.setting." + key, fallback).getString();
    }
    private static Map<?, ?> values(BindingContext context) { return context.read("properties", Map.class); }
    private static String propertyName(Map<?, ?> properties, String key) {
        String name = label(key), qualified = name + " (" + key + ")";
        return properties.containsKey(qualified) ? qualified : name;
    }
    private static void edit(BindingContext context, String key, Object value) {
        Map<Object, Object> edited = new LinkedHashMap<>(values(context));
        String name = propertyName(edited, key);
        require(edited.containsKey(name), "Missing setting " + key);
        edited.put(name, value);
        context.write("properties", edited);
    }

    public static void run() throws Exception {
        if (!Boolean.getBoolean("yangworldmap.worldSmoke")) throw new IllegalStateException("World smoke is disabled");
        MapClient client = MapClient.get();
        require(client.active() && client.instanceId() != null, "Settings smoke requires an active world");
        Path dir = Files.createTempDirectory("ywm-settings-scope-smoke-");
        Field settingsField = MapClient.class.getDeclaredField("settings");
        settingsField.setAccessible(true);
        Object original = settingsField.get(client);
        Field instanceField = MapClient.class.getDeclaredField("instance");
        instanceField.setAccessible(true);
        Object originalInstance = instanceField.get(client);
        try {
            MapSettings fixture = new MapSettings(dir);
            String world = client.instanceId();
            fixture.setGlobal("minimap.size", 200);
            fixture.setWorld(world, "minimap.size", 300);
            fixture.setGlobal("worldmap.mapType", "surface");
            fixture.setWorld(world, "worldmap.mapType", "cave");
            settingsField.set(client, fixture);
            Method bindings = SettingsUi.class.getDeclaredMethod("bindings", boolean.class);
            bindings.setAccessible(true);
            BindingContext ui = (BindingContext) bindings.invoke(null, true);

            require(Objects.equals(values(ui).get(label("minimap.size")), 200), "Global scope displayed world value");
            edit(ui, "minimap.size", 300);
            require(Objects.equals(fixture.globalValues().get("minimap.size"), 300), "Global comparison ignored an edit equal to world value");
            require(Objects.equals(fixture.worldValues(world).get("minimap.size"), 300), "Global edit changed world value");
            edit(ui, "minimap.size", 220);
            invoke(ui, "scope");
            require(Objects.equals(values(ui).get(label("minimap.size")), 300), "World scope displayed global value");
            edit(ui, "minimap.size", 220);
            require(Objects.equals(fixture.worldValues(world).get("minimap.size"), 220), "World comparison ignored an edit equal to global value");
            require(Objects.equals(fixture.globalValues().get("minimap.size"), 220), "World edit changed global value");
            edit(ui, "minimap.size", 320);

            ui.write("category", "performance");
            edit(ui, "performance.updateBudget", 2);
            edit(ui, "performance.persistentCache", false);
            require(fixture.integer("performance.updateBudget", world, null) == 2
                    && !fixture.bool("performance.persistentCache", world, null), "Performance controls did not save");
            require(fixture.integer("performance.updateBudget", null, null) == 4
                    && fixture.bool("performance.persistentCache", null, null), "Performance settings escaped world scope");
            ui.write("category", "minimap");

            ui.write("query", "mapType");
            var searchResults = values(ui);
            require(Objects.equals(searchResults.get(propertyName(searchResults, "worldmap.mapType")), UiLabels.choice("cave")), "Search did not include another category");
            String category = Component.translatableWithFallback("yangworldmap.category.minimap", "minimap").getString();
            require(ui.read("info", String.class).contains(category), "Search did not identify the reset category");
            edit(ui, "worldmap.mapType", "surface");
            require(Objects.equals(fixture.worldValues(world).get("worldmap.mapType"), "surface"), "Search result edit was not saved");
            require(ui.read("info", String.class).contains(category), "Saving a search result hid the reset category");
            invoke(ui, "reset");
            require(fixture.worldValues(world).containsKey("minimap.size"), "First page reset click bypassed confirmation");
            require(ui.read("info", String.class).contains(category), "Reset confirmation did not identify the category");
            invoke(ui, "reset");
            require(!fixture.worldValues(world).containsKey("minimap.size"), "Page reset did not reset the whole current category");
            require(Objects.equals(fixture.worldValues(world).get("worldmap.mapType"), "surface"), "Search reset another category");
            require(Objects.equals(fixture.globalValues().get("minimap.size"), 220), "World reset changed global values");
            require(ui.read("info", String.class).contains(category), "Reset feedback did not identify the category");

            ui.write("query", "");
            Field readOnly = MapSettings.class.getDeclaredField("readOnly");
            readOnly.setAccessible(true);
            readOnly.setBoolean(fixture, true);
            edit(ui, "minimap.size", 340);
            require(!fixture.worldValues(world).containsKey("minimap.size"), "Failed save changed world A");
            require(Objects.equals(values(ui).get(label("minimap.size")), 340), "Failed edit was not retained for retry");
            readOnly.setBoolean(fixture, false);
            invoke(ui, "apply");
            require(Objects.equals(fixture.worldValues(world).get("minimap.size"), 340), "Retry in world A did not save");

            readOnly.setBoolean(fixture, true);
            edit(ui, "minimap.size", 350);
            require(Objects.equals(fixture.worldValues(world).get("minimap.size"), 340), "Failed save did not roll back world A");
            MapInstance other = new MapInstance();
            instanceField.set(client, other);
            readOnly.setBoolean(fixture, false);
            invoke(ui, "apply");
            require(!fixture.worldValues(other.id).containsKey("minimap.size"), "Retry wrote world A's pending edit to world B");
            require(Objects.equals(values(ui).get(label("minimap.size")), 220), "World B displayed world A's pending edit");
            edit(ui, "minimap.coverage", 256);
            require(Objects.equals(fixture.worldValues(other.id).get("minimap.coverage"), 256), "World B edit was not saved");
            require(!fixture.worldValues(other.id).containsKey("minimap.size"), "World B edit included world A's pending edit");
            require(Objects.equals(fixture.worldValues(world).get("minimap.size"), 340), "World B edit changed world A");
            instanceField.set(client, originalInstance);
            readOnly.setBoolean(fixture, true);
            edit(ui, "minimap.size", 360);
            instanceField.set(client, other);
            readOnly.setBoolean(fixture, false);
            edit(ui, "minimap.coverage", 300);
            require(Objects.equals(fixture.worldValues(other.id).get("minimap.coverage"), 300), "Direct world B edit was not saved");
            require(!fixture.worldValues(other.id).containsKey("minimap.size"), "Direct world B edit included world A's pending edit");
            instanceField.set(client, originalInstance);

            ServerPolicy policy = new ServerPolicy();
            ServerPolicy.Rule rule = new ServerPolicy.Rule();
            rule.key = "minimap.size"; rule.mode = "force"; rule.value = 100; rule.dimension = client.dimension();
            policy.rules.add(rule); fixture.setServerPolicy(policy);
            invoke(ui, "scope");
            ui.write("query", "");
            edit(ui, "minimap.size", 250);
            require(Objects.equals(fixture.globalValues().get("minimap.size"), 220), "Global edit bypassed current-world policy");
            ui.write("selectedKey", "minimap.size");
            invoke(ui, "resetSelected");
            require(Objects.equals(fixture.globalValues().get("minimap.size"), 220), "Global reset bypassed current-world policy");
            invoke(ui, "reset");
            invoke(ui, "reset");
            require(Objects.equals(fixture.globalValues().get("minimap.size"), 220), "Page reset bypassed current-world policy");
        } finally {
            instanceField.set(client, originalInstance);
            settingsField.set(client, original);
            try { MapUi.refreshHud(); } finally {
                try (var paths = Files.walk(dir)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
                }
            }
        }
    }
}
