package moe.liar.yangworldmap.client;

import dev.fallacy.lib.ui.event.RegisterUiEvent;
import moe.liar.yangworldmap.YangWorldMap;
import moe.liar.yangworldmap.client.render.EntityIconResolver;
import moe.liar.yangworldmap.client.render.WorldMarkers;
import moe.liar.yangworldmap.client.ui.MapUi;
import moe.liar.yangworldmap.network.ClientBridge;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.*;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;

/** The common mod constructor never loads this entry or its FallacyLib references. */
@Mod(value = YangWorldMap.MOD_ID, dist = Dist.CLIENT)
public final class YangWorldMapClient {
    public YangWorldMapClient(IEventBus modBus) {
        modBus.addListener(MapKeys::register);
        modBus.addListener((RegisterUiEvent e) -> MapUi.register(e));
        modBus.addListener((AddClientReloadListenersEvent e) -> e.addListener(
            Identifier.fromNamespaceAndPath(YangWorldMap.MOD_ID,"map_colors"),
            (ResourceManagerReloadListener) manager -> {
                MapClient.reloadIfPresent();
                EntityIconResolver.clearCache();
            }));
        var bus = NeoForge.EVENT_BUS;
        bus.addListener((ClientTickEvent.Post e) -> MapClient.get().tick());
        // In 26.3 Pre follows GUI extraction, so reset before the next extraction.
        bus.addListener((RenderFrameEvent.Pre e) -> {
            var client = MapClient.getIfInitialized();
            if (client != null) client.beginFrame();
        });
        WorldMarkers.register(bus);
        EntityIconResolver.register(bus);
        bus.addListener((ClientPlayerNetworkEvent.LoggingIn e) -> {
            boolean initialized = MapClient.getIfInitialized() != null;
            MapClient.get();
            if (initialized) ClientBridge.disconnectedFromServer();
        });
        bus.addListener((ClientPlayerNetworkEvent.LoggingOut e) -> ClientBridge.disconnectedFromServer());
        bus.addListener((ClientPlayerNetworkEvent.Clone e) -> {
            var client = MapClient.getIfInitialized();
            if (client != null) client.onPlayerRespawn();
        });
        bus.addListener((GameShuttingDownEvent e) -> MapClient.shutdownIfPresent());
        bus.addListener((ChunkEvent.Load e) -> {
            var client = MapClient.getIfInitialized();
            if (client != null && e.getLevel().isClientSide()) { var pos = e.getChunk().getPos(); client.terrain().onChunkLoaded(pos.x(), pos.z()); }
        });
        bus.addListener((ChunkEvent.Unload e) -> {
            var client = MapClient.getIfInitialized();
            if (client != null && e.getLevel().isClientSide() && e.getChunk() instanceof net.minecraft.world.level.chunk.LevelChunk chunk) client.terrain().onChunkUnloaded(chunk);
        });
        bus.addListener(MapChat::registerCommands);
        bus.addListener(MapChat::received);
    }
}
