package moe.liar.yangworldmap.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.fallacy.lib.ui.client.WindowHostScreen;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import moe.liar.yangworldmap.YangWorldMap;
import moe.liar.yangworldmap.client.ui.MapUi;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.AccessibilityOnboardingScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Blocks;
import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.system.MemoryStack;

/** Opt-in client-thread integration exercise. Only the dedicated smoke save is opened. */
public final class WorldSmoke {
    private static final String WORLD = "YangWorldMapSmoke";
    private static final List<String> results = new ArrayList<>();
    private static String stage = "title";
    private static long since = System.nanoTime();
    private static boolean finished, requestedIdentity;
    private static String pendingMinimapInstance;
    private static int frames, orientation;
    private static Integer originalGuiScale;
    private static int originalWindowWidth,originalWindowHeight;
    private static boolean coldMapPrepared;
    private static double moveX, moveZ;
    private static BlockPos block;
    private static CompletableFuture<Void> serverWork;
    private static volatile boolean screenshotDone;
    private static String screenshotName;
    private static String modeBeforeSurfacePreview;
    private static final double[] TERRAIN_ZOOMS={.51,.49,.51,.24,.26};
    private static int terrainZoomStep;
    private static Object terrainLastFrame;

    private WorldSmoke() {}

    public static void tick() {
        if (!Boolean.getBoolean("yangworldmap.worldSmoke") || finished) return;
        Minecraft mc = Minecraft.getInstance();
        try {
            if (System.nanoTime() - since > 120_000_000_000L) {
                String diagnostic = mc.gui.screen() instanceof WindowHostScreen host && host.window("yangworldmap:world_map") != null
                        ? moe.liar.yangworldmap.client.render.RenderSmokeProbe.isometricDiagnostics(host.window("yangworldmap:world_map").view()) : "map window absent";
                throw new IllegalStateException("Timeout in " + stage + "; screen=" + (mc.gui.screen() == null ? "none" : mc.gui.screen().getClass().getName()) + "; " + diagnostic);
            }
            switch (stage) {
                case "title" -> {
                    if (mc.gui.overlay() != null) return;
                    if (mc.gui.screen() instanceof AccessibilityOnboardingScreen) { mc.gui.setScreen(new TitleScreen()); return; }
                    if (!(mc.gui.screen() instanceof TitleScreen)) return;
                    originalGuiScale = mc.options.guiScale().get();
                    try (var stack = MemoryStack.stackPush()) {
                        var w = stack.mallocInt(1); var h = stack.mallocInt(1);
                        SDLVideo.SDL_GetWindowSize(mc.getWindow().handle(), w, h);
                        originalWindowWidth = w.get(0); originalWindowHeight = h.get(0);
                    }
                    mc.options.guiScale().set(2);
                    mc.resizeGui();
                    prepareWorld(mc.gameDirectory.toPath());
                    next("join");
                    mc.createWorldOpenFlows().openWorld(WORLD, () -> fail(new IllegalStateException("World open was cancelled")));
                }
                case "join" -> {
                    if (mc.level == null || mc.player == null || mc.getSingleplayerServer() == null) return;
                    results.add("joined integrated world " + WORLD);
                    // Creative and peaceful: mobs, falls and hunger must not interrupt the scripted stages.
                    var server = mc.getSingleplayerServer(); var id = mc.player.getUUID();
                    server.execute(() -> {
                        server.setDifficulty(net.minecraft.world.Difficulty.PEACEFUL, true);
                        var player = server.getPlayerList().getPlayer(id);
                        if (player != null) player.setGameMode(net.minecraft.world.level.GameType.CREATIVE);
                    });
                    next("identity");
                }
                case "identity" -> {
                    MapClient map = MapClient.get();
                    if (!requestedIdentity && !map.active()) {
                        if (mc.gui.screen() != null && !(mc.gui.screen() instanceof net.minecraft.client.gui.screens.ChatScreen) && mc.gui.screen().getClass().getName().contains("WindowHost"))
                            throw new IllegalStateException("Profile window opened instead of identifying the world automatically");
                        return;
                    }
                    if (!requestedIdentity) results.add("map identified automatically without opening profiles: " + map.instanceId()
                            + (mc.player.isCreative() ? " (creative)" : " (not creative yet)"));
                    if (!requestedIdentity && map.profileBinding() != null && map.identityFingerprint() != null) {
                        map.createInstance("World smoke " + java.util.UUID.randomUUID());
                        requestedIdentity = true;
                    }
                    if (!requestedIdentity || !map.active()) {
                        if (requestedIdentity && map.dataReadOnlyReason() != null) throw new IllegalStateException(map.dataReadOnlyReason());
                        return;
                    }
                    results.add("selected isolated map instance " + map.instanceId());
                    map.settings().setWorld(map.instanceId(),"terrain.recordingRadius",1);
                    // A missing surface region can trigger a singleplayer .mca preview of the entire region.
                    // Let live sampling create it first so the movement target stays outside the recorded area.
                    pendingMinimapInstance = map.instanceId();
                    map.settings().setWorld(pendingMinimapInstance, "minimap.enabled", false);
                    mc.gui.setScreen(null);
                    next("terrain");
                }
                case "terrain" -> {
                    MapClient map = MapClient.get();
                    int x = mc.player.getBlockX(), z = mc.player.getBlockZ();
                    if (map.terrain().column(map.dimension(), -1, x, z) == null) return;
                    if (pendingMinimapInstance != null) {
                        restoreMinimap();
                        return;
                    }
                    if(!moe.liar.yangworldmap.client.render.RenderSmokeProbe.minimapTerrainReady())return;
                    if(frames==0) {
                        // The first terrain the minimap shows must be under the player: loading grows outward.
                        if(!moe.liar.yangworldmap.client.render.RenderSmokeProbe.minimapCenterFilled())throw new IllegalStateException("Minimap showed terrain before the area under the player");
                        results.add("sampled terrain at " + x + "," + z + "; minimap filled the player's position first");
                    }
                    if (++frames < 40) return;
                    capture(mc, "world-hud.png", "move-start");
                }
                case "move-start" -> {
                    // This chunk was loaded while outside the recording radius. Moving
                    // into it must record it without requiring another chunk-load event.
                    moveX = ((mc.player.getBlockX() >> 4) + 3) * 16 + 8; moveZ = mc.player.getZ();
                    int targetChunkX=((int)Math.floor(moveX))>>4,targetChunkZ=((int)Math.floor(moveZ))>>4;
                    if(mc.level.getChunkSource().getChunk(targetChunkX,targetChunkZ,net.minecraft.world.level.chunk.status.ChunkStatus.FULL,false)==null)return;
                    if(MapClient.get().terrain().column(MapClient.get().dimension(),-1,(int)Math.floor(moveX),(int)Math.floor(moveZ))!=null)
                        throw new IllegalStateException("Movement regression requires an unrecorded loaded target chunk");
                    results.add("movement target already loaded outside recording radius and still unrecorded");
                    double y = mc.player.getY();
                    var server = mc.getSingleplayerServer();
                    var id = mc.player.getUUID();
                    serverWork = new CompletableFuture<>();
                    server.execute(() -> {
                        try {
                            var player = server.getPlayerList().getPlayer(id);
                            if (player == null) throw new IllegalStateException("Integrated server player missing");
                            player.teleportTo(moveX, y, moveZ);
                            serverWork.complete(null);
                        } catch (Throwable ex) { serverWork.completeExceptionally(ex); }
                    });
                    next("move-wait");
                }
                case "move-wait" -> {
                    if (!serverWork.isDone()) return;
                    serverWork.join();
                    if (Math.abs(mc.player.getX() - moveX) > 2 || Math.abs(mc.player.getZ() - moveZ) > 2) return;
                    MapClient map=MapClient.get();
                    if(map.terrain().column(map.dimension(),-1,mc.player.getBlockX(),mc.player.getBlockZ())==null)return;
                    if(!moe.liar.yangworldmap.client.render.RenderSmokeProbe.minimapCenterFilled())return;
                    results.add("already loaded chunk recorded after entering radius; minimap filled new player position");
                    map.settings().resetWorld(map.instanceId(),"terrain.recordingRadius");
                    results.add("integrated server teleport observed by client");
                    block = mc.player.blockPosition().offset(2, 0, 0);
                    var server = mc.getSingleplayerServer();
                    var id = mc.player.getUUID();
                    serverWork = new CompletableFuture<>();
                    server.execute(() -> {
                        try {
                            var player = server.getPlayerList().getPlayer(id);
                            if (player == null) throw new IllegalStateException("Integrated server player missing");
                            player.level().setBlockAndUpdate(block, Blocks.STONE.defaultBlockState());
                            serverWork.complete(null);
                        } catch (Throwable ex) { serverWork.completeExceptionally(ex); }
                    });
                    next("block-place");
                }
                case "block-place" -> {
                    if (!serverWork.isDone()) return;
                    serverWork.join();
                    if (!mc.level.getBlockState(block).is(Blocks.STONE)) return;
                    results.add("block placement observed by client " + block);
                    var server = mc.getSingleplayerServer(); var id = mc.player.getUUID();
                    serverWork = new CompletableFuture<>();
                    server.execute(() -> {
                        try {
                            var player = server.getPlayerList().getPlayer(id);
                            if (player == null) throw new IllegalStateException("Integrated server player missing");
                            player.level().destroyBlock(block, false);
                            serverWork.complete(null);
                        } catch (Throwable ex) { serverWork.completeExceptionally(ex); }
                    });
                    next("block-break");
                }
                case "block-break" -> {
                    if (!serverWork.isDone()) return;
                    serverWork.join();
                    if (!mc.level.getBlockState(block).isAir()) return;
                    results.add("block removal observed by client");
                    next("refresh-watch");
                }
                case "refresh-watch" -> {
                    if(!moe.liar.yangworldmap.client.render.RenderSmokeProbe.minimapTerrainReady())throw new IllegalStateException("Minimap terrain disappeared during block update refresh");
                    if(frames%4==0) {
                        var server=mc.getSingleplayerServer();var id=mc.player.getUUID();double x=mc.player.getX()+.15,y=mc.player.getY(),z=mc.player.getZ();
                        server.execute(()->{var player=server.getPlayerList().getPlayer(id);if(player!=null)player.teleportTo(x,y,z);});
                    }
                    if(++frames<80)return;
                    results.add("minimap terrain stayed visible for 80 ticks during continuous movement after block updates");
                    var map = MapClient.get();
                    var p = mc.player;
                    var forward = p.getViewVector(1.0f);
                    var point = map.newWaypoint(p.getX() + forward.x * 5, p.getEyeY() + forward.y * 5, p.getZ() + forward.z * 5, map.dimension(), "manual");
                    point.name = "Smoke marker";
                    if (!map.saveWaypoint(point)) throw new IllegalStateException("Could not save waypoint: active=" + map.active()
                            + " readOnly=" + map.dataReadOnly() + " reason=\"" + map.readOnlyReason() + "\" instance=" + (map.instance() == null ? null : map.instance().id)
                            + " dimension=" + map.dimension() + " at " + point.x + "," + point.y + "," + point.z + " (see log for write failures)");
                    map.saveJourney();
                    var filesBefore=journeyFiles(map);
                    map.saveJourney();map.saveJourney();
                    if(!filesBefore.equals(journeyFiles(map)))throw new IllegalStateException("Unchanged journey save touched data or backup files");
                    results.add("unchanged journey saves preserved data and backup files");
                    results.add("saved waypoint " + point.id);
                    next("marker");
                }
                case "marker" -> {
                    if(moe.liar.yangworldmap.client.render.WorldMarkers.lastRenderedCount<1)return;
                    if (++frames < 20) return;
                    results.add("world marker labels submitted: "+moe.liar.yangworldmap.client.render.WorldMarkers.lastLabels);
                    capture(mc, "world-marker.png", "map-open");
                }
                case "map-open" -> {
                    MapUi.openMap(); moe.liar.yangworldmap.client.ui.MapUiSmoke.view(false, 0);
                    if (!(mc.gui.screen() instanceof WindowHostScreen host) || host.window("yangworldmap:world_map") == null) throw new IllegalStateException("Map window did not open");
                    next("map-flat");
                }
                case "map-flat" -> {
                    if (++frames < 40) return;
                    if(Boolean.getBoolean("yangworldmap.fullscreenSmoke"))assertFullscreen(mc);
                    if (!(mc.gui.screen() instanceof WindowHostScreen host)) throw new IllegalStateException("Map host missing");
                    moe.liar.yangworldmap.client.render.BackgroundZoomSmoke.run();
                    results.add("production background kept both grid axes visible across continuous flat and isometric zoom");
                    moe.liar.yangworldmap.client.ui.MapUiSmoke.interactions(host);
                    results.add("map gestures, menu context, empty isometric zoom, search highlight after selecting the second row, edit and navigation verified");
                    moe.liar.yangworldmap.client.ui.WaypointMutationSmoke.run();
                    results.add("waypoint confirmations retain instance ownership; pending shared edits remain detached until accepted");
                    TerrainRecoverySmoke.run();
                    results.add("backfill skips known corrupt data and propagates cancellation and program errors");
                    RouteNavigationSmoke.run();
                    results.add("shared waypoint edit advances only the explicitly active route; ordinary waypoint navigation does not advance routes");
                    next("map-flat-restored");
                }
                case "map-flat-restored" -> {
                    if (++frames < 10) return;
                    capture(mc, "world-map-flat.png", "map-reopen-close");
                }
                case "map-reopen-close" -> {
                    if (++frames < 60) return;
                    reopenBefore = MapClient.get().terrain().tileStats();
                    results.add("flat map settled: " + reopenBefore);
                    mc.gui.setScreen(null); next("map-reopen");
                }
                case "map-reopen" -> {
                    if (++frames < 40) return;
                    var closed = MapClient.get().terrain().tileStats();
                    results.add("while closed: " + closed);
                    if (closed.pins() != 0) throw new IllegalStateException("Closed map still pins " + closed.pins() + " tile references");
                    MapUi.openMap(); next("map-reopen-first");
                }
                case "map-reopen-first" -> {
                    // The first frame after reopening shows what the cache kept.
                    if (frames++ == 1) { reopenFirst = MapClient.get().terrain().tileStats().last(); results.add("reopen first frame: " + reopenFirst); }
                    if (frames < 60) return;
                    var after = MapClient.get().terrain().tileStats();
                    results.add("reopen settled: " + after + " newRequests=" + (after.requested() - reopenBefore.requested())
                            + " newTextures=" + (after.createdTextures() - reopenBefore.createdTextures()));
                    var first = reopenFirst;
                    var before = reopenBefore.last();
                    if (first == null || first.visible() == 0 || first.lod() != before.lod() || first.hits() < before.hits())
                        throw new IllegalStateException("Reopened map lost cached tiles: before closing " + before + ", first frame " + first);
                    next(Boolean.getBoolean("yangworldmap.fullscreenSmoke") ? "fullscreen-resize" : "iso-open");
                }
                case "fullscreen-resize" -> {
                    SDLVideo.SDL_SetWindowSize(mc.getWindow().handle(),1024,700);
                    next("fullscreen-resized");
                }
                case "fullscreen-resized" -> {
                    if(++frames<30)return;assertFullscreen(mc);results.add("fullscreen map follows physical window resize");
                    capture(mc,"fullscreen-resized.png","fullscreen-sidebar");
                }
                case "fullscreen-sidebar" -> { clickMap(mc,"sidebar");next("fullscreen-sidebar-visible"); }
                case "fullscreen-sidebar-visible" -> {
                    if(++frames<10)return;assertFullscreen(mc);
                    var host=(WindowHostScreen)mc.gui.screen();
                    if(!host.window("yangworldmap:world_map").bindings().read("sidebar",Boolean.class))throw new IllegalStateException("Sidebar click did not open overlay");
                    results.add("sidebar opens over fullscreen canvas without shrinking map");
                    capture(mc,"fullscreen-sidebar.png","fullscreen-close");
                }
                case "fullscreen-close" -> { clickMap(mc,"close_map");next("fullscreen-closed"); }
                case "fullscreen-closed" -> {
                    if(mc.gui.screen() instanceof WindowHostScreen host&&host.window("yangworldmap:world_map")!=null)throw new IllegalStateException("Back button did not close map");
                    results.add("Back button closes fullscreen map");next("preview-open");
                }
                case "iso-open" -> {
                    if(Boolean.getBoolean("yangworldmap.coldMapSmoke")&&!coldMapPrepared) {
                        var map=MapClient.get();
                        if(!map.terrain().flushResult().success())throw new IllegalStateException("Cannot persist terrain before cold-cache test");
                        String instance=map.instanceId(),dimension=map.dimension();
                        map.settings().setWorld(instance,"terrain.recording",false);
                        map.terrain().activate(null,dimension);map.terrain().activate(instance,dimension);
                        coldMapPrepared=true;results.add("cold map test: terrain persisted; in-memory regions cleared; recording paused for isolated test instance");
                    }
                    moe.liar.yangworldmap.client.ui.MapUiSmoke.view(true, orientation);
                    next("iso-render");
                }
                case "iso-render" -> {
                    if (!(mc.gui.screen() instanceof WindowHostScreen host) || host.window("yangworldmap:world_map")==null)throw new IllegalStateException("Map disappeared during isometric test");
                    if (!moe.liar.yangworldmap.client.render.RenderSmokeProbe.isometricReady(host.window("yangworldmap:world_map").view())) { frames=0;return; }
                    if (++frames < 10) return;
                    results.add("isometric orientation "+orientation+" visible tiles ready after "+((System.nanoTime()-since)/1_000_000)+" ms");
                    if(Boolean.getBoolean("yangworldmap.coldMapSmoke")) {
                        results.add(moe.liar.yangworldmap.client.render.RenderSmokeProbe.isometricDiagnostics(host.window("yangworldmap:world_map").view()));
                        results.add("cold-load counters: "+moe.liar.yangworldmap.client.render.RenderSmokeProbe.diagnostics(host.window("yangworldmap:world_map").view(),MapClient.get().terrain()));
                    }
                    capture(mc, "world-map-iso-" + orientation + ".png", "iso-next");
                }
                case "iso-next" -> {
                    if (++orientation < 4) next("iso-open");
                    else next("iso-far");
                }
                case "iso-far" -> {
                    // Players usually zoom the flat map out before switching to isometric.
                    moe.liar.yangworldmap.client.ui.MapUiSmoke.view(false, 0);
                    moe.liar.yangworldmap.client.ui.MapUiSmoke.zoom(0.125);
                    moe.liar.yangworldmap.client.ui.MapUiSmoke.view(true, 0);
                    frames=0; next("iso-far-render");
                }
                case "iso-far-render" -> {
                    if (!(mc.gui.screen() instanceof WindowHostScreen host) || host.window("yangworldmap:world_map")==null)throw new IllegalStateException("Map disappeared during zoomed-out isometric test");
                    if (!moe.liar.yangworldmap.client.render.RenderSmokeProbe.isometricReady(host.window("yangworldmap:world_map").view())) return;
                    results.add("zoomed-out isometric ready: "+moe.liar.yangworldmap.client.render.RenderSmokeProbe.isometricDiagnostics(host.window("yangworldmap:world_map").view()));
                    capture(mc, "world-map-iso-far.png", "iso-far-done");
                }
                case "iso-far-done" -> { orientation=0; next("iso-follow-start"); }
                case "iso-follow-start" -> {
                    if(!(mc.gui.screen() instanceof WindowHostScreen host))throw new IllegalStateException("Map missing before follow test");
                    moe.liar.yangworldmap.client.render.IsoFollowSmoke.start(host,orientation);
                    frames=0;next("iso-follow-check");
                }
                case "iso-follow-check" -> {
                    if(++frames<3)return;
                    if(!(mc.gui.screen() instanceof WindowHostScreen host))throw new IllegalStateException("Map missing during follow test");
                    moe.liar.yangworldmap.client.render.IsoFollowSmoke.check(host);
                    if(++orientation<moe.liar.yangworldmap.client.render.IsoFollowSmoke.COUNT)next("iso-follow-start");
                    else {
                        results.add("Isometric follow centered the player within 1 pixel after zoom: four rotations, two scales, button and F key");
                        moe.liar.yangworldmap.client.ui.MapUiSmoke.view(false,0);
                        var bindings=host.window("yangworldmap:world_map").bindings();
                        modeBeforeSurfacePreview=bindings.read("mode",String.class);
                        bindings.write("mode","surface");
                        moe.liar.yangworldmap.client.ui.MapUiSmoke.followPlayer();
                        terrainZoomStep=0;
                        terrainLastFrame=moe.liar.yangworldmap.client.render.RenderSmokeProbe.flatTerrainFrame(host.window("yangworldmap:world_map").view());
                        moe.liar.yangworldmap.client.ui.MapUiSmoke.zoom(TERRAIN_ZOOMS[0]);
                        next("map-terrain-zoom");
                    }
                }
                case "map-terrain-zoom" -> {
                    if(!(mc.gui.screen() instanceof WindowHostScreen host) || host.window("yangworldmap:world_map")==null)
                        throw new IllegalStateException("Map missing during terrain zoom");
                    Object frame=moe.liar.yangworldmap.client.render.RenderSmokeProbe.flatTerrainFrame(host.window("yangworldmap:world_map").view());
                    if(frame==null || frame==terrainLastFrame)return;
                    boolean covered=moe.liar.yangworldmap.client.render.RenderSmokeProbe.flatTerrainCovered(frame,mc.player.getX(),mc.player.getZ());
                    // Establish a recorded baseline across the player's surroundings before changing LOD.
                    if(terrainZoomStep==0 && !covered)return;
                    if(!covered)throw new IllegalStateException("Recorded terrain disappeared at zoom "
                            +TERRAIN_ZOOMS[terrainZoomStep]);
                    if(++terrainZoomStep<TERRAIN_ZOOMS.length) {
                        terrainLastFrame=frame;
                        moe.liar.yangworldmap.client.ui.MapUiSmoke.zoom(TERRAIN_ZOOMS[terrainZoomStep]);
                    } else {
                        results.add("recorded terrain pixels remained in submitted flat tiles across zoom LOD changes in both directions");
                        moe.liar.yangworldmap.client.ui.MapUiSmoke.zoom(.5);
                        next("map-surface-paper");
                    }
                }
                case "map-surface-paper" -> {
                    if(++frames<30)return;
                    capture(mc,"world-map-surface.png","map-surface-done");
                }
                case "map-surface-done" -> {
                    var host=(WindowHostScreen)mc.gui.screen();
                    host.window("yangworldmap:world_map").bindings().write("mode",modeBeforeSurfacePreview);
                    moe.liar.yangworldmap.client.ui.MapUiSmoke.zoom(2);
                    mc.gui.setScreen(null);next("hud-editor-open");
                }
                case "hud-editor-open" -> {
                    moe.liar.yangworldmap.client.ui.SettingsScopeSmoke.run();
                    results.add("Settings display and writes respect scope; search does not expand page reset; policy locks retained");
                    moe.liar.yangworldmap.client.ui.WaypointKeysSmoke.start();
                    frames=0; next("waypoint-keys-mounted");
                }
                case "waypoint-keys-mounted" -> {
                    if(++frames<3)return;
                    moe.liar.yangworldmap.client.ui.WaypointKeysSmoke.runAfterMount();
                    results.add("Waypoint editor popup and focused controls retain Enter/Escape; explicit save shortcuts verified");
                    moe.liar.yangworldmap.client.ui.HudExperienceSmoke.run();
                    results.add("HUD editor scope, active preset and shared sizing behavior verified");
                    moe.liar.yangworldmap.client.ui.MapUi.openHudEditor(); frames=0; next("hud-editor-render");
                }
                case "hud-editor-render" -> {
                    if (!(mc.gui.screen() instanceof WindowHostScreen host) || host.window("yangworldmap:hud_editor")==null) return;
                    if (++frames < 60) return;
                    results.add("minimap layout editor shows the live minimap");
                    capture(mc, "hud-editor.png", "hud-editor-done");
                }
                case "hud-editor-done" -> { mc.gui.setScreen(null); next("preview-open"); }
                case "preview-open" -> {
                    // Pass a local received message through the registered chat handler and dispatch its actual click event.
                    var event = new net.neoforged.neoforge.client.event.ClientChatReceivedEvent.System(
                            Component.literal("[YWM] Smoke x:120 y:64 z:-350"), false);
                    net.neoforged.neoforge.common.NeoForge.EVENT_BUS.post(event);
                    ClickEvent click = event.getMessage().getSiblings().stream()
                            .map(component -> component.getStyle().getClickEvent())
                            .filter(ClickEvent.RunCommand.class::isInstance).findFirst()
                            .orElseThrow(() -> new IllegalStateException("Shared chat did not produce a RunCommand click"));
                    ClickScreen.dispatch(click, mc);
                    next("preview-wait");
                }
                case "preview-wait" -> {
                    if (!(mc.gui.screen() instanceof WindowHostScreen host) || host.window("yangworldmap:shared_preview") == null) return;
                    String details=host.window("yangworldmap:shared_preview").bindings().read("details",String.class);
                    if(!details.contains("Smoke")||!details.contains("X 120")||!details.contains("Y 64")||!details.contains("Z -350"))throw new IllegalStateException("Preview command opened incorrect content: "+details);
                    if (++frames < 20) return;
                    results.add("RunCommand click opened preview window");
                    capture(mc, "world-preview.png", "profiles-open");
                }
                case "screenshot" -> {
                    if (!screenshotDone) return;
                    Path file = output().getParent().resolve("screenshots").resolve(screenshotName);
                    if (!Files.isRegularFile(file) || Files.size(file) == 0) throw new IOException("Screenshot missing: " + file);
                    results.add("screenshot " + file);
                    next(afterScreenshot);
                }
                case "profiles-open" -> {
                    // An 854x480 window scaled to about 427x240 is smaller than the 576x570 profile window.
                    mc.gui.setScreen(null);
                    SDLVideo.SDL_SetWindowSize(mc.getWindow().handle(), 854, 480);
                    next("profiles-scale");
                }
                case "profiles-scale" -> {
                    if (++frames < 5) return;
                    // Retina framebuffers double the pixels; pick the scale that yields a screen about 427 wide.
                    mc.options.guiScale().set(Math.max(2, (int) Math.ceil(mc.getWindow().getWidth() / 430.0)));
                    mc.resizeGui();
                    next("profiles-resized");
                }
                case "profiles-resized" -> {
                    if (++frames < 10) return;
                    if (mc.getWindow().getGuiScaledWidth() >= 576) throw new IllegalStateException("Screen did not shrink: " + mc.getWindow().getGuiScaledWidth());
                    moe.liar.yangworldmap.client.ui.MapUi.openProfiles(); next("profiles-visible");
                }
                case "profiles-visible" -> {
                    if (!(mc.gui.screen() instanceof WindowHostScreen host) || host.window("yangworldmap:profiles") == null) return;
                    if (++frames < 20) return;
                    var view = host.window("yangworldmap:profiles").view();
                    var viewport = view.viewport();
                    int screenW = mc.getWindow().getGuiScaledWidth(), screenH = mc.getWindow().getGuiScaledHeight();
                    if (viewport.x() >= 0 && viewport.y() >= 0 && viewport.right() <= screenW && viewport.bottom() <= screenH) {
                        // The flex layout fits a 427x240 GUI outright, so no outer scrollbar is needed.
                        if (view.nodeAt(viewport.x() + viewport.width() / 2, viewport.bottom() - 14) == null) throw new IllegalStateException("Profiles footer missing at " + viewport);
                        results.add("profiles window fits the small screen: viewport=" + viewport + " screen=" + screenW + "x" + screenH);
                        capture(mc, "profiles.png", "done"); return;
                    }
                    // Larger than the GUI: its right edge must hold only the scrollbar.
                    int y = viewport.y() + viewport.height() / 2;
                    String gutter = view.nodeAt(viewport.right() - 3, y), content = view.nodeAt(viewport.right() - 12, y);
                    if (gutter != null) throw new IllegalStateException("Window content still lies under the outer scrollbar: " + gutter + " at " + viewport);
                    if (content == null) throw new IllegalStateException("No content beside the scrollbar gutter at " + viewport);
                    results.add("profiles window keeps content out of the scrollbar gutter: viewport=" + viewport + " edge=" + gutter + " inside=" + content);
                    capture(mc, "profiles.png", "done");
                }
                case "done" -> {
                    var map = MapClient.get();
                    var instance = map.instance();
                    map.skipRecording();
                    String paused = Component.translatable("yangworldmap.client.recording_paused").getString();
                    Path existing = Files.createTempFile(map.root(), "existing-backup-", ".zip");
                    try {
                        map.deleteProfile(map.profile(), existing);
                        throw new IllegalStateException("Expected backup failure");
                    } catch (FileAlreadyExistsException expected) {
                        if (!map.active() || map.instance() != instance || !paused.equals(map.recordingStatus()))
                            throw new IllegalStateException("Backup failure changed the selected map or resumed recording");
                    } finally {
                        Files.deleteIfExists(existing);
                    }
                    results.add("profile backup failure preserved the active map and its recording pause");
                    finish(null);
                }
                default -> throw new IllegalStateException("Unknown stage " + stage);
            }
        } catch (Exception ex) { fail(ex); }
    }

