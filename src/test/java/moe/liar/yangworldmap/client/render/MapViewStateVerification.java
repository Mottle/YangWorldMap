package moe.liar.yangworldmap.client.render;

public final class MapViewStateVerification {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static void near(double actual, double expected) {
        check(Math.abs(actual-expected)<1e-9, actual+" != "+expected);
    }
    private static double[] terrainProjection(double x,double z,double y,int orientation,double scale) throws Exception {
        var method=IsometricCache.class.getDeclaredMethod("project",double.class,double.class,double.class,int.class,double.class);
        method.setAccessible(true);
        return (double[])method.invoke(null,x,z,y,orientation,scale);
    }
    private static void verifyFollowProjection() throws Exception {
        var bounds=new dev.fallacy.lib.ui.layout.PixelRect(17,23,800,460);
        for(int orientation=0;orientation<4;orientation++) for(double height:new double[]{-64,64,131.5,320})
            for(double zoom:new double[]{.125,2,16}) for(double scale:new double[]{.5,1,2}) {
                var s=new MapViewState(); s.isometric=true; s.orientation=orientation; s.zoom=zoom; s.heightScale=scale;
                s.center(300,-200);
                s.zoomAround(8,260,-150,20,-30,true);
                s.advanceZoom(); double interruptedZoom=s.zoom;
                s.follow(); s.followPosition(101.25,height,-47.75);
                s.advanceZoom(); near(s.zoom,interruptedZoom); near(s.targetZoom(),interruptedZoom);
                s.zoomFollowing(zoom*1.2,true); s.advanceZoom(); s.followPosition(101.25,height,-47.75);
                check(s.following,"zoom after follow must keep following");
                near(s.targetZoom(),Math.min(32,zoom*1.2));
                double[] player=MapWidgets.project(bounds,s,101.25,-47.75,height);
                near(player[0],417); near(player[1],253);
                // Compare the actual terrain cache projection and camera origin with the overlay projection.
                double[] camera=terrainProjection(s.centerX,s.centerZ,64,orientation,scale);
                for(double[] world:new double[][]{{101.25,-47.75,height},{110,-52,height-7}}) {
                    double[] terrain=terrainProjection(world[0],world[1],world[2],orientation,scale);
                    double[] overlay=MapWidgets.project(bounds,s,world[0],world[1],world[2]);
                    near(overlay[0],417+(terrain[0]-camera[0])*s.zoom);
                    near(overlay[1],253+(terrain[1]-camera[1])*s.zoom);
                }
                double current=s.zoom;
                s.center(3,4); s.follow(); s.advanceZoom();
                near(s.zoom,current); near(s.targetZoom(),current);
                s.followPosition(101.25,height,-47.75);
                player=MapWidgets.project(bounds,s,101.25,-47.75,height);
                near(player[0],417); near(player[1],253);
                s.isometric=false; s.followPosition(101.25,height,-47.75);
                near(s.centerX,101.25); near(s.centerZ,-47.75);
                s.isometric=true; s.setZoom(3.5); s.center(50,70); s.follow();
                s.followPosition(101.25,height,-47.75); s.advanceZoom();
                near(s.zoom,3.5); near(s.targetZoom(),3.5);
                player=MapWidgets.project(bounds,s,101.25,-47.75,height);
                near(player[0],417); near(player[1],253);
            }
    }
    public static void main(String[] args) throws Exception {
        verifyFollowProjection();
        MapViewState s=new MapViewState();
        s.zoomAround(8,100,200,30,-20,true);
        s.center(-12,34);
        s.advanceZoom();
        near(s.centerX,-12); near(s.centerZ,34); near(s.targetZoom(),s.zoom);
        s.zoomAround(8,100,200,30,-20,true);
        s.follow(); s.advanceZoom();
        check(s.following && s.targetZoom()==s.zoom,"follow must cancel anchored animation");
        s.centerX=15; s.centerZ=25; s.zoomFollowing(4,true); s.advanceZoom();
        check(s.following && s.targetZoom()==4,"following zoom must keep following and target the requested scale");
        near(s.centerX,15); near(s.centerZ,25);

        s.centerX=10; s.centerZ=-5; s.zoom=2;
        for(int orientation=0;orientation<4;orientation++) {
            s.orientation=orientation;
            double[] p=MapWidgets.isometricZoomFallback(s,48,-16);
            check(p.length==2,"zoom fallback must not claim a terrain height");
            double x=p[0]-s.centerX,z=p[1]-s.centerZ;
            double rx,rz;
            switch(orientation) {
                case 1 -> {rx=-z;rz=x;}
                case 2 -> {rx=-x;rz=-z;}
                case 3 -> {rx=z;rz=-x;}
                default -> {rx=x;rz=z;}
            }
            near((rx-rz)*2*s.zoom,48); near((rx+rz)*s.zoom,-16);
        }
        var none=java.util.List.of();
        check(moe.liar.yangworldmap.client.ui.MinimapSizing.size(100,true,false,100,null,150,none,800,600)==150,"enlargement must respect maximum");
        check(moe.liar.yangworldmap.client.ui.MinimapSizing.size(100,true,true,120,null,null,none,800,600)==120,"enlargement must respect locked size");
        check(moe.liar.yangworldmap.client.ui.MinimapSizing.size(100,true,false,100,null,null,java.util.List.of(100,150),800,600)==100,"enlargement must respect allowed sizes");
        check(moe.liar.yangworldmap.client.ui.MinimapSizing.size(100,true,false,100,null,150,none,100,100)==68,"screen fit applies after policy");
        Object first=new Object(), second=new Object();
        int[] closes={0};
        s.openContextMenu(first,()->{closes[0]++; s.contextMenuClosed(first);});
        s.openContextMenu(second,()->{closes[0]++; s.contextMenuClosed(second);});
        check(closes[0]==1 && s.ownsContextMenu(second),"old close callback must not invalidate replacement");
        s.closeContextMenu();
        check(closes[0]==2 && !s.contextMenuOpen(),"invalidation must close popup");
        var forced=new moe.liar.yangworldmap.config.MapSettings.Effective("surface","cave","server_force",true,null,null,null,java.util.List.of());
        var limited=new moe.liar.yangworldmap.config.MapSettings.Effective("auto","surface","server_limit",false,null,null,null,java.util.List.of("auto","cave"));
        var unrestricted=new moe.liar.yangworldmap.config.MapSettings.Effective("auto","auto","default",false,null,null,null,java.util.List.of());
        check("surface".equals(MapViewState.constrainedMode("cave",forced)),"force must override remote choice");
        check("auto".equals(MapViewState.constrainedMode("surface",limited)),"limit must reject disallowed remote choice");
        check("cave".equals(MapViewState.constrainedMode("cave",limited)),"allowed remote choice must survive limit");
        check("cave".equals(MapViewState.constrainedMode("cave",unrestricted)),"remote choice must not follow unrelated defaults");
        check("mapType.surfaceEnabled".equals(MapViewState.disabledLayerKey(-1,false,true,true)),"surface cache must be blocked");
        check(MapViewState.disabledLayerKey(0,false,true,true)==null,"surface policy must not block a cave layer");
        check("cave.enabled".equals(MapViewState.disabledLayerKey(0,true,false,true)),"disabled caves must block cave layers");
        check("mapType.caveEnabled".equals(MapViewState.disabledLayerKey(3,true,true,false)),"disabled cave type must block cave layers");
        MapViewState v=new MapViewState();
        v.dimension="minecraft:overworld";
        v.center(800,-1600);
        v.setDimension("minecraft:the_nether");
        near(v.centerX,100); near(v.centerZ,-200);
        v.setDimension("minecraft:overworld");
        near(v.centerX,800); near(v.centerZ,-1600);
        v.layer=-1;
        v.stepLayer(1);
        check("cave".equals(v.mode) && v.layer==1,"stepLayer from surface enters cave layer 1");
        v.stepLayer(2);
        check(v.layer==3,"stepLayer increments layer");
        v.stepLayer(-1);
        check(v.layer==2,"stepLayer decrements layer");
        v.stepLayer(-10);
        check(v.layer==0,"stepLayer clamps at bedrock layer 0");
        v.selectedWaypoint=new moe.liar.yangworldmap.core.Waypoint();
        v.hoveredWaypointId="wp";
        v.cursorX=12.0;
        v.showHelp=true;
        v.reset();
        check(v.centerX==0 && v.centerZ==0 && v.zoom==2.0 && v.dimension==null && v.layer==-1 && "auto".equals(v.mode)
                && v.following && !v.isometric && !v.showHelp && v.selectedWaypoint==null
                && v.hoveredWaypointId==null && v.cursorX==null && v.canvasBounds==null,
                "reset clears transient map view state");
        v.dimension="minecraft:overworld";
        v.setChunkSelection("minecraft:overworld", 4, -2, 2, -3);
        check(v.hasChunkSelection("minecraft:overworld")
                && v.selectedChunkCount() == 6
                && v.containsSelectedChunk("minecraft:overworld", 3, -2)
                && !v.containsSelectedChunk("minecraft:overworld", 1, -2),
                "chunk selection normalizes corners and tracks containment");
        int[] blockBounds = v.selectedBlockBounds();
        check(blockBounds != null && blockBounds[0] == 32 && blockBounds[1] == -48 && blockBounds[2] == 79 && blockBounds[3] == -17,
                "selectedBlockBounds converts chunk bounds to inclusive block bounds");
        v.openContextMenu(new Object(), () -> {});
        v.menuChunkX = 2; v.menuChunkZ = -3; v.menuBlockX = 35; v.menuBlockZ = -40;
        v.closeContextMenu();
        check(v.menuChunkX == null && v.menuChunkZ == null && v.menuBlockX == null && v.menuBlockZ == null,
                "closing context menu clears menu chunk/block locks");
        v.measurement.add(new moe.liar.yangworldmap.core.Waypoint());
        v.setDimension("minecraft:the_nether");
        check(!v.hasChunkSelection("minecraft:overworld") && v.selectedChunkCount() == 0,
                "switching dimensions clears chunk selection");
        v.reset();
        check(v.measurement.isEmpty() && v.pendingExportBounds == null,
                "reset clears measurement and pending export state");
        int[] q1 = IsometricCache.quantizedHeightBounds(-5, 70);
        int[] q2 = IsometricCache.quantizedHeightBounds(-60, 120);
        int[] q3 = IsometricCache.quantizedHeightBounds(-65, 130);
        check(q1[0] == -64 && q1[1] == 127 && q2[0] == -64 && q2[1] == 127,
                "heights inside same 64-block bucket share cache bounds");
        check(q3[0] == -128 && q3[1] == 191,
                "crossing 64-block bucket expands quantized height bounds");
        check(IsometricCache.suspendedMaxTiles() == 24,
                "isometric suspend retains a bounded hotspot cache");
        var vr5 = new moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest("texture", "color", true, false, false);
        var vr7 = new moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest("texture", "color", true, false, false, true, 12);
        check(vr5.lightingLevel() == -1 && vr7.lightingLevel() == 12,
                "ViewRequest preserves legacy defaults and explicit lighting level");
        check(!MapWidgets.useLinearFilter(1.0, 512)
                && !MapWidgets.useLinearFilter(0.5, 1024)
                && MapWidgets.useLinearFilter(0.75, 512)
                && !MapWidgets.useLinearFilter(2.0, 512),
                "Flat texture filter follows effective pixel-to-texel scale across LODs");
        check(!IsometricCache.useLinearFilter(1.0, 0)
                && !IsometricCache.useLinearFilter(0.5, 1)
                && IsometricCache.useLinearFilter(0.75, 0)
                && IsometricCache.useLinearFilter(0.25, 1),
                "Isometric texture filter follows effective pixel-to-texel scale across LODs");
        check(WorldMapCanvasWidget.resolveY(null, null, new double[]{10, 20}, false) == null
                && Double.valueOf(72.0).equals(WorldMapCanvasWidget.resolveY(null, 72.0, new double[]{10, 20}, false))
                && Double.valueOf(64.0).equals(WorldMapCanvasWidget.resolveY(64, null, new double[]{10, 20}, false))
                && Double.valueOf(80.5).equals(WorldMapCanvasWidget.resolveY(64, null, new double[]{10, 20, 80.5}, true)),
                "resolveY handles null, fallback, flat recorded, and isometric picked heights without unboxing NPE");
        check("Region has unsaved changes".equals(moe.liar.yangworldmap.core.Failures.message(
                new java.util.concurrent.CompletionException(new java.util.concurrent.ExecutionException(new java.io.IOException("Region has unsaved changes"))))),
                "Failures.message unwraps nested future wrappers without prefixing exception class names");
        check("".equals(moe.liar.yangworldmap.core.Failures.message(new java.util.concurrent.CompletionException(null)))
                && "".equals(moe.liar.yangworldmap.core.Failures.message(null)),
                "Failures.message tolerates missing causes and messages");
        check(IsometricCache.shouldReadDisk(false, false, true, true)
                && !IsometricCache.shouldReadDisk(false, false, false, true)
                && IsometricCache.shouldReadDisk(false, false, false, false),
                "isometric night transitions skip canonical daytime disk previews when same-projection old tiles cover the view");
        check(!IsometricCache.countsAsReadyCoverage(true, true, false, -1L, false)
                && IsometricCache.countsAsReadyCoverage(true, true, false, 10L, false)
                && IsometricCache.countsAsReadyCoverage(true, true, false, -1L, true),
                "disk placeholders do not mark non-canonical night views complete");
        var vrDay = new moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest("texture", "color", true, false, false, true, 15);
        var vrDusk = new moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest("texture", "color", true, false, false, true, 12);
        var vrNight = new moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest("texture", "color", true, false, false, true, 4);
        try (var iso = new IsometricCache()) {
            var viewType = Class.forName("moe.liar.yangworldmap.client.render.IsometricCache$View");
            var keyType = Class.forName("moe.liar.yangworldmap.client.render.IsometricCache$Key");
            var tileType = Class.forName("moe.liar.yangworldmap.client.render.IsometricCache$Tile");
            var viewCtor = viewType.getDeclaredConstructor(moe.liar.yangworldmap.terrain.TerrainEngine.class, String.class, String.class,
                    int.class, double.class, int.class, moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest.class, int.class, int.class);
            var keyCtor = keyType.getDeclaredConstructor(viewType, int.class, int.class, long.class);
            var tileCtor = tileType.getDeclaredConstructor(net.minecraft.resources.Identifier.class, Object.class, boolean.class);
            viewCtor.setAccessible(true); keyCtor.setAccessible(true); tileCtor.setAccessible(true);
            Object view = viewCtor.newInstance(null, "inst", "minecraft:overworld", 0, 1.0, 0, vr5, -64, 319);
            var replaceTile = IsometricCache.class.getDeclaredMethod("replaceTile", keyType, tileType);
            replaceTile.setAccessible(true);
            for (int i = 0; i < 30; i++) {
                Object k = keyCtor.newInstance(view, i, 0, 1L);
                Object t = tileCtor.newInstance(net.minecraft.resources.Identifier.fromNamespaceAndPath("yangworldmap", "iso-test/" + i), new Object(), false);
                replaceTile.invoke(iso, k, t);
            }
            var oldField = IsometricCache.class.getDeclaredField("old");
            oldField.setAccessible(true);
            oldField.set(iso, view);
            iso.suspend();
            var tilesField = IsometricCache.class.getDeclaredField("tiles");
            tilesField.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Map<Object, Object> retained = (java.util.Map<Object, Object>) tilesField.get(iso);
            check(retained.size() == 24, "isometric suspend trims GPU tile cache down to 24 hotspots (" + retained.size() + ")");
            check(oldField.get(iso) == null, "isometric suspend clears pending rotation transition state");
            check(!retained.containsKey(keyCtor.newInstance(view, 0, 0, 1L))
                    && retained.containsKey(keyCtor.newInstance(view, 29, 0, 1L)),
                    "isometric suspend evicts oldest entries and keeps most recent tiles");

            Object dayView = viewCtor.newInstance(null, "inst", "minecraft:overworld", 0, 1.0, 0, vrDay, -64, 319);
            Object duskView = viewCtor.newInstance(null, "inst", "minecraft:overworld", 0, 1.0, 0, vrDusk, -64, 319);
            Object nightView = viewCtor.newInstance(null, "inst", "minecraft:overworld", 0, 1.0, 0, vrNight, -64, 319);
            replaceTile.invoke(iso, keyCtor.newInstance(dayView, 1, 1, 1L),
                    tileCtor.newInstance(net.minecraft.resources.Identifier.fromNamespaceAndPath("yangworldmap", "iso-day/1"), new Object(), false));
            replaceTile.invoke(iso, keyCtor.newInstance(duskView, 1, 1, 1L),
                    tileCtor.newInstance(net.minecraft.resources.Identifier.fromNamespaceAndPath("yangworldmap", "iso-dusk/1"), new Object(), false));
            replaceTile.invoke(iso, keyCtor.newInstance(nightView, 1, 1, 1L),
                    tileCtor.newInstance(net.minecraft.resources.Identifier.fromNamespaceAndPath("yangworldmap", "iso-night/1"), new Object(), false));
            var prune = IsometricCache.class.getDeclaredMethod("pruneSupersededViews", viewType, viewType);
            prune.setAccessible(true);
            prune.invoke(iso, nightView, dayView);
            check(retained.size() == 2
                    && retained.containsKey(keyCtor.newInstance(dayView, 1, 1, 1L))
                    && retained.containsKey(keyCtor.newInstance(nightView, 1, 1, 1L))
                    && !retained.containsKey(keyCtor.newInstance(duskView, 1, 1, 1L)),
                    "pruneSupersededViews drops intermediate superseded lighting views while preserving active and fallback");
        }
        System.out.println("Map view regression checks passed.");
    }
}
