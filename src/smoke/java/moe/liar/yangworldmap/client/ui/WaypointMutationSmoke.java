package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.binding.ActionContext;
import dev.fallacy.lib.ui.binding.BindingContext;
import moe.liar.yangworldmap.client.SmokeJourney;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.core.MapInstance;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.core.WaypointManager;
import moe.liar.yangworldmap.client.exploration.ExplorationUi;
import moe.liar.yangworldmap.client.render.MapViewState;
import moe.liar.yangworldmap.storage.WaypointExchange;

/** Invoked on the client thread by the opt-in world smoke driver. */
public final class WaypointMutationSmoke {
    private WaypointMutationSmoke() {}

    private static void invoke(BindingContext context, String action) {
        context.invoke(action, new ActionContext(action, "click", null));
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
    private static void feedback(BindingContext context) {
        require(context.read("status", String.class).contains(net.minecraft.network.chat.Component.translatable("yangworldmap.ui.save_failed").getString()), "Missing failure feedback");
    }

    public static void run() throws Exception {
        if (!Boolean.getBoolean("yangworldmap.worldSmoke")) throw new IllegalStateException("World smoke is disabled");
        MapClient client = MapClient.get();
        require(client.active() && !client.dataReadOnly(), "Waypoint smoke requires an active writable world");
        Path importFile = Files.createTempFile("ywm-waypoint-smoke-", ".json");
        Path dir = null;
        try (var session = new SmokeJourney(client)) {
            MapInstance fixture = client.instance();
            dir = client.root().resolve("instances").resolve(fixture.id);
            Waypoint existing = new Waypoint(); existing.name = "Smoke existing";
            SmokeJourney.waypoints(client).add(existing);
            Waypoint incoming = new Waypoint(); incoming.name = "Smoke import"; incoming.x = 71;
            try (var writer = Files.newBufferedWriter(importFile)) { WaypointExchange.exportJson(List.of(incoming), writer); }

            Waypoint[] draft = {null}; int[] portalOpens = {0}; BindingContext[] confirmation = {null};
            BindingContext controls = WaypointManagerUi.bindings(true, (id, binding) -> confirmation[0] = binding, () -> {},
                    point -> draft[0] = point, () -> portalOpens[0]++);
            invoke(controls, "add");
            var position = client.currentPosition();
            Double expectedY = position.y() == null ? null : Math.floor(position.y());
            require(draft[0] != null && Objects.equals(draft[0].y, expectedY) && Objects.equals(draft[0].ySource, "player")
                    && draft[0].x == Math.floor(position.x()) && draft[0].z == Math.floor(position.z()), "New waypoint did not use the player's position");
            require(Objects.equals(controls.read("selectionHint", String.class), net.minecraft.network.chat.Component.translatable("yangworldmap.ui.multi_select_hint").getString()), "Missing multi-select hint");
            invoke(controls, "selectAll"); invoke(controls, "delete");
            require(confirmation[0] != null && Objects.equals(confirmation[0].read("message", String.class),
                    net.minecraft.network.chat.Component.translatable("yangworldmap.ui.delete_confirm_count", 1, existing.name).getString()),
                    "Missing recycle bin confirmation");
            invoke(controls, "clear"); confirmation[0] = null; invoke(controls, "delete");
            require(confirmation[0] == null, "Clear selection left a waypoint selected for deletion");
            invoke(controls, "trash");
            require(Objects.equals(controls.read("selectionHint", String.class), net.minecraft.network.chat.Component.translatable("yangworldmap.ui.trash_hint").getString()), "Missing recycle bin retention hint");
            invoke(controls, "trash");
            long now = System.currentTimeMillis();
            Waypoint expired = new Waypoint(); expired.deletedAt = now - WaypointManager.TRASH_RETENTION;
            Waypoint recent = new Waypoint(); recent.deletedAt = now - WaypointManager.TRASH_RETENTION + 1;
            List<Waypoint> trash = new ArrayList<>(List.of(expired, recent));
            require(new WaypointManager(trash).purge(now) == 1 && trash.equals(List.of(recent)), "Recycle bin retention boundary failed");

            Object oldEnabled = client.settings().localValue(fixture.id, "navigation.enabled");
            try {
                client.settings().setWorld(fixture.id, "navigation.enabled", true);
                require(client.enabled("navigation.enabled"), "Smoke navigation is disabled by policy");
                existing.dimension = Objects.equals(client.dimension(), "minecraft:the_nether") ? "minecraft:overworld" : "minecraft:the_nether";
                controls.invoke("select", new ActionContext("select", "select", existing.id));
                invoke(controls, "navigate");
                String summary = net.minecraft.network.chat.Component.translatable("yangworldmap.ui.portal_route_missing_short").getString();
                String instructions = net.minecraft.network.chat.Component.translatable("yangworldmap.ui.exploration.portal_route_missing").getString();
                require(!controls.read("portalHidden", Boolean.class) && summary.equals(controls.read("status", String.class))
                        && instructions.equals(controls.read("sidebarHint", String.class)), "Missing portal navigation recovery");
                controls.write("query", "Smoke");
                require(!controls.read("portalHidden", Boolean.class) && summary.equals(controls.read("status", String.class))
                        && instructions.equals(controls.read("sidebarHint", String.class)), "Refresh erased portal recovery");
                invoke(controls, "portals"); require(portalOpens[0] == 1, "Portal entry did not open");
                var method = ExplorationUi.class.getDeclaredMethod("bindings", MapViewState.class, boolean.class, String.class);
                method.setAccessible(true);
                BindingContext exploration = (BindingContext) method.invoke(null, new MapViewState(), false, "portal");
                require(Objects.equals(exploration.read("page", String.class), "portal") && !exploration.read("hide_portal", Boolean.class), "Portal page did not open directly");
            } finally {
                if (oldEnabled == null) client.settings().resetWorld(fixture.id, "navigation.enabled");
                else client.settings().setWorld(fixture.id, "navigation.enabled", oldEnabled);
            }

            for (String operation : List.of("delete", "import", "importUnique")) {
                for (String condition : List.of("instance", "readonly", "inactive")) {
                    BindingContext[] dialog = {null};
                    BindingContext manager = WaypointManagerUi.bindings(true, (id, binding) -> dialog[0] = binding, () -> {});
                    if (operation.equals("delete")) invoke(manager, "selectAll");
                    else manager.write("path", importFile.toString());
                    invoke(manager, operation.equals("delete") ? "delete" : "import");
                    require(dialog[0] != null, "Confirmation did not open: " + operation);
                    List<Waypoint> original = client.waypoints();
                    List<Waypoint> other = new ArrayList<>();
                    Waypoint otherPoint = new Waypoint(); otherPoint.id = existing.id; other.add(otherPoint);
                    if (condition.equals("instance")) session.switchTo(other);
                    if (condition.equals("readonly")) session.readOnly();
                    if (condition.equals("inactive")) session.inactive();
                    invoke(dialog[0], operation.equals("delete") ? "confirm" : operation.equals("import") ? "all" : "unique");
                    require(original.size() == 1 && original.get(0) == existing && existing.deletedAt == 0 && other.size() == 1 && otherPoint.deletedAt == 0, "Stale confirmation mutated waypoints: " + operation + " " + condition);
                    feedback(manager);
                    session.restoreFixture();
                }
            }

            // An unwritable waypoint destination forces acceptWaypoint to retain its first submission.
            Files.createDirectories(dir.resolve("waypoints.json"));
            require(client.waypointService().hide(existing.copy()) == MapClient.SaveResult.REJECTED && existing.enabled,
                    "A detached map menu target changed the active waypoint");
            require(client.waypointService().hide(existing) == MapClient.SaveResult.ACCEPTED_PENDING && !existing.enabled,
                    "Write failure reverted an accepted hide");
            Waypoint source = new Waypoint(); source.name = "Smoke shared";
            int[] dismissed = {0};
            BindingContext preview = SharedPreviewUi.bindings(source, true, () -> dismissed[0]++);
            preview.write("newGroup", "first group"); invoke(preview, "save");
            require(client.waypoints().size() == 2 && dismissed[0] == 0, "Expected accepted pending submission");
            Waypoint retained = client.waypoints().get(1);
            String id = retained.id;
            require(Objects.equals(retained.group, "first group"), "Initial group missing");
            feedback(preview);
            preview.write("newGroup", "second group");
            session.readOnly(); invoke(preview, "save");
            require(client.waypoints().get(1) == retained && Objects.equals(retained.group, "first group"), "Rejected retry mutated retained waypoint");
            feedback(preview);
            session.restoreFixture();
            session.inactive(); invoke(preview, "save");
            require(client.waypoints().get(1) == retained && Objects.equals(retained.group, "first group"), "Inactive retry mutated retained waypoint");
            feedback(preview);
            session.restoreFixture();
            session.changeIdentity(); invoke(preview, "save");
            require(client.waypoints().get(1) == retained && Objects.equals(retained.group, "first group"), "Instance switch mutated retained waypoint");
            feedback(preview);
            session.restoreFixture();
            invoke(preview, "save");
            Waypoint retried = client.waypoints().get(1);
            require(retried != retained && Objects.equals(retried.id, id) && Objects.equals(retried.group, "second group") && Objects.equals(retained.group, "first group") && client.waypoints().size() == 2, "Pending retry did not replace an independent copy with the same ID");
            Files.delete(dir.resolve("waypoints.json"));
            invoke(preview, "save");
            require(!client.data().loadWaypoints(fixture.id).getFirst().enabled, "Retry lost the pending hide");
            require(dismissed[0] == 1 && client.waypoints().size() == 2 && Objects.equals(client.waypoints().get(1).id, id), "Successful retry duplicated or failed to save waypoint");
        } finally {
            Files.deleteIfExists(importFile);
            if (dir != null && Files.exists(dir)) try (var paths = Files.walk(dir)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
