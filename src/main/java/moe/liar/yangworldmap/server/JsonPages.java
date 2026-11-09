package moe.liar.yangworldmap.server;

import java.util.ArrayList;
import java.util.List;

/** Builds bounded JSON arrays and page envelopes from individually serialized items. */
public final class JsonPages {
    private JsonPages() {}

    static String prefix(long sequence, int index, int count, String field) {
        return "{\"sequence\":" + sequence + ",\"index\":" + index + ",\"count\":" + count + ",\"" + field + "\":[";
    }

    /** Lengths are Java UTF-16 characters, matching writeUtf's character limit. */
    public static List<String> pages(List<String> items, long sequence, String field, int max) {
        String reserved = prefix(sequence, Integer.MAX_VALUE, Integer.MAX_VALUE, field);
        int capacity = max - reserved.length() - 2; // closing ]}
        if (capacity < 0) throw new IllegalArgumentException("Page header exceeds the payload limit");
        List<List<String>> groups = new ArrayList<>();
        List<String> group = new ArrayList<>();
        int length = 0;
        for (String item : items) {
            if (item.length() > capacity) throw new IllegalArgumentException("An item exceeds the payload limit");
            int added = item.length() + (group.isEmpty() ? 0 : 1);
            if (added > capacity - length) {
                groups.add(group);
                group = new ArrayList<>();
                length = 0;
                added = item.length();
            }
            group.add(item);
            length += added;
        }
        if (!group.isEmpty() || groups.isEmpty()) groups.add(group);
        List<String> result = new ArrayList<>(groups.size());
        for (int i = 0; i < groups.size(); i++)
            result.add(prefix(sequence, i, groups.size(), field) + String.join(",", groups.get(i)) + "]}");
        return result;
    }

    /** Returns the longest prefix that fits the legacy unpaged array. */
    public static String legacy(List<String> items, int max) {
        if (max < 2) throw new IllegalArgumentException("Array header exceeds the payload limit");
        StringBuilder out = new StringBuilder("[");
        boolean first = true;
        for (String item : items) {
            int added = item.length() + (first ? 0 : 1);
            if (added > max - out.length() - 1) break;
            if (!first) out.append(',');
            out.append(item);
            first = false;
        }
        return out.append(']').toString();
    }
}
