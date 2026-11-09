package moe.liar.yangworldmap.mixin;

import com.mojang.realmsclient.dto.RealmsServer;
import com.mojang.realmsclient.util.task.GetServerDetailsTask;
import moe.liar.yangworldmap.client.identity.WorldIdentity;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GetServerDetailsTask.class)
public abstract class GetServerDetailsTaskMixin {
    @Inject(method = "<init>", at = @At("TAIL"))
    private void yangworldmap$realm(Screen parent, RealmsServer server, CallbackInfo ci) {
        WorldIdentity.setPendingRealmId(server.id);
    }
}
