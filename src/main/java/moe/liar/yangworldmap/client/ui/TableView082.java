package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.binding.ItemSource;
import dev.fallacy.lib.ui.runtime.UiView;

/** FallacyLib 0.8.2 table_view keeps selection and row scroll in node state. */
final class TableView082 {
    private TableView082() {}

    static void select(Object view, String node, String key) {
        if (view instanceof UiView mounted) mounted.putState(node, "data.selected", key);
    }

    static void scrollToStart(Object view, String node) {
        if (view instanceof UiView mounted) mounted.putState(node, "table.scroll", 0);
    }

    static Object selected(UiView view, String node) {
        return view.state(node, "data.selected");
    }

    /** Displayed row keys, rebuilt only when the table's data version or sort changes. */
    static final class HoverRows {
        private String stamp;
        private java.util.List<String> keys = java.util.List.of();
    }

    /**
     * Row key under the pointer. Mirrors 0.8.2's fixed-height hit test and its display order: the table's
     * own data version, sort column and direction, cells compared as numbers or case-insensitive text,
     * missing cells last. Returns null while the table has not yet snapshotted the current data.
     */
    static <T> String rowAt(UiView view, String node, double x, double y, ItemSource<T> source, HoverRows cache) {
        var box=view.screenBounds(node); var definition=view.layoutDefinition(node);
        if(box==null || definition==null || !box.contains(x,y)) return null;
        int cell=view.cellSize();
        int header=((Number)definition.props().getOrDefault("headerRows",2)).intValue()*cell;
        int height=Math.max(1,((Number)definition.props().getOrDefault("rowHeight",2)).intValue()*cell);
        int local=(int)(y-box.y()-header);
        int visible=Math.max(0,(box.height()-header)/height);
        if(local<0 || local/height >= visible) return null;
        if(!(view.state(node,"table.version") instanceof Number shown) || shown.longValue()!=source.version()) return null;
        int column=view.state(node,"table.sortColumn") instanceof Number n ? n.intValue() : -1;
        boolean descending=Boolean.TRUE.equals(view.state(node,"table.sortDescending"));
        String stamp=shown.longValue()+":"+column+":"+descending;
        if(!stamp.equals(cache.stamp)) {
            var items=new java.util.ArrayList<T>(source.items());
            String field=column<0 ? null : field(definition.props().get("columns"),column);
            if(field!=null) {
                java.util.Comparator<T> byCell=(a,b) -> compareCells(source.field(a,field),source.field(b,field));
                java.util.Comparator<T> ordered=descending ? byCell.reversed() : byCell;
                items.sort((a,b) -> {
                    Object left=source.field(a,field), right=source.field(b,field);
                    if(left==null || right==null) return left==right ? 0 : left==null ? 1 : -1;
                    return ordered.compare(a,b);
                });
            }
            cache.keys=items.stream().map(source::keyOf).toList();
            cache.stamp=stamp;
        }
        var keys=cache.keys;
        Object raw=view.state(node,"table.scroll"); int scroll=raw instanceof Number n?Math.max(0,n.intValue()):0;
        scroll=Math.min(scroll,Math.max(0,keys.size()-visible));
        int index=scroll+local/height;
        return index<keys.size()?keys.get(index):null;
    }

    private static String field(Object columns, int index) {
        if(!(columns instanceof java.util.List<?> list) || index>=list.size()) return null;
        Object entry=list.get(index);
        if(entry instanceof CharSequence text) return text.toString();
        return entry instanceof java.util.Map<?,?> map && map.get("field")!=null ? map.get("field").toString() : null;
    }

    private static int compareCells(Object left, Object right) {
        if(left instanceof Number a && right instanceof Number b) return Double.compare(a.doubleValue(),b.doubleValue());
        return dev.fallacy.lib.ui.render.UiText.string(left).compareToIgnoreCase(dev.fallacy.lib.ui.render.UiText.string(right));
    }
}
