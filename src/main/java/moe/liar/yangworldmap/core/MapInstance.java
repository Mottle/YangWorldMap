package moe.liar.yangworldmap.core;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
public class MapInstance {
    public String id = UUID.randomUUID().toString(), name = "";
    public Map<String, List<String>> fingerprints = new LinkedHashMap<>();
    /** Wall-clock time this instance was last entered; picks the default when fingerprints cannot decide. */
    public long lastUsedAt;
}
