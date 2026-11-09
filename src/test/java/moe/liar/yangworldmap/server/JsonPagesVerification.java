package moe.liar.yangworldmap.server;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;

/** Paging checks for {@link JsonPages}; called from CoreVerification. */
public final class JsonPagesVerification {
    private JsonPagesVerification() {}
    public static void run() {
        Gson gson = new Gson();
        List<String> items = List.of(gson.toJson("a\"b"), gson.toJson("世界😀"), gson.toJson("x".repeat(25)));
        int max = JsonPages.prefix(-1, Integer.MAX_VALUE, Integer.MAX_VALUE, "items").length() + 2 + items.get(2).length();
        List<String> pages = JsonPages.pages(items, -1, "items", max);
        List<String> decoded = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            String page = pages.get(i);
            var object = JsonParser.parseString(page).getAsJsonObject();
            if (page.length() > max || object.get("sequence").getAsLong() != -1 || object.get("index").getAsInt() != i || object.get("count").getAsInt() != pages.size()) throw new AssertionError("Invalid page envelope");
            object.getAsJsonArray("items").forEach(value -> decoded.add(gson.toJson(value)));
        }
        if (!decoded.equals(items) || pages.size() < 2) throw new AssertionError("Items lost or not split");
        if (JsonParser.parseString(JsonPages.pages(List.of(), 0, "positions", max).get(0)).getAsJsonObject().getAsJsonArray("positions").size() != 0) throw new AssertionError("Empty page");
        String legacy = JsonPages.legacy(items, items.get(0).length() + 2);
        if (!legacy.equals("[" + items.get(0) + "]")) throw new AssertionError("Legacy boundary");
        try {
            JsonPages.pages(List.of("x".repeat(max)), 0, "items", max);
            throw new AssertionError("Oversized item accepted");
        } catch (IllegalArgumentException expected) { }
    }
}
