package moe.liar.yangworldmap.terrain;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.BlockModelPart;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.EmptyBlockAndTintGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Average top-face texture colors per block state, plus the per-column color pipeline.
 * {@link #reset()} and {@link #step()} run on the client thread; {@link #color} is safe from any thread.
 */
final class BlockColors {
    /** Looks up a recorded column at world coordinates, or null when unknown. */
    @FunctionalInterface interface Neighbors { MapColumn at(int x, int z); }

    private static final long STEP_NANOS = 500_000L, INVALIDATE_INTERVAL_NANOS = 2_000_000_000L;
    private final ConcurrentMap<String, TextureColor> textures = new ConcurrentHashMap<>();
    private final ArrayDeque<BlockState> queue = new ArrayDeque<>();
    private boolean initialized, pendingInvalidation;
    private long lastInvalidation;

    boolean initialized() { return initialized; }

    /** Queues every block state for sampling again (after a resource reload). */
    void reset() {
        textures.clear(); queue.clear();
        for (var block : BuiltInRegistries.BLOCK) queue.addAll(block.getStateDefinition().getPossibleStates());
        initialized = true; pendingInvalidation = false; lastInvalidation = System.nanoTime();
    }

    /**
     * Samples queued states for a short time slice. Returns true when tiles should be recolored: new colors are
     * coalesced so the start-up pass does not invalidate every tile on every tick.
     */
    boolean step() {
        long deadline = System.nanoTime() + STEP_NANOS;
        while (!queue.isEmpty() && System.nanoTime() < deadline) {
            BlockState state = queue.removeFirst();
            TextureColor color = sample(state);
            if (color != null) { textures.put(state.toString(), color); pendingInvalidation = true; }
        }
        if (pendingInvalidation && (queue.isEmpty() || System.nanoTime() - lastInvalidation >= INVALIDATE_INTERVAL_NANOS)) {
            pendingInvalidation = false; lastInvalidation = System.nanoTime(); return true;
        }
        return false;
    }

    private static TextureColor sample(BlockState state) {
        try {
            var model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
            List<BlockModelPart> parts = model.collectParts(EmptyBlockAndTintGetter.INSTANCE, BlockPos.ZERO, state, RandomSource.create(0));
            long[] red = new long[2], green = new long[2], blue = new long[2], alpha = new long[2];
            for (BlockModelPart part : parts) {
                List<BakedQuad> quads = new ArrayList<>(part.getQuads(Direction.UP));
                for (BakedQuad quad : part.getQuads(null)) if (quad.direction() == Direction.UP) quads.add(quad);
                for (BakedQuad quad : quads) {
                    TextureAtlasSprite sprite = quad.sprite();
                    if (sprite.contents().name().equals(MissingTextureAtlasSprite.getLocation())) continue;
                    int width = sprite.contents().width(), height = sprite.contents().height(), t = quad.isTinted() ? 1 : 0;
                    for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
                        int pixel = sprite.getPixelRGBA(0, x, y), a = pixel >>> 24;
                        alpha[t] += a; red[t] += (long) (pixel >> 16 & 255) * a; green[t] += (long) (pixel >> 8 & 255) * a; blue[t] += (long) (pixel & 255) * a;
                    }
                }
            }
            return alpha[0] + alpha[1] > 0 ? new TextureColor(red, green, blue, alpha) : null;
        } catch (RuntimeException ignored) {
            return null; // Map-color fallback for unsupported custom models.
        }
    }

    /** Final ARGB for one column in the requested view. {@code layer < 0} is the surface. */
    int color(MapColumn c, int layer, int layerHeight, TerrainEngine.ViewRequest request, Neighbors neighbors) {
        TextureColor texture = textures.get(c.stateKey());
        int tint = c.tintColor();
        String under = c.underwaterBlock();
        if (under.equals("minecraft:spruce_leaves")) tint = Minecraft.getInstance().getBlockColors().getColor(Blocks.SPRUCE_LEAVES.defaultBlockState(), null, null, 0) & 0xffffff;
        else if (under.equals("minecraft:birch_leaves")) tint = Minecraft.getInstance().getBlockColors().getColor(Blocks.BIRCH_LEAVES.defaultBlockState(), null, null, 0) & 0xffffff;
        else if (under.equals("minecraft:cherry_leaves") || under.equals("minecraft:azalea_leaves") || under.equals("minecraft:flowering_azalea_leaves")) tint = 0xffffff;
        int rgb = request.style().equalsIgnoreCase("map") || request.style().equalsIgnoreCase("vanilla") ? c.mapColor() : texture == null ? c.baseColor() : texture.color(tint);
        if (c.waterDepth() > 0) rgb = blend(rgb, c.waterColor(), Math.min(.85, .35 + c.waterDepth() * .035));
        switch (request.mode()) {
            case "height" -> { int v = Math.max(0, Math.min(255, (c.height() + 64) * 255 / 384)); rgb = v << 16 | v << 8 | v; }
            case "biome" -> rgb = 0x404040 | (c.biome().hashCode() & 0xbfbfbf);
            case "light" -> { int v = c.light() < 0 ? 80 : c.light() * 17; rgb = v << 16 | v << 8 | v; }
            default -> { }
        }
        if (layer >= 0 && request.mode().equals("color")) rgb = scale(rgb, Math.max(.5, 1.0 - .4 * c.caveDepth() / Math.max(1, layerHeight)));
        if (request.unlitOverlay() && layer >= 0 && c.light() == 0 && Math.floorMod(c.x() + c.z(), 6) < 2) rgb = scale(rgb, .55);
        boolean shade = request.shading() && request.mode().equals("color");
        if (shade || request.contours()) {
            MapColumn north = neighbors.at(c.x(), c.z() - 1), west = neighbors.at(c.x() - 1, c.z());
            if (shade) {
                int delta = (north == null ? 0 : c.height() - north.height()) + (west == null ? 0 : c.height() - west.height());
                rgb = scale(rgb, Math.max(.7, Math.min(1.25, 1 + delta * .055)));
            }
            if (request.contours()) {
                boolean major = crosses(c, north, 64) || crosses(c, west, 64);
                boolean minor = crosses(c, north, 16) || crosses(c, west, 16);
                if (major || minor) rgb = scale(rgb, major ? .42 : .7);
            }
        }
        return 0xff000000 | rgb;
    }

    private static boolean crosses(MapColumn a, MapColumn b, int interval) { return b != null && Math.floorDiv(a.height(), interval) != Math.floorDiv(b.height(), interval); }
    private static int blend(int a, int b, double f) { return ((int) (((a >> 16 & 255) * (1 - f) + (b >> 16 & 255) * f)) << 16) | ((int) (((a >> 8 & 255) * (1 - f) + (b >> 8 & 255) * f)) << 8) | (int) ((a & 255) * (1 - f) + (b & 255) * f); }
    private static int scale(int c, double f) { return Math.min(255, (int) ((c >> 16 & 255) * f)) << 16 | Math.min(255, (int) ((c >> 8 & 255) * f)) << 8 | Math.min(255, (int) ((c & 255) * f)); }

    private record TextureColor(long[] red, long[] green, long[] blue, long[] alpha) {
        int color(int tint) {
            long a = alpha[0] + alpha[1];
            int r = (int) ((red[0] + red[1] * (tint >> 16 & 255) / 255) / a);
            int g = (int) ((green[0] + green[1] * (tint >> 8 & 255) / 255) / a);
            int b = (int) ((blue[0] + blue[1] * (tint & 255) / 255) / a);
            return r << 16 | g << 8 | b;
        }
    }
}
