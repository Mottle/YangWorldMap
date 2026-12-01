package moe.liar.yangworldmap.storage;

import moe.liar.yangworldmap.core.Route;
import moe.liar.yangworldmap.core.Track;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.core.WaypointManager;
import moe.liar.yangworldmap.core.WorldProfile;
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
            rejects(() -> WaypointExchange.importCsv(new StringReader("name,dimension,x,z\n,minecraft:overworld,1,2\n")), "CSV empty name");
            rejects(() -> WaypointExchange.importCsv(new StringReader("name,dimension,x,z\n   ,minecraft:overworld,1,2\n")), "CSV blank name");
            rejects(() -> WaypointExchange.importCsv(new StringReader("name,dimension,x,z\na,minecraft:overworld,NaN,2\n")), "CSV nonfinite x");

            List<Waypoint> legacy = WaypointExchange.importJson(new StringReader("[{\"x\":1,\"z\":2,\"y\":null}]"));
            check(legacy.get(0).group != null && legacy.get(0).id != null && legacy.get(0).y == null, "JSON defaults and unknown height");
            List<Waypoint> csv = WaypointExchange.importCsv(new StringReader("name,dimension,x,z,group,id,y\nHome,minecraft:overworld,3,4,,,\n"));
            check(csv.get(0).group != null && csv.get(0).group.isEmpty() && csv.get(0).id != null && csv.get(0).y == null, "CSV empty group preserves empty string and empty id/y use defaults");
            Waypoint brokenPortal = new Waypoint(); brokenPortal.type = "public"; brokenPortal.deletedAt = 1234L; brokenPortal.deathPending = true; brokenPortal.linkedPortalId = "missing";
            List<Waypoint> sanitized = new ArrayList<>();
            WaypointExchange.append(WaypointExchange.preview(List.of(brokenPortal), sanitized), List.of(0), sanitized);
            check("normal".equals(sanitized.get(0).type) && sanitized.get(0).deletedAt == 0 && !sanitized.get(0).deathPending && sanitized.get(0).linkedPortalId == null,
                    "append sanitizes internal fields and dangling portal links");
            Waypoint portalA = new Waypoint(), portalB = new Waypoint();
            portalA.linkedPortalId = portalB.id; portalB.linkedPortalId = portalA.id;
            StringWriter csvOutput = new StringWriter();
            WaypointExchange.exportCsv(List.of(portalA, portalB), csvOutput);
            List<Waypoint> portals = WaypointExchange.importCsv(new StringReader(csvOutput.toString()));
            check(portals.get(0).linkedPortalId.equals(portalB.id) && portals.get(1).linkedPortalId.equals(portalA.id), "CSV preserves linked portal IDs");
            List<Waypoint> appendedPortals = new ArrayList<>();
            WaypointExchange.append(WaypointExchange.preview(portals, appendedPortals), List.of(0, 1), appendedPortals);
            check(!appendedPortals.get(0).id.equals(portalA.id) && !appendedPortals.get(1).id.equals(portalB.id), "append assigns new portal IDs");
            check(appendedPortals.get(0).linkedPortalId.equals(appendedPortals.get(1).id) && appendedPortals.get(1).linkedPortalId.equals(appendedPortals.get(0).id), "append remaps linked portal IDs");
            List<Waypoint> partialPortals = new ArrayList<>();
            WaypointExchange.append(WaypointExchange.preview(portals, partialPortals), List.of(0), partialPortals);
            check(partialPortals.get(0).linkedPortalId == null, "append clears links to unselected portals");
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
            byte[] corrupt = Files.readAllBytes(file);
            rejects(() -> store.saveWaypoints("instance", List.of(new Waypoint())), "replacement of corrupt data");
            check(Arrays.equals(corrupt, Files.readAllBytes(file)), "corrupt file remains intact");
            Files.writeString(file, "{\"version\":2,\"data\":[]}");
            byte[] unknown = Files.readAllBytes(file);
            rejects(() -> store.saveWaypoints("instance", List.of(new Waypoint())), "replacement of unknown version");
            check(Arrays.equals(unknown, Files.readAllBytes(file)), "unknown version remains intact");

            Path routes = root.resolve("instances/instance/routes.json");
            Files.writeString(routes, "{\"version\":1,\"data\":[{\"points\":[{\"x\":1,\"z\":2}]}]}");
            Route legacyRoute = store.loadRoutes("instance").get(0);
            check(legacyRoute.id != null && legacyRoute.points.get(0).id != null && legacyRoute.points.get(0).group != null, "route and waypoint defaults survive loading");
            Files.writeString(routes, "{\"version\":1,\"data\":[{\"points\":[{\"z\":2}]}]}");
            rejects(() -> store.loadRoutes("instance"), "route point missing x");
            Route invalidRoute = new Route(); invalidRoute.current = 1;
            rejects(() -> store.saveRoutes("other", List.of(invalidRoute)), "invalid route current index");

            Path track = root.resolve("instances/instance/track.json");
            Files.writeString(track, "{\"version\":1,\"data\":{\"segments\":[[{\"dimension\":\"minecraft:overworld\",\"x\":1,\"z\":2}]]}}");
            rejects(() -> store.loadTrack("instance"), "track point missing y");
            Track invalidTrack = new Track();
            invalidTrack.segments.add(List.of(new Track.Point("minecraft:overworld", 1, Double.NaN, 2, 0)));
            rejects(() -> store.saveTrack("other", invalidTrack), "nonfinite track point");
            rejects(() -> store.saveGroups("other", List.of(new WaypointManager.Group())), "group without name");

            WorldProfile first = store.createProfile("first", "server");
            WorldProfile second = store.createProfile("second", null);
            second.bindings.add("server");
            rejects(store::saveProfiles, "duplicate profile binding");
            second.bindings.clear();
            store.saveProfiles();
            check(new WorldDataStore(root).profiles().get(0).id.equals(first.id), "valid profiles survive reload");
            Files.writeString(root.resolve("profiles.json"), "{\"version\":1,\"data\":[{\"bindings\":[],\"instances\":[]}]}");
            rejects(() -> new WorldDataStore(root).profiles(), "profile missing id");
            StorageTransactionVerification.run(root.resolve("transactions"));
            System.out.println("Waypoint validation verification passed.");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
