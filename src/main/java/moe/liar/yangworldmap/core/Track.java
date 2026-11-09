package moe.liar.yangworldmap.core;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

public class Track {
    public record Point(String dimension, double x, double y, double z, long time) {}
    public List<List<Point>> segments = new ArrayList<>();
    public boolean enabled = true;
    public int maxPoints = 10000;
    private transient boolean breakNext = true;
    private transient SegmentList managed;
    private transient long pointCount;

    public void disconnect() { breakNext = true; }
    public void clear() { segments.clear(); breakNext = true; }

    /**
     * Call disconnect on teleport or disconnect; dimension changes also split segments.
     * Replacing segments is supported. On the next add, the lists are copied into
     * managed lists; subsequent edits should use the lists exposed by segments.
     */
    public void add(Point p) {
        Objects.requireNonNull(p);
        if (!enabled) { breakNext = true; return; }
        if (maxPoints < 1) throw new IllegalStateException("maxPoints must be positive");
        manageSegments();
        if (segments.isEmpty() || breakNext || segments.getLast().isEmpty()
                || !Objects.equals(segments.getLast().getLast().dimension(), p.dimension())) {
            segments.add(new ArrayList<>());
        }
        breakNext = false;
        segments.getLast().add(p);
        while (pointCount > maxPoints) {
            List<Point> first = segments.getFirst();
            if (!first.isEmpty()) first.removeFirst();
            if (first.isEmpty()) segments.removeFirst();
        }
    }

    private void manageSegments() {
        if (segments == managed) return;
        List<List<Point>> previous = Objects.requireNonNull(segments);
        SegmentList replacement = new SegmentList();
        managed = replacement;
        segments = replacement;
        pointCount = 0;
        for (List<Point> segment : previous) replacement.add(segment);
    }

    /** Array-backed random access with amortized constant-time removal at the front. */
    private abstract static class HeadList<E> extends AbstractList<E> implements RandomAccess {
        private final ArrayList<E> data = new ArrayList<>();
        private int head;

        @Override public int size() { return data.size() - head; }
        @Override public E get(int index) { Objects.checkIndex(index, size()); return data.get(head + index); }
        @Override public void add(int index, E element) {
            Objects.checkIndex(index, size() + 1);
            data.add(head + index, element);
            modCount++;
        }
        @Override public E set(int index, E element) {
            Objects.checkIndex(index, size());
            return data.set(head + index, element);
        }
        @Override public E remove(int index) {
            Objects.checkIndex(index, size());
            E old;
            if (index == 0) {
                old = data.set(head++, null);
                if (head >= 1024 && head >= data.size() / 2) {
                    data.subList(0, head).clear();
                    head = 0;
                }
            } else {
                old = data.remove(head + index);
            }
            modCount++;
            return old;
        }
    }

    private final class SegmentList extends HeadList<List<Point>> {
        private boolean active() { return managed == this; }
        @Override public void add(int index, List<Point> segment) {
            PointList copy = new PointList(this, Objects.requireNonNull(segment));
            super.add(index, copy);
            copy.attached = true;
            if (active()) pointCount += copy.size();
        }
        @Override public List<Point> set(int index, List<Point> segment) {
            PointList copy = new PointList(this, Objects.requireNonNull(segment));
            PointList old = (PointList) super.set(index, copy);
            old.attached = false;
            copy.attached = true;
            if (active()) pointCount += (long) copy.size() - old.size();
            return old;
        }
        @Override public List<Point> remove(int index) {
            PointList old = (PointList) super.remove(index);
            old.attached = false;
            if (active()) pointCount -= old.size();
            return old;
        }
    }

    private final class PointList extends HeadList<Point> {
        private final SegmentList owner;
        private boolean attached;
        PointList(SegmentList owner, List<Point> points) {
            this.owner = owner;
            for (Point point : points) super.add(size(), point);
        }
        @Override public void add(int index, Point point) {
            super.add(index, point);
            if (attached && owner.active()) pointCount++;
        }
        @Override public Point remove(int index) {
            Point old = super.remove(index);
            if (attached && owner.active()) pointCount--;
            return old;
        }
    }
}
