package moe.liar.yangworldmap.config;

import java.util.List;
import java.util.Objects;

/** Stable, shared metadata for a single client setting. */
public record SettingDefinition(String key, Object defaultValue, String category,
                                Double min, Double max, List<String> choices) {
    public SettingDefinition {
        Objects.requireNonNull(key);
        Objects.requireNonNull(defaultValue);
        Objects.requireNonNull(category);
        choices = choices == null ? List.of() : List.copyOf(choices);
    }

    public Object normalize(Object value) {
        Objects.requireNonNull(value, "value for " + key);
        if (defaultValue instanceof Boolean && value instanceof Boolean) return value;
        if (defaultValue instanceof Integer && value instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d) && d == Math.rint(d) && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) {
                checkRange(d);
                return (int) d;
            }
        }
        if (defaultValue instanceof Double && value instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d)) { checkRange(d); return d; }
        }
        if (defaultValue instanceof String && value instanceof String s && (choices.isEmpty() || choices.contains(s))) return s;
        throw new IllegalArgumentException("Invalid value for " + key + ": " + value);
    }

    private void checkRange(double value) {
        if ((min != null && value < min) || (max != null && value > max))
            throw new IllegalArgumentException("Value outside range for " + key + ": " + value);
    }
}
