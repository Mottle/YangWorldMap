package moe.liar.yangworldmap.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Transport-neutral policy snapshot. Null scope fields match all contexts. */
public final class ServerPolicy {
    public long version;
    /** Operators at level 2 or higher bypass force and limit unless disabled. */
    public boolean exemptOperators = true;
    public List<Rule> rules = new ArrayList<>();

    public ServerPolicy copy() {
        ServerPolicy copy = new ServerPolicy();
        copy.version = version;
        copy.exemptOperators = exemptOperators;
        if (rules != null) for (Rule rule : rules) copy.rules.add(rule == null ? null : rule.copy());
        return copy;
    }

    public static final class Rule {
        public String key, mode, reason, dimension, player, permission;
        public Object value, min, max;
        public List<Object> allowed;

        public Rule copy() {
            Rule copy = new Rule();
            copy.key = key; copy.mode = mode; copy.reason = reason;
            copy.dimension = dimension; copy.player = player; copy.permission = permission;
            copy.value = value; copy.min = min; copy.max = max;
            copy.allowed = allowed == null ? null : new ArrayList<>(allowed);
            return copy;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Rule rule)) return false;
            return Objects.equals(key, rule.key) && Objects.equals(mode, rule.mode)
                    && Objects.equals(reason, rule.reason) && Objects.equals(dimension, rule.dimension)
                    && Objects.equals(player, rule.player) && Objects.equals(permission, rule.permission)
                    && Objects.equals(value, rule.value) && Objects.equals(min, rule.min)
                    && Objects.equals(max, rule.max) && Objects.equals(allowed, rule.allowed);
        }

        @Override
        public int hashCode() {
            return Objects.hash(key, mode, reason, dimension, player, permission, value, min, max, allowed);
        }
    }
}
