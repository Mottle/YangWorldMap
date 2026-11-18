package moe.liar.yangworldmap.terrain;

import net.minecraft.resources.Identifier;

/** A registered texture and its world-space bounds. Drawing belongs to the UI. */
public record MapTile(Identifier texture, int x, int z, int size, long revision, Change change,
                      int sourceX, int sourceZ, int sourceSize) {
    /** Changed source pixels, with exclusive maximum coordinates, since baseRevision. */
    public record Change(long baseRevision, int minX, int minZ, int maxX, int maxZ, int pixelWidth, int pixelHeight) { }
    public MapTile(Identifier texture, int x, int z, int size, long revision, Change change) { this(texture, x, z, size, revision, change, x, z, size); }
    public MapTile(Identifier texture, int x, int z, int size, long revision) { this(texture, x, z, size, revision, null); }
    public MapTile(Identifier texture, int x, int z, int size) { this(texture, x, z, size, 0); }
}
