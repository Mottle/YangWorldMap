package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.api.UiDocument;
import dev.fallacy.lib.ui.api.UiNode;
import dev.fallacy.lib.ui.binding.BindingContext;
import dev.fallacy.lib.ui.client.WindowHostScreen;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bridges dynamic {@code fallacy:context_menu} {@code items} bindings in FallacyLib 0.10.0,
 * whereas {@code dropdown} and {@code search_select} bind {@code options} natively.
 */
public final class FallacyContextMenuBinder {
    private static final ReferenceQueue<UiNode> STALE_KEYS = new ReferenceQueue<>();
    private static final ConcurrentHashMap<IdentityKey, Boolean> HAS_BOUND_MENU = new ConcurrentHashMap<>();

    private static final class IdentityKey extends WeakReference<UiNode> {
        private final int hash;

        IdentityKey(UiNode node, ReferenceQueue<UiNode> queue) {
            super(node, queue);
            this.hash = System.identityHashCode(node);
        }

        static IdentityKey lookup(UiNode node) {
            return new IdentityKey(node, null);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof IdentityKey key)) return false;
            UiNode target = get();
            return target != null && target == key.get();
        }
    }

    private FallacyContextMenuBinder() {}

    public static UiDocument prepare(UiDocument document, BindingContext bindings) {
        UiNode root = document.root();
        if (!hasBoundContextMenu(root)) return document;
        UiNode updated = prepareKnown(root, bindings);
        return updated == root ? document : document.withRoot(updated);
    }

    public static void refresh(WindowHostScreen host) {
        for (var window : host.windows()) {
            var view = window.view();
            var current = view.document();
            UiNode root = current.root();
            if (!current.id().startsWith("yangworldmap:")
                    || view.popups().blocksInput()
                    || !hasBoundContextMenu(root)) {
                continue;
            }
            UiNode updated = prepareKnown(root, window.bindings());
            if (updated != root) {
                view.replaceDocumentRetainingState(current.withRoot(updated));
            }
        }
    }

    private static void expungeStale() {
        IdentityKey stale;
        while ((stale = (IdentityKey) STALE_KEYS.poll()) != null) {
            HAS_BOUND_MENU.remove(stale);
        }
    }

    private static boolean hasBoundContextMenu(UiNode node) {
        expungeStale();
        Boolean cached = HAS_BOUND_MENU.get(IdentityKey.lookup(node));
        if (cached != null) return cached;
        boolean has = false;
        if ("fallacy:context_menu".equals(node.type())) {
            var ref = node.bindingRefs().get("items");
            if (ref != null && ref.source() != null) has = true;
        }
        if (!has) {
            for (UiNode child : node.children()) {
                if (hasBoundContextMenu(child)) {
                    has = true;
                    break;
                }
            }
        }
        HAS_BOUND_MENU.put(new IdentityKey(node, STALE_KEYS), has);
        return has;
    }

    private static UiNode prepareKnown(UiNode node, BindingContext bindings) {
        if ("fallacy:context_menu".equals(node.type())) {
            var ref = node.bindingRefs().get("items");
            if (ref != null && ref.source() != null) {
                var items = bindings.read(ref.source(), List.class);
                if (!Objects.equals(node.props().get("items"), items)) {
                    node = node.withProperty("items", items);
                }
            }
        }
        List<UiNode> children = node.children();
        List<UiNode> updated = null;
        for (int i = 0, n = children.size(); i < n; i++) {
            UiNode child = children.get(i);
            if (!hasBoundContextMenu(child)) {
                if (updated != null) updated.add(child);
                continue;
            }
            UiNode next = prepareKnown(child, bindings);
            if (next != child) {
                if (updated == null) {
                    updated = new ArrayList<>(n);
                    for (int j = 0; j < i; j++) updated.add(children.get(j));
                }
                updated.add(next);
            } else if (updated != null) {
                updated.add(child);
            }
        }
        return updated == null ? node : node.withChildren(updated);
    }
}
