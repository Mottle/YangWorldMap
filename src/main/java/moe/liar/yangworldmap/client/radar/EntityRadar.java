package moe.liar.yangworldmap.client.radar;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import moe.liar.yangworldmap.client.RadarContact;
import moe.liar.yangworldmap.config.MapSettings;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.player.Player;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Transient client-thread snapshots. Call tick on every client tick; never persist contacts. */
public final class EntityRadar {
    private static final Set<String> CATEGORIES = Set.of("player", "hostile", "friendly", "villager", "pet", "item", "other");
    private static final int MAX_CONTACTS = 512;
    private static final int SNAPSHOT_TICKS = 2;
    private List<RadarContact> contacts = List.of();
    private Map<String, RadarContact> previous = Map.of();
    private Map<String, Entity> tracked = Map.of();
    private ClientLevel snapshotLevel;
    private String snapshotInstance;
    private String selectedTarget;
    private record RulesKey(ClientLevel level, MapSettings settings, String instance, int layer, boolean cave, long settingsRevision) {}
    private RulesKey cachedRulesKey;
    private Rules cachedRules;
    private int age = SNAPSHOT_TICKS;

    /** Optional selected/tracked entity UUID; it survives {@link #clear()}, callers clear it when selection ends. */
    public void setSelectedTarget(String id) { selectedTarget = id; }

    public void tick(ClientLevel level, LocalPlayer player, MapSettings settings, String instance, int layer, boolean cave) {
        if (level == null || player == null || player.level() != level || settings == null) { clear(); return; }
        if (snapshotLevel != level || !Objects.equals(snapshotInstance, instance)) {
            clear();
            snapshotLevel = level;
            snapshotInstance = instance;
        }
        String dimension = level.dimension().identifier().toString();
        if (!settings.bool("radar.enabled", instance, dimension)) { clear(); return; }
        long rev = settings.revision();
        RulesKey key = new RulesKey(level, settings, instance, layer, cave, rev);
        Rules rules;
        if (key.equals(cachedRulesKey)) {
            rules = cachedRules;
        } else {
            rules = new Rules(level, settings, instance, dimension, layer, cave);
            cachedRulesKey = key;
            cachedRules = rules;
        }

        // Validate the actual currently tracked entity every tick, including between scans.
        // Entity IDs may be reused, so both object identity and UUID must match.
        List<RadarContact> valid = new ArrayList<>(contacts.size());
        Map<String, Entity> stillTracked = new HashMap<>();
        Map<String, RadarContact> validPrevious = new HashMap<>();
        for (RadarContact contact : contacts) {
            Entity entity = tracked.get(contact.id());
            if (entity == null || level.getEntity(entity.getId()) != entity
                    || !entity.getUUID().toString().equals(contact.id())) continue;
            RadarContact refreshed = rules.contact(entity, player);
            if (refreshed == null) continue;
            // Keep sampled positions, but apply policy, name and category changes immediately.
            valid.add(new RadarContact(contact.id(), refreshed.name(), refreshed.type(), refreshed.category(),
                    contact.x(), contact.y(), contact.z(), rules.facing ? contact.yaw() : Float.NaN, refreshed.color()));
            stillTracked.put(contact.id(), entity);
            RadarContact prior = previous.get(contact.id());
            if (prior != null) validPrevious.put(contact.id(), new RadarContact(contact.id(), refreshed.name(),
                    refreshed.type(), refreshed.category(), prior.x(), prior.y(), prior.z(),
                    rules.facing ? prior.yaw() : Float.NaN, refreshed.color()));
        }
        contacts = List.copyOf(valid);
        tracked = stillTracked;
        previous = validPrevious;
        if (++age < SNAPSHOT_TICKS) return;

        Map<String, RadarContact> old = new HashMap<>();
        for (RadarContact contact : contacts) old.put(contact.id(), contact);
        // A bounded heap retains the highest priority candidates regardless of iteration order.
        Comparator<Candidate> order = Comparator.comparingInt(Candidate::priority)
                .thenComparingDouble(Candidate::distanceSquared).thenComparing(c -> c.contact().id());
        java.util.PriorityQueue<Candidate> best = new java.util.PriorityQueue<>(MAX_CONTACTS, order.reversed());
        for (Entity entity : level.entitiesForRendering()) {
            RadarContact contact = rules.contact(entity, player);
            if (contact == null) continue;
            double dx = entity.getX() - player.getX(), dz = entity.getZ() - player.getZ();
            int priority = Objects.equals(selectedTarget, contact.id()) ? 0 : entity instanceof Player ? 1 : 2;
            Candidate candidate = new Candidate(entity, contact, priority, dx * dx + dz * dz);
            if (best.size() < MAX_CONTACTS) best.add(candidate);
            else if (order.compare(candidate, best.peek()) < 0) { best.poll(); best.add(candidate); }
        }
        List<Candidate> sorted = new ArrayList<>(best);
        sorted.sort(order);
        List<RadarContact> next = new ArrayList<>(sorted.size());
        Map<String, Entity> nextTracked = new HashMap<>();
        Map<String, RadarContact> nextPrevious = new HashMap<>();
        for (Candidate candidate : sorted) {
            RadarContact contact = candidate.contact();
            next.add(contact);
            nextTracked.put(contact.id(), candidate.entity());
            RadarContact prior = old.get(contact.id());
            if (prior != null && stillTracked.get(contact.id()) == candidate.entity()) nextPrevious.put(contact.id(), prior);
        }
        contacts = List.copyOf(next);
        tracked = nextTracked;
        previous = nextPrevious;
        age = 0;
    }

