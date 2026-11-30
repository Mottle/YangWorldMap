package moe.liar.yangworldmap.core;

import java.util.UUID;

/** Mutable, Gson-compatible waypoint; a null Y means that height is unknown. */
public class Waypoint {
    public String id = UUID.randomUUID().toString(), name = "路径点", dimension = "minecraft:overworld", group = WaypointManager.GROUP_COMMON, icon = "", note = "", type = "normal", ySource = "unknown";
    public double x, z;
    public Double y;
    public int color = 0xFFFFFF;
    public boolean enabled = true, globalVisible = true, minimapVisible = true, worldVisible = true, beam = false, processed = false;
    public long createdAt = System.currentTimeMillis(), updatedAt = createdAt, deletedAt;
    public Integer layer;
    public boolean deathPending;
    public String linkedPortalId;

    public Waypoint copy() {
        Waypoint c = new Waypoint();
        c.id = id; c.name = name; c.dimension = dimension; c.group = group;
        c.icon = icon; c.note = note; c.type = type; c.ySource = ySource;
        c.linkedPortalId = linkedPortalId; c.deathPending = deathPending;
        c.x = x; c.y = y; c.z = z; c.color = color; c.layer = layer;
        c.enabled = enabled; c.globalVisible = globalVisible; c.minimapVisible = minimapVisible;
        c.worldVisible = worldVisible; c.beam = beam; c.processed = processed;
        c.createdAt = createdAt; c.updatedAt = updatedAt; c.deletedAt = deletedAt;
        return c;
    }
}
