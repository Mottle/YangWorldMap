package moe.liar.yangworldmap.client.render;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.RenderLivingEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Resolves live entity textures and front-facing head UV rectangles directly from
 * Minecraft's registered {@link LivingEntityRenderer} models using public APIs only.
 */
public final class EntityIconResolver {
    public record UvRect(float u0, float v0, float u1, float v1) {}

    public record HeadUvs(UvRect face, UvRect overlay) {}

    public record EntityIcon(Identifier texture, UvRect face, UvRect overlay) {}

    private record CachedEntityIcon(EntityIcon icon, int tick, boolean baby) {}

    static final UvRect PLAYER_FACE_UV = new UvRect(8f / 64f, 8f / 64f, 16f / 64f, 16f / 64f);
    static final UvRect PLAYER_HAT_UV = new UvRect(40f / 64f, 8f / 64f, 48f / 64f, 16f / 64f);

    private static final HeadUvs NONE = new HeadUvs(null, null);
    private static final int MAX_TEXTURE_CACHE = 2048;
    private static final int MAX_MODEL_CACHE = 512;
    private static final int MAX_ENTITY_CACHE = 1024;
    private static final int ENTITY_CACHE_TTL_TICKS = 20;
    private static final int MAX_RESOLVES_PER_FRAME = 6;
    private static int resolvesThisFrame;

    private static final Set<String> HEAD_NAMES = Set.of(
            "head", "real_head", "head_parts", "head0", "center_head", "face", "skull"
    );

    private static final Set<String> SKIP_TOKENS = Set.of(
            "ear", "ears", "horn", "horns", "nose", "snout", "beak", "jaw", "mouth", "tongue",
            "mane", "comb", "wattle", "gill", "gills", "tendril", "whisker", "whiskers", "antler", "antlers",
            "rim", "goggles", "leg", "legs", "arm", "arms", "wing", "wings", "tail", "fin", "fins",
            "foot", "feet", "hand", "hands", "chest", "saddle", "harness", "rein", "reins",
            "stirrup", "stirrups", "tentacle", "tentacles", "rod", "rods", "mushroom", "mushrooms",
            "ribcage", "wind", "lid", "paddle", "eye", "eyes", "stinger"
    );

    private static final Map<Identifier, HeadUvs> TEXTURE_UVS = new HashMap<>();
    private static final Map<EntityModel<?>, HeadUvs> MODEL_UVS = new IdentityHashMap<>();
    private static final Map<LivingEntityRenderer<?, ?, ?>, Boolean> LAST_RENDERER_BABY = new IdentityHashMap<>();
    private static final Map<Entity, CachedEntityIcon> ENTITY_CACHE = new IdentityHashMap<>();
    private static Level cachedLevel;

    private EntityIconResolver() {}

    public static void register(IEventBus bus) {
        bus.addListener((RenderFrameEvent.Pre e) -> beginFrame());
        bus.addListener(EntityIconResolver::onRenderLivingPre);
    }

    public static void beginFrame() {
        resolvesThisFrame = 0;
    }

    public static void clearEntityCache() {
        ENTITY_CACHE.clear();
        cachedLevel = null;
        resolvesThisFrame = 0;
    }

    public static void clearCache() {
        TEXTURE_UVS.clear();
        MODEL_UVS.clear();
        LAST_RENDERER_BABY.clear();
        clearEntityCache();
    }

    private static void onRenderLivingPre(RenderLivingEvent.Pre<?, ?, ?> event) {
        LivingEntityRenderer<?, ?, ?> renderer = event.getRenderer();
        LivingEntityRenderState state = event.getRenderState();
        if (renderer == null || state == null) return;
        LAST_RENDERER_BABY.put(renderer, state.isBaby);
        try {
            Identifier texture = textureLocation(renderer, state);
            if (isValidTexture(texture) && !TEXTURE_UVS.containsKey(texture)) {
                cacheTexture(texture, headUvsForModel(renderer.getModel()));
            }
        } catch (RuntimeException ignored) { }
    }

