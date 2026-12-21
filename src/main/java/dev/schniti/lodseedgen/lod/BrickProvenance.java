package dev.schniti.lodseedgen.lod;

/**
 * Monotonic provenance hierarchy for every 32x32x32 LOD brick.
 * Solves cold-start unbaked-world popping and protects player builds from SeedGen overwrites.
 */
public enum BrickProvenance {
    EMPTY(0),
    /** Fast cold-start coarse bootstrap (LOD 4/5) to eliminate empty void in <100ms. */
    SEEDGEN_COARSE(1),
    /** Tier 1 N-sized terrain + biome + surface rules at target LOD. */
    SEEDGEN_TERRAIN(2),
    /** Tier 2 async CPU structure/feature rasterization merged into the brick. */
    SEEDGEN_STRUCTURED(3),
    /** Tier 3 real Minecraft/Sodium 1x1x1 chunk geometry cached in VRAM (Zone 2). */
    REAL_CACHED(4),
    /** Player-edited brick persisted to DeltaBrickStore; never overwritten by SeedGen. */
    PLAYER_MODIFIED(5);

    public final int rank;

    BrickProvenance(int rank) {
        this.rank = rank;
    }

    public boolean canBeReplacedBy(BrickProvenance incoming, int currentEpoch, int incomingEpoch) {
        if (this == PLAYER_MODIFIED) {
            return incoming == PLAYER_MODIFIED;
        }
        if (incoming.rank > this.rank) {
            return true;
        }
        return incoming.rank == this.rank && incomingEpoch > currentEpoch;
    }
}
