package moe.liar.yangworldmap.client;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.config.ServerPolicy;
import moe.liar.yangworldmap.core.PageAssembler;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.network.ClientBridge;

import java.util.*;

/** Connection-scoped data pushed by the server: policy, public points, team positions and claims. Client thread only. */
final class CollaborationState {
    private static final Gson GSON = new Gson();
    private static final String PUBLIC_TYPE = "public";

    private ServerPolicy serverPolicy = new ServerPolicy(), adminPolicy = new ServerPolicy();
    private final List<Waypoint> publicPoints = new ArrayList<>();
    private final List<Waypoint> publicView = Collections.unmodifiableList(publicPoints);
    private final Map<String, MapClient.TeamContact> team = new LinkedHashMap<>();
    private List<MapClient.Claim> claims = List.of();
    private final PageAssembler<Waypoint> publicPages = new PageAssembler<>(128, 128);
    private final PageAssembler<MapClient.Claim> claimPages = new PageAssembler<>(128, 128);
    private final PageAssembler<MapClient.TeamContact> teamPages = new PageAssembler<>(4096, 65536);

    List<Waypoint> publicPoints() { return publicView; }
    /** Server points are tagged on receipt; local waypoint types never use this tag. */
    static boolean isPublic(Waypoint w) { return PUBLIC_TYPE.equals(w.type); }
    List<MapClient.TeamContact> team() { return List.copyOf(team.values()); }
    List<MapClient.Claim> claims() { return claims; }
    /** A defensive copy: the policy editor mutates what it is given. */
    ServerPolicy adminPolicy() { return GSON.fromJson(GSON.toJson(adminPolicy), ServerPolicy.class); }

    void clearTeam() { team.clear(); teamPages.clear(); }
    void expireTeam(long now) { team.values().removeIf(c -> c.expiresAt() < now - 5000); }
    void clearPolicy(MapSettings settings) { settings.clearServerPolicy(); serverPolicy = new ServerPolicy(); adminPolicy = new ServerPolicy(); }
    /** Instance-scoped data; the policy belongs to the connection and survives an instance switch. */
    void clearShared() {
        publicPoints.clear(); publicPages.clear(); claims = List.of(); claimPages.clear(); clearTeam();
    }
    void clearAll(MapSettings settings) { clearShared(); clearPolicy(settings); }

    void capabilitiesChanged(boolean compatible, Set<String> capabilities) {
        if (!capabilities.contains("team_positions")) clearTeam();
        if (!capabilities.contains("public_points") && !capabilities.contains("public_points_page")) { publicPoints.clear(); publicPages.clear(); }
        if (!capabilities.contains("claims") && !capabilities.contains("claims_page")) { claims = List.of(); claimPages.clear(); }
    }

    /** Applies one message. Returns false when {@code kind} is not collaboration data. */
    boolean receive(String kind, String json, MapSettings settings) {
        switch (kind) {
            case "policy_snapshot" -> { ServerPolicy candidate = GSON.fromJson(json, ServerPolicy.class); settings.setServerPolicy(candidate); serverPolicy = candidate; }
            case "policy_delta" -> applyPolicyDelta(GSON.fromJson(json, JsonObject.class), settings);
            case "admin_policy" -> {
                ServerPolicy next = GSON.fromJson(json, ServerPolicy.class);
                if (next == null || next.rules == null) throw new IllegalArgumentException("Invalid admin policy");
                adminPolicy = next;
            }
            case "public_points" -> replacePublic(decodeArray(json, Waypoint[].class));
            case "public_points_page" -> page(json, "items", Waypoint[].class, publicPages).ifPresent(this::replacePublic);
            case "claims" -> replaceClaims(decodeArray(json, MapClient.Claim[].class));
            case "claims_page" -> page(json, "items", MapClient.Claim[].class, claimPages).ifPresent(this::replaceClaims);
            case "team" -> replaceTeam(decodeArray(json, MapClient.TeamContact[].class));
            case "team_page" -> page(json, "positions", MapClient.TeamContact[].class, teamPages).ifPresent(this::replaceTeam);
            default -> { return false; }
        }
        return true;
    }

    private static <T> List<T> decodeArray(String json, Class<T[]> type) {
        T[] array = GSON.fromJson(json, type);
        if (array == null) throw new IllegalArgumentException("Expected array");
        return Arrays.asList(array);
    }

