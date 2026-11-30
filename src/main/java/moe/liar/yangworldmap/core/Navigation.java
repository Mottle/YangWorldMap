package moe.liar.yangworldmap.core;
import java.util.Objects;
import java.util.function.BooleanSupplier;
public class Navigation {
    private Waypoint target;
    private boolean arrived;
    private double horizontal = 5, vertical = 4;
    private boolean keepOnArrival;
    private String targetDimension;
    private double targetX, targetZ;
    private Double targetY;
    private BooleanSupplier gate = () -> true;
    public void setGate(BooleanSupplier gate) { this.gate = Objects.requireNonNull(gate); if (!gate.getAsBoolean()) clear(); }
    public Waypoint target() { if (!gate.getAsBoolean()) clear(); return target; }
    public void setTarget(Waypoint target) { if (!gate.getAsBoolean() || target != null && target.deletedAt != 0) { clear(); return; } this.target = target; arrived = false; rememberTarget(); }
    /** Refresh a target reference; an unchanged position keeps the arrival latch. */
    public void syncTarget(Waypoint target) {
        if (!gate.getAsBoolean() || target != null && target.deletedAt != 0) { clear(); return; }
        if (this.target == null || target == null || !Objects.equals(this.target.id, target.id)
                || !Objects.equals(targetDimension, target.dimension) || Double.compare(targetX, target.x) != 0
                || !Objects.equals(targetY, target.y) || Double.compare(targetZ, target.z) != 0) arrived = false;
        this.target = target; rememberTarget();
    }
    /** Dimension at the last explicit target selection or synchronization. */
    public String targetDimension() { return targetDimension; }
    private void rememberTarget() {
        targetDimension = target == null ? null : target.dimension;
        if (target != null) { targetX = target.x; targetY = target.y; targetZ = target.z; }
    }
    public void clear() { target = null; arrived = false; rememberTarget(); }
    public void setKeepOnArrival(boolean keep) { keepOnArrival = keep; }
    public void setThresholds(double horizontal, double vertical) {
        if (!Double.isFinite(horizontal) || !Double.isFinite(vertical) || horizontal < 0 || vertical < 0) throw new IllegalArgumentException("Invalid arrival thresholds");
        this.horizontal = horizontal; this.vertical = vertical;
    }
    public boolean update(String dimension, double x, double y, double z) {
        if (!gate.getAsBoolean()) { clear(); return false; }
        if (target != null && target.deletedAt != 0) { clear(); return false; }
        if (target == null || arrived || !Objects.equals(dimension, target.dimension) || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z) || !Double.isFinite(target.x) || !Double.isFinite(target.z) || (target.y != null && !Double.isFinite(target.y))) return false;
        if (Math.hypot(x - target.x, z - target.z) > horizontal || (target.y != null && Math.abs(y - target.y) > vertical)) return false;
        if (keepOnArrival) arrived = true;
        else clear();
        return true;
    }
}
