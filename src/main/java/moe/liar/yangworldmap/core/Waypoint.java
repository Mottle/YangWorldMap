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
}