    public static EntityIcon resolve(Entity entity) {
        if (entity == null) return null;
        if (entity instanceof AbstractClientPlayer player) {
            try {
                Identifier skin = player.getSkin().body().texturePath();
                return skin == null ? null : new EntityIcon(skin, PLAYER_FACE_UV, PLAYER_HAT_UV);
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        if (!(entity instanceof LivingEntity living)) return null;
        Level level = living.level();
        if (level != cachedLevel) {
            ENTITY_CACHE.clear();
            cachedLevel = level;
        }
        boolean baby = living.isBaby();
        int tick = living.tickCount;
        int ttl = ENTITY_CACHE_TTL_TICKS + (living.getId() & 15);
        CachedEntityIcon cached = ENTITY_CACHE.get(living);
        if (cached != null && cached.baby == baby && tick - cached.tick >= 0 && tick - cached.tick < ttl) {
            return cached.icon;
        }
        if (resolvesThisFrame >= MAX_RESOLVES_PER_FRAME) {
            return cached != null ? cached.icon : null;
        }
        resolvesThisFrame++;
        EntityIcon resolved = resolveLiving(living);
        if (ENTITY_CACHE.size() > MAX_ENTITY_CACHE) ENTITY_CACHE.clear();
        ENTITY_CACHE.put(living, new CachedEntityIcon(resolved, tick, baby));
        return resolved;
    }

    private static EntityIcon resolveLiving(LivingEntity living) {
        try {
            EntityRenderer<?, ?> raw = Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(living);
            if (!(raw instanceof LivingEntityRenderer<?, ?, ?> renderer)) return null;
            LivingEntityRenderState state = renderer.createRenderState();
            if (state == null) return null;
            extractRenderState(renderer, living, state);
            Identifier texture = textureLocation(renderer, state);
            if (!isValidTexture(texture)) return null;
            HeadUvs uvs = TEXTURE_UVS.get(texture);
            if (uvs == null) {
                boolean rendererIsBaby = Boolean.TRUE.equals(LAST_RENDERER_BABY.get(renderer));
                if (state.isBaby == rendererIsBaby) {
                    uvs = headUvsForModel(renderer.getModel());
                    cacheTexture(texture, uvs);
                } else if (state.isBaby) {
                    state.isBaby = false;
                    Identifier adultTex = textureLocation(renderer, state);
                    if (isValidTexture(adultTex)) {
                        uvs = TEXTURE_UVS.get(adultTex);
                        if (uvs == null) {
                            uvs = headUvsForModel(renderer.getModel());
                            cacheTexture(adultTex, uvs);
                        }
                        texture = adultTex;
                    }
                }
            }
            if (uvs == null || uvs.face() == null) return null;
            return new EntityIcon(texture, uvs.face(), uvs.overlay());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static boolean isValidTexture(Identifier texture) {
        return texture != null && !texture.equals(MissingTextureAtlasSprite.getLocation());
    }

    private static void cacheTexture(Identifier texture, HeadUvs uvs) {
        if (TEXTURE_UVS.size() > MAX_TEXTURE_CACHE) TEXTURE_UVS.clear();
        TEXTURE_UVS.put(texture, uvs == null ? NONE : uvs);
    }

    private static HeadUvs headUvsForModel(EntityModel<?> model) {
        if (model == null) return NONE;
        HeadUvs cached = MODEL_UVS.get(model);
        if (cached != null) return cached;
        if (MODEL_UVS.size() > MAX_MODEL_CACHE) MODEL_UVS.clear();
        HeadUvs extracted = NONE;
        try {
            ModelPart root = model.root();
            if (root != null) extracted = extractHeadUvs(root);
        } catch (RuntimeException ignored) { }
        MODEL_UVS.put(model, extracted);
        return extracted;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void extractRenderState(LivingEntityRenderer<?, ?, ?> renderer,
                                           LivingEntity entity,
                                           LivingEntityRenderState state) {
        ((LivingEntityRenderer) renderer).extractRenderState(entity, state, 0f);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Identifier textureLocation(LivingEntityRenderer<?, ?, ?> renderer,
                                              LivingEntityRenderState state) {
        return ((LivingEntityRenderer) renderer).getTextureLocation(state);
    }

    private record Candidate(UvRect uv, float width, float height, float area, int tier) {}

    /** Pure extraction of the primary front-face UV (and matching hat overlay UV, if any) from a model part tree. */
    static HeadUvs extractHeadUvs(ModelPart root) {
        if (root == null) return NONE;
        Candidate[] best = new Candidate[1];
        List<Candidate> overlays = new ArrayList<>();
        root.visit(new PoseStack(), (pose, path, index, cube) -> {
            if (cube.polygons.length == 0) return;
            float width = Math.abs(cube.maxX - cube.minX);
            float height = Math.abs(cube.maxY - cube.minY);
            float area = width * height;
            if (!(area > 0f)) return;
            UvRect uv = extractFrontFaceUv(cube.polygons);
            if (uv == null) return;
            String leaf = leafSegment(path);
            if ("hat".equals(leaf) || "head_overlay".equals(leaf) || "head_outer".equals(leaf)) {
                overlays.add(new Candidate(uv, width, height, area, 0));
                return;
            }
            if (hasSkippedToken(leaf)) return;
            int tier = partTier(path, leaf);
            Candidate prev = best[0];
            if (prev == null || tier < prev.tier || (tier == prev.tier && area > prev.area)) {
                best[0] = new Candidate(uv, width, height, area, tier);
            }
        });
        Candidate chosen = best[0];
        if (chosen == null) return NONE;
        UvRect overlay = null;
        for (Candidate hat : overlays) {
            if (Math.abs(hat.width - chosen.width) <= 2.5f
                    && Math.abs(hat.height - chosen.height) <= 2.5f
                    && !hat.uv.equals(chosen.uv)) {
                overlay = hat.uv;
                break;
            }
        }
        return new HeadUvs(chosen.uv, overlay);
    }

    private static String leafSegment(String path) {
        if (path == null || path.isEmpty()) return "";
        int end = path.length();
        while (end > 0 && path.charAt(end - 1) == '/') end--;
        if (end == 0) return "";
        int slash = path.lastIndexOf('/', end - 1);
        return path.substring(slash + 1, end).toLowerCase(Locale.ROOT);
    }

    private static boolean hasSkippedToken(String leaf) {
        int start = 0;
        int len = leaf.length();
        while (start < len) {
            int sep = leaf.indexOf('_', start);
            int end = sep < 0 ? len : sep;
            if (end > start && SKIP_TOKENS.contains(leaf.substring(start, end))) return true;
            start = end + 1;
        }
        return false;
    }

    private static boolean hasHeadAncestor(String path) {
        if (path == null || path.isEmpty()) return false;
        int start = 0;
        int len = path.length();
        while (start < len) {
            int sep = path.indexOf('/', start);
            int end = sep < 0 ? len : sep;
            if (end > start && HEAD_NAMES.contains(path.substring(start, end).toLowerCase(Locale.ROOT))) return true;
            start = end + 1;
        }
        return false;
    }

    private static int partTier(String path, String leaf) {
        if (HEAD_NAMES.contains(leaf)) return 0;
        if (leaf.contains("head") || leaf.contains("face") || leaf.contains("skull") || hasHeadAncestor(path)) return 1;
        if ("cube".equals(leaf) || "inside_cube".equals(leaf) || "inner_body".equals(leaf)) return 2;
        if ("body".equals(leaf) || "upper_body".equals(leaf)
                || "segment0".equals(leaf) || "segment2".equals(leaf) || leaf.isEmpty()) return 3;
        return 4;
    }

    private static UvRect extractFrontFaceUv(ModelPart.Polygon[] polygons) {
        UvRect backFallback = null;
        UvRect anyFallback = null;
        for (ModelPart.Polygon poly : polygons) {
            if (poly == null || poly.vertices().length < 3) continue;
            UvRect uv = polygonUvRect(poly);
            if (uv == null) continue;
            float nz = poly.normal().z();
            if (nz < -0.5f) return uv;
            if (nz > 0.5f && backFallback == null) backFallback = uv;
            if (anyFallback == null) anyFallback = uv;
        }
        return backFallback != null ? backFallback : anyFallback;
    }

    private static UvRect polygonUvRect(ModelPart.Polygon poly) {
        float minU = Float.POSITIVE_INFINITY, minV = Float.POSITIVE_INFINITY;
        float maxU = Float.NEGATIVE_INFINITY, maxV = Float.NEGATIVE_INFINITY;
        for (ModelPart.Vertex v : poly.vertices()) {
            if (v.u() < minU) minU = v.u();
            if (v.u() > maxU) maxU = v.u();
            if (v.v() < minV) minV = v.v();
            if (v.v() > maxV) maxV = v.v();
        }
        if (!Float.isFinite(minU) || !(maxU > minU && maxV > minV)) return null;
        return new UvRect(minU, minV, maxU, maxV);
    }
}
