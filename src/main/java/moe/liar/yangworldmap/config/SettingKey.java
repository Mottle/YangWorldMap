package moe.liar.yangworldmap.config;

import java.util.Objects;

/** Typed identifier for a setting registered in {@link MapSettings}. */
public record SettingKey<T>(String id, Class<T> type) {
    public SettingKey {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
    }
}
