package moe.liar.yangworldmap.terrain;

/** Yield between quadrants, always finishing a started group of four base tiles. */
public final class TileBuildBudget {
    private int remaining;
    public TileBuildBudget(int baseTiles) { remaining = baseTiles; }
    public void consumeBase() { remaining--; }
    public boolean shouldYield(int parentLod) { return parentLod >= 2 && remaining <= 0; }
}
