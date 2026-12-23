package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.layout.LayoutKind;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.UiRenderContext;
import dev.fallacy.lib.ui.widget.WidgetContext;
import dev.fallacy.lib.ui.widget.WidgetType;
import moe.liar.yangworldmap.client.MapClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.List;

/** Minimap information band (`yangworldmap:minimap_info`): shadowed lines on a translucent backing. */
final class MinimapInfoWidget implements WidgetType {
    private static final Object UNBOUND = new Object();
    private record WrappedInfo(String text, int width, List<FormattedCharSequence> lines, int[] widths) {}

    @Override
    public String id() { return "yangworldmap:minimap_info"; }

    @Override
    public LayoutKind layoutKind() { return LayoutKind.LEAF; }

    @Override
    public void render(WidgetContext c) {
        Object raw = c.isBound("text") ? c.bound("text", UNBOUND) : UNBOUND;
        if (raw == UNBOUND) raw = c.property("text");
        String text = raw == null ? "" : raw.toString();
        if (text.isBlank()) return;
        boolean boundOpacity = c.isBound("opacity");
        Object rawOpacity = boundOpacity ? c.bound("opacity", UNBOUND) : UNBOUND;
        if (rawOpacity == UNBOUND) rawOpacity = c.property("opacity");
        double op = rawOpacity instanceof Number n ? Math.max(0.0, Math.min(1.0, n.doubleValue())) : 1.0;
        if (!boundOpacity) {
            MapClient mcClient = MapClient.get();
            if (mcClient != null && mcClient.active() && mcClient.dimension() != null
                    && Minecraft.getInstance().gui.screen() instanceof ChatScreen
                    && "fade".equals(MapWidgets.text(mcClient, "minimap.chatVisibility", mcClient.dimension()))) {
                op = 0.35;
            }
        }
        if (op <= 0.01) return;
        int bgColor = Math.max(1, (int) Math.round(0x90 * op)) << 24;
        int textColor = (Math.max(4, (int) Math.round(255 * op)) << 24) | 0xffffff;
        UiRenderContext r = c.render();
        PixelRect b = c.bounds();
        WrappedInfo wrapped = c.state("minimap.wrappedInfo") instanceof WrappedInfo w
                && w.width == b.width() && text.equals(w.text) ? w : null;
        if (wrapped == null) {
            var lines = Minecraft.getInstance().font.split(Component.literal(text), Math.max(1, b.width() - 6));
            int[] widths = new int[lines.size()];
            for (int i = 0; i < lines.size(); i++) widths[i] = r.textWidth(lines.get(i));
            wrapped = new WrappedInfo(text, b.width(), lines, widths);
            c.putState("minimap.wrappedInfo", wrapped);
        }
        int y = b.y() + 1;
        for (int i = 0; i < wrapped.lines.size(); i++) {
            if (y + r.fontHeight() > b.bottom()) return;
            int w = wrapped.widths[i];
            int x = b.x() + Math.max(0, (b.width() - w) / 2);
            r.fill(x - 3, y - 1, w + 6, r.fontHeight() + 2, bgColor);
            r.text(wrapped.lines.get(i), x, y, textColor, true);
            y += r.fontHeight() + 3;
        }
    }
}
