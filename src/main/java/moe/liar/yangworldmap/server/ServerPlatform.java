package moe.liar.yangworldmap.server;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import moe.liar.yangworldmap.network.Network;
import moe.liar.yangworldmap.server.aleph0.Aleph0ServerBridge;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.neoforged.neoforge.server.permission.PermissionAPI;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;
import net.neoforged.neoforge.server.permission.nodes.PermissionTypes;

/** Isolates high-churn Minecraft/NeoForge server APIs and optional Aleph0 dispatch from {@link CollaborationServer}. */
public final class ServerPlatform {
    @FunctionalInterface
    public interface CommandAction {
        int run(CommandSourceStack source) throws CommandSyntaxException;
    }

    private static final boolean ALEPH0 = detectAleph0();

    private ServerPlatform() {}

    private static boolean detectAleph0() {
        try {
            ModList modList = ModList.get();
            return modList != null && modList.isLoaded("aleph0");
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isAleph0() {
        return ALEPH0;
    }

    static boolean isTickThread(MinecraftServer server) {
        return ALEPH0 ? Aleph0ServerBridge.isTickThread(server) : server.isSameThread();
    }

    static boolean isInTransit(ServerPlayer player) {
        return ALEPH0 && Aleph0ServerBridge.isInTransit(player);
    }

    static void runGlobal(MinecraftServer server, Runnable task) {
        if (ALEPH0) {
            Aleph0ServerBridge.runGlobal(server, task);
        } else if (server.isSameThread()) {
            task.run();
        } else {
            server.execute(task);
        }
    }

    static void runFor(ServerPlayer player, Consumer<ServerPlayer> task) {
        if (ALEPH0) {
            Aleph0ServerBridge.runFor(player, task);
            return;
        }
        MinecraftServer active = player.level().getServer();
        if (active == null) return;
        UUID id = player.getUUID();
        Object connection = player.connection;
        Runnable run = () -> {
            ServerPlayer live = active.getPlayerList().getPlayer(id);
            if (live != null && live.connection == connection) task.accept(live);
        };
        if (active.isSameThread()) run.run();
        else active.execute(run);
    }

    static int dispatchGlobalCommand(CommandSourceStack source, CommandAction action) throws CommandSyntaxException {
        if (ALEPH0) {
            return Aleph0ServerBridge.dispatchGlobalCommand(source, action);
        }
        return action.run(source);
    }

    static boolean hasCommandLevel(ServerPlayer p, PermissionLevel level) {
        return p.permissions().hasPermission(new Permission.HasCommandLevel(level));
    }

    static boolean hasCommandLevel(CommandSourceStack src, PermissionLevel level) {
        return src.permissions().hasPermission(new Permission.HasCommandLevel(level));
    }

    static int operatorLevel(ServerPlayer p) {
        return p.level().getServer().getProfilePermissions(p.nameAndId()).level().id();
    }

    static String playerName(ServerPlayer p) {
        return p.getGameProfile().name();
    }

    static String dimensionId(ServerPlayer p) {
        return dimensionId(p.level());
    }

    static String dimensionId(ServerLevel level) {
        return level.dimension().identifier().toString();
    }

    static boolean isValidIdentifier(String value) {
        return value != null && Identifier.tryParse(value) != null;
    }

    static boolean hasClientChannel(ServerPlayer p) {
        return p.connection != null && NetworkRegistry.hasChannel(p.connection, Network.Clientbound.TYPE.id());
    }

    static boolean hasBothChannels(ServerPlayer p) {
        return p.connection != null
                && hasClientChannel(p)
                && NetworkRegistry.hasChannel(p.connection, Network.Serverbound.TYPE.id());
    }

    static void sendToPlayer(ServerPlayer p, Network.Clientbound payload) {
        if (p.connection != null) {
            PacketDistributor.sendToPlayer(p, payload);
        }
    }

    static ServerLevel findLevel(MinecraftServer server, String dimension) {
        for (ServerLevel lvl : server.getAllLevels()) {
            if (dimensionId(lvl).equals(dimension)) return lvl;
        }
        return null;
    }

    static void setChunksForced(ServerLevel level, int minCx, int minCz, long dx, long dz, boolean forced) {
        for (long ox = 0; ox < dx; ox++) {
            for (long oz = 0; oz < dz; oz++) {
                level.setChunkForced((int) (minCx + ox), (int) (minCz + oz), forced);
            }
        }
    }

    static Path configDir() {
        return FMLPaths.CONFIGDIR.get();
    }

    static Path worldRoot(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT);
    }

    @SuppressWarnings("unchecked")
    static Map<String, PermissionNode<Boolean>> booleanPermissionNodes() {
        Map<String, PermissionNode<Boolean>> nodes = new HashMap<>();
        for (PermissionNode<?> node : PermissionAPI.getRegisteredNodes()) {
            if (node.getType().equals(PermissionTypes.BOOLEAN)) {
                nodes.put(node.getNodeName(), (PermissionNode<Boolean>) node);
            }
        }
        return nodes;
    }

    static boolean hasPermission(ServerPlayer p, PermissionNode<Boolean> node) {
        return PermissionAPI.getPermission(p, node);
    }
}
