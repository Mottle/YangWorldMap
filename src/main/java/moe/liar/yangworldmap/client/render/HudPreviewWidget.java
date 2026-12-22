package moe.liar.yangworldmap.client.render;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.cursor.CursorType;
import com.mojang.blaze3d.platform.cursor.CursorTypes;
import dev.fallacy.lib.ui.layout.LayoutKind;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.widget.WidgetContext;
import dev.fallacy.lib.ui.widget.WidgetType;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.ui.MinimapSizing;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.Objects;

/** Layout editor surface (`yangworldmap:hud_preview`): drag moves the minimap preview, wheel resizes it. */
final class HudPreviewWidget implements WidgetType {
    private static final String DRAG_STATE_KEY = "hud.dragState";
    private static final int MARGIN = 4, SNAP = 6, ACCENT = 0xfff2b33d;

    private static final class DragState {
        double[] grab;
        int[] guides;
    }

    private final MinimapWidget minimap = new MinimapWidget();

    private static DragState dragState(WidgetContext c) {
        return c.state(DRAG_STATE_KEY) instanceof DragState ds ? ds : null;
    }

    private static DragState getOrCreateDragState(WidgetContext c) {
        DragState ds = dragState(c);
        if (ds == null) {
            ds = new DragState();
            c.putState(DRAG_STATE_KEY, ds);
        }
        return ds;
    }

    @Override
    public String id() { return "yangworldmap:hud_preview"; }

    @Override
    public LayoutKind layoutKind() { return LayoutKind.LEAF; }

    @Override
    public void unmounted(WidgetContext c) {
        c.putState(DRAG_STATE_KEY, null);
        minimap.unmounted(c);
    }

    private double scale(WidgetContext c) {
        var window = Minecraft.getInstance().getWindow();
        return Math.max(.01, Math.min(
                c.bounds().width() / (double) Math.max(1, window.getGuiScaledWidth()),
                c.bounds().height() / (double) Math.max(1, window.getGuiScaledHeight())));
    }

    private static int screenW() { return Minecraft.getInstance().getWindow().getGuiScaledWidth(); }
    private static int screenH() { return Minecraft.getInstance().getWindow().getGuiScaledHeight(); }

    private static String information(MapViewState s) {
        return s.hudPreviewInfo == null ? "" : Objects.toString(s.hudPreviewInfo.get(), "");
    }

    private static int informationHeight(MapViewState s) {
        if (s.hudPreviewInfoHeight >= 0) return s.hudPreviewInfoHeight;
        int side = Math.max(0, MapWidgets.ir(s.hudPreviewSize));
        return Math.min(Math.max(0, screenH() - 8 - side), MinimapSizing.informationHeight(information(s), side));
    }

    /** Minimap plus its information band, in preview pixels. */
    private PixelRect frame(WidgetContext c) {
        PixelRect b = c.bounds();
        MapViewState s = MapWidgets.state(c);
        double scale = scale(c);
        int side = Math.max(4, MapWidgets.ir(s.hudPreviewSize * scale));
        int height = side + MapWidgets.ir(informationHeight(s) * scale);
        int x = Math.max(b.x(), Math.min(b.right() - side, b.x() + MapWidgets.ir(s.hudX * scale)));
        int y = Math.max(b.y(), Math.min(b.bottom() - height, b.y() + MapWidgets.ir(s.hudY * scale)));
        return new PixelRect(x, y, Math.min(side, b.width()), Math.min(height, b.height()));
    }

    @Override
    public void render(WidgetContext c) {
        PixelRect b = c.bounds();
        MapViewState s = MapWidgets.state(c);
        var r = c.render();
        r.fill(b, 0x30000000);
        if (s.hudPreviewRefresh != null) s.hudPreviewRefresh.run();
        PixelRect f = frame(c);
        int side = f.width();
        PixelRect map = new PixelRect(f.x(), f.y(), side, Math.min(side, f.height()));
        DragState ds = dragState(c);
        boolean dragging = ds != null && ds.grab != null;
        int[] guides = ds == null ? null : ds.guides;
        if (dragging && guides != null) {
            if (guides[0] >= 0) r.fill(new PixelRect(guides[0], b.y(), 1, b.height()), ACCENT);
            if (guides[1] >= 0) r.fill(new PixelRect(b.x(), guides[1], b.width(), 1), ACCENT);
        }
        // Placeholder under the live map: visible when the minimap is disabled or still loading.
        r.fill(map, 0x80202226);
        MapClient m = MapClient.get();
        if (m.terrain() != null) minimap.draw(c, map, Math.max(0, Math.min(1, s.hudPreviewOpacity)));
        String info = information(s);
        int bandHeight = Math.max(0, f.height() - side);
        double infoOp = Math.max(0.0, Math.min(1.0, s.hudPreviewOpacity));
        if (!info.isBlank() && bandHeight > 0 && infoOp > 0.01) {
            int logicalSide = Math.max(1, MapWidgets.ir(s.hudPreviewSize));
            int logicalHeight = informationHeight(s);
            int y = f.y() + side + 1;
            int infoBg = Math.max(1, (int) Math.round(0x90 * infoOp)) << 24;
            int infoText = (Math.max(4, (int) Math.round(255 * infoOp)) << 24) | 0xffffff;
            r.pushClip(new PixelRect(f.x(), f.y() + side, f.width(), bandHeight));
            r.pushTransform((float) scale(c), f.x(), f.y() + side);
            for (var line : Minecraft.getInstance().font.split(Component.literal(info), Math.max(1, logicalSide - 6))) {
                if (y + r.fontHeight() > f.y() + side + logicalHeight) break;
                int width = r.textWidth(line);
                int x = f.x() + Math.max(0, (logicalSide - width) / 2);
                r.fill(x - 3, y - 1, width + 6, r.fontHeight() + 2, infoBg);
                r.text(line, x, y, infoText, true);
                y += r.fontHeight() + 3;
            }
            r.popTransform();
            r.popClip();
        }
        boolean hover = f.contains(c.mouseX(), c.mouseY());
        r.outline(f, 1, dragging || hover ? ACCENT : 0x99ffffff);
        r.text(Math.round(s.hudPreviewSize) + " px", f.x() + 3, f.y() + 3, 0xffffffff, true);
    }

