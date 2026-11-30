package moe.liar.yangworldmap.storage;

import com.google.gson.*;
import com.google.gson.reflect.TypeToken;
import moe.liar.yangworldmap.core.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.*;
import static java.nio.file.StandardCopyOption.*;
import static java.nio.file.StandardOpenOption.*;

/** Synchronous user-data store. Callers serialize access across store instances/processes. */
public class WorldDataStore {
    private static final System.Logger LOG = System.getLogger(WorldDataStore.class.getName());
    private static final int VERSION = 1;
    private static final long MAX_FILE = 64L * 1024 * 1024, MAX_ARCHIVE = 512L * 1024 * 1024;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    public static class UnsupportedVersionException extends IOException {
        public UnsupportedVersionException(String message) { super(message); }
    }
    private final Path root;
    @FunctionalInterface interface FailureHook { void check(String operation, Path path) throws IOException; }
    private final FailureHook failureHook;
    private List<WorldProfile> profiles;
    /** Files known to be valid, keyed by path; any attribute change forces a re-parse. */
    private record Stamp(Object key, long size, java.nio.file.attribute.FileTime modified) {}
    private final Map<Path, Stamp> verified = new HashMap<>();
    private static Stamp stamp(Path path) throws IOException {
        var a = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class);
        return new Stamp(a.fileKey(), a.size(), a.lastModifiedTime());
    }
    private void validateCached(Path path, String kind) throws IOException {
        Stamp before = stamp(path);
        if (before.equals(verified.get(path))) return;
        verified.remove(path);
        validate(path, kind);
        if (before.equals(stamp(path))) verified.put(path, before);
    }
    /**
     * Refuse to write any file of an instance while one of its files is unreadable or
     * in an unknown version. Unchanged files are not parsed again.
     */
    public synchronized void verifyInstance(String instance) throws IOException {
        for (String kind : List.of("waypoints", "groups", "routes", "track")) {
            Path p = data(instance, kind);
            if (Files.exists(p)) validateCached(p, kind); else verified.remove(p);
        }
    }
    public WorldDataStore(Path root) { this(root, (operation, path) -> {}); }
    WorldDataStore(Path root, FailureHook failureHook) { this.root = root.toAbsolutePath().normalize(); this.failureHook = failureHook; }
    private Path profilesPath() { return root.resolve("profiles.json"); }
    private static String id(String id) { if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("Invalid internal ID"); return id; }
    private Path instanceDir(String instance) { return root.resolve("instances").resolve(id(instance)); }
    private Path data(String instance, String kind) { return instanceDir(instance).resolve(kind + ".json"); }
    public synchronized byte[] readRawProfiles() throws IOException { Path path = profilesPath(); if (Files.size(path) > MAX_FILE) throw new IOException("File too large"); return Files.readAllBytes(path); }
    /** Inspect an unsupported file without interpreting or modifying it. */
    public synchronized byte[] readRaw(String instance, String kind) throws IOException {
        if (!Set.of("waypoints", "groups", "routes", "track").contains(kind)) throw new IllegalArgumentException("Unknown data kind");
        Path path = data(instance, kind); if (Files.size(path) > MAX_FILE) throw new IOException("File too large"); return Files.readAllBytes(path);
    }
    private static void atomicMove(Path from, Path to, boolean replace) throws IOException {
        try {
            if (replace) Files.move(from, to, ATOMIC_MOVE, REPLACE_EXISTING);
            else Files.move(from, to, ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            if (replace) Files.move(from, to, REPLACE_EXISTING);
            else Files.move(from, to);
        }
    }
    private static JsonObject envelope(Object value) { JsonObject o = new JsonObject(); o.addProperty("version", VERSION); o.add("data", GSON.toJsonTree(value)); return o; }
    private static JsonElement read(Path path) throws IOException {
        if (Files.size(path) > MAX_FILE) throw new IOException("File too large: " + path);
        try (Reader r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            JsonObject o = JsonParser.parseReader(r).getAsJsonObject();
            JsonElement v = o.get("version");
            if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()) throw new IOException("Missing data version: " + path);
            double version = v.getAsDouble();
            if (!Double.isFinite(version) || version != Math.rint(version) || version < 1) throw new IOException("Invalid data version: " + path);
            if (version > VERSION) throw new UnsupportedVersionException("Unsupported data version: " + path);
            if (!o.has("data") || o.get("data").isJsonNull()) throw new IOException("Missing data: " + path);
            return o.get("data");
        } catch (JsonParseException | IllegalStateException | NumberFormatException e) { throw new IOException("Invalid data: " + path, e); }
    }
    private static byte[] bytes(Object o) { return GSON.toJson(envelope(o)).getBytes(StandardCharsets.UTF_8); }
    /** A backup is the previous complete version, never a partially written file. */
    private void write(Path path, String kind, Object value) throws IOException {
        byte[] bytes;
        try {
            validateObjects(value, kind);
            JsonObject encoded = envelope(value);
            validateStructure(encoded.get("data"), kind);
            bytes = GSON.toJson(encoded).getBytes(StandardCharsets.UTF_8);
        } catch (JsonParseException | IllegalArgumentException | IllegalStateException | NullPointerException | ClassCastException e) {
            throw new IOException("Invalid " + kind + " data: " + path, e);
        }
        if (bytes.length > MAX_FILE) throw new IOException("File too large");
        if (Files.exists(path)) validateCached(path, kind); // never replace an unknown or corrupt version
        Files.createDirectories(path.getParent());
        Path tmp = Files.createTempFile(path.getParent(), ".ywm-", ".tmp");
        try {
            try (FileChannel c = FileChannel.open(tmp, WRITE, TRUNCATE_EXISTING)) { ByteBuffer b = ByteBuffer.wrap(bytes); while (b.hasRemaining()) c.write(b); c.force(true); }
            if (Files.exists(path)) {
                Path backupTmp = Files.createTempFile(path.getParent(), ".ywm-backup-", ".tmp");
                try { Files.copy(path, backupTmp, REPLACE_EXISTING); try (FileChannel c = FileChannel.open(backupTmp, WRITE)) { c.force(true); } atomicMove(backupTmp, path.resolveSibling(path.getFileName() + ".bak"), true); } finally { Files.deleteIfExists(backupTmp); }
            }
            failureHook.check("write", path);
            atomicMove(tmp, path, true);
            // The bytes were validated before writing, so the new file needs no re-parse.
            verified.remove(path);
            try { failureHook.check("stamp", path); verified.put(path, stamp(path)); }
            catch (IOException | RuntimeException cacheFailure) { verified.remove(path); }
        } finally { Files.deleteIfExists(tmp); }
    }
    private static java.lang.reflect.Type typeFor(String kind) throws IOException {
        return switch (kind) {
            case "profiles" -> new TypeToken<List<WorldProfile>>() {}.getType();
            case "waypoints" -> new TypeToken<List<Waypoint>>() {}.getType();
            case "groups" -> new TypeToken<List<WaypointManager.Group>>() {}.getType();
            case "routes" -> new TypeToken<List<Route>>() {}.getType();
            case "track" -> Track.class;
            default -> throw new IOException("Unknown data kind");
        };
    }
    private static <T> T loadValidated(Path path, String kind, java.lang.reflect.Type type) throws IOException {
        JsonElement data = read(path);
        try {
            validateStructure(data, kind);
            T result = GSON.fromJson(data, type);
            validateObjects(result, kind);
            return result;
        } catch (JsonParseException | IllegalStateException | IllegalArgumentException | NullPointerException | ClassCastException e) {
            throw new IOException("Invalid " + kind + " data: " + path, e);
        }
    }
    private static void validate(Path path, String kind) throws IOException {
        loadValidated(path, kind, typeFor(kind));
    }
    private static JsonObject object(JsonElement e) throws IOException { if (e == null || !e.isJsonObject()) throw new IOException("Expected object"); return e.getAsJsonObject(); }
    private static JsonArray array(JsonElement e) throws IOException { if (e == null || !e.isJsonArray()) throw new IOException("Expected array"); return e.getAsJsonArray(); }
    private static boolean present(JsonObject o, String field) { return o.has(field) && !o.get(field).isJsonNull(); }
    private static void require(JsonObject o, String... fields) throws IOException {
        for (String field : fields) if (!present(o, field)) throw new IOException("Missing " + field);
    }
    private static void waypointStructure(JsonElement e) throws IOException {
        require(object(e), "x", "z");
    }
    private static void validateStructure(JsonElement data, String kind) throws IOException {
        switch (kind) {
            case "profiles" -> {
                for (JsonElement e : array(data)) {
                    JsonObject profile = object(e);
                    require(profile, "id", "bindings", "instances");
                    array(profile.get("bindings"));
                    for (JsonElement item : array(profile.get("instances"))) {
                        JsonObject instance = object(item);
                        require(instance, "id", "fingerprints");
                        object(instance.get("fingerprints"));
                    }
                }
            }
            case "waypoints" -> { for (JsonElement e : array(data)) waypointStructure(e); }
            case "groups" -> { for (JsonElement e : array(data)) object(e); }
            case "routes" -> {
                for (JsonElement e : array(data)) {
                    JsonObject route = object(e);
                    for (JsonElement point : array(route.get("points"))) waypointStructure(point);
                }
            }
            case "track" -> {
                JsonObject track = object(data);
                for (JsonElement segment : array(track.get("segments")))
                    for (JsonElement point : array(segment)) require(object(point), "x", "y", "z");
            }
            default -> throw new IOException("Unknown data kind");
        }
    }
    static void validateWaypoint(Waypoint p) throws IOException {
        if (p == null || p.id == null || p.id.isBlank() || p.name == null || p.dimension == null || p.dimension.isBlank() || p.group == null || p.deletedAt < 0 || !Double.isFinite(p.x) || !Double.isFinite(p.z) || (p.y != null && !Double.isFinite(p.y))) throw new IOException("Invalid waypoint");
    }
    private static void validateProfiles(List<?> profiles) throws IOException {
        Set<String> profileIds = new HashSet<>(), instanceIds = new HashSet<>(), bindings = new HashSet<>();
        for (Object item : profiles) {
            WorldProfile profile = (WorldProfile) item;
            if (profile == null || !profileIds.add(id(profile.id)) || profile.name == null || profile.bindings == null || profile.instances == null) throw new IOException("Invalid profile");
            for (String binding : profile.bindings) if (binding == null || binding.isBlank() || !bindings.add(binding)) throw new IOException("Invalid binding");
            for (MapInstance instance : profile.instances) {
                if (instance == null || !instanceIds.add(id(instance.id)) || instance.name == null || instance.fingerprints == null) throw new IOException("Invalid instance");
                for (var entry : instance.fingerprints.entrySet())
                    if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null || entry.getValue().stream().anyMatch(v -> v == null || v.isBlank())) throw new IOException("Invalid fingerprints");
            }
        }
    }
    private static void validateObjects(Object value, String kind) throws IOException {
        if (value == null) throw new IOException("Missing data");
        switch (kind) {
            case "profiles" -> validateProfiles((List<?>) value);
            case "waypoints" -> { for (Object point : (List<?>) value) validateWaypoint((Waypoint) point); }
            case "groups" -> {
                for (Object item : (List<?>) value) {
                    WaypointManager.Group group = (WaypointManager.Group) item;
                    if (group == null || group.name == null) throw new IOException("Invalid group");
                }
            }
            case "routes" -> {
                for (Object item : (List<?>) value) {
                    Route route = (Route) item;
                    if (route == null || route.id == null || route.id.isBlank() || route.name == null || route.points == null || route.current < 0 || route.current > route.points.size()) throw new IOException("Invalid route");
                    for (Waypoint point : route.points) validateWaypoint(point);
                }
            }
            case "track" -> {
                Track track = (Track) value;
                if (track.segments == null || track.maxPoints < 1) throw new IOException("Invalid track");
                for (List<Track.Point> segment : track.segments) {
                    if (segment == null) throw new IOException("Invalid track segment");
                    for (Track.Point point : segment)
                        if (point == null || point.dimension() == null || point.dimension().isBlank() || !Double.isFinite(point.x()) || !Double.isFinite(point.y()) || !Double.isFinite(point.z())) throw new IOException("Invalid track point");
                }
            }
            default -> throw new IOException("Unknown data kind");
        }
    }
    public synchronized List<WorldProfile> profiles() throws IOException {
        if (profiles == null) profiles = Files.exists(profilesPath()) ? loadValidated(profilesPath(), "profiles", new TypeToken<List<WorldProfile>>() {}.getType()) : new ArrayList<>();
        return profiles;
    }
    public synchronized WorldProfile createProfile(String name, String binding) throws IOException { WorldProfile p = new WorldProfile(); p.name = Objects.requireNonNull(name); if (binding != null && !binding.isBlank()) bind(p, binding); profiles().add(p); return p; }
    public synchronized MapInstance createInstance(WorldProfile profile, String name) throws IOException { if (!profiles().contains(profile)) throw new IllegalArgumentException("Unknown profile"); MapInstance i = new MapInstance(); i.name = Objects.requireNonNull(name); profile.instances.add(i); return i; }
    public synchronized void saveProfiles() throws IOException { write(profilesPath(), "profiles", profiles()); }
    public synchronized List<Waypoint> loadWaypoints(String instance) throws IOException { Path p = data(instance, "waypoints"); return Files.exists(p) ? loadValidated(p, "waypoints", new TypeToken<List<Waypoint>>() {}.getType()) : new ArrayList<>(); }
    public synchronized void saveWaypoints(String instance, List<Waypoint> points) throws IOException { write(data(instance, "waypoints"), "waypoints", points); }
    public synchronized List<WaypointManager.Group> loadGroups(String instance) throws IOException { Path p = data(instance, "groups"); return Files.exists(p) ? loadValidated(p, "groups", new TypeToken<List<WaypointManager.Group>>() {}.getType()) : new ArrayList<>(List.of(new WaypointManager.Group(WaypointManager.GROUP_COMMON), new WaypointManager.Group(WaypointManager.GROUP_DEATHS), new WaypointManager.Group(WaypointManager.GROUP_TEMPORARY), new WaypointManager.Group(WaypointManager.GROUP_ARCHIVED_DEATHS))); }
    public synchronized void saveGroups(String instance, List<WaypointManager.Group> groups) throws IOException { write(data(instance, "groups"), "groups", groups); }
    public synchronized List<Route> loadRoutes(String instance) throws IOException { Path p = data(instance, "routes"); return Files.exists(p) ? loadValidated(p, "routes", new TypeToken<List<Route>>() {}.getType()) : new ArrayList<>(); }
    public synchronized void saveRoutes(String instance, List<Route> routes) throws IOException { write(data(instance, "routes"), "routes", routes); }
    public synchronized Track loadTrack(String instance) throws IOException { Path p = data(instance, "track"); return Files.exists(p) ? loadValidated(p, "track", Track.class) : new Track(); }
    public synchronized void saveTrack(String instance, Track track) throws IOException { write(data(instance, "track"), "track", track); }
    public synchronized void restoreBackup(String instance, String kind) throws IOException {
        if (!Set.of("waypoints", "groups", "routes", "track").contains(kind)) throw new IllegalArgumentException("Unknown data kind");
        Path path = data(instance, kind), backup = path.resolveSibling(path.getFileName() + ".bak"); validate(backup, kind);
        if (Files.exists(path)) try { read(path); } catch (UnsupportedVersionException e) { throw e; } catch (IOException corrupt) { /* explicit recovery of corrupt data */ }
        // Preserve the backup and install a validated copy even when the primary is corrupt.
        Path tmp = Files.createTempFile(path.getParent(), ".restore-", ".tmp");
        try { Files.copy(backup, tmp, REPLACE_EXISTING); try (FileChannel c = FileChannel.open(tmp, WRITE)) { c.force(true); } atomicMove(tmp, path, true); } finally { Files.deleteIfExists(tmp); }
    }
    public synchronized void restoreProfilesBackup() throws IOException { Path p = profilesPath(), b = p.resolveSibling("profiles.json.bak"); validate(b, "profiles"); if (Files.exists(p)) try { read(p); } catch (UnsupportedVersionException e) { throw e; } catch (IOException corrupt) { /* explicit recovery */ } Path t = Files.createTempFile(root, ".restore-", ".tmp"); try { Files.copy(b,t,REPLACE_EXISTING); try (FileChannel c = FileChannel.open(t, WRITE)) { c.force(true); } atomicMove(t,p,true); profiles = null; } finally { Files.deleteIfExists(t); } }
    public synchronized void bind(WorldProfile profile, String binding) throws IOException { Objects.requireNonNull(binding); if (binding.isBlank()) throw new IllegalArgumentException("Empty binding"); for (WorldProfile p : profiles()) if (p != profile && p.bindings.contains(binding)) throw new IllegalArgumentException("Binding already belongs to another profile"); if (!profile.bindings.contains(binding)) profile.bindings.add(binding); }
    public synchronized List<MapInstance> match(WorldProfile p, String dimension, String fingerprint) { if (dimension == null || fingerprint == null || fingerprint.isBlank()) return List.of(); return p.instances.stream().filter(i -> i.fingerprints.getOrDefault(dimension, List.of()).contains(fingerprint)).toList(); }
    public synchronized void addFingerprint(MapInstance instance, String dimension, String fingerprint) { if (dimension == null || dimension.isBlank() || fingerprint == null || fingerprint.isBlank()) throw new IllegalArgumentException("Empty fingerprint"); List<String> values = instance.fingerprints.computeIfAbsent(dimension, k -> new ArrayList<>()); if (!values.contains(fingerprint)) values.add(fingerprint); }
    public record MergePreview(List<String> duplicateBindings, List<String> duplicateInstanceIds) {}
    public synchronized MergePreview previewMerge(WorldProfile target, WorldProfile source) { Set<String> ids = new HashSet<>(); target.instances.forEach(i -> ids.add(i.id)); return new MergePreview(source.bindings.stream().filter(target.bindings::contains).toList(), source.instances.stream().map(i -> i.id).filter(ids::contains).toList()); }
    /** Backup both profiles and instance files before modifying metadata. */
    public synchronized void merge(WorldProfile target, WorldProfile source, Path backupZip) throws IOException {
        if (target == source || !profiles().contains(target) || !profiles().contains(source)) throw new IllegalArgumentException("Unknown or identical profiles");
        if (!previewMerge(target, source).duplicateInstanceIds().isEmpty()) throw new IOException("Conflicting instance IDs");
        exportProfiles(List.of(target, source), backupZip);
        List<String> oldBindings = new ArrayList<>(target.bindings); List<MapInstance> oldInstances = new ArrayList<>(target.instances); int index = profiles.indexOf(source);
        try { for (String b : source.bindings) if (!target.bindings.contains(b)) target.bindings.add(b); target.instances.addAll(source.instances); profiles.remove(source); saveProfiles(); }
        catch (IOException | RuntimeException e) { target.bindings.clear(); target.bindings.addAll(oldBindings); target.instances.clear(); target.instances.addAll(oldInstances); if (!profiles.contains(source)) profiles.add(index, source); throw e; }
    }
    public synchronized void exportProfile(WorldProfile profile, Path destination) throws IOException { exportProfiles(List.of(profile), destination); }
    /** Explicit UI confirmation is required by the caller; a complete archive is created first. */
    public synchronized void deleteProfile(WorldProfile profile, Path backupZip) throws IOException {
        if (!profiles().contains(profile)) throw new IOException("Unknown profile");
        exportProfiles(List.of(profile),backupZip,true);
        Path staging=Files.createTempDirectory(root,".deleted-profile-");
        Map<Path,Path> moved=new LinkedHashMap<>(); int index=profiles.indexOf(profile);
        try {
            for (MapInstance instance:profile.instances) for (Path original:instanceTrees(instance.id, true)) {
                if (!Files.exists(original)) continue;
                Path target=staging.resolve(UUID.randomUUID().toString()); atomicMove(original,target,false); moved.put(original,target);
            }
            profiles.remove(profile);
            try { saveProfiles(); }
            catch (IOException | RuntimeException ex) { profiles.add(index,profile); throw ex; }
        } catch (IOException | RuntimeException ex) {
            for (var entry:moved.entrySet()) {
                try {
                    if (Files.exists(entry.getValue())) {
                        failureHook.check("delete-restore", entry.getKey());
                        Files.createDirectories(entry.getKey().getParent()); atomicMove(entry.getValue(),entry.getKey(),false);
                    }
                } catch (IOException | RuntimeException restore) { ex.addSuppressed(restore); }
            }
            try (var remaining = Files.list(staging)) { if (remaining.findAny().isEmpty()) Files.deleteIfExists(staging); }
            catch (IOException ignored) { }
            throw ex;
        }
        try { failureHook.check("delete-cleanup", staging); deleteTree(staging); }
        catch (IOException | RuntimeException cleanup) { LOG.log(System.Logger.Level.WARNING, "Could not remove deleted profile staging directory " + staging, cleanup); }
    }
    private List<Path> instanceTrees(String instance, boolean includeRenderTiles) {
        Path personal = instanceDir(instance);
        String owner = hash(instance);
        Path terrain = root.resolve("terrain").resolve(owner);
        return includeRenderTiles ? List.of(personal, terrain, root.resolve("render-tiles").resolve(owner)) : List.of(personal, terrain);
    }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static boolean canonicalInt(String value, boolean nonnegative) {
        try { int n = Integer.parseInt(value); return (!nonnegative || n >= 0) && Integer.toString(n).equals(value); } catch (NumberFormatException e) { return false; }
    }
    private static final java.util.regex.Pattern HASH = java.util.regex.Pattern.compile("[0-9a-f]{64}"),
            LAYER_DIR = java.util.regex.Pattern.compile("layer_([0-9]+)_h([0-9]+)"),
            BOUNDS_FILE = java.util.regex.Pattern.compile("bounds\\.h([0-9]+)\\.summary"),
            REGION_FILE = java.util.regex.Pattern.compile("(-?[0-9]+)_(-?[0-9]+)(?:\\.ywm|\\.h([0-9]+)\\.summary)");
    private static boolean terrainName(String name) {
        String[] p = name.split("/", -1);
        if (p.length == 4 && p[0].equals("terrain") && HASH.matcher(p[1]).matches() && HASH.matcher(p[2]).matches()) return p[3].equals("dimension.meta");
        if (p.length != 5 || !p[0].equals("terrain") || !HASH.matcher(p[1]).matches() || !HASH.matcher(p[2]).matches()) return false;
        if (!p[3].equals("surface")) {
            java.util.regex.Matcher m = LAYER_DIR.matcher(p[3]);
            if (!m.matches() || !canonicalInt(m.group(1), true) || !canonicalInt(m.group(2), true)) return false;
            int height = Integer.parseInt(m.group(2)); if (height < 1 || height > 256) return false;
        }
        java.util.regex.Matcher bounds = BOUNDS_FILE.matcher(p[4]);
        if (bounds.matches()) {
            if (!canonicalInt(bounds.group(1), true)) return false;
            int height = Integer.parseInt(bounds.group(1));
            return height >= 1 && height <= 256 && (p[3].equals("surface") || p[3].endsWith("_h" + height));
        }
        java.util.regex.Matcher m = REGION_FILE.matcher(p[4]);
        if (!m.matches() || !canonicalInt(m.group(1), false) || !canonicalInt(m.group(2), false)) return false;
        if (m.group(3) == null) return true;
        if (!canonicalInt(m.group(3), true)) return false;
        int height = Integer.parseInt(m.group(3));
        return height >= 1 && height <= 256 && (p[3].equals("surface") || p[3].endsWith("_h" + height));
    }
    private static boolean ignorableFile(Path f) {
        String name = f.getFileName().toString();
        return name.endsWith(".tmp") || name.equals(".DS_Store") || name.equals("Thumbs.db") || name.equals("desktop.ini");
    }
    private static boolean instanceEntry(String name) {
        String[] p = name.split("/", -1);
        if (p.length == 3 && p[0].equals("instances") && p[1].matches("[A-Za-z0-9_-]{1,128}"))
            return p[2].matches("(?:waypoints|groups|routes|track)\\.json(?:\\.bak)?");
        if (p.length == 4 && p[0].equals("instances") && p[1].matches("[A-Za-z0-9_-]{1,128}") && p[2].equals("tracks"))
            return p[3].matches("[A-Za-z0-9._-]{1,160}\\.json");
        return false;
    }
    private static void exportTree(ZipOutputStream zip, Path dir, String prefix, boolean terrain, long[] limits) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unsafe archive directory: " + dir);
        try (var walk = Files.walk(dir)) {
            for (Path f : walk.toList()) {
                if (Files.isSymbolicLink(f)) throw new IOException("Symbolic link in archive source: " + f);
                if (Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) continue;
                if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unsafe archive file: " + f);
                if (ignorableFile(f)) continue;
                String entry = prefix + dir.relativize(f).toString().replace(File.separatorChar, '/');
                if (terrain && !terrainName(entry)) throw new IOException("Invalid terrain path: " + entry);
                long size = Files.size(f); if (size > MAX_FILE || (limits[0] += size) > MAX_ARCHIVE || ++limits[1] > 10000) throw new IOException("Archive too large");
                zip.putNextEntry(new ZipEntry(entry)); Files.copy(f, zip); zip.closeEntry();
            }
        }
    }
    private void exportProfiles(List<WorldProfile> selected, Path destination) throws IOException {
        exportProfiles(selected, destination, false);
    }
    private void exportProfiles(List<WorldProfile> selected, Path destination, boolean deleting) throws IOException {
        if (Files.exists(destination)) throw new FileAlreadyExistsException(destination.toString());
        if (Files.isSymbolicLink(root.resolve("instances")) || Files.isSymbolicLink(root.resolve("terrain"))) throw new IOException("Unsafe archive source directory");
        Path parent = destination.toAbsolutePath().normalize().getParent(); Files.createDirectories(parent); Path realParent = parent.toRealPath();
        Set<String> seen = new HashSet<>();
        for (WorldProfile p : selected) for (MapInstance i : p.instances) {
            String iid = id(i.id); if (!seen.add(iid)) throw new IOException("Duplicate instance ID");
            for (Path dir : instanceTrees(iid, deleting)) {
                if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) && realParent.startsWith(dir.toRealPath())) throw new IOException("Export destination is inside exported data: " + destination);
            }
        }
        Path temp = Files.createTempFile(parent, ".export-", ".tmp");
        try {
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(temp))) {
                byte[] manifest = bytes(selected); if (manifest.length > MAX_FILE) throw new IOException("Manifest too large");
                zip.putNextEntry(new ZipEntry("profiles.json")); zip.write(manifest); zip.closeEntry(); long[] limits = {manifest.length, 1};
                for (WorldProfile p : selected) for (MapInstance i : p.instances) { String iid = id(i.id), hashed = hash(iid);
                    exportTree(zip, instanceDir(iid), "instances/" + iid + "/", false, limits);
                    exportTree(zip, root.resolve("terrain").resolve(hashed), "terrain/" + hashed + "/", true, limits);
                }
            }
            try (FileChannel c = FileChannel.open(temp, WRITE)) { c.force(true); }
            atomicMove(temp, destination, false);
        } finally { Files.deleteIfExists(temp); }
    }
    /** Import is staged and rejects IDs/bindings that already exist. No archive path can escape staging. */
    public synchronized List<WorldProfile> importArchive(Path archive) throws IOException {
        Files.createDirectories(root); Path staging = Files.createTempDirectory(root, ".import-"); List<Path> installed = new ArrayList<>();
        Throwable failure = null;
        try {
            long total = 0; int count = 0; Set<String> names = new HashSet<>();
            try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive))) {
                ZipEntry entry; byte[] buffer = new byte[8192];
                while ((entry = zip.getNextEntry()) != null) {
                    String name = entry.getName(); if (++count > 10000 || name.indexOf('\\') >= 0 || name.startsWith("/") || !names.add(name)) throw new IOException("Unsafe archive entry");
                    String clean = entry.isDirectory() && name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
                    Path relative = Path.of(clean); Path out = staging.resolve(relative).normalize(); if (!out.startsWith(staging) || out.equals(staging) || !relative.normalize().toString().replace(File.separatorChar, '/').equals(clean)) throw new IOException("Unsafe archive path");
                    if (entry.isDirectory()) {
                        if (!clean.matches("instances(?:/[A-Za-z0-9_-]{1,128}(?:/tracks)?)?") && !clean.matches("terrain(?:/[0-9a-f]{64}(?:/[0-9a-f]{64}(?:/(?:surface|layer_[0-9]+_h[0-9]+))?)?)?")) throw new IOException("Unexpected archive directory: " + name);
                        if (zip.read() != -1) throw new IOException("Directory entry contains data");
                        Files.createDirectories(out); continue;
                    }
                    if (!name.equals("profiles.json") && !instanceEntry(name) && !terrainName(name)) throw new IOException("Unexpected archive entry: " + name);
                    Files.createDirectories(out.getParent()); long size = 0;
                    try (OutputStream os = Files.newOutputStream(out, CREATE_NEW)) { int n; while ((n = zip.read(buffer)) != -1) { size += n; total += n; if (size > MAX_FILE || total > MAX_ARCHIVE) throw new IOException("Archive too large"); os.write(buffer,0,n); } }
                }
            }
            Path manifest = staging.resolve("profiles.json"); if (!Files.isRegularFile(manifest)) throw new IOException("Missing manifest");
            List<WorldProfile> imported = loadValidated(manifest, "profiles", typeFor("profiles"));
            Set<String> profileIds = new HashSet<>(), instanceIds = new HashSet<>(), instanceIdsLower = new HashSet<>(), bindings = new HashSet<>();
            for (WorldProfile p : profiles()) { profileIds.add(id(p.id)); bindings.addAll(p.bindings); for (MapInstance i : p.instances) { String iid = id(i.id); instanceIds.add(iid); instanceIdsLower.add(iid.toLowerCase(Locale.ROOT)); } }
            Set<String> importedInstances = new HashSet<>();
            for (WorldProfile p : imported) {
                if (p == null || !profileIds.add(id(p.id)) || p.bindings == null || p.instances == null) throw new IOException("Invalid or conflicting profile");
                for (String b : p.bindings) if (b == null || b.isBlank() || !bindings.add(b)) throw new IOException("Conflicting binding");
                for (MapInstance i : p.instances) { if (i == null || !instanceIds.add(id(i.id)) || !instanceIdsLower.add(i.id.toLowerCase(Locale.ROOT)) || i.fingerprints == null) throw new IOException("Conflicting instance"); importedInstances.add(i.id); if (Files.exists(instanceDir(i.id), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Instance directory exists"); }
            }
            Path dirs = staging.resolve("instances"); if (Files.exists(dirs)) try (var children = Files.list(dirs)) { for (Path dir : children.toList()) if (!Files.isDirectory(dir) || !importedInstances.contains(dir.getFileName().toString())) throw new IOException("Unreferenced instance data"); }
            Path terrain = staging.resolve("terrain"); Set<String> hashes = new HashSet<>(); for (String iid : importedInstances) hashes.add(hash(iid));
            if (Files.exists(terrain)) try (var walk = Files.walk(terrain)) { for (Path f : walk.toList()) {
                if (f.equals(terrain)) continue;
                Path relative = terrain.relativize(f); if (!hashes.contains(relative.getName(0).toString())) throw new IOException("Unreferenced terrain data");
                if (Files.isRegularFile(f) && !terrainName("terrain/" + relative.toString().replace(File.separatorChar, '/'))) throw new IOException("Invalid terrain path");
                if (Files.isDirectory(f)) {
                    int depth = relative.getNameCount(); if (depth > 3) throw new IOException("Invalid terrain directory");
                    if (depth == 2 && !relative.getName(1).toString().matches("[0-9a-f]{64}")) throw new IOException("Invalid dimension hash");
                    if (depth == 3 && !terrainName("terrain/" + relative.toString().replace(File.separatorChar, '/') + "/0_0.ywm")) throw new IOException("Invalid terrain layer");
                }
            } }
            for (String iid : importedInstances) for (String kind : List.of("waypoints", "groups", "routes", "track")) for (String suffix : List.of(".json", ".json.bak")) { Path f = staging.resolve("instances").resolve(iid).resolve(kind + suffix); if (Files.exists(f)) validate(f, kind); }
            for (String h : hashes) if (Files.exists(terrain.resolve(h)) && Files.exists(root.resolve("terrain").resolve(h), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Terrain directory exists");
            if (Files.isSymbolicLink(root.resolve("instances")) || Files.isSymbolicLink(root.resolve("terrain"))) throw new IOException("Unsafe destination directory");
            Files.createDirectories(root.resolve("instances"));
            for (String iid : importedInstances) { Path from = staging.resolve("instances").resolve(iid); if (Files.exists(from)) { Path to = instanceDir(iid); atomicMove(from,to,false); installed.add(to); } }
            if (Files.exists(terrain)) { Files.createDirectories(root.resolve("terrain")); for (String h : hashes) { Path from = terrain.resolve(h); if (Files.exists(from)) { Path to = root.resolve("terrain").resolve(h); atomicMove(from, to, false); installed.add(to); } } }
            profiles.addAll(imported);
            try { saveProfiles(); } catch (IOException | RuntimeException e) { profiles.removeAll(imported); throw e; }
            return imported;
        } catch (IOException | RuntimeException e) {
            Throwable primary = e instanceof IllegalArgumentException ? new IOException("Invalid archive", e) : e;
            failure = primary;
            for (Path path : installed) {
                try { deleteTree(path); } catch (IOException | RuntimeException cleanup) { primary.addSuppressed(cleanup); }
            }
            if (primary instanceof IOException io) throw io;
            throw (RuntimeException) primary;
        } finally {
            // The import is already committed here; a leftover staging directory must not report it as failed.
            if (failure == null) try { deleteTree(staging); } catch (IOException | RuntimeException cleanup) { LOG.log(System.Logger.Level.WARNING, "Could not remove import staging directory " + staging, cleanup); }
            else try { deleteTree(staging); } catch (IOException | RuntimeException cleanup) { failure.addSuppressed(cleanup); }
        }
    }
    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        IOException failure = null;
        try (var walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                try { Files.deleteIfExists(path); }
                catch (IOException e) { if (failure == null) failure = e; else failure.addSuppressed(e); }
            }
        }
        if (failure != null) throw failure;
    }
}
