package moe.liar.yangworldmap.cache;

/** Render-thread work allowances for one extraction. A single upload or cell cannot be preempted. */
public final class MapFrameBudget {
    public static final int MAX_UPDATE_MILLIS = 4;
    private long previousFrame;
    private final Uploads flat = new Uploads();
    private final Uploads iso = new Uploads();
    private long minimapNanos = 1_000_000L;

    public Uploads flat() { return flat; }
    public Uploads iso() { return iso; }

    /** Called between GUI extractions. The default 4 ms splits into 1 ms for the ring and 1.5 ms per pipeline. */
    public void beginFrame(long now, int updateMillis) {
        long elapsed = previousFrame == 0 ? 0 : now - previousFrame;
        previousFrame = now;
        // Keep the existing per-pipeline safety ceilings even for very large configuration values.
        long total = Math.clamp(updateMillis, 1, MAX_UPDATE_MILLIS) * 1_000_000L;
        if (elapsed > 16_666_667L) total /= 2;
        else if (elapsed > 8_333_333L) total = total * 3 / 4;
        minimapNanos = total / 4;
        long bytes = total * (1L << 20) / 1_000_000L;
        flat.reset(total * 3 / 8, bytes);
        iso.reset(total * 3 / 8, bytes);
    }

    public long minimapNanos() { return minimapNanos; }
    public void chargeMinimap(long elapsed) { minimapNanos = Math.max(0, minimapNanos - elapsed); }

    public static final class Uploads {
        private long nanos = 1_500_000L, bytes = 4L << 20;
        private boolean started;

        private void reset(long nanos, long bytes) {
            this.nanos = nanos;
            this.bytes = bytes;
            started = false;
        }

        public long deadline(long now) { return now + nanos; }

        /** Reserve the full mip chain before starting a tile, even if the eventual diff is smaller. */
        public boolean tryStart(long tileBytes, long now, long deadline) {
            if (started && (tileBytes > bytes || now - deadline >= 0)) return false;
            started = true;
            bytes -= tileBytes;
            return true;
        }

        public void charge(long elapsed) { nanos = Math.max(0, nanos - elapsed); }
    }
}
