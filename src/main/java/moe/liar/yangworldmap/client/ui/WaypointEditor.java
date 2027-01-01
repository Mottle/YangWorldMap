package moe.liar.yangworldmap.client.ui;

import com.mojang.blaze3d.platform.InputConstants;
import dev.fallacy.lib.ui.Ui;
import dev.fallacy.lib.ui.api.UiDocument;
import dev.fallacy.lib.ui.binding.BindingContext;
import dev.fallacy.lib.ui.binding.BindingSchema;
import dev.fallacy.lib.ui.binding.MutableValue;
import dev.fallacy.lib.ui.event.RegisterUiEvent;
import dev.fallacy.lib.ui.api.WindowOptions;
import dev.fallacy.lib.ui.client.WindowHostScreen;
import moe.liar.yangworldmap.core.Coordinates;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.client.MapClient;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.client.event.ScreenEvent;

/** Waypoint editing document; the caller owns persistence and identity decisions. */
public final class WaypointEditor {
    public static final String ID = "yangworldmap:waypoint_editor";
    private static final String[] FIELDS = {"name", "x", "y", "z", "dimension", "color", "icon", "group", "note", "type", "ySource", "layer"};
    private static final String[] FLAGS = {"enabled", "globalVisible", "minimapVisible", "worldVisible", "beam", "processed"};
    private static final BindingSchema SCHEMA = schema();
    private static final String CONFIRM = "yangworldmap:waypoint_unsaved";
    private static final BindingSchema CONFIRM_SCHEMA = BindingSchema.builder().action("save").action("discard").action("cancel").build();
    private static final com.google.gson.Gson GSON = new com.google.gson.Gson();
    private static final int KEY_MODIFIERS = InputConstants.MOD_SHIFT | InputConstants.MOD_CONTROL
            | InputConstants.MOD_ALT | InputConstants.MOD_SUPER;
    private static Session active;

    private static final class Session {
        final WaypointDraft draft;
        final Function<Waypoint, Boolean> save;
        final String original;
        final String[] error = {""};
        WindowHostScreen screen;
        Session(Waypoint p, Function<Waypoint, Boolean> save) {
            draft = new WaypointDraft(p); this.save = save;
            original = GSON.toJson(draft);
        }
        boolean dirty() { return !original.equals(GSON.toJson(draft)); }
        boolean save() {
            Waypoint point;
            try {
                point = draft.build();
            } catch (WaypointDraft.ValidationException ex) {
                error[0] = ex.toComponent().getString();
                return false;
            } catch (RuntimeException ex) {
                moe.liar.yangworldmap.YangWorldMap.LOGGER.error("Unexpected waypoint draft failure", ex);
                error[0] = text("save_failed").getString();
                return false;
            }
            try {
                if (Boolean.TRUE.equals(save.apply(point))) return true;
            } catch (RuntimeException ex) {
                moe.liar.yangworldmap.YangWorldMap.LOGGER.error("Unexpected waypoint save failure", ex);
            }
            error[0] = text("save_failed").getString();
            return false;
        }
    }

    private WaypointEditor() {}
    static void disconnect() { active = null; }

    public static void register(RegisterUiEvent event) {
        event.registerDefinition(document(), SCHEMA);
        event.registerPreview(ID, () -> context(new Session(new Waypoint(), p -> true), () -> null, false));
        event.registerDefinition(BundledLayouts.load("waypoint_unsaved"), CONFIRM_SCHEMA);
        event.registerPreview(CONFIRM, () -> confirmation(null));
        NeoForge.EVENT_BUS.addListener(WaypointEditor::onKey);
    }

    public static void open(Waypoint point, Function<Waypoint, Boolean> save,
                            Supplier<Coordinates.Position> currentPosition) {
        String instance = MapClient.get().instanceId();
        Session session = new Session(point, p -> {
            MapClient client = MapClient.get();
            if (!java.util.Objects.equals(instance, client.instanceId()) || client.readOnly()) return false;
            return Boolean.TRUE.equals(save.apply(p));
        });
        session.screen = MapUi.openDocument(ID, context(session, currentPosition, true));
        if (session.screen != null) {
            session.screen.pauseGame(false);
            if (point.name == null || point.name.isBlank()) {
                var window = session.screen.window(ID);
                if (window != null) window.view().requestFocus("name_field");
            }
        }
        active = session.screen == null ? null : session;
    }

