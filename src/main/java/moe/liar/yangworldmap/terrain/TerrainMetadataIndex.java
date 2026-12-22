package moe.liar.yangworldmap.terrain;

import moe.liar.yangworldmap.terrain.TerrainEngine.DimensionMetadata;
import moe.liar.yangworldmap.terrain.TerrainEngine.FileVersion;
import moe.liar.yangworldmap.terrain.TerrainEngine.Key;
import moe.liar.yangworldmap.terrain.TerrainFiles.Summary;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Manages region summary sidecars, recorded height bounds, and dimension metadata caching and async loading. */
final class TerrainMetadataIndex {
    private static final int MAX_REGION_REQUESTS = 256;

    private record BoundsKey(String instance, String dimension, int layer, int height) { }

    private final TerrainEngine engine;
    final LinkedHashMap<Key, Summary> summaries = new LinkedHashMap<>(256, .75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Key, Summary> e) {
            if (size() <= 32_768) return false;
            summaryBoundsDirty = true;
            return true;
        }
    };
    private final Map<BoundsKey, int[]> summaryBounds = new HashMap<>();
    private boolean summaryBoundsDirty;
    final Set<Key> summaryLoading = new HashSet<>();
    final Set<Key> summaryMissing = Collections.newSetFromMap(new LinkedHashMap<>(256, .75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Key, Boolean> e) { return size() > 16_384; }
    });
    final Map<String, DimensionMetadata> dimensionBounds = new HashMap<>();
    final Set<String> dimensionLoading = new HashSet<>();
    final Set<String> dimensionMissing = new HashSet<>();
    private final Map<BoundsKey, int[]> recordedBounds = new HashMap<>();
    final Set<BoundsKey> boundsLoading = new HashSet<>();
    final Set<BoundsKey> boundsKnown = new HashSet<>();

    TerrainMetadataIndex(TerrainEngine engine) {
        this.engine = engine;
    }

    Summary getSummary(Key key) { return summaries.get(key); }

    void putSummary(Key key, Summary s) {
        summaries.put(key, s);
        summaryBoundsDirty = true;
        summaryMissing.remove(key);
    }

    void putSummaryKeepMissing(Key key, Summary s) {
        summaries.put(key, s);
        summaryBoundsDirty = true;
    }

    void removeSummary(Key key) {
        summaries.remove(key);
        summaryBoundsDirty = true;
        summaryMissing.remove(key);
    }

    boolean isSummaryLoading(Key key) { return summaryLoading.contains(key); }

    void clearSummariesOnly() {
        summaries.clear();
        summaryBounds.clear();
        summaryBoundsDirty = false;
        summaryMissing.clear();
        summaryLoading.clear();
    }

    void clearSummariesNoLoading() {
        summaries.clear();
        summaryBounds.clear();
        summaryBoundsDirty = false;
        summaryMissing.clear();
    }

    void clearLoading() {
        summaryLoading.clear();
        boundsLoading.clear();
        dimensionLoading.clear();
    }

    void clearAll() {
        clearSummariesOnly();
        dimensionBounds.clear();
        dimensionLoading.clear();
        dimensionMissing.clear();
        recordedBounds.clear();
        boundsLoading.clear();
        boundsKnown.clear();
    }

    void putDimension(String dim, DimensionMetadata meta) {
        dimensionBounds.put(dim, meta);
    }

    long regionLastRecord(String dim, int layer, int rx, int rz) {
        Key key = new Key(engine.instance, dim, layer, engine.layerHeight, rx, rz);
        synchronized (engine.lock) {
            Summary s = summaries.get(key);
            if (s == null) { requestSummary(key); return 0; }
            return s.last();
        }
    }

    private Path dimensionPath(String inst, String dim) {
        return TerrainLayout.dimensionDir(engine.root, inst, dim).resolve("dimension.meta");
    }

    Path summaryPath(Key k) {
        return engine.path(k).resolveSibling(k.rx() + "_" + k.rz() + ".h" + k.height() + ".summary");
    }

    private Summary readSummary(Key k) throws IOException {
        return TerrainFiles.readSummary(summaryPath(k), k.height());
    }

    Summary readCurrentSummary(Key k, FileVersion region) throws IOException {
        if (!region.exists()) return null;
        FileVersion summary = TerrainEngine.fileVersion(summaryPath(k));
        return summary.exists() && summary.modified().compareTo(region.modified()) >= 0 ? readSummary(k) : null;
    }

    void writeSummaryIfValid(Key k, Summary s, BooleanSupplier canCommit) throws IOException {
        boolean[] committed = new boolean[1];
        TerrainFiles.writeSummary(summaryPath(k), k.height(), s, move -> {
            synchronized (engine.diskIoLock) {
                boolean allowed;
                synchronized (engine.lock) { allowed = canCommit.getAsBoolean(); }
                if (allowed) { move.run(); committed[0] = true; }
            }
        });
        if (committed[0] && s.count() > 0) updateRecordedBounds(k, s.min(), s.max());
    }

    private Path boundsPath(Key k) {
        return engine.path(k).resolveSibling("bounds.h" + k.height() + ".summary");
    }

    private int[] readBounds(Key k) throws IOException {
        return TerrainFiles.readBounds(boundsPath(k), k.height());
    }

    private void updateRecordedBounds(Key k, int min, int max) throws IOException {
        BoundsKey bk = new BoundsKey(k.instance(), k.dimension(), k.layer(), k.height());
        int[] old = readBounds(k);
        if (old != null) { min = Math.min(min, old[0]); max = Math.max(max, old[1]); }
        TerrainFiles.writeBounds(boundsPath(k), k.height(), min, max);
        int[] merged = {min, max};
        synchronized (engine.lock) { recordedBounds.put(bk, merged); boundsKnown.add(bk); }
    }

    private void requestRecordedBounds(Key k) {
        BoundsKey bk = new BoundsKey(k.instance(), k.dimension(), k.layer(), k.height());
        if (engine.closed || k.instance().isEmpty() || boundsKnown.contains(bk) || boundsLoading.size() >= 32 || !boundsLoading.add(bk)) return;
        long gen = engine.generation.get();
        engine.worker.execute(() -> {
            int[] value = null;
            try { value = readBounds(k); }
            catch (IOException ex) { engine.message = TerrainEngine.translate("bounds_read_failed", ex.getMessage()); }
            synchronized (engine.lock) {
                if (engine.active(k, gen)) {
                    boundsLoading.remove(bk);
                    boundsKnown.add(bk);
                    if (value != null) recordedBounds.putIfAbsent(bk, value);
                }
            }
        });
    }

    void requestSummary(Key k) {
        if (engine.closed || k.instance().isEmpty() || summaryMissing.contains(k) || summaryLoading.size() >= MAX_REGION_REQUESTS || !summaryLoading.add(k)) return;
        long gen = engine.generation.get();
        engine.worker.execute(() -> {
            Summary s = null;
            try { s = readSummary(k); }
            catch (IOException ex) { engine.message = TerrainEngine.translate("summary_read_failed", ex.getMessage()); }
            synchronized (engine.lock) {
                if (engine.active(k, gen)) {
                    summaryLoading.remove(k);
                    if (s == null) {
                        summaryMissing.add(k);
                    } else if (!summaries.containsKey(k)) {
                        summaries.put(k, s);
                        summaryBoundsDirty = true;
                        engine.regionRevisions.put(k, s.revision());
                    }
                }
            }
        });
    }

    private void requestDimensionBounds(String dim) {
        synchronized (engine.lock) {
            if (engine.closed || engine.instance.isEmpty() || dimensionMissing.contains(dim) || dimensionLoading.size() >= 32 || !dimensionLoading.add(dim)) return;
            long gen = engine.generation.get();
            String inst = engine.instance;
            engine.worker.execute(() -> {
                DimensionMetadata value = null;
                try { value = TerrainFiles.readDimension(dimensionPath(inst, dim)); }
                catch (IOException | RuntimeException ex) { engine.message = TerrainEngine.translate("dimension_read_failed", ex.getMessage()); }
                synchronized (engine.lock) {
                    if (gen == engine.generation.get()) {
                        dimensionLoading.remove(dim);
                        if (value == null) dimensionMissing.add(dim);
                        else dimensionBounds.putIfAbsent(dim, value);
                    }
                }
            });
        }
    }

    void setDimensionMetadata(String dim, DimensionMetadata metadata) throws IOException {
        Objects.requireNonNull(dim);
        Objects.requireNonNull(metadata);
        synchronized (engine.lock) {
            dimensionBounds.put(dim, metadata);
            dimensionMissing.remove(dim);
        }
        if (!engine.diskWrites || engine.instance.isEmpty()) return;
        writeDimensionMetadataFile(engine.instance, dim, metadata);
    }

    void writeDimensionMetadataFile(String inst, String dim, DimensionMetadata metadata) throws IOException {
        TerrainFiles.writeDimension(dimensionPath(inst, dim), metadata, move -> {
            synchronized (engine.diskIoLock) {
                boolean allowed;
                synchronized (engine.lock) { allowed = engine.diskWrites && !engine.closed; }
                if (allowed) move.run();
            }
        });
    }

    boolean isOpenSkyDimension(String dim) {
        synchronized (engine.lock) {
            DimensionMetadata meta = dimensionBounds.get(dim);
            if (meta != null) return !"cave".equals(meta.defaultMode());
        }
        return !"minecraft:the_nether".equals(dim);
    }

    int[] dimensionHeightRange(String dim) {
        synchronized (engine.lock) {
            DimensionMetadata meta = dimensionBounds.get(dim);
            if (meta != null && meta.maxY() > meta.minY()) return new int[]{meta.minY(), meta.maxY()};
        }
        return new int[]{-64, 320};
    }

    DimensionMetadata dimensionMetadata(String dim) {
        if (engine.instance.isEmpty()) return null;
        synchronized (engine.lock) {
            DimensionMetadata known = dimensionBounds.get(dim);
            if (known != null) return known;
        }
        requestDimensionBounds(dim);
        return null;
    }

    int[] recordedHeightBounds(String dim, int layer) {
        synchronized (engine.lock) {
            Key key = new Key(engine.instance, dim, layer, engine.layerHeight, 0, 0);
            requestRecordedBounds(key);
            BoundsKey bk = new BoundsKey(engine.instance, dim, layer, engine.layerHeight);
            if (summaryBoundsDirty) {
                summaryBounds.clear();
                for (var entry : summaries.entrySet()) {
                    Summary s = entry.getValue();
                    if (s.count() <= 0) continue;
                    Key k = entry.getKey();
                    BoundsKey entryBk = new BoundsKey(k.instance(), k.dimension(), k.layer(), k.height());
                    int[] b = summaryBounds.get(entryBk);
                    if (b == null) summaryBounds.put(entryBk, new int[]{s.min(), s.max()});
                    else { if (s.min() < b[0]) b[0] = s.min(); if (s.max() > b[1]) b[1] = s.max(); }
                }
                summaryBoundsDirty = false;
            }
            int[] recorded = recordedBounds.get(bk);
            int[] sb = summaryBounds.get(bk);
            int min = recorded == null ? Integer.MAX_VALUE : recorded[0];
            int max = recorded == null ? Integer.MIN_VALUE : recorded[1];
            if (sb != null) { min = Math.min(min, sb[0]); max = Math.max(max, sb[1]); }
            recorded = min <= max ? new int[]{min, max} : null;
            DimensionMetadata bounds = dimensionBounds.get(dim);
            if (bounds != null) {
                return new int[]{
                        recorded == null ? bounds.minY() : Math.min(bounds.minY(), recorded[0]),
                        recorded == null ? bounds.maxY() : Math.max(bounds.maxY(), recorded[1])
                };
            }
            if (recorded != null) { requestDimensionBounds(dim); return recorded.clone(); }
        }
        requestDimensionBounds(dim);
        return null;
    }
}
