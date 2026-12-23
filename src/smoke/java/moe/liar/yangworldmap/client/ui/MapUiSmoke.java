package moe.liar.yangworldmap.client.ui;

import com.mojang.blaze3d.platform.InputConstants;
import dev.fallacy.lib.ui.binding.ActionContext;
import dev.fallacy.lib.ui.client.WindowHostScreen;
import java.util.Objects;
import java.util.UUID;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.SmokeJourney;
import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.config.ServerPolicy;
import moe.liar.yangworldmap.core.Route;
import moe.liar.yangworldmap.core.Waypoint;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.network.chat.Component;

/** Development smoke driver for the same view model used by the live map window. */
public final class MapUiSmoke {
    private MapUiSmoke() {}
    public static void view(boolean isometric, int orientation) {
        if (!Boolean.getBoolean("yangworldmap.worldSmoke")) throw new IllegalStateException("World smoke is disabled");
        var state = MapUi.viewState();
        state.showHelp = false;
        state.setIsometric(isometric);
        if (state.isometric != isometric) throw new IllegalStateException("Isometric unavailable: " + state.isometricDisabledReason());
        state.orientation = Math.floorMod(orientation, 4);
    }
    /** Zooms the shared map view without animation, as a player scrolling out before switching views would. */
    public static void zoom(double zoom) { MapUi.viewState().setZoom(zoom); }
    public static void followPlayer() { MapUi.viewState().followPlayer(); }

    /** Restores the exact active policy; MapSettings intentionally has no public snapshot accessor. */
    private static ServerPolicy activePolicy(MapSettings settings) {
        try {
            var field=MapSettings.class.getDeclaredField("policy");
            field.setAccessible(true);
            return (ServerPolicy)field.get(settings);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot preserve smoke policy",e);
        }
    }

    private static void lockedMode(MapClient map, dev.fallacy.lib.ui.binding.BindingContext bindings, boolean isometric) {
        var state=MapUi.viewState();
        if(state.isometric!=isometric || !Objects.equals(state.dimension,map.dimension()))
            throw new IllegalStateException("Locked mode smoke requires the current dimension and expected view");
        String oldViewMode=state.mode, oldClientMode=map.mode();
        int oldLayer=state.layer;
        String oldBinding=bindings.read("mode",String.class);
        String requested="surface".equals(oldViewMode)?"cave":"surface";
        var settings=map.settings();
        ServerPolicy previous=activePolicy(settings), policy=new ServerPolicy();
        policy.exemptOperators=false;
        var rule=new ServerPolicy.Rule();
        rule.key="worldmap.mapType"; rule.mode="force"; rule.value=oldClientMode;
        rule.dimension=map.dimension(); policy.rules.add(rule);
        try {
            settings.setServerPolicy(policy);
            if(!settings.effective(rule.key,map.instanceId(),map.dimension()).locked())
                throw new IllegalStateException("Smoke policy did not lock map mode");
            bindings.write("mode",requested);
            String feedback=bindings.read("status",String.class);
            if(state.isometric!=isometric || !oldViewMode.equals(state.mode) || state.layer!=oldLayer
                    || !oldClientMode.equals(map.mode()) || !oldBinding.equals(bindings.read("mode",String.class)))
                throw new IllegalStateException("Locked mode changed client, view, layer, or selector");
            if(!Component.translatable("yangworldmap.ui.setting_locked").getString().equals(feedback))
                throw new IllegalStateException("Locked mode did not report rejection: " + feedback);
        } finally {
            settings.setServerPolicy(previous);
        }
    }

