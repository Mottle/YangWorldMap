package moe.liar.yangworldmap.storage;

import moe.liar.yangworldmap.core.Route;
import moe.liar.yangworldmap.core.Waypoint;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

/** Standalone regression checks for waypoint interchange and persistence validation. */
public final class WaypointValidationVerification {
    @FunctionalInterface private interface Action { void run() throws Exception; }
    private static void rejects(Action action, String description) throws Exception {
        try { action.run(); } catch (IOException expected) { return; }
        throw new AssertionError("Accepted " + description);
    }
    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("waypoint-validation-");
        try {
            WorldDataStore store = new WorldDataStore(root);
            Map<String, Consumer<Waypoint>> invalid = new LinkedHashMap<>();
            invalid.put("null waypoint", p -> {});
            invalid.put("null group", p -> p.group = null);
            invalid.put("null id", p -> p.id = null);
            invalid.put("blank id", p -> p.id = " ");
            invalid.put("null name", p -> p.name = null);
            invalid.put("null dimension", p -> p.dimension = null);
            invalid.put("blank dimension", p -> p.dimension = " ");
            invalid.put("nonfinite x", p -> p.x = Double.NaN);
            invalid.put("nonfinite z", p -> p.z = Double.POSITIVE_INFINITY);
            invalid.put("nonfinite y", p -> p.y = Double.NEGATIVE_INFINITY);
            for (var entry : invalid.entrySet()) {
                Waypoint p = entry.getKey().equals("null waypoint") ? null : new Waypoint();
                if (p != null) entry.getValue().accept(p);
                List<Waypoint> points = Collections.singletonList(p);
                rejects(() -> WaypointExchange.preview(points, List.of()), "preview: " + entry.getKey());
                rejects(() -> store.saveWaypoints("instance", points), "save: " + entry.getKey());
                if (p != null) {
                    Route route = new Route();
                    route.points.add(p);
                    rejects(() -> store.saveRoutes("instance", List.of(route)), "route save: " + entry.getKey());
                }
            }
            for (String field : List.of("group", "id", "name", "dimension")) {
                rejects(() -> WaypointExchange.importJson(new StringReader("[{\"x\":1,\"z\":2,\"" + field + "\":null}]")), "JSON null " + field);
            }
            rejects(() -> WaypointExchange.importJson(new StringReader("[{\"x\":1,\"z\":2,\"id\":\" \"}]")), "JSON blank id");
            rejects(() -> WaypointExchange.importJson(new StringReader("[{\"x\":1}]")), "missing z");
            rejects(() -> WaypointExchange.importJson(new StringReader("[{\"x\":null,\"z\":2}]")), "null x");
            rejects(() -> WaypointExchange.importJson(new StringReader("{\"version\":2,\"data\":[]}")), "unsupported interchange version");
            rejects(() -> WaypointExchange.importCsv(new StringReader("name,dimension,x,z,id\na,minecraft:overworld,1,2, \n")), "CSV blank id");
            rejects(() -> WaypointExchange.importCsv(new StringReader("name,dimension,x,z\na,minecraft:overworld,NaN,2\n")), "CSV nonfinite x");

            List<Waypoint> legacy = WaypointExchange.importJson(new StringReader("[{\"x\":1,\"z\":2,\"y\":null}]"));
            check(legacy.get(0).group != null && legacy.get(0).id != null && legacy.get(0).y == null, "JSON defaults and unknown height");
            List<Waypoint> csv = WaypointExchange.importCsv(new StringReader("name,dimension,x,z,group,id,y\nHome,minecraft:overworld,3,4,,,\n"));
            check(csv.get(0).group != null && csv.get(0).id != null && csv.get(0).y == null, "CSV empty fields retain defaults");
            List<Waypoint> wrapped = WaypointExchange.importJson(new StringReader("{\"version\":1,\"data\":[{\"x\":5,\"z\":6}]}"));
            List<Waypoint> emptyStrings = WaypointExchange.importJson(new StringReader("[{\"x\":0,\"z\":0,\"name\":\"\",\"group\":\"\"}]"));
            store.saveWaypoints("empty-strings", emptyStrings);
            check(store.loadWaypoints("empty-strings").get(0).group.isEmpty(), "empty name and group remain valid");
            List<Waypoint> destination = new ArrayList<>();
            for (List<Waypoint> imported : List.of(legacy, csv, wrapped)) {
                var preview = WaypointExchange.preview(imported, destination);
                WaypointExchange.append(preview, List.of(0), destination);
            }
            store.saveWaypoints("instance", destination);
            check(store.loadWaypoints("instance").size() == 3, "imported points persist and load");
            byte[] saved = store.readRaw("instance", "waypoints");
            Waypoint bad = new Waypoint(); bad.group = null;
            rejects(() -> store.saveWaypoints("instance", List.of(bad)), "invalid replacement");
            check(Arrays.equals(saved, store.readRaw("instance", "waypoints")), "invalid save leaves file intact");
            Path file = root.resolve("instances/instance/waypoints.json");
            Files.writeString(file, "{\"version\":1,\"data\":[{\"x\":1,\"z\":2}]}");
            check(store.loadWaypoints("instance").get(0).group != null, "legacy persisted defaults");
            Files.writeString(file, "{\"version\":1,\"data\":[{\"x\":1,\"z\":2,\"group\":null}]}");
            rejects(() -> store.loadWaypoints("instance"), "persisted null group");
            Files.writeString(file, "{\"version\":1,\"data\":[{\"x\":1,\"z\":2,\"id\":\" \"}]}");
            rejects(() -> store.loadWaypoints("instance"), "persisted blank id");
            Files.writeString(file, "{\"version\":1,\"data\":[{\"x\":1}]}");
            rejects(() -> store.loadWaypoints("instance"), "persisted missing z");
            System.out.println("Waypoint validation verification passed.");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
