package moe.liar.yangworldmap.client.render;

import com.mojang.blaze3d.platform.NativeImage;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import moe.liar.yangworldmap.cache.CpuBudget;
import moe.liar.yangworldmap.cache.GpuBudget;
import moe.liar.yangworldmap.client.platform.DynamicMapTexture;
import moe.liar.yangworldmap.core.MapProjection;
import moe.liar.yangworldmap.terrain.BlockColors;
import moe.liar.yangworldmap.terrain.MapColumn;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

/** Screen-space isometric tiles with disk pyramid reuse, cooperative builds, streaming region loading and relighting. */
final class IsometricCache implements AutoCloseable {
    private static final int SIZE=512, MAX_LOD=4, MAX_PENDING=16, UPLOADS_PER_FRAME=4, SUSPENDED_MAX_TILES=24;
    private static final int COLD_BUILD_BUDGET=4, DEPTH_BATCH_SIZE=64;
    private static final int[] EMPTY_PIXELS=new int[0];
    static int suspendedMaxTiles() { return SUSPENDED_MAX_TILES; }
    private static final long BYTES=(long)SIZE*SIZE*4;
    private static final AtomicLong IDS=new AtomicLong();
    private static final AtomicLong WORKER_IDS=new AtomicLong();
    private static final int WORKER_THREADS=Math.max(2,Math.min(3,Runtime.getRuntime().availableProcessors()/2));
    private static final ThreadPoolExecutor WORKER=new ThreadPoolExecutor(WORKER_THREADS,WORKER_THREADS,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),r->{Thread t=new Thread(r,"ywm-isometric-"+WORKER_IDS.incrementAndGet());t.setDaemon(true);return t;});
    private record View(TerrainEngine terrain,String instance,String dimension,int orientation,double heightScale,int lod,TerrainEngine.ViewRequest request,int minY,int maxY) {}
    private record Key(View view,int x,int y,long revision) {}
    private record LevelData(int[] pixels,byte[] lightMap,boolean empty,boolean partial) {}
    private final CpuBudget.Pixels<Key> levels=new CpuBudget.Pixels<>();
    private final Map<Key,byte[]> levelLights=new LinkedHashMap<>(32,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Key,byte[]> e) { return size()>64; }
    };
    private final Map<Key,Boolean> emptyLevels=new LinkedHashMap<>(64,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Key,Boolean> e) { return size()>2048; }
    };
    private record Done(Key key,long generation,NativeImage image,Object account,boolean empty,boolean diskMiss,boolean retryBackoff,boolean draftColors,boolean partial) {}
    private record Tile(Identifier id,Object account,long builtAt,boolean draftColors,boolean partial) {
        Tile(Identifier id,Object account,boolean draftColors) { this(id,account,System.nanoTime(),draftColors,false); }
    }
    private final LinkedHashMap<Key,Tile> tiles=new LinkedHashMap<>(32,.75f,true);
    private record Position(TerrainEngine terrain,String instance,String dimension,int orientation,double heightScale,TerrainEngine.ViewRequest request,int minY,int maxY,int lod,int x,int y) {}
    private final Map<Position,Key> positions=new HashMap<>();
    private final Map<Position,Integer> descendants=new HashMap<>();
    private final Set<Position> diskChecked=new LinkedHashSet<>();
    private final Map<Position,TerrainEngine.TileSource> sources=new LinkedHashMap<>(64,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Position,TerrainEngine.TileSource> entry) { return size()>512; }
    };
    private final Map<Position,Long> revCache=new HashMap<>();
    private long lastDataRevision=Long.MIN_VALUE;
    private final Map<Position,FutureTask<Void>> tasks=new HashMap<>();
    private final moe.liar.yangworldmap.core.RetryBackoff<Position> retries=new moe.liar.yangworldmap.core.RetryBackoff<>(256,250_000_000L,4_000_000_000L);
    private final Set<Object> pinned=Collections.newSetFromMap(new IdentityHashMap<>());
    private final Queue<Done> completed=new ConcurrentLinkedQueue<>();
    private volatile long generation;
    private volatile boolean closed;
    private View active, old;
    private long terrainEpoch=Long.MIN_VALUE;
    private boolean frameReady;
    private static final org.slf4j.Logger LOG=com.mojang.logging.LogUtils.getLogger();
    private long incompleteSince, lastIncompleteLog;
    private int lastReadyCount;
    /** Visible tiles drawn at full detail, and the total visible; for the status line. */
    int[] progress() { return new int[]{lastReadyCount,lastVisible.size()}; }
    private List<Key> lastVisible=List.of();
    private Map<Key,String> lastReasons=Map.of();
    private volatile String lastFailure="none";
    private volatile long lastWorkspace;
    private final AtomicLong failures=new AtomicLong();
    private String viewportReason="none";
    record Diagnostics(long evictionCount,int protectedRegionCount,int waitingCount,long failureCount,long maxWaitNanos,String lastFailure) { }
    Diagnostics snapshotDiagnostics() {
        var d=active==null ? new TerrainEngine.RenderDiagnostics(0,0,0) : active.terrain.renderDiagnostics();
        return new Diagnostics(d.evictionCount(),d.protectedRegionCount(),0,failures.get(),0L,lastFailure);
    }
    public boolean readyForTesting() { return frameReady && old==null && !tiles.isEmpty(); }
    public String diagnostics() {
        var cpu=CpuBudget.usage();
        long ready=lastReadyCount;
        return "active="+active+" old="+old+" visible="+lastVisible.size()+" ready="+ready+" tiles="+tiles.size()
                +" pending="+tasks.size()+" completed="+completed.size()+" failed="+failures.get()+" failure="+lastFailure+" viewport="+viewportReason
                +" workspace="+lastWorkspace+" cpu="+cpu+" gpu="+GpuBudget.usedBytes()+"/"+GpuBudget.limitBytes()
                +" missing="+lastVisible.stream().filter(k->cached(k.view,k.view.lod,k.x,k.y)==null || lastReasons.containsKey(k)).limit(8).map(k->k+" reason="+lastReasons.getOrDefault(k,"tile pending/upload")).toList();
    }

    static boolean isRelightable(TerrainEngine.ViewRequest request) {
        return request != null && "color".equals(request.mode()) && request.lightingLevel() >= 0;
    }

    static boolean sameViewFamily(View a, View b) {
        return a != null && b != null
                && a.terrain == b.terrain
                && Objects.equals(a.instance, b.instance)
                && Objects.equals(a.dimension, b.dimension)
                && a.orientation == b.orientation
                && Double.compare(a.heightScale, b.heightScale) == 0
                && Objects.equals(a.request, b.request)
                && a.minY == b.minY
                && a.maxY == b.maxY;
    }

    private static boolean samePositionFamily(Position p, View v) {
        return p != null && v != null
                && p.terrain == v.terrain
                && Objects.equals(p.instance, v.instance)
                && Objects.equals(p.dimension, v.dimension)
                && p.orientation == v.orientation
                && Double.compare(p.heightScale, v.heightScale) == 0
                && Objects.equals(p.request, v.request)
                && p.minY == v.minY
                && p.maxY == v.maxY;
    }

    static boolean shouldReadDisk(boolean hasTile, boolean diskChecked, boolean canonicalLighting, boolean sameProjectionTransition) {
        return !hasTile && !diskChecked && (canonicalLighting || !sameProjectionTransition);
    }

    static boolean countsAsReadyCoverage(boolean hasTile, boolean hasTexture, boolean currentRevision, long shownRevision, boolean canonicalLighting) {
        return hasTile && (currentRevision || (hasTexture && (canonicalLighting || shownRevision >= 0)));
    }

    private void pruneSupersededViews(View keepPrimary, View keepSecondary) {
        List<Key> staleKeys = new ArrayList<>();
        for (Key key : tiles.keySet()) {
            if (!sameViewFamily(key.view, keepPrimary) && !sameViewFamily(key.view, keepSecondary)) {
                staleKeys.add(key);
            }
        }
        for (Key key : staleKeys) {
            Tile removed = removeTile(key);
            if (removed != null) release(removed);
        }
        diskChecked.removeIf(p -> !samePositionFamily(p, keepPrimary) && !samePositionFamily(p, keepSecondary));
        sources.keySet().removeIf(p -> !samePositionFamily(p, keepPrimary) && !samePositionFamily(p, keepSecondary));
        revCache.keySet().removeIf(p -> !samePositionFamily(p, keepPrimary) && !samePositionFamily(p, keepSecondary));
    }

    private List<Selection> selectOldFallback(View oldView, View activeView, PixelRect bounds, MapViewState s) {
        if (oldView == null) return List.of();
        List<Key> oldVisible = visible(oldView, bounds, s);
        if (oldView.orientation == activeView.orientation
                && Double.compare(oldView.heightScale, activeView.heightScale) == 0
                && oldView.lod == activeView.lod) {
            List<Key> uncovered = new ArrayList<>(oldVisible.size());
            for (Key k : oldVisible) {
                Key activeKey = cached(activeView, activeView.lod, k.x, k.y);
                if (activeKey == null || activeKey.revision < 0) {
                    uncovered.add(k);
                }
            }
            return select(oldView, uncovered);
        }
        return select(oldView, oldVisible);
    }

    static int[] quantizedHeightBounds(int minY,int maxY) {
        return new int[]{Math.floorDiv(minY,64)*64,Math.floorDiv(maxY,64)*64+63};
    }

    void suspend() {
        synchronized(this) {
            if(closed) return;
            generation++;
            cancelTasks();
            levels.trimTo(32);
            while(levelLights.size()>32) {
                var it=levelLights.entrySet().iterator();
                if(it.hasNext()) { it.next(); it.remove(); } else break;
            }
            emptyLevels.clear();
            old=null;
        }
        for(Object account:pinned) GpuBudget.unpin(account);
        pinned.clear();
        incompleteSince=0;
        int nonEmpty=0;
        for(Tile t:tiles.values()) if(t.id!=null) nonEmpty++;
        while(nonEmpty>SUSPENDED_MAX_TILES) {
            Key oldest=null;
            for(var entry:tiles.entrySet()) {
                if(entry.getValue().id!=null) { oldest=entry.getKey(); break; }
            }
            if(oldest==null) break;
            Tile removed=removeTile(oldest);
            if(removed!=null) { release(removed); nonEmpty--; }
            else break;
        }
    }

    private record RenderPlan(List<Selection> plan,List<Selection> oldPlan,boolean sameProjection) {}

    void render(UiRenderContext out,PixelRect bounds,TerrainEngine terrain,String instance,String dimension,MapViewState s,TerrainEngine.ViewRequest request) {
        if(closed || terrain==null || dimension==null) return;
        for(Object account:pinned) GpuBudget.unpin(account); pinned.clear();
        syncActiveView(terrain,instance,dimension,s,request);
        boolean canonicalLighting=TerrainEngine.isDiskCanonicalLighting(active.dimension,active.request.lightingLevel());
        boolean relightable=isRelightable(active.request);
        boolean sameProjection=old!=null && old.orientation==active.orientation && Double.compare(old.heightScale,active.heightScale)==0;
        List<Key> visible=visible(active,bounds,s);
        if(!visible.equals(lastVisible)) dropOffscreenTasks(visible);
        RenderPlan rp=drainCompletedUploads(visible,bounds,s,new RenderPlan(select(active,visible),selectOldFallback(old,active,bounds,s),sameProjection));
        lastVisible=visible;
        long now=System.nanoTime();
        int readyCount=scheduleVisibleTiles(terrain,dimension,visible,canonicalLighting,relightable,rp.sameProjection,now);
        boolean ready=!visible.isEmpty() && readyCount==visible.size();
        if(old!=null && (ready || (!rp.sameProjection && centerHasTerrain(visible,rp.plan)))) {
            old=null;
            pruneSupersededViews(active,null);
            pinPlans(rp.plan,List.of());
        }
        View displayed=old!=null && !rp.sameProjection ? old : active;
        UnexploredMapBackground.render(out,bounds,s,displayed.orientation);
        if(old!=null && rp.sameProjection) {
            drawView(out,bounds,s,old,rp.oldPlan);
            drawView(out,bounds,s,active,rp.plan);
        } else {
            drawView(out,bounds,s,displayed,old!=null ? rp.oldPlan : rp.plan);
        }
        frameReady=ready;
        lastReadyCount=readyCount;
        if(ready || old!=null) incompleteSince=0;
        else if(incompleteSince==0) incompleteSince=now;
        else if(now-incompleteSince>5_000_000_000L && now-lastIncompleteLog>10_000_000_000L) {
            lastIncompleteLog=now;
            LOG.warn("Isometric view incomplete for {} s: {}",(now-incompleteSince)/1_000_000_000L,diagnostics());
        }
    }

    private void syncActiveView(TerrainEngine terrain,String instance,String dimension,MapViewState s,TerrainEngine.ViewRequest request) {
        double physZoom=s.zoom*MapWidgets.guiScale();
        int lod=Math.max(0,Math.min(MAX_LOD,(int)Math.floor(-Math.log(Math.min(1,physZoom))/Math.log(2))));
        int[] heights=terrain.recordedHeightBounds(dimension,-1);
        if(heights==null) {
            var level=Minecraft.getInstance().level;
            if(level!=null && level.dimension().identifier().toString().equals(dimension)) heights=new int[]{level.getMinY(),level.getMinY()+level.getHeight()-1};
            else heights=new int[]{-64,320};
        }
        int[] quantized=quantizedHeightBounds(heights[0],heights[1]);
        View want=new View(terrain,instance,dimension,Math.floorMod(s.orientation,4),s.heightScale,lod,request,quantized[0],quantized[1]);
        long epoch=terrain.terrainEpoch();
        boolean contextChanged=active!=null && (active.terrain!=terrain || !Objects.equals(active.instance,instance)
                || !Objects.equals(active.dimension,dimension) || terrainEpoch!=epoch);
        if(!want.equals(active) || contextChanged) {
            View displayed=old!=null ? old : active;
            synchronized(this) {
                generation++; cancelTasks();
                if(contextChanged || displayed==null
                        || !displayed.request.cacheKey().equals(want.request.cacheKey())
                        || displayed.orientation!=want.orientation
                        || Double.compare(displayed.heightScale,want.heightScale)!=0
                        || displayed.minY!=want.minY || displayed.maxY!=want.maxY) {
                    levels.clear();
                    levelLights.clear();
                    emptyLevels.clear();
                }
                active=want;
            }
            if(contextChanged) {
                old=null;
                for(Tile tile:tiles.values()) release(tile);
                tiles.clear(); positions.clear(); descendants.clear(); diskChecked.clear(); sources.clear(); revCache.clear();
                lastDataRevision=Long.MIN_VALUE;
            } else if(displayed!=null && (displayed.orientation!=want.orientation || !displayed.request.equals(want.request))) {
                old=displayed;
                pruneSupersededViews(active,old);
            } else {
                old=null;
                pruneSupersededViews(active,null);
            }
            terrainEpoch=epoch;
        }
        long dataRev=terrain.dataRevision();
        if(dataRev!=lastDataRevision) {
            revCache.clear();
            lastDataRevision=dataRev;
        }
    }

    private RenderPlan drainCompletedUploads(List<Key> visible,PixelRect bounds,MapViewState s,RenderPlan rp) {
        List<Selection> plan=rp.plan, oldPlan=rp.oldPlan;
        boolean sameProjection=rp.sameProjection;
        pinPlans(plan,oldPlan);
        int uploaded=0;
        Done d;
        while((d=completed.poll())!=null) {
            if(d.generation!=generation || !d.key.view.equals(active)) {
                discard(d); continue;
            }
            boolean onScreen=visible.contains(new Key(active,d.key.x,d.key.y,0));
            if(onScreen && d.image!=null && uploaded>=UPLOADS_PER_FRAME) { completed.add(d); break; }
            Position pos=position(d.key.view,d.key.view.lod,d.key.x,d.key.y);
            tasks.remove(pos);
            if(d.diskMiss) rememberDiskCheck(pos);
            if(!onScreen) { discard(d); continue; }
            if(d.empty) {
                if(!d.partial && d.key.revision==cachedRevision(pos,source(d.key))) {
                    replaceTile(d.key,new Tile(null,null,System.nanoTime(),false,false));
                    if(tiles.size()>4096) {
                        Key oldestEmpty=tiles.entrySet().stream().filter(e->e.getValue().id==null).map(Map.Entry::getKey).findFirst().orElse(null);
                        if(oldestEmpty!=null) removeTile(oldestEmpty);
                    }
                    plan=select(active,visible);
                    oldPlan=selectOldFallback(old,active,bounds,s);
                    pinPlans(plan,oldPlan);
                }
                continue;
            }
            if(d.image==null) { if(d.retryBackoff) retries.failed(pos,System.nanoTime()); continue; }
            Object account=new Object();
            Key completedKey=d.key;
            GpuBudget.register(account, 0, ()->{ Tile removed=removeTile(completedKey); if(removed!=null) release(removed); else GpuBudget.release(account); });
            boolean reserved=GpuBudget.reserve(account,BYTES);
            if(!reserved && old!=null) {
                old=null; oldPlan=List.of(); sameProjection=false;
                pruneSupersededViews(active,null);
                pinPlans(plan,oldPlan);
                reserved=GpuBudget.reserve(account,BYTES);
            }
            while(!reserved && evictReplacement(d.key,plan,oldPlan)) {
                plan=select(active,visible);
                oldPlan=selectOldFallback(old,active,bounds,s);
                pinPlans(plan,oldPlan);
                reserved=GpuBudget.reserve(account,BYTES);
            }
            if(!reserved) { failures.incrementAndGet(); lastFailure="GPU reservation failed for "+d.key+" used="+GpuBudget.usedBytes(); GpuBudget.release(account); discard(d); retries.failed(pos,System.nanoTime());continue; }
            Identifier id=Identifier.fromNamespaceAndPath("yangworldmap","isometric/"+IDS.incrementAndGet());
            boolean registered=false;
            try {
                DynamicMapTexture.wrap(id,d.image,true);
                registered=true;
                CpuBudget.release(d.account);
                replaceTile(d.key,new Tile(id,account,System.nanoTime(),d.draftColors,d.partial));
                plan=select(active,visible);
                oldPlan=selectOldFallback(old,active,bounds,s);
                pinPlans(plan,oldPlan);
                uploaded++;
                retries.succeeded(pos);
            } catch(RuntimeException e) {
                failures.incrementAndGet();
                lastFailure="GPU upload failed for "+d.key+": "+e;
                if(registered) { DynamicMapTexture.release(id); CpuBudget.release(d.account); }
                else discard(d);
                GpuBudget.release(account);
                retries.failed(pos,System.nanoTime());
            }
        }
        return new RenderPlan(plan,oldPlan,sameProjection);
    }

    private int scheduleVisibleTiles(TerrainEngine terrain,String dimension,List<Key> visible,
                                     boolean canonicalLighting,boolean relightable,boolean sameProjection,long now) {
        Map<Key,String> reasons=new HashMap<>();
        int readyCount=0;
        for(Key key:visible) {
            Position pos=position(active,active.lod,key.x,key.y);
            TerrainEngine.TileSource source=source(key);
            long revision=cachedRevision(pos,source);
            Key shown=cached(active,active.lod,key.x,key.y);
            Tile tile=shown==null ? null : tiles.get(shown);
            boolean partialTile=tile!=null && tile.partial;
            boolean current=shown!=null && shown.revision==revision && !partialTile;
            boolean hasCoverage=!partialTile && countsAsReadyCoverage(tile!=null,tile!=null && tile.id!=null,current,shown==null ? -1L : shown.revision,canonicalLighting || relightable);
            if(hasCoverage) readyCount++;
            if(current && (!tile.draftColors || !terrain.renderColorsReady(active.request))) continue;
            if(!partialTile) {
                long interval=Math.max(250_000_000L<<active.lod,terrain.renderRefreshNanos(dimension,source.minX(),source.minZ(),source.maxX(),source.maxZ()));
                if(hasCoverage && shown.revision>=0 && now-tile.builtAt<interval) continue;
            }
            Key requested=new Key(active,key.x,key.y,revision);
            boolean readDisk=shouldReadDisk(tile!=null && !partialTile,diskChecked.contains(pos),canonicalLighting || relightable,sameProjection);
            schedule(requested,source,readDisk);
            if(partialTile) reasons.put(key,"loading remaining quadrants");
        }
        lastReasons=Map.copyOf(reasons);
        return readyCount;
    }

    private long cachedRevision(Position pos, TerrainEngine.TileSource source) {
        Long cached=revCache.get(pos);
        if(cached!=null) return cached;
        long rev=source.epoch()==active.terrain.terrainEpoch() ? active.terrain.renderTileRevision(source) : 0L;
        revCache.put(pos,rev);
        return rev;
    }

    private TerrainEngine.TileSource levelSource(View v, int lod, int tx, int ty) {
        int[] area=renderBounds(v,tx,ty,lod);
        TerrainEngine.ViewRequest slotRequest=v.request.cacheKey();
        String variant=v.orientation+":"+v.heightScale+":"+v.minY+":"+v.maxY+":"+slotRequest;
        return v.terrain.renderTileSource("iso",v.dimension,-1,variant,slotRequest,lod,tx,ty,area[0]-1,area[1]-1,area[2]+1,area[3]+1);
    }

    private TerrainEngine.TileSource source(Key key) {
        View v=key.view;
        return sources.computeIfAbsent(position(v,v.lod,key.x,key.y),pos->levelSource(v,v.lod,pos.x,pos.y));
    }
    private void rememberDiskCheck(Position pos) {
        diskChecked.add(pos);
        if(diskChecked.size()>4096) diskChecked.remove(diskChecked.iterator().next());
    }
    private void dropOffscreenTasks(List<Key> visible) {
        Set<Position> positions=new HashSet<>();
        for(Key key:visible) positions.add(position(key.view,key.view.lod,key.x,key.y));
        tasks.entrySet().removeIf(entry->{
            if(positions.contains(entry.getKey()) || !WORKER.remove(entry.getValue())) return false;
            entry.getValue().cancel(false);
            return true;
        });
    }
    private void schedule(Key key,TerrainEngine.TileSource source,boolean readDisk) {
        Position pos=position(key.view,key.view.lod,key.x,key.y);
        if(!retries.ready(pos,System.nanoTime()) || tasks.size()>=MAX_PENDING || tasks.containsKey(pos)) return;
        long gen=generation;
        FutureTask<Void> task=new FutureTask<>(()->{
            build(key,source,gen,readDisk);
            return null;
        });
        tasks.put(pos,task);
        try { WORKER.execute(task); } catch(RejectedExecutionException e) { tasks.remove(pos); retries.failed(pos,System.nanoTime()); }
    }
    private void build(Key key,TerrainEngine.TileSource source,long gen,boolean readDisk) {
        TerrainEngine terrain=key.view.terrain;
        java.util.function.BooleanSupplier cancelled=()->closed || gen!=generation || source.epoch()!=terrain.terrainEpoch() || Thread.currentThread().isInterrupted();
        Object workspace=new Object(), imageAccount=new Object();
        NativeImage image=null;
        boolean published=false;
        boolean diskMissed=false;
        try {
            if(cancelled.getAsBoolean()) return;
            boolean relightable=isRelightable(key.view.request);
            int[] pixels=null;
            byte[] lightMap=null;
            Key result=key;
            boolean draftColors=false;
            boolean partial=false;
            long bytes=workspaceBytes(key.view);
            lastWorkspace=bytes;
            if(bytes<0 || !terrain.reserveRenderWorkspace(workspace,bytes,key.view.dimension,-1,512,512,0,0)) {
                throw new TerrainEngine.RenderWorkspaceException("workspace reservation failed: "+bytes);
            }
            // Fast path: check top-level RAM cache and optional disk tile before building.
            long currentRev=terrain.renderTileRevision(source);
            Key topCacheKey=levelCacheKey(key.view,key.view.lod,key.x,key.y,currentRev);
            result=new Key(key.view,key.x,key.y,currentRev);
            LevelData hit=tryReadCachedLevel(key.view,topCacheKey,source,relightable,readDisk);
            if(hit!=null) {
                pixels=hit.empty ? EMPTY_PIXELS : hit.pixels;
                lightMap=hit.lightMap;
            } else {
                diskMissed=readDisk;
                draftColors=!terrain.renderColorsReady(key.view.request);
                int[] coldBudget=key.view.lod>=2 ? new int[]{COLD_BUILD_BUDGET} : null;
                LevelData built=buildLevel(key.view,key.x,key.y,key.view.lod,source,currentRev,topCacheKey,workspace,bytes,relightable,coldBudget,cancelled);
                pixels=built.empty ? EMPTY_PIXELS : built.pixels;
                lightMap=built.lightMap;
                partial=built.partial;
            }
            if(pixels.length!=0) {
                int[] displayPixels=(relightable && lightMap!=null && lightMap.length==pixels.length)
                        ? BlockColors.relightPixels(pixels,lightMap,true,TerrainEngine.canonicalLightingLevel(key.view.dimension,key.view.request.lightingLevel()))
                        : pixels;
                image=toImage(key.view,displayPixels,cancelled);
                lastWorkspace=CpuBudget.reservedBytes(workspace);
                if(!CpuBudget.transfer(workspace,imageAccount,BYTES,null)) throw new TerrainEngine.RenderWorkspaceException("image reservation failed");
            }
            published=publish(new Done(result,gen,image,imageAccount,pixels.length==0,diskMissed,false,draftColors,partial),cancelled);
            if(published) {
                image=null; imageAccount=null;
            }
        } catch(TerrainEngine.RegionUnavailableException | CancellationException ignored) { /* The view will request the tile again. */ }
        catch(RuntimeException error) { failures.incrementAndGet(); lastWorkspace=CpuBudget.reservedBytes(workspace); lastFailure=key+" "+error; }
        finally {
            try { if(image!=null) image.close(); }
            finally {
                terrain.releaseRenderRegions(workspace);
                CpuBudget.release(workspace);
                if(imageAccount!=null) CpuBudget.release(imageAccount);
                if(!published) publish(new Done(key,gen,null,null,false,diskMissed,true,false,false),cancelled);
            }
        }
    }
    private synchronized boolean publish(Done done,java.util.function.BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean()) return false;
        completed.add(done);
        return true;
    }
    private static boolean hasPixels(int[] pixels) {
        for(int pixel:pixels) if((pixel>>>24)!=0) return true;
        return false;
    }
    private void cancelTasks() {
        for(FutureTask<Void> task:tasks.values()) { task.cancel(true); WORKER.remove(task); }
        tasks.clear(); retries.clear();
        Done d; while((d=completed.poll())!=null) discard(d);
    }
    private static void discard(Done d) {
        try { if(d.image!=null) d.image.close(); } finally { if(d.account!=null) CpuBudget.release(d.account); }
    }
    /** Arrays retained by the recursion and the image; column snapshots are reserved separately. */
    private static long workspaceBytes(View v) {
        if(v.maxY<v.minY || !Double.isFinite(v.heightScale)) return -1;
        return (v.lod+3L)*BYTES+65536;
    }
    private List<Key> visible(View v,PixelRect b,MapViewState s) {
        double[] center=project(s.centerX,s.centerZ,64,v.orientation,v.heightScale);
        double scale=s.zoom*(1<<v.lod), tile=SIZE*scale;
        int x0=(int)Math.floor((center[0]*s.zoom-b.width()/2.0)/tile), x1=(int)Math.floor((center[0]*s.zoom+b.width()/2.0)/tile);
        int y0=(int)Math.floor((center[1]*s.zoom-b.height()/2.0)/tile), y1=(int)Math.floor((center[1]*s.zoom+b.height()/2.0)/tile);
        List<Key> keys=new ArrayList<>();
        long width=(long)x1-x0+1, height=(long)y1-y0+1;
        if(!Double.isFinite(tile) || tile<=0 || width<=0 || height<=0 || width>1024 || height>1024 || width*height>1024) { viewportReason="invalid or oversized viewport"; return keys; }
        viewportReason="none";
        try {
            for(long y=y0;y<=y1;y++) for(long x=x0;x<=x1;x++) {
                Key key=new Key(v,(int)x,(int)y,0);
                if(v==active) source(key);
                keys.add(key);
            }
        } catch(CancellationException error) { viewportReason="coordinate overflow"; return List.of(); }
        keys.sort(Comparator.comparingDouble(k->Math.hypot((k.x+.5)*tile-center[0]*s.zoom,(k.y+.5)*tile-center[1]*s.zoom)));
        return keys;
    }
    private static Position position(View v,int lod,int x,int y) {
        return new Position(v.terrain,v.instance,v.dimension,v.orientation,v.heightScale,v.request,v.minY,v.maxY,lod,x,y);
    }
    private static Key levelCacheKey(View v,int lod,int tx,int ty,long revision) {
        TerrainEngine.ViewRequest slotReq=v.request.cacheKey();
        View level=new View(v.terrain,v.instance,v.dimension,v.orientation,v.heightScale,lod,slotReq,v.minY,v.maxY);
        return new Key(level,tx,ty,revision);
    }
    private synchronized LevelData lookupLevelRam(Key cacheKey,boolean relightable) {
        if(emptyLevels.containsKey(cacheKey)) {
            return new LevelData(EMPTY_PIXELS,null,true,false);
        }
        int[] px=levels.get(cacheKey);
        if(px==null) return null;
        if(relightable) {
            byte[] lm=levelLights.get(cacheKey);
            if(lm==null || lm.length!=px.length) return null;
            return new LevelData(px,lm,false,false);
        }
        return new LevelData(px,null,false,false);
    }
    private synchronized void cacheLevelRam(Key cacheKey,int[] pixels,byte[] lightMap,boolean empty) {
        if(empty || pixels.length==0) {
            emptyLevels.put(cacheKey,Boolean.TRUE);
            return;
        }
        if(levels.put(cacheKey,pixels) && lightMap!=null && lightMap.length==pixels.length) {
            levelLights.put(cacheKey,lightMap);
        }
    }
    private void index(Key key) {
        Position p=position(key.view,key.view.lod,key.x,key.y);
        if(positions.put(p,key)==null) adjustAncestors(key,1);
    }
    private void adjustAncestors(Key key,int delta) {
        for(int lod=key.view.lod+1;lod<=MAX_LOD;lod++) {
            int factor=1<<(lod-key.view.lod);
            Position p=position(key.view,lod,Math.floorDiv(key.x,factor),Math.floorDiv(key.y,factor));
            int count=descendants.getOrDefault(p,0)+delta;
            if(count==0) descendants.remove(p); else descendants.put(p,count);
        }
    }
    private void unindex(Key key) {
        Position p=position(key.view,key.view.lod,key.x,key.y);
        if(positions.remove(p,key)) adjustAncestors(key,-1);
    }
    private Tile removeTile(Key key) {
        Tile tile=tiles.remove(key); if(tile!=null) unindex(key); return tile;
    }
    private void replaceTile(Key key,Tile tile) {
        Key previous=cached(key.view,key.view.lod,key.x,key.y);
        if(previous!=null) release(removeTile(previous));
        tiles.put(key,tile);
        index(key);
        diskChecked.remove(position(key.view,key.view.lod,key.x,key.y));
    }
    private record Selection(Key source,Tile tile,int lod,int x,int y,float u0,float v0,float u1,float v1) {}
    private Key cached(View v,int lod,int x,int y) {
        return positions.get(position(v,lod,x,y));
    }
    private Key selectable(View v,int lod,int x,int y) {
        Key key=cached(v,lod,x,y);
        if(key!=null && tiles.get(key).id==null) {
            TerrainEngine.TileSource src=source(key);
            long rev=v==active ? cachedRevision(position(v,lod,x,y),src) : v.terrain.renderTileRevision(src);
            if(key.revision!=rev) return null;
        }
        return key;
    }
    private List<Selection> select(View v,List<Key> visible) {
        List<Selection> result=new ArrayList<>();
        for(Key key:visible) {
            Key exact=selectable(v,v.lod,key.x,key.y);
            if(exact!=null) addSelection(result,exact,v.lod,key.x,key.y);
            else selectFallback(result,v,v.lod,key.x,key.y);
        }
        return result;
    }
    private void addSelection(List<Selection> result,Key source,int lod,int x,int y) {
        Tile tile=tiles.get(source);
        if(tile.id==null) return;
        int factor=1<<(source.view.lod-lod);
        float u=(float)Math.floorMod(x,factor)/factor, w=(float)Math.floorMod(y,factor)/factor, step=1f/factor;
        result.add(new Selection(source,tile,lod,x,y,u,w,u+step,w+step));
    }
    private void selectFallback(List<Selection> result,View v,int lod,int x,int y) {
        // Preserve available finer coverage before filling gaps from a coarse parent.
        if(lod>0 && descendants.containsKey(position(v,lod,x,y))) {
            for(int dy=0;dy<2;dy++) for(int dx=0;dx<2;dx++) {
                long cx=(long)x*2+dx, cy=(long)y*2+dy;
                if(cx>=Integer.MIN_VALUE && cx<=Integer.MAX_VALUE && cy>=Integer.MIN_VALUE && cy<=Integer.MAX_VALUE)
                    selectFallback(result,v,lod-1,(int)cx,(int)cy);
            }
            return;
        }
        for(int parent=lod;parent<=MAX_LOD;parent++) {
            int factor=1<<(parent-lod);
            Key coarse=selectable(v,parent,Math.floorDiv(x,factor),Math.floorDiv(y,factor));
            if(coarse!=null) { addSelection(result,coarse,lod,x,y); return; }
        }
    }
    private void pinPlans(List<Selection> plan,List<Selection> oldPlan) {
        for(Object account:pinned) GpuBudget.unpin(account);
        pinned.clear();
        for(List<Selection> selections:List.of(plan,oldPlan)) for(Selection selection:selections)
            if(pinned.add(selection.tile.account)) GpuBudget.pin(selection.tile.account);
    }
    private boolean evictReplacement(Key replacement,List<Selection> plan,List<Selection> oldPlan) {
        Set<Object> candidates=Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Object> protectedAccounts=Collections.newSetFromMap(new IdentityHashMap<>());
        for(Selection selection:plan) {
            if(coveredBy(selection,replacement)) candidates.add(selection.tile.account);
            else protectedAccounts.add(selection.tile.account);
        }
        for(Selection selection:oldPlan) protectedAccounts.add(selection.tile.account);
        candidates.removeAll(protectedAccounts);
        if(candidates.isEmpty()) {
            for(Selection selection:plan) if(coveredBy(selection,replacement)) candidates.add(selection.tile.account);
            for(Selection selection:oldPlan) candidates.remove(selection.tile.account);
        }
        for(Selection selection:plan) if(candidates.contains(selection.tile.account)) {
            pinned.remove(selection.tile.account); GpuBudget.unpin(selection.tile.account);
            Tile removed=removeTile(selection.source);
            if(removed!=null) { release(removed); return true; }
        }
        return false;
    }
    private static boolean coveredBy(Selection selection,Key replacement) {
        if(selection.lod>replacement.view.lod) return false;
        int factor=1<<(replacement.view.lod-selection.lod);
        return Math.floorDiv(selection.x,factor)==replacement.x && Math.floorDiv(selection.y,factor)==replacement.y;
    }
    private static boolean centerHasTerrain(List<Key> visible,List<Selection> plan) {
        if(visible.isEmpty()) return false;
        Key center=visible.getFirst();
        for(Selection selection:plan) if(coveredBy(selection,center)) return true;
        return false;
    }
    static boolean useLinearFilter(double zoom,int sourceLod) { return useLinearFilter(zoom,sourceLod,1); }
    static boolean useLinearFilter(double zoom,int sourceLod,int guiScale) { return zoom*Math.max(1,guiScale)*(1<<sourceLod)<0.99; }
    static boolean useMipmaps(double zoom,int sourceLod,int guiScale) { return zoom*Math.max(1,guiScale)*(1<<sourceLod)<0.5; }
    private void drawView(UiRenderContext out,PixelRect b,MapViewState s,View v,List<Selection> plan) {
        double[] center=project(s.centerX,s.centerZ,64,v.orientation,v.heightScale);
        double originX=b.x()+b.width()/2.0-center[0]*s.zoom, originY=b.y()+b.height()/2.0-center[1]*s.zoom;
        int guiScale=MapWidgets.guiScale();
        for(Selection selection:plan) {
            GpuBudget.touch(selection.tile.account);
            DynamicMapTexture.setFilter(selection.tile.id,
                    useLinearFilter(s.zoom, selection.source.view.lod, guiScale),
                    useMipmaps(s.zoom, selection.source.view.lod, guiScale));
            double size=SIZE*s.zoom*(1<<selection.lod);
            float x0=(float)(originX+selection.x*size), x1=(float)(originX+((double)selection.x+1)*size);
            float y0=(float)(originY+selection.y*size), y1=(float)(originY+((double)selection.y+1)*size);
            if(x1>x0 && y1>y0 && !GuiQuadBatch.submitTexturedQuad(out,selection.tile.id,x0,y0,x1,y1,selection.u0,selection.v0,selection.u1,selection.v1,0xffffffff)) {
                int ix0=(int)Math.round(x0), ix1=(int)Math.round(x1), iy0=(int)Math.round(y0), iy1=(int)Math.round(y1);
                if(ix1>ix0 && iy1>iy0) out.texture(selection.tile.id,new PixelRect(ix0,iy0,ix1-ix0,iy1-iy0),selection.u0,selection.v0,selection.u1,selection.v1);
            }
        }
    }
    private static void release(Tile tile) {
        DynamicMapTexture.release(tile.id);
        GpuBudget.release(tile.account);
    }
    private static double[] rotate(double x,double z,int o) { return MapProjection.rotate(x, z, o); }
    private static double[] project(double x,double z,double h,int o,double scale) { return MapProjection.projectIso(0, 0, 0, 0, 1.0, scale, o, x, z, h); }

    private static NativeImage toImage(View view,int[] pixels,java.util.function.BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean()) throw new CancellationException();
        NativeImage image=new NativeImage(SIZE,SIZE,false);
        try {
            for(int y=0;y<SIZE;y++) {
                if(cancelled.getAsBoolean()) throw new CancellationException();
                for(int x=0;x<SIZE;x++) {
                    int pixel=pixels[y*SIZE+x];
                    image.setPixel(x,y,view.request.opaqueCoverage() && (pixel>>>24)!=0 ? pixel|0xff000000 : pixel);
                }
            }
            return image;
        } catch(RuntimeException | Error e) { image.close(); throw e; }
    }

    private LevelData tryReadCachedLevel(View v,Key cacheKey,TerrainEngine.TileSource src,boolean relightable,boolean readDisk) {
        LevelData ram=lookupLevelRam(cacheKey,relightable);
        if(ram!=null) return ram;
        if(!readDisk) return null;
        var raw=v.terrain.readRenderTileRaw(src,false);
        if(raw!=null && raw.current() && (raw.pixels().length==0 || !relightable || raw.lightMap()!=null)) {
            boolean empty=raw.pixels().length==0;
            cacheLevelRam(cacheKey,raw.pixels(),raw.lightMap(),empty);
            return new LevelData(raw.pixels(),raw.lightMap(),empty,false);
        }
        return null;
    }

    private LevelData checkEmptyFootprint(View v,int lod,int tx,int ty,Key cacheKey) {
        int[] area=renderBounds(v,tx,ty,lod);
        if(!v.terrain.hasAnyRecordedRegion(v.dimension,-1,area[0],area[1],area[2],area[3])) {
            cacheLevelRam(cacheKey,EMPTY_PIXELS,null,true);
            return new LevelData(EMPTY_PIXELS,null,true,false);
        }
        return null;
    }

    private LevelData renderLevel(View v,int tx,int ty,int lod,Object workspace,long fixedBytes,boolean relightable,
                                  int[] coldBudget,java.util.function.BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean()) throw new CancellationException();
        TerrainEngine.TileSource src=levelSource(v,lod,tx,ty);
        long rev=v.terrain.renderTileRevision(src);
        Key cacheKey=levelCacheKey(v,lod,tx,ty,rev);
        LevelData hit=tryReadCachedLevel(v,cacheKey,src,relightable,true);
        if(hit!=null) return hit;
        return buildLevel(v,tx,ty,lod,src,rev,cacheKey,workspace,fixedBytes,relightable,coldBudget,cancelled);
    }

    private LevelData buildLevel(View v,int tx,int ty,int lod,TerrainEngine.TileSource src,long rev,Key cacheKey,
                                 Object workspace,long fixedBytes,boolean relightable,int[] coldBudget,
                                 java.util.function.BooleanSupplier cancelled) {
        LevelData empty=checkEmptyFootprint(v,lod,tx,ty,cacheKey);
        if(empty!=null) return empty;
        boolean canWriteDisk=v.terrain.renderColorsReady(v.request)
                && (relightable || TerrainEngine.isDiskCanonicalLighting(v.dimension,v.request.lightingLevel()));
        if(lod==0) {
            if(coldBudget!=null) coldBudget[0]--;
            int[] area=renderBounds(v,tx,ty,0);
            byte[] lightMap=relightable ? new byte[SIZE*SIZE] : null;
            int[] base=renderBase(v,tx,ty,area,workspace,fixedBytes,relightable,lightMap,cancelled);
            if(!hasPixels(base)) {
                cacheLevelRam(cacheKey,EMPTY_PIXELS,null,true);
                if(canWriteDisk && !cancelled.getAsBoolean() && rev==v.terrain.renderTileRevision(src)) {
                    v.terrain.queueRenderTileWrite(src,0,rev,EMPTY_PIXELS,null,true);
                }
                return new LevelData(EMPTY_PIXELS,null,true,false);
            }
            cacheLevelRam(cacheKey,base,lightMap,false);
            if(canWriteDisk && !cancelled.getAsBoolean() && rev==v.terrain.renderTileRevision(src)) {
                v.terrain.queueRenderTileWrite(src,0,rev,base,lightMap,true);
            }
            return new LevelData(base,lightMap,false,false);
        }

        int[] result=null;
        byte[] resultLights=null;
        boolean any=false;
        boolean anyPartial=false;
        for(int dy=0;dy<2;dy++) for(int dx=0;dx<2;dx++) {
            int cx=Math.addExact(Math.multiplyExact(tx,2),dx);
            int cy=Math.addExact(Math.multiplyExact(ty,2),dy);
            LevelData child;
            if(lod>=2 && coldBudget!=null && coldBudget[0]<=0) {
                TerrainEngine.TileSource childSrc=levelSource(v,lod-1,cx,cy);
                long childRev=v.terrain.renderTileRevision(childSrc);
                Key childCacheKey=levelCacheKey(v,lod-1,cx,cy,childRev);
                child=tryReadCachedLevel(v,childCacheKey,childSrc,relightable,true);
                if(child==null) child=checkEmptyFootprint(v,lod-1,cx,cy,childCacheKey);
                if(child==null) { anyPartial=true; continue; }
            } else {
                child=renderLevel(v,cx,cy,lod-1,workspace,fixedBytes,relightable,coldBudget,cancelled);
            }
            if(child.partial) anyPartial=true;
            if(child.empty || child.pixels.length!=SIZE*SIZE) continue;
            if(result==null) {
                result=new int[SIZE*SIZE];
                if(relightable) resultLights=new byte[SIZE*SIZE];
            }
            if(BlockColors.downsampleQuadrant(child.pixels,relightable ? child.lightMap : null,
                    result,relightable ? resultLights : null,SIZE,dx*(SIZE/2),dy*(SIZE/2),false)) {
                any=true;
            }
        }
        if(anyPartial) {
            return new LevelData(any && result!=null ? result : EMPTY_PIXELS, any ? resultLights : null, !any, true);
        }
        if(!any || result==null) {
            cacheLevelRam(cacheKey,EMPTY_PIXELS,null,true);
            if(canWriteDisk && !cancelled.getAsBoolean() && rev==v.terrain.renderTileRevision(src)) {
                v.terrain.queueRenderTileWrite(src,lod,rev,EMPTY_PIXELS,null,true);
            }
            return new LevelData(EMPTY_PIXELS,null,true,false);
        }
        cacheLevelRam(cacheKey,result,resultLights,false);
        if(canWriteDisk && !cancelled.getAsBoolean() && rev==v.terrain.renderTileRevision(src)) {
            v.terrain.queueRenderTileWrite(src,lod,rev,result,resultLights,true);
        }
        return new LevelData(result,resultLights,false,false);
    }
    private static int[] renderBounds(View v,int tx,int ty,int lod) {
        int min=v.minY, max=v.maxY;
        double size=(double)SIZE*(1<<lod);
        double left=tx*size-4,right=((double)tx+1)*size+4,top=ty*size-4,bottom=((double)ty+1)*size+4;
        double minX=Double.POSITIVE_INFINITY,minZ=minX,maxX=Double.NEGATIVE_INFINITY,maxZ=maxX;
        for(double sx:new double[]{left,right}) for(double sy:new double[]{top,bottom}) for(double h:new double[]{(double)min-4,max}) {
            double sum=sy+2*(h-MapProjection.REFERENCE_Y)*v.heightScale, diff=sx/2;
            double[] w=MapProjection.unrotate((sum+diff)/2,(sum-diff)/2,v.orientation);
            minX=Math.min(minX,w[0]); maxX=Math.max(maxX,w[0]); minZ=Math.min(minZ,w[1]); maxZ=Math.max(maxZ,w[1]);
        }
        if(!Double.isFinite(minX) || !Double.isFinite(maxX) || !Double.isFinite(minZ) || !Double.isFinite(maxZ) || minX<Integer.MIN_VALUE+4.0 || maxX>Integer.MAX_VALUE-4.0 || minZ<Integer.MIN_VALUE+4.0 || maxZ>Integer.MAX_VALUE-4.0) throw new CancellationException();
        return new int[]{(int)Math.floor(minX)-2,(int)Math.floor(minZ)-2,(int)Math.ceil(maxX)+2,(int)Math.ceil(maxZ)+2};
    }
    private static long depth(int x,int z,int orientation) {
        return MapProjection.isometricDepth(x, z, orientation);
    }
    private static int[] renderBase(View v,int tx,int ty,int[] area,Object workspace,long fixedBytes,
                                    boolean relightable,byte[] lightMap,java.util.function.BooleanSupplier cancelled) {
        int[] pixels=new int[SIZE*SIZE];
        int x0=area[0],z0=area[1],x1=area[2],z1=area[3];
        long first=Long.MAX_VALUE,last=Long.MIN_VALUE;
        for(int x:new int[]{x0,x1}) for(int z:new int[]{z0,z1}) { long d=depth(x,z,v.orientation); first=Math.min(first,d); last=Math.max(last,d); }
        long expectedEpoch=v.terrain.terrainEpoch();
        TerrainEngine.ViewRequest renderReq=relightable
                ? new TerrainEngine.ViewRequest(v.request.style(),v.request.mode(),v.request.shading(),v.request.unlitOverlay(),v.request.contours(),v.request.opaqueCoverage(),-1)
                : v.request;
        for(long start=first;start<=last;) {
            if(cancelled.getAsBoolean()) throw new CancellationException();
            int size=DEPTH_BATCH_SIZE;
            while(true) {
                long end=Math.min(last,start+size-1);
                try {
                    List<MapColumn> cols=v.terrain.renderIsoDepthBatch(v.dimension,-1,x0,z0,x1,z1,renderReq,workspace,fixedBytes,v.orientation,start,end+1,expectedEpoch,cancelled);
                    if(!cols.isEmpty()) {
                        Map<Long,MapColumn> lookup=new HashMap<>(Math.max(16,cols.size()*2));
                        for(MapColumn c:cols) lookup.put(coord(c.x(),c.z()),c);
                        rasterizeColumns(pixels,lightMap,cols,lookup,tx,ty,v.orientation,v.heightScale,end,cancelled);
                    }
                    start=end+1; break;
                } catch(TerrainEngine.RenderWorkspaceException failure) {
                    if(size==1) throw failure;
                    size/=2;
                }
            }
        }
        return pixels;
    }
    static void rasterizeColumns(int[] pixels,List<MapColumn> cols,Map<Long,MapColumn> lookup,
                                 int tx,int ty,int orientation,double heightScale,long lastDepth,
                                 java.util.function.BooleanSupplier cancelled) {
        rasterizeColumns(pixels,null,cols,lookup,tx,ty,orientation,heightScale,lastDepth,cancelled);
    }
    static void rasterizeColumns(int[] pixels,byte[] lightMap,List<MapColumn> cols,Map<Long,MapColumn> lookup,
                                 int tx,int ty,int orientation,double heightScale,long lastDepth,
                                 java.util.function.BooleanSupplier cancelled) {
        cols.sort(Comparator.comparingLong((MapColumn c)->depth(c.x(),c.z(),orientation)).thenComparingInt(MapColumn::x).thenComparingInt(MapColumn::z));
        double[] n1=rotate(1,0,-orientation),n2=rotate(0,1,-orientation);
        int nx1=(int)n1[0], nz1=(int)n1[1], nx2=(int)n2[0], nz2=(int)n2[1];
        for(MapColumn c:cols) {
            if(cancelled.getAsBoolean()) throw new CancellationException();
            if(depth(c.x(),c.z(),orientation)>lastDepth) continue;
            byte lb=lightMap==null ? 0 : MapColumn.packLightByte(c.light(),true);
            MapColumn a=lookup.get(coord(c.x()+nx1,c.z()+nz1)), b=lookup.get(coord(c.x()+nx2,c.z()+nz2));
            if(!c.hasSpans() && (a==null || !a.hasSpans()) && (b==null || !b.hasSpans())) {
                double[] p=project(c.x(),c.z(),c.height(),orientation,heightScale); double x=p[0]-tx*(double)SIZE,y=p[1]-ty*(double)SIZE;
                face(pixels,lightMap,x,y,c,a,heightScale,true,lb); face(pixels,lightMap,x,y,c,b,heightScale,false,lb);
                fillQuad(pixels,lightMap,x,y-1,x+2,y,x,y+1,x-2,y,c.color(),lb);
                if(c.waterDepth()>0) fillQuad(pixels,lightMap,x,y-1,x+2,y,x,y+1,x-2,y,(0x80<<24)|(c.waterColor()&0xffffff),lb);
                continue;
            }
            List<MapColumn.Span> spans=c.spans();
            int count=spans.isEmpty() ? 1 : spans.size();
            for(int i=count-1;i>=0;i--) {
                int sTop,sBot,sColor,sWaterDepth,sWaterColor;
                boolean sGrounded;
                if(spans.isEmpty()) {
                    sTop=c.height(); sBot=c.height(); sGrounded=true;
                    sColor=c.color(); sWaterDepth=c.waterDepth(); sWaterColor=c.waterColor();
                } else {
                    MapColumn.Span sp=spans.get(i);
                    sTop=sp.topY(); sBot=sp.bottomY(); sGrounded=sp.grounded();
                    sColor=sp.color(); sWaterDepth=sp.waterDepth(); sWaterColor=sp.waterColor();
                }
                double[] p=project(c.x(),c.z(),sTop,orientation,heightScale);
                double x=p[0]-tx*(double)SIZE, y=p[1]-ty*(double)SIZE;
                faceSpan(pixels,lightMap,x,y,sTop,sBot,sGrounded,sColor,a,heightScale,true,lb);
                faceSpan(pixels,lightMap,x,y,sTop,sBot,sGrounded,sColor,b,heightScale,false,lb);
                boolean topExposed=i==0 || spans.get(i-1).bottomY()>sTop+1;
                if(topExposed) {
                    fillQuad(pixels,lightMap,x,y-1,x+2,y,x,y+1,x-2,y,sColor,lb);
                    if(sWaterDepth>0) fillQuad(pixels,lightMap,x,y-1,x+2,y,x,y+1,x-2,y,(0x80<<24)|(sWaterColor&0xffffff),lb);
                }
            }
        }
    }
    private static void faceSpan(int[] pixels,byte[] lightMap,double x,double y,int sTop,int sBot,boolean sGrounded,int sColor,MapColumn neighbor,double scale,boolean right,byte lb) {
        int color=shade(sColor,right?.8:.6);
        MapColumn.visibleSideFaces(sTop,sBot,sGrounded,neighbor,(eBot,eTop,fadeStep)->{
            int drawColor=fadeStep==0 ? color : (color&0xffffff)|((int)(255*(1-(fadeStep-.5)/4.0))<<24);
            side(pixels,lightMap,x,y,(sTop-eTop)*2*scale,(sTop-eBot+1)*2*scale,right,drawColor,lb);
        });
    }
    private static long coord(int x,int z) { return ((long)x<<32)|(z&0xffffffffL); }
    private static void face(int[] pixels,byte[] lightMap,double x,double y,MapColumn c,MapColumn neighbor,double scale,boolean right,byte lb) {
        int depth=Math.max(0,c.height()-(neighbor==null?c.height()-4:neighbor.height()));
        if(depth==0) return;
        double length=depth*2*scale;
        int color=shade(c.color(),right?.8:.6);
        if(neighbor==null) {
            for(int i=0;i<depth;i++) { double a=i*2*scale,b=(i+1)*2*scale; int alpha=(int)(255*(1-(i+.5)/depth)); side(pixels,lightMap,x,y,a,b,right,(color&0xffffff)|(alpha<<24),lb); }
        } else side(pixels,lightMap,x,y,0,length,right,color,lb);
    }
    private static void side(int[] p,byte[] lm,double x,double y,double a,double b,boolean right,int color,byte lb) {
        double edge=right?2:-2; fillQuad(p,lm,x,y+1+a,x+edge,y+a,x+edge,y+b,x,y+1+b,color,lb);
    }
    private static int shade(int c,double f) {return (c&0xff000000)|((int)((c>>16&255)*f)<<16)|((int)((c>>8&255)*f)<<8)|(int)((c&255)*f);}
    private static void fillQuad(int[] p,byte[] lm,double x0,double y0,double x1,double y1,double x2,double y2,double x3,double y3,int color,byte lb) {
        double minX=Math.min(Math.min(x0,x1),Math.min(x2,x3)), maxX=Math.max(Math.max(x0,x1),Math.max(x2,x3));
        double minY=Math.min(Math.min(y0,y1),Math.min(y2,y3)), maxY=Math.max(Math.max(y0,y1),Math.max(y2,y3));
        int xStart=Math.max(0,(int)Math.floor(minX)), xEnd=Math.min(SIZE,(int)Math.ceil(maxX));
        int yStart=Math.max(0,(int)Math.floor(minY)), yEnd=Math.min(SIZE,(int)Math.ceil(maxY));
        if(xStart>=xEnd || yStart>=yEnd) return;
        double s0=y3==y0?0:(x3-x0)/(y3-y0);
        double s1=y0==y1?0:(x0-x1)/(y0-y1);
        double s2=y1==y2?0:(x1-x2)/(y1-y2);
        double s3=y2==y3?0:(x2-x3)/(y2-y3);
        int srcA=color>>>24;
        for(int y=yStart;y<yEnd;y++) {
            double py=y+.5;
            boolean e0=(y0>py)!=(y3>py), e1=(y1>py)!=(y0>py), e2=(y2>py)!=(y1>py), e3=(y3>py)!=(y2>py);
            double ix0=e0?s0*(py-y0)+x0:0, ix1=e1?s1*(py-y1)+x1:0, ix2=e2?s2*(py-y2)+x2:0, ix3=e3?s3*(py-y3)+x3:0;
            int row=y*SIZE;
            for(int x=xStart;x<xEnd;x++) {
                double px=x+.5;
                boolean inside=false;
                if(e0 && px<ix0) inside=!inside;
                if(e1 && px<ix1) inside=!inside;
                if(e2 && px<ix2) inside=!inside;
                if(e3 && px<ix3) inside=!inside;
                if(inside) {
                    int idx=row+x;
                    p[idx]=srcA==255 ? color : blend(p[idx],color);
                    if(lm!=null && srcA!=0) lm[idx]=lb;
                }
            }
        }
    }
    private static int blend(int dst,int src) {
        int a=src>>>24; if(a==255)return src; if(a==0)return dst; int da=dst>>>24, out=a+(da*(255-a)+127)/255; if(out==0)return 0;
        int result=out<<24; for(int shift=0;shift<24;shift+=8) { int s=(src>>>shift)&255,d=(dst>>>shift)&255; result|=((s*a+d*da*(255-a)/255)/out)<<shift; } return result;
    }
    public void close() {
        synchronized(this) { closed=true; generation++; cancelTasks(); levels.close(); levelLights.clear(); emptyLevels.clear(); diskChecked.clear(); sources.clear(); revCache.clear(); active=null; old=null; }
        for(Object account:pinned) GpuBudget.unpin(account); pinned.clear();
        for(Tile tile:tiles.values()) release(tile); tiles.clear(); positions.clear(); descendants.clear();
    }
}
