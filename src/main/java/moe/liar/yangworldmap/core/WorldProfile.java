package moe.liar.yangworldmap.core;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
public class WorldProfile {
    public String id = UUID.randomUUID().toString(), name = "";
    public List<String> bindings = new ArrayList<>();
    public List<MapInstance> instances = new ArrayList<>();
}
