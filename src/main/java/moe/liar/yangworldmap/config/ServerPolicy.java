package moe.liar.yangworldmap.config;

import java.util.ArrayList;
import java.util.List;

/** Transport-neutral policy snapshot. Null scope fields match all contexts. */
public final class ServerPolicy {
    public long version;
    /** Operators at level 2 or higher bypass force and limit unless disabled. */
    public boolean exemptOperators = true;
    public List<Rule> rules = new ArrayList<>();

    public static final class Rule {
        public String key, mode, reason, dimension, player, permission;
        public Object value, min, max;
        public List<Object> allowed;
    }
}
