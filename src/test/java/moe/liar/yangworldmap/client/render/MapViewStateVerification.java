package moe.liar.yangworldmap.client.render;

public final class MapViewStateVerification {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static void near(double actual, double expected) {
        check(Math.abs(actual-expected)<1e-9, actual+" != "+expected);
    }
    private static double[] terrainProjection(double x,double z,double y,int orientation,double scale) throws Exception {
        var method=IsometricRasterizer.class.getDeclaredMethod("project",double.class,double.class,double.class,int.class,double.class);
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
        check(!MapWidgets.useLinearFilter(0.5, 512, 2)
                && !MapWidgets.useMipmaps(0.75, 512, 1)
                && MapWidgets.useMipmaps(0.4, 512, 1),
                "Flat HiDPI zoom sharpness and mipmap cutoff behave properly");
        check(!IsometricCache.useLinearFilter(0.5, 0, 2)
                && !IsometricCache.useMipmaps(0.75, 0, 1)
                && IsometricCache.useMipmaps(0.4, 0, 1),
                "Isometric HiDPI zoom sharpness and mipmap cutoff behave properly");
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
        s.isometric = false;
        s.setZoom(0.015625);
        near(s.zoom, 0.015625);
        s.setZoom(0.001);
        near(s.zoom, 0.015625);
        s.isometric = true;
        check(s.minZoom() == 0.0625, "Isometric mode allows zooming out to LOD 4 (minZoom 0.0625)");
        s.setZoom(0.03125);
        near(s.zoom, 0.0625);
        s.isometric = false;
        s.center(50_000_000, -40_000_000);
        near(s.centerX, MapViewState.MAX_WORLD_COORD);
        near(s.centerZ, -MapViewState.MAX_WORLD_COORD);
        s.fitBounds(-1000, -500, 999, 499, new dev.fallacy.lib.ui.layout.PixelRect(0, 0, 1000, 500));
        near(s.centerX, 0.0);
        near(s.centerZ, 0.0);
        check(s.zoom > 0.3 && s.zoom <= 0.5, "fitBounds chooses fitting zoom level (got " + s.zoom + ")");
        verifyMultiSpanIsometricRasterization();
        verifyMultiSpanPickingAndGuards();
        verifyBackgroundTextureAndInertiaHelpers();
        verifyTrackSegmentCulling();
        System.out.println("Map view regression checks passed.");
    }

    private static void verifyTrackSegmentCulling() {
        java.util.List<double[]> segs = new java.util.ArrayList<>();
        MapTrackOverlay.TrackCursor cur = new MapTrackOverlay.TrackCursor();
        MapTrackOverlay.TrackLineSink sink = (x0, y0, x1, y1) -> segs.add(new double[]{x0, y0, x1, y1});

        // 1. Outside -> inside entry segment must be emitted.
        MapTrackOverlay.emitTrackSegment(cur, true, false, -200, 0, -50, 50, -50, 50, 2.0, 0, 0, 1.0, 100, 100, sink);
        MapTrackOverlay.emitTrackSegment(cur, true, true, 0, 0, -50, 50, -50, 50, 2.0, 0, 0, 1.0, 100, 100, sink);
        check(segs.size() == 1 && segs.getFirst()[0] == -100 && segs.getFirst()[2] == 100,
                "outside->inside track entry segment is emitted: " + segs.size());

        // 2. Outside -> outside viewport-crossing segment must be emitted.
        segs.clear();
        cur.reset();
        MapTrackOverlay.emitTrackSegment(cur, true, false, -200, 0, -50, 50, -50, 50, 2.0, 0, 0, 1.0, 100, 100, sink);
        MapTrackOverlay.emitTrackSegment(cur, true, true, 200, 0, -50, 50, -50, 50, 2.0, 0, 0, 1.0, 100, 100, sink);
        check(segs.size() == 1 && segs.getFirst()[0] == -100 && segs.getFirst()[2] == 300,
                "outside->outside viewport-crossing track segment is emitted: " + segs.size());

        // 3. Inside < 2px decimation skips micro-steps but still emits final endpoint.
        segs.clear();
        cur.reset();
        MapTrackOverlay.emitTrackSegment(cur, true, false, 0, 0, -50, 50, -50, 50, 2.0, 0, 0, 1.0, 100, 100, sink);
        MapTrackOverlay.emitTrackSegment(cur, true, false, 0.5, 0, -50, 50, -50, 50, 2.0, 0, 0, 1.0, 100, 100, sink);
        check(segs.isEmpty(), "micro track step below 2px is decimated");
        MapTrackOverlay.emitTrackSegment(cur, true, true, 1.0, 0, -50, 50, -50, 50, 2.0, 0, 0, 1.0, 100, 100, sink);
        check(segs.size() == 1 && segs.getFirst()[0] == 100 && segs.getFirst()[2] == 101,
                "final endpoint is preserved even below minSegPx");
    }