    private static void lockedAutoIsometric(MapClient map, dev.fallacy.lib.ui.binding.BindingContext bindings) {
        var state=MapUi.viewState();
        bindings.write("mode","auto");
        if(state.isometric || !"auto".equals(state.mode) || !"auto".equals(map.mode()))
            throw new IllegalStateException("Could not prepare auto mode for lock smoke");
        var settings=map.settings();
        ServerPolicy previous=activePolicy(settings), policy=new ServerPolicy();
        policy.exemptOperators=false;
        var rule=new ServerPolicy.Rule();
        rule.key="worldmap.mapType"; rule.mode="force"; rule.value="auto"; rule.dimension=map.dimension();
        policy.rules.add(rule);
        Object localBefore=settings.localValue(map.instanceId(),rule.key);
        try {
            settings.setServerPolicy(policy);
            if(!settings.effective(rule.key,map.instanceId(),map.dimension()).locked()
                    || settings.effective("worldmap.isometric",map.instanceId(),map.dimension()).locked())
                throw new IllegalStateException("Smoke requires locked auto and unlocked isometric");
            bindings.write("mode","isometric");
            if(!state.isometric || !"isometric".equals(bindings.read("mode",String.class)))
                throw new IllegalStateException("Locked auto should allow entering isometric");
            bindings.write("mode","cave");
            if(!state.isometric || !"auto".equals(state.mode) || !"auto".equals(map.mode())
                    || !"isometric".equals(bindings.read("mode",String.class))
                    || !Component.translatable("yangworldmap.ui.setting_locked").getString().equals(bindings.read("status",String.class)))
                throw new IllegalStateException("Locked auto should reject cave while retaining isometric and reporting the lock");
            bindings.write("mode","auto");
            if(state.isometric || !"auto".equals(state.mode) || !"auto".equals(map.mode())
                    || !"auto".equals(bindings.read("mode",String.class))
                    || !Objects.equals(localBefore,settings.localValue(map.instanceId(),rule.key)))
                throw new IllegalStateException("Locked auto should allow returning to auto without writing settings");
        } finally {
            settings.setServerPolicy(previous);
        }
    }

    private static void policyTransitions(WindowHostScreen host, MapClient map, dev.fallacy.lib.ui.binding.BindingContext bindings, double x, double y) {
        var state=MapUi.viewState(); var settings=map.settings();
        ServerPolicy previous=activePolicy(settings), policy=new ServerPolicy(); policy.exemptOperators=false;
        String current=map.dimension(), remote=current.equals("minecraft:the_nether")?"minecraft:overworld":"minecraft:the_nether";
        Object localBefore=settings.localValue(map.instanceId(),"worldmap.mapType");
        var currentMode=new ServerPolicy.Rule(); currentMode.key="worldmap.mapType"; currentMode.mode="force"; currentMode.value="surface"; currentMode.dimension=current;
        var remoteMode=new ServerPolicy.Rule(); remoteMode.key="worldmap.mapType"; remoteMode.mode="force"; remoteMode.value="surface"; remoteMode.dimension=remote;
        var surface=new ServerPolicy.Rule(); surface.key="mapType.surfaceEnabled"; surface.mode="force"; surface.value=false; surface.dimension=current;
        try {
            bindings.write("dimension",remote);
            bindings.write("mode","cave");
            if(!"cave".equals(state.mode)) throw new IllegalStateException("Remote cave choice was not retained");
            policy.rules.add(currentMode); policy.rules.add(remoteMode); policy.rules.add(surface);
            settings.setServerPolicy(policy);
            if(!"surface".equals(bindings.read("mode",String.class))) throw new IllegalStateException("Remote policy update did not reach selector");
            bindings.write("mode","cave");
            if(!"surface".equals(state.mode)) throw new IllegalStateException("Remote force accepted a forbidden mode");
            bindings.write("dimension",current);
            if(!"surface".equals(bindings.read("mode",String.class)) || state.displayedLayer()!=-1)
                throw new IllegalStateException("Current dimension restored stale mode or layer");
            var click=new MouseButtonEvent(x,y,new MouseButtonInfo(InputConstants.MOUSE_BUTTON_RIGHT, 0));
            host.mouseClicked(click,false); host.mouseReleased(click);
            if(state.contextMenuOpen()) throw new IllegalStateException("Disabled surface accepted canvas input");
            bindings.write("dimension",remote);
            policy.rules.remove(remoteMode); settings.setServerPolicy(policy);
            if(!"cave".equals(bindings.read("mode",String.class))) throw new IllegalStateException("Remote selection was lost after policy removal");
            if(!Objects.equals(localBefore,settings.localValue(map.instanceId(),"worldmap.mapType")))
                throw new IllegalStateException("Remote browsing wrote current settings");
        } finally {
            settings.setServerPolicy(previous);
            bindings.write("dimension",current); state.synchronize();
        }
    }

