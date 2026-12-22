package moe.liar.yangworldmap.client;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.config.ServerPolicy;
import moe.liar.yangworldmap.core.PageAssembler;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.core.WaypointValidator;
import moe.liar.yangworldmap.network.CollaborationMessages;

import java.util.*;

/** Connection-scoped data pushed by the server: policy, public points, team positions and claims. Client thread only. */
final class CollaborationState {
    private static final Gson GSON = new Gson();
    private static final String PUBLIC_TYPE = "public";

    private ServerPolicy adminPolicy = new ServerPolicy();
    private final List<Waypoint> publicPoints = new ArrayList<>();
    private final List<Waypoint> publicView = Collections.unmodifiableList(publicPoints);
    private final Map<String, MapClient.TeamContact> team = new LinkedHashMap<>();
    private List<MapClient.Claim> claims = List.of();
    private static final int MAX_PUBLIC_ITEMS = 4096;
    private long publicRevision;
    private static final int MAX_CLAIM_ITEMS = 4096;
    private final PageAssembler<CollaborationMessages.PublicPointPayload> publicPages = new PageAssembler<>(MAX_PUBLIC_ITEMS, MAX_PUBLIC_ITEMS);
    private final PageAssembler<MapClient.Claim> claimPages = new PageAssembler<>(MAX_CLAIM_ITEMS, MAX_CLAIM_ITEMS);
    private final PageAssembler<MapClient.TeamContact> teamPages = new PageAssembler<>(4096, 65536);

    List<Waypoint> publicPoints() { return publicView; }
    long publicPointsRevision() { return publicRevision; }
    /** Server points are tagged on receipt; local waypoint types never use this tag. */
    static boolean isPublic(Waypoint w) { return w != null && PUBLIC_TYPE.equals(w.type); }
    List<MapClient.TeamContact> team() { return List.copyOf(team.values()); }
    List<MapClient.Claim> claims() { return claims; }
    /** A defensive copy: the policy editor mutates what it is given. */
    ServerPolicy adminPolicy() { return adminPolicy.copy(); }
    long adminPolicyVersion() { return adminPolicy.version; }

    void clearTeam() { team.clear(); teamPages.clear(); }
    void expireTeam(long now) { team.values().removeIf(c -> c.expiresAt() < now - 5000); }
    void clearPolicy(MapSettings settings) { settings.clearServerPolicy(); adminPolicy = new ServerPolicy(); }
    void clearAll(MapSettings settings) {
        if (!publicPoints.isEmpty()) publicRevision++;
        publicPoints.clear(); publicPages.clear(); claims = List.of(); claimPages.clear(); clearTeam();
        clearPolicy(settings);
    }

    void capabilitiesChanged(Set<String> capabilities) {
        if (!capabilities.contains("team_positions")) clearTeam();
        if (!capabilities.contains("public_points") && !capabilities.contains("public_points_page")) {
            if (!publicPoints.isEmpty()) publicRevision++;
            publicPoints.clear(); publicPages.clear();
        }
        if (!capabilities.contains("claims") && !capabilities.contains("claims_page")) { claims = List.of(); claimPages.clear(); }
    }

    /** Applies one message. Returns false when {@code kind} is not collaboration data. */
    boolean receive(String kind, String json, MapSettings settings) {
        switch (kind) {
            case "policy_snapshot" -> settings.setServerPolicy(GSON.fromJson(json, ServerPolicy.class));
            case "admin_policy" -> {
                ServerPolicy next = GSON.fromJson(json, ServerPolicy.class);
                if (next == null || next.rules == null) throw new IllegalArgumentException("Invalid admin policy");
                adminPolicy = next;
            }
            case "public_points" -> replacePublic(decodeArray(json, CollaborationMessages.PublicPointPayload[].class));
            case "public_points_page" -> page(json, "items", CollaborationMessages.PublicPointPayload[].class, publicPages).ifPresent(this::replacePublic);
            case "claims" -> replaceClaims(decodeArray(json, MapClient.Claim[].class));
            case "claims_page" -> page(json, "items", MapClient.Claim[].class, claimPages).ifPresent(this::replaceClaims);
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

    private static <T> Optional<List<T>> page(String json, String field, Class<T[]> type, PageAssembler<T> assembler) {
        JsonObject page = GSON.fromJson(json, JsonObject.class);
        if (page == null || !page.has("sequence") || !page.has("index") || !page.has("count") || !page.has(field))
            throw new IllegalArgumentException("Invalid snapshot page");
        T[] items = GSON.fromJson(page.get(field), type);
        if (items == null) throw new IllegalArgumentException("Invalid snapshot page items");
        return assembler.accept(page.get("sequence").getAsLong(), page.get("index").getAsInt(), page.get("count").getAsInt(), Arrays.asList(items));
    }
    private void replacePublic(List<CollaborationMessages.PublicPointPayload> snapshot) {
        if (snapshot.size() > MAX_PUBLIC_ITEMS) throw new IllegalArgumentException("Too many public points");
        List<Waypoint> valid = new ArrayList<>(snapshot.size());
        for (var src : snapshot) {
            if (src == null || !WaypointValidator.isValidPublicPoint(src.id(), src.name(), src.dimension(), src.x(), src.y(), src.z(), false))
                throw new IllegalArgumentException("Invalid public point");
            Waypoint p = new Waypoint();
            p.id = src.id(); p.name = src.name(); p.dimension = src.dimension();
            p.x = src.x(); p.y = src.y(); p.z = src.z(); p.color = src.color();
            p.type = PUBLIC_TYPE;
            valid.add(p);
        }
        publicPoints.clear();
        publicPoints.addAll(valid);
        publicRevision++;
    }
    private void replaceClaims(List<MapClient.Claim> snapshot) {
        if (snapshot.size() > MAX_CLAIM_ITEMS) throw new IllegalArgumentException("Too many claims");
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
