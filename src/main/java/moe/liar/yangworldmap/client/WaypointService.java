package moe.liar.yangworldmap.client;

import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.core.WaypointManager;
import moe.liar.yangworldmap.storage.WaypointExchange;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.IntStream;

/** Mutations of the active personal waypoint collection, including persistence. */
public final class WaypointService {
    private final MapClient client;

    WaypointService(MapClient client) { this.client = Objects.requireNonNull(client); }

    /** A conservative guard for an operation deferred by a confirmation dialog. */
    public static final class Snapshot {
        private final MapClient client;
        private final String instance;
        private final List<Waypoint> journey;
        private final long revision;
        private Snapshot(MapClient client) {
            this.client = client;
            instance = client.instanceId();
            journey = client.waypoints();
            revision = client.personalWaypointRevision();
        }
    }

    public Snapshot snapshot() { return new Snapshot(client); }
    public boolean writable() { return client.active() && !client.dataReadOnly(); }
    public boolean writable(Snapshot snapshot) {
        return snapshot != null && snapshot.client == client && writable() && snapshot.instance != null
                && Objects.equals(snapshot.instance, client.instanceId()) && snapshot.journey == client.waypoints()
                && snapshot.revision == client.personalWaypointRevision();
    }
    private MapClient.SaveResult persist() {
        client.markWaypointsChanged();
        return client.saveAllWaypoints() ? MapClient.SaveResult.SAVED : MapClient.SaveResult.ACCEPTED_PENDING;
    }
    public MapClient.SaveResult retry() {
        return client.saveActiveJourney();
    }
    public MapClient.SaveResult hide(Waypoint point) {
        if (!writable() || !client.waypoints().contains(point) || point.deletedAt != 0) return MapClient.SaveResult.REJECTED;
        point.enabled = false;
        point.updatedAt = System.currentTimeMillis();
        return persist();
    }
    MapClient.SaveResult setDeleted(Waypoint point, boolean deleted) {
        if (!writable() || !client.waypoints().contains(point)) return MapClient.SaveResult.REJECTED;
        long now = System.currentTimeMillis();
        point.deletedAt = deleted ? now : 0;
        point.updatedAt = now;
        return persist();
    }
    public MapClient.SaveResult purgeExpired(long now) {
        if (!writable()) return MapClient.SaveResult.REJECTED;
        if (new WaypointManager(client.mutableWaypoints()).purge(now) == 0) return MapClient.SaveResult.SAVED;
        return persist();
    }
    public MapClient.SaveResult delete(Snapshot snapshot, Collection<String> ids, long now) {
        if (!writable(snapshot)) return MapClient.SaveResult.REJECTED;
        new WaypointManager(client.mutableWaypoints()).delete(ids, now);
        return persist();
    }
    public MapClient.SaveResult restore(Collection<String> ids, long now) {
        if (!writable()) return MapClient.SaveResult.REJECTED;
        new WaypointManager(client.mutableWaypoints()).restore(ids, now);
        return persist();
    }
    public MapClient.SaveResult restore(Snapshot snapshot, Collection<String> ids, long now) {
        if (!writable(snapshot)) return MapClient.SaveResult.REJECTED;
        return restore(ids, now);
    }
    public MapClient.SaveResult move(Collection<String> ids, String group, long now) {
        if (!writable() || group == null || group.isBlank()) return MapClient.SaveResult.REJECTED;
        new WaypointManager(client.mutableWaypoints()).move(ids, group.trim(), now);
        return persist();
    }
    public MapClient.SaveResult toggle(Collection<String> ids, long now) {
        if (!writable()) return MapClient.SaveResult.REJECTED;
        var selected = client.mutableWaypoints().stream().filter(p -> p.deletedAt == 0 && ids.contains(p.id)).toList();
        boolean show = selected.stream().noneMatch(p -> p.enabled);
        selected.forEach(p -> { p.enabled = show; p.updatedAt = now; });
        return persist();
    }
    private Waypoint activeDeath(String id) {
        return client.mutableWaypoints().stream().filter(p -> Objects.equals(id, p.id) && p.deletedAt == 0 && "death".equals(p.type)).findFirst().orElse(null);
    }
    public MapClient.SaveResult toggleProcessed(String id, long now) {
        if (!writable()) return MapClient.SaveResult.REJECTED;
        Waypoint point = activeDeath(id);
        if (point == null) return MapClient.SaveResult.REJECTED;
        point.processed = !point.processed; point.updatedAt = now;
        return persist();
    }
    public MapClient.SaveResult toggleArchive(String id, long now) {
        if (!writable()) return MapClient.SaveResult.REJECTED;
        Waypoint point = activeDeath(id);
        if (point == null) return MapClient.SaveResult.REJECTED;
        point.group = WaypointManager.GROUP_ARCHIVED_DEATHS.equals(point.group) ? WaypointManager.GROUP_DEATHS : WaypointManager.GROUP_ARCHIVED_DEATHS;
        boolean visible = WaypointManager.GROUP_DEATHS.equals(point.group);
        point.globalVisible = point.minimapVisible = point.worldVisible = visible;
        point.updatedAt = now;
        return persist();
    }
    public MapClient.SaveResult toggleGroup(String name) {
        if (!writable() || name == null || name.isBlank()) return MapClient.SaveResult.REJECTED;
        var group = client.mutableGroups().stream().filter(g -> Objects.equals(g.name, name)).findFirst().orElse(null);
        if (group == null) { group = new WaypointManager.Group(name); client.mutableGroups().add(group); }
        group.enabled = !group.enabled;
        client.markGroupsChanged();
        return client.saveActiveJourney();
    }
    public MapClient.SaveResult importPoints(Snapshot snapshot, WaypointExchange.Preview preview, boolean includeDuplicates) {
        if (!writable(snapshot)) return MapClient.SaveResult.REJECTED;
        Set<Integer> duplicates = new HashSet<>(preview.duplicateRows());
        var rows = IntStream.range(0, preview.points().size()).filter(i -> includeDuplicates || !duplicates.contains(i)).boxed().toList();
        WaypointExchange.append(preview, rows, client.mutableWaypoints());
        return persist();
    }
}
