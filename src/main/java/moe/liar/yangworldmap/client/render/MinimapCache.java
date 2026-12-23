package moe.liar.yangworldmap.client.render;

import com.mojang.blaze3d.platform.NativeImage;
import moe.liar.yangworldmap.cache.GpuBudget;
import moe.liar.yangworldmap.client.platform.DynamicMapTexture;
import moe.liar.yangworldmap.terrain.MapTile;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.resources.Identifier;

/** World-coordinate ring with separately tracked exposed slots and pending refreshes. */
final class MinimapCache implements AutoCloseable {
    private static final int ROW_SHIFT=10, CELL_SHIFT=5, CELLS_SHIFT=ROW_SHIFT-CELL_SHIFT;
    private static final int SIZE=1<<ROW_SHIFT, PIXEL_BUDGET=SIZE*32, CELL=1<<CELL_SHIFT, CELLS_MASK=(1<<CELLS_SHIFT)-1, SINGLE_UPLOAD_MAX=384;
    record Window(int firstX, int firstZ, int span) {}
    /** Builds a 32x32 cell dirty bitmask in one forward scan over the pixel BitSet. */
    static long[] dirtyCellMask(BitSet dirty) {
        int cellsPerAxis=SIZE>>>CELL_SHIFT;
        long[] mask=new long[(cellsPerAxis*cellsPerAxis)/64];
        for(int bit=dirty.nextSetBit(0); bit>=0; ) {
            int cellX=(bit&(SIZE-1))>>>CELL_SHIFT;
            int cellZ=bit>>>(ROW_SHIFT+CELL_SHIFT);
            int idx=(cellZ<<CELLS_SHIFT)|cellX;
            mask[idx>>>6]|=1L<<(idx&63);
            bit=dirty.nextSetBit(((bit>>>CELL_SHIFT)+1)<<CELL_SHIFT);
        }
        return mask;
    }
    private static final AtomicLong IDS=new AtomicLong();
    private record Source(MapTile tile,NativeImage image) {}
    private DynamicMapTexture texture;
    private Identifier id;
    private String dimension,instance;
    private int layer,step,firstX,firstZ,span;
    private boolean window,pinned;
    private TerrainEngine.ViewRequest request;
    // Bits use physical ring coordinates, so moving the window never moves valid pixels.
    private final BitSet dirty=new BitSet(SIZE*SIZE);
    private final BitSet clearPending=new BitSet(SIZE*SIZE);
    private final BitSet clearedPendingUpload=new BitSet(SIZE*SIZE);
    private final BitSet sampledPendingUpload=new BitSet(SIZE*SIZE);
    private final long[] dirtyCells=new long[(SIZE>>>CELL_SHIFT)*(SIZE>>>CELL_SHIFT)];
    private long lastTerrainSyncNanos;
    private boolean hasTerrainSync, hadMissingTiles;
    private List<MapTile> previousTiles=List.of();
    private long lastUploadBytes;
    private TerrainEngine leaseTerrain;
    private final GuiQuadBatch overlayBatch = new GuiQuadBatch();

    GuiQuadBatch beginOverlay() {
        overlayBatch.reset();
        return overlayBatch;
    }

    Identifier texture(){return clearPending.isEmpty()?id:null;}
    void unpin() { if(pinned) { GpuBudget.unpin(this); pinned=false; } }
    int step(){return step;}
    long lastUploadBytes(){return lastUploadBytes;}
    private int lastCenterX,lastCenterZ;
    /** Whether the pixel under the player is filled; terrain grows outward, so it comes first. */
    boolean centerFilledForTesting() {
        var pixels=texture==null?null:texture.pixels();
        if(pixels==null)return false;
        return (pixels.getPixel(Math.floorMod(lastCenterX,SIZE),Math.floorMod(lastCenterZ,SIZE))>>>24)!=0;
    }
    boolean hasTerrainForTesting() {
        var pixels=texture==null?null:texture.pixels();
        if(texture()==null||pixels==null)return false;
        for(int z=0;z<span;z+=4)for(int x=0;x<span;x+=4)
            if((pixels.getPixel(Math.floorMod(firstX+x,SIZE),Math.floorMod(firstZ+z,SIZE))>>>24)!=0)return true;
        return false;
    }

