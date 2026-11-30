package moe.liar.yangworldmap.client;

import moe.liar.yangworldmap.client.radar.EntityRadar;
import moe.liar.yangworldmap.core.Coordinates;
import moe.liar.yangworldmap.core.Navigation;
import moe.liar.yangworldmap.core.Route;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.core.WaypointManager;
import net.minecraft.network.chat.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Owns waypoint, portal, route, and tracked-player navigation state for {@link MapClient}. */
final class NavigationController {
    private final MapClient client;
    private final EntityRadar radar;
    private final Navigation navigation = new Navigation();
    private Route activeRoute;
    private String trackedPlayer;
    private Waypoint trackedWaypoint;
    private Waypoint portalDestination;
    private boolean portalNeedsReplan;
    private String portalDestinationDimension;
    private String portalEntranceId;
    private String portalExitId;
    private Waypoint temporarySource;
    private Waypoint temporaryPermanent;

    NavigationController(MapClient client, EntityRadar radar) {
        this.client = client;
        this.radar = radar;
        this.navigation.setGate(() -> client.enabled("navigation.enabled"));
    }

    Navigation navigation() {
        return navigation;
    }

    void reset() {
        navigation.clear();
        portalDestination = null;
        portalNeedsReplan = false;
        portalDestinationDimension = null;
        portalEntranceId = null;
        portalExitId = null;
        activeRoute = null;
        temporarySource = null;
        temporaryPermanent = null;
        setTrackedPlayer(null);
    }

    void onDimensionChanged() {
        if (portalDestination == null) activeRoute = null;
        portalNeedsReplan = portalDestination != null;
        setTrackedPlayer(null);
        navigation.clear();
    }

    void clearTrackedPlayer() {
        setTrackedPlayer(null);
    }

    private void setTrackedPlayer(String id) {
        if (!Objects.equals(id, trackedPlayer)) trackedWaypoint = null;
        trackedPlayer = id;
        radar.setSelectedTarget(id);
    }

    void temporaryTarget(double x, Double y, double z, String dim) {
        if (!client.enabled("navigation.enabled")) return;
        Waypoint point = client.newWaypoint(x, y, z, dim, "map");
        point.name = Component.translatable("yangworldmap.client.temporary_target").getString();
        point.type = "temporary";
        navigateTo(point);
    }

    void navigateTo(Waypoint point) {
        activeRoute = null;
        if (!client.enabled("navigation.enabled")) return;
        setTrackedPlayer(null);
        portalDestination = null;
        portalNeedsReplan = false;
        navigation.setTarget(point);
    }

    void cancelNavigation() {
        activeRoute = null;
        portalDestination = null;
        portalNeedsReplan = false;
        setTrackedPlayer(null);
        navigation.clear();
    }

    void trackPlayer(String id) {
        activeRoute = null;
        if (!client.enabled("navigation.enabled")) {
            setTrackedPlayer(null);
            navigation.clear();
            portalDestination = null;
            portalNeedsReplan = false;
            return;
        }
        portalDestination = null;
        portalNeedsReplan = false;
        setTrackedPlayer(id);
        if (id == null) navigation.clear();
        else updateTrackedPlayer();
    }

    boolean saveTemporaryTarget() {
        Waypoint target = navigation.target();
        if (target == null || !"temporary".equals(target.type) || client.dataReadOnly()) return false;
        if (temporarySource != target) {
            temporarySource = target;
            temporaryPermanent = target.copy();
            temporaryPermanent.id = UUID.randomUUID().toString();
            temporaryPermanent.type = "normal";
            temporaryPermanent.group = WaypointManager.GROUP_COMMON;
        }
        boolean saved = client.saveWaypoint(temporaryPermanent);
        if (saved) {
            navigateTo(temporaryPermanent);
            temporarySource = null;
            temporaryPermanent = null;
        }
        return saved;
    }

    boolean navigateViaPortal(Waypoint destination) {
        if (!navigatePortalTarget(destination)) return false;
        activeRoute = null;
        return true;
    }

    boolean navigateRoute(Route route) {
        activeRoute = null;
        List<Route> routes = client.routes();
        if (route == null || !routes.contains(route) || route.target() == null || !navigatePortalTarget(route.target())) {
            cancelNavigation();
            return false;
        }
        activeRoute = route;
        return true;
    }

