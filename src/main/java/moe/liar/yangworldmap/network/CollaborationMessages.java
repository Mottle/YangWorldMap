package moe.liar.yangworldmap.network;

import java.util.List;

/** Shared pure-Java wire DTOs exchanged between server and client. */
public final class CollaborationMessages {
    private CollaborationMessages() {}

    public record IdentityPayload(String worldId, String dimension, String player, List<String> permissions,
                                  int operatorLevel, boolean admin, boolean claimActions) {}

    public record PublicPointPayload(String id, String name, String dimension, double x, double y, double z, int color) {}

    public record ChunkActionRequest(String action, String dimension, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {}

    public record ChunkActionResult(boolean ok, String action, String message) {}
}