    void update(TerrainEngine terrain,String inst,String dim,int currentLayer,double x,double z,int coverage,TerrainEngine.ViewRequest view) {
        lastUploadBytes=0;
        if(pinned) { GpuBudget.unpin(this); pinned=false; }
        int wanted=1; while(wanted<64 && coverage*1.5/wanted>SIZE) wanted*=2;
        boolean structuralReset=texture==null || !Objects.equals(instance,inst) || !Objects.equals(dimension,dim) || layer!=currentLayer || step!=wanted;
        if(structuralReset) {
            close(); instance=inst;dimension=dim;layer=currentLayer;step=wanted;request=view;
            GpuBudget.register(this,2,this::close);
            if(!GpuBudget.reserve(this,(long)SIZE*SIZE*4)) { GpuBudget.release(this); return; }
            id=Identifier.fromNamespaceAndPath("yangworldmap","minimap/"+IDS.incrementAndGet());
            texture=DynamicMapTexture.create(id,SIZE,SIZE,true,false);
            // DynamicTexture's constructor already uploads the zero-filled initial image.
            lastUploadBytes+=(long)SIZE*SIZE*4;
        } else if(!Objects.equals(request,view)) {
            request=view;
            hasTerrainSync=false;
            hadMissingTiles=true;
            lastTerrainSyncNanos=0;
            if(window) markRect(firstX,firstZ,(long)firstX+span,(long)firstZ+span,true);
        }
        GpuBudget.pin(this); pinned=true;
        NativeImage output=texture.pixels(); if(output==null)return;
        int centerX=(int)Math.floor(x/step),centerZ=(int)Math.floor(z/step);
        lastCenterX=centerX; lastCenterZ=centerZ;
        int requiredSpan=Math.min(SIZE,Math.max(32,(int)Math.ceil(coverage*1.5/step)+8));
        boolean keepWindow=window && windowCovers(firstX,firstZ,span,centerX,centerZ,requiredSpan,paddedSpan(requiredSpan));
        long nowNanos=System.nanoTime();
        if(!structuralReset && hasTerrainSync && leaseTerrain==terrain && keepWindow
                && clearPending.isEmpty() && dirty.isEmpty() && clearedPendingUpload.isEmpty() && sampledPendingUpload.isEmpty()
                && !hadMissingTiles && !terrain.hasReadyTiles()
                && nowNanos-lastTerrainSyncNanos<100_000_000L) {
            return;
        }
        if(!keepWindow) {
            Window target=targetWindow(window,firstX,firstZ,span,centerX,centerZ,requiredSpan);
            planWindow(target.firstX(),target.firstZ(),target.span());
        }
        if(leaseTerrain!=null && leaseTerrain!=terrain) leaseTerrain.releaseRenderRegions(this);
        leaseTerrain=terrain;
        terrain.touchRenderRegions(this,dim,currentLayer,clamp((double)firstX*step),clamp((double)firstZ*step),clamp(((double)firstX+span)*step),clamp(((double)firstZ+span)*step));
        List<MapTile> tiles=terrain.tiles(dim,(double)firstX*step,(double)firstZ*step,((double)firstX+span)*step,((double)firstZ+span)*step,1.0/step,currentLayer,view);
        hasTerrainSync=true;
        lastTerrainSyncNanos=nowNanos;
        hadMissingTiles=terrain.lastQueryIncomplete();
        var budget=terrain.frameBudget();
        long start=System.nanoTime();
        try {
            updatePixels(terrain,tiles,output,centerX,centerZ,start+budget.minimapNanos());
        } finally {
            budget.chargeMinimap(System.nanoTime()-start);
        }
    }

