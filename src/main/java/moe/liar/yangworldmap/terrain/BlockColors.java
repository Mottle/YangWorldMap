package moe.liar.yangworldmap.terrain;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Average top-face texture colors per block state, plus the per-column color pipeline.
 * {@link #reset()} and {@link #step()} run on the client thread; {@link #color} is safe from any thread.
 */
public final class BlockColors {
    /** Looks up a recorded column at world coordinates, or null when unknown. */
    @FunctionalInterface interface Neighbors { MapColumn at(int x, int z); }

    private static final long STEP_NANOS = 500_000L;
    private static final int MAX_LAZY_KEYS = 16_384;
    private static final double SURFACE_MIN_LIGHT = 0.38;
    private static final double CAVE_MIN_LIGHT = 0.62;
    private static final double WARMTH_STRENGTH = 0.14;
    private static final int WARM_R = 0xff, WARM_G = 0xd2, WARM_B = 0x8a;
    private static final int[] RELIGHT_SCALE_LUT = new int[256 * 16];
    private static final int[] RELIGHT_WARM_LUT = new int[256 * 16];
    private static final int[] RELIGHT_SCALE_CAVE = new int[256];
    private static final int[] RELIGHT_WARM_CAVE = new int[256];

    private static double lightCurve(int light) {
        double norm = light / 15.0;
        return 0.5 * norm + 0.5 * (norm / (3.0 - 2.0 * norm));
    }

    static {
        for (int lightingLevel = 0; lightingLevel <= 15; lightingLevel++) {
            int base = lightingLevel * 256;
            for (int lb = 0; lb < 256; lb++) {
                int localSky = (lb >>> 4) & 0x0f;
                int blockLight = lb & 0x0f;
                int skyLight = Math.min(15, (localSky * lightingLevel + 7) / 15);
                int effectiveLight = Math.max(skyLight, blockLight);
                double lightFactor = SURFACE_MIN_LIGHT + (1.0 - SURFACE_MIN_LIGHT) * lightCurve(effectiveLight);
                RELIGHT_SCALE_LUT[base + lb] = (int) Math.round(lightFactor * 256.0);
                RELIGHT_WARM_LUT[base + lb] = blockLight > skyLight
                        ? (int) Math.round(((blockLight - skyLight) / 15.0) * WARMTH_STRENGTH * 256.0)
                        : 0;
            }
        }
        for (int lb = 0; lb < 256; lb++) {
            int blockLight = lb & 0x0f;
            double lightFactor = CAVE_MIN_LIGHT + (1.0 - CAVE_MIN_LIGHT) * lightCurve(blockLight);
            RELIGHT_SCALE_CAVE[lb] = (int) Math.round(lightFactor * 256.0);
            RELIGHT_WARM_CAVE[lb] = blockLight > 0
                    ? (int) Math.round((blockLight / 15.0) * WARMTH_STRENGTH * 256.0)
                    : 0;
        }
    }

    private final ConcurrentMap<String, TextureColor> textures = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Integer> defaultTints = new ConcurrentHashMap<>();
    private final Map<TextureAtlasSprite, long[]> spriteTotals = new IdentityHashMap<>();
    private final ArrayDeque<BlockState> queue = new ArrayDeque<>();
    private final ConcurrentLinkedQueue<String> lazyKeys = new ConcurrentLinkedQueue<>();
    private final Set<String> seenKeys = ConcurrentHashMap.newKeySet();
    private final Set<String> pendingLazy = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean dirty = new AtomicBoolean();
    private final AtomicLong lazyMisses = new AtomicLong();
    private final AtomicLong pendingHits = new AtomicLong();
    private boolean initialized;
    private volatile boolean complete;
    private volatile long paletteVersion;
    private static volatile int spruceLeafTint = 0x619961, birchLeafTint = 0x80a755;
    private java.security.MessageDigest paletteDigest;
    private final java.nio.ByteBuffer fingerprintBytes = java.nio.ByteBuffer.allocate(Long.BYTES);

    boolean initialized() { return initialized; }
    boolean complete() { return complete; }
    long paletteVersion() { return paletteVersion; }
    boolean consumeDirty() { return dirty.getAndSet(false); }
    long lazyMissCount() { return lazyMisses.get(); }
    long pendingHitCount() { return pendingHits.get(); }
    static int spruceLeafTint() { return spruceLeafTint; }
    static int birchLeafTint() { return birchLeafTint; }

    /** Queues core terrain states for an instant palette fingerprint; all other states resolve lazily on demand. */
    void reset(String sources) {
        complete = false;
        var mc = Minecraft.getInstance();
        if (mc != null && mc.getBlockColors() != null) {
            var spruceTint = mc.getBlockColors().getTintSource(Blocks.SPRUCE_LEAVES.defaultBlockState(), 0);
            var birchTint = mc.getBlockColors().getTintSource(Blocks.BIRCH_LEAVES.defaultBlockState(), 0);
            if (spruceTint != null) spruceLeafTint = spruceTint.color(Blocks.SPRUCE_LEAVES.defaultBlockState()) & 0xffffff;
            if (birchTint != null) birchLeafTint = birchTint.color(Blocks.BIRCH_LEAVES.defaultBlockState()) & 0xffffff;
        }
        beginFingerprint(sources);
        textures.clear(); defaultTints.clear(); spriteTotals.clear(); queue.clear();
        lazyKeys.clear(); seenKeys.clear(); pendingLazy.clear(); dirty.set(false); lazyMisses.set(0); pendingHits.set(0);
        Block[] probeBlocks = {
                Blocks.STONE, Blocks.DIRT, Blocks.GRASS_BLOCK, Blocks.SAND,
                Blocks.OAK_LOG, Blocks.OAK_LEAVES, Blocks.SPRUCE_LEAVES, Blocks.BIRCH_LEAVES,
                Blocks.CHERRY_LEAVES, Blocks.WATER, Blocks.BEDROCK, Blocks.NETHERRACK,
                Blocks.END_STONE, Blocks.SNOW_BLOCK, Blocks.ICE, Blocks.PACKED_ICE,
                Blocks.GRAVEL, Blocks.DEEPSLATE, Blocks.COBBLESTONE, Blocks.OAK_PLANKS,
                Blocks.BRICKS, Blocks.SANDSTONE, Blocks.TERRACOTTA, Blocks.GLASS
        };
        for (Block block : probeBlocks) {
            BlockState state = block.defaultBlockState();
            queue.add(state);
            seenKeys.add(state.toString());
        }
        initialized = true;
    }

    /** Samples queued probe states (completing paletteVersion on tick 1) and drains on-demand lazy states. */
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
            dirty.set(true);
        }
        if (!complete) return;
        while (System.nanoTime() < deadline) {
            String key = lazyKeys.poll();
            if (key == null) break;
            if (textures.containsKey(key)) { pendingLazy.remove(key); continue; }
            BlockState state = parseStateKey(key);
            if (state == null) { pendingLazy.remove(key); continue; }
            TextureColor color = sample(state);
            pendingLazy.remove(key);
            if (color != null) {
                textures.put(key, color);
                dirty.set(true);
            }
        }
        if (lazyKeys.isEmpty() && spriteTotals.size() > 2048) {
            spriteTotals.clear();
        }
    }

    private static BlockState parseStateKey(String stateKey) {
        if (stateKey == null || !stateKey.startsWith("Block{")) return null;
        int end = stateKey.indexOf('}', 6);
        if (end <= 6) return null;
        Identifier id = Identifier.tryParse(stateKey.substring(6, end));
        if (id == null) return null;
        var blockOpt = BuiltInRegistries.BLOCK.getOptional(id);
        if (blockOpt.isEmpty()) return null;
        BlockState state = blockOpt.get().defaultBlockState();
        int open = stateKey.indexOf('[', end + 1);
        int close = open >= 0 ? stateKey.indexOf(']', open + 1) : -1;
        if (open >= 0 && close > open + 1) {
            var def = blockOpt.get().getStateDefinition();
            for (String entry : stateKey.substring(open + 1, close).split(",")) {
                int eq = entry.indexOf('=');
                if (eq <= 0) continue;
                Property<?> prop = def.getProperty(entry.substring(0, eq));
                if (prop != null) state = applyProperty(state, prop, entry.substring(eq + 1));
            }
        }
        return state;
    }

    private static <T extends Comparable<T>> BlockState applyProperty(BlockState state, Property<T> prop, String value) {
        return prop.getValue(value).map(v -> state.setValue(prop, v)).orElse(state);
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

    private TextureColor sample(BlockState state) {
        try {
            var model = Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(state);
            List<BlockStateModelPart> parts = new ArrayList<>();
            model.collectParts(BlockAndTintGetter.EMPTY, BlockPos.ZERO, state, RandomSource.create(0), parts);
            long[] red = new long[2], green = new long[2], blue = new long[2], alpha = new long[2];
            for (BlockStateModelPart part : parts) {
                List<BakedQuad> quads = new ArrayList<>(part.getQuads(Direction.UP));
                for (BakedQuad quad : part.getQuads(null)) if (quad.direction() == Direction.UP) quads.add(quad);
                accumulateQuads(quads, red, green, blue, alpha);
            }
            if (alpha[0] + alpha[1] == 0) {
                for (BlockStateModelPart part : parts) {
                    for (Direction dir : Direction.values()) accumulateQuads(part.getQuads(dir), red, green, blue, alpha);
                    accumulateQuads(part.getQuads(null), red, green, blue, alpha);
                }
            }
            if (alpha[0] + alpha[1] == 0) {
                var particle = model.particleMaterial();
                if (particle != null && particle.sprite() != null
                        && !particle.sprite().contents().name().equals(MissingTextureAtlasSprite.getLocation())) {
                    long[] totals = spriteTotals.computeIfAbsent(particle.sprite(), BlockColors::measureSprite);
                    red[0] += totals[0];
                    green[0] += totals[1];
                    blue[0] += totals[2];
                    alpha[0] += totals[3];
                }
            }
            if (alpha[1] > 0) {
                var mc = Minecraft.getInstance();
                if (mc != null && mc.getBlockColors() != null) {
                    var tintSource = mc.getBlockColors().getTintSource(state, 0);
                    if (tintSource != null) {
                        defaultTints.put(state.toString(), tintSource.color(state) & 0xffffff);
                    }
                }
            }
            return alpha[0] + alpha[1] > 0 ? new TextureColor(red, green, blue, alpha) : null;
        } catch (RuntimeException ignored) {
            return null; // Map-color fallback for unsupported custom models.
        }
    }

    private void accumulateQuads(List<BakedQuad> quads, long[] red, long[] green, long[] blue, long[] alpha) {
        for (BakedQuad quad : quads) {
            BakedQuad.MaterialInfo material = quad.materialInfo();
            TextureAtlasSprite sprite = material.sprite();
            if (sprite.contents().name().equals(MissingTextureAtlasSprite.getLocation())) continue;
            long[] totals = spriteTotals.computeIfAbsent(sprite, BlockColors::measureSprite);
            int t = material.isTinted() ? 1 : 0;
            red[t] += totals[0];
            green[t] += totals[1];
            blue[t] += totals[2];
            alpha[t] += totals[3];
        }
    }

    private static long[] measureSprite(TextureAtlasSprite sprite) {
        int width = sprite.contents().width(), height = sprite.contents().height();
        long r = 0, g = 0, b = 0, a = 0;
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            int pixel = sprite.getPixelARGB(0, x, y), pa = pixel >>> 24;
            a += pa;
            r += (long) (pixel >> 16 & 255) * pa;
            g += (long) (pixel >> 8 & 255) * pa;
            b += (long) (pixel & 255) * pa;
        }
        return new long[]{r, g, b, a};
    }

    static int biomeColor(String biome) {
        if (biome == null || biome.isEmpty()) return 0x6f8f62;
        String lower = biome.toLowerCase(java.util.Locale.ROOT);
        int colon = lower.indexOf(':');
        String path = colon >= 0 ? lower.substring(colon + 1) : lower;
        int base;
        if (lower.contains("deep_ocean") || lower.contains("deep_cold_ocean") || lower.contains("deep_lukewarm_ocean")) base = 0x1d4d82;
        else if (lower.contains("frozen_ocean") || lower.contains("deep_frozen_ocean")) base = 0x4b779f;
        else if (lower.contains("ocean")) base = 0x2c6ca8;
        else if (lower.contains("river")) base = 0x3b84b8;
        else if (lower.contains("beach") || lower.contains("shore")) base = 0xd8c993;
        else if (lower.contains("badlands") || lower.contains("mesa")) base = 0xc97b4c;
        else if (lower.contains("desert")) base = 0xdcc07a;
        else if (path.contains("ice_") || path.contains("_ice") || path.equals("ice") || path.contains("icy") || path.contains("frozen") || path.contains("glacier")) base = 0x9fc8ea;
        else if (lower.contains("snow") || lower.contains("grove") || lower.contains("peaks")) base = 0xd6e1e8;
        else if (lower.contains("cherry")) base = 0xd99bb3;
        else if (lower.contains("jungle") || lower.contains("bamboo")) base = 0x3b8034;
        else if (lower.contains("mangrove") || lower.contains("swamp")) base = 0x4c6848;
        else if (lower.contains("taiga") || lower.contains("spruce")) base = 0x486e54;
        else if (lower.contains("forest") || lower.contains("wood")) base = 0x4f8446;
        else if (lower.contains("savanna")) base = 0x9ea24f;
        else if (lower.contains("mushroom")) base = 0x8b6e7c;
        else if (lower.contains("nether") || lower.contains("crimson") || lower.contains("basalt") || lower.contains("soul")) base = 0x8c4438;
        else if (path.equals("end") || path.contains("the_end") || path.startsWith("end_") || path.endsWith("_end") || path.contains("void")) base = 0x7d7a98;
        else if (lower.contains("mountain") || lower.contains("cliff") || lower.contains("hill")) base = 0x7b8579;
        else base = 0x6ea052;
        int h = biome.hashCode();
        int dr = ((h & 31) - 16);
        int dg = (((h >>> 5) & 31) - 16);
        int db = (((h >>> 10) & 31) - 16);
        int r = Math.max(0, Math.min(255, ((base >> 16) & 255) + dr));
        int g = Math.max(0, Math.min(255, ((base >> 8) & 255) + dg));
        int b = Math.max(0, Math.min(255, (base & 255) + db));
        return (r << 16) | (g << 8) | b;
    }

    private int resolveBaseRgb(String block, String stateKey, int rawTint, int baseColor, int mapColor,
                               int waterDepth, int waterColor, String biome, int light, int heightY,
                               TerrainEngine.ViewRequest request, int minY, int maxY) {
        TextureColor texture = textures.get(stateKey);
        boolean textureStyle = "color".equals(request.mode())
                && !"map".equalsIgnoreCase(request.style())
                && !"vanilla".equalsIgnoreCase(request.style());
        if (texture == null && textureStyle && complete && stateKey != null && !stateKey.isEmpty()) {
            if (seenKeys.size() < MAX_LAZY_KEYS && seenKeys.add(stateKey)) {
                pendingLazy.add(stateKey);
                lazyKeys.offer(stateKey);
                lazyMisses.incrementAndGet();
                pendingHits.incrementAndGet();
            } else if (pendingLazy.contains(stateKey)) {
                pendingHits.incrementAndGet();
            }
        }
        int tint = rawTint;
        if (block.equals("minecraft:spruce_leaves")) tint = spruceLeafTint;
        else if (block.equals("minecraft:birch_leaves")) tint = birchLeafTint;
        else if (block.equals("minecraft:cherry_leaves") || block.equals("minecraft:azalea_leaves")
                || block.equals("minecraft:flowering_azalea_leaves") || block.equals("minecraft:pale_oak_leaves")) tint = 0xffffff;
        else if (tint == 0xffffff && stateKey != null) {
            Integer cachedTint = defaultTints.get(stateKey);
            if (cachedTint != null) tint = cachedTint;
        }
        int rgb = request.style().equalsIgnoreCase("map") || request.style().equalsIgnoreCase("vanilla")
                ? mapColor
                : texture == null ? baseColor : texture.color(tint);
        if (waterDepth > 0) rgb = blend(rgb, waterColor, 0.30 + 0.62 * (1.0 - Math.exp(-waterDepth * 0.065)));
        else if (waterDepth < 0) rgb = blend(rgb, waterColor, Math.min(.95, -waterDepth / 100.0));
        switch (request.mode()) {
            case "height" -> {
                int span = Math.max(1, maxY - minY);
                int v = Math.max(0, Math.min(255, (int) Math.round((heightY - minY) * 255.0 / span)));
                rgb = v << 16 | v << 8 | v;
            }
            case "biome" -> rgb = biomeColor(biome);
            case "light" -> { int v = light < 0 ? 80 : (light & 0x0f) * 17; rgb = v << 16 | v << 8 | v; }
            default -> { }
        }
        return rgb;
    }

    static int shade(int rgb, int delta, boolean water) {
        if (delta == 0) return rgb;
        if (water) return scale(rgb, 1.0 + Math.tanh(delta * 0.18) * 0.20);
        return delta > 0 ? scale(rgb, 1.0 + Math.tanh(delta * 0.30) * 0.25)
                : scale(rgb, 1.0 - Math.tanh(-delta * 0.32) * 0.34);
    }

    int surfaceRgb(MapColumn c, TerrainEngine.ViewRequest request) {
        return resolveBaseRgb(c.underwaterBlock(), c.stateKey(), c.tintColor(), c.baseColor(), c.mapColor(),
                c.waterDepth(), c.waterColor(), c.biome(), c.light(), c.height(), request, 0, 0);
    }

    /** Final ARGB for one column without applying ambient/block lighting (for relightable caches). */
    int colorUnlit(MapColumn c, int layer, int layerHeight, TerrainEngine.ViewRequest request, Neighbors neighbors) {
        return colorUnlit(c, layer, layerHeight, request, neighbors, -64, 320);
    }

    int colorUnlit(MapColumn c, int layer, int layerHeight, TerrainEngine.ViewRequest request, Neighbors neighbors, int minY, int maxY) {
        int rgb = resolveBaseRgb(c.underwaterBlock(), c.stateKey(), c.tintColor(), c.baseColor(), c.mapColor(),
                c.waterDepth(), c.waterColor(), c.biome(), c.light(), c.height(), request, minY, maxY);
        if (layer >= 0 && request.mode().equals("color")) {
            double depthFactor;
            if (c.caveDepth() <= layerHeight) {
                double ratio = Math.min(1.0, Math.max(0.0, c.caveDepth() / (double) Math.max(1, layerHeight)));
                depthFactor = Math.max(0.42, 1.0 - 0.58 * Math.pow(ratio, 0.85));
                if (ratio > 0.2) rgb = blend(rgb, 0x1b2638, (ratio - 0.2) * 0.22);
            } else {
                double extra = Math.min(1.0, (c.caveDepth() - layerHeight) / (double) ColumnScanner.MAX_CAVE_FLOOR_SCAN);
                depthFactor = 0.42 - extra * 0.16;
                rgb = blend(rgb, 0x1b2638, 0.176 + extra * 0.10);
            }
            rgb = scale(rgb, depthFactor);
        }
        if (request.unlitOverlay() && layer >= 0 && c.light() >= 0 && (c.light() & 0x0f) == 0 && Math.floorMod(c.x() + c.z(), 6) < 2) rgb = scale(rgb, .55);
        boolean shade = request.shading() && request.mode().equals("color");
        if (shade || request.contours()) {
            MapColumn north = neighbors.at(c.x(), c.z() - 1), west = neighbors.at(c.x() - 1, c.z());
            if (shade) {
                if (c.waterDepth() > 0) {
                    int bed = c.height() - c.waterDepth();
                    int nBed = north == null ? bed : (north.waterDepth() > 0 ? north.height() - north.waterDepth() : north.height());
                    int wBed = west == null ? bed : (west.waterDepth() > 0 ? west.height() - west.waterDepth() : west.height());
                    rgb = shade(rgb, (bed - nBed) + (bed - wBed), true);
                } else {
                    int delta = (north == null ? 0 : c.height() - north.height()) + (west == null ? 0 : c.height() - west.height());
                    rgb = shade(rgb, delta, false);
                }
            }
            if (request.contours()) {
                boolean major = crosses(c, north, 64) || crosses(c, west, 64);
                boolean minor = crosses(c, north, 16) || crosses(c, west, 16);
                if (major || minor) rgb = scale(rgb, major ? .42 : .7);
            }
        }
        return 0xff000000 | rgb;
    }

    /** Final ARGB for one column in the requested view. {@code layer < 0} is the surface. */
    int color(MapColumn c, int layer, int layerHeight, TerrainEngine.ViewRequest request, Neighbors neighbors) {
        return color(c, layer, layerHeight, request, neighbors, -64, 320);
    }

    int color(MapColumn c, int layer, int layerHeight, TerrainEngine.ViewRequest request, Neighbors neighbors, int minY, int maxY) {
        int argb = colorUnlit(c, layer, layerHeight, request, neighbors, minY, maxY);
        if (request.mode().equals("color") && request.lightingLevel() >= 0) {
            return 0xff000000 | applyLighting(argb & 0xffffff, c.light(), layer, request.lightingLevel());
        }
        return argb;
    }

    /** Final ARGB for a lower vertical span within a surface column. */
    int colorSpan(MapColumn c, MapColumn.Span span, boolean underOverhang, int layer, int layerHeight, TerrainEngine.ViewRequest request) {
        return colorSpan(c, span, underOverhang, layer, layerHeight, request, -64, 320);
    }

    int colorSpan(MapColumn c, MapColumn.Span span, boolean underOverhang, int layer, int layerHeight, TerrainEngine.ViewRequest request, int minY, int maxY) {
        int rgb = resolveBaseRgb(span.block(), span.stateKey(), span.tintColor(), span.baseColor(), span.mapColor(),
                span.waterDepth(), span.waterColor(), c.biome(), c.light(), span.topY(), request, minY, maxY);
        if (underOverhang && request.mode().equals("color")) {
            rgb = scale(rgb, 0.85);
        }
        if (request.mode().equals("color") && request.lightingLevel() >= 0) {
            rgb = applyLighting(rgb, c.light(), layer, request.lightingLevel());
        }
        return 0xff000000 | (rgb & 0xffffff);
    }

    private static int applyLightingLut(int rgb, int lb, boolean surface, int levelBase) {
        int f = surface ? RELIGHT_SCALE_LUT[levelBase + lb] : RELIGHT_SCALE_CAVE[lb];
        int r = Math.min(255, ((rgb >> 16 & 255) * f) >> 8);
        int g = Math.min(255, ((rgb >> 8 & 255) * f) >> 8);
        int b = Math.min(255, ((rgb & 255) * f) >> 8);
        int w = surface ? RELIGHT_WARM_LUT[levelBase + lb] : RELIGHT_WARM_CAVE[lb];
        if (w != 0) {
            int iw = 256 - w;
            r = (r * iw + WARM_R * w) >> 8;
            g = (g * iw + WARM_G * w) >> 8;
            b = (b * iw + WARM_B * w) >> 8;
        }
        return (r << 16) | (g << 8) | b;
    }

    static int applyLighting(int rgb, int rawLight, int layer, int lightingLevel) {
        boolean surface = layer < 0;
        int lb = MapColumn.packLightByte(rawLight, surface) & 0xff;
        int levelBase = Math.max(0, Math.min(15, lightingLevel)) * 256;
        return applyLightingLut(rgb, lb, surface, levelBase);
    }

    /** Fast 256-entry integer LUT relighting for cached unlit base pixels + packed lightMap bytes. */
    public static int[] relightPixels(int[] basePixels, byte[] lightMap, boolean surface, int lightingLevel) {
        if (basePixels.length == 0 || lightMap == null || lightMap.length != basePixels.length) return basePixels;
        int levelBase = Math.max(0, Math.min(15, lightingLevel)) * 256;
        int[] out = new int[basePixels.length];
        for (int i = 0; i < basePixels.length; i++) {
            int p = basePixels[i];
            int a = p & 0xff000000;
            if (a == 0) continue;
            out[i] = a | applyLightingLut(p, lightMap[i] & 0xff, surface, levelBase);
        }
        return out;
    }

    /** Downsamples one {@code size x size} child tile (and optional packed lightMap) into one quadrant of a parent tile. */
    public static boolean downsampleQuadrant(int[] srcPx, byte[] srcLight, int[] dstPx, byte[] dstLight,
                                             int size, int dstBaseX, int dstBaseY, boolean opaque) {
        int half = size / 2;
        boolean copyLights = dstLight != null && srcLight != null && srcLight.length == size * size;
        boolean any = false;
        for (int y = 0; y < half; y++) {
            int dstRow = (dstBaseY + y) * size + dstBaseX;
            int r0 = (y * 2) * size, r1 = r0 + size;
            for (int x = 0; x < half; x++) {
                int sx = x * 2;
                int p0 = srcPx[r0 + sx], p1 = srcPx[r0 + sx + 1];
                int p2 = srcPx[r1 + sx], p3 = srcPx[r1 + sx + 1];
                int a0 = p0 >>> 24, a1 = p1 >>> 24, a2 = p2 >>> 24, a3 = p3 >>> 24;
                int sumA = a0 + a1 + a2 + a3;
                if (sumA == 0) continue;
                int r = ((p0 >> 16 & 255) * a0 + (p1 >> 16 & 255) * a1 + (p2 >> 16 & 255) * a2 + (p3 >> 16 & 255) * a3 + sumA / 2) / sumA;
                int g = ((p0 >> 8 & 255) * a0 + (p1 >> 8 & 255) * a1 + (p2 >> 8 & 255) * a2 + (p3 >> 8 & 255) * a3 + sumA / 2) / sumA;
                int b = ((p0 & 255) * a0 + (p1 & 255) * a1 + (p2 & 255) * a2 + (p3 & 255) * a3 + sumA / 2) / sumA;
                int alpha = opaque ? 255 : Math.max(1, (sumA + 2) / 4);
                dstPx[dstRow + x] = (alpha << 24) | (r << 16) | (g << 8) | b;
                if (copyLights) {
                    int skySum = 0, popCount = 0, maxBlock = 0;
                    if (a0 != 0) { int lb = srcLight[r0 + sx] & 0xff; skySum += lb >>> 4; maxBlock = Math.max(maxBlock, lb & 0x0f); popCount++; }
                    if (a1 != 0) { int lb = srcLight[r0 + sx + 1] & 0xff; skySum += lb >>> 4; maxBlock = Math.max(maxBlock, lb & 0x0f); popCount++; }
                    if (a2 != 0) { int lb = srcLight[r1 + sx] & 0xff; skySum += lb >>> 4; maxBlock = Math.max(maxBlock, lb & 0x0f); popCount++; }
                    if (a3 != 0) { int lb = srcLight[r1 + sx + 1] & 0xff; skySum += lb >>> 4; maxBlock = Math.max(maxBlock, lb & 0x0f); popCount++; }
                    dstLight[dstRow + x] = (byte) ((((skySum + popCount / 2) / popCount) << 4) | maxBlock);
                }
                any = true;
            }
        }
        return any;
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
