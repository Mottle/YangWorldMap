package moe.liar.yangworldmap.client;

/** Contract checks for {@link MapClient#buildTeleportCommand}. */
public final class TeleportCommandVerification {
    private TeleportCommandVerification() {}

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void run() {
        check("teleport @s 10.500 65.000 -20.500".equals(
                MapClient.buildTeleportCommand(
                        "minecraft:overworld", "minecraft:overworld", 10.5, 65.0, -20.5, true, true, true)),
                "Same-dimension teleport prefers /teleport");
        check("tp @s 1.000 64.000 2.000".equals(
                MapClient.buildTeleportCommand(
                        "minecraft:overworld", "minecraft:overworld", 1.0, 64.0, 2.0, false, true, false)),
                "Same-dimension teleport falls back to /tp");
        check("execute in minecraft:the_nether run teleport @s 1.000 64.000 2.000".equals(
                MapClient.buildTeleportCommand(
                        "minecraft:overworld", "minecraft:the_nether", 1.0, 64.0, 2.0, true, false, true)),
                "Cross-dimension teleport uses execute in <dim> run when execute is available");
        check(MapClient.buildTeleportCommand(
                        "minecraft:overworld", "minecraft:the_nether", 1.0, 64.0, 2.0, true, true, false) == null,
                "Cross-dimension teleport requires /execute");
        check(MapClient.buildTeleportCommand(
                        "minecraft:overworld", "minecraft:overworld", 1.0, 64.0, 2.0, false, false, true) == null,
                "Teleport requires /teleport or /tp command");
        check(MapClient.buildTeleportCommand(
                        "minecraft:overworld", "bad dim;say hi", 1.0, 64.0, 2.0, true, true, true) == null,
                "Invalid dimension IDs are rejected");
        check(MapClient.buildTeleportCommand(
                        "minecraft:overworld", "minecraft:overworld", Double.NaN, 64.0, 2.0, true, true, true) == null,
                "Non-finite coordinates are rejected");
    }
}