    private void updatePixels(TerrainEngine terrain,List<MapTile> tiles,NativeImage output,int centerX,int centerZ,long deadline) {
        planTiles(tiles);
        int remaining=clearExposed(output,PIXEL_BUDGET,deadline);
        if(!clearPending.isEmpty()) {
            flushCleared();
            return;
        }
        if(remaining==0 || (!clearedPendingUpload.isEmpty() && System.nanoTime()>=deadline)) {
            if(!clearedPendingUpload.isEmpty()) flushCleared();
            return;
        }
        if(dirty.isEmpty()) {
            if(!clearedPendingUpload.isEmpty()) flushCleared();
            return;
        }
        terrain.pinTiles(tiles);
        try {
            List<Source> sources=new ArrayList<>();
            for(MapTile tile:tiles) {
                NativeImage pixels=DynamicMapTexture.pixelsOf(tile.texture());
                if(pixels!=null) sources.add(new Source(tile,pixels));
            }
            // Fill 32x32 cells nearest the player first, so the minimap grows outward instead of top to bottom.
            int originX=Math.floorMod(firstX,SIZE), originZ=Math.floorMod(firstZ,SIZE);
            double playerX=centerX-(double)firstX, playerZ=centerZ-(double)firstZ;
            long[] dirtyMask=dirtyCellMask(dirty);
            int cellCount=0;
            for(int wi=0;wi<dirtyMask.length;wi++) {
                long word=dirtyMask[wi];
                while(word!=0) {
                    int bit=Long.numberOfTrailingZeros(word);
                    word&=word-1;
                    int idx=(wi<<6)|bit;
                    int cx=(idx&CELLS_MASK)<<CELL_SHIFT, cz=(idx>>>CELLS_SHIFT)<<CELL_SHIFT;
                    double lx=Math.floorMod(cx+CELL/2-originX,SIZE)-playerX, lz=Math.floorMod(cz+CELL/2-originZ,SIZE)-playerZ;
                    long dist=(long)Math.min(Integer.MAX_VALUE,lx*lx+lz*lz);
                    dirtyCells[cellCount++]=(dist<<20)|idx;
                }
            }
            Arrays.sort(dirtyCells,0,cellCount);
            List<Source> cellSources=new ArrayList<>(sources.size());
            int sampledCells=0;
            for(int ci=0;ci<cellCount;ci++) {
                if(remaining<=0 || (sampledCells>0 && System.nanoTime()>=deadline)) break;
                int idx=(int)(dirtyCells[ci]&0xfffffL);
                int px=(idx&CELLS_MASK)<<CELL_SHIFT, py=(idx>>>CELLS_SHIFT)<<CELL_SHIFT;
                sampledCells++;
                filterCellSources(sources,cellSources,px,py,originX,originZ);
                int minDx=CELL, maxDx=-1, minDy=CELL, maxDy=-1;
                for(int dy=0;dy<CELL;dy++) {
                    int ringZ=py+dy, rowStart=ringZ*SIZE+px;
                    boolean rowInit=false;
                    double worldZ=0;
                    for(int dx=0;dx<CELL;dx++) {
                        if(!dirty.get(rowStart+dx)) continue;
                        if(!rowInit) {
                            long wz=(long)firstZ+Math.floorMod(ringZ-originZ,SIZE);
                            worldZ=(double)wz*step;
                            rowInit=true;
                        }
                        int ringX=px+dx;
                        long wx=(long)firstX+Math.floorMod(ringX-originX,SIZE);
                        double worldX=(double)wx*step;
                        int argb=0;
                        for(int i=cellSources.size()-1;i>=0;i--) {
                            Source src=cellSources.get(i); MapTile tile=src.tile;
                            if(worldX>=tile.x() && worldX<(double)tile.x()+tile.size() && worldZ>=tile.z() && worldZ<(double)tile.z()+tile.size()) {
                                int sx=(int)((worldX-tile.sourceX())*src.image.getWidth()/tile.sourceSize());
                                int sz=(int)((worldZ-tile.sourceZ())*src.image.getHeight()/tile.sourceSize());
                                argb=src.image.getPixel(sx,sz); break;
                            }
                        }
                        output.setPixel(ringX,ringZ,argb);
                        if(dx<minDx) minDx=dx; if(dx>maxDx) maxDx=dx;
                        if(dy<minDy) minDy=dy; if(dy>maxDy) maxDy=dy;
                    }
                }
                if(maxDx>=minDx) {
                    int upX=px+minDx, upY=py+minDy, upW=maxDx-minDx+1, upH=maxDy-minDy+1;
                    for(int dy=minDy;dy<=maxDy;dy++) {
                        int from=(py+dy)*SIZE+upX, to=from+upW;
                        sampledPendingUpload.set(from,to);
                        dirty.clear(from,to);
                        clearedPendingUpload.clear(from,to);
                    }
                    remaining-=upW*upH;
                } else {
                    for(int dy=0;dy<CELL;dy++) dirty.clear((py+dy)*SIZE+px,(py+dy)*SIZE+px+CELL);
                }
            }
            if(!clearedPendingUpload.isEmpty()) {
                sampledPendingUpload.or(clearedPendingUpload);
                clearedPendingUpload.clear();
            }
            if(!sampledPendingUpload.isEmpty()) flushRects(sampledPendingUpload);
        } finally { terrain.unpinTiles(tiles); }
    }

