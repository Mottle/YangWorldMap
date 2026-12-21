package moe.liar.yangworldmap.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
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

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.function.Supplier;

/** Turns a copied chunk snapshot into map columns. Pure: safe to call off the client thread. */
final class ColumnScanner {
    static final int MAX_OVERHANG_SCAN = 96;
    static final int MAX_CAVE_FLOOR_SCAN = 48;
    private static final int CAVE_CEILING_CONTINUITY = 4;
    private static final Supplier<MapColumn.Span> NULL_SPAN = () -> null;

    record ProbeCell(boolean solid, boolean occludesSide, boolean water, Object blockKey, Supplier<MapColumn.Span> template) { }

    /** Optional 1-cell border biome strips from cardinal neighbor chunks (indexed by {@code sectionIndex*16 + qy*4 + edge}). */
    record BiomeBorder(Holder<Biome>[] north, Holder<Biome>[] south, Holder<Biome>[] west, Holder<Biome>[] east) { }

    private ColumnScanner() { }

    /** Immutable copy of the chunk sections and light needed to scan one chunk. */
    record Snapshot(int cx, int cz, int minY, LevelChunkSection[] sections, DataLayer[] lights,
                    int layer, int browseLayer, int layerHeight, int reference, long time,
                    boolean hasCeiling, int logicalHeight, BiomeBorder biomeBorder) {
        Snapshot(int cx, int cz, int minY, LevelChunkSection[] sections, DataLayer[] lights,
                 int layer, int browseLayer, int layerHeight, int reference, long time,
                 boolean hasCeiling, int logicalHeight) {
            this(cx, cz, minY, sections, lights, layer, browseLayer, layerHeight, reference, time, hasCeiling, logicalHeight, null);
        }
    }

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
        return translucentOverlay(state, null, 0, 0);
    }
    private static boolean overlayNeedsBiome(BlockState state) {
        return state.is(Blocks.SHORT_GRASS) || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.FERN) || state.is(Blocks.LARGE_FERN) || state.is(Blocks.BUSH);
    }
    private static double[] translucentOverlay(BlockState state, Holder<Biome> biome, int wx, int wz) {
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
        if (state.is(BlockTags.FLOWERS)) {
            int mc = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col & 0xffffff;
            return new double[]{mc == 0 ? 0xe58cb3 : mc, 0.45};
        }
        if (state.is(BlockTags.RAILS)) {
            return new double[]{0x968c7a, 0.55};
        }
        if (state.is(Blocks.REDSTONE_WIRE)) {
            return new double[]{0xb81818, 0.42};
        }
        if (state.is(Blocks.TORCH) || state.is(Blocks.WALL_TORCH) || state.is(Blocks.LANTERN)) {
            return new double[]{0xffd978, 0.40};
        }
        if (state.is(Blocks.SOUL_TORCH) || state.is(Blocks.SOUL_LANTERN)) {
            return new double[]{0x5be3ea, 0.40};
        }
        if (overlayNeedsBiome(state)) {
            int grass = biome != null ? biome.value().getGrassColor(wx, wz) : 0x6ea052;
            return new double[]{grass & 0xffffff, 0.20};
        }
        if (state.is(BlockTags.SAPLINGS) || state.is(Blocks.RED_MUSHROOM) || state.is(Blocks.BROWN_MUSHROOM)
                || state.is(Blocks.DEAD_BUSH) || state.is(Blocks.SWEET_BERRY_BUSH)) {
            return new double[]{state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col & 0xffffff, 0.36};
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
    private static boolean occludesSide(BlockState b) {
        return b != null && !b.isAir() && b.canOcclude() && b.getFluidState().isEmpty();
    }

    private static boolean isWater(BlockState b) {
        return b != null && (b.getFluidState().is(Fluids.WATER) || b.getFluidState().is(Fluids.FLOWING_WATER));
    }

    private static boolean isIsoSolid(BlockState b) {
        if (b == null || b.isAir()) return false;
        if (!b.getFluidState().isEmpty()) return true;
        if (isGlassLike(b) || b.is(Blocks.ICE) || b.is(Blocks.FROSTED_ICE)) return true;
        return translucentOverlay(b) == null && (b.canOcclude() || blocksMotion(b));
    }

    private static boolean isSideExposed(Snapshot s, int x, int y, int z) {
        if (x > 0 && !occludesSide(state(s, x - 1, y, z))) return true;
        if (x < 15 && !occludesSide(state(s, x + 1, y, z))) return true;
        if (z > 0 && !occludesSide(state(s, x, y, z - 1))) return true;
        return z < 15 && !occludesSide(state(s, x, y, z + 1));
    }

    private static boolean usesGrassTint(net.minecraft.world.level.block.Block b) {
        return b == Blocks.GRASS_BLOCK || b == Blocks.SHORT_GRASS || b == Blocks.FERN
                || b == Blocks.TALL_GRASS || b == Blocks.LARGE_FERN || b == Blocks.BUSH || b == Blocks.SUGAR_CANE;
    }

    private static boolean usesFoliageTint(BlockState state) {
        var b = state.getBlock();
        if (b == Blocks.OAK_LEAVES || b == Blocks.JUNGLE_LEAVES || b == Blocks.ACACIA_LEAVES
                || b == Blocks.DARK_OAK_LEAVES || b == Blocks.MANGROVE_LEAVES || b == Blocks.VINE) {
            return true;
        }
        return state.is(BlockTags.LEAVES)
                && b != Blocks.SPRUCE_LEAVES && b != Blocks.BIRCH_LEAVES
                && b != Blocks.CHERRY_LEAVES && b != Blocks.AZALEA_LEAVES
                && b != Blocks.FLOWERING_AZALEA_LEAVES && b != Blocks.PALE_OAK_LEAVES;
    }

    private static void blockColorsFor(BlockState bottom, Holder<Biome> holder, int wx, int wz, int[] out) {
        int base = bottom.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
        int mapColor = base;
        int tint = 0xffffff;
        var b = bottom.getBlock();
        if (usesGrassTint(b))
            tint = base = holder.value().getGrassColor(wx, wz);
        else if (b == Blocks.SPRUCE_LEAVES || b == Blocks.BIRCH_LEAVES)
            tint = base = b == Blocks.SPRUCE_LEAVES ? BlockColors.spruceLeafTint() : BlockColors.birchLeafTint();
        else if (usesFoliageTint(bottom))
            tint = base = holder.value().getFoliageColor();
        out[0] = base;
        out[1] = mapColor;
        out[2] = tint;
    }

    private static Holder<Biome> sampleBiome(Snapshot s, int si, int qx, int qy, int qz) {
        BiomeBorder border = s.biomeBorder;
        if (border != null) {
            int base = si * 16 + qy * 4;
            if (qz < 0 && qx >= 0 && qx <= 3 && border.north != null && base + qx < border.north.length) {
                Holder<Biome> h = border.north[base + qx];
                if (h != null) return h;
            } else if (qz > 3 && qx >= 0 && qx <= 3 && border.south != null && base + qx < border.south.length) {
                Holder<Biome> h = border.south[base + qx];
                if (h != null) return h;
            } else if (qx < 0 && qz >= 0 && qz <= 3 && border.west != null && base + qz < border.west.length) {
                Holder<Biome> h = border.west[base + qz];
                if (h != null) return h;
            } else if (qx > 3 && qz >= 0 && qz <= 3 && border.east != null && base + qz < border.east.length) {
                Holder<Biome> h = border.east[base + qz];
                if (h != null) return h;
            }
        }
        int cx = Math.max(0, Math.min(3, qx));
        int cz = Math.max(0, Math.min(3, qz));
        return s.sections[si].getNoiseBiome(cx, qy, cz);
    }

    private static int blendedBiomeColors(Snapshot s, int si, int x, int y, int z, BlockState bottom,
                                          boolean hasWater, int wx, int wz, int[] out) {
        var section = s.sections[si];
        int qy = ((y - s.minY) & 15) >> 2;
        Holder<Biome> center = section.getNoiseBiome(x >> 2, qy, z >> 2);
        boolean blendGrass = usesGrassTint(bottom.getBlock());
        boolean blendFoliage = usesFoliageTint(bottom);
        if (!blendGrass && !blendFoliage && !hasWater) {
            blockColorsFor(bottom, center, wx, wz, out);
            return center.value().getWaterColor();
        }
        int x0 = Math.floorDiv(x - 2, 4), x1 = x >> 2, x2 = Math.floorDiv(x + 2, 4);
        int z0 = Math.floorDiv(z - 2, 4), z1 = z >> 2, z2 = Math.floorDiv(z + 2, 4);
        if (x0 == x2 && z0 == z2) {
            blockColorsFor(bottom, center, wx, wz, out);
            return center.value().getWaterColor();
        }
        int tr = 0, tg = 0, tb = 0, wr = 0, wg = 0, wb = 0;
        for (int zi = 0; zi < 3; zi++) {
            int cz = zi == 0 ? z0 : zi == 1 ? z1 : z2;
            for (int xi = 0; xi < 3; xi++) {
                int cx = xi == 0 ? x0 : xi == 1 ? x1 : x2;
                Holder<Biome> h = (cx == x1 && cz == z1) ? center : sampleBiome(s, si, cx, qy, cz);
                if (blendGrass) {
                    int c = h.value().getGrassColor(wx, wz);
                    tr += (c >> 16) & 255; tg += (c >> 8) & 255; tb += c & 255;
                } else if (blendFoliage) {
                    int c = h.value().getFoliageColor();
                    tr += (c >> 16) & 255; tg += (c >> 8) & 255; tb += c & 255;
                }
                if (hasWater) {
                    int wc = h.value().getWaterColor();
                    wr += (wc >> 16) & 255; wg += (wc >> 8) & 255; wb += wc & 255;
                }
            }
        }
        if (blendGrass || blendFoliage) {
            int mapColor = bottom.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
            int blended = ((tr / 9) << 16) | ((tg / 9) << 8) | (tb / 9);
            out[0] = blended;
            out[1] = mapColor;
            out[2] = blended;
        } else {
            blockColorsFor(bottom, center, wx, wz, out);
        }
        return hasWater ? (((wr / 9) << 16) | ((wg / 9) << 8) | (wb / 9)) : center.value().getWaterColor();
    }

    static int findContinuousCaveFloor(int low, int minY, IntPredicate isFloor, IntPredicate isPassable) {
        int limit = Math.max(minY, low - MAX_CAVE_FLOOR_SCAN);
        for (int y = low - 1; y >= limit; y--) {
            if (isFloor.test(y) && isPassable.test(y + 1)) return y;
        }
        return Integer.MIN_VALUE;
    }

    private static MapColumn.Span spanWithBounds(MapColumn.Span t, int topY, int bottomY, boolean grounded) {
        return new MapColumn.Span(topY, bottomY, t.block(), t.stateKey(),
                t.baseColor(), t.mapColor(), t.tintColor(),
                t.waterDepth(), t.waterColor(), grounded, 0xff000000 | t.baseColor());
    }

    /**
     * Pure vertical span extractor for surface columns. Walks downward from {@code best} to {@code minScanY},
     * merging contiguous runs of the same block key and stopping at water or fully occluded underground stone.
     * Collapses trivial single grounded spans starting at {@code best} to {@link List#of()}.
     */
    static List<MapColumn.Span> extractSpans(int best, int minScanY, ProbeCell topCell,
                                             IntFunction<ProbeCell> cellAt, IntPredicate sideExposedAt) {
        if (topCell == null || topCell.water()) return List.of();
        List<MapColumn.Span> spans = new ArrayList<>(4);
        boolean open = true;
        int curTop = best;
        int curBot = best;
        Object curKey = topCell.blockKey();
        MapColumn.Span curTemplate = topCell.template().get();
        boolean prevWasAir = false;
        boolean stoppedEarly = false;

        for (int y = best - 1; y >= minScanY; y--) {
            ProbeCell cell = cellAt.apply(y);
            if (cell == null || !cell.solid()) {
                if (open) {
                    spans.add(spanWithBounds(curTemplate, curTop, curBot, false));
                    open = false;
                }
                prevWasAir = true;
                continue;
            }
            if (cell.water()) {
                if (prevWasAir) {
                    spans.add(spanWithBounds(cell.template().get(), y, y, true));
                } else {
                    spans.add(spanWithBounds(curTemplate, curTop, curBot, true));
                    open = false;
                }
                stoppedEarly = true;
                break;
            }
            if (!prevWasAir && cell.occludesSide() && !sideExposedAt.test(y)) {
                spans.add(spanWithBounds(curTemplate, curTop, curBot, true));
                open = false;
                stoppedEarly = true;
                break;
            }
            if (!prevWasAir && open && Objects.equals(cell.blockKey(), curKey)) {
                curBot = y;
            } else {
                if (open) {
                    spans.add(spanWithBounds(curTemplate, curTop, curBot, false));
                    open = false;
                }
                if (spans.size() + 1 >= MapColumn.MAX_SPANS) {
                    spans.add(spanWithBounds(cell.template().get(), y, y, cell.occludesSide()));
                    stoppedEarly = true;
                    break;
                }
                open = true;
                curTop = y;
                curBot = y;
                curKey = cell.blockKey();
                curTemplate = cell.template().get();
                prevWasAir = false;
            }
        }

        if (!stoppedEarly && open) {
            ProbeCell below = cellAt.apply(curBot - 1);
            boolean grounded = below != null && below.occludesSide();
            spans.add(spanWithBounds(curTemplate, curTop, curBot, grounded));
        }

        if (spans.size() == 1 && spans.getFirst().grounded() && spans.getFirst().topY() == best) {
            return List.of();
        }
        return List.copyOf(spans);
    }

    private record WaterSample(int depth, BlockState bottom) { }

    private static WaterSample scanWater(Snapshot s, int x, int startY, int z, BlockState top) {
        int depth = 0;
        BlockState bottom = top;
        if (isWater(top)) {
            for (int wy = startY; wy >= s.minY && depth < 64; wy--) {
                BlockState wb = state(s, x, wy, z);
                if (wb == null) break;
                if (!isWater(wb)) {
                    if (wb.canOcclude()) {
                        bottom = wb;
                        break;
                    }
                } else {
                    depth++;
                }
            }
        }
        return new WaterSample(depth, bottom);
    }

    private static MapColumn.Span buildSpanTemplate(Snapshot s, BlockState top, int y, int wx, int wz, int x, int z,
                                                      IdentityHashMap<BlockState, String[]> states,
                                                      boolean water, int[] colorBuf) {
        int depth = 0;
        BlockState bottom = top;
        if (water) {
            WaterSample ws = scanWater(s, x, y, z, top);
            depth = ws.depth();
            bottom = ws.bottom();
        }
        int si = Math.max(0, Math.min(s.sections.length - 1, (y - s.minY) / 16));
        Holder<Biome> holder = s.sections[si].getNoiseBiome(x >> 2, ((y - s.minY) & 15) >> 2, z >> 2);
        blockColorsFor(bottom, holder, wx, wz, colorBuf);
        String[] topStrings = states.computeIfAbsent(top, bs -> new String[]{BuiltInRegistries.BLOCK.getKey(bs.getBlock()).toString(), bs.toString()});
        String[] bottomStrings = water
                ? states.computeIfAbsent(bottom, bs -> new String[]{BuiltInRegistries.BLOCK.getKey(bs.getBlock()).toString(), bs.toString()})
                : topStrings;
        int waterColor = holder.value().getWaterColor();
        return new MapColumn.Span(y, y, topStrings[0], bottomStrings[1], colorBuf[0], colorBuf[1], colorBuf[2],
                depth, waterColor, water, 0xff000000 | colorBuf[0]);
    }

    private static boolean hasCaveCeilingAbove(Snapshot s, int x, int startY, int z, int worldTop) {
        int limit = Math.min(worldTop, startY + 16);
        for (int y = startY; y <= limit; y++) {
            BlockState b = state(s, x, y, z);
            if (b != null && b.canOcclude()) return true;
        }
        return false;
    }

    static MapColumn scan(Snapshot s, int layer, int x, int z, IdentityHashMap<BlockState, String[]> states, IdentityHashMap<Holder<Biome>, String> biomes, int[] colorBuf) {
        int wx = s.cx * 16 + x, wz = s.cz * 16 + z;
        int low = layer < 0 ? s.minY : s.minY + layer * s.layerHeight;
        int high = layer < 0 ? s.minY + s.sections.length * 16 - 1 : Math.min(low + s.layerHeight - 1, s.minY + s.sections.length * 16 - 1);
        int best = Integer.MIN_VALUE, distance = Integer.MAX_VALUE;
        int crawlBest = Integer.MIN_VALUE, crawlDistance = Integer.MAX_VALUE;
        BlockState top = null, crawlTop = null;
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
                Holder<Biome> ovBiome = null;
                if (overlayNeedsBiome(b)) {
                    int ovSi = Math.floorDiv(y - s.minY, 16);
                    ovBiome = (ovSi >= 0 && ovSi < s.sections.length && s.sections[ovSi] != null)
                            ? s.sections[ovSi].getNoiseBiome(x >> 2, Math.floorMod(y - s.minY, 16) >> 2, z >> 2)
                            : null;
                }
                double[] overlay = translucentOverlay(b, ovBiome, wx, wz);
                if (overlay != null) {
                    if (firstOverlayBlock == null) { firstOverlayY = y; firstOverlayBlock = b; }
                    if (overlayCount < 3) {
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
            if ((blocksMotion(b) || water || !b.getFluidState().isEmpty()) && passable(state(s, x, y + 1, z))) {
                int d = Math.abs(y - Math.max(low, Math.min(high, s.reference)));
                if (passable(state(s, x, y + 2, z))) {
                    if (d < distance) { distance = d; best = y; top = b; }
                } else if (d < crawlDistance) {
                    crawlDistance = d; crawlBest = y; crawlTop = b;
                }
            }
        }
        if (top == null && layer >= 0 && crawlTop != null) {
            best = crawlBest; top = crawlTop;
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
            if (!solid && low > s.minY) {
                int floorY = findContinuousCaveFloor(low, s.minY, y -> {
                    BlockState fb = state(s, x, y, z);
                    return fb != null && (blocksMotion(fb) || isWater(fb) || !fb.getFluidState().isEmpty());
                }, y -> passable(state(s, x, y, z)));
                if (floorY != Integer.MIN_VALUE) {
                    best = floorY;
                    top = state(s, x, floorY, z);
                }
            }
            if (top == null && solid) {
                int worldTop = s.minY + s.sections.length * 16 - 1;
                int upLimit = Math.min(worldTop, high + CAVE_CEILING_CONTINUITY);
                for (int y = high + 1; y <= upLimit; y++) {
                    BlockState ub = state(s, x, y, z);
                    if (ub != null && (blocksMotion(ub) || isWater(ub) || !ub.getFluidState().isEmpty())
                            && passable(state(s, x, y + 1, z))
                            && (s.hasCeiling || hasCaveCeilingAbove(s, x, y + 2, z, worldTop))) {
                        best = y;
                        top = ub;
                        break;
                    }
                }
            }
            if (top == null) {
                int legend = solid ? 0x303030 : 0x505050;
                return new MapColumn(wx, wz, low, solid ? "yangworldmap:solid" : "yangworldmap:no_floor", "", 0, -1, s.time, 0xff000000 | legend, "", legend, 0, legend, "", 0xffffff, 0);
            }
        }
        int depth = 0;
        BlockState bottom = top;
        if (isWater(top)) {
            WaterSample ws = scanWater(s, x, best, z, top);
            depth = ws.depth();
            bottom = ws.bottom();
        }
        int si = Math.max(0, Math.min(s.sections.length - 1, (best - s.minY) / 16));
        Holder<Biome> holder = s.sections[si].getNoiseBiome(x >> 2, ((best - s.minY) & 15) >> 2, z >> 2);
        String biome = biomes.computeIfAbsent(holder, h -> h.unwrapKey().map(k -> k.identifier().toString()).orElse("minecraft:plains"));
        int waterColor = blendedBiomeColors(s, si, x, best, z, bottom, isWater(top), wx, wz, colorBuf);
        int base = colorBuf[0];
        int mapColor = colorBuf[1];
        int tint = colorBuf[2];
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
        int blockLight = -1, skyLight = -1;
        int lightY = (layer < 0 && firstOverlayBlock != null ? Math.max(best, firstOverlayY) : best) + 1;
        int lightSection = Math.floorDiv(lightY - s.minY, 16);
        int localLightY = Math.floorMod(lightY - s.minY, 16);
        if (lightSection >= 0 && lightSection < s.sections.length) {
            if (lightSection < s.lights.length && s.lights[lightSection] != null)
                blockLight = s.lights[lightSection].get(x, localLightY, z);
            if (s.lights.length >= s.sections.length * 2 && s.lights[s.sections.length + lightSection] != null)
                skyLight = s.lights[s.sections.length + lightSection].get(x, localLightY, z);
        }
        if (layer < 0 && !s.hasCeiling && skyLight == 0) {
            skyLight = 15;
        }
        int light = MapColumn.packLight(blockLight, skyLight);
        List<MapColumn.Span> spans = List.of();
        if (layer < 0 && !isWater(top)) {
            int minScanY = Math.max(s.minY, best - MAX_OVERHANG_SCAN);
            BlockState below = best > minScanY ? state(s, x, best - 1, z) : null;
            boolean trivialGrounded = below != null && isIsoSolid(below)
                    && (isWater(below) || (occludesSide(below) && !isSideExposed(s, x, best - 1, z)));
            if (!trivialGrounded) {
                MapColumn.Span topSpan = new MapColumn.Span(best, best, block, bottomStrings[1], base, mapColor, tint, depth, waterColor, false, 0xff000000 | base);
                ProbeCell topCell = new ProbeCell(true, occludesSide(top), false, top.getBlock(), () -> topSpan);
                spans = extractSpans(best, minScanY, topCell, y -> {
                    if (y < s.minY) return null;
                    BlockState bs = state(s, x, y, z);
                    if (!isIsoSolid(bs)) return null;
                    boolean waterAtY = isWater(bs);
                    Supplier<MapColumn.Span> lazy = y < minScanY ? NULL_SPAN
                            : () -> buildSpanTemplate(s, bs, y, wx, wz, x, z, states, waterAtY, colorBuf);
                    return new ProbeCell(true, occludesSide(bs), waterAtY, bs.getBlock(), lazy);
                }, y -> isSideExposed(s, x, y, z));
            }
        }
        return new MapColumn(wx, wz, best, block, biome, depth, light, s.time, 0xff000000 | base, under, base, waterColor, mapColor, bottomStrings[1], tint, layer < 0 ? 0 : Math.max(0, high - best), spans);
    }
}
