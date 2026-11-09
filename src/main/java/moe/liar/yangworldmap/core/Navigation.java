package moe.liar.yangworldmap.core;
import java.util.Objects;
import java.util.function.BooleanSupplier;
public class Navigation {
    private Waypoint target;
    private boolean arrived;
    private double horizontal = 5, vertical = 4;
    private boolean keepOnArrival;
    private BooleanSupplier gate = () -> true;
    public void setGate(BooleanSupplier gate) { this.gate = Objects.requireNonNull(gate); if (!gate.getAsBoolean()) clear(); }
    public Waypoint target() { if (!gate.getAsBoolean()) clear(); return target; }
    public void setTarget(Waypoint target) { if (!gate.getAsBoolean()) { clear(); return; } this.target = target; arrived = false; }
    public void clear() { target = null; arrived = false; }
    public void setKeepOnArrival(boolean keep) { keepOnArrival = keep; }
    public void setThresholds(double horizontal, double vertical) {
        if (!Double.isFinite(horizontal) || !Double.isFinite(vertical) || horizontal < 0 || vertical < 0) throw new IllegalArgumentException("Invalid arrival thresholds");
        this.horizontal = horizontal; this.vertical = vertical;
    }
    public boolean update(String dimension, double x, double y, double z) {
        if (!gate.getAsBoolean()) { clear(); return false; }
        if (target == null || arrived || !Objects.equals(dimension, target.dimension) || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z) || !Double.isFinite(target.x) || !Double.isFinite(target.z) || (target.y != null && !Double.isFinite(target.y))) return false;
        if (Math.hypot(x - target.x, z - target.z) > horizontal || (target.y != null && Math.abs(y - target.y) > vertical)) return false;
        arrived = true; if (!keepOnArrival) target = null; return true;
    }
}
