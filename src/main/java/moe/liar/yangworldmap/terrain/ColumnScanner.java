package moe.liar.yangworldmap.terrain;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.TintedGlassBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.Fluids;

import java.util.IdentityHashMap;

/** Turns a copied chunk snapshot into map columns. Pure: safe to call off the client thread. */
final class ColumnScanner {
    private ColumnScanner() { }

    /** Immutable copy of the chunk sections and light needed to scan one chunk. */
    record Snapshot(int cx,int cz,int minY,LevelChunkSection[] sections,DataLayer[] lights,int layer,int browseLayer,int layerHeight,int reference,long time,boolean hasCeiling,int logicalHeight) { }

    static int ceilingTopBound(int minY, int high, boolean hasCeiling, int logicalHeight) {
        return hasCeiling && logicalHeight > 0 ? Math.min(high, minY + logicalHeight - 1) : high;
    }

    static boolean isCeilingBedrockY(int minY, int high, boolean hasCeiling, int logicalHeight, int y) {
        if (!hasCeiling) return false;
        int bound = ceilingTopBound(minY, high, true, logicalHeight);
        return y >= bound - 4 && y <= bound;
    }

    private static BlockState state(Snapshot s, int x, int y, int z) {
        int i = Math.floorDiv(y - s.minY, 16);
        return i < 0 || i >= s.sections.length || s.sections[i] == null ? null : s.sections[i].getBlockState(x, Math.floorMod(y - s.minY, 16), z);
    }
    private static boolean blocksMotion(BlockState state) {
        return state != null && !state.is(Blocks.COBWEB)
                && !state.is(Blocks.BAMBOO_SAPLING)
                && !state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
    }
    private static boolean passable(BlockState state) { return !blocksMotion(state); }
    private static boolean isGlassLike(BlockState state) {
        var block = state.getBlock();
        return block instanceof StainedGlassBlock || block instanceof StainedGlassPaneBlock
                || block instanceof TintedGlassBlock || block instanceof TransparentBlock || state.is(Blocks.GLASS_PANE);
    }
    private static double[] translucentOverlay(BlockState state) {
        var block = state.getBlock();
        if (block instanceof StainedGlassBlock || block instanceof StainedGlassPaneBlock) {
            return new double[]{state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col & 0xffffff, 0.48};
        }
        if (state.is(Blocks.ICE) || state.is(Blocks.FROSTED_ICE)) {
            return new double[]{0x9ad0ff, 0.52};
        }
        if (block instanceof TintedGlassBlock || block instanceof TransparentBlock || state.is(Blocks.GLASS_PANE)) {
            return new double[]{0xd8e8f4, 0.24};
        }
        if (state.is(Blocks.SNOW) && state.hasProperty(SnowLayerBlock.LAYERS)) {
            int layers = state.getValue(SnowLayerBlock.LAYERS);
            if (layers < 8) return new double[]{0xf2f8ff, Math.min(0.85, 0.25 + 0.08 * layers)};
        }
        if (block instanceof CarpetBlock || block instanceof CropBlock || state.is(Blocks.LILY_PAD)) {
            return new double[]{state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col & 0xffffff, 0.36};
        }
        return null;
    }
    static int blendRgb(int a, int b, double f) {
        int ar = a >> 16 & 255, ag = a >> 8 & 255, ab = a & 255;
        int br = b >> 16 & 255, bg = b >> 8 & 255, bb = b & 255;
        return ((int) Math.round(ar * (1 - f) + br * f) << 16)
                | ((int) Math.round(ag * (1 - f) + bg * f) << 8)
                | (int) Math.round(ab * (1 - f) + bb * f);
    }
    static int compositeOverlay(int dstRgb, double dstA, int srcRgb, double srcA, double totalA) {
        if (totalA <= 0) return 0;
        double r = ((dstRgb >> 16 & 255) * dstA + (srcRgb >> 16 & 255) * srcA) / totalA;
        double g = ((dstRgb >> 8 & 255) * dstA + (srcRgb >> 8 & 255) * srcA) / totalA;
        double b = ((dstRgb & 255) * dstA + (srcRgb & 255) * srcA) / totalA;
        return ((int) Math.min(255, Math.round(r)) << 16)
                | ((int) Math.min(255, Math.round(g)) << 8)
                | (int) Math.min(255, Math.round(b));
    }
    static MapColumn scan(Snapshot s, int layer, int x, int z, IdentityHashMap<BlockState, String[]> states, IdentityHashMap<Holder<Biome>, String> biomes) {
        int wx = s.cx * 16 + x, wz = s.cz * 16 + z;
        int low = layer < 0 ? s.minY : s.minY + layer * s.layerHeight;
        int high = layer < 0 ? s.minY + s.sections.length * 16 - 1 : Math.min(low + s.layerHeight - 1, s.minY + s.sections.length * 16 - 1);
        int best = Integer.MIN_VALUE, distance = Integer.MAX_VALUE;
        BlockState top = null;
        boolean sawFirstNonAir = false, skippingCeiling = false;
        int ceilingTopY = Integer.MIN_VALUE; BlockState ceilingTopBlock = null;
        int firstOverlayY = Integer.MIN_VALUE; BlockState firstOverlayBlock = null;
        int overlayCount = 0, overlayRgb = 0; double overlayAlpha = 0.0;
        for (int y = high; y >= low; y--) {
            BlockState b = state(s, x, y, z);
            if (b == null || b.isAir()) {
                if (skippingCeiling) skippingCeiling = false;
                continue;
            }
            boolean water = b.getFluidState().is(Fluids.WATER) || b.getFluidState().is(Fluids.FLOWING_WATER);
            if (layer < 0) {
                if (!sawFirstNonAir) {
                    sawFirstNonAir = true;
                    if (b.is(Blocks.BEDROCK) && isCeilingBedrockY(s.minY, high, s.hasCeiling, s.logicalHeight, y)) {
                        skippingCeiling = true;
                        ceilingTopY = y;
                        ceilingTopBlock = b;
                        continue;
                    }
                }
                if (skippingCeiling) {
                    if (passable(b)) skippingCeiling = false;
                    continue;
                }
                double[] overlay = translucentOverlay(b);
                if (overlay != null) {
                    if (firstOverlayBlock == null) { firstOverlayY = y; firstOverlayBlock = b; }
                    if (overlayCount < 2) {
                        double srcA = overlay[1] * (1.0 - overlayAlpha);
                        double nextA = Math.min(0.85, overlayAlpha + srcA);
                        overlayRgb = compositeOverlay(overlayRgb, overlayAlpha, (int) overlay[0], srcA, nextA);
                        overlayAlpha = nextA;
                        overlayCount++;
                        continue;
                    }
                    if (isGlassLike(b) || (b.getFluidState().isEmpty() && !b.canOcclude() && !blocksMotion(b))) continue;
                }
                if (b.getFluidState().isEmpty() && !b.canOcclude() && !blocksMotion(b)) continue;
                best = y; top = b; break;
            }
            if ((blocksMotion(b) || water || !b.getFluidState().isEmpty()) && passable(state(s, x, y + 1, z)) && passable(state(s, x, y + 2, z))) {
                int d = Math.abs(y - Math.max(low, Math.min(high, s.reference)));
                if (d < distance) { distance = d; best = y; top = b; }
            }
        }
        if (top == null && layer < 0 && firstOverlayBlock != null) {
            best = firstOverlayY; top = firstOverlayBlock;
            overlayAlpha = 0.0;
        }
        if (top == null && layer < 0 && ceilingTopBlock != null) {
            best = ceilingTopY; top = ceilingTopBlock;
        }
        if (top == null) {
            if (layer < 0) return null;
            boolean solid = true;
            for (int y = low; y <= high; y++) if (passable(state(s, x, y, z))) { solid = false; break; }
            int legend = solid ? 0x303030 : 0x505050;
            return new MapColumn(wx, wz, low, solid ? "yangworldmap:solid" : "yangworldmap:no_floor", "", 0, -1, s.time, 0xff000000 | legend, "", legend, 0, legend, "", 0xffffff, 0);
        }
        int depth = 0; BlockState bottom = top;
        if (top.getFluidState().is(Fluids.WATER) || top.getFluidState().is(Fluids.FLOWING_WATER)) {
            for (int y = best; y >= s.minY && depth < 16; y--) {
                BlockState b = state(s, x, y, z);
                if (b == null) break;
                if (!b.getFluidState().is(Fluids.WATER) && !b.getFluidState().is(Fluids.FLOWING_WATER)) { if (b.canOcclude()) { bottom = b; break; } } else depth++;
            }
        }
        int si = Math.max(0, Math.min(s.sections.length - 1, (best - s.minY) / 16));
        Holder<Biome> holder = s.sections[si].getNoiseBiome(x >> 2, ((best - s.minY) & 15) >> 2, z >> 2);
        String biome = biomes.computeIfAbsent(holder, h -> h.unwrapKey().map(k -> k.identifier().toString()).orElse("minecraft:plains"));
        int base = bottom.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
        int mapColor = base;
        int waterColor = holder.value().getWaterColor();
        if (overlayAlpha > 0) {
            if (depth > 0) {
                waterColor = blendRgb(waterColor, overlayRgb, overlayAlpha);
            } else {
                depth = -Math.max(1, Math.min(95, (int) Math.round(overlayAlpha * 100)));
                waterColor = overlayRgb;
            }
        }
        String block = states.computeIfAbsent(top, b -> new String[]{BuiltInRegistries.BLOCK.getKey(b.getBlock()).toString(), b.toString()})[0];
        String[] bottomStrings = states.computeIfAbsent(bottom, b -> new String[]{BuiltInRegistries.BLOCK.getKey(b.getBlock()).toString(), b.toString()});
        String under = bottomStrings[0];
        int tint = 0xffffff;
        var b = bottom.getBlock();
        if (b == net.minecraft.world.level.block.Blocks.GRASS_BLOCK || b == net.minecraft.world.level.block.Blocks.SHORT_GRASS || b == net.minecraft.world.level.block.Blocks.FERN || b == net.minecraft.world.level.block.Blocks.TALL_GRASS || b == net.minecraft.world.level.block.Blocks.LARGE_FERN || b == net.minecraft.world.level.block.Blocks.BUSH || b == net.minecraft.world.level.block.Blocks.SUGAR_CANE) tint = base = holder.value().getGrassColor(wx, wz);
        else if (b == net.minecraft.world.level.block.Blocks.SPRUCE_LEAVES || b == net.minecraft.world.level.block.Blocks.BIRCH_LEAVES) tint = base = Minecraft.getInstance().getBlockColors().getColor(bottom, null, null, 0) & 0xffffff;
        else if (b == net.minecraft.world.level.block.Blocks.OAK_LEAVES || b == net.minecraft.world.level.block.Blocks.JUNGLE_LEAVES || b == net.minecraft.world.level.block.Blocks.ACACIA_LEAVES || b == net.minecraft.world.level.block.Blocks.DARK_OAK_LEAVES || b == net.minecraft.world.level.block.Blocks.MANGROVE_LEAVES || b == net.minecraft.world.level.block.Blocks.VINE) tint = base = holder.value().getFoliageColor();
        int light = -1, lightY = best + 1, lightSection = Math.floorDiv(lightY - s.minY, 16);
        if (lightSection >= 0 && lightSection < s.lights.length && s.lights[lightSection] != null)
            light = s.lights[lightSection].get(x, Math.floorMod(lightY - s.minY, 16), z);
        return new MapColumn(wx, wz, best, block, biome, depth, light, s.time, 0xff000000 | base, under, base, waterColor, mapColor, bottomStrings[1], tint, layer < 0 ? 0 : high - best);
    }
}
