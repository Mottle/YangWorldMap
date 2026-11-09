package moe.liar.yangworldmap.mixin;
import moe.liar.yangworldmap.client.identity.SpawnAccess;

import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundSetDefaultSpawnPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.world.level.storage.LevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin implements SpawnAccess {
    @Unique private LevelData.RespawnData yangworldmap$spawn;
    @Unique private int yangworldmap$generation;

    @Inject(method = "handleSetSpawn", at = @At("TAIL"))
    private void yangworldmap$onSpawn(ClientboundSetDefaultSpawnPositionPacket packet, CallbackInfo ci) {
        yangworldmap$spawn = packet.respawnData();
    }

    @Inject(method = "handleRespawn", at = @At("TAIL"))
    private void yangworldmap$onRespawn(ClientboundRespawnPacket packet, CallbackInfo ci) {
        yangworldmap$generation++;
    }

    @Override public LevelData.RespawnData yangworldmap$spawn() { return yangworldmap$spawn; }
    @Override public int yangworldmap$generation() { return yangworldmap$generation; }
}
