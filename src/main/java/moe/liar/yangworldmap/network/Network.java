package moe.liar.yangworldmap.network;

import moe.liar.yangworldmap.server.CollaborationServer;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import com.google.gson.Gson;
import java.util.*;

/** Optional play channels. The registrar version is deliberately stable; compatibility is negotiated in the payload. */
public final class Network {
    public static final int PROTOCOL = 1;
    public static final Set<String> CAPABILITIES = Set.of("identity", "policy", "public_points", "team_positions", "claims", "public_points_page", "claims_page", "chunk_actions");
    private static final Set<String> LEGACY_CAPABILITIES = Set.of("identity", "policy", "public_points", "team_positions", "claims");
    private static final Gson GSON = new Gson();
    public record Hello(int protocol, Set<String> capabilities) {}
    // readUtf permits up to three UTF-8 bytes per character; including the kind and
    // length prefixes this stays below the vanilla 32767-byte serverbound limit.
    public static final int MAX_JSON = 8192;
    /** Reserve headroom for server version bumps while staying strictly inside {@link #MAX_JSON}. */
    public static final int MAX_POLICY_JSON = MAX_JSON - 64;
    private static ClientBridge bridge;
    private static boolean negotiated;
    private static boolean identityReceived;
    private static Set<String> capabilities = Set.of();
    private Network() {}

    public record Serverbound(String kind, String json) implements CustomPacketPayload {
        public static final Type<Serverbound> TYPE = new Type<>(Identifier.fromNamespaceAndPath("yangworldmap", "request"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Serverbound> CODEC = StreamCodec.of(
            (buf, value) -> { buf.writeUtf(value.kind, 32); buf.writeUtf(value.json, MAX_JSON); },
            buf -> new Serverbound(buf.readUtf(32), buf.readUtf(MAX_JSON)));
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }
    public record Clientbound(String kind, String json) implements CustomPacketPayload {
        public static final Type<Clientbound> TYPE = new Type<>(Identifier.fromNamespaceAndPath("yangworldmap", "response"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Clientbound> CODEC = StreamCodec.of(
            (buf, value) -> { buf.writeUtf(value.kind, 32); buf.writeUtf(value.json, MAX_JSON); },
            buf -> new Clientbound(buf.readUtf(32), buf.readUtf(MAX_JSON)));
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }

    /** Register on the mod event bus. */
    public static void registerPayloads(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar("1").optional();
        registrar.playToServer(Serverbound.TYPE, Serverbound.CODEC, (payload, context) ->
            CollaborationServer.receive((net.minecraft.server.level.ServerPlayer) context.player(), payload));
        registrar.playToClient(Clientbound.TYPE, Clientbound.CODEC, (payload, context) -> receive(payload));
    }
    public static String hello() { return GSON.toJson(new Hello(PROTOCOL, CAPABILITIES)); }
    /** Intersect first: a dependency must be supported by both peers, not merely advertised locally. */
    private static Set<String> intersectCapabilities(Set<String> local, Set<String> remote) {
        Set<String> common = new HashSet<>(local);
        common.retainAll(remote);
        if (!common.contains("identity")) {
            common.removeAll(Set.of("policy", "public_points", "team_positions", "claims", "public_points_page", "claims_page", "chunk_actions"));
        }
        return Set.copyOf(common);
    }
    /** A legacy numeric hello implies the features supported by protocol 1. */
    public static Set<String> negotiate(String json) {
        if (Integer.toString(PROTOCOL).equals(json)) return intersectCapabilities(CAPABILITIES, LEGACY_CAPABILITIES);
        try {
            Hello hello = GSON.fromJson(json, Hello.class);
            if (hello == null || hello.protocol() != PROTOCOL || hello.capabilities() == null || hello.capabilities().size() > 128) return null;
            return intersectCapabilities(CAPABILITIES, hello.capabilities());
        } catch (RuntimeException ex) { return null; }
    }
    public static String capabilityFor(String kind) {
        return switch (kind) {
            case "identity" -> "identity";
            case "policy_snapshot", "admin_policy", "policy_error", "request_policy", "update_policy" -> "policy";
            case "team_page" -> "team_positions";
            case "public_points" -> "public_points";
            case "claims" -> "claims";
            case "public_points_page" -> "public_points_page";
            case "claims_page" -> "claims_page";
            case "chunk_action", "chunk_action_result" -> "chunk_actions";
            default -> null;
        };
    }
    static void install(ClientBridge value) { bridge = value; negotiated = false; identityReceived = false; capabilities = Set.of(); }
    static void disconnected() { negotiated = false; identityReceived = false; capabilities = Set.of(); if (bridge != null) bridge.disconnected(); }
    private static void receive(Clientbound payload) {
        if (bridge == null) return;
        if (payload.kind().equals("hello")) {
            Set<String> common = negotiate(payload.json());
            negotiated = common != null;
            identityReceived = false;
            capabilities = negotiated ? common : Set.of();
            bridge.capabilitiesChanged(negotiated, capabilities);
            if (negotiated) bridge.send(new Serverbound("hello", payload.json().equals(Integer.toString(PROTOCOL)) ? Integer.toString(PROTOCOL) : hello()));
        } else if (negotiated && capabilityFor(payload.kind()) != null && capabilities.contains(capabilityFor(payload.kind()))) {
            if (payload.kind().equals("identity")) {
                ClientBridge receiver = bridge;
                receiver.receive(payload.kind(), payload.json());
                if (bridge == receiver && negotiated && capabilities.contains("identity")) identityReceived = true;
            } else if (identityReceived) bridge.receive(payload.kind(), payload.json());
        }
    }
    static void requestPolicy() { send("request_policy", "{}"); }
    static void updatePolicy(String json) { send("update_policy", json); }
    static void sendChunkAction(String json) { send("chunk_action", json); }
    private static void send(String kind, String json) {
        if (!negotiated || bridge == null) throw new IllegalStateException("No negotiated server collaboration session");
        if (!capabilities.contains(capabilityFor(kind))) throw new IllegalStateException("Server does not support " + kind);
        if (json == null || json.length() > MAX_JSON) throw new IllegalArgumentException("payload too large");
        bridge.send(new Serverbound(kind, json));
    }
}
