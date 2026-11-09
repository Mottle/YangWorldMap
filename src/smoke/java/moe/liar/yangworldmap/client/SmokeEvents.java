package moe.liar.yangworldmap.client;

import moe.liar.yangworldmap.YangWorldMap;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;

/**
 * Drives the opt-in graphical smoke checks. This source set exists only in development runs and is never packaged,
 * so the shipped mod holds no reference to it. Runs after the map client's own tick.
 */
@EventBusSubscriber(modid = YangWorldMap.MOD_ID, value = Dist.CLIENT)
final class SmokeEvents {
    private SmokeEvents() {}
    @SubscribeEvent(priority = EventPriority.LOW)
    static void tick(ClientTickEvent.Post event) {
        WorldSmoke.tick();
        if (!Boolean.getBoolean("yangworldmap.worldSmoke")) ClientSmoke.tick();
    }
}
