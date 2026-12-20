package moe.liar.yangworldmap.terrain;

import java.util.List;

/** A recorded column. Colors are ARGB; light is block light, or -1 if unavailable. */
public record MapColumn(int x, int z, int height, String block, String biome,
                        int waterDepth, int light, long recordedAt, int color,
                        String underwaterBlock, int baseColor, int waterColor, int mapColor,
                        String stateKey, int tintColor, int caveDepth, List<Span> spans) {
    /** Maximum vertical spans recorded for one surface column. */
    public static final int MAX_SPANS = 6;
    /** Bit flag in {@link #light()} indicating bits 4..7 carry sky light (0..15). */
    public static final int SKY_LIGHT_PRESENT = 0x100;

    public static int packLight(int blockLight, int skyLight) {
        if (blockLight < 0 && skyLight < 0) return -1;
        int bl = blockLight < 0 ? 0 : Math.min(15, blockLight);
        if (skyLight < 0) return bl;
        return bl | SKY_LIGHT_PRESENT | (Math.min(15, skyLight) << 4);
    }

    public static int unpackBlockLight(int rawLight, boolean surface) {
        return rawLight < 0 ? (surface ? 0 : 8) : (rawLight & 0x0f);
    }

    public static int unpackSkyLight(int rawLight) {
        return rawLight >= 0 && (rawLight & SKY_LIGHT_PRESENT) != 0 ? ((rawLight >>> 4) & 0x0f) : 15;
    }

    /** Packs (localSkyLight << 4) | blockLight into one byte for relightable tile caches. */
    public static byte packLightByte(int rawLight, boolean surface) {
        return (byte) ((unpackSkyLight(rawLight) << 4) | unpackBlockLight(rawLight, surface));
    }

    public int blockLight() {
        return light < 0 ? -1 : (light & 0x0f);
    }

    public int skyLight() {
        return light >= 0 && (light & SKY_LIGHT_PRESENT) != 0 ? ((light >>> 4) & 0x0f) : -1;
    }

    /** One contiguous vertical interval within a surface column, ordered top-to-bottom. */
    public record Span(int topY, int bottomY, String block, String stateKey,
                       int baseColor, int mapColor, int tintColor,
                       int waterDepth, int waterColor, boolean grounded, int color) {
        public Span withColor(int value) {
            return new Span(topY, bottomY, block, stateKey, baseColor, mapColor, tintColor,
                    waterDepth, waterColor, grounded, value);
        }
    }

    @FunctionalInterface
    public interface IntervalConsumer {
        void accept(int bottomY, int topY);
    }

    /** Consumer for visible side-face intervals; {@code fadeStep == 0} is solid, {@code 1..4} fades out. */
    @FunctionalInterface
    public interface FaceConsumer {
        void accept(int bottomY, int topY, int fadeStep);
    }

    public MapColumn {
        spans = spans == null || spans.isEmpty() ? List.of() : List.copyOf(spans);
    }

    /** Backwards-compatible 16-argument constructor for single-span columns and reflection tests. */
    public MapColumn(int x, int z, int height, String block, String biome,
                     int waterDepth, int light, long recordedAt, int color,
                     String underwaterBlock, int baseColor, int waterColor, int mapColor,
                     String stateKey, int tintColor, int caveDepth) {
        this(x, z, height, block, biome, waterDepth, light, recordedAt, color,
                underwaterBlock, baseColor, waterColor, mapColor, stateKey, tintColor, caveDepth, List.of());
    }

    public MapColumn withColor(int value) {
        return new MapColumn(x, z, height, block, biome, waterDepth, light, recordedAt,
                value, underwaterBlock, baseColor, waterColor, mapColor, stateKey, tintColor, caveDepth, spans);
    }

    public MapColumn withColor(int value, List<Span> coloredSpans) {
        return new MapColumn(x, z, height, block, biome, waterDepth, light, recordedAt,
                value, underwaterBlock, baseColor, waterColor, mapColor, stateKey, tintColor, caveDepth, coloredSpans);
    }

    public boolean hasSpans() {
        return !spans.isEmpty();
    }

    /** Top Y of the grounded base span, or {@link Integer#MIN_VALUE} if the column has no grounded base. */
    public int groundTopY() {
        if (spans.isEmpty()) return height;
        Span last = spans.getLast();
        return last.grounded() ? last.topY() : Integer.MIN_VALUE;
    }

    /** Lowest recorded Y coordinate of this column. */
    public int lowestY() {
        return spans.isEmpty() ? height : spans.getLast().bottomY();
    }

    /**
     * Emits the sub-intervals of {@code [drawBot, drawTop]} that are not occluded by {@code neighbor}'s
     * solid spans. A grounded neighbor span occludes everything from its {@code topY} downward.
     */
    public static void exposedSideIntervals(int drawBot, int drawTop, MapColumn neighbor, IntervalConsumer sink) {
        if (drawBot > drawTop) return;
        if (neighbor == null) {
            sink.accept(drawBot, drawTop);
            return;
        }
        int cursorTop = drawTop;
        int nCount = neighbor.spans.isEmpty() ? 1 : neighbor.spans.size();
        for (int i = 0; i < nCount; i++) {
            int occTop;
            int occBot;
            if (neighbor.spans.isEmpty()) {
                occTop = neighbor.height;
                occBot = Integer.MIN_VALUE;
            } else {
                Span ns = neighbor.spans.get(i);
                occTop = ns.topY();
                occBot = ns.grounded() ? Integer.MIN_VALUE : ns.bottomY();
            }
            if (occBot > cursorTop) continue;
            if (occTop < drawBot) break;
            if (occTop < cursorTop) {
                sink.accept(Math.max(drawBot, occTop + 1), cursorTop);
            }
            if (occBot == Integer.MIN_VALUE) {
                return;
            }
            cursorTop = Math.min(cursorTop, occBot - 1);
            if (cursorTop < drawBot) break;
        }
        if (cursorTop >= drawBot) {
            sink.accept(drawBot, cursorTop);
        }
    }

    /**
     * Emits all visible side-face intervals (solid and 4-block edge fade) for a span {@code [sBot, sTop]}
     * relative to its front neighbor. Shared by isometric rasterization and cursor picking.
     */
    public static void visibleSideFaces(int sTop, int sBot, boolean sGrounded, MapColumn neighbor, FaceConsumer sink) {
        if (!sGrounded) {
            exposedSideIntervals(sBot, sTop, neighbor, (eBot, eTop) -> sink.accept(eBot, eTop, 0));
            return;
        }
        int nGroundTop = neighbor == null ? Integer.MIN_VALUE : neighbor.groundTopY();
        if (neighbor == null || nGroundTop == Integer.MIN_VALUE) {
            if (sBot < sTop) {
                exposedSideIntervals(sBot + 1, sTop, neighbor, (eBot, eTop) -> sink.accept(eBot, eTop, 0));
            }
            for (int i = 0; i < 4; i++) {
                int fadeY = sBot - i;
                int step = i + 1;
                exposedSideIntervals(fadeY, fadeY, neighbor, (eBot, eTop) -> sink.accept(eBot, eTop, step));
            }
            return;
        }
        int drawBot = nGroundTop + 1;
        if (drawBot <= sTop) {
            exposedSideIntervals(drawBot, sTop, neighbor, (eBot, eTop) -> sink.accept(eBot, eTop, 0));
        }
    }
}
