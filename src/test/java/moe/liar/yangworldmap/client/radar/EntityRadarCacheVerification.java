package moe.liar.yangworldmap.client.radar;

import java.util.List;
import java.util.Map;
import moe.liar.yangworldmap.client.RadarContact;

/** Standalone verification of frame-scoped snapshot interpolation. */
public final class EntityRadarCacheVerification {
    public static void main(String[] args) throws Exception {
        EntityRadar radar = new EntityRadar();
        RadarContact prior = new RadarContact("id", "old name", "type", "friendly", 0, 0, 0, 350, 1);
        RadarContact current = new RadarContact("id", "name", "type", "other", 8, 0, 0, 10, 0);
        radar.publish(List.of(current), Map.of(), Map.of("id", prior), 0);

        List<RadarContact> first = radar.contacts(0.5f);
        check(first.getFirst().x() == 2 && first.getFirst().yaw() == 355, "snapshot interpolation");
        check(first.getFirst().name().equals(current.name()) && first.getFirst().category().equals(current.category())
                && first.getFirst().color() == current.color(), "interpolation must never restore old metadata");
        var hidden = new RadarContact("id", "", "type", "other", 8, 0, 0, Float.NaN, 0).interpolateFrom(prior, 0.5f);
        check(!hidden.hasFacing() && hidden.name().isEmpty(), "a previous scan cannot reveal hidden names or facing");
        check(first == radar.contacts(0.5f), "same partial reuses list");
        List<RadarContact> other = radar.contacts(1);
        check(other.getFirst().x() == 4 && other == radar.contacts(1), "different partial replaces cache");
        check(other == radar.contacts(2), "clamped partial reuses list");
        check(radar.contacts(Float.NaN) == radar.contacts(0), "non-finite partial is normalized");
        try {
            first.clear();
            throw new AssertionError("cached list must be immutable");
        } catch (UnsupportedOperationException expected) {
            // Expected.
        }
        List<RadarContact> beforeFrame = radar.contacts(0.5f);
        radar.beginFrame();
        check(beforeFrame != radar.contacts(0.5f), "frame boundary invalidates cache");
        radar.tick(null, null, null, null, 0, false);
        check(radar.contacts(0.5f).isEmpty(), "tick invalidates and clears stale contacts");
        radar.publish(List.of(current), Map.of(), Map.of(), 0);
        check(!radar.contacts(0.5f).isEmpty(), "fixture restored");
        radar.clear();
        check(radar.contacts(0.5f).isEmpty(), "clear invalidates cache");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
