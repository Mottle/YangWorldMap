package moe.liar.yangworldmap.server.aleph0;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.function.Consumer;
import moe.liar.aleph0.api.Aleph0;
import moe.liar.aleph0.api.Aleph0Commands;
import moe.liar.yangworldmap.server.ServerPlatform;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Lazy bridge loaded only when the Aleph0 server runtime is present. */
public final class Aleph0ServerBridge {
    private Aleph0ServerBridge() {}

    public static boolean isTickThread(MinecraftServer server) {
        return Aleph0.isTickThread(server);
    }

    public static boolean isInTransit(ServerPlayer player) {
        return Aleph0.isInTransit(player);
    }

    public static void runGlobal(MinecraftServer server, Runnable task) {
        if (Aleph0.isGlobalThread(server)) task.run();
        else Aleph0.runGlobal(server, task);
    }

    public static void runFor(ServerPlayer player, Consumer<ServerPlayer> task) {
        Aleph0.runNowOrFor(player, task);
    }

    public static int dispatchGlobalCommand(CommandSourceStack source, ServerPlatform.CommandAction action)
            throws CommandSyntaxException {
        return Aleph0Commands.dispatchGlobal(source, action::run);
    }
}