    void handleRouteArrival(Waypoint target) {
        Route route = activeRoute;
        if (route == null) return;
        if (!client.enabled("navigation.enabled") || !client.routes().contains(route)) {
            activeRoute = null;
            return;
        }
        Waypoint routeTarget = route.target();
        if (portalDestination != null || target == null || target.deletedAt != 0 || target.id == null
                || routeTarget == null || routeTarget.deletedAt != 0 || !target.id.equals(routeTarget.id)) {
            return;
        }
        route.skip();
        client.markRoutesChanged();
        if (route.target() == null) activeRoute = null;
        else if (!navigateRoute(route)) client.notify("yangworldmap.ui.exploration.portal_route_missing", "", "warning");
        client.saveJourney();
    }

    private boolean navigatePortalTarget(Waypoint destination) {
        if (destination == null || destination.deletedAt != 0 || !client.active() || !client.enabled("navigation.enabled")) {
            return false;
        }
        String dimension = client.dimension();
        if (Objects.equals(destination.dimension, dimension)) {
            setTrackedPlayer(null);
            portalDestination = null;
            portalNeedsReplan = false;
            navigation.setTarget(destination);
            return true;
        }
        Coordinates.Position position = client.currentPosition();
        List<Waypoint> points = client.waypoints();
        Waypoint entrance = points.stream()
                .filter(p -> p.enabled && p.deletedAt == 0 && Objects.equals(p.dimension, dimension) && p.linkedPortalId != null)
                .filter(p -> points.stream().anyMatch(exit -> Objects.equals(exit.id, p.linkedPortalId)
                        && exit.enabled && exit.deletedAt == 0 && Objects.equals(exit.dimension, destination.dimension)))
                .min(Comparator.comparingDouble(p -> Math.hypot(p.x - position.x(), p.z - position.z())))
                .orElse(null);
        if (entrance == null) return false;
        setTrackedPlayer(null);
        navigation.setTarget(entrance);
        portalDestination = destination;
        portalNeedsReplan = false;
        portalDestinationDimension = destination.dimension;
        portalEntranceId = entrance.id;
        portalExitId = entrance.linkedPortalId;
        return true;
    }

    private void updateTrackedPlayer() {
        var contact = radar.contacts().stream()
                .filter(c -> c.id().equals(trackedPlayer) && "player".equals(c.category()))
                .findFirst();
        if (contact.isEmpty()) {
            setTrackedPlayer(null);
            navigation.clear();
            client.notify("yangworldmap.client.target_lost", Component.translatable("yangworldmap.client.player_out_of_range").getString(), "warning");
            return;
        }
        var c = contact.get();
        if (trackedWaypoint == null) {
            trackedWaypoint = new Waypoint();
            trackedWaypoint.id = "tracked:" + c.id();
            trackedWaypoint.type = "tracked";
            trackedWaypoint.ySource = "player";
        }
        trackedWaypoint.x = c.x();
        trackedWaypoint.y = c.y();
        trackedWaypoint.z = c.z();
        trackedWaypoint.dimension = client.dimension();
        trackedWaypoint.name = c.name();
        if (navigation.target() != trackedWaypoint) navigation.setTarget(trackedWaypoint);
    }

