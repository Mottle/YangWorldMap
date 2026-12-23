package moe.liar.yangworldmap.client;

import moe.liar.yangworldmap.core.Route;
import moe.liar.yangworldmap.core.Track;
import moe.liar.yangworldmap.core.Waypoint;

import java.util.Objects;

/** Mutations of the active journey, including their persistence result. */
public final class JourneyActions {
    private final MapClient client;

    JourneyActions(MapClient client) { this.client = Objects.requireNonNull(client); }

    private boolean editable() { return client.active() && !client.readOnly(); }
    private boolean hasRoute(Route route) { return route != null && client.routes().stream().anyMatch(r -> r == route); }
    private boolean hasPoint(Waypoint point) { return point != null && point.deletedAt == 0 && client.waypoints().stream().anyMatch(p -> p == point); }

    public record CreatedRoute(Route route, MapClient.SaveResult result) {}
    public record PortalResult(boolean valid, MapClient.SaveResult result) {}

    public CreatedRoute createRoute(String name) {
        if (!editable() || name == null || name.isBlank()) return new CreatedRoute(null, MapClient.SaveResult.REJECTED);
        Route route = new Route();
        route.name = name.trim();
        client.mutableRoutes().add(route);
        client.markRoutesChanged();
        return new CreatedRoute(route, client.saveActiveJourney());
    }

    public MapClient.SaveResult addPoint(Route route, Waypoint point) {
        if (!editable() || !hasRoute(route) || !hasPoint(point)) return MapClient.SaveResult.REJECTED;
        route.points.add(point);
        client.markRoutesChanged();
        return client.saveActiveJourney();
    }

    public MapClient.SaveResult movePoint(Route route, int from, int to) {
        if (!editable() || !hasRoute(route) || from < 0 || to < 0 || from >= route.points.size() || to >= route.points.size()) return MapClient.SaveResult.REJECTED;
        if (from != to) {
            route.move(from, to);
            client.markRoutesChanged();
        }
        return client.saveActiveJourney();
    }

    public MapClient.SaveResult skip(Route route) {
        if (!editable() || !hasRoute(route)) return MapClient.SaveResult.REJECTED;
        int current = route.current;
        route.skip();
        if (current != route.current) client.markRoutesChanged();
        return client.saveActiveJourney();
    }

    public MapClient.SaveResult clearTrack() {
        if (!editable()) return MapClient.SaveResult.REJECTED;
        Track track = client.track();
        boolean changed = !track.segments.isEmpty();
        track.clear();
        if (changed) client.markTrackChanged();
        return client.saveActiveJourney();
    }

    public MapClient.SaveResult restoreTrack(Track saved) {
        if (!editable() || saved == null) return MapClient.SaveResult.REJECTED;
        Track current = client.track();
        boolean changed = !Objects.equals(current.segments, saved.segments) || current.maxPoints != saved.maxPoints || current.enabled != saved.enabled;
        current.segments = saved.segments;
        current.maxPoints = saved.maxPoints;
        current.enabled = saved.enabled;
        current.disconnect();
        if (changed) client.markTrackChanged();
        return client.saveActiveJourney();
    }

    public PortalResult linkPortals(Waypoint first, Waypoint second) {
        if (!editable()) return new PortalResult(false, MapClient.SaveResult.REJECTED);
        if (!hasPoint(first) || !hasPoint(second) || first == second || Objects.equals(first.dimension, second.dimension)
                || first.linkedPortalId != null || second.linkedPortalId != null) return new PortalResult(false, MapClient.SaveResult.REJECTED);
        first.linkedPortalId = second.id;
        second.linkedPortalId = first.id;
        first.type = "portal";
        second.type = "portal";
        client.markWaypointsChanged();
        return new PortalResult(true, client.saveAllWaypoints() ? MapClient.SaveResult.SAVED : MapClient.SaveResult.ACCEPTED_PENDING);
    }
}
