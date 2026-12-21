package moe.liar.yangworldmap.client.render;

import com.mojang.blaze3d.platform.NativeImage;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import moe.liar.yangworldmap.cache.CpuBudget;
import moe.liar.yangworldmap.cache.GpuBudget;
import moe.liar.yangworldmap.client.platform.DynamicMapTexture;
import moe.liar.yangworldmap.core.MapProjection;
import moe.liar.yangworldmap.terrain.MapColumn;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

/** Screen-space tiles. All texture operations and cache bookkeeping run on the render thread. */
final class IsometricCache implements AutoCloseable {
    private static final int SIZE=512, MAX_LOD=4, MAX_PENDING=16, UPLOADS_PER_FRAME=4, SUSPENDED_MAX_TILES=24;
    static int suspendedMaxTiles() { return SUSPENDED_MAX_TILES; }
    private static final long BYTES=(long)SIZE*SIZE*4;
    private static final AtomicLong IDS=new AtomicLong();
    private static final AtomicLong WORKER_IDS=new AtomicLong();
    private static final int WORKER_THREADS=Math.max(2,Math.min(3,Runtime.getRuntime().availableProcessors()/2));
    private static final ThreadPoolExecutor WORKER=new ThreadPoolExecutor(WORKER_THREADS,WORKER_THREADS,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),r->{Thread t=new Thread(r,"ywm-isometric-"+WORKER_IDS.incrementAndGet());t.setDaemon(true);return t;});
    private record View(TerrainEngine terrain,String instance,String dimension,int orientation,double heightScale,int lod,TerrainEngine.ViewRequest request,int minY,int maxY) {}
    private record Key(View view,int x,int y,long revision) {}
    private final CpuBudget.Pixels<Key> levels=new CpuBudget.Pixels<>();
    private record Done(Key key,long generation,NativeImage image,Object account,boolean empty,boolean diskMiss,boolean retryBackoff,boolean draftColors) {}
    private record Tile(Identifier id,Object account,long builtAt,boolean draftColors) {
        Tile(Identifier id,Object account,boolean draftColors) { this(id,account,System.nanoTime(),draftColors); }
    }
    private final LinkedHashMap<Key,Tile> tiles=new LinkedHashMap<>(32,.75f,true);
    private record Position(TerrainEngine terrain,String instance,String dimension,int orientation,double heightScale,TerrainEngine.ViewRequest request,int minY,int maxY,int lod,int x,int y) {}
    private final Map<Position,Key> positions=new HashMap<>();
    private final Map<Position,Integer> descendants=new HashMap<>();
    private final Set<Position> diskChecked=new LinkedHashSet<>();
    private final Map<Position,TerrainEngine.TileSource> sources=new LinkedHashMap<>(64,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Position,TerrainEngine.TileSource> entry) { return size()>512; }
    };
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
    private final Map<String,Long> waitingSince=new HashMap<>();
    private long maxWaitNanos;
    record Diagnostics(long evictionCount,int protectedRegionCount,int waitingCount,long failureCount,long maxWaitNanos,String lastFailure) { }
    Diagnostics snapshotDiagnostics() {
        long now=System.nanoTime(), max=maxWaitNanos;
        for(long since:waitingSince.values()) max=Math.max(max,now-since);
        var d=active==null ? new TerrainEngine.RenderDiagnostics(0,0,0) : active.terrain.renderDiagnostics();
        return new Diagnostics(d.evictionCount(),d.protectedRegionCount(),waitingSince.size(),failures.get(),max,lastFailure);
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
        if (keepSecondary == null) {
            synchronized (this) {
                levels.clear();
            }
        }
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
            levels.clear();
            old=null;
            waitingSince.clear();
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

    void render(UiRenderContext out,PixelRect bounds,TerrainEngine terrain,String instance,String dimension,MapViewState s,TerrainEngine.ViewRequest request) {
        if(closed || terrain==null || dimension==null) return;
        for(Object account:pinned) GpuBudget.unpin(account); pinned.clear();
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
                if(contextChanged || displayed==null || !displayed.request.equals(want.request)) levels.clear();
                active=want;
            }
            if(contextChanged) {
                old=null;
                for(Tile tile:tiles.values()) release(tile);
                tiles.clear(); positions.clear(); descendants.clear(); diskChecked.clear(); sources.clear();
            } else if(displayed!=null && (displayed.orientation!=want.orientation || !displayed.request.equals(want.request))) {
                old=displayed;
                pruneSupersededViews(active,old);
            } else {
                old=null;
                pruneSupersededViews(active,null);
            }
            terrainEpoch=epoch;
        }
        boolean canonicalLighting=TerrainEngine.isDiskCanonicalLighting(active.dimension,active.request.lightingLevel());
        boolean sameProjection=old!=null && old.orientation==active.orientation && Double.compare(old.heightScale,active.heightScale)==0;
        List<Key> visible=visible(active,bounds,s);
        if(!visible.equals(lastVisible)) dropOffscreenTasks(visible);
        List<Selection> plan=select(active,visible);
        List<Selection> oldPlan=selectOldFallback(old,active,bounds,s);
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
            if(d.diskMiss && !d.retryBackoff && d.image==null && !d.empty) continue;
            if(!onScreen) { discard(d); continue; }
            if(d.empty) {
                if(d.key.revision==active.terrain.renderTileRevision(source(d.key))) {
                    replaceTile(d.key,new Tile(null,null,false));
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
                replaceTile(d.key,new Tile(id,account,d.draftColors));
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
        lastVisible=visible;
        long now=System.nanoTime(); Set<String> waitingNow=new HashSet<>();
        Map<Key,String> reasons=new HashMap<>();
        int readyCount=0;
        for(Key key:visible) {
            TerrainEngine.TileSource source=source(key);
            long revision=terrain.renderTileRevision(source);
            Key shown=cached(active,active.lod,key.x,key.y);
            Tile tile=shown==null ? null : tiles.get(shown);
            boolean current=shown!=null && shown.revision==revision;
            boolean hasCoverage=countsAsReadyCoverage(tile!=null,tile!=null && tile.id!=null,current,shown==null ? -1L : shown.revision,canonicalLighting);
            if(hasCoverage) readyCount++;
            if(current && (!tile.draftColors || !terrain.renderColorsReady(active.request))) continue;
            long interval=Math.max(250_000_000L<<active.lod,terrain.renderRefreshNanos(dimension,source.minX(),source.minZ(),source.maxX(),source.maxZ()));
            if(hasCoverage && shown.revision>=0 && now-tile.builtAt<interval) continue;
            Key requested=new Key(active,key.x,key.y,revision);
            Position pos=position(active,active.lod,key.x,key.y);
            boolean readDisk=shouldReadDisk(tile!=null,diskChecked.contains(pos),canonicalLighting,sameProjection);
            if(!readDisk && !tasks.containsKey(pos)) {
                String reason=dependencies(active,source.minX()+1,source.minZ()+1,source.maxX()-1,source.maxZ()-1,false).reason;
                if(reason!=null) {
                    reasons.put(key,reason);
                    if(reason.endsWith(" loading")) {
                        String id=key.x+":"+key.y+":"+active.lod;
                        waitingNow.add(id); waitingSince.putIfAbsent(id,now);
                    }
                    continue;
                }
            }
            schedule(requested,source,readDisk);
        }
        lastReasons=Map.copyOf(reasons);
        waitingSince.entrySet().removeIf(e->{ if(waitingNow.contains(e.getKey())) return false; maxWaitNanos=Math.max(maxWaitNanos,now-e.getValue()); return true; });
        boolean ready=!visible.isEmpty() && readyCount==visible.size();
        if(old!=null && (ready || (!sameProjection && centerHasTerrain(visible,plan)))) {
            old=null;
            pruneSupersededViews(active,null);
            pinPlans(plan,List.of());
        }
        View displayed=old!=null && !sameProjection ? old : active;
        UnexploredMapBackground.render(out,bounds,s,displayed.orientation);
        if(old!=null && sameProjection) {
            drawView(out,bounds,s,old,oldPlan);
            drawView(out,bounds,s,active,plan);
        } else {
            drawView(out,bounds,s,displayed,old!=null ? oldPlan : plan);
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

    private TerrainEngine.TileSource source(Key key) {
        View v=key.view;
        return sources.computeIfAbsent(position(v,v.lod,key.x,key.y),pos->{
            int[] area=renderBounds(v,pos.x,pos.y,v.lod);
            String variant=v.orientation+":"+v.heightScale+":"+v.minY+":"+v.maxY+":"+v.request.cacheKey();
            return v.terrain.renderTileSource("iso",v.dimension,-1,variant,v.request,v.lod,pos.x,pos.y,area[0]-1,area[1]-1,area[2]+1,area[3]+1);
        });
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
            int[] pixels=null;
            Key result=key;
            boolean draftColors=false;
            boolean fromDisk=false;
            boolean canonicalLighting=TerrainEngine.isDiskCanonicalLighting(key.view.dimension,key.view.request.lightingLevel());
            if(readDisk) {
                long diskBytes=2*BYTES;
                lastWorkspace=diskBytes;
                if(!terrain.reserveRenderWorkspace(workspace,diskBytes,key.view.dimension,-1,512,512,0,0))
                    throw new TerrainEngine.RenderWorkspaceException("workspace reservation failed: "+diskBytes);
                var restored=terrain.readRenderTile(source,true);
                if(restored!=null && (restored.current() || restored.pixels().length!=0)) {
                    pixels=restored.pixels();
                    fromDisk=true;
                    if(!restored.current() || (pixels.length!=0 && !canonicalLighting)) result=new Key(key.view,key.x,key.y,-1);
                } else {
                    diskMissed=true;
                    if(dependencies(key.view,source.minX()+1,source.minZ()+1,source.maxX()-1,source.maxZ()-1,false).reason!=null) {
                        published=publish(new Done(key,gen,null,null,false,true,false,false),cancelled);
                        return;
                    }
                }
            }
            if(!fromDisk) {
                long bytes=workspaceBytes(key.view);
                lastWorkspace=bytes;
                int reserveMinX = key.view.lod == 0 ? source.minX() : 512;
                int reserveMinZ = key.view.lod == 0 ? source.minZ() : 512;
                int reserveMaxX = key.view.lod == 0 ? source.maxX() : 0;
                int reserveMaxZ = key.view.lod == 0 ? source.maxZ() : 0;
                if(bytes<0 || !terrain.reserveRenderWorkspace(workspace,bytes,key.view.dimension,-1,reserveMinX,reserveMinZ,reserveMaxX,reserveMaxZ))
                    throw new TerrainEngine.RenderWorkspaceException("workspace reservation failed: "+bytes);
                result=new Key(key.view,key.x,key.y,terrain.renderTileRevision(source));
                draftColors=!terrain.renderColorsReady(key.view.request);
                pixels=renderLevel(key.view,key.x,key.y,key.view.lod,workspace,bytes,cancelled);
                if(!hasPixels(pixels)) pixels=new int[0];
            }
            if(pixels.length!=0) {
                image=toImage(key.view,pixels,cancelled);
                lastWorkspace=CpuBudget.reservedBytes(workspace);
                if(!CpuBudget.transfer(workspace,imageAccount,BYTES,null)) throw new TerrainEngine.RenderWorkspaceException("image reservation failed");
            }
            published=publish(new Done(result,gen,image,imageAccount,pixels.length==0,diskMissed,false,draftColors),cancelled);
            if(published) {
                image=null; imageAccount=null;
                if(!fromDisk) {
                    var stamp=terrain.renderTileSourceStamp(source);
                    terrain.writeRenderTile(source,stamp,pixels,
                            canonicalLighting && result.revision==terrain.renderTileRevision(source) && (pixels.length==0 || !draftColors));
                }
            }
        } catch(TerrainEngine.RegionUnavailableException | CancellationException ignored) { /* The view will request the tile again. */ }
        catch(RuntimeException error) { failures.incrementAndGet(); lastWorkspace=CpuBudget.reservedBytes(workspace); lastFailure=key+" "+error; }
        finally {
            try { if(image!=null) image.close(); }
            finally {
                terrain.releaseRenderRegions(workspace);
                CpuBudget.release(workspace);
                if(imageAccount!=null) CpuBudget.release(imageAccount);
                if(!published) publish(new Done(key,gen,null,null,false,diskMissed,true,false),cancelled);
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
    private record Dependencies(long revision,String reason) {}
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
    private static Dependencies dependencies(View v,int minX,int minZ,int maxX,int maxZ,boolean hashDependencies) {
        int rx0=Math.floorDiv(minX,512), rz0=Math.floorDiv(minZ,512);
        int rx1=Math.floorDiv(maxX,512), rz1=Math.floorDiv(maxZ,512);
        long regionCount=((long)rx1-rx0+1)*((long)rz1-rz0+1);
        if(regionCount>1024) return new Dependencies(0,"too many regions: "+regionCount);
        long hash=hashDependencies && !v.terrain.renderColorsReady(v.request) ? 2 : 1;
        String reason=null;
        for(int rz=rz0;rz<=rz1;rz++) {
            for(int rx=rx0;rx<=rx1;rx++) {
                String status;
                if(hashDependencies) {
                    var region=v.terrain.renderRegion(v.dimension,-1,rx,rz,minX,minZ,maxX,maxZ);
                    status=region.status();
                    hash=31*hash+region.revision();
                    hash=31*hash+region.availability();
                    hash=31*hash+status.hashCode();
                } else status=v.terrain.renderRegionStatus(v.dimension,-1,rx,rz);
                if(!status.equals("ready") && reason==null) reason="region "+rx+","+rz+" "+status;
            }
        }
        return new Dependencies(hash,reason);
    }
    private static Position position(View v,int lod,int x,int y) {
        return new Position(v.terrain,v.instance,v.dimension,v.orientation,v.heightScale,v.request,v.minY,v.maxY,lod,x,y);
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
        if(key!=null && tiles.get(key).id==null && key.revision!=v.terrain.renderTileRevision(source(key))) return null;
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
            // A shared parent may cover several visible tiles. Prefer keeping it, but
            // allow progress when it is the only space for its replacement.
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
    private int[] renderLevel(View v,int tx,int ty,int lod,Object workspace,long fixedBytes,java.util.function.BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean()) throw new CancellationException();
        View level=new View(v.terrain,v.instance,v.dimension,v.orientation,v.heightScale,lod,v.request,v.minY,v.maxY);
        int[] area=renderBounds(level,tx,ty,lod);
        Dependencies before=dependencies(level,area[0],area[1],area[2],area[3],true);
        Key cacheKey=new Key(level,tx,ty,before.revision);
        int[] cached=before.reason==null ? levels.get(cacheKey) : null;
        if(cached!=null) return cached;
        if(lod==0) { int[] base=renderBase(v,tx,ty,area,workspace,fixedBytes,cancelled); cacheLevel(cacheKey,area,base,cancelled); return base; }
        int[] result=new int[SIZE*SIZE];
        for(int dy=0;dy<2;dy++) for(int dx=0;dx<2;dx++) {
            int[] child=renderLevel(v,Math.addExact(Math.multiplyExact(tx,2),dx),Math.addExact(Math.multiplyExact(ty,2),dy),lod-1,workspace,fixedBytes,cancelled);
            for(int y=0;y<SIZE/2;y++) for(int x=0;x<SIZE/2;x++) {
                int i=2*y*SIZE+2*x;
                result[(dy*SIZE/2+y)*SIZE+dx*SIZE/2+x]=average(child[i],child[i+1],child[i+SIZE],child[i+SIZE+1]);
            }
        }
        cacheLevel(cacheKey,area,result,cancelled);
        return result;
    }
    private void cacheLevel(Key cacheKey,int[] area,int[] pixels,java.util.function.BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean()) return;
        Dependencies after=dependencies(cacheKey.view,area[0],area[1],area[2],area[3],true);
        if(after.revision!=cacheKey.revision || after.reason!=null) return;
        synchronized(this) { if(!cancelled.getAsBoolean()) levels.put(cacheKey,pixels); }
    }
    private static int average(int a,int b,int c,int d) {
        int aa=a>>>24, ab=b>>>24, ac=c>>>24, ad=d>>>24, sum=aa+ab+ac+ad;
        if(sum==0) return 0;
        int result=((sum+2)/4)<<24;
        for(int shift=0;shift<24;shift+=8)
            result|=((((a>>>shift)&255)*aa+((b>>>shift)&255)*ab+((c>>>shift)&255)*ac+((d>>>shift)&255)*ad+sum/2)/sum)<<shift;
        return result;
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
    private static int[] renderBase(View v,int tx,int ty,int[] area,Object workspace,long fixedBytes,java.util.function.BooleanSupplier cancelled) {
        int[] pixels=new int[SIZE*SIZE];
        int x0=area[0],z0=area[1],x1=area[2],z1=area[3];
        long first=Long.MAX_VALUE,last=Long.MIN_VALUE;
        for(int x:new int[]{x0,x1}) for(int z:new int[]{z0,z1}) { long d=depth(x,z,v.orientation); first=Math.min(first,d); last=Math.max(last,d); }
        v.terrain.leaseRenderRegions(workspace,v.dimension,-1,x0,z0,x1,z1,true);
        try {
            for(long start=first;start<=last;) {
                if(cancelled.getAsBoolean()) throw new CancellationException();
                int size=32;
                while(true) {
                    long end=Math.min(last,start+size-1);
                    try {
                        renderBatch(v,tx,ty,workspace,fixedBytes,cancelled,pixels,x0,z0,x1,z1,start,end);
                        start=end+1; break;
                    } catch(TerrainEngine.RenderWorkspaceException failure) {
                        if(size==1) throw failure;
                        size/=2;
                    }
                }
            }
        } finally {
            v.terrain.releaseRenderRegions(workspace);
        }
        return pixels;
    }
    private static void renderBatch(View v,int tx,int ty,Object workspace,long fixedBytes,java.util.function.BooleanSupplier cancelled,
                                    int[] pixels,int x0,int z0,int x1,int z1,long first,long last) {
        if(cancelled.getAsBoolean()) throw new CancellationException();
        // Both visible neighbours are one step farther in rotated depth.
        List<MapColumn> cols=v.terrain.renderColumns(v.dimension,-1,x0,z0,x1,z1,v.request,workspace,fixedBytes,v.orientation,first,last+1);
        Map<Long,MapColumn> lookup=new HashMap<>(); for(MapColumn c:cols) lookup.put(coord(c.x(),c.z()),c);
        rasterizeColumns(pixels,cols,lookup,tx,ty,v.orientation,v.heightScale,last,cancelled);
    }
    static void rasterizeColumns(int[] pixels,List<MapColumn> cols,Map<Long,MapColumn> lookup,
                                 int tx,int ty,int orientation,double heightScale,long lastDepth,
                                 java.util.function.BooleanSupplier cancelled) {
        cols.sort(Comparator.comparingDouble((MapColumn c)->{double[] p=rotate(c.x(),c.z(),orientation);return p[0]+p[1];}).thenComparingInt(MapColumn::x).thenComparingInt(MapColumn::z));
        double[] n1=rotate(1,0,-orientation),n2=rotate(0,1,-orientation);
        for(MapColumn c:cols) {
            if(cancelled.getAsBoolean()) throw new CancellationException();
            if(depth(c.x(),c.z(),orientation)>lastDepth) continue;
            MapColumn a=lookup.get(coord(c.x()+(int)n1[0],c.z()+(int)n1[1])), b=lookup.get(coord(c.x()+(int)n2[0],c.z()+(int)n2[1]));
            if(!c.hasSpans() && (a==null || !a.hasSpans()) && (b==null || !b.hasSpans())) {
                double[] p=project(c.x(),c.z(),c.height(),orientation,heightScale); double x=p[0]-tx*(double)SIZE,y=p[1]-ty*(double)SIZE;
                face(pixels,x,y,c,a,heightScale,true); face(pixels,x,y,c,b,heightScale,false);
                fillQuad(pixels,x,y-1,x+2,y,x,y+1,x-2,y,c.color());
                if(c.waterDepth()>0) fillQuad(pixels,x,y-1,x+2,y,x,y+1,x-2,y,(0x80<<24)|(c.waterColor()&0xffffff));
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
                faceSpan(pixels,x,y,sTop,sBot,sGrounded,sColor,a,heightScale,true);
                faceSpan(pixels,x,y,sTop,sBot,sGrounded,sColor,b,heightScale,false);
                boolean topExposed=i==0 || spans.get(i-1).bottomY()>sTop+1;
                if(topExposed) {
                    fillQuad(pixels,x,y-1,x+2,y,x,y+1,x-2,y,sColor);
                    if(sWaterDepth>0) fillQuad(pixels,x,y-1,x+2,y,x,y+1,x-2,y,(0x80<<24)|(sWaterColor&0xffffff));
                }
            }
        }
    }
    private static void faceSpan(int[] pixels,double x,double y,int sTop,int sBot,boolean sGrounded,int sColor,MapColumn neighbor,double scale,boolean right) {
        int color=shade(sColor,right?.8:.6);
        MapColumn.visibleSideFaces(sTop,sBot,sGrounded,neighbor,(eBot,eTop,fadeStep)->{
            int drawColor=fadeStep==0 ? color : (color&0xffffff)|((int)(255*(1-(fadeStep-.5)/4.0))<<24);
            side(pixels,x,y,(sTop-eTop)*2*scale,(sTop-eBot+1)*2*scale,right,drawColor);
        });
    }
    private static long coord(int x,int z) { return ((long)x<<32)|(z&0xffffffffL); }
    private static void face(int[] pixels,double x,double y,MapColumn c,MapColumn neighbor,double scale,boolean right) {
        int depth=Math.max(0,c.height()-(neighbor==null?c.height()-4:neighbor.height()));
        if(depth==0) return;
        double length=depth*2*scale;
        int color=shade(c.color(),right?.8:.6);
        if(neighbor==null) {
            for(int i=0;i<depth;i++) { double a=i*2*scale,b=(i+1)*2*scale; int alpha=(int)(255*(1-(i+.5)/depth)); side(pixels,x,y,a,b,right,(color&0xffffff)|(alpha<<24)); }
        } else side(pixels,x,y,0,length,right,color);
    }
    private static void side(int[] p,double x,double y,double a,double b,boolean right,int color) {
        double edge=right?2:-2; fillQuad(p,x,y+1+a,x+edge,y+a,x+edge,y+b,x,y+1+b,color);
    }
    private static int shade(int c,double f) {return (c&0xff000000)|((int)((c>>16&255)*f)<<16)|((int)((c>>8&255)*f)<<8)|(int)((c&255)*f);}
    private static void fillQuad(int[] p,double x0,double y0,double x1,double y1,double x2,double y2,double x3,double y3,int color) {
        double minX=Math.min(Math.min(x0,x1),Math.min(x2,x3)), maxX=Math.max(Math.max(x0,x1),Math.max(x2,x3));
        double minY=Math.min(Math.min(y0,y1),Math.min(y2,y3)), maxY=Math.max(Math.max(y0,y1),Math.max(y2,y3));
        int xStart=Math.max(0,(int)Math.floor(minX)), xEnd=Math.min(SIZE,(int)Math.ceil(maxX));
        int yStart=Math.max(0,(int)Math.floor(minY)), yEnd=Math.min(SIZE,(int)Math.ceil(maxY));
        for(int y=yStart;y<yEnd;y++) {
            double py=y+.5;
            for(int x=xStart;x<xEnd;x++) {
                double px=x+.5;
                boolean inside=false;
                if((y0>py)!=(y3>py) && px<(x3-x0)*(py-y0)/(y3-y0)+x0) inside=!inside;
                if((y1>py)!=(y0>py) && px<(x0-x1)*(py-y1)/(y0-y1)+x1) inside=!inside;
                if((y2>py)!=(y1>py) && px<(x1-x2)*(py-y2)/(y1-y2)+x2) inside=!inside;
                if((y3>py)!=(y2>py) && px<(x2-x3)*(py-y3)/(y2-y3)+x3) inside=!inside;
                if(inside) p[y*SIZE+x]=blend(p[y*SIZE+x],color);
            }
        }
    }
    private static int blend(int dst,int src) {
        int a=src>>>24; if(a==255)return src; if(a==0)return dst; int da=dst>>>24, out=a+(da*(255-a)+127)/255; if(out==0)return 0;
        int result=out<<24; for(int shift=0;shift<24;shift+=8) { int s=(src>>>shift)&255,d=(dst>>>shift)&255; result|=((s*a+d*da*(255-a)/255)/out)<<shift; } return result;
    }
    public void close() {
        synchronized(this) { closed=true; generation++; cancelTasks(); levels.close(); diskChecked.clear(); sources.clear(); active=null; old=null; waitingSince.clear(); }
        for(Object account:pinned) GpuBudget.unpin(account); pinned.clear();
        for(Tile tile:tiles.values()) release(tile); tiles.clear(); positions.clear(); descendants.clear();
    }
}
