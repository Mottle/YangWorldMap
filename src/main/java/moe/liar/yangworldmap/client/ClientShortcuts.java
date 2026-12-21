package moe.liar.yangworldmap.client;

import moe.liar.yangworldmap.client.ui.MapUi;
import moe.liar.yangworldmap.client.ui.UiLabels;
import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.config.SettingKeys;
import moe.liar.yangworldmap.core.Waypoint;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/** Handles global in-world map keybindings on the client thread. */
final class ClientShortcuts {
    private static final int[] MINIMAP_RANGES = {64, 128, 256, 512};

    private ClientShortcuts() {}

    static void handleKeys(MapClient client) {
        if (Minecraft.getInstance().gui.screen() != null) return;
        if (MapKeys.MAP.consumeClick()) {
            while (MapKeys.MAP.consumeClick()) {}
            MapUi.openMap();
            return;
        }
        if (MapKeys.MANAGER.consumeClick()) {
            while (MapKeys.MANAGER.consumeClick()) {}
            MapUi.openWaypoints();
            return;
        }
        if (MapKeys.CREATE.consumeClick()) {
            while (MapKeys.CREATE.consumeClick()) {}
            var p = client.currentPosition();
            if (p != null) {
                client.createWaypoint(Math.floor(p.x()), p.y() == null ? null : Math.floor(p.y()), Math.floor(p.z()), client.dimension(), "player");
                return;
            }
        }
        while (MapKeys.INSTANT.consumeClick()) {
            var p = client.currentPosition();
            if (p != null) {
                var player = Minecraft.getInstance().player;
                if (player != null && player.isShiftKeyDown()) {
                    client.createTemporaryWaypoint(Math.floor(p.x()), p.y() == null ? null : Math.floor(p.y()), Math.floor(p.z()), client.dimension(), "player");
                } else {
                    Waypoint w = client.newWaypoint(Math.floor(p.x()), p.y() == null ? null : Math.floor(p.y()), Math.floor(p.z()), client.dimension(), "player");
                    if (client.saveWaypoint(w)) {
                        client.notify("yangworldmap.client.waypoint_created", w.name, "success");
                    }
                }
            }
        }
        while (MapKeys.HIDE.consumeClick()) {
            boolean before = client.enabled(SettingKeys.MINIMAP_ENABLED);
            setShortcut(client, SettingKeys.MINIMAP_ENABLED.id(), !before);
            boolean after = client.enabled(SettingKeys.MINIMAP_ENABLED);
            if (after != before) {
                client.notify(after ? "yangworldmap.ui.shortcut_minimap_shown" : "yangworldmap.ui.shortcut_minimap_hidden", "", "info");
            }
        }
        while (MapKeys.MODE.consumeClick()) {
            String before = client.mode();
            String candidate = before;
            for (int step = 0; step < 3; step++) {
                String current = client.mode();
                candidate = "auto".equals(candidate) ? "surface" : "surface".equals(candidate) ? "cave" : "auto";
                client.setMode(candidate);
                if (!client.mode().equals(current)) break;
            }
            if (!client.mode().equals(before)) {
                client.notify("yangworldmap.ui.shortcut_mode", Component.translatable("yangworldmap.ui." + client.mode()).getString(), "info");
            }
        }
        if (MapKeys.LAYOUT.consumeClick()) {
            while (MapKeys.LAYOUT.consumeClick()) {}
            MapUi.openHudEditor();
            return;
        }
        while (MapKeys.PRESET.consumeClick()) {
            String before = client.settings().get(SettingKeys.MINIMAP_PRESET_ACTIVE, client.instanceId(), client.dimension());
            String next = "corner".equals(before) ? "large" : "large".equals(before) ? "none" : "corner";
            setShortcut(client, SettingKeys.MINIMAP_PRESET_ACTIVE.id(), next);
            String after = client.settings().get(SettingKeys.MINIMAP_PRESET_ACTIVE, client.instanceId(), client.dimension());
            MapUi.refreshHud();
            if (!after.equals(before)) {
                client.notify("yangworldmap.ui.shortcut_preset", UiLabels.choice(after), "info");
            }
        }
        while (MapKeys.RANGE_UP.consumeClick()) changeRange(client, 1);
        while (MapKeys.RANGE_DOWN.consumeClick()) changeRange(client, -1);
    }

    private static void changeRange(MapClient client, int direction) {
        MapSettings settings = client.settings();
        String inst = client.instanceId();
        String dim = client.dimension();
        String preset = settings.get(SettingKeys.MINIMAP_PRESET_ACTIVE, inst, dim);
        String key = "none".equals(preset) ? SettingKeys.MINIMAP_COVERAGE.id() : "minimap.preset." + preset + ".coverage";
        if (settings.effective(SettingKeys.MINIMAP_COVERAGE, inst, dim).locked() || settings.effective(key, inst, dim).locked()) {
            return;
        }
        int before = settings.integer(key, inst, dim);
        int requested = before;
        if (direction > 0) {
            requested = MINIMAP_RANGES[MINIMAP_RANGES.length - 1];
            for (int candidate : MINIMAP_RANGES) {
                if (candidate > before) {
                    requested = candidate;
                    break;
                }
            }
        } else if (direction < 0) {
            requested = MINIMAP_RANGES[0];
            for (int i = MINIMAP_RANGES.length - 1; i >= 0; i--) {
                if (MINIMAP_RANGES[i] < before) {
                    requested = MINIMAP_RANGES[i];
                    break;
                }
            }
        }
        setShortcut(client, key, requested);
        int after = settings.integer(key, inst, dim);
        if (after != before) {
            client.notify("yangworldmap.ui.shortcut_range", Integer.toString(after), "info");
        }
    }

    private static void setShortcut(MapClient client, String key, Object value) {
        MapSettings settings = client.settings();
        if (settings.effective(key, client.instanceId(), client.dimension()).locked()) return;
        if (client.instance() == null) settings.setGlobal(key, value);
        else settings.setWorld(client.instance().id, key, value);
    }
}
