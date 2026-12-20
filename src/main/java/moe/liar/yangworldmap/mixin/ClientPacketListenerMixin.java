package moe.liar.yangworldmap.mixin;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.identity.SpawnAccess;

import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetDefaultSpawnPositionPacket;
import net.minecraft.world.level.storage.LevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin implements SpawnAccess {
    @Unique private LevelData.RespawnData yangworldmap$spawn;

    @Inject(method = "handleSetSpawn", at = @At("TAIL"))
    private void yangworldmap$onSpawn(ClientboundSetDefaultSpawnPositionPacket packet, CallbackInfo ci) {
        yangworldmap$spawn = packet.respawnData();
    }

    @Inject(method = "handleLightUpdatePacket", at = @At("TAIL"))
    private void yangworldmap$onLightUpdate(ClientboundLightUpdatePacket packet, CallbackInfo ci) {
        MapClient client = MapClient.getIfInitialized();
        if (client != null && client.terrain().canRecord()) {
            client.terrain().markLoadedDirty(packet.x(), packet.z());
        }
    }

    @Override public LevelData.RespawnData yangworldmap$spawn() { return yangworldmap$spawn; }
}