    /** Exercises the mounted map's input and bindings before the flat-map screenshot. */
    public static void interactions(WindowHostScreen host) {
        if (!Boolean.getBoolean("yangworldmap.worldSmoke")) throw new IllegalStateException("World smoke is disabled");
        var window = Objects.requireNonNull(host.window("yangworldmap:world_map"), "map window");
        var bindings = window.bindings();
        var state = MapUi.viewState();
        var map = MapClient.get();
        var bounds = Objects.requireNonNull(window.view().screenBounds("canvas"), "map canvas");
        double x = bounds.x() + bounds.width() * .6, y = bounds.y() + bounds.height() * .55;
        if (!"canvas".equals(window.view().nodeAt(x, y))) throw new IllegalStateException("Smoke input point is not on canvas");
        double oldX = state.centerX, oldZ = state.centerZ, oldZoom = state.zoom;
        boolean oldFollowing = state.following, oldIso = state.isometric, oldSidebar = bindings.read("sidebar", Boolean.class);
        String oldDimension = state.dimension, oldMode = state.mode, oldSearch = bindings.read("search", String.class);
        int oldLayer = state.layer, oldPlayerLayer=map.layer(); boolean oldFixedLayer=map.fixedLayer();
        Waypoint oldSelected = state.selectedWaypoint, oldTarget = map.navigation().target();
        Object oldSmooth = map.settings().localValue(map.instanceId(), "worldmap.smoothZoom");
        Waypoint first = null, second = null;
        Route route = null;
        try {
            var menu=Objects.requireNonNull(window.view().definition("more_menu"));
            if(!(menu.props().get("items") instanceof java.util.List<?> items)
                    || items.stream().noneMatch(item -> item instanceof java.util.Map<?,?> row && "tools".equals(row.get("id")))
                    || items.stream().noneMatch(item -> item instanceof java.util.Map<?,?> row && "settings".equals(row.get("id")))
                    || items.stream().anyMatch(item -> item instanceof java.util.Map<?,?> row && ("portals".equals(row.get("id")) || "hud".equals(row.get("id")))))
                throw new IllegalStateException("Map menu must group portal links under tools and minimap layout under settings");
            map.settings().setWorld(map.instanceId(), "worldmap.smoothZoom", true);
            var player = Objects.requireNonNull(map.currentPosition(), "player position");
            bindings.invoke("follow",new ActionContext("follow","click",null));
            double followX=state.centerX, followZ=state.centerZ;
            double followZoom=state.targetZoom();
            // Scrolling up outside the 48 px follow zone intentionally anchors to the cursor.
            double centerX = bounds.x() + bounds.width() / 2.0, centerY = bounds.y() + bounds.height() / 2.0;
            if(!host.mouseScrolled(centerX,centerY,0,1) || !state.following || state.targetZoom()==followZoom)
                throw new IllegalStateException("Wheel must zoom while preserving player follow");
            state.advanceZoom();
            if(state.centerX!=followX || state.centerZ!=followZ) throw new IllegalStateException("Following zoom moved the player center");
            if (Math.hypot(x-centerX, y-centerY) > 48 && (!host.mouseScrolled(x,y,0,1) || state.following))
                throw new IllegalStateException("Off-center zoom must switch to cursor anchoring");
            state.center(player.x() + 10000, player.z() + 10000);
            state.setZoom(2);
            double beforeZoom = state.targetZoom();
            if (!host.mouseScrolled(x, y, 0, 1) || state.targetZoom() == beforeZoom || state.zoom != beforeZoom)
                throw new IllegalStateException("Canvas wheel did not start smooth zoom");
            double centerBeforeDragX = state.centerX, centerBeforeDragZ = state.centerZ;
            var press = new MouseButtonEvent(x, y, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
            var drag = new MouseButtonEvent(x + 24, y + 13, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
            if (!host.mouseClicked(press, false)) throw new IllegalStateException("Canvas did not accept mouse press");
            try {
                if (!host.mouseDragged(drag, 24, 13)) throw new IllegalStateException("Canvas did not accept drag");
            } finally { host.mouseReleased(drag); }
            double draggedX = state.centerX, draggedZ = state.centerZ;
            if (Math.abs(draggedX - (centerBeforeDragX - 24 / state.zoom)) > 1e-8
                    || Math.abs(draggedZ - (centerBeforeDragZ - 13 / state.zoom)) > 1e-8)
                throw new IllegalStateException("Drag did not pan map by the expected amount");
            state.advanceZoom();
            if (Math.abs(state.centerX - draggedX) > 1e-8 || Math.abs(state.centerZ - draggedZ) > 1e-8)
                throw new IllegalStateException("Zoom animation overwrote dragged center");

            var rightClick = new MouseButtonEvent(x, y, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_RIGHT, 0));
            if (!host.mouseClicked(rightClick, false)) throw new IllegalStateException("Canvas did not accept right click");
            host.mouseReleased(rightClick);
            if (!state.contextMenuOpen()) throw new IllegalStateException("Canvas right click did not open context menu");
            var oldMenu = window.view().popups().bounds();
            bindings.write("dimension", "minecraft:the_nether");
            if (state.contextMenuOpen() || !"minecraft:the_nether".equals(bindings.read("dimension", String.class)))
                throw new IllegalStateException("Dimension change retained the old canvas context menu");
            var staleCreate = new MouseButtonEvent(oldMenu.x() + 8, oldMenu.y() + 31, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
            host.mouseClicked(staleCreate, false); host.mouseReleased(staleCreate);
            if (Minecraft.getInstance().gui.screen() != host || window.view().popups().blocksInput())
                throw new IllegalStateException("Stale menu created a waypoint or retained input capture");
            bindings.write("dimension", map.dimension());

            host.mouseClicked(rightClick, false); host.mouseReleased(rightClick);
            var temporaryMenu = window.view().popups().bounds();
            double contextX = state.centerX + (x - (bounds.x() + bounds.width() / 2.0)) / state.zoom, contextZ = state.centerZ + (y - (bounds.y() + bounds.height() / 2.0)) / state.zoom;
            int before = map.waypoints().size();
            var createTemporary = new MouseButtonEvent(temporaryMenu.x() + 8, temporaryMenu.y() + 45, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
            host.mouseClicked(createTemporary, false); host.mouseReleased(createTemporary);
            if (map.waypoints().size() != before + 1) throw new IllegalStateException("Popup did not create one waypoint");
            var temporary = map.waypoints().getLast();
            if (!"temporary".equals(temporary.type) || temporary.x != contextX || temporary.z != contextZ
                    || !map.dimension().equals(temporary.dimension) || window.view().popups().blocksInput())
                throw new IllegalStateException("Popup temporary waypoint did not use its captured coordinates or close");
            SmokeJourney.waypoints(map).removeLast();
            map.markWaypointsChanged();

            policyTransitions(host,map,bindings,x,y);
            bindings.write("dimension",map.dimension());
            if(state.setMode("cave")) {
                state.setLayer(Math.max(0,map.layer()));
                if(!map.fixedLayer() || !"cave".equals(state.mode)) throw new IllegalStateException("Manual cave layer must fix height in cave mode");
                if(state.dimensionMetadata()!=null && bindings.read("layerStatus",String.class).isBlank()) throw new IllegalStateException("Cave layer must display its Y range and follow state");
                int localLayer=map.layer(); boolean fixed=map.fixedLayer();
                bindings.write("dimension","minecraft:the_nether".equals(map.dimension())?"minecraft:overworld":"minecraft:the_nether");
                state.setLayer(0); state.followHeight();
                if(map.layer()!=localLayer || map.fixedLayer()!=fixed) throw new IllegalStateException("Remote height controls changed the player dimension");
                bindings.write("dimension",map.dimension());
                state.followHeight();
                if(!map.fixedLayer() && !"auto".equals(state.mode)) throw new IllegalStateException("Height follow must return to auto mode");
            }
            lockedMode(map,bindings,false);
            bindings.write("mode", "isometric");
            if (!state.isometric) throw new IllegalStateException("Isometric unavailable: " + state.isometricDisabledReason());
            if (!"isometric".equals(bindings.read("mode", String.class)))
                throw new IllegalStateException("Mode selector did not show isometric view");
            lockedMode(map,bindings,true);
            lockedAutoIsometric(map,bindings);
            bindings.write("mode", "isometric");
            if (!state.isometric) throw new IllegalStateException("Could not restore isometric smoke view");
            state.center(10_000_000, 10_000_000);
            state.setZoom(2);
            if (map.terrain().column(state.dimension, -1, 10_000_000, 10_000_000) != null)
                throw new IllegalStateException("Far isometric test location has recorded terrain");
            beforeZoom = state.targetZoom();
            if (!host.mouseScrolled(x, y, 0, 1) || state.targetZoom() == beforeZoom)
                throw new IllegalStateException("Wheel did not zoom empty isometric terrain");
            bindings.write("mode", "auto");
            if (state.isometric || !"auto".equals(bindings.read("mode", String.class)))
                throw new IllegalStateException("Mode selector did not return from isometric to auto");

            String name = "Smoke search " + UUID.randomUUID();
            first = map.newWaypoint(1234, 70.0, -5678, map.dimension(), "manual");
            first.name = name;
            second = map.newWaypoint(1254, 71.0, -5678, map.dimension(), "manual");
            second.name = name + " other";
            if (!map.saveWaypoint(first) || !map.saveWaypoint(second)) throw new IllegalStateException("Could not save temporary smoke waypoints");
            var action = new ActionContext(window.view(), "search", "commit", null, null);
            bindings.write("search", "x:12 z:34 dimension:minecraft:the_nether");
            bindings.invoke("searchCommit", action);
            if (!"minecraft:the_nether".equals(bindings.read("dimension", String.class)))
                throw new IllegalStateException("Coordinate search dimension binding is stale");
            bindings.write("search", name);
            window.view().relayout();
            window.view().tick();
            FallacyContextMenuBinder.refresh(host);
            window.view().requestFocus("groups");
            host.keyPressed(new net.minecraft.client.input.KeyEvent(InputConstants.KEY_DOWN, 0, 0));
            if("\u0001all".equals(bindings.read("group",String.class)))
                throw new IllegalStateException("Group dropdown did not accept keyboard selection");
            FallacyContextMenuBinder.refresh(host);
            window.view().tick();
            if(!"groups".equals(window.view().focusedNodeId()))
                throw new IllegalStateException("Menu options refresh lost group keyboard focus");
            host.keyPressed(new net.minecraft.client.input.KeyEvent(InputConstants.KEY_UP, 0, 0));
            if(!"\u0001all".equals(bindings.read("group",String.class)))
                throw new IllegalStateException("Group dropdown could not return to all groups after refresh");
            FallacyContextMenuBinder.refresh(host);
            window.view().tick();
            var table=Objects.requireNonNull(window.view().screenBounds("results"));
            host.mouseMoved(table.x()+10,table.y()+17);
            if(!first.id.equals(state.hoveredWaypointId)) throw new IllegalStateException("Sidebar hover did not highlight the first waypoint");
            host.mouseMoved(x,y);
            if(state.hoveredWaypointId!=null) throw new IllegalStateException("Sidebar hover highlight remained after pointer leave");
            window.view().requestFocus("results");
            host.keyPressed(new net.minecraft.client.input.KeyEvent(InputConstants.KEY_END, 0, 0));
            if (!second.id.equals(FallacyTableView.selected(window.view(), "results")) || state.selectedWaypoint != second)
                throw new IllegalStateException("Table End key did not select and highlight the second search result");
            bindings.invoke("searchCommit", action);
            window.view().tick();
            if (!first.id.equals(FallacyTableView.selected(window.view(), "results")))
                throw new IllegalStateException("Search submit left the old table row highlighted");
            if (state.selectedWaypoint != first || state.centerX != first.x || state.centerZ != first.z
                    || !first.dimension.equals(bindings.read("dimension", String.class)))
                throw new IllegalStateException("Search did not select and locate the first waypoint in its dimension");
            bindings.invoke("targetResult", action);
            if (map.navigation().target() != first) throw new IllegalStateException("Target action did not use located waypoint");
            bindings.invoke("editResult", action);
            if (!(Minecraft.getInstance().gui.screen() instanceof WindowHostScreen editorHost) || editorHost.window(WaypointEditor.ID) == null)
                throw new IllegalStateException("Edit action did not open waypoint editor");
            var editor = editorHost.window(WaypointEditor.ID).bindings();
            if (!name.equals(editor.read("name", String.class)) || Double.parseDouble(editor.read("x", String.class)) != first.x
                    || Double.parseDouble(editor.read("z", String.class)) != first.z)
                throw new IllegalStateException("Edit action opened the wrong waypoint");
            editorHost.onClose();
            if (Minecraft.getInstance().gui.screen() != host) throw new IllegalStateException("Waypoint editor did not return to map");

            // Pick B on the canvas after selecting A in the list; the list actions must now target B.
            state.setZoom(1);
            state.center(second.x-30,second.z+25);
            double pointX=bounds.x()+bounds.width()/2.0+30, pointY=bounds.y()+bounds.height()/2.0-25;
            if (!"canvas".equals(window.view().nodeAt(pointX,pointY))) throw new IllegalStateException("Canvas selection point is covered");
            bindings.invoke("wp_selectAll",action);
            @SuppressWarnings("unchecked") var rows=(dev.fallacy.lib.ui.binding.ItemSource<Waypoint>)bindings.source("waypoint_rows");
            var dragPress=new MouseButtonEvent(pointX+30,pointY-20,new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
            var dragRelease=new MouseButtonEvent(pointX+40,pointY-15,new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
            if(!host.mouseClicked(dragPress,false)) throw new IllegalStateException("Canvas did not accept batch-selection drag press");
            if(state.selectedWaypoint!=first || !"✔".equals(rows.field(first,"checked")) || !"✔".equals(rows.field(second,"checked")))
                throw new IllegalStateException("Canvas press changed the batch selection");
            try {
                if(!host.mouseDragged(dragRelease,10,5)) throw new IllegalStateException("Canvas did not accept batch-selection drag");
            } finally { host.mouseReleased(dragRelease); }
            if(state.selectedWaypoint!=first || !first.id.equals(FallacyTableView.selected(window.view(),"results"))
                    || !"✔".equals(rows.field(first,"checked")) || !"✔".equals(rows.field(second,"checked")))
                throw new IllegalStateException("Canvas drag changed the batch selection");
            state.center(second.x-30,second.z+25);
            var canvasPick=new MouseButtonEvent(pointX,pointY,new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
            host.mouseClicked(canvasPick,false);
            if(state.selectedWaypoint!=first || !"✔".equals(rows.field(first,"checked")) || !"✔".equals(rows.field(second,"checked")))
                throw new IllegalStateException("Canvas click selected before release");
            host.mouseReleased(canvasPick);
            if (state.selectedWaypoint!=second || !second.id.equals(FallacyTableView.selected(window.view(),"results"))
                    || !bindings.read("wp_selectedDetails",String.class).contains(second.name))
                throw new IllegalStateException("Canvas selection did not update the waypoint manager");
            bindings.invoke("editResult",action);
            if (!(Minecraft.getInstance().gui.screen() instanceof WindowHostScreen canvasEditor) || canvasEditor.window(WaypointEditor.ID)==null
                    || !second.name.equals(canvasEditor.window(WaypointEditor.ID).bindings().read("name",String.class)))
                throw new IllegalStateException("Editor did not use the canvas-selected waypoint");
            canvasEditor.onClose();
            var canvasRight=new MouseButtonEvent(pointX,pointY,new MouseButtonInfo(InputConstants.MOUSE_BUTTON_RIGHT, 0));
            host.mouseClicked(canvasRight,false); host.mouseReleased(canvasRight);
            if (state.selectedWaypoint!=second || !second.id.equals(FallacyTableView.selected(window.view(),"results")))
                throw new IllegalStateException("Right click did not synchronize the canvas selection");
            state.closeContextMenu();
            var canvasEmpty=new MouseButtonEvent(pointX+30,pointY-20,new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
            host.mouseClicked(canvasEmpty,false); host.mouseReleased(canvasEmpty);
            if (state.selectedWaypoint!=null || FallacyTableView.selected(window.view(),"results")!=null
                    || !bindings.read("wp_selectedDetails",String.class).isEmpty())
                throw new IllegalStateException("Empty canvas click left a stale waypoint selection");
            bindings.invoke("searchCommit",action);

            bindings.write("search", name + " missing");
            if (state.selectedWaypoint != null || FallacyTableView.selected(window.view(), "results") != null)
                throw new IllegalStateException("Changing the search left a stale map or table selection");
            bindings.write("search", name);
            bindings.invoke("searchCommit", action);
            bindings.invoke("wp_trash", action);
            if (state.selectedWaypoint != null || FallacyTableView.selected(window.view(), "results") != null)
                throw new IllegalStateException("Opening the recycle bin left a stale map or table selection");
            FallacyContextMenuBinder.refresh(host);
            var sidebarMenu=window.view().definition("manager_more");
            String backLabel=Component.translatable("yangworldmap.ui.back_to_waypoints").getString();
            if(!(sidebarMenu.props().get("items") instanceof java.util.List<?> trashItems)
                    || trashItems.stream().noneMatch(item -> item instanceof java.util.Map<?,?> row && "trash".equals(row.get("id")) && backLabel.equals(row.get("label"))))
                throw new IllegalStateException("Recycle bin menu lacks a return-to-waypoints entry");
            bindings.invoke("wp_trash", action);
            bindings.invoke("searchCommit", action);

            var position=map.currentPosition();
            bindings.invoke("wp_add", action);
            if (!(Minecraft.getInstance().gui.screen() instanceof WindowHostScreen addHost) || addHost.window(WaypointEditor.ID)==null)
                throw new IllegalStateException("Sidebar add did not open the editor");
            var draft=addHost.window(WaypointEditor.ID).bindings();
            if (position==null || Double.parseDouble(draft.read("x",String.class))!=Math.floor(position.x())
                    || Double.parseDouble(draft.read("z",String.class))!=Math.floor(position.z())
                    || !position.dimension().equals(draft.read("dimension",String.class)))
                throw new IllegalStateException("Sidebar add did not preserve the current position");
            addHost.onClose();
            if (Minecraft.getInstance().gui.screen() != host) throw new IllegalStateException("Add editor did not return to map");
            MapUi.openWaypoints();
            if (Minecraft.getInstance().gui.screen() != host || !bindings.read("sidebar",Boolean.class))
                throw new IllegalStateException("Manager entry did not reveal the existing map sidebar");

            route = new Route();
            route.name = "Smoke route " + UUID.randomUUID();
            route.points.add(first);
            SmokeJourney.routes(map).add(route);
            map.markRoutesChanged();
            Waypoint replacement = new WaypointDraft(first).build();
            replacement.x += 100; replacement.z -= 100;
            if (replacement == first || !map.saveWaypoint(replacement)) throw new IllegalStateException("Could not save edited waypoint");
            var target = map.navigation().target();
            if (target == null || !first.id.equals(target.id) || target.x != replacement.x || target.z != replacement.z)
                throw new IllegalStateException("Navigation target did not follow saved waypoint coordinates");
            if (route.target() != replacement || route.target() != target)
                throw new IllegalStateException("Route target did not follow the replacement navigation waypoint");
        } finally {
            if (Minecraft.getInstance().gui.screen() instanceof WindowHostScreen current && current != host && current.window(WaypointEditor.ID) != null) current.onClose();
            if (route != null) {
                SmokeJourney.routes(map).remove(route);
                map.markRoutesChanged();
                map.saveJourney();
            }
            if (first != null || second != null) {
                String firstId = first == null ? null : first.id, secondId = second == null ? null : second.id;
                SmokeJourney.waypoints(map).removeIf(p -> p.id.equals(firstId) || p.id.equals(secondId));
                map.markWaypointsChanged();
                if (!map.saveAllWaypoints()) throw new IllegalStateException("Could not clean up smoke waypoints");
            }
            if (oldTarget == null) map.navigation().clear(); else map.navigateTo(oldTarget);
            bindings.write("search", oldSearch);
            if (bindings.read("sidebar", Boolean.class) != oldSidebar) bindings.invoke("sidebar", new ActionContext("sidebar", "click", null));
            if (oldSmooth == null) map.settings().resetWorld(map.instanceId(), "worldmap.smoothZoom");
            else map.settings().setWorld(map.instanceId(), "worldmap.smoothZoom", oldSmooth);
            state.setDimension(oldDimension);
            state.setIsometric(oldIso);
            state.setZoom(oldZoom);
            state.centerX = oldX; state.centerZ = oldZ; state.following = oldFollowing; state.selectedWaypoint = oldSelected;
            state.setMode(oldMode); state.layer = oldLayer;
            if(oldFixedLayer) map.setLayer(oldPlayerLayer); else map.followLayer();
        }
    }
}
