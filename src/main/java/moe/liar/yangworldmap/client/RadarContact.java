package moe.liar.yangworldmap.client;

/** A transient snapshot of a client-tracked entity. Color is ARGB; NaN yaw means facing is disabled. */
public record RadarContact(String id, String name, String type, String category,
                           double x, double y, double z, float yaw, int color) {
    public boolean hasFacing() { return Float.isFinite(yaw); }

    /** Interpolate positions and the shortest yaw arc, keeping this snapshot's metadata. */
    public RadarContact interpolateFrom(RadarContact previous, float amount) {
        if (previous == null || !id.equals(previous.id())) return this;
        float t = Float.isFinite(amount) ? Math.max(0, Math.min(1, amount)) : 0;
        float interpolatedYaw = yaw;
        if (hasFacing() && previous.hasFacing()) {
            float delta = (yaw - previous.yaw()) % 360;
            if (delta >= 180) delta -= 360;
            if (delta < -180) delta += 360;
            interpolatedYaw = previous.yaw() + delta * t;
        }
        return new RadarContact(id, name, type, category,
                previous.x() + (x - previous.x()) * t,
                previous.y() + (y - previous.y()) * t,
                previous.z() + (z - previous.z()) * t, interpolatedYaw, color);
    }
}
