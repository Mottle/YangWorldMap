package moe.liar.yangworldmap.core;
import java.util.*;
public class Route {
    public String id = UUID.randomUUID().toString(), name = "";
    public List<Waypoint> points = new ArrayList<>();
    public int current;
    public Waypoint target() { return current >= 0 && current < points.size() ? points.get(current) : null; }
    public void skip() { if (current < points.size()) current++; }
    public void move(int from, int to) {
        Objects.checkIndex(from, points.size()); Objects.checkIndex(to, points.size());
        Waypoint p = points.remove(from); points.add(to, p);
        if (current == from) current = to;
        else if (from < current && current <= to) current--;
        else if (to <= current && current < from) current++;
    }
    /** Disconnected dimensions have no measurable link. */
    public double horizontalLength() { double length = 0; for (int i = 1; i < points.size(); i++) { Waypoint a = points.get(i-1), b = points.get(i); if (Objects.equals(a.dimension,b.dimension)) length += Math.hypot(a.x-b.x,a.z-b.z); } return length; }
    public static OptionalDouble distance3d(Waypoint a, Waypoint b) { if (a.y == null || b.y == null || !Objects.equals(a.dimension,b.dimension)) return OptionalDouble.empty(); return OptionalDouble.of(Math.hypot(Math.hypot(a.x-b.x,a.z-b.z),a.y-b.y)); }
}
