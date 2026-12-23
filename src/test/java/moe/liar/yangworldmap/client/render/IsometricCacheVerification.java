package moe.liar.yangworldmap.client.render;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import moe.liar.yangworldmap.cache.CpuBudget;
import moe.liar.yangworldmap.client.platform.DynamicMapTexture;
import moe.liar.yangworldmap.terrain.BlockColors;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import net.minecraft.resources.Identifier;

/** Standalone, headless checks for cache selection, transitions and built pixels. */
public final class IsometricCacheVerification {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static IsometricCache.View view(TerrainEngine terrain,int lod,int lighting) {
        return new IsometricCache.View(terrain,"instance","minecraft:overworld",0,1.0,lod,
                new TerrainEngine.ViewRequest("texture","color",true,false,false,true,lighting),-64,319);
    }
    private static IsometricCache.Tile tile(String name,boolean partial) {
        return new IsometricCache.Tile(Identifier.fromNamespaceAndPath("test",name),new Object(),0L,false,partial);
    }
    private static int firstPreparedPixel(DynamicMapTexture.PreparedTile prepared) throws Exception {
        // PreparedTile deliberately does not expose its upload buffer to clients.
        Field level0=DynamicMapTexture.PreparedTile.class.getDeclaredField("level0");
        level0.setAccessible(true);
        return ((ByteBuffer)level0.get(prepared)).duplicate().order(ByteOrder.LITTLE_ENDIAN).getInt(0);
    }
    private static int abgr(int argb) {
        return (argb & 0xff00ff00) | (argb & 0xff0000) >>> 16 | (argb & 0xff) << 16;
    }
    private static void verifyBuiltLighting() throws Exception {
        Path root=Files.createTempDirectory("ywm-iso-verification-");
        try (TerrainEngine terrain=new TerrainEngine(root); IsometricCache cache=new IsometricCache()) {
            var day=view(terrain,0,15);
            var night=view(terrain,0,4);
            var source=cache.levelSource(day,0,0,0);
            long revision=terrain.renderTileRevision(source);
            var dayBase=IsometricCache.levelCacheKey(day,0,0,0,revision);
            var nightBase=IsometricCache.levelCacheKey(night,0,0,0,revision);
            check(dayBase.equals(nightBase),"day and night must share the unlit cache key");
            int[] pixels=new int[IsometricCache.SIZE*IsometricCache.SIZE];
            byte[] lights=new byte[pixels.length];
            Arrays.fill(pixels,0xffb08060);
            Arrays.fill(lights,(byte)0xf0); // sky 15, block 0
            long before=CpuBudget.usedBytes();
            cache.cacheLevelRam(dayBase,pixels,lights,false);
            check(CpuBudget.usedBytes()-before==(long)pixels.length*5+128,"pixels and lights must both be budgeted");
            int[] original=pixels.clone();
            int[] output=new int[2];
            int i=0;
            for(var v:List.of(day,night)) {
                cache.build(new IsometricCache.Key(v,0,0,revision),cache.levelSource(v,0,0,0),0,false);
                var done=cache.completed.poll();
                check(done!=null && done.prepared()!=null && !done.empty() && !done.partial(),"cached build must produce a complete texture");
                try {
                    output[i++]=firstPreparedPixel(done.prepared());
                } finally {
                    CpuBudget.release(done.account());
                }
            }
            check(output[0]==abgr(BlockColors.relightPixels(original,lights,true,15)[0]),"day build uses requested light");
            check(output[1]==abgr(BlockColors.relightPixels(original,lights,true,4)[0]),"night build uses requested light");
            check(output[0]!=output[1],"night output must differ from day for open sky");
            check(Arrays.equals(original,pixels),"relighting must preserve the shared base pixels");
            for(int x=1;x<=2100;x++) {
                cache.cacheLevelRam(IsometricCache.levelCacheKey(day,0,x,0,revision),new int[0],null,true);
            }
            check(cache.levels.size()<=2048,"empty tiles must have a bounded count");
        } finally {
            try (var paths=Files.walk(root)) {
                for(Path path:paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
    public static void main(String[] args) throws Exception {
        var fine=view(null,0,15);
        var coarse=view(null,1,15);
        var coarser=view(null,2,15);
        try (var cache=new IsometricCache()) {
            var parent=new IsometricCache.Key(coarse,-1,-1,1L);
            var preview=new IsometricCache.Key(fine,-1,-1,1L);
            var grandparent=new IsometricCache.Key(coarser,-1,-1,1L);
            cache.replaceTile(grandparent,tile("grandparent",false));
            cache.replaceTile(parent,tile("parent",true));
            cache.replaceTile(preview,tile("preview",true));
            var plan=cache.select(fine,List.of(preview));
            check(plan.size()==3 && plan.get(0).source().equals(grandparent)
                    && plan.get(1).source().equals(parent) && plan.get(2).source().equals(preview),
                    "partial previews must overlay all available coarser coverage, including negative coordinates");
            cache.replaceTile(preview,tile("complete",false));
            plan=cache.select(fine,List.of(preview));
            check(plan.size()==1 && plan.getFirst().source().equals(preview),"complete exact tile replaces fallback");
            var pos=IsometricCache.position(fine,0,-1,-1);
            cache.rememberDiskCheck(pos);
            cache.replaceTile(preview,tile("partial",true));
            check(cache.diskChecked.contains(pos),"partial upload must retain the disk miss");
            cache.replaceTile(preview,tile("complete2",false));
            check(!cache.diskChecked.contains(pos),"complete upload clears the disk miss");
            cache.active=fine; cache.old=coarse;
            cache.suspend();
            check(cache.old==coarse,"suspend must preserve the displayed transition for reentry");
        }
        check(IsometricCache.countsAsReadyCoverage(true,true,false,10L,false),"existing texture remains valid coverage");
        check(!IsometricCache.countsAsReadyCoverage(true,true,false,-1L,false),"noncanonical placeholder is not ready");
        check(!IsometricCache.shouldReadDisk(false,true,true,false),"known disk miss must not be read again");
        verifyBuiltLighting();
        System.out.println("Isometric cache regression checks passed.");
    }
}
