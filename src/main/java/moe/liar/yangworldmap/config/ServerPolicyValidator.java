package moe.liar.yangworldmap.config;

import java.util.Map;
import java.util.Set;

/** Shared validation rules for {@link ServerPolicy} across config, server, and UI. */
public final class ServerPolicyValidator {
    private static final Set<String> MODES = Set.of("force", "default", "limit");

    private ServerPolicyValidator() {}

    public static boolean isScalar(Object value) {
        return value instanceof Boolean
                || (value instanceof String s && s.length() <= 4096)
                || (value instanceof Number n && Double.isFinite(n.doubleValue()));
    }

    public static boolean isApplicable(ServerPolicy.Rule rule, Map<String, SettingDefinition> registry) {
        return rule != null && rule.key != null && rule.mode != null
                && registry.containsKey(rule.key) && MODES.contains(rule.mode);
    }

    /**
     * Validates a single applicable rule. Returns {@code null} when valid, or an error key string.
     */
    public static String validateRule(ServerPolicy.Rule r, Map<String, SettingDefinition> registry,
                                      boolean checkBoundsAgainstDef, boolean checkAllowedLimit) {
        if (r == null || r.key == null || r.mode == null) return "invalid_rule";
        SettingDefinition def = registry.get(r.key);
        if (def == null) return "unknown_key";
        if (!MODES.contains(r.mode)) return "invalid_mode";
        try {
            if (!"limit".equals(r.mode)) {
                if (!isScalar(r.value)) return "invalid_value";
                def.normalize(r.value);
                return null;
            }
            if (r.min == null && r.max == null && (r.allowed == null || r.allowed.isEmpty())) return "empty_limit";
            if (r.allowed != null && r.allowed.isEmpty()) return "empty_limit";
            if ((r.min != null && !(r.min instanceof Number)) || (r.max != null && !(r.max instanceof Number))) return "invalid_bounds";
            if ((r.min != null || r.max != null) && !(def.defaultValue() instanceof Number)) return "bounds_numeric";
            double min = r.min == null ? Double.NEGATIVE_INFINITY : ((Number) r.min).doubleValue();
            double max = r.max == null ? Double.POSITIVE_INFINITY : ((Number) r.max).doubleValue();
            if ((r.min != null && !Double.isFinite(min)) || (r.max != null && !Double.isFinite(max))) return "invalid_bounds";
            if (min > max) return "reversed_bounds";
            if (checkBoundsAgainstDef) {
                if ((r.min != null && def.max() != null && min > def.max())
                        || (r.max != null && def.min() != null && max < def.min())) {
                    return "bounds_outside_range";
                }
            }
            if (r.allowed != null) {
                if ((checkAllowedLimit && r.allowed.size() > 64) || r.allowed.stream().anyMatch(v -> !isScalar(v))) {
                    return "invalid_allowed";
                }
                for (Object value : r.allowed) def.normalize(value);
            }
            return null;
        } catch (IllegalArgumentException | NullPointerException ex) {
            return "invalid_value";
        }
    }
}
