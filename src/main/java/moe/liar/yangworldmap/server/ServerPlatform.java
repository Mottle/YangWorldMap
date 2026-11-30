package moe.liar.yangworldmap.server;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import moe.liar.yangworldmap.network.Network;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.neoforged.neoforge.server.permission.PermissionAPI;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;
import net.neoforged.neoforge.server.permission.nodes.PermissionTypes;

/** Isolates high-churn Minecraft/NeoForge server APIs from {@link CollaborationServer}. */
final class ServerPlatform {
    private ServerPlatform() {}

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
        return NetworkRegistry.hasChannel(p.connection, Network.Clientbound.TYPE.id());
    }

    static boolean hasBothChannels(ServerPlayer p) {
        return hasClientChannel(p) && NetworkRegistry.hasChannel(p.connection, Network.Serverbound.TYPE.id());
    }

    static void sendToPlayer(ServerPlayer p, Network.Clientbound payload) {
        PacketDistributor.sendToPlayer(p, payload);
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