    private void filterCellSources(List<Source> all,List<Source> out,int px,int py,int originX,int originZ) {
        out.clear();
        long x0a=px<originX ? ((long)firstX+SIZE+px-originX)*step : Long.MAX_VALUE;
        long x1a=px<originX ? ((long)firstX+SIZE+Math.min(px+CELL,originX)-originX)*step : Long.MIN_VALUE;
        long x0b=px+CELL>originX ? ((long)firstX+Math.max(px,originX)-originX)*step : Long.MAX_VALUE;
        long x1b=px+CELL>originX ? ((long)firstX+px+CELL-originX)*step : Long.MIN_VALUE;
        long z0a=py<originZ ? ((long)firstZ+SIZE+py-originZ)*step : Long.MAX_VALUE;
        long z1a=py<originZ ? ((long)firstZ+SIZE+Math.min(py+CELL,originZ)-originZ)*step : Long.MIN_VALUE;
        long z0b=py+CELL>originZ ? ((long)firstZ+Math.max(py,originZ)-originZ)*step : Long.MAX_VALUE;
        long z1b=py+CELL>originZ ? ((long)firstZ+py+CELL-originZ)*step : Long.MIN_VALUE;
        for(Source src:all) {
            MapTile t=src.tile; long tx0=t.x(), tx1=tx0+t.size(), tz0=t.z(), tz1=tz0+t.size();
            boolean hitX=(x0a<x1a && tx0<x1a && tx1>x0a) || (x0b<x1b && tx0<x1b && tx1>x0b);
            if(!hitX) continue;
            boolean hitZ=(z0a<z1a && tz0<z1a && tz1>z0a) || (z0b<z1b && tz0<z1b && tz1>z0b);
            if(hitZ) out.add(src);
        }
    }
    private static int clamp(double value) { return (int)Math.max(Integer.MIN_VALUE,Math.min(Integer.MAX_VALUE,Math.floor(value))); }

