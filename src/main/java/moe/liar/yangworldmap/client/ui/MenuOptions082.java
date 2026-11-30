package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.api.UiNode;
import dev.fallacy.lib.ui.binding.BindingContext;
import dev.fallacy.lib.ui.api.UiDocument;
import dev.fallacy.lib.ui.client.WindowHostScreen;
import java.util.List;
import java.util.Objects;

/**
 * Context menus still read {@code items} as a static property in FallacyLib 0.10.0,
 * whereas {@code dropdown} and {@code search_select} bind {@code options} natively.
 */
public final class MenuOptions082 {
    private MenuOptions082() {}

    public static UiDocument prepare(UiDocument document, BindingContext bindings) {
        var root=prepare(document.root(), bindings);
        return root==document.root()?document:document.withRoot(root);
    }

    public static void refresh(WindowHostScreen host) {
        for(var window:host.windows()) {
            var view=window.view();
            if(!view.document().id().startsWith("yangworldmap:") || view.popups().blocksInput())continue;
            var current=view.document();
            var updated=prepare(current,window.bindings());
            if(updated!=current)view.replaceDocumentRetainingState(updated);
        }
    }

    private static UiNode prepare(UiNode node, BindingContext bindings) {
        if ("fallacy:context_menu".equals(node.type())) {
            var ref = node.bindingRefs().get("items");
            if (ref != null && ref.source() != null) {
                var items=bindings.read(ref.source(), List.class);
                if(!Objects.equals(node.props().get("items"),items))node=node.withProperty("items",items);
            }
        }
        var children=node.children().stream().map(child -> prepare(child, bindings)).toList();
        return children.equals(node.children())?node:node.withChildren(children);
    }
}
