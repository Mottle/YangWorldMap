package moe.liar.yangworldmap.client.ui;

import java.nio.file.Files;
import java.util.List;
import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.config.ServerPolicy;

/** Verifies that {@link SettingsUi#displayedValue} reflects enforced server policy values. */
public final class SettingsUiDisplayVerification {
    private SettingsUiDisplayVerification() {}

    public static void run() throws Exception {
        MapSettings settings = new MapSettings(Files.createTempDirectory("ywm-settings-ui-"));
        settings.setGlobal("radar.enabled", true);
        settings.setGlobal("minimap.coverage", 256);
        settings.setWorld("w1", "minimap.showCoordinates", false);

        ServerPolicy policy = new ServerPolicy();
        policy.version = 1;
        policy.exemptOperators = false;

        ServerPolicy.Rule forceRadar = new ServerPolicy.Rule();
        forceRadar.key = "radar.enabled";
        forceRadar.mode = "force";
        forceRadar.value = false;

        ServerPolicy.Rule limitCoverage = new ServerPolicy.Rule();
        limitCoverage.key = "minimap.coverage";
        limitCoverage.mode = "limit";
        limitCoverage.max = 128;

        policy.rules = List.of(forceRadar, limitCoverage);
        settings.setServerPolicy(policy);

        check(Boolean.FALSE.equals(SettingsUi.displayedValue(settings, "radar.enabled", false, "w1", "minecraft:overworld")),
                "Global scope must display server-forced value instead of local override");
        check(Boolean.FALSE.equals(SettingsUi.displayedValue(settings, "radar.enabled", true, "w1", "minecraft:overworld")),
                "World scope must display server-forced value instead of local override");
        check(Integer.valueOf(128).equals(SettingsUi.displayedValue(settings, "minimap.coverage", false, "w1", "minecraft:overworld")),
                "Global scope must display server-clamped limit value");
        check(Integer.valueOf(128).equals(SettingsUi.displayedValue(settings, "minimap.coverage", true, "w1", "minecraft:overworld")),
                "World scope must display server-clamped limit value");
        check(Boolean.FALSE.equals(SettingsUi.displayedValue(settings, "minimap.showCoordinates", true, "w1", "minecraft:overworld")),
                "Unlocked world override must display world value in world scope");
        check(Boolean.TRUE.equals(SettingsUi.displayedValue(settings, "minimap.showCoordinates", false, "w1", "minecraft:overworld")),
                "Unlocked global setting must display global value in global scope");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
