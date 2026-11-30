package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.binding.ItemSource;
import dev.fallacy.lib.ui.render.UiText;
import dev.fallacy.lib.ui.runtime.UiView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Bridges selection, scroll synchronization, and hit-testing with FallacyLib {@code table_view} node state. */
final class FallacyTableView {
    private FallacyTableView() {}

    static void select(Object view, String node, String key) {
        if (view instanceof UiView mounted) mounted.putState(node, "data.selected", key);
    }

    static void scrollToStart(Object view, String node) {
        if (view instanceof UiView mounted) mounted.putState(node, "table.scroll", 0);
    }

    static <T> void scrollToKey(Object view, String node, String key, ItemSource<T> source) {
        if (!(view instanceof UiView mounted) || key == null || source == null) return;
        var box = mounted.screenBounds(node);
        var definition = mounted.layoutDefinition(node);
        if (box == null || definition == null) return;
        int cell = mounted.cellSize();
        int header = ((Number) definition.props().getOrDefault("headerRows", 2)).intValue() * cell;
        int height = Math.max(1, ((Number) definition.props().getOrDefault("rowHeight", 2)).intValue() * cell);
        int visible = Math.max(1, (box.height() - header) / height);
        int column = mounted.state(node, "table.sortColumn") instanceof Number n ? n.intValue() : -1;
        boolean descending = Boolean.TRUE.equals(mounted.state(node, "table.sortDescending"));
        var keys = sortedKeys(definition.props().get("columns"), source, column, descending);
        int index = keys.indexOf(key);
        if (index < 0) return;
        int maxScroll = Math.max(0, keys.size() - visible);
        int current = mounted.state(node, "table.scroll") instanceof Number n
                ? Math.max(0, Math.min(maxScroll, n.intValue()))
                : 0;
        if (index < current) mounted.putState(node, "table.scroll", Math.min(maxScroll, index));
        else if (index >= current + visible) mounted.putState(node, "table.scroll", Math.min(maxScroll, index - visible + 1));
    }

    static Object selected(UiView view, String node) {
        return view.state(node, "data.selected");
    }

    /** Displayed row keys, rebuilt only when the table's data version or sort changes. */
    static final class HoverRows {
        private String stamp;
        private List<String> keys = List.of();
    }

    /**
     * Row key under the pointer. Mirrors FallacyLib's fixed-height hit test and display order:
     * the table's own data version, sort column (skipping hidden columns) and direction,
     * numbers sorted before case-insensitive text, and missing cells last.
     * Returns null while the table has not yet snapshotted the current data.
     */
    static <T> String rowAt(UiView view, String node, double x, double y, ItemSource<T> source, HoverRows cache) {
        var box = view.screenBounds(node);
        var definition = view.layoutDefinition(node);
        if (box == null || definition == null || !box.contains(x, y)) return null;
        int cell = view.cellSize();
        int header = ((Number) definition.props().getOrDefault("headerRows", 2)).intValue() * cell;
        int height = Math.max(1, ((Number) definition.props().getOrDefault("rowHeight", 2)).intValue() * cell);
        int local = (int) Math.floor(y - box.y() - header);
        int visible = Math.max(0, (box.height() - header) / height);
        if (local < 0 || local / height >= visible) return null;
        if (!(view.state(node, "table.version") instanceof Number shown) || shown.longValue() != source.version()) return null;
        int column = view.state(node, "table.sortColumn") instanceof Number n ? n.intValue() : -1;
        boolean descending = Boolean.TRUE.equals(view.state(node, "table.sortDescending"));
        String stamp = shown.longValue() + ":" + column + ":" + descending;
        if (!stamp.equals(cache.stamp)) {
            cache.keys = sortedKeys(definition.props().get("columns"), source, column, descending);
            cache.stamp = stamp;
        }
        var keys = cache.keys;
        Object raw = view.state(node, "table.scroll");
        int scroll = raw instanceof Number n ? Math.max(0, n.intValue()) : 0;
        scroll = Math.min(scroll, Math.max(0, keys.size() - visible));
        int index = scroll + local / height;
        return index < keys.size() ? keys.get(index) : null;
    }

    private static <T> List<String> sortedKeys(Object columns, ItemSource<T> source, int column, boolean descending) {
        var items = new ArrayList<T>(source.items());
        String field = column < 0 ? null : field(columns, column);
        if (field != null) {
            Comparator<T> byCell = (a, b) -> compareCells(source.field(a, field), source.field(b, field));
            Comparator<T> ordered = descending ? byCell.reversed() : byCell;
            items.sort((a, b) -> {
                Object left = source.field(a, field);
                Object right = source.field(b, field);
                if (left == null || right == null) return left == right ? 0 : left == null ? 1 : -1;
                return ordered.compare(a, b);
            });
        }
        return items.stream().map(source::keyOf).toList();
    }

    private static String field(Object columns, int index) {
        if (!(columns instanceof List<?> list) || index < 0) return null;
        int visibleIndex = 0;
        for (Object entry : list) {
            if (entry instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get("hidden"))) continue;
            String field = null;
            if (entry instanceof CharSequence text) field = text.toString();
            else if (entry instanceof Map<?, ?> map && map.get("field") != null) field = map.get("field").toString();
            if (field != null) {
                if (visibleIndex == index) return field;
                visibleIndex++;
            }
        }
        return null;
    }

    private static int compareCells(Object left, Object right) {
        boolean leftNum = left instanceof Number;
        boolean rightNum = right instanceof Number;
        if (leftNum && rightNum) return Double.compare(((Number) left).doubleValue(), ((Number) right).doubleValue());
        if (leftNum != rightNum) return leftNum ? -1 : 1;
        return UiText.string(left).compareToIgnoreCase(UiText.string(right));
    }
}
