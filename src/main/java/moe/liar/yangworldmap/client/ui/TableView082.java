package moe.liar.yangworldmap.client.ui;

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
}