    private static String afterScreenshot;
    private static java.util.Map<String,String> journeyFiles(MapClient map) throws IOException {
        Path directory=map.root().resolve("instances").resolve(map.instanceId());
        var files=new java.util.TreeMap<String,String>();
        if(Files.exists(directory))try(var paths=Files.list(directory)) {
            for(Path path:paths.filter(p->Files.isRegularFile(p)&&(p.toString().endsWith(".json")||p.toString().endsWith(".json.bak"))).toList())
                files.put(path.getFileName().toString(),Files.getLastModifiedTime(path)+":"+java.util.Arrays.hashCode(Files.readAllBytes(path)));
        }
        return files;
    }
    private static void assertFullscreen(Minecraft mc) {
        if(!(mc.gui.screen() instanceof WindowHostScreen host)||host.window("yangworldmap:world_map")==null)throw new IllegalStateException("Fullscreen map absent");
        var window=host.window("yangworldmap:world_map");var bounds=window.view().screenBounds("canvas");
        if(bounds==null||bounds.x()!=0||bounds.y()!=0||bounds.width()!=mc.getWindow().getGuiScaledWidth()||bounds.height()!=mc.getWindow().getGuiScaledHeight())throw new IllegalStateException("Map canvas is not fullscreen: "+bounds+" "+MapUi.hostBoundsDiagnostic());
        if(window.options().draggable()||window.options().resizable()||host.isPauseScreen())throw new IllegalStateException("Fullscreen map retains floating-window or pause behavior");
        results.add("fullscreen canvas "+bounds+" "+MapUi.hostBoundsDiagnostic());
    }
    private static void clickMap(Minecraft mc,String node) {
        var host=(WindowHostScreen)mc.gui.screen();var bounds=host.window("yangworldmap:world_map").view().screenBounds(node);
        if(bounds==null)throw new IllegalStateException("Missing map control "+node);
        var click=new MouseButtonEvent(bounds.x()+bounds.width()/2.0,bounds.y()+bounds.height()/2.0,new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
        if(!host.mouseClicked(click,false))throw new IllegalStateException("Map control did not accept click: "+node);
        host.mouseReleased(click);
    }
    private static void capture(Minecraft mc, String name, String next) throws IOException {
        Path dir = output().getParent();
        Files.createDirectories(dir.resolve("screenshots"));
        Files.deleteIfExists(dir.resolve("screenshots").resolve(name));
        screenshotDone = false; screenshotName = name; afterScreenshot = next;
        next("screenshot");
        Screenshot.grab(dir.toFile(), name, mc.gameRenderer.mainRenderTarget(), 1, message -> screenshotDone = true);
    }
    private static moe.liar.yangworldmap.terrain.TerrainEngine.TileStats reopenBefore;
    private static moe.liar.yangworldmap.terrain.TerrainEngine.TileQuery reopenFirst;
    private static void next(String value) { stage = value; since = System.nanoTime(); frames = 0; YangWorldMap.LOGGER.info("World client test stage: {}",value); }
    private static Path output() { return Path.of(System.getProperty("yangworldmap.worldSmoke.output")).toAbsolutePath(); }

    private static void prepareWorld(Path game) throws IOException {
        Path source = game.resolve("world"), target = game.resolve("saves").resolve(WORLD);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(target) || !Files.isRegularFile(target.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Invalid smoke save: " + target);
            return;
        }
        if (!Files.isRegularFile(source.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS))
            throw new IOException("No existing smoke save or run/world/level.dat: " + source);
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempDirectory(target.getParent(), ".ywm-smoke-copy-");
        try {
            Files.walkFileTree(source, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (Files.isSymbolicLink(dir)) throw new IOException("Symlink in source world: " + dir);
                    Files.createDirectories(temp.resolve(source.relativize(dir))); return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (!attrs.isRegularFile()) throw new IOException("Non-regular file in source world: " + file);
                    String name = file.getFileName().toString();
                    if (!name.equals("session.lock") && !name.equals("yangworldmap-identity.txt"))
                        Files.copy(file, temp.resolve(source.relativize(file)));
                    return FileVisitResult.CONTINUE;
                }
            });
            Files.move(temp, target);
            results.add("created isolated copy of run/world");
        } finally {
            if (Files.exists(temp)) Files.walkFileTree(temp, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException { Files.delete(file); return FileVisitResult.CONTINUE; }
                @Override public FileVisitResult postVisitDirectory(Path dir, IOException ex) throws IOException { if (ex != null) throw ex; Files.delete(dir); return FileVisitResult.CONTINUE; }
            });
        }
    }
    private static void restoreMinimap() {
        if (pendingMinimapInstance == null) return;
        MapClient.get().settings().resetWorld(pendingMinimapInstance, "minimap.enabled");
        pendingMinimapInstance = null;
    }
    private static void fail(Exception ex) { finish(ex); }
    private static void finish(Exception failure) {
        if (finished) return;
        finished = true;
        restoreMinimap();
        if(requestedIdentity && MapClient.get().active())
            MapClient.get().settings().resetWorld(MapClient.get().instanceId(),"terrain.recordingRadius");
        if (failure != null) { results.add("FAILED at " + stage + ": " + failure); YangWorldMap.LOGGER.error("World smoke failed at " + stage, failure); }
        else results.add("PASS");
        try { Path file = output(); Files.createDirectories(file.getParent()); Files.write(file, results); }
        catch (Exception ex) { YangWorldMap.LOGGER.error("Cannot write world smoke result", ex); }
        Minecraft mc = Minecraft.getInstance();
        if(Boolean.getBoolean("yangworldmap.fullscreenSmoke")&&originalWindowWidth>0)SDLVideo.SDL_SetWindowSize(mc.getWindow().handle(),originalWindowWidth,originalWindowHeight);
        if (originalGuiScale != null) { mc.options.guiScale().set(originalGuiScale); mc.resizeGui(); }
        mc.stop();
    }
    private static final class ClickScreen extends Screen {
        private ClickScreen() { super(Component.empty()); }
        static void dispatch(ClickEvent event, Minecraft mc) { defaultHandleGameClickEvent(event, mc, null); }
    }
}
