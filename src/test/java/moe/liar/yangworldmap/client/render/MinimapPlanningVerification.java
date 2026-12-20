package moe.liar.yangworldmap.client.render;

import java.util.BitSet;
import java.util.Random;
import java.util.List;
import moe.liar.yangworldmap.terrain.MapTile;
import net.minecraft.resources.Identifier;

public final class MinimapPlanningVerification {
    public static void run() throws Exception {
        MinimapCache cache=new MinimapCache();var field=MinimapCache.class.getDeclaredField("dirty");field.setAccessible(true);
        BitSet dirty=(BitSet)field.get(cache);int span=200,x=-1100,z=1020;
        cache.planWindow(x,z,span);if(dirty.cardinality()!=span*span)throw new AssertionError("Initial ring window must be filled");
        dirty.clear();cache.planWindow(++x,z,span);
        if(dirty.cardinality()!=span)throw new AssertionError("One-pixel pan must dirty one column, not the full texture");
        if((long)dirty.cardinality()*4>=4L*1024*1024)throw new AssertionError("One-pixel pan cannot require a full 4 MiB upload");
        Random random=new Random(42);
        for(int i=0;i<300;i++) {
            dirty.clear();int dx=random.nextInt(21)-10,dz=random.nextInt(21)-10;x+=dx;z+=dz;cache.planWindow(x,z,span);
            int expected=span*span-(span-Math.abs(dx))*(span-Math.abs(dz));
            if(dirty.cardinality()!=expected)throw new AssertionError("Incorrect exposed strip size at "+x+","+z);
        }
        dirty.clear();cache.planWindow(20000,-20000,span);
        if(dirty.cardinality()!=span*span)throw new AssertionError("Teleport invalidates exactly the visible ring window");
        var clearsField=MinimapCache.class.getDeclaredField("clearPending"); clearsField.setAccessible(true);
        BitSet clears=(BitSet)clearsField.get(cache);
        if(clears.cardinality()!=span*span)throw new AssertionError("Teleport must clear all reused slots before display");
        var idField=MinimapCache.class.getDeclaredField("id"); idField.setAccessible(true);
        Identifier id=Identifier.fromNamespaceAndPath("yangworldmap","test"); idField.set(cache,id);
        if(cache.texture()!=null)throw new AssertionError("Uncleared slots must not be published");
        clears.clear();
        if(cache.texture()!=id)throw new AssertionError("Pending sampling must keep the texture visible");
        dirty.clear(); cache.planWindow(20001,-20000,span);
        if(clears.cardinality()!=span || cache.texture()!=null)throw new AssertionError("Pan must clear only the newly exposed strip");
        for(int row=0;row<span;row++) {
            int bit=Math.floorMod(-20000+row,1024)*1024+Math.floorMod(20001+span-1,1024);
            if(!clears.get(bit))throw new AssertionError("Clear must target the actual exposed ring slots");
        }
        clears.clear();

        MinimapCache clearCleanup = new MinimapCache();
        var clearCleanupDirty = (BitSet) field.get(clearCleanup);
        var uploadBitsField = MinimapCache.class.getDeclaredField("clearedPendingUpload");
        uploadBitsField.setAccessible(true);
        BitSet pendingUploadBits = (BitSet) uploadBitsField.get(clearCleanup);
        clearCleanup.planWindow(0, 0, 100);
        clearCleanupDirty.clear();
        pendingUploadBits.set(0); // physical ring slot (0, 0) corresponds to world (0, 0)
        clearCleanup.planWindow(1, 0, 100); // pans right so (0, 0) leaves window
        if (pendingUploadBits.get(0)) throw new AssertionError("Incremental pan must clear out-of-window pending clear uploads");

        MinimapCache revisions=new MinimapCache();
        var stepField=MinimapCache.class.getDeclaredField("step");stepField.setAccessible(true);stepField.setInt(revisions,1);
        BitSet changes=(BitSet)field.get(revisions);
        revisions.planWindow(0,0,256); changes.clear();
        MapTile first=new MapTile(id,0,0,256,10);
        revisions.planTiles(List.of(first)); changes.clear();
        MapTile second=new MapTile(id,0,0,256,11,new MapTile.Change(10,32,48,48,64,256,256));
        revisions.planTiles(List.of(second));
        if(changes.cardinality()!=256)throw new AssertionError("16x16 tile diff must dirty exactly 256 samples");
        for(int row=48;row<64;row++) for(int col=32;col<48;col++)
            if(!changes.get(row*1024+col))throw new AssertionError("Tile diff must dirty the changed positions");
        changes.clear(); revisions.planTiles(List.of(new MapTile(id,0,0,256,11)));
        if(!changes.isEmpty())throw new AssertionError("Unchanged uploaded revision must not resample");
        MapTile orderA=new MapTile(id,0,0,128,1);
        MapTile orderB=new MapTile(id,64,0,128,2);
        revisions.planTiles(List.of(orderA,orderB)); changes.clear();
        revisions.planTiles(List.of(orderB,orderA));
        if(changes.cardinality()!=192*128)throw new AssertionError("Reordering overlapping tiles must invalidate their union");
        MapTile skipped=new MapTile(id,0,0,256,13,new MapTile.Change(12,0,0,1,1,256,256));
        revisions.planTiles(List.of(skipped));
        if(changes.cardinality()!=256*256)throw new AssertionError("Skipped revision must fall back to the full tile");
        changes.clear(); revisions.planTiles(List.of());
        if(changes.cardinality()!=256*256)throw new AssertionError("Removed tiles must be resampled to transparent or fallback");

        MinimapCache scaled=new MinimapCache();stepField.setInt(scaled,2);
        BitSet scaledDirty=(BitSet)field.get(scaled);scaled.planWindow(-128,-128,256);scaledDirty.clear();
        MapTile coarse=new MapTile(id,-256,-256,512,20);scaled.planTiles(List.of(coarse));scaledDirty.clear();
        scaled.planTiles(List.of(new MapTile(id,-256,-256,512,21,new MapTile.Change(20,5,7,21,23,256,256))));
        if(scaledDirty.cardinality()!=256)throw new AssertionError("LOD pixel scale must map the changed rectangle to samples");

        MinimapCache.Window init=MinimapCache.targetWindow(false,0,0,0,0,0,200);
        if(init.span()!=264 || init.firstX()!=-132 || init.firstZ()!=-132)
            throw new AssertionError("Initial window must pad requiredSpan=200 by 32px per side: "+init);
        for(int d=-31;d<=31;d+=15) {
            MinimapCache.Window stay=MinimapCache.targetWindow(true,init.firstX(),init.firstZ(),init.span(),d,-d,200);
            if(!stay.equals(init))
                throw new AssertionError("Movement within hysteresis margin must keep window stationary at "+d);
        }
        MinimapCache.Window shifted=MinimapCache.targetWindow(true,init.firstX(),init.firstZ(),init.span(),33,0,200);
        if(shifted.firstX()==init.firstX() || shifted.span()!=264)
            throw new AssertionError("Moving past margin must shift window: "+shifted);
        if(33-100<shifted.firstX() || 33+100>shifted.firstX()+shifted.span())
            throw new AssertionError("Shifted window must cover required visible footprint");
        MinimapCache.Window tp=MinimapCache.targetWindow(true,shifted.firstX(),shifted.firstZ(),shifted.span(),20000,-20000,200);
        if(tp.firstX()!=20000-132 || tp.firstZ()!=-20000-132 || tp.span()!=264)
            throw new AssertionError("Teleport must recenter padded window: "+tp);
        MinimapCache.Window large=MinimapCache.targetWindow(false,0,0,0,0,0,776);
        int largePad=(large.span()-776)/2;
        if(largePad<=0 || largePad>=32 || (long)(largePad+1)*large.span()>32768)
            throw new AssertionError("Large coverage must shrink pad to fit pixel budget: "+large);

        verifyDirtyCellMask();
        verifyGuiQuadBatch();
        System.out.println("YangWorldMap: minimap ring safety, revision diffs and scaled sampling passed.");
    }

