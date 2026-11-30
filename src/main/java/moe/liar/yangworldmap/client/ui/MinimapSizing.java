package moe.liar.yangworldmap.client.ui;

import java.util.List;
import moe.liar.yangworldmap.config.MapSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/** Shared HUD and editor sizing rules, in GUI-scaled pixels. */
public final class MinimapSizing {
    private MinimapSizing() {}

    public static MapSettings.Effective sizeLimit(MapSettings settings, String instance, String dimension, String sizeKey) {
        MapSettings.Effective limit = settings.effective("minimap.size", instance, dimension);
        if (sizeKey == null || sizeKey.equals("minimap.size") || limit.locked()) return limit;
        MapSettings.Effective presetLimit = settings.effective(sizeKey, instance, dimension);
        if (presetLimit.locked()) return presetLimit;
        Double min = limit.min() instanceof Number a && presetLimit.min() instanceof Number b ? Math.max(a.doubleValue(), b.doubleValue())
                : limit.min() != null ? ((Number) limit.min()).doubleValue() : presetLimit.min() != null ? ((Number) presetLimit.min()).doubleValue() : null;
        Double max = limit.max() instanceof Number a && presetLimit.max() instanceof Number b ? Math.min(a.doubleValue(), b.doubleValue())
                : limit.max() != null ? ((Number) limit.max()).doubleValue() : presetLimit.max() != null ? ((Number) presetLimit.max()).doubleValue() : null;
        List<Object> allowed;
        if (!limit.allowed().isEmpty() && !presetLimit.allowed().isEmpty()) {
            allowed = new java.util.ArrayList<>(limit.allowed());
            allowed.retainAll(presetLimit.allowed());
            if (allowed.isEmpty()) allowed = limit.allowed();
        } else {
            allowed = !limit.allowed().isEmpty() ? limit.allowed() : presetLimit.allowed();
        }
        return new MapSettings.Effective(limit.value(), limit.requested(), limit.source(), false,
                presetLimit.reason() != null ? presetLimit.reason() : limit.reason(), min, max, allowed);
    }

    /** Automatic size respects the configured maximum. */
    public static int candidate(int configured, boolean autoSize, int width, int height) {
        return autoSize ? Math.max(32, Math.min(configured, (int)Math.min(width * .28, height * .30))) : configured;
    }

    public static int size(int candidate, boolean automatic, boolean enlarged, MapSettings.Effective limit, int width, int height) {
        return size(candidate, automatic, enlarged, limit, width, height, 24);
    }

    public static int size(int candidate, boolean automatic, boolean enlarged, MapSettings.Effective limit, int width, int height, int informationHeight) {
        return size(candidate(candidate, automatic, width, height), enlarged, limit.locked(), ((Number)limit.value()).intValue(),
                limit.min()==null?null:((Number)limit.min()).intValue(), limit.max()==null?null:((Number)limit.max()).intValue(),
                limit.allowed(), width, height, informationHeight);
    }

    public static int size(int candidate, boolean enlarged, boolean locked, int value, Integer min, Integer max,
                           List<?> allowed, int width, int height) {
        return size(candidate, enlarged, locked, value, min, max, allowed, width, height, 24);
    }

    public static int size(int candidate, boolean enlarged, boolean locked, int value, Integer min, Integer max,
                           List<?> allowed, int width, int height, int informationHeight) {
        long result = enlarged ? (long) candidate * 2 : candidate;
        if (locked) result = value;
        else {
            if (min != null) result = Math.max(result, min);
            if (max != null) result = Math.min(result, max);
            if (allowed != null && !allowed.isEmpty()) {
                boolean found = false;
                for (Object entry : allowed) if (entry instanceof Number n && n.longValue() == result) { found = true; break; }
                if (!found) result = ((Number) allowed.get(0)).longValue();
            }
        }
        return (int) Math.max(0, Math.min(result, Math.max(0, Math.min(width - 8, height - 8 - Math.max(0, informationHeight)))));
    }

    /** Minimap side and information band height that fit together on screen. */
    public record Fit(int size, int informationHeight) {}

    /** Shrinks the minimap until the wrapped information band also fits; shared by the HUD and the layout editor. */
    public static Fit fit(int candidate, boolean automatic, boolean enlarged, MapSettings.Effective limit, int width, int height, String information) {
        int size = size(candidate, automatic, enlarged, limit, width, height);
        int info = informationHeight(information, size);
        while (size > 0 && size + info > Math.max(0, height - 8)) {
            int next = size(candidate, automatic, enlarged, limit, width, height, info);
            if (next >= size) break;
            size = next;
            info = informationHeight(information, size);
        }
        return new Fit(size, Math.min(info, Math.max(0, height - 8 - size)));
    }

    /** Height of the wrapped information band, including two pixels of margin on each side. */
    public static int informationHeight(String text, int width) {
        if (text == null || text.isEmpty()) return 0;
        var font = Minecraft.getInstance().font;
        return font.split(Component.literal(text), Math.max(1, width - 6)).size() * (font.lineHeight + 3) + 4;
    }
}
