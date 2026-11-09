package moe.liar.yangworldmap.client.ui;

import dev.fallacy.lib.ui.api.UiDocument;
import dev.fallacy.lib.ui.document.UiDocumentCodec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** Bundled layout JSON is the single source of a window; resource packs may still override it by ID. */
public final class BundledLayouts {
    private BundledLayouts() {}

    public static UiDocument load(String name) {
        String path = "/assets/yangworldmap/fallacy/ui/layouts/" + name + ".json";
        try (var in = BundledLayouts.class.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("Missing bundled layout " + path);
            // Resource themes and stylesheets load after definitions register; the resource layout still references them.
            var json = com.google.gson.JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            json.remove("theme"); json.remove("stylesheets");
            return UiDocumentCodec.decode(json.toString(), path);
        } catch (IOException ex) { throw new UncheckedIOException(ex); }
    }
}
