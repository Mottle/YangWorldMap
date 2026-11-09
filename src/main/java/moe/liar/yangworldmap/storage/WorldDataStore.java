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
    private static final int VERSION = 1;
    private static final long MAX_FILE = 64L * 1024 * 1024, MAX_ARCHIVE = 512L * 1024 * 1024;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    public static class UnsupportedVersionException extends IOException {
        public UnsupportedVersionException(String message) { super(message); }
    }
    private final Path root;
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
    public WorldDataStore(Path root) { this.root = root.toAbsolutePath().normalize(); }
    private Path profilesPath() { return root.resolve("profiles.json"); }
    private static String id(String id) { if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("Invalid internal ID"); return id; }
    private Path instanceDir(String instance) { return root.resolve("instances").resolve(id(instance)); }
    private Path data(String instance, String kind) { return instanceDir(instance).resolve(kind + ".json"); }
    public byte[] readRawProfiles() throws IOException { Path path = profilesPath(); if (Files.size(path) > MAX_FILE) throw new IOException("File too large"); return Files.readAllBytes(path); }
    /** Inspect an unsupported file without interpreting or modifying it. */
    public byte[] readRaw(String instance, String kind) throws IOException {
        if (!Set.of("waypoints", "groups", "routes", "track").contains(kind)) throw new IllegalArgumentException("Unknown data kind");
        Path path = data(instance, kind); if (Files.size(path) > MAX_FILE) throw new IOException("File too large"); return Files.readAllBytes(path);
    }
    private static JsonObject envelope(Object value) { JsonObject o = new JsonObject(); o.addProperty("version", VERSION); o.add("data", GSON.toJsonTree(value)); return o; }
    private static JsonElement read(Path path) throws IOException {
        if (Files.size(path) > MAX_FILE) throw new IOException("File too large: " + path);
        try (Reader r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            JsonObject o = JsonParser.parseReader(r).getAsJsonObject();
            JsonElement v = o.get("version");
            if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber() || !"1".equals(v.getAsString())) throw new UnsupportedVersionException("Unsupported data version: " + path);
            if (!o.has("data") || o.get("data").isJsonNull()) throw new IOException("Missing data: " + path);
            return o.get("data");
        } catch (JsonParseException | IllegalStateException | NumberFormatException e) { throw new IOException("Invalid data: " + path, e); }
    }
    private static byte[] bytes(Object o) { return GSON.toJson(envelope(o)).getBytes(StandardCharsets.UTF_8); }
    /** A backup is the previous complete version, never a partially written file. */
    private void write(Path path, String kind, Object value) throws IOException {
        byte[] bytes;
        try {
            // Gson omits null fields, so validate live waypoints before serialization as well.
            if ("waypoints".equals(kind) && value instanceof List<?> points)
                for (Object point : points) validateWaypoint((Waypoint) point);
            if ("routes".equals(kind) && value instanceof List<?> routes)
                for (Object item : routes) if (item instanceof Route route && route.points != null)
                    for (Waypoint point : route.points) validateWaypoint(point);
            JsonObject encoded = envelope(value);
            validate(encoded.get("data"), kind, path);
            bytes = GSON.toJson(encoded).getBytes(StandardCharsets.UTF_8);
        } catch (JsonParseException | IllegalArgumentException | IllegalStateException | NullPointerException e) {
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
                try { Files.copy(path, backupTmp, REPLACE_EXISTING); try (FileChannel c = FileChannel.open(backupTmp, WRITE)) { c.force(true); } Files.move(backupTmp, path.resolveSibling(path.getFileName() + ".bak"), ATOMIC_MOVE, REPLACE_EXISTING); } finally { Files.deleteIfExists(backupTmp); }
            }
            Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING);
            // The bytes were validated before writing, so the new file needs no re-parse.
            verified.put(path, stamp(path));
        } finally { Files.deleteIfExists(tmp); }
    }
    private static <T> T decode(Path path, java.lang.reflect.Type type) throws IOException {
        return decode(read(path), type, path);
    }
    private static <T> T decode(JsonElement data, java.lang.reflect.Type type, Path path) throws IOException {
        try { T result = GSON.fromJson(data, type); if (result == null) throw new IOException("Missing data: " + path); return result; }
        catch (JsonParseException | IllegalStateException e) { throw new IOException("Invalid data: " + path, e); }
    }
    private static <T> T loadValidated(Path path, String kind, java.lang.reflect.Type type) throws IOException {
        JsonElement data = read(path);
        validate(data, kind, path);
        return decode(data, type, path);
    }
    private static JsonObject object(JsonElement e) throws IOException { if (e == null || !e.isJsonObject()) throw new IOException("Expected object"); return e.getAsJsonObject(); }
    private static JsonArray array(JsonElement e) throws IOException { if (e == null || !e.isJsonArray()) throw new IOException("Expected array"); return e.getAsJsonArray(); }
    private static boolean present(JsonObject o, String field) { return o.has(field) && !o.get(field).isJsonNull(); }
    static void validateWaypoint(Waypoint p) throws IOException {
        if (p == null || p.id == null || p.id.isBlank() || p.name == null || p.dimension == null || p.dimension.isBlank() || p.group == null || !Double.isFinite(p.x) || !Double.isFinite(p.z) || (p.y != null && !Double.isFinite(p.y))) throw new IOException("Invalid waypoint");
    }
    private static void waypoint(JsonElement e) throws IOException {
        JsonObject o = object(e);
        if (!present(o, "x") || !present(o, "z")) throw new IOException("Missing waypoint coordinates");
        validateWaypoint(GSON.fromJson(o, Waypoint.class));
    }
    private static void validate(Path path, String kind) throws IOException {
        validate(read(path), kind, path);
    }
    private static void validate(JsonElement data, String kind, Path path) throws IOException {
        try {
            switch (kind) {
                case "profiles" -> {
                    Set<String> profileIds = new HashSet<>(), instanceIds = new HashSet<>(), bindings = new HashSet<>();
                    for (JsonElement e : array(data)) {
                        JsonObject p = object(e); if (!p.has("id") || !p.has("bindings") || !p.has("instances")) throw new IOException("Invalid profile");
                        WorldProfile profile = GSON.fromJson(p, WorldProfile.class);
                        if (!profileIds.add(id(profile.id)) || profile.name == null || profile.bindings == null || profile.instances == null) throw new IOException("Invalid profile");
                        for (String b : profile.bindings) if (b == null || b.isBlank() || !bindings.add(b)) throw new IOException("Invalid binding");
                        for (JsonElement item : array(p.get("instances"))) {
                            JsonObject i = object(item); if (!i.has("id") || !i.has("fingerprints")) throw new IOException("Invalid instance");
                            MapInstance instance = GSON.fromJson(i, MapInstance.class); if (!instanceIds.add(id(instance.id))) throw new IOException("Duplicate instance");
                            if (instance.name == null || instance.fingerprints == null) throw new IOException("Invalid instance");
                            for (var entry : instance.fingerprints.entrySet()) if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null || entry.getValue().stream().anyMatch(v -> v == null || v.isBlank())) throw new IOException("Invalid fingerprints");
                        }
                    }
                    decode(data, new TypeToken<List<WorldProfile>>() {}.getType(), path);
                }
                case "waypoints" -> { for (JsonElement e : array(data)) waypoint(e); decode(data, new TypeToken<List<Waypoint>>() {}.getType(), path); }
                case "groups" -> { for (JsonElement e : array(data)) { WaypointManager.Group g = GSON.fromJson(object(e), WaypointManager.Group.class); if (g.name == null) throw new IOException("Invalid group"); } decode(data, new TypeToken<List<WaypointManager.Group>>() {}.getType(), path); }
                case "routes" -> { for (JsonElement e : array(data)) { JsonObject o = object(e); for (JsonElement point : array(o.get("points"))) waypoint(point); Route r = GSON.fromJson(o, Route.class); if (r.id == null || r.id.isBlank() || r.name == null || r.points == null || r.current < 0 || r.current > r.points.size()) throw new IOException("Invalid route"); } decode(data, new TypeToken<List<Route>>() {}.getType(), path); }
                case "track" -> { JsonObject o = object(data); for (JsonElement segment : array(o.get("segments"))) for (JsonElement point : array(segment)) { JsonObject po = object(point); if (!present(po, "x") || !present(po, "y") || !present(po, "z")) throw new IOException("Invalid track point"); Track.Point p = GSON.fromJson(po, Track.Point.class); if (p.dimension() == null || p.dimension().isBlank() || !Double.isFinite(p.x()) || !Double.isFinite(p.y()) || !Double.isFinite(p.z())) throw new IOException("Invalid track point"); } Track t = decode(data, Track.class, path); if (t.segments == null || t.maxPoints < 1) throw new IOException("Invalid track"); }
                default -> throw new IOException("Unknown data kind");
            }
        } catch (JsonParseException | IllegalStateException | IllegalArgumentException | NullPointerException e) { throw new IOException("Invalid " + kind + " data: " + path, e); }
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
        try { Files.copy(backup, tmp, REPLACE_EXISTING); try (FileChannel c = FileChannel.open(tmp, WRITE)) { c.force(true); } Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING); } finally { Files.deleteIfExists(tmp); }
    }
    public synchronized void restoreProfilesBackup() throws IOException { Path p = profilesPath(), b = p.resolveSibling("profiles.json.bak"); validate(b, "profiles"); if (Files.exists(p)) try { read(p); } catch (UnsupportedVersionException e) { throw e; } catch (IOException corrupt) { /* explicit recovery */ } Path t = Files.createTempFile(root, ".restore-", ".tmp"); try { Files.copy(b,t,REPLACE_EXISTING); try (FileChannel c = FileChannel.open(t, WRITE)) { c.force(true); } Files.move(t,p,ATOMIC_MOVE,REPLACE_EXISTING); profiles = null; } finally { Files.deleteIfExists(t); } }
    public synchronized void bind(WorldProfile profile, String binding) throws IOException { Objects.requireNonNull(binding); if (binding.isBlank()) throw new IllegalArgumentException("Empty binding"); for (WorldProfile p : profiles()) if (p != profile && p.bindings.contains(binding)) throw new IllegalArgumentException("Binding already belongs to another profile"); if (!profile.bindings.contains(binding)) profile.bindings.add(binding); }
    public List<MapInstance> match(WorldProfile p, String dimension, String fingerprint) { if (dimension == null || fingerprint == null || fingerprint.isBlank()) return List.of(); return p.instances.stream().filter(i -> i.fingerprints.getOrDefault(dimension, List.of()).contains(fingerprint)).toList(); }
    public void addFingerprint(MapInstance instance, String dimension, String fingerprint) { if (dimension == null || dimension.isBlank() || fingerprint == null || fingerprint.isBlank()) throw new IllegalArgumentException("Empty fingerprint"); List<String> values = instance.fingerprints.computeIfAbsent(dimension, k -> new ArrayList<>()); if (!values.contains(fingerprint)) values.add(fingerprint); }
    public record MergePreview(List<String> duplicateBindings, List<String> duplicateInstanceIds) {}
    public MergePreview previewMerge(WorldProfile target, WorldProfile source) { Set<String> ids = new HashSet<>(); target.instances.forEach(i -> ids.add(i.id)); return new MergePreview(source.bindings.stream().filter(target.bindings::contains).toList(), source.instances.stream().map(i -> i.id).filter(ids::contains).toList()); }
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
        exportProfile(profile,backupZip);
        Path staging=Files.createTempDirectory(root,".deleted-profile-");
        Map<Path,Path> moved=new LinkedHashMap<>(); int index=profiles.indexOf(profile);
        try {
            for (MapInstance instance:profile.instances) for (Path original:List.of(instanceDir(instance.id),root.resolve("terrain").resolve(hash(instance.id)))) {
                if (!Files.exists(original)) continue;
                Path target=staging.resolve(UUID.randomUUID().toString()); Files.move(original,target,ATOMIC_MOVE); moved.put(original,target);
            }
            profiles.remove(profile);
            try { saveProfiles(); }
            catch (IOException | RuntimeException ex) { profiles.add(index,profile); throw ex; }
        } catch (IOException | RuntimeException ex) {
            for (var entry:moved.entrySet()) if (Files.exists(entry.getValue())) {
                Files.createDirectories(entry.getKey().getParent()); Files.move(entry.getValue(),entry.getKey(),ATOMIC_MOVE);
            }
            throw ex;
        }
        deleteTree(staging);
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
    private static void exportTree(ZipOutputStream zip, Path dir, String prefix, boolean terrain, long[] limits) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unsafe archive directory: " + dir);
        try (var walk = Files.walk(dir)) {
            for (Path f : walk.toList()) {
                if (Files.isSymbolicLink(f)) throw new IOException("Symbolic link in archive source: " + f);
                if (Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) continue;
                if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unsafe archive file: " + f);
                String entry = prefix + dir.relativize(f).toString().replace(File.separatorChar, '/');
                if (terrain && !terrainName(entry)) throw new IOException("Invalid terrain path: " + entry);
                long size = Files.size(f); if (size > MAX_FILE || (limits[0] += size) > MAX_ARCHIVE || ++limits[1] > 10000) throw new IOException("Archive too large");
                zip.putNextEntry(new ZipEntry(entry)); Files.copy(f, zip); zip.closeEntry();
            }
        }
    }
    private void exportProfiles(List<WorldProfile> selected, Path destination) throws IOException {
        if (Files.exists(destination)) throw new FileAlreadyExistsException(destination.toString());
        if (Files.isSymbolicLink(root.resolve("instances")) || Files.isSymbolicLink(root.resolve("terrain"))) throw new IOException("Unsafe archive source directory");
        Path parent = destination.toAbsolutePath().normalize().getParent(); Files.createDirectories(parent); Path realParent = parent.toRealPath();
        Set<String> seen = new HashSet<>();
        for (WorldProfile p : selected) for (MapInstance i : p.instances) {
            String iid = id(i.id); if (!seen.add(iid)) throw new IOException("Duplicate instance ID");
            for (Path dir : List.of(instanceDir(iid), root.resolve("terrain").resolve(hash(iid)))) {
                if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) && realParent.startsWith(dir.toRealPath())) throw new IOException("Export destination is inside exported data: " + destination);
            }
        }
        Path temp = Files.createTempFile(parent, ".export-", ".tmp");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(temp))) {
            byte[] manifest = bytes(selected); if (manifest.length > MAX_FILE) throw new IOException("Manifest too large");
            zip.putNextEntry(new ZipEntry("profiles.json")); zip.write(manifest); zip.closeEntry(); long[] limits = {manifest.length, 1};
            for (WorldProfile p : selected) for (MapInstance i : p.instances) { String iid = id(i.id), hashed = hash(iid);
                exportTree(zip, instanceDir(iid), "instances/" + iid + "/", false, limits);
                exportTree(zip, root.resolve("terrain").resolve(hashed), "terrain/" + hashed + "/", true, limits);
            }
        } catch (IOException | RuntimeException e) { Files.deleteIfExists(temp); throw e; }
        try { Files.move(temp, destination, ATOMIC_MOVE); } finally { Files.deleteIfExists(temp); }
    }
    /** Import is staged and rejects IDs/bindings that already exist. No archive path can escape staging. */
    public synchronized List<WorldProfile> importArchive(Path archive) throws IOException {
        Files.createDirectories(root); Path staging = Files.createTempDirectory(root, ".import-"); List<Path> installed = new ArrayList<>();
        try {
            long total = 0; int count = 0; Set<String> names = new HashSet<>();
            try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive))) {
                ZipEntry entry; byte[] buffer = new byte[8192];
                while ((entry = zip.getNextEntry()) != null) {
                    String name = entry.getName(); if (++count > 10000 || name.indexOf('\\') >= 0 || name.startsWith("/") || !names.add(name)) throw new IOException("Unsafe archive entry");
                    String clean = entry.isDirectory() && name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
                    Path relative = Path.of(clean); Path out = staging.resolve(relative).normalize(); if (!out.startsWith(staging) || out.equals(staging) || !relative.normalize().toString().replace(File.separatorChar, '/').equals(clean)) throw new IOException("Unsafe archive path");
                    if (entry.isDirectory()) {
                        if (!clean.matches("instances(?:/[A-Za-z0-9_-]{1,128}(?:/[^/]+)*)?") && !clean.matches("terrain(?:/[0-9a-f]{64}(?:/[0-9a-f]{64}(?:/(?:surface|layer_[0-9]+_h[0-9]+))?)?)?")) throw new IOException("Unexpected archive directory: " + name);
                        if (zip.read() != -1) throw new IOException("Directory entry contains data");
                        Files.createDirectories(out); continue;
                    }
                    if (!name.equals("profiles.json") && !name.matches("instances/[A-Za-z0-9_-]{1,128}/[^/]+(?:/[^/]+)*") && !terrainName(name)) throw new IOException("Unexpected archive entry: " + name);
                    Files.createDirectories(out.getParent()); long size = 0;
                    try (OutputStream os = Files.newOutputStream(out, CREATE_NEW)) { int n; while ((n = zip.read(buffer)) != -1) { size += n; total += n; if (size > MAX_FILE || total > MAX_ARCHIVE) throw new IOException("Archive too large"); os.write(buffer,0,n); } }
                }
            }
            Path manifest = staging.resolve("profiles.json"); if (!Files.isRegularFile(manifest)) throw new IOException("Missing manifest");
            validate(manifest, "profiles");
            List<WorldProfile> imported = decode(manifest, new TypeToken<List<WorldProfile>>() {}.getType());
            Set<String> profileIds = new HashSet<>(), instanceIds = new HashSet<>(), bindings = new HashSet<>();
            for (WorldProfile p : profiles()) { profileIds.add(id(p.id)); bindings.addAll(p.bindings); for (MapInstance i : p.instances) instanceIds.add(id(i.id)); }
            Set<String> importedInstances = new HashSet<>();
            for (WorldProfile p : imported) {
                if (p == null || !profileIds.add(id(p.id)) || p.bindings == null || p.instances == null) throw new IOException("Invalid or conflicting profile");
                for (String b : p.bindings) if (b == null || b.isBlank() || !bindings.add(b)) throw new IOException("Conflicting binding");
                for (MapInstance i : p.instances) { if (i == null || !instanceIds.add(id(i.id)) || i.fingerprints == null) throw new IOException("Conflicting instance"); importedInstances.add(i.id); if (Files.exists(instanceDir(i.id), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Instance directory exists"); }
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
            for (String iid : importedInstances) { Path from = staging.resolve("instances").resolve(iid); if (Files.exists(from)) { Path to = instanceDir(iid); Files.move(from,to,ATOMIC_MOVE); installed.add(to); } }
            if (Files.exists(terrain)) { Files.createDirectories(root.resolve("terrain")); for (String h : hashes) { Path from = terrain.resolve(h); if (Files.exists(from)) { Path to = root.resolve("terrain").resolve(h); Files.move(from, to, ATOMIC_MOVE); installed.add(to); } } }
            profiles.addAll(imported);
            try { saveProfiles(); } catch (IOException | RuntimeException e) { profiles.removeAll(imported); throw e; }
            return imported;
        } catch (IOException | RuntimeException e) { for (Path path : installed) deleteTree(path); if (e instanceof IllegalArgumentException) throw new IOException("Invalid archive", e); throw e; }
        finally { deleteTree(staging); }
    }
    private static void deleteTree(Path root) throws IOException { if (!Files.exists(root)) return; try (var walk = Files.walk(root)) { for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); } }
}