    private void applyPolicyDelta(JsonObject delta, MapSettings settings) {
        if (delta == null || !delta.has("baseVersion") || !delta.has("version") || !delta.has("exemptOperators")
                || !delta.has("removed") || !delta.has("added")) throw new IllegalArgumentException("Invalid policy delta");
        if (delta.get("baseVersion").getAsLong() != serverPolicy.version) { ClientBridge.requestPolicy(); return; }
        ServerPolicy candidate = GSON.fromJson(GSON.toJson(serverPolicy), ServerPolicy.class);
        if (candidate.rules == null) candidate.rules = new ArrayList<>();
        ServerPolicy.Rule[] removedRules = GSON.fromJson(delta.get("removed"), ServerPolicy.Rule[].class);
        ServerPolicy.Rule[] addedRules = GSON.fromJson(delta.get("added"), ServerPolicy.Rule[].class);
        if (removedRules == null || addedRules == null) throw new IllegalArgumentException("Invalid policy delta rules");
        for (ServerPolicy.Rule removed : removedRules) {
            String encoded = GSON.toJson(removed);
            for (int n = 0; n < candidate.rules.size(); n++) if (GSON.toJson(candidate.rules.get(n)).equals(encoded)) { candidate.rules.remove(n); break; }
        }
        candidate.rules.addAll(Arrays.asList(addedRules));
        candidate.version = delta.get("version").getAsLong(); candidate.exemptOperators = delta.get("exemptOperators").getAsBoolean();
        settings.setServerPolicy(candidate); serverPolicy = candidate;
    }

    private static <T> Optional<List<T>> page(String json, String field, Class<T[]> type, PageAssembler<T> assembler) {
        JsonObject page = GSON.fromJson(json, JsonObject.class);
        if (page == null || !page.has("sequence") || !page.has("index") || !page.has("count") || !page.has(field))
            throw new IllegalArgumentException("Invalid snapshot page");
        T[] items = GSON.fromJson(page.get(field), type);
        if (items == null) throw new IllegalArgumentException("Invalid snapshot page items");
        return assembler.accept(page.get("sequence").getAsLong(), page.get("index").getAsInt(), page.get("count").getAsInt(), Arrays.asList(items));
    }
    private void replacePublic(List<Waypoint> snapshot) {
        if (snapshot.size() > 128) throw new IllegalArgumentException("Too many public points");
        List<Waypoint> valid = new ArrayList<>(snapshot.size());
        for (Waypoint p : snapshot) {
            if (p == null || p.id == null || p.id.isBlank() || p.name == null || p.dimension == null || p.dimension.isBlank()
                    || !Double.isFinite(p.x) || !Double.isFinite(p.z) || (p.y != null && !Double.isFinite(p.y)))
                throw new IllegalArgumentException("Invalid public point");
            p.type = PUBLIC_TYPE;
            valid.add(p);
        }
        publicPoints.clear();
        publicPoints.addAll(valid);
    }
    private void replaceClaims(List<MapClient.Claim> snapshot) {
        if (snapshot.size() > 128) throw new IllegalArgumentException("Too many claims");
        for (MapClient.Claim c : snapshot) {
            if (c == null || c.id() == null || c.dimension() == null || c.dimension().isBlank() || c.label() == null
                    || c.minX() > c.maxX() || c.minZ() > c.maxZ())
                throw new IllegalArgumentException("Invalid claim");
        }
        claims = List.copyOf(snapshot);
    }
    private void replaceTeam(List<MapClient.TeamContact> snapshot) {
        long localExpiry = System.currentTimeMillis() + 15_000L;
        Map<String, MapClient.TeamContact> valid = new LinkedHashMap<>();
        for (MapClient.TeamContact c : snapshot) {
            if (c == null || c.id() == null || c.id().isBlank() || c.name() == null || c.dimension() == null || c.dimension().isBlank()
                    || !Double.isFinite(c.x()) || !Double.isFinite(c.y()) || !Double.isFinite(c.z()))
                throw new IllegalArgumentException("Invalid team contact");
            valid.put(c.id(), new MapClient.TeamContact(c.id(), c.name(), c.dimension(), c.x(), c.y(), c.z(), localExpiry));
        }
        team.clear();
        team.putAll(valid);
    }
}