    /** Latest complete snapshot, retained for existing callers. */
    public List<RadarContact> contacts() { return contacts; }

    /** Currently tracked live entity for {@code id}, or {@code null} if stale/removed. */
    public Entity trackedEntity(String id) {
        if (id == null || snapshotLevel == null) return null;
        Entity entity = tracked.get(id);
        if (entity == null || entity.isRemoved() || !entity.isAlive()
                || entity.level() != snapshotLevel || snapshotLevel.getEntity(entity.getId()) != entity) {
            return null;
        }
        return entity;
    }

    /** Interpolate tracked entities in phase with Minecraft's render tick, falling back to snapshot interpolation. */
    public List<RadarContact> contacts(float partialTick) {
        float partial = Float.isFinite(partialTick) ? Math.max(0, Math.min(1, partialTick)) : 0;
        List<RadarContact> result = new ArrayList<>(contacts.size());
        for (RadarContact current : contacts) {
            Entity entity = tracked.get(current.id());
            if (entity != null && !entity.isRemoved() && entity.isAlive()
                    && entity.level() == snapshotLevel && snapshotLevel.getEntity(entity.getId()) == entity) {
                var pos = entity.getPosition(partial);
                float yaw = current.hasFacing() ? entity.getViewYRot(partial) : Float.NaN;
                result.add(new RadarContact(current.id(), current.name(), current.type(), current.category(),
                        pos.x, pos.y, pos.z, yaw, current.color()));
                continue;
            }
            RadarContact prior = previous.get(current.id());
            result.add(prior == null ? current : current.interpolateFrom(prior, Math.min(1, (age + partial) / SNAPSHOT_TICKS)));
        }
        return List.copyOf(result);
    }

    public void clear() {
        contacts = List.of(); previous = Map.of(); tracked = Map.of();
        // The selected target belongs to the caller (MapClient); a level change or a disabled radar keeps it.
        snapshotLevel = null; snapshotInstance = null; cachedRulesKey = null; cachedRules = null; age = SNAPSHOT_TICKS;
    }

    private record Candidate(Entity entity, RadarContact contact, int priority, double distanceSquared) {}

    private static final class Rules {
        final ClientLevel level;
        final String mode;
        final int layer, layerHeight, vertical;
        final boolean cave, facing, names, playerNames;
        final boolean showInvisible, showOthers, showSneaking, playerShowSneaking, showSpectators;
        final double range;
        final JsonObject overrides;
        final Map<String, Boolean> categories = new HashMap<>();
        final Map<String, Boolean> serverDenials = new HashMap<>();

