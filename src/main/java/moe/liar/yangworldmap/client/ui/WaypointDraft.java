package moe.liar.yangworldmap.client.ui;

import moe.liar.yangworldmap.core.Waypoint;
import java.util.Objects;
import java.util.Set;

/** A detached edit buffer. A failed validation never mutates the stored point. */
public final class WaypointDraft {
    public static final class ValidationException extends IllegalArgumentException {
        private final String displayKey;
        private final Object[] args;
        ValidationException(String key) { super(key); this.displayKey = key; this.args = new Object[0]; }
        ValidationException(String key, Throwable cause) { super(key, cause); this.displayKey = key; this.args = new Object[0]; }
        ValidationException(String key, String displayKey, Object... args) { super(key); this.displayKey = displayKey; this.args = args; }
        ValidationException(String key, String displayKey, Throwable cause, Object... args) { super(key, cause); this.displayKey = displayKey; this.args = args; }

        net.minecraft.network.chat.Component toComponent() {
            Object[] resolved = new Object[args.length];
            for (int i = 0; i < args.length; i++) {
                resolved[i] = args[i] instanceof String s && s.startsWith("yangworldmap.")
                        ? net.minecraft.network.chat.Component.translatable(s)
                        : args[i];
            }
            return net.minecraft.network.chat.Component.translatable(displayKey, resolved);
        }
    }
    private static final Set<String> TYPES = Set.of("normal", "temporary", "death", "portal");
    private static final Set<String> Y_SOURCES = Set.of("manual", "player", "map", "unknown");
    private final Waypoint original;
    public String name, x, y, z, dimension, color, icon, group, note, type, ySource, layer;
    public String newGroup = "";
    public boolean enabled, globalVisible, minimapVisible, worldVisible, beam, processed;

    public WaypointDraft(Waypoint point) {
        original = copy(Objects.requireNonNull(point));
        name = point.name; x = format(point.x); z = format(point.z);
        y = point.y == null ? "" : format(point.y);
        dimension = point.dimension; color = String.format("%06X", point.color & 0xffffff);
        icon = point.icon; group = point.group; note = point.note; type = point.type;
        ySource = point.ySource; layer = point.layer == null ? "" : point.layer.toString();
        enabled = point.enabled; globalVisible = point.globalVisible;
        minimapVisible = point.minimapVisible; worldVisible = point.worldVisible;
        beam = point.beam; processed = point.processed;
    }

    /** Returns a fresh point preserving identity and creation time, or throws a user-facing error. */
    public Waypoint build() {
        Waypoint result = copy(original);
        result.name = required(name, "yangworldmap.ui.name");
        result.dimension = required(dimension, "yangworldmap.ui.dimension");
        if (!result.dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
            throw new ValidationException("yangworldmap.ui.error.dimension");
        result.x = number(x, "X"); result.z = number(z, "Z");
        result.y = y == null || y.isBlank() ? null : number(y, "Y");
        if (color == null || !color.matches("(?i)#?[0-9a-f]{6}"))
            throw new ValidationException("yangworldmap.ui.error.color");
        result.color = Integer.parseInt(color.startsWith("#") ? color.substring(1) : color, 16);
        result.icon = Objects.toString(icon, ""); result.group = newGroup == null || newGroup.isBlank() ? Objects.toString(group, "").trim() : newGroup.trim();
        result.note = Objects.toString(note, "");
        if (type == null || !TYPES.contains(type)) throw new ValidationException("yangworldmap.ui.error.type");
        // The height source follows the Y field: blank is unknown, a typed height without a known source is manual.
        String source = ySource != null && Y_SOURCES.contains(ySource) ? ySource : "manual";
        if (result.y == null) source = "unknown";
        else if ("unknown".equals(source)) source = "manual";
        result.type = type; result.ySource = source;
        try { result.layer = layer == null || layer.isBlank() ? null : Integer.valueOf(layer.trim()); }
        catch (NumberFormatException e) { throw new ValidationException("yangworldmap.ui.error.layer", e); }
        result.enabled = enabled; result.globalVisible = globalVisible;
        result.minimapVisible = minimapVisible; result.worldVisible = worldVisible;
        result.beam = beam; result.processed = processed;
        result.updatedAt = System.currentTimeMillis();
        return result;
    }

    /** Whole coordinates read as block positions; fractional ones keep their precision. */
    public static String format(double value) {
        return value == Math.rint(value) && Math.abs(value) < 1e15 ? Long.toString((long) value) : Double.toString(value);
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new ValidationException("yangworldmap.ui.error.required", "yangworldmap.ui.error.required_field", field);
        return value.trim();
    }

    private static double number(String value, String field) {
        try {
            double number = Double.parseDouble(value.trim());
            if (!Double.isFinite(number)) throw new NumberFormatException();
            return number;
        } catch (NullPointerException | NumberFormatException e) {
            throw new ValidationException("yangworldmap.ui.error.coordinate", "yangworldmap.ui.error.coordinate_field", e, field);
        }
    }

    private static Waypoint copy(Waypoint p) {
        Waypoint c = new Waypoint();
        c.id = p.id; c.name = p.name; c.dimension = p.dimension; c.group = p.group;
        c.icon = p.icon; c.note = p.note; c.type = p.type; c.ySource = p.ySource;
        c.linkedPortalId = p.linkedPortalId; c.deathPending = p.deathPending;
        c.x = p.x; c.y = p.y; c.z = p.z; c.color = p.color; c.layer = p.layer;
        c.enabled = p.enabled; c.globalVisible = p.globalVisible; c.minimapVisible = p.minimapVisible;
        c.worldVisible = p.worldVisible; c.beam = p.beam; c.processed = p.processed;
        c.createdAt = p.createdAt; c.updatedAt = p.updatedAt; c.deletedAt = p.deletedAt;
        return c;
    }
}
