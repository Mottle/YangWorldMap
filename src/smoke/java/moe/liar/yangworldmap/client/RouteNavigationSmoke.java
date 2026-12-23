package moe.liar.yangworldmap.client;

import moe.liar.yangworldmap.core.Route;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.core.WaypointManager;

/** Runs on the client thread in the isolated world smoke save. */
public final class RouteNavigationSmoke {
    private RouteNavigationSmoke() {}

    public static void run() {
        MapClient client = MapClient.get();
        if (!client.active() || client.dataReadOnly()) throw new IllegalStateException("Smoke map is not active and writable");
        Waypoint oldTarget = client.navigation().target();
        Object oldEnabled = client.settings().localValue(client.instanceId(), "navigation.enabled");
        Route first = new Route(), second = new Route();
        Waypoint original = client.newWaypoint(10, 70.0, 20, client.dimension(), "manual");
        original.name = "Route smoke";
        Waypoint retry = client.newWaypoint(1, 70.0, 2, client.dimension(), "manual");
        retry.name = "Retry smoke";
        Waypoint entrance = client.newWaypoint(3, 70.0, 4, client.dimension(), "manual");
        Waypoint exit = client.newWaypoint(5, 70.0, 6, "yangworldmap:smoke_" + original.id.replace("-", ""), "manual");
        Waypoint backupEntrance = client.newWaypoint(7, 70.0, 8, client.dimension(), "manual");
        Waypoint backupExit = client.newWaypoint(9, 70.0, 10, exit.dimension, "manual");
        backupEntrance.linkedPortalId = backupExit.id;
        entrance.name = "Smoke entrance"; exit.name = "Smoke exit"; entrance.linkedPortalId = exit.id;
        String groupName = "Route smoke " + original.id;
        String retryGroup = "Retry smoke " + retry.id;
        WaypointManager.Group invalidGroup = new WaypointManager.Group(null);
        Waypoint invalidWrite = client.newWaypoint(0, 70.0, 0, null, "manual");
        try {
            client.settings().setWorld(client.instanceId(), "navigation.enabled", true);
            if (!client.enabled("navigation.enabled")) throw new IllegalStateException("Smoke navigation is disabled by policy");
            Waypoint invalid = client.newWaypoint(0, 70.0, 0, client.dimension(), "manual");
            invalid.name = " "; invalid.group = groupName;
            if (client.acceptWaypoint(invalid) != MapClient.SaveResult.REJECTED || client.groups().stream().anyMatch(g -> groupName.equals(g.name)))
                throw new IllegalStateException("Rejected waypoint created a group");
            original.group = groupName;
            if (client.acceptWaypoint(original) != MapClient.SaveResult.SAVED || client.groups().stream().noneMatch(g -> groupName.equals(g.name)))
                throw new IllegalStateException("Accepted waypoint or its group was not saved");
            if (client.setMode("invalid") || client.setMode(null)) throw new IllegalStateException("Invalid mode was accepted");
            // The store rejects an invalid peer waypoint without touching files, while retry itself stays valid.
            client.mutableWaypoints().add(invalidWrite);
            if (client.acceptWaypoint(retry) != MapClient.SaveResult.ACCEPTED_PENDING || !client.waypoints().contains(retry))
                throw new IllegalStateException("Failed write did not retain the accepted waypoint");
            client.mutableWaypoints().remove(invalidWrite);
            client.markWaypointsChanged();
            client.saveJourney();
            try {
                if (client.data().loadWaypoints(client.instanceId()).stream().noneMatch(p -> retry.id.equals(p.id)))
                    throw new IllegalStateException("Journey retry did not persist the accepted waypoint");
                if (client.data().loadGroups(client.instanceId()).stream().noneMatch(g -> groupName.equals(g.name)))
                    throw new IllegalStateException("Accepted group was not persisted");
            } catch (java.io.IOException ex) {
                throw new IllegalStateException("Could not inspect smoke data", ex);
            }
            client.mutableGroups().add(invalidGroup);
            client.markGroupsChanged();
            retry.group = retryGroup;
            if (client.acceptWaypoint(retry) != MapClient.SaveResult.ACCEPTED_PENDING)
                throw new IllegalStateException("Failed group write was reported as a complete save");
            client.mutableGroups().remove(invalidGroup);
            client.markGroupsChanged();
            if (client.acceptWaypoint(retry) != MapClient.SaveResult.SAVED)
                throw new IllegalStateException("Group write was not retried");
            Waypoint copy = client.newWaypoint(original.x, original.y, original.z, original.dimension, "manual");
            copy.id = original.id;
            copy.name = original.name;
            Waypoint firstNext = client.newWaypoint(30, 70.0, 40, client.dimension(), "manual");
            firstNext.name = "First route next";
            Waypoint secondNext = client.newWaypoint(50, 70.0, 60, client.dimension(), "manual");
            secondNext.name = "Second route next";
            first.points.add(original);
            first.points.add(firstNext);
            second.points.add(copy);
            second.points.add(secondNext);
            client.mutableRoutes().add(first);
            client.mutableRoutes().add(second);
            client.markRoutesChanged();
            if (!client.navigateRoute(second) || client.navigation().target() != copy)
                throw new IllegalStateException("Could not start the second route");

            Waypoint edited = client.newWaypoint(11, 70.0, 21, client.dimension(), "manual");
            edited.id = original.id;
            edited.name = "Edited route smoke";
            if (!client.saveWaypoint(edited) || first.target() != edited || second.target() != edited || client.navigation().target() != edited)
                throw new IllegalStateException("Waypoint edit did not update route and navigation references");
            Waypoint unrelated = client.newWaypoint(11, 70.0, 21, client.dimension(), "manual");
            client.handleRouteArrival(unrelated);
            if (second.current != 0) throw new IllegalStateException("Unrelated arrival advanced the route");
            Waypoint detachedArrival = client.newWaypoint(edited.x, edited.y, edited.z, edited.dimension, "manual");
            detachedArrival.id = edited.id;
            client.handleRouteArrival(detachedArrival);
            if (first.current != 0 || second.current != 1 || client.navigation().target() != secondNext)
                throw new IllegalStateException("Arrival did not advance only the second route to its own next point");

            Waypoint detached = client.newWaypoint(edited.x, edited.y, edited.z, edited.dimension, "manual");
            detached.id = edited.id;
            client.navigation().setKeepOnArrival(true);
            client.navigateTo(detached);
            arrive(client, detached);
            if (first.current != 0 || second.current != 1)
                throw new IllegalStateException("Ordinary waypoint navigation advanced a route");
            if (!client.saveWaypoint(retry) || client.navigation().target() != edited
                    || client.navigation().update(edited.dimension, edited.x, edited.y, edited.z))
                throw new IllegalStateException("Synchronizing an unchanged target repeated an arrival");
            edited.x += 20;
            if (!client.saveWaypoint(edited) || !client.navigation().update(edited.dimension, edited.x, edited.y, edited.z))
                throw new IllegalStateException("Moving the target did not reset its arrival latch");

            Route repeated = new Route();
            repeated.points.add(edited);
            repeated.points.add(edited);
            repeated.points.add(firstNext);
            repeated.current = 1;
            repeated.move(1, 2);
            if (repeated.current != 2 || repeated.target() != edited)
                throw new IllegalStateException("Moving a repeated waypoint lost the current occurrence");
            repeated.move(0, 2);
            if (repeated.current != 1 || repeated.target() != edited)
                throw new IllegalStateException("Moving across a repeated waypoint lost the current occurrence");

            client.mutableWaypoints().add(entrance); client.mutableWaypoints().add(exit); client.markWaypointsChanged();
            if (!client.saveAllWaypoints() || !client.navigateRoute(first)) throw new IllegalStateException("Could not set up route replan");
            edited.dimension = exit.dimension;
            if (!client.saveWaypoint(edited) || client.navigation().target() != entrance)
                throw new IllegalStateException("Route dimension edit did not select a portal entrance");
            arrive(client, entrance);
            client.markWaypointsChanged();
            if (client.navigation().target() != entrance || client.navigation().update(entrance.dimension, entrance.x, entrance.y, entrance.z))
                throw new IllegalStateException("Unrelated edit reset portal arrival");
            client.mutableWaypoints().add(backupEntrance); client.mutableWaypoints().add(backupExit);
            entrance.linkedPortalId = backupExit.id;
            client.markWaypointsChanged();
            if (client.navigation().target() == null || !client.navigation().update(client.navigation().target().dimension, client.navigation().target().x, client.navigation().target().y, client.navigation().target().z))
                throw new IllegalStateException("Portal link change did not replan");
            entrance.enabled = false; backupExit.dimension = client.dimension();
            client.markWaypointsChanged();
            if (client.navigation().target() != null) throw new IllegalStateException("Invalid portal exit did not cancel navigation");
            entrance.enabled = true; entrance.linkedPortalId = exit.id; backupExit.dimension = exit.dimension;
            backupEntrance.enabled = false; client.markWaypointsChanged();
            if (!client.navigateRoute(first)) throw new IllegalStateException("Could not restart portal route");
            entrance.deletedAt = System.currentTimeMillis(); backupEntrance.enabled = true;
            client.markWaypointsChanged();
            if (client.navigation().target() != backupEntrance) throw new IllegalStateException("Deleted entrance did not select backup");
            backupExit.deletedAt = System.currentTimeMillis(); client.markWaypointsChanged();
            if (client.navigation().target() != null) throw new IllegalStateException("Deleted exit did not cancel navigation");
            entrance.deletedAt = 0; backupExit.deletedAt = 0; backupEntrance.enabled = false; client.markWaypointsChanged();
            if (!client.navigateRoute(first)) throw new IllegalStateException("Could not restart route after portal restore");
            edited.dimension = "yangworldmap:missing_" + original.id.replace("-", "");
            if (!client.saveWaypoint(edited) || client.navigation().target() != null)
                throw new IllegalStateException("Unreachable portal destination did not cancel navigation");

            edited.dimension = client.dimension(); client.markWaypointsChanged();
            if (!client.navigateRoute(first)) throw new IllegalStateException("Could not start route for deletion");
            edited.deletedAt = System.currentTimeMillis(); client.markWaypointsChanged();
            if (client.navigation().target() != null || first.current != 0 || client.navigateRoute(first))
                throw new IllegalStateException("Deleted route target remained navigable");
            client.mutableWaypoints().remove(edited); client.markWaypointsChanged();
            if (client.navigateRoute(first)) throw new IllegalStateException("Purged deleted route snapshot remained navigable");

            Waypoint independent = client.newWaypoint(15, 70.0, 16, client.dimension(), "manual");
            first.points.set(0, independent);
            if (!client.navigateRoute(first)) throw new IllegalStateException("Independent route snapshot was rejected");
            client.markWaypointsChanged();
            if (client.navigation().target() != independent) throw new IllegalStateException("Independent route snapshot was cancelled");
            Waypoint purgeRoute = client.newWaypoint(17, 70.0, 18, client.dimension(), "manual");
            client.mutableWaypoints().add(purgeRoute); client.markWaypointsChanged();
            first.points.set(0, purgeRoute);
            if (!client.navigateRoute(first)) throw new IllegalStateException("Could not start route for purge");
            purgeRoute.deletedAt = System.currentTimeMillis(); client.mutableWaypoints().remove(purgeRoute); client.markWaypointsChanged();
            if (client.navigation().target() != null || client.navigateRoute(first))
                throw new IllegalStateException("Purged route target remained navigable");
            client.navigateTo(retry);
            retry.deletedAt = System.currentTimeMillis(); client.markWaypointsChanged();
            if (client.navigation().target() != null) throw new IllegalStateException("Deleted personal target remained selected");
            retry.deletedAt = 0; client.markWaypointsChanged();
            Waypoint detachedRetry = client.newWaypoint(retry.x, retry.y, retry.z, retry.dimension, "manual");
            detachedRetry.id = retry.id; client.navigateTo(detachedRetry);
            client.mutableWaypoints().remove(retry); client.markWaypointsChanged();
            if (client.navigation().target() != null) throw new IllegalStateException("Purged personal target remained selected");
            Waypoint temporary = client.newWaypoint(0, 70.0, 0, client.dimension(), "manual");
            temporary.type = "temporary"; temporary.id = original.id; client.navigateTo(temporary); client.markWaypointsChanged();
            if (client.navigation().target() != temporary) throw new IllegalStateException("Temporary target was cancelled");
            Waypoint publicPoint = client.newWaypoint(0, 70.0, 0, client.dimension(), "manual");
            publicPoint.type = "public"; publicPoint.id = retry.id; client.navigateTo(publicPoint); client.markWaypointsChanged();
            if (client.navigation().target() != publicPoint) throw new IllegalStateException("Public target was cancelled");
        } finally {
            client.mutableRoutes().remove(first);
            client.mutableRoutes().remove(second);
            client.markRoutesChanged();
            client.mutableWaypoints().removeIf(point -> original.id.equals(point.id) || retry.id.equals(point.id) || entrance.id.equals(point.id) || exit.id.equals(point.id) || backupEntrance.id.equals(point.id) || backupExit.id.equals(point.id) || invalidWrite.id.equals(point.id));
            client.markWaypointsChanged();
            client.mutableGroups().remove(invalidGroup);
            client.mutableGroups().removeIf(group -> groupName.equals(group.name) || retryGroup.equals(group.name));
            client.markGroupsChanged();
            try {
                if (!client.saveAllWaypoints()) throw new IllegalStateException("Could not clean up smoke waypoint");
                client.saveJourney();
            } finally {
                client.navigation().setKeepOnArrival(!client.enabled("navigation.clearOnArrival"));
                if (oldTarget == null) client.cancelNavigation(); else client.navigateTo(oldTarget);
                if (oldEnabled == null) client.settings().resetWorld(client.instanceId(), "navigation.enabled");
                else client.settings().setWorld(client.instanceId(), "navigation.enabled", oldEnabled);
            }
        }
    }

    private static void arrive(MapClient client, Waypoint point) {
        Waypoint target = client.navigation().target();
        if (target != point || !client.navigation().update(point.dimension, point.x, point.y == null ? 0 : point.y, point.z))
            throw new IllegalStateException("Navigation did not report arrival");
        client.handleRouteArrival(target);
    }
}