    private static void verifyDirtyCellMask() {
        BitSet bits = new BitSet(1024 * 1024);
        long[] empty = MinimapCache.dirtyCellMask(bits);
        if (empty.length != 16) throw new AssertionError("dirtyCellMask must have 16 longs for 32x32 cells");
        for (long w : empty) if (w != 0) throw new AssertionError("Empty BitSet must produce empty cell mask");

        bits.set(0); // cell (0, 0) -> idx 0
        bits.set(31); // same cell (0, 0) -> idx 0
        bits.set(32); // cell (1, 0) -> idx 1
        bits.set(1023 * 1024 + 1023); // cell (31, 31) -> idx 1023
        long[] mask = MinimapCache.dirtyCellMask(bits);
        if (countMaskBits(mask) != 3) throw new AssertionError("Expected 3 dirty cells, got " + countMaskBits(mask));
        if ((mask[0] & 0b11L) != 0b11L) throw new AssertionError("Expected cells (0,0) and (1,0) set");
        if ((mask[15] & (1L << 63)) == 0) throw new AssertionError("Expected cell (31,31) set");

        bits.clear();
        bits.set(64 * 1024 + 96); // cell (3, 2) -> idx 67 -> word 1 bit 3
        long[] single = MinimapCache.dirtyCellMask(bits);
        if (countMaskBits(single) != 1 || single[1] != (1L << 3))
            throw new AssertionError("Single cell mask mismatch: " + java.util.Arrays.toString(single));
    }

    private static int countMaskBits(long[] mask) {
        int total = 0;
        for (long w : mask) total += Long.bitCount(w);
        return total;
    }

