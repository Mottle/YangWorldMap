package moe.liar.yangworldmap.client;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Set;
import moe.liar.yangworldmap.core.MapInstance;
import moe.liar.yangworldmap.core.Route;
import moe.liar.yangworldmap.core.Waypoint;

/** Smoke-only access for invalid/transient states which cannot be constructed through normal UI actions. */
public final class SmokeJourney implements AutoCloseable {
    private final MapClient client;
    private final JourneyPersistence journeys;
    private final MapInstance original;
    private final JourneyPersistence.Journey originalJourney;
    private final MapInstance fixture = new MapInstance();
    private final JourneyPersistence.Journey journey = JourneyPersistence.Journey.empty();
    private final Set<String> knownIds;
    private final Set<String> savedIds;
    private final Field instance = field("instance");
    private final Field error = field("dataError");
    private final Field ready = field("terrainReady");

    private static Field field(String name) throws ReflectiveOperationException {
        Field field = MapClient.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @SuppressWarnings("unchecked")
    public SmokeJourney(MapClient client) throws ReflectiveOperationException {
        if (!client.active() || client.readOnly()) throw new IllegalStateException("Expected writable smoke instance");
        this.client = client;
        journeys = (JourneyPersistence) field("journeys").get(client);
        original = client.instance();
        originalJourney = journeys.active();
        knownIds = (Set<String>) field("knownPersonalWaypointIds").get(client);
        savedIds = Set.copyOf(knownIds);
        knownIds.clear();
        restoreFixture();
    }

    public void restoreFixture() throws IllegalAccessException {
        instance.set(client, fixture);
        error.set(client, null);
        ready.setBoolean(client, true);
        journeys.activate(fixture.id, journey);
    }

    public void readOnly() throws IllegalAccessException { error.set(client, "smoke read only"); }
    public void inactive() throws IllegalAccessException { ready.setBoolean(client, false); }
    public void changeIdentity() throws IllegalAccessException { instance.set(client, new MapInstance()); }
    public void switchTo(List<Waypoint> points) throws IllegalAccessException {
        changeIdentity();
        var other = JourneyPersistence.Journey.empty();
        other.points.addAll(points);
        journeys.activate(client.instanceId(), other);
        journeys.forget(client.instanceId());
    }

    public static List<Waypoint> waypoints(MapClient client) { return client.mutableWaypoints(); }
    public static List<Route> routes(MapClient client) { return client.mutableRoutes(); }

    @Override public void close() throws IllegalAccessException {
        journeys.forget(fixture.id);
        journeys.activate(original.id, originalJourney);
        instance.set(client, original);
        error.set(client, null);
        ready.setBoolean(client, true);
        knownIds.clear();
        knownIds.addAll(savedIds);
    }
}