    void onWaypointsChanged(Map<String, Waypoint> byId, Set<String> knownPersonalWaypointIds) {
        Waypoint target = navigation.target();
        Waypoint destination = portalDestination;
        Waypoint updatedDestination = personalReplacement(destination, byId);
        boolean replan = updatedDestination != null && !Objects.equals(portalDestinationDimension, updatedDestination.dimension);
        if (destination == null && activeRoute != null && target != null && target.id != null
                && activeRoute.target() != null && Objects.equals(target.id, activeRoute.target().id)) {
            Waypoint updatedTarget = byId.get(target.id);
            replan = updatedTarget != null && !Objects.equals(navigation.targetDimension(), updatedTarget.dimension);
        }
        boolean referenced = false;
        for (Route route : client.routes()) {
            for (int n = 0; n < route.points.size(); n++) {
                Waypoint existing = route.points.get(n);
                Waypoint replacement = personalReplacement(existing, byId);
                if (replacement != null) {
                    route.points.set(n, replacement);
                    referenced = true;
                }
            }
        }
        if (referenced) client.markRoutesChanged();
        Waypoint updatedTarget = personalReplacement(target, byId);
        Waypoint routeTarget = activeRoute == null ? null : activeRoute.target();
        boolean missingDestination = wasPurged(destination, byId, knownPersonalWaypointIds)
                || wasPurged(routeTarget, byId, knownPersonalWaypointIds);
        boolean missingTarget = destination == null && wasPurged(target, byId, knownPersonalWaypointIds);
        knownPersonalWaypointIds.clear();
        knownPersonalWaypointIds.addAll(byId.keySet());
        if (missingDestination || missingTarget || destination == null && (isDeleted(target) || isDeleted(updatedTarget))
                || isDeleted(destination) || isDeleted(updatedDestination) || isDeleted(routeTarget)) {
            cancelNavigation();
            return;
        }
        if (destination != null) {
            Waypoint entrance = byId.get(portalEntranceId);
            Waypoint exit = byId.get(portalExitId);
            String targetDim = updatedDestination == null ? destination.dimension : updatedDestination.dimension;
            replan |= entrance == null || !entrance.enabled || entrance.deletedAt != 0
                    || !Objects.equals(entrance.dimension, client.dimension()) || !Objects.equals(entrance.linkedPortalId, portalExitId)
                    || exit == null || !exit.enabled || exit.deletedAt != 0
                    || !Objects.equals(exit.dimension, targetDim);
        }
        if (updatedTarget != null) navigation.syncTarget(updatedTarget);
        if (updatedDestination != null) portalDestination = updatedDestination;
        if (replan) {
            boolean planned = activeRoute != null ? navigateRoute(activeRoute) : navigatePortalTarget(portalDestination);
            if (!planned) {
                cancelNavigation();
                client.notify("yangworldmap.ui.exploration.portal_route_missing", "", "warning");
            }
        }
    }

    void tickDisabledOrInvalidRoute(boolean navigationEnabled, List<Route> routes) {
        if (!navigationEnabled) {
            navigation.clear();
            setTrackedPlayer(null);
            portalDestination = null;
            portalNeedsReplan = false;
            activeRoute = null;
        }
        if (activeRoute != null && !routes.contains(activeRoute)) {
            activeRoute = null;
            navigation.clear();
            portalDestination = null;
            portalNeedsReplan = false;
        }
    }

    void tickActive(String dimension, double playerX, double playerY, double playerZ,
                    int arrivalDistance, int arrivalHeight, boolean keepOnArrival) {
        if (portalDestination != null) {
            if (Objects.equals(portalDestination.dimension, dimension)) {
                navigation.setTarget(portalDestination);
                portalDestination = null;
                portalNeedsReplan = false;
            } else if (portalNeedsReplan) {
                portalNeedsReplan = false;
                if (!navigatePortalTarget(portalDestination)) cancelNavigation();
            }
        }
        if (trackedPlayer != null) updateTrackedPlayer();
        navigation.setThresholds(arrivalDistance, arrivalHeight);
        navigation.setKeepOnArrival(keepOnArrival);
        Waypoint target = navigation.target();
        if (navigation.update(dimension, playerX, playerY, playerZ)) {
            client.notify("yangworldmap.navigation.arrived",
                    target != null && target.y == null
                            ? Component.translatable("yangworldmap.client.arrived_horizontal").getString()
                            : target == null ? "" : target.name,
                    "success");
            handleRouteArrival(target);
        }
    }

    private static boolean isDeleted(Waypoint point) {
        return point != null && point.deletedAt != 0;
    }

    private static boolean wasPurged(Waypoint point, Map<String, Waypoint> byId, Set<String> knownPersonalWaypointIds) {
        return point != null && point.id != null && !"temporary".equals(point.type) && !CollaborationState.isPublic(point)
                && knownPersonalWaypointIds.contains(point.id) && !byId.containsKey(point.id);
    }

    private static Waypoint personalReplacement(Waypoint point, Map<String, Waypoint> byId) {
        return point == null || point.id == null || "temporary".equals(point.type) || CollaborationState.isPublic(point)
                ? null : byId.get(point.id);
    }
}