    private static void verifyGuiQuadBatch() {
        var clip = new dev.fallacy.lib.ui.layout.PixelRect(10, 20, 100, 50);
        GuiQuadBatch batch = new GuiQuadBatch();
        batch.rect(0, 0, 10, 10, 0x00ff0000); // transparent skipped
        if (!batch.isEmpty()) throw new AssertionError("Transparent quad must be skipped");

        batch.line(clip, 0, 0, 5, 5, 0xffff0000); // completely outside clip
        if (!batch.isEmpty()) throw new AssertionError("Out-of-clip line must be skipped");

        batch.line(clip, 0, 30, 50, 30, 0xffffffff); // partially clipped horizontally
        if (batch.quadCount() != 1) throw new AssertionError("Clipped line must emit exactly 1 quad");
        if (batch.minX() < 9.9f || batch.maxX() > 50.1f || batch.minY() < 29.4f || batch.maxY() > 30.6f)
            throw new AssertionError("Clipped line bounds mismatch: " + batch.minX() + "," + batch.minY() + ".." + batch.maxX() + "," + batch.maxY());

        batch.line(clip, 20, 35, 20, 35, 0xffffffff); // degenerate point line
        if (batch.quadCount() != 2) throw new AssertionError("Degenerate line must emit 1 quad");

        batch.rectOutline(20, 30, 40, 20, 1, 0xff00ff00); // 4 border quads
        if (batch.quadCount() != 6) throw new AssertionError("rectOutline must emit 4 quads");

        batch.dot(25, 35, 4, 0xff0000ff); // 1 quad
        if (batch.quadCount() != 7) throw new AssertionError("dot must emit 1 quad");

        batch.line(clip, 0, 40, 200, 40, 0xffffffff); // crosses full clip width
        if (batch.quadCount() != 8) throw new AssertionError("Full-span clipped line must emit 1 quad");
        if (batch.maxX() > clip.right()) throw new AssertionError("Clipped line must not exceed clip right");

        batch.line(clip, Double.NaN, 30, 50, 30, 0xffffffff);
        batch.line(20, Double.POSITIVE_INFINITY, 50, 30, 0xffffffff);
        if (batch.quadCount() != 8 || !Float.isFinite(batch.minX()) || !Float.isFinite(batch.maxX())
                || !Float.isFinite(batch.minY()) || !Float.isFinite(batch.maxY()))
            throw new AssertionError("Non-finite line must be ignored without poisoning bounds");

        // Triangle: transparent and non-finite skipped; CCW and CW both emit 1 quad with exact bounds.
        batch.triangle(0, 0, 4, 8, -4, 8, 0x00ff0000);
        batch.triangle(Float.NaN, 0, 4, 8, -4, 8, 0xffffffff);
        batch.triangle(0, 0, 4, Float.POSITIVE_INFINITY, -4, 8, 0xffffffff);
        if (batch.quadCount() != 8)
            throw new AssertionError("Transparent or non-finite triangle must be skipped");

        GuiQuadBatch triBatch = new GuiQuadBatch();
        triBatch.triangle(10, 10, 6, 17, 14, 17, 0xffff5555);
        triBatch.triangle(30, 10, 34, 17, 26, 17, 0xff55ff55); // opposite winding
        if (triBatch.quadCount() != 2)
            throw new AssertionError("Triangles must emit 1 quad each regardless of winding");
        if (triBatch.minX() != 6f || triBatch.maxX() != 34f || triBatch.minY() != 10f || triBatch.maxY() != 17f)
            throw new AssertionError("Triangle bounds mismatch: " + triBatch.minX() + "," + triBatch.minY() + ".." + triBatch.maxX() + "," + triBatch.maxY());

        if (MapWidgets.snapPixel(10.4, 1) != 10.0 || MapWidgets.snapPixel(10.6, 1) != 11.0)
            throw new AssertionError("snapPixel(guiScale=1) must round to integer GUI pixels");
        double snapped3 = MapWidgets.snapPixel(10.35, 3);
        if (Math.abs(snapped3 - (31.0 / 3.0)) > 1e-9)
            throw new AssertionError("snapPixel(guiScale=3) must snap to 1/3 GUI-pixel grid: " + snapped3);
        double oddTopLeft3 = MapWidgets.snapPixel(10.35 - 2.5, 3);
        double oddScaled3 = oddTopLeft3 * 3.0;
        if (Math.abs(oddScaled3 - Math.rint(oddScaled3)) > 1e-9)
            throw new AssertionError("Odd-size top-left must land on exact physical pixel boundary: " + oddTopLeft3);
        if (MapWidgets.snapPixel(10.35, 0) != 10.35 || !Double.isNaN(MapWidgets.snapPixel(Double.NaN, 3)))
            throw new AssertionError("snapPixel must preserve input for invalid scale or non-finite values");
    }
}
