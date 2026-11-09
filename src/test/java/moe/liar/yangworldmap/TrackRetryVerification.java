package moe.liar.yangworldmap;

import com.google.gson.Gson;
import java.util.ArrayList;
import java.util.List;
import moe.liar.yangworldmap.core.RetryBackoff;
import moe.liar.yangworldmap.core.Track;

/** Standalone regression checks; run main with Gson on the classpath. */
public final class TrackRetryVerification {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Track.Point point(String dimension, int x) {
        return new Track.Point(dimension, x, 0, 0, x);
    }

    public static void main(String[] args) {
        RetryBackoff<String> retry = new RetryBackoff<>(2, 10, 100);
        retry.failed("a", 0);
        retry.failed("b", 0);
        retry.failed("a", 1);
        retry.failed("c", 2);
        check(retry.ready("b", 2), "oldest failure must be evicted");
        check(!retry.ready("a", 20) && retry.ready("a", 21), "repeated failure keeps its increased delay");
        check(!retry.ready("c", 2), "new failure remains tracked");
        retry.succeeded("a");
        check(retry.ready("a", 2), "success clears retry state");

        Track track = new Track();
        track.maxPoints = 3;
        for (int i = 0; i < 5000; i++) track.add(point("a", i));
        check(track.segments.size() == 1 && track.segments.getFirst().equals(
                List.of(point("a", 4997), point("a", 4998), point("a", 4999))), "long segment keeps its newest points");
        track.disconnect();
        track.add(point("a", 5000));
        track.add(point("b", 5001));
        check(track.segments.size() == 3 && track.segments.getFirst().equals(List.of(point("a", 4999))),
                "trimming crosses disconnected and dimension boundaries");
        track.maxPoints = 1;
        track.add(point("b", 5002));
        check(track.segments.equals(List.of(List.of(point("b", 5002)))), "lowered limit trims multiple segments");

        Track fragmented = new Track();
        fragmented.maxPoints = 3;
        for (int i = 0; i < 5000; i++) {
            fragmented.disconnect();
            fragmented.add(point("a", i));
        }
        check(fragmented.segments.equals(List.of(List.of(point("a", 4997)),
                List.of(point("a", 4998)), List.of(point("a", 4999)))), "many short segments keep their newest points");

        track.maxPoints = 3;
        track.segments.getFirst().add(point("b", 5003));
        track.segments.add(new ArrayList<>(List.of(point("b", 5004), point("b", 5005))));
        List<Track.Point> removed = track.segments.removeFirst();
        removed.add(point("b", 9999));
        track.add(point("b", 5006));
        check(track.segments.equals(List.of(List.of(point("b", 5004), point("b", 5005), point("b", 5006)))),
                "public mutations update accounting and removed segments are detached");
        track.segments.set(0, new ArrayList<>(List.of(point("b", 7), point("b", 8), point("b", 9))));
        track.segments.getFirst().subList(0, 2).clear();
        track.add(point("b", 10));
        check(track.segments.equals(List.of(List.of(point("b", 9), point("b", 10)))), "set and sublist edits update accounting");

        Gson gson = new Gson();
        String json = gson.toJson(track);
        check(!json.contains("pointCount") && !json.contains("managed"), "internal bookkeeping is not persisted");
        Track restored = gson.fromJson(json, Track.class);
        restored.maxPoints = 2;
        restored.add(point("b", 11));
        check(restored.segments.stream().mapToInt(List::size).sum() == 2, "deserialized lists are counted before trimming");
        Track replacement = new Track();
        replacement.segments = restored.segments;
        replacement.maxPoints = 1;
        replacement.add(point("b", 12));
        check(replacement.segments.stream().mapToInt(List::size).sum() == 1, "assigned segments are counted independently");
        check(restored.segments.stream().mapToInt(List::size).sum() == 2, "managing assigned segments does not mutate the source");
        replacement.clear();
        replacement.add(point("c", 13));
        check(replacement.segments.equals(List.of(List.of(point("c", 13)))), "clear resets tracked contents");
        replacement.enabled = false;
        replacement.add(point("c", 14));
        replacement.enabled = true;
        replacement.add(point("c", 15));
        check(replacement.segments.equals(List.of(List.of(point("c", 15)))), "disabled recording breaks and respects the limit");
    }
}