        Rules(ClientLevel level, MapSettings settings, String instance, String dimension, int layer, boolean cave) {
            this.level = level; this.layer = layer; this.cave = cave;
            range = settings.integer("radar.horizontalRange", instance, dimension);
            vertical = settings.integer("radar.verticalRange", instance, dimension);
            layerHeight = Math.max(1, settings.integer("cave.layerHeight", instance, dimension));
            mode = settings.text("radar.heightMode", instance, dimension);
            overrides = overrides(settings.text("radar.entityOverrides", instance, dimension));
            facing = settings.bool("radar.showFacing", instance, dimension);
            names = settings.bool("radar.showNames", instance, dimension);
            playerNames = settings.bool("player.showNames", instance, dimension);
            showInvisible = settings.bool("radar.showInvisible", instance, dimension);
            showOthers = settings.bool("player.showOthers", instance, dimension);
            showSneaking = settings.bool("radar.showSneaking", instance, dimension);
            playerShowSneaking = settings.bool("player.showSneaking", instance, dimension);
            showSpectators = settings.bool("radar.showSpectators", instance, dimension);
            for (String category : CATEGORIES) {
                var effective = settings.effective("radar.category." + category, instance, dimension);
                categories.put(category, Boolean.TRUE.equals(effective.value()));
                serverDenials.put(category, (effective.locked() && Boolean.FALSE.equals(effective.value()))
                        || (!effective.allowed().isEmpty() && !effective.allowed().contains(Boolean.TRUE)));
            }
        }

        RadarContact contact(Entity entity, LocalPlayer player) {
            if (entity == player || entity.level() != level || entity.isRemoved() || !entity.isAlive()) return null;
            double dx = entity.getX() - player.getX(), dz = entity.getZ() - player.getZ();
            if (dx * dx + dz * dz > range * range) return null;
            if ("range".equals(mode) && Math.abs(entity.getY() - player.getY()) > vertical) return null;
            int entityLayer = (int) Math.floor((entity.getY() - level.getMinY()) / layerHeight);
            if ("layer".equals(mode) && entityLayer != (int) Math.floor((player.getY() - level.getMinY()) / layerHeight)) return null;
            if (cave && (layer < 0 || entityLayer != layer)) return null;
            String original = category(entity);
            if (serverDenials.get(original)) return null;
            if (entity.isInvisible() && !showInvisible) return null;
            if (entity instanceof Player) {
                if (!showOthers) return null;
                if ((entity.isShiftKeyDown() || entity.isCrouching()) && (!showSneaking || !playerShowSneaking)) return null;
                if (entity.isSpectator() && !showSpectators) return null;
            }
            String type = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
            String category = original;
            JsonElement override = overrides.get(type);
            if (override != null && override.isJsonPrimitive()) {
                var primitive = override.getAsJsonPrimitive();
                if (primitive.isBoolean() && !primitive.getAsBoolean()) return null;
                if (primitive.isString()) {
                    String value = primitive.getAsString().toLowerCase(Locale.ROOT);
                    if (CATEGORIES.contains(value)) category = value;
                    else if ("false".equals(value) || "off".equals(value)) return null;
                }
            }
            if (!categories.get(category)) return null;
            String name = names && (!(entity instanceof Player) || playerNames) ? entity.getDisplayName().getString() : "";
            return new RadarContact(entity.getUUID().toString(), name, type, category,
                    entity.getX(), entity.getY(), entity.getZ(), facing ? entity.getYRot() : Float.NaN, color(category));
        }
    }

    private static String category(Entity entity) {
        if (entity instanceof Player) return "player";
        if (entity instanceof TamableAnimal tame && tame.isTame()) return "pet";
        if (entity instanceof AbstractVillager) return "villager";
        if (entity instanceof ItemEntity) return "item";
        MobCategory category = entity.getType().getCategory();
        if (category == MobCategory.MONSTER) return "hostile";
        if (category != MobCategory.MISC) return "friendly";
        return "other";
    }
    private static int color(String category) {
        return switch (category) {
            case "player" -> 0xff55aaff; case "hostile" -> 0xffff5555;
            case "friendly" -> 0xff55dd77; case "villager" -> 0xffffcc55;
            case "pet" -> 0xff55eeee; case "item" -> 0xffeeeeee; default -> 0xffaaaaaa;
        };
    }
    /** JSON object: registry ID -> boolean visibility or category name. */
    /** The override JSON rarely changes; parse it only when the setting text does. Client thread only. */
    private static String overridesText;
    private static JsonObject overridesParsed = new JsonObject();
    private static JsonObject overrides(String text) {
        if (!Objects.equals(text, overridesText)) { overridesParsed = parseOverrides(text); overridesText = text; }
        return overridesParsed;
    }
    private static JsonObject parseOverrides(String text) {
        if (text == null || text.isBlank()) return new JsonObject();
        try { JsonElement e = JsonParser.parseString(text); return e.isJsonObject() ? e.getAsJsonObject() : new JsonObject(); }
        catch (RuntimeException ignored) { return new JsonObject(); }
    }
}
