package moe.liar.yangworldmap;

import moe.liar.yangworldmap.terrain.AnvilBackfill;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.GZIPOutputStream;

/** Exercises the real persisted region reader and view coloring without a window or GPU. */
final class TerrainVerification {
    private static String hash(String text)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));}
    private static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    private static Object field(Object target,String name)throws Exception{var f=target.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(target);}
    private static java.lang.reflect.Method method(Class<?> type,String name,Class<?>... args)throws Exception{var m=type.getDeclaredMethod(name,args);m.setAccessible(true);return m;}
    private static Object construct(Class<?> type,Object... args)throws Exception{var types=Arrays.stream(type.getRecordComponents()).map(java.lang.reflect.RecordComponent::getType).toArray(Class<?>[]::new);var c=type.getDeclaredConstructor(types);c.setAccessible(true);return c.newInstance(args);}
    private static boolean result(Object result,String name)throws Exception{return (boolean)method(result.getClass(),name).invoke(result);}

    private static final TerrainEngine.ViewRequest MAP_COLORS = new TerrainEngine.ViewRequest("map", "color", true, false, false);
    private static final TerrainEngine.ViewRequest TEXTURE_COLORS = new TerrainEngine.ViewRequest("texture", "color", true, false, false);

    private static TerrainEngine.TileSource tileSource(TerrainEngine engine, String kind, String dimension, String variant) {
        return engine.renderTileSource(kind, dimension, -1, variant, MAP_COLORS, 0, -1, 0, -512, 0, -1, 511);
    }

    private static TerrainEngine.TileSource textureSource(TerrainEngine engine, String dimension) {
        return engine.renderTileSource("iso", dimension, -1, "north", TEXTURE_COLORS, 0, -1, 0, -512, 0, -1, 511);
    }

    private static void completedPalette(TerrainEngine engine, long signature) throws Exception {
        Object colors = field(engine, "blockColors");
        var version = colors.getClass().getDeclaredField("paletteVersion"); version.setAccessible(true);
        var complete = colors.getClass().getDeclaredField("complete"); complete.setAccessible(true);
        version.setLong(colors, signature);
        complete.setBoolean(colors, true);
    }

    private static void persistedRenderTiles(Path root, Path fixture) throws Exception {
        String dimension = "test:render_tiles", owner = "render-tiles";
        Path region = root.resolve("terrain").resolve(hash(owner)).resolve(hash(dimension)).resolve("surface/-1_0.ywm");
        Files.createDirectories(region.getParent());
        Files.copy(fixture, region);
        int[] pixels = new int[512 * 512];
        pixels[42] = 0xff123456;
        try (TerrainEngine engine = new TerrainEngine(root)) {
            engine.activate(owner, dimension);
            engine.column(dimension, -1, -1, 0);
            engine.flushResult(); // Write the old-format fixture's region summary.
            var flat = tileSource(engine, "flat", dimension, "surface");
            var iso = tileSource(engine, "iso", dimension, "north");
            engine.writeRenderTile(flat, engine.renderTileSourceStamp(flat), pixels, true);
            engine.writeRenderTile(iso, engine.renderTileSourceStamp(iso), pixels, true);
            var empty = tileSource(engine, "iso", dimension, "south");
            engine.writeRenderTile(empty, engine.renderTileSourceStamp(empty), new int[0], true);
        }
        try (TerrainEngine engine = new TerrainEngine(root)) {
            engine.activate(owner, dimension);
            for (String kind : List.of("flat", "iso")) {
                var tile = engine.readRenderTile(tileSource(engine, kind, dimension, kind.equals("flat") ? "surface" : "north"));
                check(tile != null && tile.current() && Arrays.equals(tile.pixels(), pixels), "Cold engine restores " + kind + " pixels and the saved source version");
            }
            check(((Map<?, ?>) field(engine, "regions")).isEmpty(), "Restoring rendered tiles does not decode terrain columns");
            var empty = engine.readRenderTile(tileSource(engine, "iso", dimension, "south"));
            check(empty != null && empty.current() && empty.pixels().length == 0, "Known empty coverage survives restart");
            check(engine.readRenderTile(tileSource(engine, "iso", dimension, "east")) == null, "Separate tile variants cannot borrow cached output");
            var flat = tileSource(engine, "flat", dimension, "surface");
            Path summary = region.resolveSibling("-1_0.h16.summary");
            Files.setLastModifiedTime(summary, java.nio.file.attribute.FileTime.fromMillis(Files.getLastModifiedTime(region).toMillis() - 1000));
            check(engine.readRenderTile(flat) == null, "Changed terrain rejects cached pixels");
            var staleIso = engine.readRenderTile(tileSource(engine, "iso", dimension, "north"), true);
            check(staleIso != null && !staleIso.current() && Arrays.equals(staleIso.pixels(), pixels),
                    "Stale preview returns saved pixels marked non-current");
            check(engine.readRenderTile(tileSource(engine, "iso", dimension, "south")) == null,
                    "An obsolete empty tile cannot suppress existing coverage");
            check(engine.readRenderTile(tileSource(engine, "iso", dimension, "south"), true) == null,
                    "An obsolete empty tile stays null even when stale previews are allowed");
            engine.column(dimension, -1, -1, 0);
            engine.flushResult();
            engine.writeRenderTile(flat, engine.renderTileSourceStamp(flat), pixels, true);
            engine.activate(null, dimension);
            engine.activate(owner, dimension);
            flat = tileSource(engine, "flat", dimension, "surface");
            check(engine.readRenderTile(flat).current(), "Rebuilt region summary agrees with the saved tile after reopening");
            var focusX = TerrainEngine.class.getDeclaredField("focusX"); focusX.setAccessible(true); focusX.setDouble(engine, 0);
            var focusZ = TerrainEngine.class.getDeclaredField("focusZ"); focusZ.setAccessible(true); focusZ.setDouble(engine, 0);
            long near = engine.renderRefreshNanos(dimension, 0, 0, 100, 100);
            long middle = engine.renderRefreshNanos(dimension, 400, 0, 500, 100);
            long far = engine.renderRefreshNanos(dimension, 4096, 0, 4607, 511);
            check(near < middle && middle < far, "Tile refresh intervals increase with distance to the player");
            engine.clearCache(owner);
            engine.writeRenderTile(flat, engine.renderTileSourceStamp(flat), pixels, true);
            check(!Files.exists(flat.file()), "A cleared cache cannot be resurrected by an old tile task");
            var iso = tileSource(engine, "iso", dimension, "north");
            check(engine.readRenderTile(iso) == null, "Clearing a profile drops both kinds of render tile");
            check(engine.readRenderTile(iso, true) == null, "Clearing a profile drops stale previews too");
            engine.setDiskWrites(false);
            var session = tileSource(engine, "flat", dimension, "surface");
            engine.writeRenderTile(session, engine.renderTileSourceStamp(session), pixels, true);
            check(!Files.exists(session.file()), "Session-only terrain does not write rendered pixels");
        }
    }

    private static void renderPaletteReload(Path root) throws Exception {
        String owner = "palette-probe", dimension = "test:palette", pack = "file/same-name.zip";
        Class<?> colorsType = Class.forName("moe.liar.yangworldmap.terrain.BlockColors");
        Class<?> colorType = Class.forName("moe.liar.yangworldmap.terrain.BlockColors$TextureColor");
        var constructor = colorsType.getDeclaredConstructor(); constructor.setAccessible(true);
        Object colors = constructor.newInstance();
        var begin = method(colorsType, "beginFingerprint", String.class);
        var add = method(colorsType, "addFingerprint", String.class, colorType);
        var end = method(colorsType, "endFingerprint");
        Object firstColor = construct(colorType, new long[]{10, 0}, new long[]{20, 0}, new long[]{30, 0}, new long[]{255, 0});
        Object secondColor = construct(colorType, new long[]{11, 0}, new long[]{20, 0}, new long[]{30, 0}, new long[]{255, 0});
        begin.invoke(colors, pack); add.invoke(colors, "test:block", firstColor);
        long first = (long) end.invoke(colors);
        begin.invoke(colors, pack); add.invoke(colors, "test:block", firstColor);
        check(first == (long) end.invoke(colors), "Same pack and sampled colors have a stable signature");
        begin.invoke(colors, pack); add.invoke(colors, "test:block", secondColor);
        long second = (long) end.invoke(colors);
        check(first != second, "Same pack with different sampled colors has a different signature");
        begin.invoke(colors, "vanilla-and-directory-pack"); add.invoke(colors, "test:block", firstColor);
        check(first != (long) end.invoke(colors), "Resource manager pack provenance contributes to the signature");
        int[] pixels = new int[512 * 512];
        pixels[0] = 0xff123456;
        try (var engine = new TerrainEngine(root)) {
            engine.activate(owner, dimension);
            completedPalette(engine, first);
            var before = textureSource(engine, dimension);
            engine.writeRenderTile(before, engine.renderTileSourceStamp(before), pixels, true);
        }
        try (var engine = new TerrainEngine(root)) {
            engine.activate(owner, dimension);
            var after = textureSource(engine, dimension);
            check(!engine.readRenderTile(after).current(), "Texture cache stays a preview while colors are sampling");
            completedPalette(engine, second);
            var preview = engine.readRenderTile(after);
            check(!preview.current(), "Replacing a same-name pack while closed cannot restore old colors as current");
            engine.writeRenderTile(after, engine.renderTileSourceStamp(after), pixels, true);
            engine.setDiskWrites(false);
            completedPalette(engine, first);
            var session = textureSource(engine, dimension);
            check(engine.readRenderTile(after) == null, "An in-flight tile source cannot use the old palette epoch");
            var old = engine.readRenderTile(session);
            check(old == null || !old.current(), "A reload with disk writes disabled invalidates saved colors");
            engine.writeRenderTile(session, engine.renderTileSourceStamp(session), pixels, true);
        }
        try (var engine = new TerrainEngine(root)) {
            engine.activate(owner, dimension);
            var source = textureSource(engine, dimension);
            completedPalette(engine, first);
            var old = engine.readRenderTile(source);
            check(old == null || !old.current(), "Reload with writes disabled remains invalid after restart");
            engine.writeRenderTile(source, engine.renderTileSourceStamp(source), pixels, true);
        }
        try (var engine = new TerrainEngine(root)) {
            engine.activate(owner, dimension);
            var source = textureSource(engine, dimension);
            completedPalette(engine, first);
            check(engine.readRenderTile(source).current(), "A tile source created before palette completion reuses matching pixels after sampling");
        }
    }

    private static void deletedProfileTiles(Path root) throws Exception {
        var store = new moe.liar.yangworldmap.storage.WorldDataStore(root);
        var profile = store.createProfile("Delete tile cache", null);
        var instance = store.createInstance(profile, "Active render source");
        store.saveProfiles();
        try (var engine = new TerrainEngine(root)) {
            engine.activate(instance.id, "test:delete");
            var pending = tileSource(engine, "iso", "test:delete", "north");
            var stamp = engine.renderTileSourceStamp(pending);
            int[] pixels = new int[512 * 512];
            pixels[0] = 0xff123456;
            engine.writeRenderTile(pending, stamp, pixels, true);
            engine.setRecording(false);
            engine.activate(null, "test:delete");
            store.deleteProfile(profile, root.resolve("deleted-profile.zip"));
            engine.writeRenderTile(pending, stamp, pixels, true);
            Path ownerCache = root.resolve("render-tiles").resolve(hash(instance.id));
            check(!Files.exists(ownerCache), "An old tile task cannot recreate a deleted profile's cache directory");
        }
    }

    @SuppressWarnings("unchecked")
    private static void tileCoverage(Path root)throws Exception {
        TerrainEngine engine=new TerrainEngine(root);
        Object flat=field(engine,"flatTiles");
        Map<Object,Object> textures=(Map<Object,Object>)field(flat,"textures");
        try {
            var instance=TerrainEngine.class.getDeclaredField("instance");instance.setAccessible(true);instance.set(engine,"coverage");
            Class<?> keyType=Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$TileKey");
            Class<?> entryType=Class.forName("moe.liar.yangworldmap.terrain.FlatTilePipeline$TextureEntry");
            var constructor=entryType.getDeclaredConstructors()[0];constructor.setAccessible(true);
            var view=new TerrainEngine.ViewRequest("standard","color",false,false,false);
            Object parent=construct(keyType,"test:coverage",-1,2,0,0,view);
            Object exact=construct(keyType,"test:coverage",-1,1,1,0,view);
            Object empty=construct(keyType,"test:coverage",-1,1,0,1,view);
            Object missing=construct(keyType,"test:coverage",-1,1,0,0,view);
            Object missingSibling=construct(keyType,"test:coverage",-1,1,1,1,view);
            Object fine=construct(keyType,"test:coverage",-1,0,0,0,view);
            Object fineEmpty=construct(keyType,"test:coverage",-1,0,1,0,view);
            var parentId=net.minecraft.resources.Identifier.fromNamespaceAndPath("yangworldmap","test_parent");
            var exactId=net.minecraft.resources.Identifier.fromNamespaceAndPath("yangworldmap","test_exact");
            var fineId=net.minecraft.resources.Identifier.fromNamespaceAndPath("yangworldmap","test_fine");
            textures.put(parent,constructor.newInstance(parentId,0L,1L,null,new Object()));
            textures.put(exact,constructor.newInstance(exactId,0L,1L,null,new Object()));
            textures.put(fine,constructor.newInstance(fineId,0L,1L,null,new Object()));
            var stamp=method(TerrainEngine.class,"tileStamp",keyType);
            Map<Object,Long> empties=(Map<Object,Long>)field(flat,"emptyTiles");
            empties.put(empty,(long)stamp.invoke(engine,empty));
            empties.put(fineEmpty,(long)stamp.invoke(engine,fineEmpty));
            Map<Object,Long> retry=(Map<Object,Long>)field(flat,"tileRetryAt");
            retry.put(missing,System.nanoTime()+10_000_000_000L);retry.put(missingSibling,System.nanoTime()+10_000_000_000L);
            var tiles=engine.tiles("test:coverage",0,0,2048,2048,0.5,-1,view);
            check(tiles.stream().anyMatch(t->t.texture().equals(fineId)&&t.x()==0&&t.z()==0&&t.size()==512),"Fine tile takes priority over cached parent");
            check(tiles.stream().anyMatch(t->t.texture().equals(exactId)&&t.x()==1024&&t.z()==0&&t.size()==1024),"Exact sibling remains visible");
            check(tiles.stream().noneMatch(t->t.x()<1024&&t.z()>=1024),"Parent cannot cover known empty sibling");
            check(tiles.stream().noneMatch(t->t.x()==512&&t.z()==0),"Parent cannot cover known empty fine tile");
            check(tiles.stream().anyMatch(t->t.texture().equals(parentId)&&t.x()==1024&&t.z()==1024&&t.size()==1024&&t.sourceX()==0&&t.sourceZ()==0&&t.sourceSize()==2048),"Missing sibling uses a correctly cropped parent");
            check(tiles.stream().anyMatch(t->t.texture().equals(parentId)&&t.x()==0&&t.z()==512&&t.size()==512),"Parent fills only the remaining fine area");
            check(tiles.stream().noneMatch(t->t.texture().equals(parentId)&&t.x()<2048&&t.x()+t.size()>1024&&t.z()<1024),"Parent does not overlap exact sibling");
        } finally {textures.clear();engine.close();}
    }
    @SuppressWarnings("unchecked")
    private static void recoveryBoundaries(Path root,Path fixture)throws Exception {
        String instance="recovery-instance", dim="test:recovery";
        Path dir=root.resolve("terrain").resolve(hash(instance)).resolve(hash(dim)).resolve("surface");
        Files.createDirectories(dir); Files.copy(fixture,dir.resolve("-1_0.ywm"));
        TerrainEngine engine=new TerrainEngine(root);
        try {
            check(engine.activateResult(instance,dim).success(),"Activate recovery fixture");
            var worker=(java.util.concurrent.ExecutorService)field(engine,"worker");
            var entered=new java.util.concurrent.CountDownLatch(1); var release=new java.util.concurrent.CountDownLatch(1);
            worker.submit(()->{entered.countDown();try{release.await();}catch(InterruptedException ex){Thread.currentThread().interrupt();}});
            check(entered.await(5,java.util.concurrent.TimeUnit.SECONDS),"Hold region worker");
            var revisions=TerrainEngine.class.getDeclaredField("regionRevisions"); revisions.setAccessible(true);
            Object original=revisions.get(engine); var retried=new java.util.concurrent.CountDownLatch(1);
            var attempts=new java.util.concurrent.atomic.AtomicInteger();
            revisions.set(engine,new LinkedHashMap<Object,Long>() {
                @Override public Long put(Object key,Long value) { if(attempts.incrementAndGet()==1) throw new IllegalStateException("old attempt"); retried.countDown(); return super.put(key,value); }
            });
            try {
                engine.column(dim,-1,-1,0); engine.retryRegion(dim,-1,-1,0); engine.retryRegion(dim,-1,-1,0);
                release.countDown();
                check(retried.await(5,java.util.concurrent.TimeUnit.SECONDS),"Retry after an in-flight failure actually loads again");
                worker.submit(()->{}).get();
                check(attempts.get()==2&&((Map<?,?>)field(engine,"loadFaults")).isEmpty(),"Concurrent retries coalesce and stale failure does not block the follow-up");
            } finally { release.countDown(); worker.submit(()->{}).get(); revisions.set(engine,original); }

            engine.setDiskWrites(false);
            var generationEntered=new java.util.concurrent.CountDownLatch(1); var generationRelease=new java.util.concurrent.CountDownLatch(1);
            worker.submit(()->{generationEntered.countDown();try{generationRelease.await();}catch(InterruptedException ex){Thread.currentThread().interrupt();}});
            check(generationEntered.await(5,java.util.concurrent.TimeUnit.SECONDS),"Hold old-generation load");
            try {
                engine.column(dim,-1,512,0); engine.retryRegion(dim,-1,1,0);
                check(!((Set<?>)field(engine,"pendingLoadRetries")).isEmpty(),"Old generation has a pending retry");
                engine.setDiskWrites(true);
                check(((Set<?>)field(engine,"pendingLoadRetries")).isEmpty(),"Generation change discards pending retries");
            } finally {generationRelease.countDown();}
            worker.submit(()->{}).get();
            check(((Set<?>)field(engine,"loading")).isEmpty(),"Old worker does not reschedule into the new generation");

            ((Map<?,?>)field(engine,"regions")).clear();
            engine.onChunkLoaded(-1,0); engine.onChunkLoaded(32,0);
            long loaded=(-1L<<32), retained=(-2L<<32), other=(32L<<32);
            Set<Long> dirty=moe.liar.yangworldmap.terrain.SchedulerTestAccess.dirty(engine); dirty.clear();
            Set<Long> faults=moe.liar.yangworldmap.terrain.SchedulerTestAccess.faults(engine); faults.addAll(List.of(loaded,retained,other));
            (moe.liar.yangworldmap.terrain.SchedulerTestAccess.retained(engine)).put(retained,null);
            Class<?> keyType=Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key");
            Object key=construct(keyType,instance,dim,-1,16,-1,0);
            Class<?> faultType=Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$LoadFault");
            long generation=((java.util.concurrent.atomic.AtomicLong)field(engine,"generation")).get();
            Object version=method(TerrainEngine.class,"fileVersion",Path.class).invoke(null,dir.resolve("-1_0.ywm"));
            ((Map<Object,Object>)field(engine,"loadFaults")).put(key,construct(faultType,generation,version));
            var oldTile=tileSource(engine,"iso",dim,"rebuild");
            int[] oldPixels = new int[512 * 512]; oldPixels[0] = 0xff123456;
            engine.writeRenderTile(oldTile,engine.renderTileSourceStamp(oldTile),oldPixels,true);
            var unaffected=engine.renderTileSource("iso",dim,-1,"rebuild",MAP_COLORS,0,2,0,1024,0,1535,511);
            engine.writeRenderTile(unaffected,engine.renderTileSourceStamp(unaffected),new int[0],true);
            check(Files.exists(oldTile.file()),"Rebuild fixture has persisted terrain pixels");
            engine.rebuildRegion(dim,-1,-1,0).get();
            check(!Files.exists(dir.resolve("-1_0.ywm")),"Rebuild quarantines the actual region file");
            check(engine.readRenderTile(oldTile)==null && engine.readRenderTile(tileSource(engine,"iso",dim,"rebuild"))==null,
                    "Rebuild cannot reuse the removed region's persisted pixels as a preview");
            var unaffectedAfter=engine.renderTileSource("iso",dim,-1,"rebuild",MAP_COLORS,0,2,0,1024,0,1535,511);
            check(engine.readRenderTile(unaffectedAfter).current(),"Rebuild preserves unrelated disk cache in the same dimension");
            Path rerecorded = Files.copy(fixture, dir.resolve("-1_0.ywm"));
            Files.setLastModifiedTime(rerecorded, java.nio.file.attribute.FileTime.fromMillis(Files.getLastModifiedTime(rerecorded).toMillis() + 1_000));
            check(engine.readRenderTile(tileSource(engine,"iso",dim,"rebuild"))==null,
                    "A newly recorded region cannot restore quarantined pixels at the same coordinates");
            try(var backups=Files.list(dir)){check(backups.anyMatch(p->p.getFileName().toString().startsWith("-1_0.ywm.backup-")),"Rebuild preserves the original file");}
            check(!faults.contains(loaded)&&!faults.contains(retained)&&faults.contains(other),"Rebuild clears only target chunk faults");
            check(dirty.contains(loaded)&&dirty.contains(retained)&&!dirty.contains(other),"Rebuild requeues target loaded and retained chunks only");
            check(!((Map<?,?>)field(engine,"loadFaults")).containsKey(key),"Rebuild removes target load fault");

        } finally {engine.close();}
    }
    private static void discardedSessionTiles(Path root, Path fixture) throws Exception {
        String owner = "session-tiles", dim = "test:session_tiles";
        Path region = root.resolve("terrain").resolve(hash(owner)).resolve(hash(dim)).resolve("surface/-1_0.ywm");
        Files.createDirectories(region.getParent());
        Files.copy(fixture, region);
        try (var engine = new TerrainEngine(root)) {
            engine.activate(owner, dim);
            engine.setDiskWrites(false);
            engine.column(dim, -1, -1, 0);
            engine.flushResult();
            Object recorded = ((Map<?, ?>) field(engine, "regions")).values().iterator().next();
            for (String flag : List.of("dirty", "sessionOnly")) {
                var state = recorded.getClass().getDeclaredField(flag); state.setAccessible(true); state.setBoolean(recorded, true);
            }
            var source = tileSource(engine, "iso", dim, "session");
            var elsewhere = engine.renderTileSource("iso", dim, -1, "session", MAP_COLORS, 0, 2, 0, 1024, 0, 1535, 511);
            long original = engine.renderTileRevision(source), unaffected = engine.renderTileRevision(elsewhere);
            method(TerrainEngine.class, "evictRegions", long.class).invoke(engine, 0L);
            check(((Map<?, ?>) field(engine, "regions")).isEmpty(), "Memory pressure discards session terrain");
            check(engine.renderTileRevision(source) > original && engine.renderTileRevision(elsewhere) == unaffected,
                    "Session eviction invalidates only tiles that use the discarded terrain");
        }
    }
    @SuppressWarnings("unchecked")
    private static void retryChecks(Path root,Path fixture)throws Exception{
        recoveryBoundaries(root,fixture);
        String dimension="test:retry", instance="retry-instance";
        Path dir=root.resolve("terrain").resolve(hash(instance)).resolve(hash(dimension)).resolve("surface");
        Files.createDirectories(dir);Files.copy(fixture,dir.resolve("-1_0.ywm"));
        TerrainEngine engine=new TerrainEngine(root);Object pressure=new Object();
        try{
            check(engine.activateResult(instance,dimension).success(),"Activate retry fixture");
            engine.setCacheBudgets(64,128);
            long p=(long)10<<32;
            engine.onChunkLoaded(10,0);
            Set<Long> dirty=moe.liar.yangworldmap.terrain.SchedulerTestAccess.dirty(engine);dirty.remove(p);
            var defer=method(TerrainEngine.class,"deferChunk",long.class,boolean.class);
            var promote=method(TerrainEngine.class,"promoteDeferred",int.class,int.class,int.class);
            defer.invoke(engine,p,false);promote.invoke(engine,0,0,1);
            check(!dirty.contains(p),"Loaded chunk outside radius stays deferred");
            promote.invoke(engine,9,0,1);check(dirty.remove(p),"Movement into radius queues the deferred loaded chunk");
            defer.invoke(engine,p,true);engine.onChunkLoaded(1,0);promote.invoke(engine,10,0,1);
            check(!dirty.contains(p)&&dirty.contains(1L<<32),"A backed-off failure does not block another nearby chunk");
            (moe.liar.yangworldmap.terrain.SchedulerTestAccess.deferred(engine)).put(p,0L);promote.invoke(engine,10,0,1);
            check(dirty.contains(p),"Failed chunk returns to the queue after backoff");

            Set<Long> chunkFaults=moe.liar.yangworldmap.terrain.SchedulerTestAccess.faults(engine);
            Map<Long,Object> retained=moe.liar.yangworldmap.terrain.SchedulerTestAccess.retained(engine);
            long retainedPos=25L<<32;
            retained.put(retainedPos,null);chunkFaults.add(retainedPos);
            engine.retryRegion(dimension,-1,0,0);
            check(!chunkFaults.contains(retainedPos)&&dirty.contains(retainedPos),"Explicit retry requeues a retained unloaded chunk after a program fault");
            dirty.remove(retainedPos);chunkFaults.add(retainedPos);
            engine.setLayer(0);
            check(!chunkFaults.contains(retainedPos)&&dirty.contains(retainedPos),"Browse layer change retries retained failed chunks");
            dirty.remove(retainedPos);chunkFaults.add(retainedPos);
            engine.setSampleLayer(0);
            check(!chunkFaults.contains(retainedPos)&&dirty.contains(retainedPos),"Sample layer change retries retained failed chunks");
            chunkFaults.add(retainedPos);
            engine.onChunkUnloaded(25,0);
            check(!chunkFaults.contains(retainedPos)&&!retained.containsKey(retainedPos)&&!dirty.contains(retainedPos),"Discarding an unloaded chunk clears its fault and queue state");
            engine.setLayer(-1);engine.setSampleLayer(-1);

            long free=moe.liar.yangworldmap.cache.CpuBudget.limitBytes()-moe.liar.yangworldmap.cache.CpuBudget.usedBytes();
            check(free>8192&&moe.liar.yangworldmap.cache.CpuBudget.reserve(pressure,free-1024,null),"Create load budget pressure");
            Class<?> snapshot=Class.forName("moe.liar.yangworldmap.terrain.ColumnScanner$Snapshot");
            Object sections=java.lang.reflect.Array.newInstance(net.minecraft.world.level.chunk.LevelChunkSection.class,0);
            Object lights=java.lang.reflect.Array.newInstance(net.minecraft.world.level.chunk.DataLayer.class,0);
            Object snap=construct(snapshot,-1,0,0,sections,lights,-1,-1,16,0,1L,false,384,null);
            long gen=((java.util.concurrent.atomic.AtomicLong)field(engine,"generation")).get();
            var sample=method(TerrainEngine.class,"sample",snapshot,String.class,String.class,long.class,java.util.concurrent.CompletableFuture.class);
            check(!result(sample.invoke(engine,snap,instance,dimension,gen,null),"complete"),"Budget failure does not acknowledge a sample");
            moe.liar.yangworldmap.cache.CpuBudget.release(pressure);
            ((Map<Object,Long>)field(engine,"loadRetryAt")).replaceAll((k,v)->0L);
            Object completed=sample.invoke(engine,snap,instance,dimension,gen,null);
            check(result(completed,"complete")&&result(completed,"changed"),"Sample succeeds after the budget is released");
            Object unchanged=sample.invoke(engine,snap,instance,dimension,gen,null);
            check(result(unchanged,"complete")&&!result(unchanged,"changed"),"Unchanged sample is acknowledged as successful");

            engine.setDiskWrites(false);
            var paused=TerrainEngine.class.getDeclaredField("memoryPaused");paused.setAccessible(true);paused.setBoolean(engine,true);
            free=moe.liar.yangworldmap.cache.CpuBudget.limitBytes()-moe.liar.yangworldmap.cache.CpuBudget.usedBytes();
            check(moe.liar.yangworldmap.cache.CpuBudget.reserve(pressure,free-1024,null),"Create pause pressure");
            var recheck=method(TerrainEngine.class,"recheckMemory");recheck.invoke(engine);
            check(paused.getBoolean(engine),"Memory pause remains under pressure without disk writes");
            moe.liar.yangworldmap.cache.CpuBudget.release(pressure);recheck.invoke(engine);
            check(!paused.getBoolean(engine),"Memory pause clears after pressure is released without disk writes");
            var saveFailed=TerrainEngine.class.getDeclaredField("saveFailed");saveFailed.setAccessible(true);
            saveFailed.setBoolean(engine,true);paused.setBoolean(engine,true);recheck.invoke(engine);
            check(paused.getBoolean(engine),"Memory recheck preserves a real save failure pause");
            saveFailed.setBoolean(engine,false);paused.setBoolean(engine,false);
            var io=(java.util.concurrent.ExecutorService)field(engine,"worker");
            var entered=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
            io.submit(()->{entered.countDown();try{release.await(5,java.util.concurrent.TimeUnit.SECONDS);}catch(InterruptedException ex){Thread.currentThread().interrupt();}});
            check(entered.await(5,java.util.concurrent.TimeUnit.SECONDS),"Hold metadata IO before generation change");
            long stamp=(long)field(engine,"colorStamp");
            try {
                engine.dimensionMetadata("test:pending");engine.recordedHeightBounds("test:pending",-1);
                check(!((Set<?>)field(field(engine,"metadata"),"boundsLoading")).isEmpty()&&!((Set<?>)field(field(engine,"metadata"),"dimensionLoading")).isEmpty(),"Metadata requests are genuinely pending");
                engine.setDiskWrites(true);
                check(((Set<?>)field(field(engine,"metadata"),"boundsLoading")).isEmpty()&&((Set<?>)field(field(engine,"metadata"),"dimensionLoading")).isEmpty(),"Generation change cancels pending metadata markers");
                check((long)field(engine,"colorStamp")>stamp,"Discarding session terrain invalidates uploaded tile revisions");
            } finally {release.countDown();}
            io.submit(()->{}).get();
            engine.dimensionMetadata("test:pending");engine.recordedHeightBounds("test:pending",-1);io.submit(()->{}).get();
            check(((Set<?>)field(field(engine,"metadata"),"dimensionMissing")).contains("test:pending")&&!((Set<?>)field(field(engine,"metadata"),"boundsKnown")).isEmpty(),"Cancelled metadata queries can complete in the new generation");
        }finally{moe.liar.yangworldmap.cache.CpuBudget.release(pressure);engine.close();}

        Files.copy(fixture,dir.resolve("-1_0.ywm"),StandardCopyOption.REPLACE_EXISTING);
        TerrainEngine tiles=new TerrainEngine(root);Object tilePressure=new Object();
        try{
            check(tiles.activateResult(instance,dimension).success(),"Activate tile retry fixture");tiles.setCacheBudgets(64,128);
            long free=moe.liar.yangworldmap.cache.CpuBudget.limitBytes()-moe.liar.yangworldmap.cache.CpuBudget.usedBytes();
            check(free>8192&&moe.liar.yangworldmap.cache.CpuBudget.reserve(tilePressure,free-1024,null),"Create tile load pressure");
            Class<?> tileKey=Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$TileKey");
            Object key=construct(tileKey,dimension,-1,0,-1,0,new TerrainEngine.ViewRequest("vanilla","color",false,false,false));
            Object tilesFlat=field(tiles,"flatTiles");
            var request=method(tilesFlat.getClass(),"requestTile",tileKey,long.class);
            var worker=(java.util.concurrent.ExecutorService)field(tiles,"worker");
            request.invoke(tilesFlat,key,0L);worker.submit(()->{}).get();
            check(((Queue<?>)field(tilesFlat,"readyTiles")).isEmpty()&&((Map<?,?>)field(tilesFlat,"emptyTiles")).isEmpty(),"Incomplete tile is not published or cached as empty");
            long count=tiles.tileStats().requested();request.invoke(tilesFlat,key,0L);
            check(tiles.tileStats().requested()==count,"Incomplete tile retries are throttled");
            moe.liar.yangworldmap.cache.CpuBudget.release(tilePressure);
            ((Map<Object,Long>)field(tiles,"loadRetryAt")).replaceAll((k,v)->0L);
            ((Map<Object,Long>)field(tilesFlat,"tileRetryAt")).replaceAll((k,v)->0L);
            request.invoke(tilesFlat,key,0L);worker.submit(()->{}).get();
            check(!((Queue<?>)field(tilesFlat,"readyTiles")).isEmpty(),"Tile is rebuilt after its region becomes available");
            ((Queue<?>)field(tilesFlat,"readyTiles")).clear();
            Object broken=construct(tileKey,dimension,-1,0,-1,0,null);
            request.invoke(tilesFlat,broken,7L);worker.submit(()->{}).get();
            long brokenCount=tiles.tileStats().requested();
            check(((Map<?,?>)field(tilesFlat,"tileFaults")).containsKey(broken),"Unexpected tile exception is recorded");
            request.invoke(tilesFlat,broken,7L);worker.submit(()->{}).get();
            check(tiles.tileStats().requested()==brokenCount,"Unchanged failed tile is not repeatedly scheduled");
            request.invoke(tilesFlat,broken,8L);worker.submit(()->{}).get();
            check(tiles.tileStats().requested()==brokenCount+1,"Changed tile content permits another attempt");
            tiles.retryRegion(dimension,-1,-1,0);worker.submit(()->{}).get();
            request.invoke(tilesFlat,broken,8L);worker.submit(()->{}).get();
            check(tiles.tileStats().requested()==brokenCount+2,"Explicit retry permits another tile attempt");
            long touches=tiles.tileStats().regionTouches();
            ((Map<?,?>)field(tiles,"regions")).clear();method(TerrainEngine.class,"publishTerrain").invoke(tiles);
            request.invoke(tilesFlat,key,0L);worker.submit(()->{}).get();
            check(!((Queue<?>)field(tilesFlat,"readyTiles")).isEmpty()&&tiles.tileStats().regionTouches()==touches,"Reloading unchanged evicted data does not make its tile stale again");
            ((Queue<?>)field(tilesFlat,"readyTiles")).clear();
            Path north=dir.resolve("-1_-1.ywm");Files.write(north,new byte[]{1,2,3});
            Object shaded=construct(tileKey,dimension,-1,0,-1,0,new TerrainEngine.ViewRequest("vanilla","color",true,false,false));
            request.invoke(tilesFlat,shaded,0L);worker.submit(()->{}).get();
            check(((Queue<?>)field(tilesFlat,"readyTiles")).isEmpty()&&!((Map<?,?>)field(tilesFlat,"emptyTiles")).containsKey(shaded),"Missing shading neighbour prevents an incomplete tile from becoming current");
            Files.delete(north);((Map<Object,Long>)field(tilesFlat,"tileRetryAt")).replaceAll((k,v)->0L);
            request.invoke(tilesFlat,shaded,0L);worker.submit(()->{}).get();
            check(!((Queue<?>)field(tilesFlat,"readyTiles")).isEmpty(),"Tile retries after its unavailable shading neighbour disappears");
            ((Queue<?>)field(tilesFlat,"readyTiles")).clear();
            try(var out=new DataOutputStream(Files.newOutputStream(north))){out.writeInt(0x59574d54);out.writeInt(Integer.MAX_VALUE);}
            ((Map<Object,Long>)field(tiles,"loadRetryAt")).replaceAll((k,v)->0L);
            tiles.column(dimension,-1,-1,-1);worker.submit(()->{}).get();
            request.invoke(tilesFlat,shaded,0L);worker.submit(()->{}).get();
            check(Files.exists(north)&&tiles.regionState(dimension,-1,-1,-1)==TerrainEngine.RegionState.READONLY,"Unsupported neighbouring file is preserved as read-only");
            check(!((Queue<?>)field(tilesFlat,"readyTiles")).isEmpty(),"Valid tile remains renderable without an unsupported shading neighbour");
        }finally{moe.liar.yangworldmap.cache.CpuBudget.release(tilePressure);tiles.close();}

        TerrainEngine faults=new TerrainEngine(root);
        try{
            check(faults.activateResult(instance,dimension).success(),"Activate load fault fixture");
            Class<?> keyType=Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key");
            Object regionKey=construct(keyType,instance,dimension,-1,16,-1,0);
            Class<?> tileType=Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$TileKey");
            Class<?> faultType=Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$LoadFault");
            Object tile=construct(tileType,dimension,-1,0,0,0,new TerrainEngine.ViewRequest("vanilla","color",true,false,false));
            Object plainTile=construct(tileType,dimension,-1,0,0,0,new TerrainEngine.ViewRequest("vanilla","color",false,false,false));
            Object faultsFlat=field(faults,"flatTiles");
            var blocked=method(faultsFlat.getClass(),"tileBlockedByLoadFault",tileType);
            Map<Object,Object> loadFaults=(Map<Object,Object>)field(faults,"loadFaults");
            Object fileVersion=method(TerrainEngine.class,"fileVersion",Path.class).invoke(null,dir.resolve("missing.ywm"));
            long currentGeneration=((java.util.concurrent.atomic.AtomicLong)field(faults,"generation")).get();
            Object fault=construct(faultType,currentGeneration,fileVersion);
            Object corner=construct(keyType,instance,dimension,-1,16,-1,-1);
            Object north=construct(keyType,instance,dimension,-1,16,0,-1);
            Object west=construct(keyType,instance,dimension,-1,16,-1,0);
            loadFaults.put(corner,fault);
            check(!(boolean)blocked.invoke(faultsFlat,tile),"Northwest corner is not a tile shading dependency");
            loadFaults.clear();loadFaults.put(north,fault);
            check((boolean)blocked.invoke(faultsFlat,tile)&&!(boolean)blocked.invoke(faultsFlat,plainTile),"North dependency blocks only shaded tiles");
            loadFaults.clear();loadFaults.put(west,fault);
            check((boolean)blocked.invoke(faultsFlat,tile),"West dependency blocks shaded tiles");
            loadFaults.clear();loadFaults.put(construct(keyType,instance,dimension,-1,16,0,0),fault);
            check((boolean)blocked.invoke(faultsFlat,plainTile),"A tile's own region blocks all views");
            loadFaults.clear();
            var load=method(TerrainEngine.class,"loadNow",keyType,long.class);
            long generation=((java.util.concurrent.atomic.AtomicLong)field(faults,"generation")).get();
            var revisions=TerrainEngine.class.getDeclaredField("regionRevisions");revisions.setAccessible(true);
            Object original=revisions.get(faults);
            RuntimeException injected=new IllegalStateException("injected load failure",new IOException("underlying failure"));
            revisions.set(faults,new LinkedHashMap<Object,Long>(){ @Override public Long put(Object key,Long value){throw injected;} });
            try{
                try{load.invoke(faults,regionKey,generation);throw new AssertionError("Injected load must fail");}
                catch(java.lang.reflect.InvocationTargetException ex){check(ex.getCause()==injected,"Load propagates the original runtime failure");}
                check(load.invoke(faults,regionKey,generation)==null,"Unchanged failed region does not load again");
                check(!((Map<?,?>)field(faults,"regions")).containsKey(regionKey),"Failed load does not publish a partial region");
            }finally{revisions.set(faults,original);}
            Path region=dir.resolve("-1_0.ywm");
            Files.setLastModifiedTime(region,java.nio.file.attribute.FileTime.fromMillis(Files.getLastModifiedTime(region).toMillis()+5000));
            check(load.invoke(faults,regionKey,generation)!=null,"Changed region file permits another load");
        }finally{faults.close();}
    }
    static void run()throws Exception{
        Path coverageRoot=Files.createTempDirectory("ywm-coverage-");
        try {tileCoverage(coverageRoot);} finally {Files.deleteIfExists(coverageRoot);}
        RuntimeException cause=new IllegalStateException("injected worker failure",new IOException("root cause"));
        var failed=new java.util.concurrent.CompletableFuture<Object>();failed.completeExceptionally(cause);
        try{AnvilBackfill.await(failed);throw new AssertionError("Backfill worker failure must propagate");}
        catch(RuntimeException ex){check(ex==cause&&ex.getCause()==cause.getCause(),"Backfill unwraps the original execution failure and its cause");}
        var cancelled=new java.util.concurrent.CompletableFuture<Object>();cancelled.cancel(false);
        try{AnvilBackfill.await(cancelled);throw new AssertionError("Backfill cancellation must propagate");}
        catch(java.util.concurrent.CancellationException ex){check(true,"Backfill preserves cancellation");}
        for(int radius:new int[]{0,1,5,32}){
            int[] order=TerrainEngine.spiralOrder(radius);int diameter=2*radius+1;long previous=-1;
            check(order.length==diameter*diameter&&java.util.Arrays.stream(order).distinct().count()==order.length,"Discovery visits every chunk exactly once at radius "+radius);
            check(order[0]==radius*diameter+radius,"Discovery starts at the player's chunk at radius "+radius);
            for(int cell:order){long dx=cell%diameter-radius,dz=cell/diameter-radius,d=dx*dx+dz*dz;check(d>=previous,"Discovery moves outward from the player at radius "+radius);previous=d;}
        }
        Path root=Files.createTempDirectory("ywm-terrain-check-");TerrainEngine engine=new TerrainEngine(root);
        try{
            String dimension="test:deep_world";Path directory=root.resolve("terrain").resolve(hash("instance-a")).resolve(hash(dimension));
            Path region=directory.resolve("surface/-1_0.ywm");Files.createDirectories(region.getParent());
            try(var out=new DataOutputStream(Files.newOutputStream(region))){
                out.writeInt(0x59574d54);out.writeInt(2);
                try(var data=new DataOutputStream(new GZIPOutputStream(out))){
                    data.writeInt(3);for(String value:List.of("minecraft:stone","minecraft:plains","stone-state"))data.writeUTF(value);
                    data.writeInt(1);data.writeInt(-1);data.writeInt(0);data.writeInt(70);data.writeInt(0);data.writeInt(1);
                    data.writeInt(0);data.writeInt(0);data.writeLong(12345);data.writeInt(0);data.writeInt(0x806040);data.writeInt(0x3344ff);data.writeInt(0x806040);data.writeInt(2);data.writeInt(0xffffff);data.writeInt(0);
                }
            }
            check(engine.activateResult("instance-a",dimension).success(),"Initial terrain activation");
            engine.setDimensionMetadata(dimension,new TerrainEngine.DimensionMetadata(-512,1023,3.0,"surface"));
            check(Arrays.equals(engine.recordedHeightBounds(dimension,-1),new int[]{-512,1023}),"Custom dimension height bounds are not clamped to vanilla heights");
            var color=new TerrainEngine.ViewRequest("vanilla","color",false,false,false);
            var height=new TerrainEngine.ViewRequest("vanilla","height",false,false,true);
            engine.column(dimension,-1,-1,0,color);engine.flushResult();
            var a=engine.column(dimension,-1,-1,0,color);var b=engine.column(dimension,-1,-1,0,height);
            check(a!=null&&b!=null&&a.color()!=b.color(),"Two views independently color the same persisted columns");
            check(engine.column(dimension,-1,-1,0,color).color()==a.color(),"Height view does not mutate minimap colors");
            check(a.recordedAt()==12345&&a.height()==70,"Historical height and recording timestamp are preserved");
            for(int orientation=0;orientation<4;orientation++) {
                long depth=switch(orientation){case 1 -> -1;case 2 -> 1;case 3 -> 1;default -> -1;};
                Object workspace=new Object();
                try {
                    var selected=engine.renderColumns(dimension,-1,-2,0,-1,0,color,workspace,4096,orientation,depth,depth);
                    check(selected.size()==1 && selected.get(0).x()==-1,"Depth batch includes the column in orientation "+orientation);
                    check(engine.renderColumns(dimension,-1,-2,0,-1,0,color,workspace,4096,orientation,depth+1,depth+1).isEmpty(),"Depth batch excludes other depths in orientation "+orientation);
                } finally { moe.liar.yangworldmap.cache.CpuBudget.release(workspace); }
            }
            engine.setCacheBudgets(64,128);
            engine.column(dimension,-1,0,0,color); engine.flushResult();
            Object pressure=new Object(), workspace=new Object(), minimapLease=new Object();
            try {
                long free=moe.liar.yangworldmap.cache.CpuBudget.limitBytes()-moe.liar.yangworldmap.cache.CpuBudget.usedBytes();
                check(free>32768 && moe.liar.yangworldmap.cache.CpuBudget.reserve(pressure,free-8192,null),"Create real budget pressure");
                engine.leaseRenderRegions(minimapLease,dimension,-1,0,0,10,10,true);
                long evictions=engine.renderDiagnostics().evictionCount();
                check(!engine.reserveRenderWorkspace(workspace,20000,dimension,-1,-2,0,-1,0),"Isometric work cannot evict another visible view's protected region");
                check(engine.renderDiagnostics().evictionCount()==evictions,"Rejected render reservation leaves visible regions resident");
                engine.releaseRenderRegions(minimapLease);
                check(engine.reserveRenderWorkspace(workspace,20000,dimension,-1,-2,0,-1,0),"Render workspace can evict an unrelated clean region");
                check(engine.column(dimension,-1,-1,0,color)!=null,"Budget pressure preserves the region needed for rendering");
            } finally { engine.releaseRenderRegions(minimapLease); moe.liar.yangworldmap.cache.CpuBudget.release(workspace); moe.liar.yangworldmap.cache.CpuBudget.release(pressure); }
            Path invalid=directory.resolve("surface/1_0.ywm");
            try(var out=new DataOutputStream(Files.newOutputStream(invalid))){out.writeInt(0x59574d54);out.writeInt(2);try(var data=new DataOutputStream(new GZIPOutputStream(out))){data.writeInt(Integer.MAX_VALUE);}}
            long accountedBefore=moe.liar.yangworldmap.cache.CpuBudget.usedBytes();
            engine.column(dimension,-1,512,0,color);engine.flushResult();
            check(engine.regionState(dimension,-1,1,0)==TerrainEngine.RegionState.ERROR,"Oversized palette is rejected before allocation");
            check(moe.liar.yangworldmap.cache.CpuBudget.usedBytes()<=accountedBefore+4096,"Rejected palette releases temporary memory reservations");
            check(engine.column(dimension,-1,-1,0,color)!=null,"Malformed region leaves valid neighbouring data available");
            var workerField=TerrainEngine.class.getDeclaredField("worker");workerField.setAccessible(true);
            var worker=(java.util.concurrent.ExecutorService)workerField.get(engine);
            var entered=new java.util.concurrent.CountDownLatch(1);var continueLoad=new java.util.concurrent.CountDownLatch(1);
            worker.submit(()->{entered.countDown();try{continueLoad.await(5,java.util.concurrent.TimeUnit.SECONDS);}catch(InterruptedException ex){Thread.currentThread().interrupt();}});
            check(entered.await(5,java.util.concurrent.TimeUnit.SECONDS),"Hold asynchronous IO to exercise a genuine loading state");
            boolean loading=false;long failures=engine.renderDiagnostics().loadFailureCount();Object loadingWorkspace=new Object();
            try {
                engine.renderColumns(dimension,-1,1024,0,1025,1,color,loadingWorkspace,4096,0,Long.MIN_VALUE,Long.MAX_VALUE);
            } catch(TerrainEngine.RegionUnavailableException expected) { loading=true; }
            finally { continueLoad.countDown();moe.liar.yangworldmap.cache.CpuBudget.release(loadingWorkspace); }
            check(loading,"Unloaded region reports a typed wait instead of a generation or budget failure");
            engine.flushResult();
            try {check(engine.renderColumns(dimension,-1,1024,0,1025,1,color,loadingWorkspace,4096,0,Long.MIN_VALUE,Long.MAX_VALUE).isEmpty(),"Completed empty-region load is immediately renderable without failure backoff");}
            finally {moe.liar.yangworldmap.cache.CpuBudget.release(loadingWorkspace);}
            check(engine.renderDiagnostics().loadFailureCount()==failures,"Waiting for valid IO does not count as a load failure");
            engine.setDiskWrites(false);engine.setDimensionMetadata("test:memory",new TerrainEngine.DimensionMetadata(-1000,2000,2,"cave"));
            check(!Files.exists(root.resolve("terrain").resolve(hash("instance-a")).resolve(hash("test:memory")).resolve("dimension.meta")),"Disabled disk cache never writes session metadata");
            check(engine.activateResult("instance-b","test:memory").success(),"Disk-disabled terrain can switch to another instance");
            engine.setDiskWrites(true);
            check(engine.column(dimension,-1,-1,0,color)==null,"Switching instances cannot expose prior terrain");engine.flushResult();
            check(engine.column(dimension,-1,-1,0,color)==null,"Empty region load does not borrow prior instance columns");
            check(engine.closeResult().success(),"Disk-disabled session can be closed normally");
            persistedRenderTiles(root, region);
            renderPaletteReload(root);
            discardedSessionTiles(root, region);
            deletedProfileTiles(root.resolve("profile-deletion"));
            retryChecks(root,region);
            cacheOptimizationChecks(root.resolve("cache-opt"), region);
            verifyMultiSpanPersistenceAndColoring(root.resolve("multispan"), region);
            verifyAtomicFilesHelpers(root.resolve("atomic-helpers"));
            verifyBackfillBackpressure(root.resolve("backfill-backpressure"));
            verifyCoarseLodStreaming(root.resolve("coarse-lod"));
            verifyIsometricStreamingAndPick(root.resolve("iso-streaming"));
            verifyXaeroParityEnhancements(root.resolve("xaero-parity"));
            System.out.println("YangWorldMap: terrain persistence, isolated views, custom heights and session-cache checks passed.");
        }finally{engine.close();try(var files=Files.walk(root)){for(Path p:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}
    }
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Enum<?> enumConstant(Class<?> enumType, String name) {
        return Enum.valueOf((Class<Enum>) enumType, name);
    }

    private static AnvilBackfill newTestBackfill(Class<?> presenceType, Class<?> samplerType, Class<?> translatorType,
                                                 Object samplerProxy, java.util.function.Supplier<TerrainEngine.SaveResult> flush,
                                                 List<String> messages) throws Exception {
        Object presence = java.lang.reflect.Proxy.newProxyInstance(
                AnvilBackfill.class.getClassLoader(), new Class<?>[]{presenceType}, (p, m, a) -> false);
        Object translator = java.lang.reflect.Proxy.newProxyInstance(
                AnvilBackfill.class.getClassLoader(), new Class<?>[]{translatorType}, (p, m, a) -> {
                    String key = (String) a[0];
                    Object[] args = (Object[]) a[1];
                    return args == null || args.length == 0 ? key : key + Arrays.toString(args);
                });
        var ctor = AnvilBackfill.class.getDeclaredConstructor(
                java.util.function.LongSupplier.class, java.util.function.BooleanSupplier.class,
                java.util.function.IntSupplier.class, presenceType, samplerType,
                java.util.function.Supplier.class, java.util.function.Consumer.class, translatorType);
        ctor.setAccessible(true);
        return (AnvilBackfill) ctor.newInstance(
                (java.util.function.LongSupplier) () -> 1L,
                (java.util.function.BooleanSupplier) () -> true,
                (java.util.function.IntSupplier) () -> 16,
                presence, samplerProxy, flush,
                (java.util.function.Consumer<String>) messages::add, translator);
    }

    private static void verifyBackfillBackpressure(Path root) throws Exception {
        Class<?> presenceType = Class.forName("moe.liar.yangworldmap.terrain.AnvilBackfill$ChunkPresence");
        Class<?> samplerType = Class.forName("moe.liar.yangworldmap.terrain.AnvilBackfill$Sampler");
        Class<?> translatorType = Class.forName("moe.liar.yangworldmap.terrain.AnvilBackfill$Translator");
        Class<?> statusType = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$SampleStatus");
        Class<?> sampleResultType = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$SampleResult");
        Class<?> snapshotType = Class.forName("moe.liar.yangworldmap.terrain.ColumnScanner$Snapshot");
        var statusOf = method(sampleResultType, "of", statusType, boolean.class);
        Object okChanged = statusOf.invoke(null, enumConstant(statusType, "OK"), true);
        Object memFull = statusOf.invoke(null, enumConstant(statusType, "MEMORY_FULL"), false);
        Object retryEvicted = statusOf.invoke(null, enumConstant(statusType, "RETRY_EVICTED"), false);
        var sampleMethod = method(AnvilBackfill.class, "sampleWithBackpressure",
                snapshotType, net.minecraft.world.level.ChunkPos.class, String.class, String.class,
                long.class, java.util.concurrent.CompletableFuture.class);
        var pos = new net.minecraft.world.level.ChunkPos(0, 0);
        var job = new java.util.concurrent.CompletableFuture<Void>();

        // 1. MEMORY_FULL once + flush succeeds -> retry to OK with 0 errors and imported == 1.
        int[] calls = new int[1], flushes = new int[1];
        List<String> msgs = new ArrayList<>();
        Object sampler1 = java.lang.reflect.Proxy.newProxyInstance(
                AnvilBackfill.class.getClassLoader(), new Class<?>[]{samplerType},
                (p, m, a) -> calls[0]++ == 0 ? memFull : okChanged);
        AnvilBackfill bf1 = newTestBackfill(presenceType, samplerType, translatorType, sampler1, () -> {
            flushes[0]++;
            return new TerrainEngine.SaveResult(true, 0, "");
        }, msgs);
        try {
            Object out = sampleMethod.invoke(bf1, null, pos, "inst", "dim", 1L, job);
            check("OK".equals(out.toString()), "MEMORY_FULL followed by successful flush must retry to OK");
            check(calls[0] == 2 && flushes[0] == 1, "MEMORY_FULL must flush once and retry once");
            check(bf1.progress().imported() == 1 && bf1.progress().errors() == 0, "Recovered chunk increments imported without error");
            check((boolean) field(bf1, "dirtySinceFlush"), "Successful retry marks dirtySinceFlush");
        } finally { bf1.shutdown(); }

        // 2. RETRY_EVICTED once -> retry to OK with 0 errors.
        calls[0] = 0; flushes[0] = 0;
        Object sampler2 = java.lang.reflect.Proxy.newProxyInstance(
                AnvilBackfill.class.getClassLoader(), new Class<?>[]{samplerType},
                (p, m, a) -> calls[0]++ == 0 ? retryEvicted : okChanged);
        AnvilBackfill bf2 = newTestBackfill(presenceType, samplerType, translatorType, sampler2, () -> {
            flushes[0]++;
            return new TerrainEngine.SaveResult(true, 0, "");
        }, new ArrayList<>());
        try {
            Object out = sampleMethod.invoke(bf2, null, pos, "inst", "dim", 1L, job);
            check("OK".equals(out.toString()), "RETRY_EVICTED must retry to OK");
            check(calls[0] == 2 && flushes[0] == 0, "First RETRY_EVICTED retries immediately without flushing");
            check(bf2.progress().imported() == 1 && bf2.progress().errors() == 0, "Evicted retry imports cleanly");
        } finally { bf2.shutdown(); }

        // 3. Flush failure propagates IOException instead of churning through remaining chunks.
        Object sampler3 = java.lang.reflect.Proxy.newProxyInstance(
                AnvilBackfill.class.getClassLoader(), new Class<?>[]{samplerType}, (p, m, a) -> memFull);
        AnvilBackfill bf3 = newTestBackfill(presenceType, samplerType, translatorType, sampler3,
                () -> new TerrainEngine.SaveResult(false, 1, "disk full"), new ArrayList<>());
        try {
            boolean threwIo = false;
            try {
                sampleMethod.invoke(bf3, null, pos, "inst", "dim", 1L, job);
            } catch (java.lang.reflect.InvocationTargetException ex) {
                threwIo = ex.getCause() instanceof IOException && String.valueOf(ex.getCause().getMessage()).contains("disk full");
            }
            check(threwIo, "Failed flush during backfill must propagate IOException with disk error");
        } finally { bf3.shutdown(); }

        // 4. Persistent MEMORY_FULL stops after bounded retries and returns REGION_OVER_BUDGET.
        calls[0] = 0; flushes[0] = 0; msgs.clear();
        Object sampler4 = java.lang.reflect.Proxy.newProxyInstance(
                AnvilBackfill.class.getClassLoader(), new Class<?>[]{samplerType},
                (p, m, a) -> { calls[0]++; return memFull; });
        AnvilBackfill bf4 = newTestBackfill(presenceType, samplerType, translatorType, sampler4, () -> {
            flushes[0]++;
            return new TerrainEngine.SaveResult(true, 0, "");
        }, msgs);
        try {
            Object out = sampleMethod.invoke(bf4, null, pos, "inst", "dim", 1L, job);
            check("REGION_OVER_BUDGET".equals(out.toString()), "Persistent MEMORY_FULL returns REGION_OVER_BUDGET");
            check(calls[0] == 3 && flushes[0] == 2, "Persistent MEMORY_FULL bounds retries and flushes");
            check("memory_full".equals(bf4.lastMessage()), "Over-budget region reports memory_full message");
        } finally { bf4.shutdown(); }

        // 5. readChunk catches NbtException per chunk, propagates IllegalStateException & CancellationException.
        Object noopSampler = java.lang.reflect.Proxy.newProxyInstance(
                AnvilBackfill.class.getClassLoader(), new Class<?>[]{samplerType}, (p, m, a) -> okChanged);
        AnvilBackfill bf5 = newTestBackfill(presenceType, samplerType, translatorType, noopSampler,
                () -> new TerrainEngine.SaveResult(true, 0, ""), new ArrayList<>());
        try {
            check(bf5.readChunk(pos, () -> { throw new net.minecraft.nbt.NbtException("corrupt nbt"); }) == null
                    && bf5.progress().errors() == 1, "NbtException is counted as a per-chunk error and skipped");
            for (RuntimeException unexpected : List.of(new IllegalStateException("bug"), new java.util.concurrent.CancellationException())) {
                try {
                    bf5.readChunk(pos, () -> { throw unexpected; });
                    throw new AssertionError("Unexpected exception must propagate");
                } catch (RuntimeException ex) {
                    check(ex == unexpected, "Unexpected exception propagates unchanged");
                }
            }
            check(bf5.progress().errors() == 1, "Unexpected exceptions do not increment chunk errors");
        } finally { bf5.shutdown(); }

        // 6. workReserve scales down to 16 MiB at 64 MiB budget, flushBackfill clears BUDGET cooldowns only,
        //    benign pending dirtiness does not abort backfill, and samplingRegion pins against eviction.
        TerrainEngine engine = new TerrainEngine(root);
        try {
            engine.setCacheBudgets(64, 128);
            long reserve = (long) method(TerrainEngine.class, "workReserve").invoke(engine);
            check(reserve == (16L << 20), "64 MiB budget scales workReserve to 16 MiB (got " + reserve + ")");
            check(engine.activateResult("bf-inst", "test:dim").success(), "Activate engine for cooldown check");
            Class<?> keyType = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key");
            Class<?> availabilityType = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Availability");
            Class<?> stampType = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$AvailabilityStamp");
            Class<?> regionDataType = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$RegionData");
            Object budgetKey = construct(keyType, "bf-inst", "test:dim", -1, 16, 0, 0);
            Object failedKey = construct(keyType, "bf-inst", "test:dim", -1, 16, 1, 0);
            Object budgetStamp = construct(stampType, enumConstant(availabilityType, "BUDGET"), 1L);
            Object failedStamp = construct(stampType, enumConstant(availabilityType, "FAILED"), 2L);
            @SuppressWarnings("unchecked") Map<Object, Object> availMap = (Map<Object, Object>) field(engine, "availability");
            @SuppressWarnings("unchecked") Map<Object, Long> retryMap = (Map<Object, Long>) field(engine, "loadRetryAt");
            @SuppressWarnings("unchecked") Map<Object, Integer> failCountMap = (Map<Object, Integer>) field(engine, "loadFailures");
            @SuppressWarnings("unchecked") Map<Object, Object> regionsMap = (Map<Object, Object>) field(engine, "regions");
            @SuppressWarnings("unchecked") Set<Object> readOnlySet = (Set<Object>) field(engine, "readOnly");
            Object lock = field(engine, "lock");

            // Benign pending dirty region (skipped by saveAll without saveFailed) still counts as flushBackfill success.
            var regionCtor = regionDataType.getDeclaredConstructor();
            regionCtor.setAccessible(true);
            Object pendingDirty = regionCtor.newInstance();
            var dirtyField = regionDataType.getDeclaredField("dirty");
            dirtyField.setAccessible(true);
            dirtyField.setBoolean(pendingDirty, true);
            Object pendingKey = construct(keyType, "bf-inst", "test:dim", -1, 16, 2, 0);
            synchronized (lock) {
                regionsMap.put(pendingKey, pendingDirty);
                readOnlySet.add(pendingKey);
                availMap.put(budgetKey, budgetStamp);
                availMap.put(failedKey, failedStamp);
                retryMap.put(budgetKey, System.nanoTime() + 4_000_000_000L);
                retryMap.put(failedKey, System.nanoTime() + 4_000_000_000L);
                failCountMap.put(budgetKey, 3);
                failCountMap.put(failedKey, 2);
            }
            TerrainEngine.SaveResult flushed = (TerrainEngine.SaveResult) method(TerrainEngine.class, "flushBackfill").invoke(engine);
            check(flushed.success() && flushed.pendingRegions() == 1,
                    "flushBackfill succeeds when pending dirty region has no disk failure");
            check(!retryMap.containsKey(budgetKey) && !failCountMap.containsKey(budgetKey),
                    "flushBackfill clears BUDGET cooldown entries even with benign pending dirtiness");
            check(retryMap.containsKey(failedKey) && failCountMap.containsKey(failedKey),
                    "flushBackfill preserves FAILED cooldown entries");
            synchronized (lock) {
                readOnlySet.remove(pendingKey);
                regionsMap.remove(pendingKey);
            }

            // samplingRegion pins an unleased clean region against evictRegions(0L).
            Object pinKey = construct(keyType, "bf-inst", "test:dim", -1, 16, 3, 0);
            Object cleanRegion = regionCtor.newInstance();
            var samplingField = TerrainEngine.class.getDeclaredField("samplingRegion");
            samplingField.setAccessible(true);
            var evictMethod = method(TerrainEngine.class, "evictRegions", long.class);
            synchronized (lock) {
                regionsMap.put(pinKey, cleanRegion);
                samplingField.set(engine, pinKey);
                evictMethod.invoke(engine, 0L);
                check(regionsMap.containsKey(pinKey), "samplingRegion pins clean region against eviction");
                samplingField.set(engine, null);
                evictMethod.invoke(engine, 0L);
                check(!regionsMap.containsKey(pinKey), "Clearing samplingRegion allows eviction");
            }
        } finally { engine.close(); }
    }

    private static void verifyCoarseLodStreaming(Path root) throws Exception {
        String owner = "lod-inst", dim = "test:coarse_lod";
        Path dir = root.resolve("terrain").resolve(hash(owner)).resolve(hash(dim)).resolve("surface");
        Files.createDirectories(dir);
        int chunksPerRegion = 256; // ~557 KiB per compact SoA region; 4 regions ~= 2.23 MiB > pressure headroom.
        for (int rz = 0; rz <= 1; rz++) {
            for (int rx = 0; rx <= 1; rx++) {
                Path file = dir.resolve(rx + "_" + rz + ".ywm");
                int baseX = rx * 512, baseZ = rz * 512;
                int rgb = 0x506070 + (rx * 0x200000) + (rz * 0x002000);
                try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
                    out.writeInt(0x59574d54); out.writeInt(2);
                    try (var data = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(out)))) {
                        data.writeInt(3);
                        for (String value : List.of("minecraft:stone", "minecraft:plains", "stone-state")) data.writeUTF(value);
                        data.writeInt(chunksPerRegion * 256);
                        for (int ci = 0; ci < chunksPerRegion; ci++) {
                            int cx = ci % 32, cz = ci / 32;
                            for (int lz = 0; lz < 16; lz++) for (int lx = 0; lx < 16; lx++) {
                                data.writeInt(baseX + cx * 16 + lx);
                                data.writeInt(baseZ + cz * 16 + lz);
                                data.writeInt(64);
                                data.writeInt(0); data.writeInt(0); // block, biome
                                data.writeInt(0); data.writeInt(15); data.writeLong(100L); data.writeInt(0);
                                data.writeInt(rgb); data.writeInt(0x334455); data.writeInt(rgb);
                                data.writeInt(2); data.writeInt(0xffffff); data.writeInt(0);
                            }
                        }
                    }
                }
            }
        }
        TerrainEngine engine = new TerrainEngine(root);
        Object pressure = new Object();
        try {
            engine.setCacheBudgets(64, 128);
            check(engine.activateResult(owner, dim).success(), "Activate engine for coarse LOD streaming check");
            long free = moe.liar.yangworldmap.cache.CpuBudget.limitBytes() - moe.liar.yangworldmap.cache.CpuBudget.usedBytes();
            long headroom = 2_000_000L; // Allows streaming 1 region + 2 neighbours (~1.67 MiB), forbids keeping all 4 resident (~2.23 MiB).
            check(free > headroom && moe.liar.yangworldmap.cache.CpuBudget.reserve(pressure, free - headroom, null),
                    "Create tight CPU budget for coarse LOD streaming");
            long evictionsBefore = engine.renderDiagnostics().evictionCount();
            var view = new TerrainEngine.ViewRequest("vanilla", "color", true, false, false);
            var tileKeyType = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$TileKey");
            Object lod1Key = construct(tileKeyType, dim, -1, 1, 0, 0, view);
            Object flat = field(engine, "flatTiles");
            method(flat.getClass(), "requestTile", tileKeyType, TerrainEngine.ViewRequest.class, long.class)
                    .invoke(flat, lod1Key, view, 0L);
            ((java.util.concurrent.ExecutorService) field(engine, "worker")).submit(() -> {}).get();
            Queue<?> ready = (Queue<?>) field(flat, "readyTiles");
            Object tile = ready.poll();
            check(tile != null && (boolean) field(tile, "any"), "Coarse lod=1 tile completes under tight CPU budget");
            int[] pixels = (int[]) field(tile, "pixels");
            for (int qz = 0; qz <= 1; qz++) for (int qx = 0; qx <= 1; qx++) {
                int p = pixels[(qz * 256) * 512 + (qx * 256)];
                check((p >>> 24) != 0, "Coarse lod=1 quadrant (" + qx + "," + qz + ") rendered under budget pressure");
            }
            check(engine.renderDiagnostics().evictionCount() > evictionsBefore,
                    "Coarse lod=1 streaming evicted finished regions to fit remaining ones");
            check(field(engine, "pinnedTileRegion") == null
                    && field(engine, "pinnedTileNorth") == null
                    && field(engine, "pinnedTileWest") == null,
                    "Tile streaming pins are cleared after requestTile finishes");
        } finally {
            moe.liar.yangworldmap.cache.CpuBudget.release(pressure);
            engine.close();
        }
    }

    private static void verifyAtomicFilesHelpers(Path root) throws Exception {
        Path nestedDir = root.resolve("a").resolve("b");
        Path tmp1 = moe.liar.yangworldmap.core.AtomicFiles.createTempFile(nestedDir, "t-", ".tmp");
        check(Files.exists(tmp1) && Files.isDirectory(nestedDir), "createTempFile must create missing parent directories");
        Files.writeString(tmp1, "hello");

        Path dest1 = root.resolve("x").resolve("y").resolve("out.bin");
        moe.liar.yangworldmap.core.AtomicFiles.atomicMoveEnsuringParent(tmp1, dest1, true);
        check(Files.exists(dest1) && Files.readString(dest1).equals("hello") && !Files.exists(tmp1),
                "atomicMoveEnsuringParent must create missing destination parent and move file");

        // Second call when both directories already exist.
        Path tmp2 = moe.liar.yangworldmap.core.AtomicFiles.createTempFile(nestedDir, "t-", ".tmp");
        Files.writeString(tmp2, "world");
        moe.liar.yangworldmap.core.AtomicFiles.atomicMoveEnsuringParent(tmp2, dest1, true);
        check(Files.readString(dest1).equals("world") && !Files.exists(tmp2),
                "atomicMoveEnsuringParent must replace existing destination");

        // Missing source must propagate NoSuchFileException without creating a missing destination parent.
        Path missingParent = root.resolve("missing-parent");
        boolean missingThrown = false;
        try {
            moe.liar.yangworldmap.core.AtomicFiles.atomicMoveEnsuringParent(
                    root.resolve("does-not-exist.tmp"), missingParent.resolve("nope.bin"), true);
        } catch (NoSuchFileException expected) {
            missingThrown = true;
        }
        check(missingThrown, "atomicMoveEnsuringParent must rethrow NoSuchFileException when source is missing");
        check(!Files.exists(missingParent), "atomicMoveEnsuringParent must not create destination parent when source is missing");
    }
    @SuppressWarnings("unchecked")
    private static void cacheOptimizationChecks(Path root, Path fixture) throws Exception {
        Class<?> colsType = Class.forName("moe.liar.yangworldmap.terrain.RegionColumns");
        var colsCtor = colsType.getDeclaredConstructor(); colsCtor.setAccessible(true);
        Object cols = colsCtor.newInstance();
        Class<?> colType = Class.forName("moe.liar.yangworldmap.terrain.MapColumn");
        var colCtor = colType.getDeclaredConstructor(int.class, int.class, int.class, String.class, String.class,
                int.class, int.class, long.class, int.class, String.class, int.class, int.class, int.class, String.class, int.class, int.class);
        colCtor.setAccessible(true);
        var put = method(colsType, "put", int.class, colType);
        var remove = method(colsType, "remove", int.class);
        var summaryMethod = method(colsType, "summary", long.class);
        var valuesMethod = method(colsType, "values");
        Object c1 = colCtor.newInstance(0, 0, -50, "minecraft:stone", "minecraft:plains", 0, 15, 100L, 0xff112233, "minecraft:stone", 0x112233, 0x334455, 0x112233, "stone", 0xffffff, 0);
        Object c2 = colCtor.newInstance(16, 0, 200, "minecraft:dirt", "minecraft:plains", 0, 15, 9000L, 0xff223344, "minecraft:dirt", 0x223344, 0x334455, 0x223344, "dirt", 0xffffff, 0);
        Object c3 = colCtor.newInstance(32, 32, 64, "minecraft:oak_planks", "minecraft:forest", 0, 10, 500L, 0xff334455, "minecraft:oak_planks", 0x334455, 0x334455, 0x334455, "planks", 0xffffff, 0);
        put.invoke(cols, 0, c1);
        put.invoke(cols, 16, c2);
        put.invoke(cols, 32 * 512 + 32, c3);
        int paletteBefore = ((Map<?, ?>) field(cols, "palette")).size();
        put.invoke(cols, 16, colCtor.newInstance(16, 0, 200, "minecraft:dirt", "minecraft:plains", 0, 15, 9000L, 0xff223344, "minecraft:dirt", 0x223344, 0x334455, 0x223344, "dirt", 0xffffff, 0));
        check(((Map<?, ?>) field(cols, "palette")).size() == paletteBefore, "In-place update with identical strings preserves palette size");
        Object s1 = summaryMethod.invoke(cols, 7L);
        check((int) field(s1, "min") == -50 && (int) field(s1, "max") == 200 && (long) field(s1, "last") == 9000L && (int) field(s1, "count") == 3,
                "Incremental RegionColumns summary tracks extremes on put");
        remove.invoke(cols, 0);
        Object s2 = summaryMethod.invoke(cols, 8L);
        check((int) field(s2, "min") == 64 && (int) field(s2, "max") == 200 && (long) field(s2, "last") == 9000L && (int) field(s2, "count") == 2,
                "RegionColumns summary recomputes accurately after removing an extreme");
        // Retracting max extreme in chunk (1,0) while chunk (2,2) stays intact must recompute per-chunk summary cleanly.
        put.invoke(cols, 16, colCtor.newInstance(16, 0, 80, "minecraft:dirt", "minecraft:plains", 0, 15, 200L, 0xff223344, "minecraft:dirt", 0x223344, 0x334455, 0x223344, "dirt", 0xffffff, 0));
        Object s3 = summaryMethod.invoke(cols, 9L);
        check((int) field(s3, "min") == 64 && (int) field(s3, "max") == 80 && (long) field(s3, "last") == 500L && (int) field(s3, "count") == 2,
                "Per-chunk RegionColumns summary recomputes accurately after retracting an extreme in place");
        Collection<?> iterValues = (Collection<?>) valuesMethod.invoke(cols);
        check(iterValues.size() == 2 && iterValues.stream().count() == 2, "Sparse RegionColumns iterator visits exact populated entries");

        String owner = "cache-opt", dim = "test:cache_opt";
        Path region = root.resolve("terrain").resolve(hash(owner)).resolve(hash(dim)).resolve("surface/-1_0.ywm");
        Files.createDirectories(region.getParent());
        Files.copy(fixture, region);
        try (TerrainEngine engine = new TerrainEngine(root)) {
            engine.activate(owner, dim);
            var worker = (java.util.concurrent.ExecutorService) field(engine, "worker");
            var tileKeyType = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$TileKey");
            Object flat = field(engine, "flatTiles");
            Class<?> flatType = flat.getClass();
            var requestTile = method(flatType, "requestTile", tileKeyType, long.class);
            var tileStamp = method(TerrainEngine.class, "tileStamp", tileKeyType);
            Queue<Object> readyTiles = (Queue<Object>) field(flat, "readyTiles");
            for (int dz = 0; dz < 2; dz++) for (int dx = -2; dx < 0; dx++) {
                Object childKey = construct(tileKeyType, dim, -1, 0, dx, dz, MAP_COLORS);
                long stamp = (long) tileStamp.invoke(engine, childKey);
                requestTile.invoke(flat, childKey, stamp);
            }
            worker.submit(() -> {}).get();
            engine.flushResult();
            readyTiles.clear();
            ((Map<?, ?>) field(engine, "regions")).clear();
            Files.deleteIfExists(region);
            Object parentKey = construct(tileKeyType, dim, -1, 1, -1, 0, MAP_COLORS);
            long parentStamp = (long) tileStamp.invoke(engine, parentKey);
            requestTile.invoke(flat, parentKey, parentStamp);
            worker.submit(() -> {}).get();
            check(((Map<?, ?>) field(engine, "regions")).isEmpty(), "LOD > 0 tile downsamples from cached LOD 0 pixels without reloading regions");
            boolean foundDownsampled = false;
            for (Object tp : readyTiles) {
                if (field(tp, "key").equals(parentKey) && (boolean) field(tp, "any")) foundDownsampled = true;
            }
            check(foundDownsampled, "LOD > 0 downsampling produces non-empty ready tile pixels");

            readyTiles.clear();
            Object pinnedKey = construct(tileKeyType, dim, -1, 0, 10, 10, MAP_COLORS);
            Object unpinnedEmptyKey = construct(tileKeyType, dim, -1, 0, 11, 10, MAP_COLORS);
            Class<?> texEntryType = Class.forName("moe.liar.yangworldmap.terrain.FlatTilePipeline$TextureEntry");
            var texCtor = texEntryType.getDeclaredConstructor(net.minecraft.resources.Identifier.class, long.class, long.class,
                    moe.liar.yangworldmap.client.platform.DynamicMapTexture.class, Object.class);
            texCtor.setAccessible(true);
            var pinnedEntry = texCtor.newInstance(net.minecraft.resources.Identifier.fromNamespaceAndPath("yangworldmap", "test_pinned"), 1L, 1L, null, new Object());
            var pinsField = texEntryType.getDeclaredField("pins"); pinsField.setAccessible(true); pinsField.setInt(pinnedEntry, 1);
            ((Map<Object, Object>) field(flat, "textures")).put(pinnedKey, pinnedEntry);
            Object src1 = tileSource(engine, "flat", dim, "pinned");
            Object src2 = tileSource(engine, "flat", dim, "empty");
            Class<?> tilePixelsType = Class.forName("moe.liar.yangworldmap.terrain.FlatTilePipeline$TilePixels");
            long gen = ((java.util.concurrent.atomic.AtomicLong) field(engine, "generation")).get();
            readyTiles.add(construct(tilePixelsType, pinnedKey, new int[512 * 512], 1L, gen, true, false, src1, false, -1, null));
            long emptyStamp = (long) tileStamp.invoke(engine, unpinnedEmptyKey);
            readyTiles.add(construct(tilePixelsType, unpinnedEmptyKey, new int[0], emptyStamp, gen, false, false, src2, false, -1, null));
            method(flatType, "uploadReady").invoke(flat);
            check(((Map<?, ?>) field(flat, "emptyTiles")).containsKey(unpinnedEmptyKey), "uploadReady defers pinned tile instead of blocking later tiles");
            check(readyTiles.size() == 1 && field(readyTiles.peek(), "key").equals(pinnedKey), "uploadReady retains skipped pinned tile for retry");
            ((Map<?, ?>) field(flat, "textures")).clear();

            // Verify stale background .tile writes abort when region stamp advances before ioWorker drains.
            var staleKey = construct(tileKeyType, dim, -1, 0, -1, 0, MAP_COLORS);
            long staleStamp = (long) tileStamp.invoke(engine, staleKey);
            var staleSource = tileSource(engine, "flat", dim, "stale-check");
            Files.deleteIfExists(staleSource.file());
            var ioWorker = (java.util.concurrent.ExecutorService) field(engine, "ioWorker");
            var ioHold = new java.util.concurrent.CountDownLatch(1);
            var ioEntered = new java.util.concurrent.CountDownLatch(1);
            ioWorker.submit(() -> { ioEntered.countDown(); try { ioHold.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); } });
            check(ioEntered.await(5, java.util.concurrent.TimeUnit.SECONDS), "Hold ioWorker before queueing tile write");
            try {
                var queueWrite = method(flatType, "queueRenderTileWrite", tileKeyType, long.class, TerrainEngine.TileSource.class, int[].class, boolean.class);
                queueWrite.invoke(flat, staleKey, staleStamp, staleSource, new int[512 * 512], true);
                method(TerrainEngine.class, "touchTiles", Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key"))
                        .invoke(engine, construct(Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key"), owner, dim, -1, 16, -1, 0));
            } finally { ioHold.countDown(); }
            engine.flushResult();
            check(!Files.exists(staleSource.file()), "Touched tile must not persist stale pixels onto disk with a newer region stamp");

            // Verify flatPixels stays bounded by its dynamic budget-based entry cap.
            var cacheFlat = method(flatType, "cacheFlatTile", tileKeyType, long.class, long.class, long.class, int.class, int[].class, boolean.class, boolean.class, long[].class);
            long epoch = engine.terrainEpoch();
            long budgetBytes = (long) field(engine, "cpuBudget");
            int expectedCap = (int) Math.max(16, Math.min(256, budgetBytes / (4L * 512 * 512 * 4L)));
            int[] dummyPixels = new int[512 * 512];
            for (int i = 0; i < expectedCap + 8; i++) {
                var k = construct(tileKeyType, dim, -1, 0, 100 + i, 0, MAP_COLORS);
                cacheFlat.invoke(flat, k, 1L, epoch, 0L, -1, dummyPixels, true, false, null);
            }
            var flatPixels = (moe.liar.yangworldmap.cache.CpuBudget.Pixels<?>) field(flat, "flatPixels");
            check(flatPixels.size() <= expectedCap, "flatPixels cache enforces bounded entry cap (" + flatPixels.size() + " <= " + expectedCap + ")");
        }
        verifyBlockColorLightingAndOverlays();
        verifyColumnScannerHelpers();
        verifyIncrementalSubTileRecolor(root.resolve("subtile-check"), fixture);
        verifyDynamicLightingCacheReuse(root.resolve("lighting-cache-check"), fixture);
        verifyExportOverlaysAndBounds(root.resolve("export-overlays-check"), fixture);
        String cOwner = "chunk-ops", cDim = "test:chunk_ops";
        Path cRoot = root.resolve("chunk-ops");
        Path cRegion = cRoot.resolve("terrain").resolve(hash(cOwner)).resolve(hash(cDim)).resolve("surface/-1_0.ywm");
        Files.createDirectories(cRegion.getParent());
        Files.copy(fixture, cRegion);
        try (TerrainEngine engine = new TerrainEngine(cRoot)) {
            engine.activate(cOwner, cDim);
            // Fixture contains (-1, 0) in chunk (-1, 0); seed a neighbouring column in chunk (-2, 0).
            engine.column(cDim, -1, -1, 0);
            engine.flushResult();
            var regionKey = construct(Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key"), cOwner, cDim, -1, 16, -1, 0);
            var regionMap = (Map<Object, Object>) field(engine, "regions");
            Object rd = regionMap.get(regionKey);
            var rdCols = field(rd, "columns");
            var idx = method(TerrainEngine.class, "index", int.class, int.class);
            var neighborCol = colCtor.newInstance(-17, 0, 70, "minecraft:stone", "minecraft:plains", 0, 15, 100L, 0xff112233, "minecraft:stone", 0x112233, 0x334455, 0x112233, "stone", 0xffffff, 0);
            put.invoke(rdCols, (int) idx.invoke(null, -17, 0), neighborCol);
            var dirtyField = rd.getClass().getDeclaredField("dirty"); dirtyField.setAccessible(true); dirtyField.setBoolean(rd, true);
            engine.flushResult();
            int queued = engine.refreshChunks(cDim, -1, -1, 0, -1, 0);
            check(queued == 0, "refreshChunks returns 0 when chunk is not loaded in client world");
            long revBefore = engine.dataRevision();
            int cleared = engine.clearChunks(cDim, -1, -1, 0, -1, 0).get();
            check(cleared == 1, "clearChunks removes the targeted chunk (" + cleared + ")");
            check(engine.dataRevision() > revBefore, "clearChunks advances terrain revision");
            check(engine.column(cDim, -1, -1, 0) == null, "cleared chunk column is absent immediately");
            check(engine.column(cDim, -1, -17, 0) != null, "neighbouring chunk in the same region remains intact");
            engine.flushResult();
        }
        try (TerrainEngine engine = new TerrainEngine(cRoot)) {
            engine.activate(cOwner, cDim);
            engine.column(cDim, -1, -17, 0);
            engine.flushResult();
            check(engine.column(cDim, -1, -1, 0) == null && engine.column(cDim, -1, -17, 0) != null,
                    "partial chunk clear persists across cold restart");
        }
    }
    private static void verifyBlockColorLightingAndOverlays() throws Exception {
        Class<?> bcType = Class.forName("moe.liar.yangworldmap.terrain.BlockColors");
        var bcCtor = bcType.getDeclaredConstructor(); bcCtor.setAccessible(true);
        Object bc = bcCtor.newInstance();
        Class<?> colType = Class.forName("moe.liar.yangworldmap.terrain.MapColumn");
        var colCtor = colType.getDeclaredConstructor(int.class, int.class, int.class, String.class, String.class,
                int.class, int.class, long.class, int.class, String.class, int.class, int.class, int.class, String.class, int.class, int.class);
        colCtor.setAccessible(true);
        Class<?> neighborsType = Class.forName("moe.liar.yangworldmap.terrain.BlockColors$Neighbors");
        Object noNeighbors = java.lang.reflect.Proxy.newProxyInstance(bcType.getClassLoader(), new Class<?>[]{neighborsType}, (proxy, m, args) -> null);
        var colorMethod = bcType.getDeclaredMethod("color", colType, int.class, int.class, TerrainEngine.ViewRequest.class, neighborsType);
        colorMethod.setAccessible(true);

        Object darkCol = colCtor.newInstance(0, 0, 64, "minecraft:stone", "minecraft:plains", 0, 0, 1L, 0xff808080, "minecraft:stone", 0x808080, 0x334455, 0x808080, "stone", 0xffffff, 0);
        Object litCol = colCtor.newInstance(0, 0, 64, "minecraft:stone", "minecraft:plains", 0, 15, 1L, 0xff808080, "minecraft:stone", 0x808080, 0x334455, 0x808080, "stone", 0xffffff, 0);
        var dayReq = new TerrainEngine.ViewRequest("map", "color", false, false, false, false, 15);
        var nightReq = new TerrainEngine.ViewRequest("map", "color", false, false, false, false, 4);
        int dayDark = (int) colorMethod.invoke(bc, darkCol, -1, 16, dayReq, noNeighbors);
        int nightDark = (int) colorMethod.invoke(bc, darkCol, -1, 16, nightReq, noNeighbors);
        int nightLit = (int) colorMethod.invoke(bc, litCol, -1, 16, nightReq, noNeighbors);
        check((dayDark & 255) > (nightDark & 255), "Night skylight darkens unlit terrain");
        check((nightLit & 255) > (nightDark & 255) && ((nightLit >> 16) & 255) > (nightLit & 255),
                "Block light keeps torches warm and bright at night");

        Object overlayCol = colCtor.newInstance(0, 0, 64, "minecraft:red_stained_glass", "minecraft:plains", -50, 15, 1L, 0xff808080, "minecraft:stone", 0x808080, 0xff0000, 0x808080, "stone", 0xffffff, 0);
        int tinted = (int) colorMethod.invoke(bc, overlayCol, -1, 16, MAP_COLORS, noNeighbors);
        check(((tinted >> 16) & 255) > ((tinted >> 8) & 255) && ((tinted >> 16) & 255) > (tinted & 255),
                "Negative waterDepth blends translucent overlay color onto surface");

        Object shallowCave = colCtor.newInstance(0, 0, 64, "minecraft:stone", "minecraft:plains", 0, 15, 1L, 0xff808080, "minecraft:stone", 0x808080, 0x334455, 0x808080, "stone", 0xffffff, 0);
        Object deepCave = colCtor.newInstance(0, 0, 49, "minecraft:stone", "minecraft:plains", 0, 15, 1L, 0xff808080, "minecraft:stone", 0x808080, 0x334455, 0x808080, "stone", 0xffffff, 15);
        int shallowRgb = (int) colorMethod.invoke(bc, shallowCave, 0, 16, MAP_COLORS, noNeighbors);
        int deepRgb = (int) colorMethod.invoke(bc, deepCave, 0, 16, MAP_COLORS, noNeighbors);
        check(((shallowRgb >> 16) & 255) > ((deepRgb >> 16) & 255), "Deeper cave columns attenuate smoothly");

        Object deepUnlitCave = colCtor.newInstance(0, 0, 49, "minecraft:stone", "minecraft:plains", 0, 0, 1L, 0xff808080, "minecraft:stone", 0x808080, 0x334455, 0x808080, "stone", 0xffffff, 15);
        int deepCaveDark = (int) colorMethod.invoke(bc, deepUnlitCave, 0, 16, dayReq, noNeighbors);
        int deepCaveLit = (int) colorMethod.invoke(bc, deepCave, 0, 16, dayReq, noNeighbors);
        check((deepCaveDark & 255) >= 30, "Deep unlit cave stays legible when lighting is enabled (" + (deepCaveDark & 255) + ")");
        check(((deepCaveLit >> 16) & 255) > ((deepCaveDark >> 16) & 255) && ((deepCaveLit >> 16) & 255) > (deepCaveLit & 255),
                "Cave block light stays noticeably brighter and warmer than unlit cave");
    }
    private static void verifyColumnScannerHelpers() throws Exception {
        Class<?> csType = Class.forName("moe.liar.yangworldmap.terrain.ColumnScanner");
        var ceilingBound = method(csType, "ceilingTopBound", int.class, int.class, boolean.class, int.class);
        var isCeilingY = method(csType, "isCeilingBedrockY", int.class, int.class, boolean.class, int.class, int.class);
        var composite = method(csType, "compositeOverlay", int.class, double.class, int.class, double.class, double.class);
        var blend = method(csType, "blendRgb", int.class, int.class, double.class);

        check((int) ceilingBound.invoke(null, 0, 255, true, 128) == 127,
                "Nether ceiling upper bound uses logicalHeight 128 instead of section top 255");
        check((boolean) isCeilingY.invoke(null, 0, 255, true, 128, 127)
                && (boolean) isCeilingY.invoke(null, 0, 255, true, 128, 123),
                "Vanilla Nether bedrock roof (Y=123..127) triggers ceiling penetration");
        check(!(boolean) isCeilingY.invoke(null, 0, 255, true, 128, 122)
                && !(boolean) isCeilingY.invoke(null, 0, 255, true, 128, 128)
                && !(boolean) isCeilingY.invoke(null, 0, 255, true, 128, 255),
                "Blocks outside the Nether roof band do not trigger ceiling penetration");
        check(!(boolean) isCeilingY.invoke(null, -64, 319, false, 384, 319),
                "Dimensions without ceiling never trigger bedrock roof penetration");

        int mixed = (int) composite.invoke(null, 0xff0000, 0.5, 0x0000ff, 0.25, 0.75);
        check(((mixed >> 16) & 255) > (mixed & 255) && (mixed & 255) > 0,
                "Multi-layer overlay compositing blends weighted RGB channels");
        int blended = (int) blend.invoke(null, 0x000000, 0xffffff, 0.5);
        check((blended & 255) >= 127 && (blended & 255) <= 128, "Linear RGB blend computes midpoint cleanly");

        verifyExtractSpans(csType);
    }

    @SuppressWarnings("unchecked")
    private static void verifyExtractSpans(Class<?> csType) throws Exception {
        Class<?> probeType = Class.forName("moe.liar.yangworldmap.terrain.ColumnScanner$ProbeCell");
        var probeCtor = probeType.getDeclaredConstructor(boolean.class, boolean.class, boolean.class, Object.class, java.util.function.Supplier.class);
        probeCtor.setAccessible(true);
        var extract = method(csType, "extractSpans", int.class, int.class, probeType,
                java.util.function.IntFunction.class, java.util.function.IntPredicate.class);

        int[] templateCalls = new int[1];
        java.util.function.BiFunction<String, Integer, Object> solidCell = (name, y) -> {
            try {
                boolean water = name.equals("minecraft:water");
                boolean occludes = !water && !name.endsWith("_leaves");
                int color = switch (name) {
                    case "minecraft:oak_leaves" -> 0x2d8a2d;
                    case "minecraft:oak_log" -> 0x6b4c2a;
                    case "minecraft:grass_block" -> 0x4ca64c;
                    case "minecraft:dirt" -> 0x8b5a2b;
                    case "minecraft:stone" -> 0x808080;
                    case "minecraft:oak_planks" -> 0xa0703a;
                    case "minecraft:water" -> 0x3366cc;
                    default -> 0x777777;
                };
                java.util.function.Supplier<moe.liar.yangworldmap.terrain.MapColumn.Span> lazy = () -> {
                    templateCalls[0]++;
                    return new moe.liar.yangworldmap.terrain.MapColumn.Span(
                            y, y, name, name, color, color, 0xffffff, water ? 4 : 0, water ? 0x3366cc : 0, water, 0xff000000 | color);
                };
                return probeCtor.newInstance(true, occludes, water, name, lazy);
            } catch (Exception e) { throw new RuntimeException(e); }
        };
        Object air = probeCtor.newInstance(false, false, false, null, null);

        // 1. Flat plains: collapses to empty List.of() and never invokes template builder for buried dirt.
        templateCalls[0] = 0;
        Map<Integer, Object> flat = Map.of(64, solidCell.apply("minecraft:grass_block", 64), 63, solidCell.apply("minecraft:dirt", 63));
        var flatSpans = (List<moe.liar.yangworldmap.terrain.MapColumn.Span>) extract.invoke(null, 64, 16, flat.get(64),
                (java.util.function.IntFunction<Object>) y -> flat.getOrDefault(y, air),
                (java.util.function.IntPredicate) y -> y >= 64);
        check(flatSpans.isEmpty(), "Flat plains collapses to empty spans list");
        check(templateCalls[0] == 1, "Flat plains constructs only top template, skipping buried dirt (calls=" + templateCalls[0] + ")");

        // 2. Tree canopy edge: leaves [72..70], air [69..65], grass [64], buried dirt [63]
        templateCalls[0] = 0;
        Map<Integer, Object> edge = new HashMap<>();
        for (int y = 70; y <= 72; y++) edge.put(y, solidCell.apply("minecraft:oak_leaves", y));
        edge.put(64, solidCell.apply("minecraft:grass_block", 64));
        edge.put(63, solidCell.apply("minecraft:dirt", 63));
        var edgeSpans = (List<moe.liar.yangworldmap.terrain.MapColumn.Span>) extract.invoke(null, 72, 24, edge.get(72),
                (java.util.function.IntFunction<Object>) y -> edge.getOrDefault(y, air),
                (java.util.function.IntPredicate) y -> y >= 64);
        check(templateCalls[0] == 2, "Tree canopy edge constructs templates only for span starts (calls=" + templateCalls[0] + ")");
        check(edgeSpans.size() == 2
                        && edgeSpans.get(0).topY() == 72 && edgeSpans.get(0).bottomY() == 70 && !edgeSpans.get(0).grounded()
                        && edgeSpans.get(0).block().equals("minecraft:oak_leaves")
                        && edgeSpans.get(1).topY() == 64 && edgeSpans.get(1).bottomY() == 64 && edgeSpans.get(1).grounded()
                        && edgeSpans.get(1).block().equals("minecraft:grass_block"),
                "Tree canopy edge extracts floating leaves [72..70] and grounded grass [64]: " + edgeSpans);

        // 3. Tree trunk center: leaves [73..70], exposed oak_log [69..65], buried dirt [64]
        Map<Integer, Object> trunk = new HashMap<>();
        for (int y = 70; y <= 73; y++) trunk.put(y, solidCell.apply("minecraft:oak_leaves", y));
        for (int y = 65; y <= 69; y++) trunk.put(y, solidCell.apply("minecraft:oak_log", y));
        trunk.put(64, solidCell.apply("minecraft:dirt", 64));
        var trunkSpans = (List<moe.liar.yangworldmap.terrain.MapColumn.Span>) extract.invoke(null, 73, 25, trunk.get(73),
                (java.util.function.IntFunction<Object>) y -> trunk.getOrDefault(y, air),
                (java.util.function.IntPredicate) y -> y >= 65);
        check(trunkSpans.size() == 2
                        && trunkSpans.get(0).topY() == 73 && trunkSpans.get(0).bottomY() == 70 && !trunkSpans.get(0).grounded()
                        && trunkSpans.get(1).topY() == 69 && trunkSpans.get(1).bottomY() == 65 && trunkSpans.get(1).grounded()
                        && trunkSpans.get(1).block().equals("minecraft:oak_log"),
                "Tree trunk center extracts floating leaves [73..70] and grounded oak_log [69..65]: " + trunkSpans);

        // 4. Canopy over water: leaves [72..70], air [69..63], water [62]
        Map<Integer, Object> overWater = new HashMap<>();
        for (int y = 70; y <= 72; y++) overWater.put(y, solidCell.apply("minecraft:oak_leaves", y));
        overWater.put(62, solidCell.apply("minecraft:water", 62));
        var waterSpans = (List<moe.liar.yangworldmap.terrain.MapColumn.Span>) extract.invoke(null, 72, 24, overWater.get(72),
                (java.util.function.IntFunction<Object>) y -> overWater.getOrDefault(y, air),
                (java.util.function.IntPredicate) y -> true);
        check(waterSpans.size() == 2
                        && waterSpans.get(0).topY() == 72 && waterSpans.get(0).bottomY() == 70 && !waterSpans.get(0).grounded()
                        && waterSpans.get(1).topY() == 62 && waterSpans.get(1).bottomY() == 62 && waterSpans.get(1).grounded()
                        && waterSpans.get(1).waterDepth() == 4,
                "Canopy over water extracts floating leaves and grounded water span: " + waterSpans);

        // 5. Multi-material cliff: grass [72], dirt [71..69], stone [68..65], buried stone [64]
        Map<Integer, Object> cliff = new HashMap<>();
        cliff.put(72, solidCell.apply("minecraft:grass_block", 72));
        for (int y = 69; y <= 71; y++) cliff.put(y, solidCell.apply("minecraft:dirt", y));
        for (int y = 64; y <= 68; y++) cliff.put(y, solidCell.apply("minecraft:stone", y));
        var cliffSpans = (List<moe.liar.yangworldmap.terrain.MapColumn.Span>) extract.invoke(null, 72, 24, cliff.get(72),
                (java.util.function.IntFunction<Object>) y -> cliff.getOrDefault(y, air),
                (java.util.function.IntPredicate) y -> y >= 65);
        check(cliffSpans.size() == 3
                        && cliffSpans.get(0).block().equals("minecraft:grass_block") && cliffSpans.get(0).topY() == 72 && cliffSpans.get(0).bottomY() == 72
                        && cliffSpans.get(1).block().equals("minecraft:dirt") && cliffSpans.get(1).topY() == 71 && cliffSpans.get(1).bottomY() == 69
                        && cliffSpans.get(2).block().equals("minecraft:stone") && cliffSpans.get(2).topY() == 68 && cliffSpans.get(2).bottomY() == 65 && cliffSpans.get(2).grounded(),
                "Multi-material cliff extracts grass, dirt, and grounded stone spans: " + cliffSpans);

        // 6. Skybridge over void: planks [75], air to minScanY
        Map<Integer, Object> bridge = Map.of(75, solidCell.apply("minecraft:oak_planks", 75));
        var bridgeSpans = (List<moe.liar.yangworldmap.terrain.MapColumn.Span>) extract.invoke(null, 75, 27, bridge.get(75),
                (java.util.function.IntFunction<Object>) y -> bridge.getOrDefault(y, air),
                (java.util.function.IntPredicate) y -> true);
        check(bridgeSpans.size() == 1
                        && bridgeSpans.get(0).topY() == 75 && bridgeSpans.get(0).bottomY() == 75
                        && !bridgeSpans.get(0).grounded(),
                "Skybridge over void remains a single floating span: " + bridgeSpans);
    }

    @SuppressWarnings("unchecked")
    private static void verifyMultiSpanPersistenceAndColoring(Path root, Path legacyV2Fixture) throws Exception {
        Class<?> tfType = Class.forName("moe.liar.yangworldmap.terrain.TerrainFiles");
        Class<?> colsType = Class.forName("moe.liar.yangworldmap.terrain.RegionColumns");
        Class<?> gateType = Class.forName("moe.liar.yangworldmap.terrain.TerrainFiles$LoadGate");
        var colsCtor = colsType.getDeclaredConstructor(); colsCtor.setAccessible(true);
        var put = method(colsType, "put", int.class, moe.liar.yangworldmap.terrain.MapColumn.class);
        var get = method(colsType, "get", int.class);
        var summaryMethod = method(colsType, "summary", long.class);
        var writeRegion = method(tfType, "writeRegion", DataOutputStream.class, Collection.class);
        var readRegion = method(tfType, "readRegion", Path.class, int.class, int.class, long.class, gateType, colsType, java.util.function.IntBinaryOperator.class);
        var hasHeader = method(tfType, "hasCurrentHeader", Path.class);
        var sameContent = method(TerrainEngine.class, "sameContent", moe.liar.yangworldmap.terrain.MapColumn.class, moe.liar.yangworldmap.terrain.MapColumn.class);

        Object gate = java.lang.reflect.Proxy.newProxyInstance(gateType.getClassLoader(), new Class<?>[]{gateType},
                (proxy, m, args) -> m.getName().equals("admit") ? Boolean.TRUE : null);
        java.util.function.IntBinaryOperator idx = (x, z) -> Math.floorMod(z, 512) * 512 + Math.floorMod(x, 512);

        // Legacy v2 file remains readable and header-accepted.
        check((boolean) hasHeader.invoke(null, legacyV2Fixture), "hasCurrentHeader accepts legacy v2 region files");
        Object legacyCols = colsCtor.newInstance();
        Object legacyRes = readRegion.invoke(null, legacyV2Fixture, -1, 0, 10000L, gate, legacyCols, idx);
        check(legacyRes.toString().equals("OK"), "readRegion reads legacy v2 files cleanly");

        // Unsupported version rejected cleanly.
        Files.createDirectories(root);
        Path future = root.resolve("future.ywm");
        try (var out = new DataOutputStream(Files.newOutputStream(future))) { out.writeInt(0x59574d54); out.writeInt(Integer.MAX_VALUE); }
        check(!(boolean) hasHeader.invoke(null, future), "hasCurrentHeader rejects unsupported future version");
        check(readRegion.invoke(null, future, 0, 0, 10000L, gate, colsCtor.newInstance(), idx).toString().equals("UNSUPPORTED_VERSION"),
                "readRegion returns UNSUPPORTED_VERSION for future format");

        // Multi-span v3 round-trip, RegionColumns palette stability & lowestY summary.
        var leafSpan = new moe.liar.yangworldmap.terrain.MapColumn.Span(72, 70, "minecraft:oak_leaves", "leaves-state", 0x2d8a2d, 0x2d8a2d, 0x4ca64c, 0, 0, false, 0xff2d8a2d);
        var grassSpan = new moe.liar.yangworldmap.terrain.MapColumn.Span(64, 64, "minecraft:grass_block", "grass-state", 0x4ca64c, 0x4ca64c, 0x4ca64c, 0, 0, true, 0xff4ca64c);
        var treeCol = new moe.liar.yangworldmap.terrain.MapColumn(-1, 0, 72, "minecraft:oak_leaves", "minecraft:forest", 0, 15, 500L,
                0xff2d8a2d, "minecraft:oak_leaves", 0x2d8a2d, 0x3366cc, 0x2d8a2d, "leaves-state", 0x4ca64c, 0, List.of(leafSpan, grassSpan));
        var legacyCol = new moe.liar.yangworldmap.terrain.MapColumn(-1, 0, 72, "minecraft:oak_leaves", "minecraft:forest", 0, 15, 500L,
                0xff2d8a2d, "minecraft:oak_leaves", 0x2d8a2d, 0x3366cc, 0x2d8a2d, "leaves-state", 0x4ca64c, 0);
        check(!(boolean) sameContent.invoke(null, treeCol, legacyCol), "sameContent detects span upgrade from v2 to v3");

        Object srcCols = colsCtor.newInstance();
        put.invoke(srcCols, idx.applyAsInt(-1, 0), treeCol);
        int paletteBefore = ((Map<?, ?>) field(srcCols, "palette")).size();
        long bytesBefore = (long) method(colsType, "bytes").invoke(srcCols);
        put.invoke(srcCols, idx.applyAsInt(-1, 0), treeCol);
        check(((Map<?, ?>) field(srcCols, "palette")).size() == paletteBefore, "In-place multi-span update preserves palette size");
        check((long) method(colsType, "bytes").invoke(srcCols) == bytesBefore, "In-place multi-span update preserves exact byte accounting");
        Object summary = summaryMethod.invoke(srcCols, 1L);
        check((int) field(summary, "min") == 64 && (int) field(summary, "max") == 72, "RegionColumns summary tracks lowestY from spans");

        Path v3File = root.resolve("v3_-1_0.ywm");
        try (var out = new DataOutputStream(Files.newOutputStream(v3File))) {
            writeRegion.invoke(null, out, method(colsType, "values").invoke(srcCols));
        }
        check((boolean) hasHeader.invoke(null, v3File), "hasCurrentHeader accepts v3 region files");
        Object dstCols = colsCtor.newInstance();
        check(readRegion.invoke(null, v3File, -1, 0, 10000L, gate, dstCols, idx).toString().equals("OK"), "readRegion reads v3 region files");
        var restored = (moe.liar.yangworldmap.terrain.MapColumn) get.invoke(dstCols, idx.applyAsInt(-1, 0));
        check(restored != null && restored.spans().equals(List.of(leafSpan, grassSpan)), "v3 round-trip preserves exact multi-span data");

        // Corrupt spanCount > MAX_SPANS must throw IOException.
        Path corrupt = root.resolve("corrupt.ywm");
        try (var out = new DataOutputStream(Files.newOutputStream(corrupt))) {
            out.writeInt(0x59574d54); out.writeInt(3);
            try (var data = new DataOutputStream(new GZIPOutputStream(out))) {
                data.writeInt(3); for (String v : List.of("minecraft:stone", "minecraft:plains", "stone-state")) data.writeUTF(v);
                data.writeInt(1); data.writeInt(-1); data.writeInt(0); data.writeInt(70); data.writeInt(0); data.writeInt(0);
                data.writeInt(0); data.writeInt(0); data.writeLong(1L); data.writeInt(0); data.writeInt(0x808080); data.writeInt(0); data.writeInt(0x808080); data.writeInt(2); data.writeInt(0xffffff); data.writeInt(0);
                data.writeByte(moe.liar.yangworldmap.terrain.MapColumn.MAX_SPANS + 1);
            }
        }
        boolean corruptRejected = false;
        try { readRegion.invoke(null, corrupt, -1, 0, 10000L, gate, colsCtor.newInstance(), idx); }
        catch (java.lang.reflect.InvocationTargetException ex) { corruptRejected = ex.getCause() instanceof IOException; }
        check(corruptRejected, "readRegion rejects spanCount > MAX_SPANS");

        // Unordered/overlapping spans must throw IOException.
        Path unordered = root.resolve("unordered.ywm");
        var badBottom = new moe.liar.yangworldmap.terrain.MapColumn.Span(64, 64, "minecraft:grass_block", "grass-state", 0x4ca64c, 0x4ca64c, 0xffffff, 0, 0, false, 0xff4ca64c);
        var badTop = new moe.liar.yangworldmap.terrain.MapColumn.Span(72, 70, "minecraft:oak_leaves", "leaves-state", 0x2d8a2d, 0x2d8a2d, 0xffffff, 0, 0, true, 0xff2d8a2d);
        Object badOrderCols = colsCtor.newInstance();
        put.invoke(badOrderCols, idx.applyAsInt(-1, 0), new moe.liar.yangworldmap.terrain.MapColumn(-1, 0, 72, "minecraft:oak_leaves", "minecraft:forest", 0, 15, 500L,
                0xff2d8a2d, "minecraft:oak_leaves", 0x2d8a2d, 0, 0x2d8a2d, "leaves-state", 0xffffff, 0, List.of(badBottom, badTop)));
        try (var out = new DataOutputStream(Files.newOutputStream(unordered))) {
            writeRegion.invoke(null, out, method(colsType, "values").invoke(badOrderCols));
        }
        boolean unorderedRejected = false;
        try { readRegion.invoke(null, unordered, -1, 0, 10000L, gate, colsCtor.newInstance(), idx); }
        catch (java.lang.reflect.InvocationTargetException ex) { unorderedRejected = ex.getCause() instanceof IOException; }
        check(unorderedRejected, "readRegion rejects overlapping or unordered spans");

        // Non-terminal grounded span must throw IOException.
        Path nonTermGrounded = root.resolve("nonterm.ywm");
        var badGroundedFirst = new moe.liar.yangworldmap.terrain.MapColumn.Span(72, 70, "minecraft:oak_leaves", "leaves-state", 0x2d8a2d, 0x2d8a2d, 0xffffff, 0, 0, true, 0xff2d8a2d);
        var secondSpan = new moe.liar.yangworldmap.terrain.MapColumn.Span(64, 64, "minecraft:grass_block", "grass-state", 0x4ca64c, 0x4ca64c, 0xffffff, 0, 0, true, 0xff4ca64c);
        Object badGroundedCols = colsCtor.newInstance();
        put.invoke(badGroundedCols, idx.applyAsInt(-1, 0), new moe.liar.yangworldmap.terrain.MapColumn(-1, 0, 72, "minecraft:oak_leaves", "minecraft:forest", 0, 15, 500L,
                0xff2d8a2d, "minecraft:oak_leaves", 0x2d8a2d, 0, 0x2d8a2d, "leaves-state", 0xffffff, 0, List.of(badGroundedFirst, secondSpan)));
        try (var out = new DataOutputStream(Files.newOutputStream(nonTermGrounded))) {
            writeRegion.invoke(null, out, method(colsType, "values").invoke(badGroundedCols));
        }
        boolean nonTermRejected = false;
        try { readRegion.invoke(null, nonTermGrounded, -1, 0, 10000L, gate, colsCtor.newInstance(), idx); }
        catch (java.lang.reflect.InvocationTargetException ex) { nonTermRejected = ex.getCause() instanceof IOException; }
        check(nonTermRejected, "readRegion rejects non-terminal grounded span");

        // Span topY exceeding column height must throw IOException.
        Path exceedsHeight = root.resolve("exceeds.ywm");
        var tooHigh = new moe.liar.yangworldmap.terrain.MapColumn.Span(73, 70, "minecraft:oak_leaves", "leaves-state", 0x2d8a2d, 0x2d8a2d, 0xffffff, 0, 0, false, 0xff2d8a2d);
        Object tooHighCols = colsCtor.newInstance();
        put.invoke(tooHighCols, idx.applyAsInt(-1, 0), new moe.liar.yangworldmap.terrain.MapColumn(-1, 0, 72, "minecraft:oak_leaves", "minecraft:forest", 0, 15, 500L,
                0xff2d8a2d, "minecraft:oak_leaves", 0x2d8a2d, 0, 0x2d8a2d, "leaves-state", 0xffffff, 0, List.of(tooHigh)));
        try (var out = new DataOutputStream(Files.newOutputStream(exceedsHeight))) {
            writeRegion.invoke(null, out, method(colsType, "values").invoke(tooHighCols));
        }
        boolean tooHighRejected = false;
        try { readRegion.invoke(null, exceedsHeight, -1, 0, 10000L, gate, colsCtor.newInstance(), idx); }
        catch (java.lang.reflect.InvocationTargetException ex) { tooHighRejected = ex.getCause() instanceof IOException; }
        check(tooHighRejected, "readRegion rejects span topY exceeding column height");

        // Incremental LoadGate.reserve must report decoded span bytes.
        long[] reservedMax = new long[1];
        long[] admittedBytes = new long[1];
        Object trackingGate = java.lang.reflect.Proxy.newProxyInstance(gateType.getClassLoader(), new Class<?>[]{gateType},
                (proxy, m, args) -> {
                    long v = (long) args[0];
                    if (m.getName().equals("admit")) { admittedBytes[0] = v; return Boolean.TRUE; }
                    if (v > reservedMax[0]) reservedMax[0] = v;
                    return null;
                });
        readRegion.invoke(null, v3File, -1, 0, 10000L, trackingGate, colsCtor.newInstance(), idx);
        check(reservedMax[0] > admittedBytes[0], "readRegion reports decoded span bytes to LoadGate.reserve (" + reservedMax[0] + " > " + admittedBytes[0] + ")");

        // Coloring via TerrainEngine.renderColumns (shadow under overhang + height mode per-span).
        String owner = "multispan", dim = "test:multispan";
        Path regPath = root.resolve("terrain").resolve(hash(owner)).resolve(hash(dim)).resolve("surface/-1_0.ywm");
        Files.createDirectories(regPath.getParent());
        Files.copy(v3File, regPath);
        try (TerrainEngine engine = new TerrainEngine(root)) {
            engine.activate(owner, dim);
            Object ws = new Object();
            try {
                engine.column(dim, -1, -1, 0);
                engine.flushResult();
                var colorReq = new TerrainEngine.ViewRequest("map", "color", false, false, false);
                var rendered = engine.renderColumns(dim, -1, -1, 0, -1, 0, colorReq, ws, 4096, 0, -1, -1);
                check(rendered.size() == 1 && rendered.getFirst().spans().size() == 2, "renderColumns returns multi-span column");
                int lowerColor = rendered.getFirst().spans().get(1).color() & 0xffffff;
                check(((lowerColor >> 8) & 255) < ((0x4ca64c >> 8) & 255), "Lower span under overhang receives ambient shadow");

                var heightReq = new TerrainEngine.ViewRequest("map", "height", false, false, false);
                var byHeight = engine.renderColumns(dim, -1, -1, 0, -1, 0, heightReq, ws, 4096, 0, -1, -1);
                int topH = byHeight.getFirst().spans().get(0).color() & 255;
                int botH = byHeight.getFirst().spans().get(1).color() & 255;
                check(topH > botH, "Height view colors spans using each span's own topY (" + topH + " vs " + botH + ")");
                check(engine.cachedColumn(dim, -1, -1, 0) != null && engine.cachedColumn(dim, -1, -1, 0).spans().size() == 2,
                        "cachedColumn exposes resident multi-span column");
            } finally {
                moe.liar.yangworldmap.cache.CpuBudget.release(ws);
            }
        }
    }
    @SuppressWarnings("unchecked")
    private static void verifyDynamicLightingCacheReuse(Path root, Path fixture) throws Exception {
        var dayReq = new TerrainEngine.ViewRequest("map", "color", false, false, false, false, 15);
        var duskReq = new TerrainEngine.ViewRequest("map", "color", false, false, false, false, 9);
        var nightReq = new TerrainEngine.ViewRequest("map", "color", false, false, false, false, 4);
        var offReq = new TerrainEngine.ViewRequest("map", "color", false, false, false, false, -1);
        check(dayReq.cacheKey().equals(duskReq.cacheKey()) && duskReq.cacheKey().equals(nightReq.cacheKey()),
                "Day/dusk/night skylight levels share one structural cache slot");
        check(!dayReq.cacheKey().equals(offReq.cacheKey()), "Disabled lighting stays in its own cache slot");
        check(TerrainEngine.isDiskCanonicalLighting("minecraft:overworld", 15)
                && !TerrainEngine.isDiskCanonicalLighting("minecraft:overworld", 4)
                && TerrainEngine.isDiskCanonicalLighting("minecraft:the_nether", 4)
                && TerrainEngine.isDiskCanonicalLighting("minecraft:the_end", 8)
                && TerrainEngine.isDiskCanonicalLighting("minecraft:overworld", -1),
                "Canonical disk lighting matches each dimension baseline");

        String owner = "lighting-reuse", dim = "minecraft:overworld";
        Path region = root.resolve("terrain").resolve(hash(owner)).resolve(hash(dim)).resolve("surface/-1_0.ywm");
        Files.createDirectories(region.getParent());
        Files.copy(fixture, region);
        try (TerrainEngine engine = new TerrainEngine(root)) {
            engine.activate(owner, dim);
            engine.column(dim, -1, -1, 0);
            engine.flushResult();
            var regionKey = construct(Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key"), owner, dim, -1, 16, -1, 0);
            Object rd = ((Map<Object, Object>) field(engine, "regions")).get(regionKey);
            Object rdCols = field(rd, "columns");
            Class<?> colType = Class.forName("moe.liar.yangworldmap.terrain.MapColumn");
            var colCtor = colType.getDeclaredConstructor(int.class, int.class, int.class, String.class, String.class,
                    int.class, int.class, long.class, int.class, String.class, int.class, int.class, int.class, String.class, int.class, int.class);
            colCtor.setAccessible(true);
            var put = method(rdCols.getClass(), "put", int.class, colType);
            var idx = method(TerrainEngine.class, "index", int.class, int.class);
            put.invoke(rdCols, (int) idx.invoke(null, -1, 0),
                    colCtor.newInstance(-1, 0, 68, "minecraft:stone", "minecraft:plains", 0, 0, 100L, 0xffc0c0c0, "minecraft:stone", 0xc0c0c0, 0x334455, 0xc0c0c0, "stone", 0xffffff, 0));

            var worker = (java.util.concurrent.ExecutorService) field(engine, "worker");
            var tileKeyType = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$TileKey");
            Object flat = field(engine, "flatTiles");
            Class<?> flatType = flat.getClass();
            var requestTile = method(flatType, "requestTile", tileKeyType, TerrainEngine.ViewRequest.class, long.class);
            var tileStamp = method(TerrainEngine.class, "tileStamp", tileKeyType);
            var flatTileSource = method(flatType, "flatTileSource", tileKeyType);
            Queue<Object> readyTiles = (Queue<Object>) field(flat, "readyTiles");
            Map<Object, Object> flatMeta = (Map<Object, Object>) field(flat, "flatPixelMeta");
            Object cacheKey = construct(tileKeyType, dim, -1, 0, -1, 0, dayReq.cacheKey());
            var source = (TerrainEngine.TileSource) flatTileSource.invoke(flat, cacheKey);

            long stamp = (long) tileStamp.invoke(engine, cacheKey);
            requestTile.invoke(flat, cacheKey, dayReq, stamp);
            worker.submit(() -> {}).get();
            engine.flushResult();
            var savedDay = engine.readRenderTile(source);
            check(savedDay != null && savedDay.current(), "Daytime canonical tile persists on disk");
            int dayPixel = savedDay.pixels()[0 * 512 + 511];
            readyTiles.clear();

            // Step 1: With textures & regions empty, a cold night request relights directly from the v5 .tile disk cache.
            ((Map<?, ?>) field(engine, "regions")).clear();
            method(TerrainEngine.class, "clearFlatPixelCache").invoke(engine);
            method(TerrainEngine.class, "publishTerrain").invoke(engine);
            requestTile.invoke(flat, cacheKey, nightReq, stamp);
            worker.submit(() -> {}).get();
            Object directNightTile = readyTiles.poll();
            check(directNightTile != null && (int) field(directNightTile, "lightingLevel") == 4 && !(boolean) field(directNightTile, "needsRefresh"),
                    "Cold night request relights directly from v5 .tile cache with needsRefresh=false");
            check(((Map<?, ?>) field(engine, "regions")).isEmpty(),
                    "Cold night v5 .tile relight does not reload raw .ywm regions");
            int coldNightPixel = ((int[]) field(directNightTile, "pixels"))[0 * 512 + 511];
            check((dayPixel & 255) > (coldNightPixel & 255), "Direct v5 disk night tile darkens unlit stone");
            readyTiles.clear();

            // Step 2: Once TextureEntry is resident, follow-up night request renders night colors in-place in the same cache slot.
            Class<?> texEntryType = Class.forName("moe.liar.yangworldmap.terrain.FlatTilePipeline$TextureEntry");
            var texCtor = texEntryType.getDeclaredConstructor(net.minecraft.resources.Identifier.class, long.class, long.class,
                    moe.liar.yangworldmap.client.platform.DynamicMapTexture.class, Object.class);
            texCtor.setAccessible(true);
            var residentEntry = texCtor.newInstance(net.minecraft.resources.Identifier.fromNamespaceAndPath("yangworldmap", "test_lighting"), stamp, 1L, null, new Object());
            Map<Object, Object> textures = (Map<Object, Object>) field(flat, "textures");
            textures.put(cacheKey, residentEntry);
            try {
                requestTile.invoke(flat, cacheKey, nightReq, stamp);
                worker.submit(() -> {}).get();
                engine.flushResult();
                Object nightTile = readyTiles.poll();
                check(nightTile != null && (int) field(nightTile, "lightingLevel") == 4,
                        "Resident slot night request emits recolored night tile");
                int nightPixel = ((int[]) field(nightTile, "pixels"))[0 * 512 + 511];
                check((dayPixel & 255) > (nightPixel & 255), "Shared-slot night tile darkens unlit stone");
                check(flatMeta.size() == 1, "Day/night transitions reuse 1 cache slot instead of creating duplicates (" + flatMeta.size() + ")");
                var persistedAfterNight = engine.readRenderTile(source);
                check(persistedAfterNight != null && persistedAfterNight.pixels()[0 * 512 + 511] == dayPixel,
                        "Non-canonical night pass does not overwrite canonical daytime disk tile");

                // Step 2b: Night -> Day transition restores canonical daytime disk tile even with regions evicted.
                var lightingField = texEntryType.getDeclaredField("lightingLevel");
                lightingField.setAccessible(true);
                lightingField.setInt(residentEntry, 4);
                ((Map<?, ?>) field(engine, "regions")).clear();
                method(TerrainEngine.class, "clearFlatPixelCache").invoke(engine);
                method(TerrainEngine.class, "publishTerrain").invoke(engine);
                requestTile.invoke(flat, cacheKey, dayReq, stamp);
                worker.submit(() -> {}).get();
                Object restoredDay = readyTiles.poll();
                check(restoredDay != null && (int) field(restoredDay, "lightingLevel") == 15
                        && !(boolean) field(restoredDay, "needsRefresh"),
                        "Night->Day transition restores canonical daytime tile from disk");
                check(((int[]) field(restoredDay, "pixels"))[0 * 512 + 511] == dayPixel,
                        "Restored daytime tile matches original daytime pixel");
                check(((Map<?, ?>) field(engine, "regions")).isEmpty(),
                        "Night->Day canonical disk restore does not reload raw .ywm regions");

                // Step 3: Multi-bucket transition across 4 regions (0,0)..(1,1), stale readyTiles non-blocking, and lod=1 downsample.
                var regionsMap = (Map<Object, Object>) field(engine, "regions");
                Class<?> regionDataType = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$RegionData");
                var regionDataCtor = regionDataType.getDeclaredConstructor();
                regionDataCtor.setAccessible(true);
                var touchTilesMethod = method(TerrainEngine.class, "touchTiles", regionKey.getClass());
                List<Object> lod0Keys = new ArrayList<>();
                for (int rz = 0; rz <= 1; rz++) {
                    for (int rx = 0; rx <= 1; rx++) {
                        var rk = construct(regionKey.getClass(), owner, dim, -1, 16, rx, rz);
                        Object reg = regionDataCtor.newInstance();
                        Object cols = field(reg, "columns");
                        int bx = rx * 512, bz = rz * 512;
                        put.invoke(cols, (int) idx.invoke(null, bx, bz),
                                colCtor.newInstance(bx, bz, 68, "minecraft:stone", "minecraft:plains", 0, 0, 100L, 0xffc0c0c0, "minecraft:stone", 0xc0c0c0, 0x334455, 0xc0c0c0, "stone", 0xffffff, 0));
                        ((long[]) field(reg, "chunkRevisions"))[0] = 1L;
                        var dirtyField = regionDataType.getDeclaredField("dirty");
                        var revField = regionDataType.getDeclaredField("revision");
                        dirtyField.setAccessible(true); revField.setAccessible(true);
                        dirtyField.setBoolean(reg, true);
                        revField.setLong(reg, 1L);
                        regionsMap.put(rk, reg);
                        touchTilesMethod.invoke(engine, rk);
                        Object tk = construct(tileKeyType, dim, -1, 0, rx, rz, dayReq.cacheKey());
                        lod0Keys.add(tk);
                        textures.put(tk, residentEntry);
                    }
                }
                // Warm daytime across all 4 tiles, then transition 15 -> 12 -> 9 -> 6 -> 4 without clearing textures.
                int[] buckets = {15, 12, 9, 6, 4};
                Map<Object, Integer> daySamples = new HashMap<>();
                for (int bucket : buckets) {
                    var req = new TerrainEngine.ViewRequest("map", "color", false, false, false, false, bucket);
                    readyTiles.clear();
                    for (Object tk : lod0Keys) {
                        long st = (long) tileStamp.invoke(engine, tk);
                        requestTile.invoke(flat, tk, req, st);
                        worker.submit(() -> {}).get();
                        Object tp = readyTiles.poll();
                        check(tp != null && (int) field(tp, "lightingLevel") == bucket,
                                "Bucket " + bucket + " emits matching lightingLevel for " + tk);
                        int px = ((int[]) field(tp, "pixels"))[0];
                        if (bucket == 15) daySamples.put(tk, px);
                        else if (bucket == 4) check((daySamples.get(tk) & 255) > (px & 255), "Every adjacent region darkens at night");
                    }
                }
                // Stale bucket in readyTiles must not block queueing the newer lighting bucket.
                Object firstKey = lod0Keys.get(0);
                long firstStamp = (long) tileStamp.invoke(engine, firstKey);
                var dusk12 = new TerrainEngine.ViewRequest("map", "color", false, false, false, false, 12);
                readyTiles.clear();
                requestTile.invoke(flat, firstKey, dusk12, firstStamp);
                worker.submit(() -> {}).get();
                check(readyTiles.size() == 1, "Queued dusk bucket 12 is waiting in readyTiles");
                requestTile.invoke(flat, firstKey, nightReq, firstStamp);
                worker.submit(() -> {}).get();
                check(readyTiles.size() == 2, "Pending dusk readyTile must not block newer night request for same slot");
                // LOD 1 parent spanning (0,0)..(1,1) downsamples cleanly at night bucket 4.
                Object lod1Key = construct(tileKeyType, dim, -1, 1, 0, 0, dayReq.cacheKey());
                textures.put(lod1Key, residentEntry);
                readyTiles.clear();
                requestTile.invoke(flat, lod1Key, nightReq, (long) tileStamp.invoke(engine, lod1Key));
                worker.submit(() -> {}).get();
                Object lod1Tile = readyTiles.poll();
                check(lod1Tile != null && (int) field(lod1Tile, "lightingLevel") == 4,
                        "LOD 1 downsampled tile also picks up night bucket 4");
            } finally {
                textures.clear();
            }
        }
    }
    @SuppressWarnings("unchecked")
    private static void verifyIncrementalSubTileRecolor(Path root, Path fixture) throws Exception {
        String owner = "subtile", dim = "test:subtile";
        Path region = root.resolve("terrain").resolve(hash(owner)).resolve(hash(dim)).resolve("surface/-1_0.ywm");
        Files.createDirectories(region.getParent());
        Files.copy(fixture, region);
        try (TerrainEngine engine = new TerrainEngine(root)) {
            engine.activate(owner, dim);
            engine.column(dim, -1, -1, 0);
            engine.flushResult();
            var regionKey = construct(Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key"), owner, dim, -1, 16, -1, 0);
            Object rd = ((Map<Object, Object>) field(engine, "regions")).get(regionKey);
            Object rdCols = field(rd, "columns");
            Class<?> colType = Class.forName("moe.liar.yangworldmap.terrain.MapColumn");
            var colCtor = colType.getDeclaredConstructor(int.class, int.class, int.class, String.class, String.class,
                    int.class, int.class, long.class, int.class, String.class, int.class, int.class, int.class, String.class, int.class, int.class);
            colCtor.setAccessible(true);
            var put = method(rdCols.getClass(), "put", int.class, colType);
            var idx = method(TerrainEngine.class, "index", int.class, int.class);
            put.invoke(rdCols, (int) idx.invoke(null, -512, 0),
                    colCtor.newInstance(-512, 0, 68, "minecraft:stone", "minecraft:plains", 0, 15, 100L, 0xff224466, "minecraft:stone", 0x224466, 0x334455, 0x224466, "stone", 0xffffff, 0));

            var worker = (java.util.concurrent.ExecutorService) field(engine, "worker");
            var tileKeyType = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$TileKey");
            Object flat = field(engine, "flatTiles");
            Class<?> flatType = flat.getClass();
            var requestTile = method(flatType, "requestTile", tileKeyType, long.class);
            var tileStamp = method(TerrainEngine.class, "tileStamp", tileKeyType);
            Queue<Object> readyTiles = (Queue<Object>) field(flat, "readyTiles");
            Object key = construct(tileKeyType, dim, -1, 0, -1, 0, MAP_COLORS);

            long stamp1 = (long) tileStamp.invoke(engine, key);
            requestTile.invoke(flat, key, stamp1);
            worker.submit(() -> {}).get();
            readyTiles.clear();

            // Mutate only chunk (-1, 0) [local chunk 31, row 0 -> sub-tile (7, 0)].
            put.invoke(rdCols, (int) idx.invoke(null, -1, 0),
                    colCtor.newInstance(-1, 0, 90, "minecraft:gold_block", "minecraft:plains", 0, 15, 200L, 0xffffd700, "minecraft:gold_block", 0xffd700, 0x334455, 0xffd700, "gold_block", 0xffffff, 0));
            long[] chunkRevs = (long[]) field(rd, "chunkRevisions");
            chunkRevs[31] += 10;
            var rdRevField = rd.getClass().getDeclaredField("revision");
            rdRevField.setAccessible(true);
            rdRevField.setLong(rd, rdRevField.getLong(rd) + 1);
            method(TerrainEngine.class, "touchTiles", Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key"))
                    .invoke(engine, regionKey);
            long stamp2 = (long) tileStamp.invoke(engine, key);
            requestTile.invoke(flat, key, stamp2);
            worker.submit(() -> {}).get();
            long skipped = (long) method(flatType, "subTilesSkipped").invoke(flat);
            check(skipped >= 60, "Incremental LOD 0 re-color skips untouched 64x64 sub-tiles (" + skipped + ")");
            Object incTile = null;
            for (Object tp : readyTiles) incTile = tp;
            check(incTile != null, "Incremental build emits updated tile pixels");
            int[] incPixels = (int[]) field(incTile, "pixels");

            // Compare bit-for-bit against a fresh full rebuild with flatPixelCache cleared.
            readyTiles.clear();
            method(TerrainEngine.class, "clearFlatPixelCache").invoke(engine);
            rdRevField.setLong(rd, rdRevField.getLong(rd) + 1);
            requestTile.invoke(flat, key, stamp2);
            worker.submit(() -> {}).get();
            Object fullTile = null;
            for (Object tp : readyTiles) fullTile = tp;
            check(fullTile != null && Arrays.equals(incPixels, (int[]) field(fullTile, "pixels")),
                    "Incremental 64x64 patch produces bit-exact output matching full rebuild");
        }
    }
    @SuppressWarnings("unchecked")
    private static void verifyExportOverlaysAndBounds(Path root, Path fixture) throws Exception {
        String owner = "export-check", dim = "minecraft:overworld";
        Path regionDir = root.resolve("terrain").resolve(hash(owner)).resolve(hash(dim)).resolve("surface");
        Files.createDirectories(regionDir);
        Files.copy(fixture, regionDir.resolve("-1_0.ywm"));
        try (TerrainEngine engine = new TerrainEngine(root)) {
            engine.activate(owner, dim);
            check(engine.recordedHorizontalBounds("test:empty_dim", -1) == null,
                    "recordedHorizontalBounds returns null when no recorded region exists");
            int[] diskOnlyBounds = engine.recordedHorizontalBounds(dim, -1);
            check(diskOnlyBounds != null && diskOnlyBounds[0] == -512 && diskOnlyBounds[1] == 0
                            && diskOnlyBounds[2] == -1 && diskOnlyBounds[3] == 511,
                    "recordedHorizontalBounds detects disk-backed regions (-1, 0 -> [-512, 0..-1, 511])");

            var regionKey = construct(Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key"), owner, dim, -1, 16, -1, 0);
            engine.column(dim, -1, -1, 0);
            engine.flushResult();
            Object rd = ((Map<Object, Object>) field(engine, "regions")).get(regionKey);
            Object rdCols = field(rd, "columns");
            Class<?> colType = Class.forName("moe.liar.yangworldmap.terrain.MapColumn");
            var colCtor = colType.getDeclaredConstructor(int.class, int.class, int.class, String.class, String.class,
                    int.class, int.class, long.class, int.class, String.class, int.class, int.class, int.class, String.class, int.class, int.class);
            colCtor.setAccessible(true);
            var put = method(rdCols.getClass(), "put", int.class, colType);
            var idx = method(TerrainEngine.class, "index", int.class, int.class);
            for (int z = 0; z < 64; z++) for (int x = -64; x < 0; x++) {
                put.invoke(rdCols, (int) idx.invoke(null, x, z),
                        colCtor.newInstance(x, z, 64, "minecraft:stone", "minecraft:plains", 0, 0, 100L, 0xffc0c0c0, "minecraft:stone", 0xc0c0c0, 0x334455, 0xc0c0c0, "stone", 0xffffff, 0));
            }

            // Inject an empty in-memory region at (1, 0) and non-empty at (0, 1) to verify both bounds rules.
            var rdCtor = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$RegionData").getDeclaredConstructor();
            rdCtor.setAccessible(true);
            Map<Object, Object> regions = (Map<Object, Object>) field(engine, "regions");
            regions.put(construct(Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key"), owner, dim, -1, 16, 1, 0), rdCtor.newInstance());
            Object reg01 = rdCtor.newInstance();
            put.invoke(field(reg01, "columns"), (int) idx.invoke(null, 5, 515),
                    colCtor.newInstance(5, 515, 64, "minecraft:stone", "minecraft:plains", 0, 0, 100L, 0xffc0c0c0, "minecraft:stone", 0xc0c0c0, 0x334455, 0xc0c0c0, "stone", 0xffffff, 0));
            regions.put(construct(Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key"), owner, dim, -1, 16, 0, 1), reg01);
            int[] mergedBounds = engine.recordedHorizontalBounds(dim, -1);
            check(mergedBounds != null && mergedBounds[0] == -512 && mergedBounds[1] == 0
                            && mergedBounds[2] == 511 && mergedBounds[3] == 1023,
                    "recordedHorizontalBounds expands for non-empty in-memory region and skips empty region");

            // Compare daytime vs nighttime exported terrain pixels.
            var dayReq = new TerrainEngine.ViewRequest("map", "color", false, false, false, false, 15);
            var nightReq = new TerrainEngine.ViewRequest("map", "color", false, false, false, false, 4);
            Path dayPng = root.resolve("day.png");
            Path nightPng = root.resolve("night.png");
            engine.exportRegion(dayPng, -1, -64, 0, -1, 63,
                    new TerrainEngine.ExportOptions(dayReq, false, false, List.of(), List.of(), List.of())).get();
            engine.exportRegion(nightPng, -1, -64, 0, -1, 63,
                    new TerrainEngine.ExportOptions(nightReq, false, false, List.of(), List.of(), List.of())).get();
            var dayImg = javax.imageio.ImageIO.read(dayPng.toFile());
            var nightImg = javax.imageio.ImageIO.read(nightPng.toFile());
            check(dayImg.getWidth() == 64 && dayImg.getHeight() == 64 && nightImg.getWidth() == 64 && nightImg.getHeight() == 64,
                    "Exported lighting PNGs match requested 64x64 bounds");
            check((dayImg.getRGB(5, 5) & 255) > (nightImg.getRGB(5, 5) & 255),
                    "Night lighting ViewRequest darkens exported PNG terrain pixels");

            // Export with all vector/grid overlays enabled and verify actual drawn pixels + cross-edge clipping.
            double[] mutableStart = new double[]{-56, 56};
            var exitingPolyline = new TerrainEngine.ExportPolyline(List.of(mutableStart, new double[]{200, 56}, new double[]{300, 56}), 0xff00ff, 3.0f);
            mutableStart[0] = 9999; // Mutating caller array must not alter immutable ExportPolyline copy.
            check(exitingPolyline.points().getFirst()[0] == -56.0, "ExportPolyline deep-copies input coordinates");

            Path overlayPng = root.resolve("overlays.png");
            var options = new TerrainEngine.ExportOptions(
                    dayReq,
                    true,
                    true,
                    List.of(new TerrainEngine.ExportMarker(-32.0, 32.0, "Base", 0x00ffff)),
                    List.of(
                            new TerrainEngine.ExportArea(-60, 8, -40, 28, "Claim", 0x00ff00),
                            new TerrainEngine.ExportArea(-58, 36, 10, 44, "East", 0x0000ff)),
                    List.of(
                            new TerrainEngine.ExportPolyline(List.of(new double[]{-56, 48}, new double[]{-8, 48}), 0xff0000, 3.0f),
                            exitingPolyline));
            engine.exportRegion(overlayPng, -1, -64, 0, -1, 63, options).get();
            var overlayImg = javax.imageio.ImageIO.read(overlayPng.toFile());
            check(overlayImg.getWidth() == 64 && overlayImg.getHeight() == 64, "Overlay PNG preserves exact requested size");
            int claimEdge = overlayImg.getRGB(-60 + 64, 18);
            check(((claimEdge >> 8) & 255) > ((claimEdge >> 16) & 255) && ((claimEdge >> 8) & 255) > (claimEdge & 255),
                    "Claim border renders green outline onto exported PNG");
            int eastTrueBorder = overlayImg.getRGB(-58 + 64, 40);
            int eastInterior = overlayImg.getRGB(-5 + 64, 40);
            int eastClippedEdge = overlayImg.getRGB(-1 + 64, 40);
            check((eastTrueBorder & 255) > (eastInterior & 255) + 20
                            && Math.abs((eastClippedEdge & 255) - (eastInterior & 255)) <= 2,
                    "Partially off-canvas claim draws true border without adding a fake clipped border on canvas edge");
            int routePx = overlayImg.getRGB(-24 + 64, 48);
            check(((routePx >> 16) & 255) > ((routePx >> 8) & 255) + 40 && ((routePx >> 16) & 255) > (routePx & 255) + 40,
                    "Route/track polyline renders red stroke onto exported PNG");
            int exitingPx = overlayImg.getRGB(-10 + 64, 56);
            check(((exitingPx >> 16) & 255) > ((exitingPx >> 8) & 255) + 40 && (exitingPx & 255) > ((exitingPx >> 8) & 255) + 40,
                    "Polyline segment exiting canvas bounds still renders its visible portion");
            int markerPx = overlayImg.getRGB(-30 + 64, 32);
            check((markerPx & 255) > ((markerPx >> 16) & 255) + 40 && ((markerPx >> 8) & 255) > ((markerPx >> 16) & 255) + 40,
                    "Waypoint marker renders cyan dot onto exported PNG");
            int gridPx = overlayImg.getRGB(-48 + 64, 4);
            int basePx = dayImg.getRGB(-48 + 64, 4);
            check(gridPx != basePx, "Chunk grid line alters exported pixel at chunk boundary x=-48");

            check(engine.cachedHeight(dim, -1, -32, 32) != null, "cachedHeight returns recorded height without loading");
            boolean overflowRejected = false;
            try { engine.refreshChunks(dim, -1, Integer.MIN_VALUE, 0, Integer.MAX_VALUE, 0); }
            catch (IllegalArgumentException expected) { overflowRejected = true; }
            check(overflowRejected, "refreshChunks rejects overflowing chunk range");

            Path nestedPng = root.resolve("missing-dir/nested/export.png");
            engine.exportRegion(nestedPng, -1, -64, 0, -1, 63,
                    new TerrainEngine.ExportOptions(dayReq, false, false, List.of(), List.of(), List.of())).get();
            check(Files.isRegularFile(nestedPng), "exportRegion creates missing parent directories");

            var dirtyField = rd.getClass().getDeclaredField("dirty");
            dirtyField.setAccessible(true);
            dirtyField.setBoolean(rd, true);
            check(engine.flushResult().success(), "Persist test columns before session-only clear check");
            engine.setDiskWrites(false);
            engine.clearChunks(dim, -1, -2, 0, -2, 0).get();
            check(engine.cachedHeight(dim, -1, -32, 0) == null, "clearChunks clears columns during session-only mode");
            engine.setDiskWrites(true);
            engine.flushResult();
            engine.column(dim, -1, -32, 0);
            ((java.util.concurrent.ExecutorService) field(engine, "worker")).submit(() -> {}).get();
            check(engine.cachedHeight(dim, -1, -32, 0) != null, "Session-only clearChunks is discarded when disk writes re-enable");
        }
    }

    @SuppressWarnings("unchecked")
    private static void verifyXaeroParityEnhancements(Path root) throws Exception {
        // 1. Compact SoA RegionColumns footprint & round-trip (packed skyLight/blockLight, spans, mixed recordedAt).
        Class<?> colsType = Class.forName("moe.liar.yangworldmap.terrain.RegionColumns");
        var colsCtor = colsType.getDeclaredConstructor(); colsCtor.setAccessible(true);
        Object cols = colsCtor.newInstance();
        var put = method(colsType, "put", int.class, moe.liar.yangworldmap.terrain.MapColumn.class);
        var get = method(colsType, "get", int.class);
        var bytesMethod = method(colsType, "bytes");
        var idx = method(TerrainEngine.class, "index", int.class, int.class);
        int packedLight = moe.liar.yangworldmap.terrain.MapColumn.packLight(9, 12);
        var span = new moe.liar.yangworldmap.terrain.MapColumn.Span(72, 70, "minecraft:oak_leaves", "leaves", 0x2d8a2d, 0x2d8a2d, 0x4ca64c, 0, 0, false, 0xff2d8a2d);
        for (int z = 0; z < 512; z++) {
            for (int x = 0; x < 512; x++) {
                var c = (x == 5 && z == 7)
                        ? new moe.liar.yangworldmap.terrain.MapColumn(x, z, 72, "minecraft:oak_leaves", "minecraft:forest", 0, packedLight, 999L, 0xff2d8a2d, "minecraft:oak_leaves", 0x2d8a2d, 0, 0x2d8a2d, "leaves", 0x4ca64c, 3, List.of(span))
                        : new moe.liar.yangworldmap.terrain.MapColumn(x, z, 64, "minecraft:stone", "minecraft:plains", 0, 15, 100L, 0xff808080, "minecraft:stone", 0x808080, 0x334455, 0x808080, "stone", 0xffffff, 0);
                put.invoke(cols, (int) idx.invoke(null, x, z), c);
            }
        }
        long retained = (long) bytesMethod.invoke(cols);
        check(retained < 5L * 1024 * 1024, "Full 512x512 compact SoA region stays well under 5 MiB (got " + retained + " bytes)");
        var rt = (moe.liar.yangworldmap.terrain.MapColumn) get.invoke(cols, (int) idx.invoke(null, 5, 7));
        check(rt != null && rt.x() == 5 && rt.z() == 7 && rt.height() == 72
                        && rt.blockLight() == 9 && rt.skyLight() == 12
                        && rt.recordedAt() == 999L && rt.caveDepth() == 3 && rt.spans().equals(List.of(span)),
                "Compact SoA round-trips packed light, caveDepth, mixed recordedAt, and spans accurately");

        // 1b. Resetting caveDepth to 0 clears previous value cleanly.
        Object caveCols = colsCtor.newInstance();
        var caveEntry = new moe.liar.yangworldmap.terrain.MapColumn(1, 2, 64, "minecraft:stone", "minecraft:plains", 0, 15, 100L, 0xff808080, "minecraft:stone", 0x808080, 0, 0x808080, "stone", 0xffffff, 64);
        var zeroEntry = new moe.liar.yangworldmap.terrain.MapColumn(1, 2, 64, "minecraft:stone", "minecraft:plains", 0, 15, 100L, 0xff808080, "minecraft:stone", 0x808080, 0, 0x808080, "stone", 0xffffff, 0);
        put.invoke(caveCols, (int) idx.invoke(null, 1, 2), caveEntry);
        check(((moe.liar.yangworldmap.terrain.MapColumn) get.invoke(caveCols, (int) idx.invoke(null, 1, 2))).caveDepth() == 64,
                "caveDepth stores positive depth value");
        put.invoke(caveCols, (int) idx.invoke(null, 1, 2), zeroEntry);
        check(((moe.liar.yangworldmap.terrain.MapColumn) get.invoke(caveCols, (int) idx.invoke(null, 1, 2))).caveDepth() == 0,
                "Overwriting caveDepth with 0 clears stored depth");

        // 2. Real sky light shadow check & fast LUT relighting accuracy.
        Class<?> bcType = Class.forName("moe.liar.yangworldmap.terrain.BlockColors");
        var bcCtor = bcType.getDeclaredConstructor(); bcCtor.setAccessible(true);
        Object bc = bcCtor.newInstance();
        Class<?> neighborsType = Class.forName("moe.liar.yangworldmap.terrain.BlockColors$Neighbors");
        Object noNeighbors = java.lang.reflect.Proxy.newProxyInstance(bcType.getClassLoader(), new Class<?>[]{neighborsType}, (proxy, m, args) -> null);
        var colorMethod = bcType.getDeclaredMethod("color", moe.liar.yangworldmap.terrain.MapColumn.class, int.class, int.class, TerrainEngine.ViewRequest.class, neighborsType);
        colorMethod.setAccessible(true);
        var colorUnlitMethod = bcType.getDeclaredMethod("colorUnlit", moe.liar.yangworldmap.terrain.MapColumn.class, int.class, int.class, TerrainEngine.ViewRequest.class, neighborsType);
        colorUnlitMethod.setAccessible(true);
        var relightMethod = bcType.getDeclaredMethod("relightPixels", int[].class, byte[].class, boolean.class, int.class);
        relightMethod.setAccessible(true);
        int shadedLight = moe.liar.yangworldmap.terrain.MapColumn.packLight(0, 2);
        int openLight = moe.liar.yangworldmap.terrain.MapColumn.packLight(0, 15);
        var shadedCol = new moe.liar.yangworldmap.terrain.MapColumn(0, 0, 64, "minecraft:stone", "minecraft:plains", 0, shadedLight, 1L, 0xffa0a0a0, "minecraft:stone", 0xa0a0a0, 0, 0xa0a0a0, "stone", 0xffffff, 0);
        var openCol = new moe.liar.yangworldmap.terrain.MapColumn(0, 0, 64, "minecraft:stone", "minecraft:plains", 0, openLight, 1L, 0xffa0a0a0, "minecraft:stone", 0xa0a0a0, 0, 0xa0a0a0, "stone", 0xffffff, 0);
        var noonReq = new TerrainEngine.ViewRequest("map", "color", false, false, false, false, 15);
        int shadedColor = (int) colorMethod.invoke(bc, shadedCol, -1, 16, noonReq, noNeighbors);
        int openColor = (int) colorMethod.invoke(bc, openCol, -1, 16, noonReq, noNeighbors);
        check((openColor & 255) > (shadedColor & 255) + 40, "Low local sky light darkens shadowed surface even at noon");
        int unlit = (int) colorUnlitMethod.invoke(bc, shadedCol, -1, 16, noonReq, noNeighbors);
        int[] relit = (int[]) relightMethod.invoke(null, new int[]{unlit}, new byte[]{moe.liar.yangworldmap.terrain.MapColumn.packLightByte(shadedLight, true)}, true, 15);
        check(Math.abs((relit[0] & 255) - (shadedColor & 255)) <= 1, "relightPixels LUT matches BlockColors.color within rounding tolerance");
        var slopeReq = new TerrainEngine.ViewRequest("map", "color", true, false, false, false, -1);
        var lowerNeighbor = new moe.liar.yangworldmap.terrain.MapColumn(0, -1, 62, "minecraft:stone", "minecraft:plains", 0, openLight, 1L, 0xffa0a0a0, "minecraft:stone", 0xa0a0a0, 0, 0xa0a0a0, "stone", 0xffffff, 0);
        var higherNeighbor = new moe.liar.yangworldmap.terrain.MapColumn(0, -1, 66, "minecraft:stone", "minecraft:plains", 0, openLight, 1L, 0xffa0a0a0, "minecraft:stone", 0xa0a0a0, 0, 0xa0a0a0, "stone", 0xffffff, 0);
        Object lowerNb = java.lang.reflect.Proxy.newProxyInstance(bcType.getClassLoader(), new Class<?>[]{neighborsType}, (proxy, m, args) -> lowerNeighbor);
        Object higherNb = java.lang.reflect.Proxy.newProxyInstance(bcType.getClassLoader(), new Class<?>[]{neighborsType}, (proxy, m, args) -> higherNeighbor);
        int flatShaded = (int) colorUnlitMethod.invoke(bc, openCol, -1, 16, slopeReq, noNeighbors) & 255;
        int sunlitSlope = (int) colorUnlitMethod.invoke(bc, openCol, -1, 16, slopeReq, lowerNb) & 255;
        int darkSlope = (int) colorUnlitMethod.invoke(bc, openCol, -1, 16, slopeReq, higherNb) & 255;
        check(sunlitSlope > flatShaded && flatShaded > darkSlope && (flatShaded - darkSlope) >= (sunlitSlope - flatShaded),
                "Asymmetric slope shading brightens sunlit slopes and deepens cliffs more sharply");

        // 2b. BlockColors lazyMissCount increments once per unseen stateKey; pendingHitCount tracks every hit until resolved.
        var completeField = bcType.getDeclaredField("complete");
        completeField.setAccessible(true);
        completeField.setBoolean(bc, true);
        var lazyMissMethod = method(bcType, "lazyMissCount");
        var pendingHitMethod = method(bcType, "pendingHitCount");
        var pendingLazyField = bcType.getDeclaredField("pendingLazy");
        pendingLazyField.setAccessible(true);
        long missesBefore = (long) lazyMissMethod.invoke(bc);
        long pendingBefore = (long) pendingHitMethod.invoke(bc);
        var texReq = new TerrainEngine.ViewRequest("texture", "color", false, false, false, false, 15);
        var lazyCol = new moe.liar.yangworldmap.terrain.MapColumn(0, 0, 64, "test:mod_block", "minecraft:plains", 0, openLight, 1L, 0xffa0a0a0, "test:mod_block", 0xa0a0a0, 0, 0xa0a0a0, "Block{test:mod_block}", 0xffffff, 0);
        colorMethod.invoke(bc, lazyCol, -1, 16, texReq, noNeighbors);
        colorMethod.invoke(bc, lazyCol, -1, 16, texReq, noNeighbors);
        check((long) lazyMissMethod.invoke(bc) == missesBefore + 1, "BlockColors.lazyMissCount increments once per unseen stateKey");
        check((long) pendingHitMethod.invoke(bc) == pendingBefore + 2, "BlockColors.pendingHitCount increments for subsequent tiles hitting an unresolved stateKey");
        ((Set<String>) pendingLazyField.get(bc)).remove("Block{test:mod_block}");
        colorMethod.invoke(bc, lazyCol, -1, 16, texReq, noNeighbors);
        check((long) pendingHitMethod.invoke(bc) == pendingBefore + 2, "BlockColors.pendingHitCount stops incrementing once stateKey finishes sampling");

        // 2c. ViewRequest.cacheKey(lod) shares opaqueCoverage at LOD 0 and distinguishes it at LOD >= 1.
        var reqOpaque = new TerrainEngine.ViewRequest("texture", "color", true, false, false, true, 12);
        var reqCutout = new TerrainEngine.ViewRequest("texture", "color", true, false, false, false, 4);
        check(reqOpaque.cacheKey(0).equals(reqCutout.cacheKey(0)), "LOD 0 cacheKey shares slot across opaqueCoverage and lighting levels");
        check(!reqOpaque.cacheKey(1).equals(reqCutout.cacheKey(1)), "LOD >= 1 cacheKey keeps opaqueCoverage distinct");

        // 2d. Zero-allocation writeRegionSnapshots produces a v3 file identical in content to writeRegion.
        Files.createDirectories(root);
        Path snapFile = root.resolve("snap_0_0.ywm");
        var snapChunks = (Object[]) method(colsType, "copyChunkSnapshots").invoke(cols);
        var summaryObj = method(colsType, "summary", long.class).invoke(cols, 1L);
        int snapCount = (int) field(summaryObj, "count");
        var tfType = Class.forName("moe.liar.yangworldmap.terrain.TerrainFiles");
        var writeSnap = method(tfType, "writeRegionSnapshots", DataOutputStream.class, snapChunks.getClass(), int.class);
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(snapFile)))) {
            writeSnap.invoke(null, out, snapChunks, snapCount);
        }
        Object readBack = colsCtor.newInstance();
        Class<?> gateType = Class.forName("moe.liar.yangworldmap.terrain.TerrainFiles$LoadGate");
        Object openGate = java.lang.reflect.Proxy.newProxyInstance(gateType.getClassLoader(), new Class<?>[]{gateType},
                (proxy, m, args) -> m.getName().equals("admit") ? Boolean.TRUE : null);
        var readRegion = method(tfType, "readRegion", Path.class, int.class, int.class, long.class, gateType, colsType, java.util.function.IntBinaryOperator.class);
        java.util.function.IntBinaryOperator idxOp = (x, z) -> Math.floorMod(z, 512) * 512 + Math.floorMod(x, 512);
        check("OK".equals(readRegion.invoke(null, snapFile, 0, 0, 10000L, openGate, readBack, idxOp).toString()),
                "writeRegionSnapshots output parses cleanly with readRegion");
        var snapRt = (moe.liar.yangworldmap.terrain.MapColumn) get.invoke(readBack, (int) idx.invoke(null, 5, 7));
        check(snapRt != null && snapRt.blockLight() == 9 && snapRt.skyLight() == 12
                        && snapRt.recordedAt() == 999L && snapRt.caveDepth() == 3 && snapRt.spans().equals(List.of(span)),
                "writeRegionSnapshots preserves packed light, caveDepth, mixed recordedAt, and spans");

        // 3. Continuous cave downward floor scan.
        Class<?> csType = Class.forName("moe.liar.yangworldmap.terrain.ColumnScanner");
        var caveFloor = method(csType, "findContinuousCaveFloor", int.class, int.class, java.util.function.IntPredicate.class, java.util.function.IntPredicate.class);
        int foundFloor = (int) caveFloor.invoke(null, 40, -64, (java.util.function.IntPredicate) y -> y <= 20, (java.util.function.IntPredicate) y -> y > 20);
        check(foundFloor == 20, "Continuous cave scan finds floor 20 blocks below band bottom (got " + foundFloor + ")");
        int missingFloor = (int) caveFloor.invoke(null, 40, -64, (java.util.function.IntPredicate) y -> y <= -30, (java.util.function.IntPredicate) y -> y > -30);
        check(missingFloor == Integer.MIN_VALUE, "Continuous cave scan respects MAX_CAVE_FLOOR_SCAN bound");

        // 4. Disk-backed bottom-up LOD 1 & LOD 2 pyramid without reloading .ywm files.
        String owner = "pyramid-inst", dim = "minecraft:overworld";
        Path dir = root.resolve("terrain").resolve(hash(owner)).resolve(hash(dim)).resolve("surface");
        Files.createDirectories(dir);
        for (int rx = 0; rx <= 1; rx++) {
            Path file = dir.resolve(rx + "_0.ywm");
            int rgb = rx == 0 ? 0x4080c0 : 0xc08040;
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
                out.writeInt(0x59574d54); out.writeInt(2);
                try (var data = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(out)))) {
                    data.writeInt(3);
                    for (String v : List.of("minecraft:stone", "minecraft:plains", "stone-state")) data.writeUTF(v);
                    data.writeInt(256);
                    for (int lz = 0; lz < 16; lz++) for (int lx = 0; lx < 16; lx++) {
                        data.writeInt(rx * 512 + lx); data.writeInt(lz); data.writeInt(64);
                        data.writeInt(0); data.writeInt(0); data.writeInt(0); data.writeInt(openLight); data.writeLong(100L);
                        data.writeInt(0); data.writeInt(rgb); data.writeInt(0x334455); data.writeInt(rgb);
                        data.writeInt(2); data.writeInt(0xffffff); data.writeInt(0);
                    }
                }
            }
        }
        try (TerrainEngine engine = new TerrainEngine(root)) {
            engine.activate(owner, dim);
            var worker = (java.util.concurrent.ExecutorService) field(engine, "worker");
            var tileKeyType = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$TileKey");
            Object flat = field(engine, "flatTiles");
            Class<?> flatType = flat.getClass();
            var requestTile = method(flatType, "requestTile", tileKeyType, TerrainEngine.ViewRequest.class, long.class);
            var tileStamp = method(TerrainEngine.class, "tileStamp", tileKeyType);
            Queue<Object> readyTiles = (Queue<Object>) field(flat, "readyTiles");
            var nightReq = new TerrainEngine.ViewRequest("map", "color", false, false, false, true, 4);
            for (int rx = 0; rx <= 1; rx++) {
                Object ck = construct(tileKeyType, dim, -1, 0, rx, 0, nightReq.cacheKey(0));
                requestTile.invoke(flat, ck, nightReq, (long) tileStamp.invoke(engine, ck));
            }
            worker.submit(() -> {}).get();
            engine.flushResult(); // Persist v5 LOD 0 tiles written even at night!
            readyTiles.clear();
            ((Map<?, ?>) field(engine, "regions")).clear();
            method(TerrainEngine.class, "clearFlatPixelCache").invoke(engine);
            method(TerrainEngine.class, "publishTerrain").invoke(engine);
            // Keep raw .ywm files for stamp verification, and assert regions stays EMPTY while LOD 1 & LOD 2 read purely from disk .tile v5.
            Object lod1Key = construct(tileKeyType, dim, -1, 1, 0, 0, nightReq.cacheKey());
            requestTile.invoke(flat, lod1Key, nightReq, (long) tileStamp.invoke(engine, lod1Key));
            worker.submit(() -> {}).get();
            engine.flushResult();
            Object lod1Tile = readyTiles.poll();
            check(lod1Tile != null && (boolean) field(lod1Tile, "any") && (int) field(lod1Tile, "lightingLevel") == 4,
                    "Disk-backed LOD 1 pyramid builds cleanly from v5 LOD 0 night tiles");
            check(((Map<?, ?>) field(engine, "regions")).isEmpty(),
                    "LOD 1 pyramid never decodes raw .ywm regions when v5 child tiles exist on disk");
            readyTiles.clear();
            method(TerrainEngine.class, "clearFlatPixelCache").invoke(engine);
            Object lod2Key = construct(tileKeyType, dim, -1, 2, 0, 0, nightReq.cacheKey());
            requestTile.invoke(flat, lod2Key, nightReq, (long) tileStamp.invoke(engine, lod2Key));
            worker.submit(() -> {}).get();
            Object lod2Tile = readyTiles.poll();
            check(lod2Tile != null && (boolean) field(lod2Tile, "any") && (int) field(lod2Tile, "lightingLevel") == 4,
                    "Disk-backed LOD 2 pyramid builds cleanly from v5 LOD 1 tile");
            check(((Map<?, ?>) field(engine, "regions")).isEmpty(),
                    "LOD 2 pyramid never decodes raw .ywm regions when v5 child tile exists on disk");

            // 5. Cooperative pyramid yields cleanly (returns partial empty sentinel instead of null) when a non-empty child needs a cold build and coldBudget == 0.
            Files.copy(dir.resolve("0_0.ywm"), dir.resolve("4_0.ywm"));
            method(TerrainEngine.class, "clearPendingTileWrites").invoke(engine); // clears DirIndex so 4_0.ywm is discovered
            var buildPyramid = method(flatType, "buildPyramidFlatTile",
                    tileKeyType, TerrainEngine.ViewRequest.class, String.class, int.class,
                    long.class, long.class, long.class, boolean.class, boolean.class, boolean.class, int[].class);
            long gen = ((java.util.concurrent.atomic.AtomicLong) field(engine, "generation")).get();
            long epoch = engine.terrainEpoch();
            long cStamp = (long) field(engine, "colorStamp");
            Object coldLod2 = construct(tileKeyType, dim, -1, 2, 1, 0, nightReq.cacheKey(2));
            Object yielded = buildPyramid.invoke(flat, coldLod2, nightReq, owner, 16, gen, epoch, cStamp, false, true, false, new int[]{0});
            check(yielded != null && (boolean) field(yielded, "partial") && !(boolean) field(yielded, "any"),
                    "Cooperative LOD >= 2 pyramid yields partial empty sentinel instead of discarding sibling quadrants");
            check(((Map<?, ?>) field(engine, "regions")).isEmpty(), "Cooperative yield did not decode raw .ywm region when coldBudget == 0");

            // 6. Verify legacy v3 file backward-compatibility read AND v4 compact round-trip + hierarchical LOD 2 stamp update.
            Path v3File = root.resolve("legacy_v3_0_0.ywm");
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(v3File)))) {
                out.writeInt(0x59574d54); out.writeInt(3);
                try (var data = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(out)))) {
                    data.writeInt(3);
                    for (String v : List.of("minecraft:stone", "minecraft:plains", "stone-state")) data.writeUTF(v);
                    data.writeInt(1);
                    data.writeInt(3); data.writeInt(4); data.writeInt(70);
                    data.writeInt(0); data.writeInt(1); data.writeInt(0); data.writeInt(openLight); data.writeLong(1234L);
                    data.writeInt(0); data.writeInt(0x405060); data.writeInt(0x304050); data.writeInt(0x405060);
                    data.writeInt(2); data.writeInt(0xffffff); data.writeInt(5);
                    data.writeByte(0); // 0 spans
                }
            }
            Object v3Cols = colsCtor.newInstance();
            check("OK".equals(readRegion.invoke(null, v3File, 0, 0, 10000L, openGate, v3Cols, idxOp).toString()),
                    "Legacy v3 .ywm remains readable under v4 engine");
            var v3Rt = (moe.liar.yangworldmap.terrain.MapColumn) get.invoke(v3Cols, (int) idx.invoke(null, 3, 4));
            check(v3Rt != null && v3Rt.height() == 70 && v3Rt.caveDepth() == 5 && v3Rt.recordedAt() == 1234L,
                    "Legacy v3 column fields round-trip accurately");

            // 7. Verify hierarchical branch stamp detects a single-region modification at LOD 2.
            var lod2Source = engine.renderTileSource("flat", dim, -1, "v4check", nightReq, 2, 0, 0, 0, 0, 2047, 2047);
            var stampBefore = engine.renderTileSourceStamp(lod2Source);
            var stampRepeat = engine.renderTileSourceStamp(lod2Source);
            check(stampBefore.revision() == stampRepeat.revision(), "Hierarchical LOD 2 stamp is deterministic on cache hit");
            Files.copy(dir.resolve("0_0.ywm"), dir.resolve("2_2.ywm"));
            var invalidateMethod = method(Class.forName("moe.liar.yangworldmap.terrain.RenderTileDiskCache"), "invalidateRegion",
                    Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key"));
            var keyType = Class.forName("moe.liar.yangworldmap.terrain.TerrainEngine$Key");
            invalidateMethod.invoke(field(engine, "renderTileCache"), construct(keyType, owner, dim, -1, 16, 2, 2));
            var stampAfter = engine.renderTileSourceStamp(lod2Source);
            check(stampAfter.revision() != stampBefore.revision(), "Hierarchical LOD 2 stamp updates when a child region is invalidated");

            // 8. Verify dynamic height view does not clip above Y=320, semantic biome colors, and bathymetric slope shading.
            var heightView = new TerrainEngine.ViewRequest("vanilla", "height", false, false, false, true, -1);
            var col320 = new moe.liar.yangworldmap.terrain.MapColumn(0, 0, 320, "minecraft:stone", "minecraft:plains", 0, openLight, 1L, 0xff808080, "minecraft:stone", 0x808080, 0x334455, 0x808080, "s", 0xffffff, 0);
            var col512 = new moe.liar.yangworldmap.terrain.MapColumn(0, 0, 512, "minecraft:stone", "minecraft:plains", 0, openLight, 1L, 0xff808080, "minecraft:stone", 0x808080, 0x334455, 0x808080, "s", 0xffffff, 0);
            var colorDyn = method(bc.getClass(), "color", moe.liar.yangworldmap.terrain.MapColumn.class, int.class, int.class,
                    TerrainEngine.ViewRequest.class, Class.forName("moe.liar.yangworldmap.terrain.BlockColors$Neighbors"), int.class, int.class);
            Object emptyNeighbors = java.lang.reflect.Proxy.newProxyInstance(bc.getClass().getClassLoader(),
                    new Class<?>[]{Class.forName("moe.liar.yangworldmap.terrain.BlockColors$Neighbors")}, (p, m, a) -> null);
            int h320 = (int) colorDyn.invoke(bc, col320, -1, 16, heightView, emptyNeighbors, -64, 512) & 255;
            int h512 = (int) colorDyn.invoke(bc, col512, -1, 16, heightView, emptyNeighbors, -64, 512) & 255;
            check(h512 > h320 && h512 == 255, "Dynamic [minY, maxY] height view distinguishes Y=320 and Y=512");

            var biomeView = new TerrainEngine.ViewRequest("vanilla", "biome", false, false, false, true, -1);
            var oceanCol = new moe.liar.yangworldmap.terrain.MapColumn(0, 0, 62, "minecraft:water", "minecraft:deep_ocean", 20, openLight, 1L, 0xff3366aa, "minecraft:sand", 0xd0c080, 0x3366aa, 0x3366aa, "s", 0xffffff, 0);
            var desertCol = new moe.liar.yangworldmap.terrain.MapColumn(0, 0, 68, "minecraft:sand", "minecraft:desert", 0, openLight, 1L, 0xffd0c080, "minecraft:sand", 0xd0c080, 0x3366aa, 0xd0c080, "s", 0xffffff, 0);
            int oceanRgb = (int) colorDyn.invoke(bc, oceanCol, -1, 16, biomeView, emptyNeighbors, -64, 320);
            int desertRgb = (int) colorDyn.invoke(bc, desertCol, -1, 16, biomeView, emptyNeighbors, -64, 320);
            check((oceanRgb & 255) > ((oceanRgb >> 16) & 255) + 40, "Semantic biome color renders deep ocean blue");
            check(((desertRgb >> 16) & 255) > (desertRgb & 255) + 40, "Semantic biome color renders desert warm/yellow");

            var shadeView = new TerrainEngine.ViewRequest("vanilla", "color", true, false, false, true, 15);
            var deepSea = new moe.liar.yangworldmap.terrain.MapColumn(1, 1, 62, "minecraft:water", "minecraft:deep_ocean", 30, openLight, 1L, 0xff3366aa, "minecraft:sand", 0x808080, 0x2050a0, 0x808080, "s", 0xffffff, 0);
            var shallowNeighbor = new moe.liar.yangworldmap.terrain.MapColumn(1, 0, 62, "minecraft:water", "minecraft:deep_ocean", 5, openLight, 1L, 0xff3366aa, "minecraft:sand", 0x808080, 0x2050a0, 0x808080, "s", 0xffffff, 0);
            Object slopeN = java.lang.reflect.Proxy.newProxyInstance(bc.getClass().getClassLoader(),
                    new Class<?>[]{Class.forName("moe.liar.yangworldmap.terrain.BlockColors$Neighbors")},
                    (p, m, a) -> shallowNeighbor);
            int flatSeaPx = (int) colorDyn.invoke(bc, deepSea, -1, 16, shadeView, emptyNeighbors, -64, 320);
            int slopedSeaPx = (int) colorDyn.invoke(bc, deepSea, -1, 16, shadeView, slopeN, -64, 320);
            check(flatSeaPx != slopedSeaPx, "Underwater bathymetric slope shading differentiates seabed gradients");

            // 9. Verify downsampled export (blocksPerPixel = 2) and async bounds.
            int[] asyncBounds = engine.recordedHorizontalBoundsAsync(dim, -1).get();
            check(asyncBounds != null && asyncBounds[0] == 0 && asyncBounds[1] == 0,
                    "recordedHorizontalBoundsAsync returns disk-backed explored bounds");
            Path downPng = root.resolve("downsampled.png");
            var downOpts = new TerrainEngine.ExportOptions(shadeView, false, true, List.of(), List.of(), List.of(), 2);
            engine.exportRegion(downPng, -1, 0, 0, 63, 63, downOpts).get();
            var downImg = javax.imageio.ImageIO.read(downPng.toFile());
            check(downImg != null && downImg.getWidth() == 32 && downImg.getHeight() == 32,
                    "Downsampled export (scale=2) outputs 32x32 image for 64x64 block range");

            // 10. Regression: LOD 2 west-border stamp includes all 64 rows (rx=-1, rz=0..63), not just row 0.
            var westBorderSrc = engine.renderTileSource("flat", dim, -1, "westborder", nightReq, 2, 0, 0, -1, 0, 0, 63 * 512);
            var wbBefore = engine.renderTileSourceStamp(westBorderSrc);
            Files.copy(dir.resolve("0_0.ywm"), dir.resolve("-1_2.ywm"));
            invalidateMethod.invoke(field(engine, "renderTileCache"), construct(keyType, owner, dim, -1, 16, -1, 2));
            var wbAfter = engine.renderTileSourceStamp(westBorderSrc);
            check(wbAfter.revision() != wbBefore.revision(), "Hierarchical stamp includes west neighbor row (-1, 2) when xSpan < zSpan");

            // 11. Regression: v4 rejects duplicate chunk index, mismatched baseX, and span for absent column.
            Path dupCi = root.resolve("v4_dup_ci.ywm");
            writeTestV4(dupCi, 0, 0, 0, 0, true, 0);
            boolean dupFailed = false;
            try { readRegion.invoke(null, dupCi, 0, 0, 10000L, openGate, colsCtor.newInstance(), idxOp); }
            catch (java.lang.reflect.InvocationTargetException ex) { dupFailed = ex.getCause() instanceof IOException; }
            check(dupFailed, "v4 reader rejects duplicate chunk index");

            Path badBase = root.resolve("v4_bad_base.ywm");
            writeTestV4(badBase, 0, 16, 0, 0, false, 0);
            boolean baseFailed = false;
            try { readRegion.invoke(null, badBase, 0, 0, 10000L, openGate, colsCtor.newInstance(), idxOp); }
            catch (java.lang.reflect.InvocationTargetException ex) { baseFailed = ex.getCause() instanceof IOException; }
            check(baseFailed, "v4 reader rejects mismatched chunk baseX/baseZ");

            Path absentSpan = root.resolve("v4_absent_span.ywm");
            writeTestV4(absentSpan, 0, 0, 0, 5, false, 1);
            boolean spanFailed = false;
            try { readRegion.invoke(null, absentSpan, 0, 0, 10000L, openGate, colsCtor.newInstance(), idxOp); }
            catch (java.lang.reflect.InvocationTargetException ex) { spanFailed = ex.getCause() instanceof IOException; }
            check(spanFailed, "v4 reader rejects span targeting an absent column");

            // 12. Regression: biomeColor does not misclassify terralith:lavender_forest as End violet.
            var biomeColorMethod = method(bc.getClass(), "biomeColor", String.class);
            int lavRgb = (int) biomeColorMethod.invoke(bc, "terralith:lavender_forest");
            int lavR = (lavRgb >> 16) & 255, lavG = (lavRgb >> 8) & 255, lavB = lavRgb & 255;
            check(lavG > lavR && lavG > lavB, "biomeColor(terralith:lavender_forest) renders forest green, not End violet: " + Integer.toHexString(lavRgb));

            // 13. Regression: unaligned cross-region downsampled export (scale=2) blends (-1,-1) and (0,0) into pixel (0,0).
            var writeReg = method(Class.forName("moe.liar.yangworldmap.terrain.TerrainFiles"), "writeRegion", DataOutputStream.class, java.util.Collection.class);
            var redCol = new moe.liar.yangworldmap.terrain.MapColumn(-1, -1, 64, "minecraft:stone", "minecraft:plains", 0, openLight, 1L, 0xffff0000, "minecraft:stone", 0xff0000, 0x204080, 0xff0000, "s", 0xffffff, 0);
            var blueCol = new moe.liar.yangworldmap.terrain.MapColumn(0, 0, 64, "minecraft:stone", "minecraft:plains", 0, openLight, 1L, 0xff0000ff, "minecraft:stone", 0x0000ff, 0x204080, 0x0000ff, "s", 0xffffff, 0);
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(dir.resolve("-1_-1.ywm"))))) {
                writeReg.invoke(null, out, List.of(redCol));
            }
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(dir.resolve("0_0.ywm"))))) {
                writeReg.invoke(null, out, List.of(blueCol));
            }
            var plainView = new TerrainEngine.ViewRequest("vanilla", "color", false, false, false, false, -1);
            Path crossPng = root.resolve("cross_downsampled.png");
            engine.exportRegion(crossPng, -1, -1, -1, 2, 2, new TerrainEngine.ExportOptions(plainView, false, true, List.of(), List.of(), List.of(), 2)).get();
            var crossImg = javax.imageio.ImageIO.read(crossPng.toFile());
            int blended = crossImg.getRGB(0, 0);
            int br = (blended >> 16) & 255, bb = blended & 255;
            check(br > 100 && bb > 100, "Unaligned cross-region export blends (-1,-1) red and (0,0) blue into pixel (0,0): " + Integer.toHexString(blended));

            // 14. Regression: effectiveSurfaceLight heals legacy sky==0 on open-sky surface without touching sky==2 or ceilinged dims.
            var healLight = method(TerrainEngine.class, "effectiveSurfaceLight", int.class, int.class, boolean.class);
            int legacyZero = moe.liar.yangworldmap.terrain.MapColumn.packLight(4, 0);
            int healed = (int) healLight.invoke(null, legacyZero, -1, true);
            check((healed & 0x0f) == 4 && ((healed >>> 4) & 0x0f) == 15,
                    "effectiveSurfaceLight heals legacy sky==0 on open-sky surface to sky==15");
            int treeShade = moe.liar.yangworldmap.terrain.MapColumn.packLight(0, 2);
            check((int) healLight.invoke(null, treeShade, -1, true) == treeShade,
                    "effectiveSurfaceLight preserves legitimate sky==2 shade");
            check((int) healLight.invoke(null, legacyZero, -1, false) == legacyZero,
                    "effectiveSurfaceLight preserves sky==0 in ceilinged/nether dimension");

            // 15. Regression: exportRegion heals legacy sky==0 open-sky columns so PNG matches daytime map brightness.
            var darkLegacyCol = new moe.liar.yangworldmap.terrain.MapColumn(2, 2, 64, "minecraft:stone", "minecraft:plains", 0, legacyZero, 1L, 0xffc0c0c0, "minecraft:stone", 0xc0c0c0, 0x204080, 0xc0c0c0, "s", 0xffffff, 0);
            var brightDayCol = new moe.liar.yangworldmap.terrain.MapColumn(3, 2, 64, "minecraft:stone", "minecraft:plains", 0, openLight, 1L, 0xffc0c0c0, "minecraft:stone", 0xc0c0c0, 0x204080, 0xc0c0c0, "s", 0xffffff, 0);
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(dir.resolve("0_0.ywm"))))) {
                writeReg.invoke(null, out, List.of(darkLegacyCol, brightDayCol));
            }
            Path healedPng = root.resolve("healed_export.png");
            var dayView = new TerrainEngine.ViewRequest("vanilla", "color", false, false, false, true, 15);
            engine.exportRegion(healedPng, -1, 2, 2, 3, 2, new TerrainEngine.ExportOptions(dayView, false, false, List.of(), List.of(), List.of(), 1)).get();
            var healedImg = javax.imageio.ImageIO.read(healedPng.toFile());
            int healedLeft = healedImg.getRGB(0, 0), healedRight = healedImg.getRGB(1, 0);
            check(healedLeft == healedRight,
                    "exportRegion heals legacy sky==0 open-sky column to match daytime sky==15: "
                            + Integer.toHexString(healedLeft) + " vs " + Integer.toHexString(healedRight));
        }
    }

    private static void verifyIsometricStreamingAndPick(Path root) throws Exception {
        String dim = "minecraft:overworld";
        String inst = "inst-iso";
        Path dir = root.resolve("terrain").resolve(hash(inst)).resolve(hash(dim)).resolve("surface");
        Files.createDirectories(dir);
        TerrainEngine.ViewRequest unlitReq = new TerrainEngine.ViewRequest("vanilla", "color", true, false, false, true, -1);
        TerrainEngine.ViewRequest dayReq = new TerrainEngine.ViewRequest("vanilla", "color", true, false, false, true, 15);
        var writeReg = method(Class.forName("moe.liar.yangworldmap.terrain.TerrainFiles"), "writeRegion", DataOutputStream.class, java.util.Collection.class);
        var col1 = new moe.liar.yangworldmap.terrain.MapColumn(10, 10, 70, "minecraft:grass_block", "minecraft:plains", 0,
                moe.liar.yangworldmap.terrain.MapColumn.packLight(0, 0), 1L, 0, "minecraft:grass_block", 0x44aa44, 0x3366cc, 0x44aa44, "", 0xffffff, 0);
        var col2 = new moe.liar.yangworldmap.terrain.MapColumn(520, 10, 80, "minecraft:stone", "minecraft:mountains", 0,
                moe.liar.yangworldmap.terrain.MapColumn.packLight(4, 15), 1L, 0, "minecraft:stone", 0x888888, 0x3366cc, 0x888888, "", 0xffffff, 0);
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(dir.resolve("0_0.ywm"))))) {
            writeReg.invoke(null, out, List.of(col1));
        }
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(dir.resolve("1_0.ywm"))))) {
            writeReg.invoke(null, out, List.of(col2));
        }

        // 1. collectDepthBand matches exact depth filtering in all 4 orientations.
        Class<?> rcClass = Class.forName("moe.liar.yangworldmap.terrain.RegionColumns");
        var rcCtor = rcClass.getDeclaredConstructor();
        rcCtor.setAccessible(true);
        Object rc = rcCtor.newInstance();
        var put = method(rcClass, "put", int.class, moe.liar.yangworldmap.terrain.MapColumn.class);
        put.invoke(rc, 10 * 512 + 10, new moe.liar.yangworldmap.terrain.MapColumn(10, 10, 70, "minecraft:stone", "minecraft:plains", 0, 15, 1L, 0, "minecraft:stone", 0x808080, 0x334455, 0x808080, "", 0xffffff, 0));
        put.invoke(rc, 10 * 512 + 30, new moe.liar.yangworldmap.terrain.MapColumn(30, 10, 72, "minecraft:stone", "minecraft:plains", 0, 15, 1L, 0, "minecraft:stone", 0x808080, 0x334455, 0x808080, "", 0xffffff, 0));
        put.invoke(rc, 40 * 512 + 25, new moe.liar.yangworldmap.terrain.MapColumn(25, 40, 68, "minecraft:stone", "minecraft:plains", 0, 15, 1L, 0, "minecraft:stone", 0x808080, 0x334455, 0x808080, "", 0xffffff, 0));
        var collectBand = method(rcClass, "collectDepthBand", int.class, int.class, int.class, int.class, int.class, int.class, int.class, long.class, long.class, java.util.function.Consumer.class);
        var collectAll = method(rcClass, "collect", int.class, int.class, int.class, int.class, java.util.function.Consumer.class);
        for (int o = 0; o < 4; o++) {
            final int ori = o;
            long dTarget = moe.liar.yangworldmap.core.MapProjection.isometricDepth(30, 10, ori);
            List<moe.liar.yangworldmap.terrain.MapColumn> band = new ArrayList<>();
            collectBand.invoke(rc, 0, 0, 511, 511, 0, 0, ori, dTarget, dTarget, (java.util.function.Consumer<moe.liar.yangworldmap.terrain.MapColumn>) band::add);
            List<moe.liar.yangworldmap.terrain.MapColumn> ref = new ArrayList<>();
            collectAll.invoke(rc, 0, 0, 511, 511, (java.util.function.Consumer<moe.liar.yangworldmap.terrain.MapColumn>) c -> {
                if (moe.liar.yangworldmap.core.MapProjection.isometricDepth(c.x(), c.z(), ori) == dTarget) ref.add(c);
            });
            check(band.size() == ref.size() && band.containsAll(ref),
                    "collectDepthBand matches full depth filter for orientation " + ori);
        }

        try (TerrainEngine engine = new TerrainEngine(root)) {
            engine.activate(inst, dim);
            // 2. renderIsoDepthBatch streams across unloaded regions and heals open-sky sky==0 light.
            Object ws = new Object();
            try {
                long epoch = engine.terrainEpoch();
                List<moe.liar.yangworldmap.terrain.MapColumn> streamed = engine.renderIsoDepthBatch(dim, -1, 0, 0, 600, 64,
                        unlitReq, ws, 4096, 0, 0, 600, epoch, () -> false);
                check(streamed.size() == 2, "renderIsoDepthBatch streams columns across multiple unloaded regions, got " + streamed.size());
                var healed = streamed.stream().filter(c -> c.x() == 10).findFirst().orElseThrow();
                check(healed.skyLight() == 15, "renderIsoDepthBatch preserves healed sky light 15, got " + healed.skyLight());
            } finally {
                moe.liar.yangworldmap.cache.CpuBudget.release(ws);
            }

            // 3. queueRenderTileWrite + readRenderTileRaw round-trips pixels and lightMap for isometric tiles.
            TerrainEngine.TileSource isoSrc = engine.renderTileSource("iso", dim, -1, "test-iso", dayReq.cacheKey(), 0, 0, 0, -1, -1, 512, 512);
            long isoRev = engine.renderTileRevision(isoSrc);
            int[] px = new int[512 * 512];
            byte[] lm = new byte[512 * 512];
            px[0] = 0xff33aa55;
            lm[0] = moe.liar.yangworldmap.terrain.MapColumn.packLightByte(moe.liar.yangworldmap.terrain.MapColumn.packLight(6, 15), true);
            engine.queueRenderTileWrite(isoSrc, 0, isoRev, px, lm, true);
            engine.flushResult();
            TerrainEngine.RawRenderTile raw = engine.readRenderTileRaw(isoSrc, false);
            check(raw != null && raw.current() && raw.pixels().length == px.length && raw.pixels()[0] == 0xff33aa55
                    && raw.lightMap() != null && raw.lightMap()[0] == lm[0],
                    "Isometric queueRenderTileWrite/readRenderTileRaw preserves unlit pixels and lightMap");

            // 4. pickIsometric finds the column and stops early via single lock.
            double[] proj = moe.liar.yangworldmap.core.MapProjection.projectIso(0, 0, 10, 10, 1.0, 1.0, 0, 10, 10, 70);
            double[] hit = engine.pickIsometric(dim, -64, 319, 10, 10, proj[0] / 2.0, proj[1], 0, 1.0,
                    (wx, wz, col, lookup) -> wx == 10 && wz == 10 ? col.height() : Double.NEGATIVE_INFINITY);
            check(hit != null && hit[0] == 10 && hit[1] == 10 && hit[2] == 70,
                    "pickIsometric locates target column with single-lock top-down scan");
        }
    }

    private static void writeTestV4(Path file, int ci, int baseX, int baseZ, int spanSi, boolean duplicateChunk, int spanCount) throws IOException {
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
            out.writeInt(0x59574d54); out.writeInt(4);
            try (var data = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(out)))) {
                data.writeInt(1); data.writeUTF("s");
                data.writeInt(duplicateChunk ? 2 : 1);
                data.writeInt(duplicateChunk ? 2 : 1);
                int chunks = duplicateChunk ? 2 : 1;
                for (int c = 0; c < chunks; c++) {
                    data.writeShort(ci);
                    data.writeInt(baseX); data.writeInt(baseZ);
                    data.writeLong(1L);
                    data.writeLong(1L); data.writeLong(0L); data.writeLong(0L); data.writeLong(0L);
                    data.writeShort(1);
                    data.writeBoolean(true);
                    data.writeInt(0); data.writeInt(0); data.writeInt(0); data.writeInt(0);
                    data.writeInt(0x808080); data.writeInt(0x334455); data.writeInt(0x808080); data.writeInt(0xffffff);
                    data.writeByte(spanCount > 0 ? 4 : 0);
                    data.writeShort(64); data.writeShort(0); data.writeShort(0); data.writeByte(0);
                    if (spanCount > 0) {
                        data.writeShort(1);
                        data.writeByte(spanSi);
                        data.writeByte(spanCount);
                        for (int s = 0; s < spanCount; s++) {
                            data.writeInt(64); data.writeInt(60);
                            data.writeInt(0); data.writeInt(0);
                            data.writeInt(0x808080); data.writeInt(0x808080); data.writeInt(0xffffff);
                            data.writeInt(0); data.writeInt(0);
                            data.writeByte(1);
                        }
                    }
                }
            }
        }
    }
}