    private static void verifyBackgroundTextureAndInertiaHelpers() {
        for (double z : new double[]{0.015625, 0.03125, 0.0625, 0.125, 0.25, 0.5, 1.0, 2.0, 4.0, 8.0, 32.0}) {
            double p = UnexploredMapBackground.effectivePaperPeriod(z);
            check(p >= 96.0 && p <= 768.0, "effectivePaperPeriod(" + z + ") stays within [96, 768], got " + p);
        }
        long mipBytes = moe.liar.yangworldmap.client.platform.DynamicMapTexture.estimatedGpuBytes(512, 512, true);
        long baseBytes = moe.liar.yangworldmap.client.platform.DynamicMapTexture.estimatedGpuBytes(512, 512, false);
        check(baseBytes == 512L * 512L * 4L && mipBytes > baseBytes,
                "estimatedGpuBytes includes mipmap chain memory (" + mipBytes + " vs " + baseBytes + ")");

        java.nio.IntBuffer buf = java.nio.ByteBuffer.allocateDirect(4 * 4 * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        // Opaque green pixel at (1, 1); all others transparent zero.
        buf.put(1 * 4 + 1, 0xff22aa44);
        moe.liar.yangworldmap.client.platform.DynamicMapTexture.dilateTransparentEdgesAbgr(buf, 4, 4, 0, 0, 3, 3);
        int right = buf.get(1 * 4 + 2);
        int corner = buf.get(3 * 4 + 3);
        check((right >>> 24) == 0 && (right & 0xffffff) == 0x22aa44,
                "dilateTransparentEdgesAbgr copies neighbor RGB while keeping alpha 0: " + Integer.toHexString(right));
        check(corner == 0, "dilateTransparentEdgesAbgr leaves isolated transparent pixels zero");

        MapViewState mv = new MapViewState();
        mv.setZoom(1.0);
        mv.center(0, 0);
        mv.applyInertia(200, 0);
        double before = mv.centerX;
        mv.advanceMotion(0, 0);
        check(mv.centerX > before, "applyInertia + advanceMotion glides map center smoothly");
        mv.center(50, 50);
        mv.advanceMotion(0, 0);
        near(mv.centerX, 50);
        near(mv.centerZ, 50);
    }

    private static void verifyMultiSpanPickingAndGuards() {
        // 1. exposedSideIntervals must not underflow when drawBot == Integer.MIN_VALUE against a grounded neighbor.
        java.util.List<int[]> emitted = new java.util.ArrayList<>();
        moe.liar.yangworldmap.terrain.MapColumn groundedNeighbor = makeCol(0, 0, 64, 0xff448844, java.util.List.of());
        moe.liar.yangworldmap.terrain.MapColumn.exposedSideIntervals(Integer.MIN_VALUE, 70, groundedNeighbor,
                (bot, top) -> emitted.add(new int[]{bot, top}));
        check(emitted.size() == 1 && emitted.getFirst()[0] == 65 && emitted.getFirst()[1] == 70,
                "exposedSideIntervals handles drawBot=Integer.MIN_VALUE without underflow: " + emitted.size());

        // 2. Picking through the air gap beneath a floating tree canopy must miss the canopy (no phantom pillar).
        MapViewState s = new MapViewState();
        s.isometric = true;
        s.orientation = 0;
        s.zoom = 1.0;
        s.heightScale = 1.0;
        s.centerX = 100;
        s.centerZ = 100;
        dev.fallacy.lib.ui.layout.PixelRect b = new dev.fallacy.lib.ui.layout.PixelRect(0, 0, 512, 512);

        var canopy = makeCol(100, 100, 72, 0xff22aa22, java.util.List.of(
                makeSpan(72, 70, "minecraft:oak_leaves", 0xff22aa22, false),
                makeSpan(64, 64, "minecraft:grass_block", 0xff309030, true)));
        var grassNeighbor = makeCol(101, 100, 64, 0xff309030, java.util.List.of());
        var trunk = makeCol(100, 99, 72, 0xff22aa22, java.util.List.of(
                makeSpan(72, 70, "minecraft:oak_leaves", 0xff22aa22, false),
                makeSpan(69, 65, "minecraft:oak_log", 0xff885020, true)));
        java.util.function.BiFunction<Integer, Integer, moe.liar.yangworldmap.terrain.MapColumn> lookup = (x, z) -> {
            if (x == 100 && z == 100) return canopy;
            if (x == 100 && z == 99) return trunk;
            return grassNeighbor;
        };

        // Top of canopy at Y=72 hits 72.
        double[] canopyTop = MapWidgets.project(b, s, 100, 100, 72);
        double hitTop = MapOverlayRenderer.pickColumnSpan(b, s, canopyTop[0], canopyTop[1], 100, 100, canopy, lookup);
        check(hitTop == 72.0, "Canopy top hit returns Y=72, got=" + hitTop);

        // Right side of canopy at Y=71 hits 71.
        double[] canopySide = MapWidgets.project(b, s, 100, 100, 71);
        double hitLeafSide = MapOverlayRenderer.pickColumnSpan(b, s, canopySide[0] + 1.0, canopySide[1] + 1.0, 100, 100, canopy, lookup);
        check(hitLeafSide == 71.0, "Canopy side hit returns Y=71, got=" + hitLeafSide);

        // Air gap directly under canopy at Y=67 must MISS the canopy column (no phantom pillar).
        double[] airGap = MapWidgets.project(b, s, 100, 100, 67);
        double hitGap = MapOverlayRenderer.pickColumnSpan(b, s, airGap[0] + 1.0, airGap[1] + 1.0, 100, 100, canopy, lookup);
        check(hitGap == Double.NEGATIVE_INFINITY, "Picking through air gap under canopy misses phantom pillar, got=" + hitGap);

        // Trunk side behind the canopy gap at Y=67 hits 67.
        double[] trunkSide = MapWidgets.project(b, s, 100, 99, 67);
        double hitTrunk = MapOverlayRenderer.pickColumnSpan(b, s, trunkSide[0] + 1.0, trunkSide[1] + 1.0, 100, 99, trunk, lookup);
        check(hitTrunk == 67.0, "Picking trunk side behind canopy hits Y=67, got=" + hitTrunk);

        // Grass top under the canopy at Y=64 hits 64.
        double[] grassTop = MapWidgets.project(b, s, 100, 100, 64);
        double hitGrass = MapOverlayRenderer.pickColumnSpan(b, s, grassTop[0], grassTop[1], 100, 100, canopy, lookup);
        check(hitGrass == 64.0, "Picking grass under canopy hits Y=64, got=" + hitGrass);
    }

    private static int pixelAt(int[] pixels, double sx, double sy) {
        int x = (int) Math.floor(sx);
        int y = (int) Math.floor(sy);
        if (x < 0 || x >= 512 || y < 0 || y >= 512) return 0;
        return pixels[y * 512 + x];
    }

    private static boolean isGreenish(int argb) {
        if ((argb >>> 24) == 0) return false;
        int r = (argb >> 16) & 255, g = (argb >> 8) & 255, b = argb & 255;
        return g > r + 20 && g > b + 20;
    }

    private static boolean isBrownish(int argb) {
        if ((argb >>> 24) == 0) return false;
        int r = (argb >> 16) & 255, g = (argb >> 8) & 255, b = argb & 255;
        return r > b + 20 && r > g + 5 && b < 80;
    }

    private static moe.liar.yangworldmap.terrain.MapColumn makeCol(int x, int z, int topY, int color,
                                                                   java.util.List<moe.liar.yangworldmap.terrain.MapColumn.Span> spans) {
        return new moe.liar.yangworldmap.terrain.MapColumn(x, z, topY, "test:block", "minecraft:plains",
                0, 15, 1L, color, "test:block", color & 0xffffff, 0, color & 0xffffff, "test:block", 0xffffff, 0, spans);
    }

    private static moe.liar.yangworldmap.terrain.MapColumn.Span makeSpan(int topY, int botY, String block, int color, boolean grounded) {
        return new moe.liar.yangworldmap.terrain.MapColumn.Span(topY, botY, block, block,
                color & 0xffffff, color & 0xffffff, 0xffffff, 0, 0, grounded, color);
    }

    private static void verifyMultiSpanIsometricRasterization() {
        final int LEAF = 0xff22aa22;
        final int LOG = 0xff885020;
        final int GRASS = 0xff309030;
        final int DIRT = 0xff9a6230;
        final int STONE = 0xff808080;
        final int PLANKS = 0xffb88642;
        final int WATER = 0xff2060dd;
        final int HILL = 0xffd0c040;

        // 1. Tree canopy + thin trunk + surrounding grass across all 4 orientations.
        for (int o = 0; o < 4; o++) {
            double[] cw = moe.liar.yangworldmap.core.MapProjection.unrotate(192, 64, o);
            int cx = (int) Math.round(cw[0]), cz = (int) Math.round(cw[1]);
            java.util.List<moe.liar.yangworldmap.terrain.MapColumn> cols = new java.util.ArrayList<>();
            java.util.Map<Long, moe.liar.yangworldmap.terrain.MapColumn> lookup = new java.util.HashMap<>();
            for (int z = cz - 10; z <= cz + 10; z++) {
                for (int x = cx - 10; x <= cx + 10; x++) {
                    moe.liar.yangworldmap.terrain.MapColumn c;
                    if (x == cx && z == cz) {
                        c = makeCol(x, z, 73, LEAF, java.util.List.of(
                                makeSpan(73, 70, "minecraft:oak_leaves", LEAF, false),
                                makeSpan(69, 65, "minecraft:oak_log", LOG, true)));
                    } else if (x >= cx - 2 && x <= cx + 2 && z >= cz - 2 && z <= cz + 2) {
                        c = makeCol(x, z, 72, LEAF, java.util.List.of(
                                makeSpan(72, 70, "minecraft:oak_leaves", LEAF, false),
                                makeSpan(64, 64, "minecraft:grass_block", GRASS, true)));
                    } else {
                        c = makeCol(x, z, 64, GRASS, java.util.List.of());
                    }
                    cols.add(c);
                    lookup.put(((long) x << 32) | (z & 0xffffffffL), c);
                }
            }
            int[] pixels = new int[512 * 512];
            IsometricRasterizer.rasterizeColumns(pixels, cols, lookup, 0, 0, o, 1.0, Long.MAX_VALUE, () -> false);

            // Canopy top at (cx, cz, 73) must be green.
            double[] topProj = moe.liar.yangworldmap.core.MapProjection.projectIso(0, 0, 0, 0, 1.0, 1.0, o, cx, cz, 73);
            int topPx = pixelAt(pixels, topProj[0], topProj[1]);
            check(topPx == LEAF, "Tree canopy top is green in orientation " + o + " got=" + Integer.toHexString(topPx));
        }

        // 1b. Exposed trunk test: canopy edge directly in front of trunk with air gap underneath.
        for (int o = 0; o < 4; o++) {
            double[] cw = moe.liar.yangworldmap.core.MapProjection.unrotate(192, 64, o);
            int cx = (int) Math.round(cw[0]), cz = (int) Math.round(cw[1]);
            java.util.List<moe.liar.yangworldmap.terrain.MapColumn> cols = new java.util.ArrayList<>();
            java.util.Map<Long, moe.liar.yangworldmap.terrain.MapColumn> lookup = new java.util.HashMap<>();
            double[] n1 = moe.liar.yangworldmap.core.MapProjection.rotate(1, 0, -o);
            int fx = cx + (int) n1[0], fz = cz + (int) n1[1];
            int bx = cx - (int) n1[0], bz = cz - (int) n1[1];
            for (int z = cz - 4; z <= cz + 4; z++) {
                for (int x = cx - 4; x <= cx + 4; x++) {
                    moe.liar.yangworldmap.terrain.MapColumn c;
                    if (x == cx && z == cz) {
                        c = makeCol(x, z, 72, LEAF, java.util.List.of(
                                makeSpan(72, 70, "minecraft:oak_leaves", LEAF, false),
                                makeSpan(69, 65, "minecraft:oak_log", LOG, true)));
                    } else if (x == fx && z == fz) {
                        c = makeCol(x, z, 72, LEAF, java.util.List.of(
                                makeSpan(72, 70, "minecraft:oak_leaves", LEAF, false),
                                makeSpan(64, 64, "minecraft:grass_block", GRASS, true)));
                    } else if (x == bx && z == bz) {
                        c = makeCol(x, z, 68, HILL, java.util.List.of());
                    } else {
                        c = makeCol(x, z, 64, GRASS, java.util.List.of());
                    }
                    cols.add(c);
                    lookup.put(((long) x << 32) | (z & 0xffffffffL), c);
                }
            }
            int[] pixels = new int[512 * 512];
            IsometricRasterizer.rasterizeColumns(pixels, cols, lookup, 0, 0, o, 1.0, Long.MAX_VALUE, () -> false);

            // Trunk side at (cx, cz, 67) facing +n2 (left side, visible through the air gap under the canopy!) must be brown wood.
            double[] trunkProj = moe.liar.yangworldmap.core.MapProjection.projectIso(0, 0, 0, 0, 1.0, 1.0, o, cx, cz, 67);
            int trunkPx = pixelAt(pixels, trunkProj[0] - 1.0, trunkProj[1] + 1.0);
            check(isBrownish(trunkPx), "Trunk under canopy renders brown wood in orientation " + o + " got=" + Integer.toHexString(trunkPx));

            // Space directly under canopy edge column (fx, fz) at Y=67 must NOT be green leaf (it must show the ground/trunk behind it!).
            double[] gapProj = moe.liar.yangworldmap.core.MapProjection.projectIso(0, 0, 0, 0, 1.0, 1.0, o, fx, fz, 67);
            int gapPx = pixelAt(pixels, gapProj[0] + 1.0, gapProj[1] + 1.0);
            check(!isGreenish(gapPx) || gapPx == GRASS, "Canopy edge does not extrude into a green pillar in orientation " + o + " got=" + Integer.toHexString(gapPx));
        }

        // 2. Hill behind floating tree canopy: hillside cliff from Y=68 down to Y=65 must be drawn with no transparent hole.
        {
            int o = 0;
            int cx = 192, cz = 64;
            java.util.List<moe.liar.yangworldmap.terrain.MapColumn> cols = new java.util.ArrayList<>();
            java.util.Map<Long, moe.liar.yangworldmap.terrain.MapColumn> lookup = new java.util.HashMap<>();
            // Hill at (cx, cz) with height 68, canopy directly in front at (cx+1, cz) [leaves 72..70 + grass 64].
            moe.liar.yangworldmap.terrain.MapColumn hill = makeCol(cx, cz, 68, HILL, java.util.List.of());
            moe.liar.yangworldmap.terrain.MapColumn canopy = makeCol(cx + 1, cz, 72, LEAF, java.util.List.of(
                    makeSpan(72, 70, "minecraft:oak_leaves", LEAF, false),
                    makeSpan(64, 64, "minecraft:grass_block", GRASS, true)));
            moe.liar.yangworldmap.terrain.MapColumn grassSide = makeCol(cx, cz + 1, 64, GRASS, java.util.List.of());
            for (var c : java.util.List.of(hill, canopy, grassSide)) {
                cols.add(c);
                lookup.put(((long) c.x() << 32) | (c.z() & 0xffffffffL), c);
            }
            int[] pixels = new int[512 * 512];
            IsometricRasterizer.rasterizeColumns(pixels, cols, lookup, 0, 0, o, 1.0, Long.MAX_VALUE, () -> false);

            // Right face of hill at Y=66 faces canopy (cx+1, cz). Because canopy groundTopY is 64, hill side must be opaque yellow-ish (shaded HILL), not transparent!
            double[] hillFaceProj = moe.liar.yangworldmap.core.MapProjection.projectIso(0, 0, 0, 0, 1.0, 1.0, o, cx, cz, 66);
            int hillFacePx = pixelAt(pixels, hillFaceProj[0] + 1.0, hillFaceProj[1] + 1.0);
            check((hillFacePx >>> 24) == 255 && ((hillFacePx >> 16) & 255) > ((hillFacePx) & 255) + 40,
                    "Hillside behind floating canopy draws solid cliff face with no hole, got=" + Integer.toHexString(hillFacePx));
        }

        // 3. Floating bridge over water: water pixels underneath must be visible (not overwritten by bridge wall).
        {
            int o = 0;
            int cx = 192, cz = 64;
            java.util.List<moe.liar.yangworldmap.terrain.MapColumn> cols = new java.util.ArrayList<>();
            java.util.Map<Long, moe.liar.yangworldmap.terrain.MapColumn> lookup = new java.util.HashMap<>();
            var bridge = makeCol(cx, cz, 75, PLANKS, java.util.List.of(
                    makeSpan(75, 75, "minecraft:oak_planks", PLANKS, false),
                    new moe.liar.yangworldmap.terrain.MapColumn.Span(62, 62, "minecraft:water", "minecraft:water",
                            WATER & 0xffffff, WATER & 0xffffff, 0xffffff, 4, WATER & 0xffffff, true, WATER)));
            cols.add(bridge);
            lookup.put(((long) cx << 32) | (cz & 0xffffffffL), bridge);
            int[] pixels = new int[512 * 512];
            IsometricRasterizer.rasterizeColumns(pixels, cols, lookup, 0, 0, o, 1.0, Long.MAX_VALUE, () -> false);

            double[] waterProj = moe.liar.yangworldmap.core.MapProjection.projectIso(0, 0, 0, 0, 1.0, 1.0, o, cx, cz, 62);
            int waterPx = pixelAt(pixels, waterProj[0], waterProj[1]);
            check((waterPx & 255) > ((waterPx >> 16) & 255) + 40, "Water beneath floating bridge stays visible, got=" + Integer.toHexString(waterPx));

            double[] airGapProj = moe.liar.yangworldmap.core.MapProjection.projectIso(0, 0, 0, 0, 1.0, 1.0, o, cx, cz, 68);
            int gapPx = pixelAt(pixels, airGapProj[0], airGapProj[1]);
            check((gapPx >>> 24) == 0, "Air gap beneath floating bridge stays transparent (no wall), got=" + Integer.toHexString(gapPx));
        }

        // 4. Multi-material cliff: grass [72], dirt [71..69], stone [68..65] next to grass [64].
        {
            int o = 0;
            int cx = 192, cz = 64;
            java.util.List<moe.liar.yangworldmap.terrain.MapColumn> cols = new java.util.ArrayList<>();
            java.util.Map<Long, moe.liar.yangworldmap.terrain.MapColumn> lookup = new java.util.HashMap<>();
            var cliff = makeCol(cx, cz, 72, GRASS, java.util.List.of(
                    makeSpan(72, 72, "minecraft:grass_block", GRASS, false),
                    makeSpan(71, 69, "minecraft:dirt", DIRT, false),
                    makeSpan(68, 65, "minecraft:stone", STONE, true)));
            var flatR = makeCol(cx + 1, cz, 64, GRASS, java.util.List.of());
            var flatL = makeCol(cx, cz + 1, 64, GRASS, java.util.List.of());
            for (var c : java.util.List.of(cliff, flatR, flatL)) {
                cols.add(c);
                lookup.put(((long) c.x() << 32) | (c.z() & 0xffffffffL), c);
            }
            int[] pixels = new int[512 * 512];
            IsometricRasterizer.rasterizeColumns(pixels, cols, lookup, 0, 0, o, 1.0, Long.MAX_VALUE, () -> false);

            double[] grassTop = moe.liar.yangworldmap.core.MapProjection.projectIso(0, 0, 0, 0, 1.0, 1.0, o, cx, cz, 72);
            double[] dirtSide = moe.liar.yangworldmap.core.MapProjection.projectIso(0, 0, 0, 0, 1.0, 1.0, o, cx, cz, 70);
            double[] stoneSide = moe.liar.yangworldmap.core.MapProjection.projectIso(0, 0, 0, 0, 1.0, 1.0, o, cx, cz, 66);
            int gPx = pixelAt(pixels, grassTop[0], grassTop[1]);
            int dPx = pixelAt(pixels, dirtSide[0] + 1.0, dirtSide[1] + 1.0);
            int sPx = pixelAt(pixels, stoneSide[0] + 1.0, stoneSide[1] + 1.0);
            check(gPx == GRASS, "Multi-material cliff top is grass, got=" + Integer.toHexString(gPx));
            check(isBrownish(dPx), "Multi-material cliff middle face is dirt, got=" + Integer.toHexString(dPx));
            int sr = (sPx >> 16) & 255, sg = (sPx >> 8) & 255, sb = sPx & 255;
            check((sPx >>> 24) == 255 && Math.abs(sr - sg) <= 2 && Math.abs(sg - sb) <= 2,
                    "Multi-material cliff lower face is grey stone, got=" + Integer.toHexString(sPx));
        }

        // 5. LightMap output and relightable classification for isometric day/night reuse.
        {
            check(IsometricCache.isRelightable(new moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest("texture", "color", true, false, false, true, 15))
                    && IsometricCache.isRelightable(new moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest("texture", "color", true, false, false, true, 4))
                    && !IsometricCache.isRelightable(new moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest("texture", "color", true, false, false, true, -1))
                    && !IsometricCache.isRelightable(new moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest("texture", "height", false, false, false, true, 15)),
                    "isRelightable matches color views with active lighting level");
            int cx = 128, cz = 64;
            int packedLight = moe.liar.yangworldmap.terrain.MapColumn.packLight(7, 15);
            byte expectedByte = moe.liar.yangworldmap.terrain.MapColumn.packLightByte(packedLight, true);
            var lit = new moe.liar.yangworldmap.terrain.MapColumn(cx, cz, 64, "minecraft:grass_block", "minecraft:plains",
                    0, packedLight, 1L, GRASS, "minecraft:grass_block", GRASS & 0xffffff, WATER & 0xffffff, GRASS & 0xffffff, "", 0xffffff, 0);
            int[] pixels = new int[512 * 512];
            byte[] lightMap = new byte[512 * 512];
            java.util.List<moe.liar.yangworldmap.terrain.MapColumn> cols = new java.util.ArrayList<>(java.util.List.of(lit));
            java.util.Map<Long, moe.liar.yangworldmap.terrain.MapColumn> lookup = new java.util.HashMap<>();
            lookup.put(((long) cx << 32) | (cz & 0xffffffffL), lit);
            IsometricRasterizer.rasterizeColumns(pixels, lightMap, cols, lookup, 0, 0, 0, 1.0, Long.MAX_VALUE, () -> false);
            double[] top = moe.liar.yangworldmap.core.MapProjection.projectIso(0, 0, 0, 0, 1.0, 1.0, 0, cx, cz, 64);
            int tx = Math.max(0, Math.min(511, (int) Math.floor(top[0])));
            int ty = Math.max(0, Math.min(511, (int) Math.floor(top[1])));
            check(lightMap[ty * 512 + tx] == expectedByte,
                    "Isometric rasterizer populates lightMap for relighting");
            int[] day = moe.liar.yangworldmap.terrain.BlockColors.relightPixels(pixels, lightMap, true, 15);
            int[] night = moe.liar.yangworldmap.terrain.BlockColors.relightPixels(pixels, lightMap, true, 4);
            check(day[ty * 512 + tx] != night[ty * 512 + tx] && ((day[ty * 512 + tx] >> 8) & 255) >= ((night[ty * 512 + tx] >> 8) & 255),
                    "Isometric relightPixels darkens sky-lit pixel from day to night without re-rasterizing");

            check(moe.liar.yangworldmap.core.MapProjection.depthBandIntersects(0, 0, 15, 15, 0, 0, 10)
                    && !moe.liar.yangworldmap.core.MapProjection.depthBandIntersects(0, 0, 15, 15, 0, 40, 50)
                    && moe.liar.yangworldmap.core.MapProjection.isometricDepthDouble(3.5, 1.5, 1) == 2.0,
                    "MapProjection depth-band and double-depth helpers match orientation math");

            int[] childPx = new int[4 * 4];
            byte[] childLt = new byte[4 * 4];
            childPx[0] = 0xff4080c0;
            childPx[1] = 0xff8080c0;
            childLt[0] = (byte) ((10 << 4) | 2);
            childLt[1] = (byte) ((14 << 4) | 7);
            int[] parentPx = new int[4 * 4];
            byte[] parentLt = new byte[4 * 4];
            boolean wrote = moe.liar.yangworldmap.terrain.BlockColors.downsampleQuadrant(childPx, childLt, parentPx, parentLt, 4, 2, 1, false);
            check(wrote && (parentPx[1 * 4 + 2] >>> 24) == 128 && (parentLt[1 * 4 + 2] & 0xff) == ((12 << 4) | 7),
                    "BlockColors.downsampleQuadrant averages alpha-weighted pixels and sky/max block light");

            var deathWp = new moe.liar.yangworldmap.core.Waypoint(); deathWp.type = "death"; deathWp.name = "Death";
            var tempWp = new moe.liar.yangworldmap.core.Waypoint(); tempWp.type = "temporary"; tempWp.name = "Temp";
            var portalWp = new moe.liar.yangworldmap.core.Waypoint(); portalWp.type = "portal"; portalWp.name = "Nether";
            var baseWp = new moe.liar.yangworldmap.core.Waypoint(); baseWp.name = "home";
            var customWp = new moe.liar.yangworldmap.core.Waypoint(); customWp.name = "Base"; customWp.icon = "★";
            check("✕".equals(MapMarkerPrimitives.waypointBadgeSymbol(deathWp))
                    && "◎".equals(MapMarkerPrimitives.waypointBadgeSymbol(tempWp))
                    && "◈".equals(MapMarkerPrimitives.waypointBadgeSymbol(portalWp))
                    && "H".equals(MapMarkerPrimitives.waypointBadgeSymbol(baseWp))
                    && "★".equals(MapMarkerPrimitives.waypointBadgeSymbol(customWp)),
                    "waypointBadgeSymbol returns typed glyph, uppercased initial or custom icon");

            try {
                var settingsDir = java.nio.file.Files.createTempDirectory("ywm-ux-settings");
                try {
                    var settings = new moe.liar.yangworldmap.config.MapSettings(settingsDir);
                    settings.setGlobal("minimap.enlargeMode", "center");
                    check("center".equals(settings.text("minimap.enlargeMode", null, "minecraft:overworld"))
                            && !settings.bool("minimap.chunkGrid", null, "minecraft:overworld")
                            && !settings.bool("minimap.slimeChunks", null, "minecraft:overworld")
                            && settings.bool("waypoint.crossDimension", null, "minecraft:overworld"),
                            "New minimap and cross-dimension waypoint settings are registered and accept center enlarge mode");
                } finally {
                    moe.liar.yangworldmap.core.AtomicFiles.deleteTree(settingsDir);
                }
            } catch (java.io.IOException ex) {
                throw new RuntimeException(ex);
            }

            check("minecraft:the_nether".equals(moe.liar.yangworldmap.core.MapProjection.counterpartDimension("minecraft:overworld"))
                    && "minecraft:overworld".equals(moe.liar.yangworldmap.core.MapProjection.counterpartDimension("minecraft:the_nether"))
                    && moe.liar.yangworldmap.core.MapProjection.counterpartDimension("minecraft:the_end") == null,
                    "MapProjection.counterpartDimension maps Overworld and Nether only");

            GuiQuadBatch circleBatch = new GuiQuadBatch();
            circleBatch.lineInCircle(50, 50, 20, 0, 50, 100, 50, 0xffffffff);
            check(circleBatch.quadCount() == 1
                    && circleBatch.minX() >= 29.5f && circleBatch.maxX() <= 70.5f,
                    "GuiQuadBatch.lineInCircle clips line endpoints to circle bounds");
            circleBatch.lineInCircle(50, 50, 20, 0, 0, 10, 0, 0xffffffff);
            check(circleBatch.quadCount() == 1,
                    "GuiQuadBatch.lineInCircle rejects lines completely outside circle");

            GuiQuadBatch quadCircle = new GuiQuadBatch();
            quadCircle.quadInCircle(50, 50, 20, 40, 40, 40, 80, 80, 80, 80, 40, 0x8039d353);
            check(quadCircle.quadCount() > 0
                    && quadCircle.minX() >= 29.5f && quadCircle.maxX() <= 70.5f
                    && quadCircle.minY() >= 29.5f && quadCircle.maxY() <= 70.5f,
                    "GuiQuadBatch.quadInCircle clips overflowing quad corners inside circle");

            try {
                var persistentMethod = Class.forName("moe.liar.yangworldmap.client.JourneyPersistence").getDeclaredMethod("persistentWaypoints", java.util.List.class);
                persistentMethod.setAccessible(true);
                @SuppressWarnings("unchecked")
                var filtered = (java.util.List<moe.liar.yangworldmap.core.Waypoint>) persistentMethod.invoke(null,
                        java.util.List.of(baseWp, tempWp));
                check(filtered.size() == 1 && filtered.getFirst().name.equals("home"),
                        "persistentWaypoints excludes temporary session waypoints from disk persistence");
            } catch (ReflectiveOperationException ex) {
                throw new RuntimeException(ex);
            }

            for (double yaw : new double[]{0, 45, 90, 135, 180, 225, 270, 315}) {
                double[] g = MapMarkerPrimitives.playerFacingGeometry(100, 100, yaw);
                double outerCheb = Math.max(Math.abs(g[0] - 100), Math.abs(g[1] - 100));
                double innerCheb = Math.max(Math.abs(g[6] - 100), Math.abs(g[7] - 100));
                double outerDist = Math.hypot(g[0] - 100, g[1] - 100);
                double innerDist = Math.hypot(g[6] - 100, g[7] - 100);
                check(outerCheb > 6.0 && innerCheb > 6.0 && outerDist > innerDist,
                        "playerFacingGeometry(" + yaw + ") protrudes beyond 12x12 border with outer > inner");
            }
            double[] south = MapMarkerPrimitives.playerFacingGeometry(100, 100, 0);
            check(south[1] > 106.0 && Math.abs(south[0] - 100.0) < 1e-6, "yaw=0 points South");
            double[] north = MapMarkerPrimitives.playerFacingGeometry(100, 100, 180);
            check(north[1] < 94.0 && Math.abs(north[0] - 100.0) < 1e-6, "yaw=180 points North");
            double[] west = MapMarkerPrimitives.playerFacingGeometry(100, 100, 90);
            check(west[0] < 94.0 && Math.abs(west[1] - 100.0) < 1e-6, "yaw=90 points West");
            double[] east = MapMarkerPrimitives.playerFacingGeometry(100, 100, 270);
            check(east[0] > 106.0 && Math.abs(east[1] - 100.0) < 1e-6, "yaw=270 points East");

            verifyEntityIconResolver();
        }
    }

    private static void verifyEntityIconResolver() {
        // 1. Humanoid model: head (8x8x8 at 0,0), hat (8x8x8 at 32,0), body (8x12x4 at 16,16) on 64x64.
        var humanoidMesh = new net.minecraft.client.model.geom.builders.MeshDefinition();
        var humanoidRoot = humanoidMesh.getRoot();
        humanoidRoot.addOrReplaceChild("head",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(0, 0).addBox(-4f, -8f, -4f, 8f, 8f, 8f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        humanoidRoot.addOrReplaceChild("hat",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(32, 0).addBox(-4f, -8f, -4f, 8f, 8f, 8f,
                        new net.minecraft.client.model.geom.builders.CubeDeformation(0.5f)),
                net.minecraft.client.model.geom.PartPose.ZERO);
        humanoidRoot.addOrReplaceChild("body",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(16, 16).addBox(-4f, 0f, -2f, 8f, 12f, 4f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        var humanoidUvs = EntityIconResolver.extractHeadUvs(
                net.minecraft.client.model.geom.builders.LayerDefinition.create(humanoidMesh, 64, 64).bakeRoot());
        check(humanoidUvs.face() != null && humanoidUvs.overlay() != null,
                "humanoid extractHeadUvs finds both face and hat overlay");
        near(humanoidUvs.face().u0(), 8f / 64f);
        near(humanoidUvs.face().v0(), 8f / 64f);
        near(humanoidUvs.face().u1(), 16f / 64f);
        near(humanoidUvs.face().v1(), 16f / 64f);
        near(humanoidUvs.overlay().u0(), 40f / 64f);
        near(humanoidUvs.overlay().v0(), 8f / 64f);
        near(humanoidUvs.overlay().u1(), 48f / 64f);
        near(humanoidUvs.overlay().v1(), 16f / 64f);

        // 2. Villager model: head (8x10x8 at 0,0) with nose (2x4x2) and hat_rim (16x16x1) ignored.
        var villagerMesh = new net.minecraft.client.model.geom.builders.MeshDefinition();
        var villagerHead = villagerMesh.getRoot().addOrReplaceChild("head",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(0, 0).addBox(-4f, -10f, -4f, 8f, 10f, 8f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        villagerHead.addOrReplaceChild("nose",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(24, 0).addBox(-1f, -3f, -6f, 2f, 4f, 2f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        var villagerHat = villagerHead.addOrReplaceChild("hat",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(32, 0).addBox(-4f, -10f, -4f, 8f, 10f, 8f,
                        new net.minecraft.client.model.geom.builders.CubeDeformation(0.5f)),
                net.minecraft.client.model.geom.PartPose.ZERO);
        villagerHat.addOrReplaceChild("hat_rim",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(30, 47).addBox(-8f, -8f, -6f, 16f, 16f, 1f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        var villagerUvs = EntityIconResolver.extractHeadUvs(
                net.minecraft.client.model.geom.builders.LayerDefinition.create(villagerMesh, 64, 64).bakeRoot());
        check(villagerUvs.face() != null && villagerUvs.overlay() != null,
                "villager extractHeadUvs finds head and hat while ignoring nose and hat_rim");
        near(villagerUvs.face().u0(), 8f / 64f);
        near(villagerUvs.face().v0(), 8f / 64f);
        near(villagerUvs.face().u1(), 16f / 64f);
        near(villagerUvs.face().v1(), 18f / 64f);
        near(villagerUvs.overlay().u0(), 40f / 64f);
        near(villagerUvs.overlay().v0(), 8f / 64f);
        near(villagerUvs.overlay().u1(), 48f / 64f);
        near(villagerUvs.overlay().v1(), 18f / 64f);

        // 3. Slime-like headless model: falls back to cube front face with no overlay.
        var slimeMesh = new net.minecraft.client.model.geom.builders.MeshDefinition();
        slimeMesh.getRoot().addOrReplaceChild("cube",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(0, 16).addBox(-3f, 17f, -3f, 6f, 6f, 6f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        var slimeUvs = EntityIconResolver.extractHeadUvs(
                net.minecraft.client.model.geom.builders.LayerDefinition.create(slimeMesh, 64, 32).bakeRoot());
        check(slimeUvs.face() != null && slimeUvs.overlay() == null,
                "slime extractHeadUvs falls back to cube face with null overlay");
        near(slimeUvs.face().u0(), 6f / 64f);
        near(slimeUvs.face().v0(), 22f / 32f);
        near(slimeUvs.face().u1(), 12f / 64f);
        near(slimeUvs.face().v1(), 28f / 32f);

        // 4. Token-based skip matching: armadillo_head and bear_head must NOT be skipped by "arm"/"ear".
        for (String name : new String[]{"armadillo_head", "bear_head"}) {
            var mesh = new net.minecraft.client.model.geom.builders.MeshDefinition();
            mesh.getRoot().addOrReplaceChild("left_arm",
                    net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(40, 16).addBox(0f, 0f, 0f, 4f, 12f, 4f),
                    net.minecraft.client.model.geom.PartPose.ZERO);
            mesh.getRoot().addOrReplaceChild(name,
                    net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(0, 0).addBox(-3f, -3f, -3f, 6f, 6f, 6f),
                    net.minecraft.client.model.geom.PartPose.ZERO);
            var uvs = EntityIconResolver.extractHeadUvs(
                    net.minecraft.client.model.geom.builders.LayerDefinition.create(mesh, 64, 64).bakeRoot());
            check(uvs.face() != null, name + " is not falsely skipped by token filter");
            near(uvs.face().u0(), 6f / 64f);
            near(uvs.face().v0(), 6f / 64f);
            near(uvs.face().u1(), 12f / 64f);
            near(uvs.face().v1(), 12f / 64f);
        }

        // 5. Head-ancestor child cube (/head/cube_r1) beats /body.
        var nestedMesh = new net.minecraft.client.model.geom.builders.MeshDefinition();
        var nestedHead = nestedMesh.getRoot().addOrReplaceChild("head",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create(),
                net.minecraft.client.model.geom.PartPose.ZERO);
        nestedHead.addOrReplaceChild("cube_r1",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(0, 0).addBox(-4f, -8f, -4f, 8f, 8f, 8f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        nestedMesh.getRoot().addOrReplaceChild("body",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(0, 32).addBox(-6f, 0f, -6f, 12f, 16f, 12f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        var nestedUvs = EntityIconResolver.extractHeadUvs(
                net.minecraft.client.model.geom.builders.LayerDefinition.create(nestedMesh, 64, 64).bakeRoot());
        check(nestedUvs.face() != null, "head-ancestor child cube is selected over body");
        near(nestedUvs.face().u0(), 8f / 64f);
        near(nestedUvs.face().v0(), 8f / 64f);
        near(nestedUvs.face().u1(), 16f / 64f);
        near(nestedUvs.face().v1(), 16f / 64f);

        // 6. Real vanilla MC 26.3 mob models extract valid front-face UVs.
        check(EntityIconResolver.extractHeadUvs(net.minecraft.client.model.animal.cow.CowModel.createBodyLayer().bakeRoot()).face() != null,
                "CowModel extracts non-null face UV");
        check(EntityIconResolver.extractHeadUvs(net.minecraft.client.model.animal.cow.BabyCowModel.createBodyLayer().bakeRoot()).face() != null,
                "BabyCowModel extracts non-null face UV");
        check(EntityIconResolver.extractHeadUvs(net.minecraft.client.model.animal.bee.AdultBeeModel.createBodyLayer().bakeRoot()).face() != null,
                "AdultBeeModel extracts non-null face UV");
        check(EntityIconResolver.extractHeadUvs(net.minecraft.client.model.monster.ghast.GhastModel.createBodyLayer().bakeRoot()).face() != null,
                "GhastModel extracts non-null face UV");

        try {
            var dir = java.nio.file.Files.createTempDirectory("ywm-avatar-default");
            try {
                var settings = new moe.liar.yangworldmap.config.MapSettings(dir);
                check(settings.bool("radar.showAvatars", null, "minecraft:overworld"),
                        "radar.showAvatars defaults to true");
            } finally {
                moe.liar.yangworldmap.core.AtomicFiles.deleteTree(dir);
            }
        } catch (java.io.IOException ex) {
            throw new RuntimeException(ex);
        }

        // Verify GuiQuadBatch groups multiple textured quads with the same texture and differing tints into 1 group.
        var texId = net.minecraft.resources.Identifier.fromNamespaceAndPath("yangworldmap", "test/batch_icon");
        GuiQuadBatch texBatch = new GuiQuadBatch();
        texBatch.texturedQuad(texId, 10f, 10f, 18f, 18f, 0f, 0f, 1f, 1f, 0xffffffff);
        texBatch.texturedQuad(texId, 24f, 12f, 32f, 20f, 0f, 0f, 1f, 1f, 0x80ff5555);
        check(texBatch.texturedGroupCount() == 1 && texBatch.texturedQuadCount() == 2,
                "GuiQuadBatch merges multiple quads sharing one texture into a single group");

        // Verify DynamicMapTexture.prepareFromPixels computes 3 mip levels (8x8, 4x4, 2x2) headless on CPU.
        int[] srcPixels = new int[16 * 16];
        java.util.Arrays.fill(srcPixels, 0xff22aa44);
        var prepared = moe.liar.yangworldmap.client.platform.DynamicMapTexture.prepareFromPixels(16, 16, srcPixels, true, false);
        check(prepared.mipCount() == 3, "prepareFromPixels builds 3 mip levels for 16x16 (got " + prepared.mipCount() + ")");
        check(prepared.mipBytes(0) == 256 && prepared.mipBytes(1) == 64 && prepared.mipBytes(2) == 16,
                "prepareFromPixels mip byte sizes match 8x8, 4x4, 2x2 RGBA");
    }
}
