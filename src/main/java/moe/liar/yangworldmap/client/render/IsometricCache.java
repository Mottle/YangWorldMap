package moe.liar.yangworldmap.client.render;

import com.mojang.blaze3d.platform.NativeImage;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import moe.liar.yangworldmap.terrain.MapColumn;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

/** Screen-space tiles. All texture operations and cache bookkeeping run on the render thread. */
final class IsometricCache implements AutoCloseable {
    private static final int SIZE=512, MAX_PENDING=8, UPLOADS_PER_FRAME=2;
    private static final long BYTES=(long)SIZE*SIZE*4;
    private static final AtomicLong IDS=new AtomicLong();
    private static final ThreadPoolExecutor WORKER=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32),r->{Thread t=new Thread(r,"ywm-isometric");t.setDaemon(true);return t;});
    private record View(TerrainEngine terrain,String instance,String dimension,int orientation,double heightScale,int lod,TerrainEngine.ViewRequest request,int minY,int maxY) {}
    private record Key(View view,int x,int y,long revision) {}
    private final CpuBudget.Pixels<Key> levels=new CpuBudget.Pixels<>();
    private record Done(Key key,long generation,NativeImage image,Object account,boolean waiting) {}
    private static final class Tile { final Identifier id; final Object account; Tile(Identifier id,Object account){this.id=id;this.account=account;} }
    private final LinkedHashMap<Key,Tile> tiles=new LinkedHashMap<>(32,.75f,true);
    private record Position(TerrainEngine terrain,String instance,String dimension,int orientation,double heightScale,TerrainEngine.ViewRequest request,int lod,int x,int y) {}
    private final Map<Position,ArrayDeque<Key>> positions=new HashMap<>();
    private final Map<Position,Integer> descendants=new HashMap<>();
    private final Set<Key> pending=new HashSet<>();
    private final Map<Key,FutureTask<Void>> tasks=new HashMap<>();
    private final moe.liar.yangworldmap.core.RetryBackoff<Key> retries=new moe.liar.yangworldmap.core.RetryBackoff<>(256,250_000_000L,4_000_000_000L);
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
    private volatile long failures;
    private String viewportReason="none";
    private final Map<String,Long> waitingSince=new HashMap<>();
    private long maxWaitNanos;
    record Diagnostics(long evictionCount,int protectedRegionCount,int waitingCount,long failureCount,long maxWaitNanos,String lastFailure) { }
    Diagnostics snapshotDiagnostics() {
        long now=System.nanoTime(), max=maxWaitNanos;
        for(long since:waitingSince.values()) max=Math.max(max,now-since);
        var d=active==null ? new TerrainEngine.RenderDiagnostics(0,0,0) : active.terrain.renderDiagnostics();
        return new Diagnostics(d.evictionCount(),d.protectedRegionCount(),waitingSince.size(),failures,max,lastFailure);
    }
    public boolean readyForTesting() { return frameReady && old==null && !tiles.isEmpty(); }
    public String diagnostics() {
        var cpu=CpuBudget.usage();
        long ready=lastVisible.stream().filter(tiles::containsKey).count();
        return "active="+active+" old="+old+" visible="+lastVisible.size()+" ready="+ready+" tiles="+tiles.size()
                +" pending="+pending.size()+" completed="+completed.size()+" failed="+failures+" failure="+lastFailure+" viewport="+viewportReason
                +" workspace="+lastWorkspace+" cpu="+cpu+" gpu="+GpuBudget.usedBytes()+"/"+GpuBudget.limitBytes()
                +" missing="+lastVisible.stream().filter(k->!tiles.containsKey(k) || lastReasons.containsKey(k)).limit(8).map(k->k+" reason="+lastReasons.getOrDefault(k,"tile pending/upload")).toList();
    }

    void render(UiRenderContext out,PixelRect bounds,TerrainEngine terrain,String instance,String dimension,MapViewState s,TerrainEngine.ViewRequest request) {
        if(closed || terrain==null || dimension==null) return;
        for(Object account:pinned) GpuBudget.unpin(account); pinned.clear();
        int lod=Math.max(0,Math.min(3,(int)Math.floor(-Math.log(Math.min(1,s.zoom))/Math.log(2))));
        int[] heights=terrain.recordedHeightBounds(dimension,-1);
        if(heights==null) {
            var level=Minecraft.getInstance().level;
            if(level!=null && level.dimension().identifier().toString().equals(dimension)) heights=new int[]{level.getMinY(),level.getMinY()+level.getHeight()-1};
            else heights=new int[]{-64,320};
        }
        View want=new View(terrain,instance,dimension,Math.floorMod(s.orientation,4),s.heightScale,lod,request,heights[0],heights[1]);
        long epoch=terrain.terrainEpoch();
        boolean contextChanged=active!=null && (active.terrain!=terrain || !Objects.equals(active.instance,instance)
                || !Objects.equals(active.dimension,dimension) || terrainEpoch!=epoch);
        if(!want.equals(active) || contextChanged) {
            View displayed=old!=null ? old : active;
            synchronized(this) {
                generation++; cancelTasks();
                if(active!=null && active.terrain!=terrain) active.terrain.releaseRenderRegions(this);
                if(contextChanged) levels.clear();
                active=want;
            }
            if(contextChanged) {
                old=null;
                for(Tile tile:tiles.values()) release(tile);
                tiles.clear(); positions.clear(); descendants.clear();
            } else if(displayed!=null && displayed.orientation!=want.orientation) old=displayed;
            else old=null;
            terrainEpoch=epoch;
        }
        Frame frame=new Frame();
        List<Key> visible=visible(active,bounds,s,frame);
        List<Key> oldVisible=old==null ? List.of() : visible(old,bounds,s,frame);
        List<Selection> plan=select(active,visible);
        List<Selection> oldPlan=old==null ? List.of() : select(old,oldVisible);
        pinPlans(plan,oldPlan);
        int uploaded=0;
        Done d;
        while((d=completed.poll())!=null) {
            if(d.generation!=generation || !d.key.view.equals(active) || uploaded>=UPLOADS_PER_FRAME) {
                if(d.generation==generation && d.key.view.equals(active) && uploaded>=UPLOADS_PER_FRAME) { completed.add(d); break; }
                discard(d); continue;
            }
            pending.remove(d.key);
            tasks.remove(d.key);
            if(d.image==null) { if(!d.waiting) retries.failed(d.key,System.nanoTime()); continue; }
            if(!d.key.equals(key(active,d.key.x,d.key.y,frame)) || frame.reasons.containsKey(d.key)) { discard(d); continue; }
            Object account=new Object();
            Key completedKey=d.key;
            GpuBudget.register(account, 0, ()->{ Tile removed=removeTile(completedKey); if(removed!=null) release(removed); else GpuBudget.release(account); });
            boolean reserved=GpuBudget.reserve(account,BYTES);
            if(!reserved && old!=null) {
                old=null; oldVisible=List.of(); oldPlan=List.of();
                pinPlans(plan,oldPlan);
                reserved=GpuBudget.reserve(account,BYTES);
            }
            while(!reserved && evictReplacement(d.key,plan,oldPlan)) {
                plan=select(active,visible);
                pinPlans(plan,oldPlan);
                reserved=GpuBudget.reserve(account,BYTES);
            }
            if(!reserved) { failures++; lastFailure="GPU reservation failed for "+d.key+" used="+GpuBudget.usedBytes(); GpuBudget.release(account); discard(d); retries.failed(d.key,System.nanoTime());continue; }
            Identifier id=Identifier.fromNamespaceAndPath("yangworldmap","isometric/"+IDS.incrementAndGet());
            try {
                Minecraft.getInstance().getTextureManager().register(id,new DynamicTexture(()->id.toString(),d.image));
                CpuBudget.release(d.account);
                Tile replaced=tiles.put(d.key,new Tile(id,account)); index(d.key); if(replaced!=null) release(replaced);
                plan=select(active,visible);
                pinPlans(plan,oldPlan);
                uploaded++;
                retries.succeeded(d.key);
            } catch(RuntimeException e) { failures++; lastFailure="GPU upload failed for "+d.key+": "+e; GpuBudget.release(account); discard(d); retries.failed(d.key,System.nanoTime()); }
        }
        lastVisible=visible;
        lastReasons=Map.copyOf(frame.reasons);
        long now=System.nanoTime(); Set<String> waitingNow=new HashSet<>();
        for(Key k:visible) { String reason=frame.reasons.get(k); if(reason!=null && reason.endsWith(" loading")) {
            String id=k.x+":"+k.y+":"+k.view.lod; waitingNow.add(id); waitingSince.putIfAbsent(id,now);
        } }
        waitingSince.entrySet().removeIf(e->{ if(waitingNow.contains(e.getKey())) return false; maxWaitNanos=Math.max(maxWaitNanos,now-e.getValue()); return true; });
        boolean ready=!visible.isEmpty();
        for(Key key:visible) if(frame.reasons.containsKey(key)) ready=false; else if(!tiles.containsKey(key)) { ready=false; schedule(key); }
        if(old!=null && ready) { old=null; oldPlan=List.of(); }
        View displayed=old!=null ? old : active;
        UnexploredMapBackground.render(out,bounds,s,displayed.orientation);
        drawView(out,bounds,s,displayed,old!=null ? oldPlan : plan);
        frameReady=ready;
        lastReadyCount=(int)visible.stream().filter(k->tiles.containsKey(k) && !frame.reasons.containsKey(k)).count();
        if(ready || old!=null) incompleteSince=0;
        else if(incompleteSince==0) incompleteSince=now;
        else if(now-incompleteSince>5_000_000_000L && now-lastIncompleteLog>10_000_000_000L) {
            lastIncompleteLog=now;
            LOG.warn("Isometric view incomplete for {} s: {}",(now-incompleteSince)/1_000_000_000L,diagnostics());
        }
    }

    private void schedule(Key key) {
        if(!retries.ready(key,System.nanoTime()) || pending.size()>=MAX_PENDING || !pending.add(key)) return;
        long gen=generation;
        FutureTask<Void> task=new FutureTask<>(()->{
            NativeImage image=null;
            Object workspace=new Object(), imageAccount=new Object(), lease=new Object();
            boolean waiting=false;
            try {
                long bytes=workspaceBytes(key.view);
                lastWorkspace=bytes;
                int[] area=renderBounds(key.view,key.x,key.y,key.view.lod);
                key.view.terrain.leaseRenderRegions(lease,key.view.dimension,-1,area[0],area[1],area[2],area[3],true);
                if(bytes<0 || !key.view.terrain.reserveRenderWorkspace(workspace,bytes,key.view.dimension,-1,area[0],area[1],area[2],area[3])) throw new IllegalStateException("workspace reservation failed: "+bytes+" "+CpuBudget.usage());
                image=generate(key,workspace,bytes,()->closed || gen!=generation || Thread.currentThread().isInterrupted());
                lastWorkspace=CpuBudget.reservedBytes(workspace);
                if(!CpuBudget.transfer(workspace,imageAccount,BYTES,null)) throw new TerrainEngine.RenderWorkspaceException("image reservation failed");
                synchronized(this) {
                    if(!closed && gen==generation) { completed.add(new Done(key,gen,image,imageAccount,false)); image=null; imageAccount=null; }
                }
            } catch(TerrainEngine.RegionUnavailableException error) { waiting=true; }
            catch(CancellationException error) { waiting=true; }
            catch(RuntimeException error) { failures++; lastWorkspace=CpuBudget.reservedBytes(workspace); lastFailure=key+" "+error; }
            finally {
                try { if(image!=null) image.close(); }
                finally {
                    key.view.terrain.releaseRenderRegions(lease);
                    CpuBudget.release(workspace);
                    if(imageAccount!=null) CpuBudget.release(imageAccount);
                    synchronized(this) { if(!closed && gen==generation && imageAccount!=null) completed.add(new Done(key,gen,null,null,waiting)); }
                }
            }
            return null;
        });
        tasks.put(key,task);
        try { WORKER.execute(task); } catch(RejectedExecutionException e) { tasks.remove(key); pending.remove(key); retries.failed(key,System.nanoTime()); }
    }
    private void cancelTasks() {
        for(FutureTask<Void> task:tasks.values()) { task.cancel(true); WORKER.remove(task); }
        tasks.clear(); pending.clear(); retries.clear();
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
    private record Region(TerrainEngine terrain,String dimension,int x,int z,int minX,int minZ,int maxX,int maxZ) {}
    private record Revision(long revision,long availability,String status) {}
    private static final class Frame {
        final Map<Region,Revision> regions=new HashMap<>();
        final Map<Key,Key> keys=new HashMap<>();
        final Map<Key,String> reasons=new HashMap<>();
    }
    private List<Key> visible(View v,PixelRect b,MapViewState s,Frame frame) {
        double[] center=project(s.centerX,s.centerZ,64,v.orientation,v.heightScale);
        double scale=s.zoom*(1<<v.lod), tile=SIZE*scale;
        int x0=(int)Math.floor((center[0]*s.zoom-b.width()/2.0)/tile), x1=(int)Math.floor((center[0]*s.zoom+b.width()/2.0)/tile);
        int y0=(int)Math.floor((center[1]*s.zoom-b.height()/2.0)/tile), y1=(int)Math.floor((center[1]*s.zoom+b.height()/2.0)/tile);
        List<Key> keys=new ArrayList<>();
        long width=(long)x1-x0+1, height=(long)y1-y0+1;
        if(!Double.isFinite(tile) || tile<=0 || width<=0 || height<=0 || width>1024 || height>1024 || width*height>1024) { viewportReason="invalid or oversized viewport"; return keys; }
        viewportReason="none";
        if(v==active) {
            int minX=Integer.MAX_VALUE,minZ=Integer.MAX_VALUE,maxX=Integer.MIN_VALUE,maxZ=Integer.MIN_VALUE;
            try {
                for(long y=y0;y<=y1;y++) for(long x=x0;x<=x1;x++) {
                    int[] area=renderBounds(v,(int)x,(int)y,v.lod);
                    minX=Math.min(minX,area[0]); minZ=Math.min(minZ,area[1]); maxX=Math.max(maxX,area[2]); maxZ=Math.max(maxZ,area[3]);
                }
                v.terrain.touchRenderRegions(this,v.dimension,-1,minX,minZ,maxX,maxZ);
            } catch(CancellationException error) { v.terrain.releaseRenderRegions(this); }
        }
        for(long y=y0;y<=y1;y++) for(long x=x0;x<=x1;x++) keys.add(key(v,(int)x,(int)y,frame));
        keys.sort(Comparator.comparingDouble(k->Math.hypot((k.x+.5)*tile-center[0]*s.zoom,(k.y+.5)*tile-center[1]*s.zoom)));
        return keys;
    }
    private static Key key(View v,int tx,int ty) {
        return key(v,tx,ty,null);
    }
    private static Key key(View v,int tx,int ty,Frame frame) {
        Key lookup=new Key(v,tx,ty,0);
        if(frame!=null) { Key existing=frame.keys.get(lookup); if(existing!=null) return existing; }
        double size=(double)SIZE*(1<<v.lod), left=tx*size-4, right=((double)tx+1)*size+4;
        double top=ty*size-4, bottom=((double)ty+1)*size+4;
        int min=v.minY, max=v.maxY;
        double minX=Double.POSITIVE_INFINITY,minZ=minX,maxX=Double.NEGATIVE_INFINITY,maxZ=maxX;
        for(double sx:new double[]{left,right}) for(double sy:new double[]{top,bottom}) for(double h:new double[]{(double)min-4,max}) {
            double sum=sy+2*(h-64)*v.heightScale,diff=sx/2;
            double[] w=rotate((sum+diff)/2,(sum-diff)/2,-v.orientation);
            minX=Math.min(minX,w[0]); maxX=Math.max(maxX,w[0]); minZ=Math.min(minZ,w[1]); maxZ=Math.max(maxZ,w[1]);
        }
        if(!Double.isFinite(minX) || !Double.isFinite(maxX) || !Double.isFinite(minZ) || !Double.isFinite(maxZ) || minX<Integer.MIN_VALUE+4.0 || maxX>Integer.MAX_VALUE-4.0 || minZ<Integer.MIN_VALUE+4.0 || maxZ>Integer.MAX_VALUE-4.0) { if(frame!=null) frame.reasons.put(lookup,"coordinate overflow"); return lookup; }
        long hash=1;
        String reason=null;
        long regionCount=((long)Math.floorDiv((int)Math.ceil(maxX)+2,512)-Math.floorDiv((int)Math.floor(minX)-2,512)+1)*((long)Math.floorDiv((int)Math.ceil(maxZ)+2,512)-Math.floorDiv((int)Math.floor(minZ)-2,512)+1);
        if(regionCount>1024) { if(frame!=null) frame.reasons.put(lookup,"too many regions: "+regionCount); return lookup; }
        for(int rz=Math.floorDiv((int)Math.floor(minZ)-2,512);rz<=Math.floorDiv((int)Math.ceil(maxZ)+2,512);rz++)
            for(int rx=Math.floorDiv((int)Math.floor(minX)-2,512);rx<=Math.floorDiv((int)Math.ceil(maxX)+2,512);rx++) {
                Region region=new Region(v.terrain,v.dimension,rx,rz,(int)Math.floor(minX)-2,(int)Math.floor(minZ)-2,(int)Math.ceil(maxX)+2,(int)Math.ceil(maxZ)+2);
                Revision revision=frame==null ? regionRevision(region) : frame.regions.computeIfAbsent(region,IsometricCache::regionRevision);
                hash=31*hash+revision.revision;
                hash=31*hash+revision.availability;
                hash=31*hash+revision.status.hashCode();
                if(!revision.status.equals("ready") && reason==null) reason="region "+rx+","+rz+" "+revision.status;
            }
        Key result=new Key(v,tx,ty,hash);
        if(frame!=null) { frame.keys.put(lookup,result); if(reason!=null) frame.reasons.put(result,reason); }
        return result;
    }
    private static Revision regionRevision(Region region) {
        var info=region.terrain.renderRegion(region.dimension,-1,region.x,region.z,region.minX,region.minZ,region.maxX,region.maxZ);
        return new Revision(info.revision(),info.availability(),info.status());
    }
    private static Position position(View v,int lod,int x,int y) {
        return new Position(v.terrain,v.instance,v.dimension,v.orientation,v.heightScale,v.request,lod,x,y);
    }
    private void index(Key key) {
        Position p=position(key.view,key.view.lod,key.x,key.y);
        ArrayDeque<Key> keys=positions.get(p);
        if(keys==null) {
            keys=new ArrayDeque<>(); positions.put(p,keys);
            adjustAncestors(key,1);
        }
        keys.remove(key); keys.addLast(key);
    }
    private void adjustAncestors(Key key,int delta) {
        for(int lod=key.view.lod+1;lod<=3;lod++) {
            int factor=1<<(lod-key.view.lod);
            Position p=position(key.view,lod,Math.floorDiv(key.x,factor),Math.floorDiv(key.y,factor));
            int count=descendants.getOrDefault(p,0)+delta;
            if(count==0) descendants.remove(p); else descendants.put(p,count);
        }
    }
    private void unindex(Key key) {
        Position p=position(key.view,key.view.lod,key.x,key.y);
        ArrayDeque<Key> keys=positions.get(p);
        if(keys!=null) {
            keys.remove(key);
            if(keys.isEmpty()) { positions.remove(p); adjustAncestors(key,-1); }
        }
    }
    private Tile removeTile(Key key) {
        Tile tile=tiles.remove(key); if(tile!=null) unindex(key); return tile;
    }
    private record Selection(Key source,Tile tile,int lod,int x,int y,float u0,float v0,float u1,float v1) {}
    private Key cached(View v,int lod,int x,int y) {
        ArrayDeque<Key> keys=positions.get(position(v,lod,x,y));
        return keys==null ? null : keys.peekLast();
    }
    private List<Selection> select(View v,List<Key> visible) {
        List<Selection> result=new ArrayList<>();
        for(Key key:visible) {
            if(tiles.containsKey(key)) addSelection(result,key,v.lod,key.x,key.y);
            else selectFallback(result,v,v.lod,key.x,key.y);
        }
        return result;
    }
    private void addSelection(List<Selection> result,Key source,int lod,int x,int y) {
        Tile tile=tiles.get(source);
        if(tile==null) return;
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
        for(int parent=lod;parent<=3;parent++) {
            int factor=1<<(parent-lod);
            Key coarse=cached(v,parent,Math.floorDiv(x,factor),Math.floorDiv(y,factor));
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
    private void drawView(UiRenderContext out,PixelRect b,MapViewState s,View v,List<Selection> plan) {
        double[] center=project(s.centerX,s.centerZ,64,v.orientation,v.heightScale);
        double originX=b.x()+b.width()/2.0-center[0]*s.zoom, originY=b.y()+b.height()/2.0-center[1]*s.zoom;
        for(Selection selection:plan) {
            GpuBudget.touch(selection.tile.account);
            double size=SIZE*s.zoom*(1<<selection.lod);
            int x0=(int)Math.round(originX+selection.x*size), x1=(int)Math.round(originX+((double)selection.x+1)*size);
            int y0=(int)Math.round(originY+selection.y*size), y1=(int)Math.round(originY+((double)selection.y+1)*size);
            if(x1>x0 && y1>y0) out.texture(selection.tile.id,new PixelRect(x0,y0,x1-x0,y1-y0),selection.u0,selection.v0,selection.u1,selection.v1);
        }
    }
    private static void release(Tile tile) { Minecraft.getInstance().getTextureManager().release(tile.id); GpuBudget.release(tile.account); }
    private static double[] rotate(double x,double z,int o) { return switch(Math.floorMod(o,4)){case 1->new double[]{-z,x};case 2->new double[]{-x,-z};case 3->new double[]{z,-x};default->new double[]{x,z};}; }
    private static double[] project(double x,double z,double h,int o,double scale) { double[] p=rotate(x,z,o); return new double[]{2*(p[0]-p[1]),p[0]+p[1]-2*(h-64)*scale}; }

    private NativeImage generate(Key key,Object workspace,long fixedBytes,java.util.function.BooleanSupplier cancelled) {
        int[] pixels=renderLevel(key.view,key.x,key.y,key.view.lod,workspace,fixedBytes,cancelled);
        Frame check=new Frame();
        if(cancelled.getAsBoolean() || !key.equals(key(key.view,key.x,key.y,check)) || check.reasons.containsKey(key)) throw new CancellationException();
        NativeImage image=new NativeImage(SIZE,SIZE,false);
        try {
            for(int y=0;y<SIZE;y++) {
                if(cancelled.getAsBoolean()) throw new CancellationException();
                for(int x=0;x<SIZE;x++) {
                    int pixel=pixels[y*SIZE+x];
                    image.setPixel(x,y,key.view.request.opaqueCoverage() && (pixel>>>24)!=0 ? pixel|0xff000000 : pixel);
                }
            }
            return image;
        } catch(RuntimeException | Error e) { image.close(); throw e; }
    }
    private int[] renderLevel(View v,int tx,int ty,int lod,Object workspace,long fixedBytes,java.util.function.BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean()) throw new CancellationException();
        View level=new View(v.terrain,v.instance,v.dimension,v.orientation,v.heightScale,lod,v.request,v.minY,v.maxY);
        Key cacheKey=key(level,tx,ty);
        int[] cached=levels.get(cacheKey); if(cached!=null) return cached;
        if(lod==0) { int[] base=renderBase(v,tx,ty,workspace,fixedBytes,cancelled); cacheLevel(cacheKey,base,cancelled); return base; }
        int[] result=new int[SIZE*SIZE];
        for(int dy=0;dy<2;dy++) for(int dx=0;dx<2;dx++) {
            int[] child=renderLevel(v,Math.addExact(Math.multiplyExact(tx,2),dx),Math.addExact(Math.multiplyExact(ty,2),dy),lod-1,workspace,fixedBytes,cancelled);
            for(int y=0;y<SIZE/2;y++) for(int x=0;x<SIZE/2;x++) {
                int i=2*y*SIZE+2*x;
                result[(dy*SIZE/2+y)*SIZE+dx*SIZE/2+x]=average(child[i],child[i+1],child[i+SIZE],child[i+SIZE+1]);
            }
        }
        cacheLevel(cacheKey,result,cancelled);
        return result;
    }
    private void cacheLevel(Key cacheKey,int[] pixels,java.util.function.BooleanSupplier cancelled) {
        Frame check=new Frame();
        if(cancelled.getAsBoolean() || !cacheKey.equals(key(cacheKey.view,cacheKey.x,cacheKey.y,check)) || check.reasons.containsKey(cacheKey)) return;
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
            double sum=sy+2*(h-64)*v.heightScale, diff=sx/2;
            double[] w=rotate((sum+diff)/2,(sum-diff)/2,-v.orientation);
            minX=Math.min(minX,w[0]); maxX=Math.max(maxX,w[0]); minZ=Math.min(minZ,w[1]); maxZ=Math.max(maxZ,w[1]);
        }
        if(minX<Integer.MIN_VALUE+4.0 || maxX>Integer.MAX_VALUE-4.0 || minZ<Integer.MIN_VALUE+4.0 || maxZ>Integer.MAX_VALUE-4.0) throw new CancellationException();
        return new int[]{(int)Math.floor(minX)-2,(int)Math.floor(minZ)-2,(int)Math.ceil(maxX)+2,(int)Math.ceil(maxZ)+2};
    }
    private static long depth(int x,int z,int orientation) {
        return switch(orientation) { case 1 -> (long)x-z; case 2 -> -(long)x-z; case 3 -> (long)z-x; default -> (long)x+z; };
    }
    private static int[] renderBase(View v,int tx,int ty,Object workspace,long fixedBytes,java.util.function.BooleanSupplier cancelled) {
        int[] pixels=new int[SIZE*SIZE];
        int[] area=renderBounds(v,tx,ty,0);
        int x0=area[0],z0=area[1],x1=area[2],z1=area[3];
        long first=Long.MAX_VALUE,last=Long.MIN_VALUE;
        for(int x:new int[]{x0,x1}) for(int z:new int[]{z0,z1}) { long d=depth(x,z,v.orientation); first=Math.min(first,d); last=Math.max(last,d); }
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
        return pixels;
    }
    private static void renderBatch(View v,int tx,int ty,Object workspace,long fixedBytes,java.util.function.BooleanSupplier cancelled,
                                    int[] pixels,int x0,int z0,int x1,int z1,long first,long last) {
        if(cancelled.getAsBoolean()) throw new CancellationException();
        // Both visible neighbours are one step farther in rotated depth.
        List<MapColumn> cols=v.terrain.renderColumns(v.dimension,-1,x0,z0,x1,z1,v.request,workspace,fixedBytes,v.orientation,first,last+1);
        Map<Long,MapColumn> lookup=new HashMap<>(); for(MapColumn c:cols) lookup.put(coord(c.x(),c.z()),c);
        cols.sort(Comparator.comparingDouble((MapColumn c)->{double[] p=rotate(c.x(),c.z(),v.orientation);return p[0]+p[1];}).thenComparingInt(MapColumn::x).thenComparingInt(MapColumn::z));
        double[] n1=rotate(1,0,-v.orientation),n2=rotate(0,1,-v.orientation);
        for(MapColumn c:cols) {
            if(cancelled.getAsBoolean()) throw new CancellationException();
            if(depth(c.x(),c.z(),v.orientation)>last) continue;
            double[] p=project(c.x(),c.z(),c.height(),v.orientation,v.heightScale); double x=p[0]-tx*(double)SIZE,y=p[1]-ty*(double)SIZE;
            MapColumn a=lookup.get(coord(c.x()+(int)n1[0],c.z()+(int)n1[1])), b=lookup.get(coord(c.x()+(int)n2[0],c.z()+(int)n2[1]));
            face(pixels,x,y,c,a,v.heightScale,true); face(pixels,x,y,c,b,v.heightScale,false);
            polygon(pixels,new double[]{x,x+2,x,x-2},new double[]{y-1,y,y+1,y},c.color());
            if(c.waterDepth()>0) polygon(pixels,new double[]{x,x+2,x,x-2},new double[]{y-1,y,y+1,y},(0x80<<24)|(c.waterColor()&0xffffff));
        }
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
        double edge=right?2:-2; polygon(p,new double[]{x,x+edge,x+edge,x},new double[]{y+1+a,y+a,y+b,y+1+b},color);
    }
    private static int shade(int c,double f) {return (c&0xff000000)|((int)((c>>16&255)*f)<<16)|((int)((c>>8&255)*f)<<8)|(int)((c&255)*f);}
    private static void polygon(int[] p,double[] xs,double[] ys,int color) {
        double minX=Arrays.stream(xs).min().orElse(0),maxX=Arrays.stream(xs).max().orElse(0),minY=Arrays.stream(ys).min().orElse(0),maxY=Arrays.stream(ys).max().orElse(0);
        for(int y=Math.max(0,(int)Math.floor(minY));y<Math.min(SIZE,(int)Math.ceil(maxY));y++) for(int x=Math.max(0,(int)Math.floor(minX));x<Math.min(SIZE,(int)Math.ceil(maxX));x++) {
            boolean inside=false; for(int i=0,j=xs.length-1;i<xs.length;j=i++) if((ys[i]>y+.5)!=(ys[j]>y+.5) && x+.5<(xs[j]-xs[i])*(y+.5-ys[i])/(ys[j]-ys[i])+xs[i]) inside=!inside;
            if(inside) p[y*SIZE+x]=blend(p[y*SIZE+x],color);
        }
    }
    private static int blend(int dst,int src) {
        int a=src>>>24; if(a==255)return src; if(a==0)return dst; int da=dst>>>24, out=a+(da*(255-a)+127)/255; if(out==0)return 0;
        int result=out<<24; for(int shift=0;shift<24;shift+=8) { int s=(src>>>shift)&255,d=(dst>>>shift)&255; result|=((s*a+d*da*(255-a)/255)/out)<<shift; } return result;
    }
    public void close() {
        synchronized(this) { closed=true; generation++; cancelTasks(); levels.close(); if(active!=null) active.terrain.releaseRenderRegions(this); active=null; old=null; waitingSince.clear(); }
        for(Object account:pinned) GpuBudget.unpin(account); pinned.clear();
        for(Tile tile:tiles.values()) release(tile); tiles.clear(); positions.clear(); descendants.clear();
    }
}
