package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.api.UiNode;
import dev.fallacy.lib.ui.binding.BindingContext;
import dev.fallacy.lib.ui.api.UiDocument;
import dev.fallacy.lib.ui.client.WindowHostScreen;
import java.util.List;
import java.util.Objects;

/** 0.8.2 selectors read options/items as properties instead of bound values. */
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
            // 0.8.2's ordinary replaceDocument clears focus, scroll and edit buffers.
            // This version-specific projection path reconciles unchanged nodes instead.
            if(updated!=current)view.updateEditorProjection(updated);
        }
    }

    private static UiNode prepare(UiNode node, BindingContext bindings) {
        String property = switch (node.type()) {
            case "fallacy:dropdown", "fallacy:search_select" -> "options";
            case "fallacy:context_menu" -> "items";
            default -> null;
        };
        if (property != null) {
            var ref = node.bindingRefs().get(property);
            if (ref != null && ref.source() != null) {
                var options=bindings.read(ref.source(), List.class);
                if(!Objects.equals(node.props().get(property),options))node=node.withProperty(property,options);
            }
        }
        var children=node.children().stream().map(child -> prepare(child, bindings)).toList();
        return children.equals(node.children())?node:node.withChildren(children);
    }
}
