package moe.liar.yangworldmap.terrain;

import moe.liar.yangworldmap.terrain.FlatRegionReader.ChunkBatchSnapshot;
import moe.liar.yangworldmap.terrain.TerrainEngine.Key;
import moe.liar.yangworldmap.terrain.TerrainEngine.ViewRequest;
import static moe.liar.yangworldmap.terrain.FlatTilePipeline.TILE;

/** Worker-local shading destination for full tiles and incremental 64-block patches. */
record FlatTileRasterizer(BlockColors colors, Key k, ViewRequest renderRequest, boolean openSky,
                          int[] range, int[] pixels, byte[] lightMap) {
    /** Common color view. A material and water depth determine the base color within a chunk.
     * Read slopes and light from the same immutable snapshot as the general column renderer. */
    private boolean colorSurface(ChunkBatchSnapshot batch, int startX, int startZ, ViewRequest view,
                                 boolean openSky, int[] pixels, byte[] lightMap) {
        boolean any = false;
        for (int i = 0; i < batch.body.length; i++) {
            var chunk = batch.body[i];
            if (chunk == null) continue;
            int cx = i % batch.width, cz = i / batch.width;
            int origin = (batch.baseZ - startZ + 16 * cz) * TILE + batch.baseX - startX + 16 * cx;
            int lastMaterial = -1, lastDepth = 0, rgb = 0;
            for (int word = 0; word < 4; word++) {
                for (long bits = chunk.presentWord(word); bits != 0; bits &= bits - 1) {
                    int slot = word * 64 + Long.numberOfTrailingZeros(bits);
                    int material = chunk.material(slot), depth = chunk.depth(slot);
                    if (material != lastMaterial || depth != lastDepth) {
                        rgb = colors.surfaceRgb(chunk.columnAt(slot), view);
                        lastMaterial = material;
                        lastDepth = depth;
                    }
                    int x = slot & 15, z = slot >>> 4;
                    int color = rgb;
                    if (view.shading()) {
                        boolean bed = depth > 0;
                        int h = chunk.height(slot) - Math.max(0, depth);
                        var north = z > 0 ? chunk : cz > 0 ? batch.body[i - batch.width] : batch.northStrip[cx];
                        var west = x > 0 ? chunk : cx > 0 ? batch.body[i - 1] : batch.westStrip[cz];
                        int n = north == null ? h : north.slopeHeight((slot - 16) & 255, bed, h);
                        int w = west == null ? h : west.slopeHeight(x == 0 ? slot + 15 : slot - 1, bed, h);
                        color = BlockColors.shade(rgb, (h - n) + (h - w), bed);
                    }
                    int offset = origin + z * TILE + x;
                    pixels[offset] = 0xff000000 | color;
                    if (lightMap != null) {
                        int light = TerrainEngine.effectiveSurfaceLight(chunk.light(slot), -1, openSky);
                        lightMap[offset] = MapColumn.packLightByte(light, true);
                    }
                    any = true;
                }
            }
        }
        return any;
    }

    boolean draw(ChunkBatchSnapshot batch) {
        if (batch == null) return false;
        int startX = k.rx() * TILE, startZ = k.rz() * TILE;
        boolean surface = k.layer() < 0;
        if (surface && "color".equals(renderRequest.mode()) && !renderRequest.contours()) {
            return colorSurface(batch, startX, startZ, renderRequest, openSky, pixels, lightMap);
        }
        int minY = range[0], maxY = range[1];
        boolean[] any = new boolean[1];
        for (RegionColumns.ChunkSnapshot chunk : batch.body) {
            if (chunk == null) continue;
            chunk.forEach(c -> {
                int px = c.x() - startX, pz = c.z() - startZ;
                if (px < 0 || pz < 0 || px >= TILE || pz >= TILE) return;
                int off = pz * TILE + px;
                if (lightMap != null) {
                    pixels[off] = colors.colorUnlit(c, k.layer(), k.height(), renderRequest, batch.neighbors, minY, maxY);
                    lightMap[off] = MapColumn.packLightByte(TerrainEngine.effectiveSurfaceLight(c.light(), k.layer(), openSky), surface);
                } else {
                    MapColumn litCol = TerrainEngine.withEffectiveLight(c, k.layer(), openSky);
                    pixels[off] = colors.color(litCol, k.layer(), k.height(), renderRequest, batch.neighbors, minY, maxY);
                }
                any[0] = true;
            });
        }
        return any[0];
    }
}