    private void upload(int x,int y,int width,int height) {
        if(width>0 && height>0 && texture!=null) {
            texture.uploadSubRect(x,y,width,height);
            lastUploadBytes+=(long)width*height*4;
        }
    }
    private void flushCleared() { flushRects(clearedPendingUpload); }
    private boolean uploadIfWithin(BitSet bits, int x0, int y0, int width, int height, int maxSpan) {
        int minX=x0+width, minY=y0+height, maxX=-1, maxY=-1;
        int yEnd=y0+height;
        for(int y=y0; y<yEnd; y++) {
            int rowStart=y*SIZE+x0, rowEnd=rowStart+width;
            int bit=bits.nextSetBit(rowStart);
            if(bit<0) break;
            int nextY=bit/SIZE;
            if(nextY>y) { y=nextY-1; continue; }
            if(bit>=rowEnd) continue;
            int rx0=bit-y*SIZE, rx1=rx0;
            while(bit>=0 && bit<rowEnd) {
                int runEnd=Math.min(rowEnd, bits.nextClearBit(bit));
                rx1=runEnd-1-y*SIZE;
                if(runEnd>=rowEnd) break;
                bit=bits.nextSetBit(runEnd);
            }
            if(rx0<minX) minX=rx0;
            if(rx1>maxX) maxX=rx1;
            if(y<minY) minY=y;
            if(y>maxY) maxY=y;
        }
        if(maxX<minX) return true;
        int bw=maxX-minX+1, bh=maxY-minY+1;
        if(bw>maxSpan || bh>maxSpan) return false;
        upload(minX, minY, bw, bh);
        return true;
    }
    private void flushRects(BitSet bits) {
        if(bits.isEmpty()) return;
        if(!uploadIfWithin(bits, 0, 0, SIZE, SIZE, SINGLE_UPLOAD_MAX)) {
            int half=SIZE/2;
            for(int qy=0; qy<SIZE; qy+=half)
                for(int qx=0; qx<SIZE; qx+=half)
                    uploadIfWithin(bits, qx, qy, half, half, half);
        }
        bits.clear();
    }
    // Clear newly exposed physical slots before publishing the new window. Clearing
    // consumes the same pixel budget as sampling; partially cleared windows stay hidden.
    private int clearExposed(NativeImage image,int remaining,long deadline) {
        int strips=0;
        while(remaining>0 && !clearPending.isEmpty() && (strips==0 || System.nanoTime()<deadline)) {
            int bit=clearPending.nextSetBit(0), y=bit/SIZE, x=bit%SIZE;
            int width=Math.min(remaining,Math.min(SIZE-x,clearPending.nextClearBit(bit)-bit));
            int height=1, maxHeight=Math.min(SIZE-y,remaining/width);
            while(height<maxHeight && clearPending.nextClearBit((y+height)*SIZE+x)>=(y+height)*SIZE+x+width) height++;
            for(int dy=0;dy<height;dy++) for(int dx=0;dx<width;dx++) image.setPixel(x+dx,y+dy,0);
            for(int dy=0;dy<height;dy++) {
                int from=(y+dy)*SIZE+x, to=from+width;
                clearPending.clear(from,to);
                clearedPendingUpload.set(from,to);
            }
            remaining-=width*height;
            strips++;
        }
        return remaining;
    }

    private record TileKey(Identifier texture,int x,int z,int size,int sourceX,int sourceZ,int sourceSize) { }
    private static TileKey key(MapTile tile) { return new TileKey(tile.texture(),tile.x(),tile.z(),tile.size(),tile.sourceX(),tile.sourceZ(),tile.sourceSize()); }
    private static boolean sameTileKey(MapTile a,MapTile b) {
        return a.x()==b.x() && a.z()==b.z() && a.size()==b.size() && a.sourceX()==b.sourceX() && a.sourceZ()==b.sourceZ() && a.sourceSize()==b.sourceSize() && Objects.equals(a.texture(),b.texture());
    }

    /** Plan against uploaded revisions only; missing intermediate diffs fall back to the whole tile. */
    void planTiles(List<MapTile> tiles) {
        int n=tiles.size();
        if(n==previousTiles.size()) {
            boolean identical=true;
            for(int i=0;i<n;i++) {
                MapTile a=previousTiles.get(i), b=tiles.get(i);
                if(a!=b && (a.revision()!=b.revision() || !sameTileKey(a,b))) { identical=false; break; }
            }
            if(identical) return;
        }
        var old=new java.util.HashMap<TileKey,MapTile>(Math.max(16,previousTiles.size()*2));
        var next=new java.util.HashMap<TileKey,MapTile>(Math.max(16,n*2));
        for(MapTile tile:previousTiles) old.put(key(tile),tile);
        for(MapTile tile:tiles) next.put(key(tile),tile);
        for(MapTile tile:previousTiles) if(!next.containsKey(key(tile))) markTile(tile);
        for(MapTile tile:tiles) {
            MapTile before=old.get(key(tile));
            if(before==null) markTile(tile);
            else if(before.revision()!=tile.revision()) markChange(before,tile);
        }
        // Changing source precedence can change any overlapping pixel.
        int oi=0, ni=0; boolean sameOrder=true;
        while(oi<previousTiles.size() && ni<n) {
            while(oi<previousTiles.size() && !next.containsKey(key(previousTiles.get(oi)))) oi++;
            while(ni<n && !old.containsKey(key(tiles.get(ni)))) ni++;
            if(oi<previousTiles.size() && ni<n) {
                if(!sameTileKey(previousTiles.get(oi),tiles.get(ni))) { sameOrder=false; break; }
                oi++; ni++;
            }
        }
        if(sameOrder) {
            while(oi<previousTiles.size() && !next.containsKey(key(previousTiles.get(oi)))) oi++;
            while(ni<n && !old.containsKey(key(tiles.get(ni)))) ni++;
            if(oi<previousTiles.size() || ni<n) sameOrder=false;
        }
        if(!sameOrder) for(MapTile tile:tiles) markTile(tile);
        previousTiles=List.copyOf(tiles);
    }