    private static void onKey(ScreenEvent.KeyPressed.Pre event) {
        Session session = active;
        if (session == null || event.getScreen() != session.screen) return;
        var window = session.screen.activeWindow();
        if (window != null && window.view().popups().blocksInput()) return;
        if (event.getKeyEvent().isConfirmation()) {
            int mods = event.getKeyEvent().modifiers() & KEY_MODIFIERS;
            boolean ctrlEnter = (mods & (InputConstants.MOD_CONTROL | InputConstants.MOD_SUPER)) != 0;
            String focused = window != null ? window.view().focusedNodeId() : null;
            var def = window != null && focused != null ? window.view().layoutDefinition(focused) : null;
            boolean textFieldEnter = mods == 0 && def != null && "fallacy:text_field".equals(def.type());
            if (ctrlEnter || textFieldEnter) {
                event.setCanceled(true);
                if (session.save()) { active = null; moe.liar.yangworldmap.client.platform.UiWindows.closeScreen(session.screen); }
                return;
            }
        }
        if (!event.getKeyEvent().isEscape()) return;
        if (!session.dirty()) { active = null; return; }
        event.setCanceled(true);
        MapUi.openDocument(CONFIRM, confirmation(session));
    }

    /** Cancel button: same as Escape, asking first when there are unsaved edits. */
    private static void cancel(Session session) {
        if (session.dirty()) { MapUi.openDocument(CONFIRM, confirmation(session)); return; }
        if (active == session) active = null;
        closeCurrent();
    }

    private static BindingContext confirmation(Session session) {
        return BindingContext.builder(CONFIRM_SCHEMA)
                .action("cancel", a -> closeCurrent())
                .action("discard", a -> { closeCurrent(); if (session != null) { active = null; moe.liar.yangworldmap.client.platform.UiWindows.closeScreen(session.screen); } })
                .action("save", a -> { if (session != null) { boolean saved=session.save(); closeCurrent(); if(saved) { active=null; moe.liar.yangworldmap.client.platform.UiWindows.closeScreen(session.screen); } } })
                .build();
    }

    private static void closeCurrent() { moe.liar.yangworldmap.client.platform.UiWindows.closeActive(); }

    private static BindingSchema schema() {
        BindingSchema.Builder schema = BindingSchema.builder();
        for (String field : FIELDS) schema.value(field, String.class, true);
        for (String flag : FLAGS) schema.value(flag, Boolean.class, true);
        schema.value("error", String.class, false);
        schema.value("newGroup", String.class, true).value("distance", String.class, false).value("advanced", Boolean.class, true)
                .value("basicOnly", Boolean.class, false).value("footer", String.class, false);
        schema.value("icons", java.util.List.class, false).value("groups", java.util.List.class, false)
                .value("dimensions", java.util.List.class, false).value("types", java.util.List.class, false);
        schema.action("save").action("cancel").action("position").action("randomColor");
        return schema.build();
    }

    private static Component text(String key) { return Component.translatable("yangworldmap.ui." + key); }
    private static <T> MutableValue<T> editField(Supplier<T> get, java.util.function.Consumer<T> set, String[] error) {
        return MutableValue.of(get, value -> {
            if (!java.util.Objects.equals(get.get(), value)) error[0] = "";
            set.accept(value);
        });
    }

    private static UiDocument document() { return BundledLayouts.load("waypoint_editor"); }

