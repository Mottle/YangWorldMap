package moe.liar.yangworldmap;

import com.mojang.logging.LogUtils;
import moe.liar.yangworldmap.network.Network;
import moe.liar.yangworldmap.server.CollaborationServer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;

@Mod(YangWorldMap.MOD_ID)
public final class YangWorldMap {
    public static final String MOD_ID = "yangworldmap";
    public static final Logger LOGGER = LogUtils.getLogger();

    public YangWorldMap(IEventBus modBus) {
        modBus.addListener(Network::registerPayloads);
        CollaborationServer.register(NeoForge.EVENT_BUS);
        LOGGER.info("YangWorldMap initialized (server mode: {})", CollaborationServer.runtimeMode());
    }
}