    private void markChange(MapTile before,MapTile tile) {
        MapTile.Change c=tile.change();
        if(c==null || c.baseRevision()!=before.revision() || c.pixelWidth()<=0 || c.pixelHeight()<=0
                || c.minX()<0 || c.minZ()<0 || c.maxX()>c.pixelWidth() || c.maxZ()>c.pixelHeight()
                || c.minX()>=c.maxX() || c.minZ()>=c.maxZ()) { markTile(tile); return; }
        long x0=Math.max(tile.x(),(long)tile.sourceX()+ceilDiv((long)c.minX()*tile.sourceSize(),c.pixelWidth()));
        long z0=Math.max(tile.z(),(long)tile.sourceZ()+ceilDiv((long)c.minZ()*tile.sourceSize(),c.pixelHeight()));
        long x1=Math.min((long)tile.x()+tile.size(),(long)tile.sourceX()+ceilDiv((long)c.maxX()*tile.sourceSize(),c.pixelWidth()));
        long z1=Math.min((long)tile.z()+tile.size(),(long)tile.sourceZ()+ceilDiv((long)c.maxZ()*tile.sourceSize(),c.pixelHeight()));
        markWorldRect(x0,z0,x1,z1);
    }
    private static long ceilDiv(long value,long divisor) { return -Math.floorDiv(-value,divisor); }

    private static int paddedSpan(int requiredSpan) {
        int pad=Math.min(32,Math.min((SIZE-requiredSpan)/2,(PIXEL_BUDGET/3)/requiredSpan));
        return requiredSpan+pad*2;
    }
    private static boolean windowCovers(int firstX,int firstZ,int span,int centerX,int centerZ,int requiredSpan,int paddedSpan) {
        int reqLeft=centerX-requiredSpan/2, reqTop=centerZ-requiredSpan/2;
        return span>=requiredSpan && span<=Math.min(SIZE,paddedSpan+32)
                && reqLeft>=firstX && reqLeft+requiredSpan<=firstX+span
                && reqTop>=firstZ && reqTop+requiredSpan<=firstZ+span;
    }
    /** Computes a padded ring window that stays stationary until the visible footprint approaches its edge. */
    static Window targetWindow(boolean hasWindow,int firstX,int firstZ,int span,int centerX,int centerZ,int requiredSpan) {
        int padded=paddedSpan(requiredSpan);
        if(hasWindow && windowCovers(firstX,firstZ,span,centerX,centerZ,requiredSpan,padded)) {
            return new Window(firstX,firstZ,span);
        }
        return new Window(centerX-padded/2,centerZ-padded/2,padded);
    }

