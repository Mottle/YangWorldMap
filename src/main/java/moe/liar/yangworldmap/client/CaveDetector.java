package moe.liar.yangworldmap.client;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/** Tracks whether the local player is underground and derives the active cave layer. */
final class CaveDetector {
    private boolean underground;
    private boolean candidateUnderground;
    private int caveTransitionTicks;
    private int levelTicks;

    boolean underground() {
        return underground;
    }

    void reset() {
        underground = false;
        candidateUnderground = false;
        caveTransitionTicks = 0;
        levelTicks = 0;
    }

    int update(ClientLevel level, LocalPlayer player, int layerHeight, boolean fixedLayer, int currentLayer) {
        if (level == null || player == null) return currentLayer;
        int tickCount = levelTicks++;
        int nextLayer = currentLayer;
        if (!fixedLayer) {
            int candidateLayer = Math.max(0, Math.floorDiv(player.getBlockY() - level.getMinY(), layerHeight));
            int bottom = level.getMinY() + currentLayer * layerHeight;
            if (player.getY() < bottom - 4 || player.getY() >= bottom + layerHeight + 4 || tickCount < 3) {
                nextLayer = candidateLayer;
            }
        }
        BlockPos head = BlockPos.containing(player.getX(), player.getEyeY(), player.getZ());
        boolean next = isInCave(level, head, underground);
        if (next != candidateUnderground) {
            candidateUnderground = next;
            caveTransitionTicks = 0;
        }
        if (++caveTransitionTicks >= 20) {
            underground = candidateUnderground;
        }
        return nextLayer;
    }

    static boolean isNaturalCaveRoof(BlockState state) {
        if (state == null || state.isAir()) return false;
        return state.is(BlockTags.BASE_STONE_OVERWORLD)
                || state.is(BlockTags.BASE_STONE_NETHER)
                || state.is(BlockTags.DIRT)
                || state.is(BlockTags.SAND)
                || state.is(BlockTags.TERRACOTTA)
                || state.is(Blocks.GRAVEL)
                || state.is(Blocks.SANDSTONE)
                || state.is(Blocks.RED_SANDSTONE)
                || state.is(Blocks.ICE)
                || state.is(Blocks.PACKED_ICE)
                || state.is(Blocks.BLUE_ICE)
                || state.is(Blocks.SNOW_BLOCK)
                || state.is(Blocks.CLAY)
                || state.is(Blocks.SCULK)
                || state.is(Blocks.BEDROCK)
                || state.is(Blocks.OBSIDIAN)
                || state.is(Blocks.BASALT)
                || state.is(Blocks.BLACKSTONE);
    }

    private static boolean isInCave(ClientLevel level, BlockPos head, boolean currentlyUnderground) {
        if (level.getBrightness(LightLayer.SKY, head) > 0) return false;
        int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, head.getX(), head.getZ());
        int depthBelowSurface = surface - head.getY();
        if (depthBelowSurface < (currentlyUnderground ? 4 : 8)) return false;
        int topScan = Math.min(surface, head.getY() + 16);
        int solidRoof = 0;
        int naturalRoof = 0;
        for (int y = head.getY() + 1; y <= topScan; y++) {
            BlockState state = level.getBlockState(new BlockPos(head.getX(), y, head.getZ()));
            if (state.isAir() || !state.canOcclude()) continue;
            solidRoof++;
            if (isNaturalCaveRoof(state)) naturalRoof++;
        }
        if (depthBelowSurface < 14) {
            if (naturalRoof < 2 && solidRoof < 4) return false;
            int openNeighbors = 0;
            int[][] offsets = {{2, 0}, {-2, 0}, {0, 2}, {0, -2}};
            for (int[] off : offsets) {
                if (level.getBrightness(LightLayer.SKY, head.offset(off[0], 0, off[1])) >= 4) openNeighbors++;
            }
            if (openNeighbors >= 2) return false;
        }
        return solidRoof >= 1 || depthBelowSurface >= 14;
    }
}
