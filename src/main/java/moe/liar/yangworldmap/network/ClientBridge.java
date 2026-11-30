package moe.liar.yangworldmap.network;

/**
 * Implemented and installed by the client entry point. Callbacks run on the game thread.
 * The client must call disconnectedFromServer on every disconnect/server switch and
 * check the optional serverbound channel in send before using its client-only distributor.
 *
 * Message kinds: identity (worldId, dimension, player UUID, permissions, operatorLevel,
 * admin), policy_snapshot (ServerPolicy), admin_policy (editable unfiltered ServerPolicy),
 * policy_delta (baseVersion, version, exemptOperators, removed and added rule arrays),
 * policy_error (string), team_page (sequence, zero-based index, count, positions array;
 * each position has epoch-millisecond expiresAt),
 * public_points (legacy PublicPoint array), claims (legacy Claim array),
 * public_points_page and claims_page (sequence, index, count, items array; explicitly
 * negotiated paging capabilities, with at most 128 items per assembled collection).
 * Apply a delta only when
 * baseVersion matches the current snapshot; otherwise requestPolicy. Remove one matching
 * rule for each entry in removed, then append added. Snapshots replace previous state.
 * Buffer team pages by sequence and replace the prior team list only after all pages arrive;
 * discard incomplete older sequences. An empty team is sent as one empty page.
 */
public interface ClientBridge {
    /** A complete, bounded JSON message from the server. */
    void receive(String kind, String json);

    /** Send through the current play connection, after checking that the server has this channel. */
    void send(Network.Serverbound payload);

    /** Forget all connection-scoped policy and collaboration state. */
    void disconnected();

    /** Called on hello, including an incompatible protocol, before any message callbacks.
     * The set is the negotiated intersection after removing capabilities with unmet dependencies.
     * Identity is delivered before policy and other collaboration messages. */
    default void capabilitiesChanged(boolean compatible, java.util.Set<String> capabilities) { }


    static void install(ClientBridge bridge) { Network.install(bridge); }
    static void disconnectedFromServer() { Network.disconnected(); }
    static void requestPolicy() { Network.requestPolicy(); }
    static void updatePolicy(String json) { Network.updatePolicy(json); }
    static void sendChunkAction(String json) { Network.sendChunkAction(json); }
}
