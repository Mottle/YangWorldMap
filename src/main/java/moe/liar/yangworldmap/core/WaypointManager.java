package moe.liar.yangworldmap.core;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

/** In-memory editing; caller persists the collection after each successful edit. */
public class WaypointManager {
    public static final long TRASH_RETENTION = Duration.ofDays(30).toMillis();
    /** Built-in group keys. They are persisted as-is and translated for display by the UI. */
    public static final String GROUP_COMMON = "常用", GROUP_DEATHS = "死亡", GROUP_TEMPORARY = "临时", GROUP_ARCHIVED_DEATHS = "死亡归档";
    public static class Group { public String name; public boolean enabled = true; public Group() {} public Group(String name) { this.name = name; } }
    private final List<Waypoint> points;
    public WaypointManager(List<Waypoint> points) { this.points = Objects.requireNonNull(points); }
    public List<Waypoint> active() { return points.stream().filter(p -> p.deletedAt == 0).toList(); }
    public List<Waypoint> trash() { return points.stream().filter(p -> p.deletedAt != 0).toList(); }
    public void delete(Collection<String> ids, long now) { if (now <= 0) throw new IllegalArgumentException("Invalid time"); points.stream().filter(p -> ids.contains(p.id) && p.deletedAt == 0).forEach(p -> { p.deletedAt = now; p.updatedAt = now; }); }
    public void restore(Collection<String> ids, long now) { points.stream().filter(p -> ids.contains(p.id) && p.deletedAt != 0).forEach(p -> { p.deletedAt = 0; p.updatedAt = now; }); }
    public int purge(long now) { int before = points.size(); points.removeIf(p -> p.deletedAt > 0 && now >= p.deletedAt && now - p.deletedAt >= TRASH_RETENTION); return before - points.size(); }
    public void move(Collection<String> ids, String group, long now) { Objects.requireNonNull(group, "group"); points.stream().filter(p -> ids.contains(p.id) && p.deletedAt == 0).forEach(p -> { p.group = group; p.updatedAt = now; }); }
    public List<Waypoint> search(String query) { String q = query.toLowerCase(Locale.ROOT); return active().stream().filter(p -> (Objects.toString(p.name, "") + " " + Objects.toString(p.group, "") + " " + Objects.toString(p.note, "")).toLowerCase(Locale.ROOT).contains(q)).toList(); }
    public List<Waypoint> visible(String dimension, Map<String, Boolean> groups) { return active().stream().filter(p -> p.enabled && Objects.equals(p.dimension, dimension) && groups.getOrDefault(p.group, true)).toList(); }
    /** Caller supplies a durable unique death event ID to deduplicate across reconnects. */
    public Waypoint recordDeath(String eventId, String name, String dimension, double x, double y, double z, long now, int retain) {
        Objects.requireNonNull(eventId); if (eventId.isBlank() || retain < 0) throw new IllegalArgumentException();
        String id = "death:" + eventId;
        for (Waypoint p : points) if (id.equals(p.id)) return p;
        Waypoint p = new Waypoint(); p.id = id; p.name = name; p.dimension = dimension; p.x = x; p.y = y; p.z = z; p.ySource = "player"; p.group = GROUP_DEATHS; p.type = "death"; p.createdAt = p.updatedAt = now; points.add(p);
        List<Waypoint> deaths = points.stream().filter(w -> "death".equals(w.type) && GROUP_DEATHS.equals(w.group) && w.deletedAt == 0).sorted(Comparator.comparingLong((Waypoint w) -> w.createdAt).reversed().thenComparingInt(w -> w == p ? 0 : 1)).collect(Collectors.toList());
        for (int i = retain; i < deaths.size(); i++) { Waypoint old = deaths.get(i); old.group = GROUP_ARCHIVED_DEATHS; old.globalVisible = old.minimapVisible = old.worldVisible = false; old.updatedAt = now; }
        return p;
    }
}
