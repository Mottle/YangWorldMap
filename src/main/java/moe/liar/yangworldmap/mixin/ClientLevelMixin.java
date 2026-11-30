package moe.liar.yangworldmap.mixin;

import moe.liar.yangworldmap.client.MapClient;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {
    @Inject(method = "sendBlockUpdated", at = @At("TAIL"))
    private void yangworldmap$markBlockDirty(BlockPos pos, BlockState oldState, BlockState newState, int flags, CallbackInfo ci) {
        if (oldState == newState) return;
        if ((Object) this != net.minecraft.client.Minecraft.getInstance().level) return;
        MapClient client = MapClient.getIfInitialized();
        if (client != null && client.terrain().canRecord()) client.terrain().markDirty(pos.getX() >> 4, pos.getZ() >> 4);
    }
}
