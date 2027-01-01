package moe.liar.yangworldmap.server;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import moe.liar.yangworldmap.server.CollaborationServer.PlayerState;
import moe.liar.yangworldmap.server.CollaborationServer.PlayerTracker;
import moe.liar.yangworldmap.server.CollaborationServer.TeamPosition;

/** Pure-Java concurrency and dual-platform fallback checks for {@link CollaborationServer} and {@link ServerPlatform}. */
public final class CollaborationServerVerification {
    private CollaborationServerVerification() {}

    public static void run() throws Exception {
        check(!ServerPlatform.isAleph0(), "Aleph0 must not be detected when running outside an Aleph0 runtime");
        testTeamVisibilityFiltering();
        testRateLimitCas();
        testConnectionScopedTracker();
        testConcurrentRegionAndGlobalSnapshots();
        ServerPolicyDistributionVerification.run();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void testTeamVisibilityFiltering() {
        UUID selfId = UUID.randomUUID();
        UUID allyId = UUID.randomUUID();
        UUID hiddenAllyId = UUID.randomUUID();
        UUID disabledAllyId = UUID.randomUUID();
        UUID otherDimId = UUID.randomUUID();
        UUID otherTeamId = UUID.randomUUID();
        UUID noTeamId = UUID.randomUUID();

        PlayerState self = new PlayerState(selfId, "Self", "minecraft:overworld", "red", 0, 64, 0, false, true);
        PlayerState ally = new PlayerState(allyId, "Ally", "minecraft:overworld", "red", 10, 70, -5, false, true);
        PlayerState hiddenAlly = new PlayerState(hiddenAllyId, "Hidden", "minecraft:overworld", "red", 5, 64, 5, true, true);
        PlayerState disabledAlly = new PlayerState(disabledAllyId, "Disabled", "minecraft:overworld", "red", 8, 64, 8, false, false);
        PlayerState otherDim = new PlayerState(otherDimId, "NetherAlly", "minecraft:the_nether", "red", 1, 64, 1, false, true);
        PlayerState otherTeam = new PlayerState(otherTeamId, "Enemy", "minecraft:overworld", "blue", 2, 64, 2, false, true);
        PlayerState noTeam = new PlayerState(noTeamId, "Solo", "minecraft:overworld", null, 3, 64, 3, false, true);

        List<PlayerState> all = List.of(self, ally, hiddenAlly, disabledAlly, otherDim, otherTeam, noTeam);
        long expiry = 123456L;
        List<TeamPosition> visible = CollaborationServer.computeVisibleTeamPositions(self, all, expiry);
        check(visible.size() == 1, "Only the visible same-team same-dimension ally should be included");
        TeamPosition pos = visible.getFirst();
        check(pos.id().equals(allyId) && pos.name().equals("Ally") && pos.dimension().equals("minecraft:overworld")
                && pos.x() == 10 && pos.y() == 70 && pos.z() == -5 && pos.expiresAt() == expiry,
                "TeamPosition fields must match the snapshot");

        check(CollaborationServer.computeVisibleTeamPositions(disabledAlly, all, expiry).isEmpty(),
                "Recipient with teamAllowed=false receives no team positions");
        check(CollaborationServer.computeVisibleTeamPositions(noTeam, all, expiry).isEmpty(),
                "Recipient with null team receives no team positions");
        check(CollaborationServer.computeVisibleTeamPositions(hiddenAlly, all, expiry).size() == 2,
                "Hidden recipient can still see both unhidden allies");
    }

    private static void testRateLimitCas() throws Exception {
        AtomicLong stamp = new AtomicLong(CollaborationServer.UNSET_NANOS);
        check(CollaborationServer.tryAcquireRateLimit(stamp, 0L, 250L), "Initial zero timestamp must succeed");
        check(!CollaborationServer.tryAcquireRateLimit(stamp, 100L, 250L), "Request inside interval must be throttled");
        check(!CollaborationServer.tryAcquireRateLimit(stamp, 249L, 250L), "Boundary inside interval must be throttled");
        check(CollaborationServer.tryAcquireRateLimit(stamp, 250L, 250L), "Request at interval boundary must succeed");

        AtomicLong concurrentStamp = new AtomicLong(CollaborationServer.UNSET_NANOS);
        AtomicInteger winners = new AtomicInteger();
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(ex);
                    }
                    if (CollaborationServer.tryAcquireRateLimit(concurrentStamp, 1_000_000L, 250_000_000L)) {
                        winners.incrementAndGet();
                    }
                }));
            }
            ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            for (Future<?> f : futures) f.get(5, TimeUnit.SECONDS);
        }
        check(winners.get() == 1, "Exactly one concurrent caller may acquire the rate-limit slot");
    }

    private static void testConnectionScopedTracker() {
        ConcurrentHashMap<UUID, PlayerTracker> map = new ConcurrentHashMap<>();
        UUID id = UUID.randomUUID();
        Object oldConn = new Object();
        Object newConn = new Object();

        PlayerTracker oldTracker = new PlayerTracker(oldConn);
        map.put(id, oldTracker);

        // Simulate reconnect replacing the tracker before the stale logout fires.
        PlayerTracker newTracker = new PlayerTracker(newConn);
        map.put(id, newTracker);

        PlayerTracker current = map.get(id);
        if (current != null && current.connection == oldConn) {
            map.remove(id, current);
        }
        check(map.get(id) == newTracker, "Stale logout for old connection must not remove new connection tracker");

        current = map.get(id);
        if (current != null && current.connection == newConn) {
            map.remove(id, current);
        }
        check(map.isEmpty(), "Logout matching active connection must remove tracker");
    }

    private static void testConcurrentRegionAndGlobalSnapshots() throws Exception {
        int regionThreads = 4;
        int iterations = 2000;
        UUID[] ids = new UUID[regionThreads];
        PlayerTracker[] trackers = new PlayerTracker[regionThreads];
        ConcurrentHashMap<UUID, PlayerTracker> map = new ConcurrentHashMap<>();
        for (int i = 0; i < regionThreads; i++) {
            ids[i] = UUID.randomUUID();
            trackers[i] = new PlayerTracker(new Object());
            trackers[i].negotiated = true;
            trackers[i].state = new PlayerState(ids[i], "P" + i, "minecraft:overworld", "alpha", i, 64, i, false, true);
            map.put(ids[i], trackers[i]);
        }

        CopyOnWriteArrayList<Throwable> errors = new CopyOnWriteArrayList<>();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(regionThreads + 2)) {
            List<Future<?>> futures = new ArrayList<>();
            // Simulated region threads publishing immutable PlayerState snapshots.
            for (int r = 0; r < regionThreads; r++) {
                final int idx = r;
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < iterations; i++) {
                            boolean hidden = (i & 7) == 0;
                            String dim = (i & 15) == 0 ? "minecraft:the_nether" : "minecraft:overworld";
                            PlayerTracker t = trackers[idx];
                            t.state = new PlayerState(ids[idx], "P" + idx, dim, "alpha", i, 64, -i, hidden, true);
                        }
                    } catch (Throwable ex) {
                        errors.add(ex);
                    }
                }));
            }
            // Simulated Global thread reading snapshots and computing team positions.
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                        List<PlayerState> states = new ArrayList<>(regionThreads);
                        for (PlayerTracker t : map.values()) {
                            PlayerState s = t.state;
                            if (s != null) states.add(s);
                        }
                        for (PlayerState recipient : states) {
                            List<TeamPosition> visible = CollaborationServer.computeVisibleTeamPositions(recipient, states, i);
                            for (TeamPosition pos : visible) {
                                check(!pos.id().equals(recipient.id()), "Self must never appear in team positions");
                                check(pos.dimension().equals(recipient.dimension()), "Cross-dimension ally leaked");
                            }
                        }
                    }
                } catch (Throwable ex) {
                    errors.add(ex);
                }
            }));
            // Simulated reconnect/logout churn thread on a separate UUID.
            futures.add(pool.submit(() -> {
                UUID churnId = UUID.randomUUID();
                try {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                        Object c1 = new Object();
                        Object c2 = new Object();
                        PlayerTracker t1 = new PlayerTracker(c1);
                        map.put(churnId, t1);
                        t1.state = new PlayerState(churnId, "Churn", "minecraft:overworld", "alpha", i, 64, i, false, true);
                        PlayerTracker t2 = new PlayerTracker(c2);
                        map.put(churnId, t2);
                        PlayerTracker cur = map.get(churnId);
                        if (cur != null && cur.connection == c1) map.remove(churnId, cur);
                        check(map.get(churnId) == t2, "Concurrent stale logout removed active session");
                        map.remove(churnId, t2);
                    }
                } catch (Throwable ex) {
                    errors.add(ex);
                }
            }));

            start.countDown();
            for (Future<?> f : futures) f.get(15, TimeUnit.SECONDS);
        }
        if (!errors.isEmpty()) {
            AssertionError failure = new AssertionError("Concurrent snapshot stress test failed");
            for (Throwable ex : errors) failure.addSuppressed(ex);
            throw failure;
        }
    }
}