    private static BindingContext context(Session session, Supplier<Coordinates.Position> position, boolean closeOnSave) {
        WaypointDraft d = session.draft;
        String[] error = session.error;
        BindingContext.Builder b = BindingContext.builder(SCHEMA);
        b.value("name", String.class, editField(() -> d.name, v -> d.name = v, error));
        b.value("x", String.class, editField(() -> d.x, v -> d.x = v, error));
        b.value("y", String.class, editField(() -> d.y, v -> d.y = v, error));
        b.value("z", String.class, editField(() -> d.z, v -> d.z = v, error));
        b.value("dimension", String.class, editField(() -> d.dimension, v -> d.dimension = v, error));
        b.value("color", String.class, editField(() -> d.color, v -> d.color = v, error));
        b.value("icon", String.class, editField(() -> d.icon, v -> d.icon = v, error));
        b.value("group", String.class, editField(() -> d.group, v -> d.group = v, error));
        b.value("newGroup", String.class, editField(() -> d.newGroup, v -> d.newGroup = v, error));
        Supplier<String> distance = () -> {
            Coordinates.Position p = position.get();
            if (p == null || d.x == null || d.z == null || !java.util.Objects.equals(p.dimension(), d.dimension)) return text("distance_unavailable").getString();
            double dx, dz;
            try {
                dx = Double.parseDouble(d.x) - p.x(); dz = Double.parseDouble(d.z) - p.z();
                if (!Double.isFinite(dx) || !Double.isFinite(dz)) return text("distance_unavailable").getString();
            } catch (NumberFormatException ex) { return text("distance_unavailable").getString(); }
            double angle = (Math.toDegrees(Math.atan2(dx, -dz)) + 360) % 360;
            String[] directions = {"n", "ne", "e", "se", "s", "sw", "w", "nw"};
            String dir = UiLabels.direction(directions[Math.floorMod((int) Math.round(angle / 45.0), 8)]);
            return Component.translatable("yangworldmap.ui.distance_direction", String.format(java.util.Locale.ROOT, "%.1f", Math.hypot(dx, dz)), dir).getString();
        };
        b.value("distance", String.class, distance::get);
        b.value("footer", String.class, () -> error[0].isEmpty() ? distance.get() : "⚠ " + error[0]);
        b.value("note", String.class, editField(() -> d.note, v -> d.note = v, error));
        b.value("type", String.class, editField(() -> d.type, v -> d.type = v, error));
        b.value("ySource", String.class, editField(() -> d.ySource, v -> d.ySource = v, error));
        b.value("layer", String.class, editField(() -> d.layer, v -> d.layer = v, error));
        b.value("enabled", Boolean.class, MutableValue.of(() -> d.enabled, v -> d.enabled = v));
        b.value("globalVisible", Boolean.class, MutableValue.of(() -> d.globalVisible, v -> d.globalVisible = v));
        b.value("minimapVisible", Boolean.class, MutableValue.of(() -> d.minimapVisible, v -> d.minimapVisible = v));
        b.value("worldVisible", Boolean.class, MutableValue.of(() -> d.worldVisible, v -> d.worldVisible = v));
        b.value("beam", Boolean.class, MutableValue.of(() -> d.beam, v -> d.beam = v));
        b.value("processed", Boolean.class, MutableValue.of(() -> d.processed, v -> d.processed = v));
        b.value("error", String.class, () -> error[0]);
        boolean[] advanced = {false};
        b.value("advanced", Boolean.class, MutableValue.of(() -> advanced[0], v -> advanced[0] = v));
        b.value("basicOnly", Boolean.class, () -> !advanced[0]);
        b.value("icons", java.util.List.class, () -> {
            var icons = new java.util.ArrayList<java.util.Map<String, Object>>();
            icons.add(java.util.Map.of("value", "", "label", text("icon_none").getString()));
            for (String icon : java.util.List.of("★", "●", "◆", "⚑", "⌂")) icons.add(java.util.Map.of("value", icon, "label", icon));
            if (d.icon != null && !d.icon.isEmpty() && icons.stream().noneMatch(m -> d.icon.equals(m.get("value")))) icons.add(java.util.Map.of("value", d.icon, "label", d.icon));
            return icons;
        });
        b.value("groups", java.util.List.class, () -> {
            var names = new java.util.TreeSet<String>();
            names.add("");
            MapClient client = MapClient.get();
            if (client != null) {
                client.groups().forEach(g -> { if (g.name != null) names.add(g.name); });
                client.waypoints().forEach(p -> { if (p.group != null) names.add(p.group); });
            }
            if (d.group != null) names.add(d.group);
            return names.stream().map(g -> java.util.Map.<String, Object>of("value", g, "label", g.isEmpty() ? text("group_none").getString() : UiLabels.group(g))).toList();
        });
        b.value("dimensions", java.util.List.class, () -> {
            var ids = new java.util.LinkedHashSet<String>(java.util.List.of("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"));
            MapClient client = MapClient.get();
            if (client != null && client.dimension() != null) ids.add(client.dimension());
            if (d.dimension != null && !d.dimension.isBlank()) ids.add(d.dimension);
            return ids.stream().map(id -> java.util.Map.<String, Object>of("value", id, "label", UiLabels.dimension(id))).toList();
        });
        b.value("types", java.util.List.class, () -> java.util.stream.Stream.of("normal", "temporary", "death", "portal")
                .map(t -> java.util.Map.<String, Object>of("value", t, "label", text("waypoint_type." + t).getString())).toList());
        b.action("cancel", action -> { if (closeOnSave) cancel(session); });
        b.action("save", action -> {
            if (session.save() && closeOnSave) { active = null; closeCurrent(); }
        });
        b.action("position", action -> {
            Coordinates.Position p = position.get();
            if (p == null) { error[0] = text("position_unavailable").getString(); return; }
            // Block coordinates, as players read them from the debug screen.
            d.x = Long.toString((long) Math.floor(p.x())); d.z = Long.toString((long) Math.floor(p.z()));
            d.y = p.y() == null ? "" : Long.toString((long) Math.floor(p.y()));
            d.ySource = p.y() == null ? "unknown" : "player";
            if (p.dimension() != null) d.dimension = p.dimension();
            error[0] = "";
        });
        b.action("randomColor", action -> d.color = String.format("%06X", java.util.concurrent.ThreadLocalRandom.current().nextInt(0x1000000)));
        return b.build();
    }
}