    @Override
    public CursorType cursor(WidgetContext c) {
        DragState ds = dragState(c);
        return (ds != null && ds.grab != null) || frame(c).contains(c.mouseX(), c.mouseY())
                ? CursorTypes.RESIZE_ALL
                : null;
    }

    @Override
    public boolean mousePressed(WidgetContext c, MouseButtonEvent e, boolean doubleClick) {
        if (e.button() != InputConstants.MOUSE_BUTTON_LEFT) return false;
        PixelRect f = frame(c);
        if (!f.contains(e.x(), e.y())) return false;
        MapViewState s = MapWidgets.state(c);
        double scale = scale(c);
        DragState ds = getOrCreateDragState(c);
        ds.grab = new double[]{(e.x() - c.bounds().x()) / scale - s.hudX, (e.y() - c.bounds().y()) / scale - s.hudY};
        ds.guides = null;
        return true;
    }

    @Override
    public boolean mouseReleased(WidgetContext c, MouseButtonEvent e) {
        DragState ds = dragState(c);
        boolean had = ds != null && ds.grab != null;
        c.putState(DRAG_STATE_KEY, null);
        return had;
    }

    @Override
    public void pointerCancelled(WidgetContext c) {
        c.putState(DRAG_STATE_KEY, null);
    }

    @Override
    public boolean mouseDragged(WidgetContext c, MouseButtonEvent e, double dx, double dy) {
        DragState ds = dragState(c);
        if (e.button() != InputConstants.MOUSE_BUTTON_LEFT || ds == null || ds.grab == null) return false;
        double[] grab = ds.grab;
        MapViewState s = MapWidgets.state(c);
        double scale = scale(c);
        int side = MapWidgets.ir(s.hudPreviewSize);
        int height = side + informationHeight(s);
        int x = MapWidgets.ir((e.x() - c.bounds().x()) / scale - grab[0]);
        int y = MapWidgets.ir((e.y() - c.bounds().y()) / scale - grab[1]);
        int maxX = Math.max(0, screenW() - side);
        int maxY = Math.max(0, screenH() - height);
        int gx = -1, gy = -1;
        // Snap to the screen margins and centre lines; the guide shows which one caught.
        int[] xs = {MARGIN, maxX - MARGIN, (screenW() - side) / 2};
        int[] ys = {MARGIN, maxY - MARGIN, (screenH() - height) / 2};
        int[] xg = {MARGIN, screenW() - MARGIN, screenW() / 2};
        int[] yg = {MARGIN, screenH() - MARGIN, screenH() / 2};
        for (int i = 0; i < 3; i++) {
            if (Math.abs(x - xs[i]) <= SNAP) {
                x = xs[i];
                gx = c.bounds().x() + MapWidgets.ir(xg[i] * scale);
                break;
            }
        }
        for (int i = 0; i < 3; i++) {
            if (Math.abs(y - ys[i]) <= SNAP) {
                y = ys[i];
                gy = c.bounds().y() + MapWidgets.ir(yg[i] * scale);
                break;
            }
        }
        s.hudX = Math.max(0, Math.min(maxX, x));
        s.hudY = Math.max(0, Math.min(maxY, y));
        ds.guides = new int[]{gx, gy};
        c.fire("move", new int[]{s.hudX, s.hudY});
        return true;
    }

    @Override
    public boolean mouseScrolled(WidgetContext c, double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY == 0 || !frame(c).contains(mouseX, mouseY)) return false;
        MapViewState s = MapWidgets.state(c);
        int size = (int) Math.max(32, Math.min(1024, Math.round(s.hudPreviewSize) + Math.signum(scrollY) * 8));
        if (s.hudPreviewResize != null) s.hudPreviewResize.accept(size);
        else s.hudPreviewSize = size;
        return true;
    }
}
