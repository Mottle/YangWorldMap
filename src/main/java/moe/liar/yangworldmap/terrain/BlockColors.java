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

    private static final long STEP_NANOS = 500_000L;
    private final ConcurrentMap<String, TextureColor> textures = new ConcurrentHashMap<>();
    private final ArrayDeque<BlockState> queue = new ArrayDeque<>();
    private boolean initialized;
    private volatile boolean complete;
    private volatile long paletteVersion;
    private volatile int spruceLeafTint = -1, birchLeafTint = -1;
    private java.security.MessageDigest paletteDigest;
    private final java.nio.ByteBuffer fingerprintBytes = java.nio.ByteBuffer.allocate(Long.BYTES);

    boolean initialized() { return initialized; }
    boolean complete() { return complete; }
    long paletteVersion() { return paletteVersion; }

    /** Queues every block state for sampling again (after a resource reload). */
    void reset(String sources) {
        complete = false;
        spruceLeafTint = -1;
        birchLeafTint = -1;
        beginFingerprint(sources);
        textures.clear(); queue.clear();
        List<BlockState> states = new ArrayList<>();
        for (var block : BuiltInRegistries.BLOCK) states.addAll(block.getStateDefinition().getPossibleStates());
        states.sort(java.util.Comparator.comparing(BlockState::toString));
        queue.addAll(states);
        initialized = true;
    }

    /** Samples queued states for a short time slice. Visible draft tiles refresh when the palette is complete. */
    void step() {
        long deadline = System.nanoTime() + STEP_NANOS;
        while (!queue.isEmpty() && System.nanoTime() < deadline) {
            BlockState state = queue.removeFirst();
            String key = state.toString();
            TextureColor color = sample(state);
            if (color != null) textures.put(key, color);
            addFingerprint(key, color);
        }
        if (!complete && queue.isEmpty()) {
            paletteVersion = endFingerprint();
            complete = true;
        }
    }

    private void beginFingerprint(String sources) {
        try { paletteDigest = java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
        paletteDigest.update("yangworldmap-palette-v2\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        paletteDigest.update(sources.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private void addFingerprint(String state, TextureColor color) {
        byte[] name = state.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        paletteDigest.update(fingerprintBytes.putInt(0, name.length).array(), 0, Integer.BYTES);
        paletteDigest.update(name);
        paletteDigest.update((byte) (color == null ? 0 : 1));
        if (color != null) for (long[] values : List.of(color.red(), color.green(), color.blue(), color.alpha()))
            for (long value : values) paletteDigest.update(fingerprintBytes.putLong(0, value).array());
    }

    private long endFingerprint() { return java.nio.ByteBuffer.wrap(paletteDigest.digest()).getLong(); }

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
        if (under.equals("minecraft:spruce_leaves")) {
            int cached = spruceLeafTint;
            if (cached < 0) spruceLeafTint = cached = Minecraft.getInstance().getBlockColors().getColor(Blocks.SPRUCE_LEAVES.defaultBlockState(), null, null, 0) & 0xffffff;
            tint = cached;
        } else if (under.equals("minecraft:birch_leaves")) {
            int cached = birchLeafTint;
            if (cached < 0) birchLeafTint = cached = Minecraft.getInstance().getBlockColors().getColor(Blocks.BIRCH_LEAVES.defaultBlockState(), null, null, 0) & 0xffffff;
            tint = cached;
        }
        else if (under.equals("minecraft:cherry_leaves") || under.equals("minecraft:azalea_leaves") || under.equals("minecraft:flowering_azalea_leaves")) tint = 0xffffff;
        int rgb = request.style().equalsIgnoreCase("map") || request.style().equalsIgnoreCase("vanilla") ? c.mapColor() : texture == null ? c.baseColor() : texture.color(tint);
        if (c.waterDepth() > 0) rgb = blend(rgb, c.waterColor(), Math.min(.85, .35 + c.waterDepth() * .035));
        else if (c.waterDepth() < 0) rgb = blend(rgb, c.waterColor(), Math.min(.95, -c.waterDepth() / 100.0));
        switch (request.mode()) {
            case "height" -> { int v = Math.max(0, Math.min(255, (c.height() + 64) * 255 / 384)); rgb = v << 16 | v << 8 | v; }
            case "biome" -> rgb = 0x404040 | (c.biome().hashCode() & 0xbfbfbf);
            case "light" -> { int v = c.light() < 0 ? 80 : c.light() * 17; rgb = v << 16 | v << 8 | v; }
            default -> { }
        }
        if (layer >= 0 && request.mode().equals("color")) {
            double ratio = Math.min(1.0, Math.max(0.0, c.caveDepth() / (double) Math.max(1, layerHeight)));
            double depthFactor = Math.max(0.42, 1.0 - 0.58 * Math.pow(ratio, 0.85));
            rgb = scale(rgb, depthFactor);
            if (ratio > 0.2) rgb = blend(rgb, 0x1b2638, (ratio - 0.2) * 0.22);
        }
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
        if (request.mode().equals("color") && request.lightingLevel() >= 0) {
            int blockLight = c.light() < 0 ? (layer < 0 ? 0 : 8) : Math.min(15, c.light());
            int skyLight = layer < 0 ? Math.min(15, request.lightingLevel()) : 0;
            int effectiveLight = Math.max(skyLight, blockLight);
            double minFactor = layer < 0 ? 0.38 : 0.62;
            double lightFactor = minFactor + (1.0 - minFactor) * (effectiveLight / 15.0);
            rgb = scale(rgb, lightFactor);
            if (blockLight > skyLight) {
                double warmth = (blockLight - skyLight) / 15.0;
                rgb = blend(rgb, 0xffd28a, warmth * 0.14);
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
