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
        if (client != null && client.terrain().canRecord()) {
            int cx = pos.getX() >> 4, cz = pos.getZ() >> 4;
            int lx = pos.getX() & 15, lz = pos.getZ() & 15;
            client.terrain().markDirty(cx, cz);
            if (lx == 0) client.terrain().markLoadedDirty(cx - 1, cz);
            else if (lx == 15) client.terrain().markLoadedDirty(cx + 1, cz);
            if (lz == 0) client.terrain().markLoadedDirty(cx, cz - 1);
            else if (lz == 15) client.terrain().markLoadedDirty(cx, cz + 1);
        }
    }
}