    /** Pure world-coordinate planning, shared by the renderer and headless regression checks. */
    void planWindow(int nx,int nz,int nextSpan) {
        if(nextSpan<1||nextSpan>SIZE)throw new IllegalArgumentException("ring window span");
        if(!window || span!=nextSpan || Math.abs((long)nx-firstX)>=span || Math.abs((long)nz-firstZ)>=span) {
            boolean wasWindow=window;
            dirty.clear();clearPending.clear();clearedPendingUpload.clear();sampledPendingUpload.clear();firstX=nx;firstZ=nz;span=nextSpan;window=true;
            markRect(nx,nz,(long)nx+span,(long)nz+span,true);
            if(wasWindow) markBits(clearPending,nx,nz,(long)nx+span,(long)nz+span,true);
        } else if(nx!=firstX || nz!=firstZ) {
            long oldRight=(long)firstX+span,oldBottom=(long)firstZ+span,newRight=(long)nx+span,newBottom=(long)nz+span;
            long left=Math.max((long)firstX,nx),right=Math.min(oldRight,newRight),top=Math.max((long)firstZ,nz),bottom=Math.min(oldBottom,newBottom);
            markRect(firstX,firstZ,oldRight,top,false);markRect(firstX,bottom,oldRight,oldBottom,false);
            markRect(firstX,top,left,bottom,false);markRect(right,top,oldRight,bottom,false);
            markRect(nx,nz,newRight,top,true);markRect(nx,bottom,newRight,newBottom,true);
            markRect(nx,top,left,bottom,true);markRect(right,top,newRight,bottom,true);
            markBits(clearPending,firstX,firstZ,oldRight,top,false);markBits(clearPending,firstX,bottom,oldRight,oldBottom,false);
            markBits(clearPending,firstX,top,left,bottom,false);markBits(clearPending,right,top,oldRight,bottom,false);
            markBits(clearPending,nx,nz,newRight,top,true);markBits(clearPending,nx,bottom,newRight,newBottom,true);
            markBits(clearPending,nx,top,left,bottom,true);markBits(clearPending,right,top,newRight,bottom,true);
            markBits(clearedPendingUpload,firstX,firstZ,oldRight,top,false);markBits(clearedPendingUpload,firstX,bottom,oldRight,oldBottom,false);
            markBits(clearedPendingUpload,firstX,top,left,bottom,false);markBits(clearedPendingUpload,right,top,oldRight,bottom,false);
            firstX=nx;firstZ=nz;
        }
    }

    // Rectangle endpoints are world sample coordinates, exclusive at the far edge.
    private void markRect(long x0,long z0,long x1,long z1,boolean value) {
        markBits(dirty,x0,z0,x1,z1,value);
    }
    private void markBits(BitSet bits,long x0,long z0,long x1,long z1,boolean value) {
        if(x0>=x1 || z0>=z1) return;
        int width=(int)(x1-x0), ringX=(int)Math.floorMod(x0,(long)SIZE);
        int first=Math.min(width,SIZE-ringX);
        for(long z=z0;z<z1;z++) {
            int base=(int)Math.floorMod(z,(long)SIZE)*SIZE;
            bits.set(base+ringX,base+ringX+first,value);
            if(first<width) bits.set(base,base+width-first,value);
        }
    }
    private void markTile(MapTile tile) {
        markWorldRect(tile.x(),tile.z(),(long)tile.x()+tile.size(),(long)tile.z()+tile.size());
    }
    private void markWorldRect(long x0,long z0,long x1,long z1) {
        if(x0>=x1 || z0>=z1) return;
        long left=Math.max((long)firstX,-Math.floorDiv(-x0,step));
        long top=Math.max((long)firstZ,-Math.floorDiv(-z0,step));
        long right=Math.min((long)firstX+span,-Math.floorDiv(-x1,step));
        long bottom=Math.min((long)firstZ+span,-Math.floorDiv(-z1,step));
        markRect(left,top,right,bottom,true);
    }
    public void close() {
        if(leaseTerrain!=null) { leaseTerrain.releaseRenderRegions(this); leaseTerrain=null; }
        DynamicMapTexture.release(id);
        texture=null;id=null;window=false;pinned=false;dirty.clear();clearPending.clear();clearedPendingUpload.clear();sampledPendingUpload.clear();hasTerrainSync=false;lastTerrainSyncNanos=0;hadMissingTiles=false;previousTiles=List.of();GpuBudget.release(this);
    }
}
