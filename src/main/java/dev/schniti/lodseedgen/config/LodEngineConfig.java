package dev.schniti.lodseedgen.config;

/**
 * Unified 5-slider user configuration contract replacing multi-mod LOD setups.
 * Defaults are tuned for an 8 GB VRAM GPU (e.g., RTX 4070 Laptop GPU).
 */
public final class LodEngineConfig {
    /** Zone 1: Synced to vanilla Minecraft render distance (chunks). */
    public int rSimChunks = 16;

    /** Zone 2: Full 1x1x1 Nvidium hybrid plateau radius (chunks). 64 for 8 GB VRAM, 96+ for 12 GB+. */
    public int rFullChunks = 64;

    /** Zone 4: Maximum GPU SeedGen horizon radius (chunks). */
    public int rMaxChunks = 1024;

    /** Single LOD curve sharpness parameter k in [0.6, 2.0]. Lower = flatter/higher quality. */
    public float lodCurveSharpness = 1.10f;

    /** Screen-space 4x4 Bayer dither blend band width (chunks) across zone/LOD boundaries. */
    public int ditherBlendChunks = 8;

    /** Hard VRAM cap for this mod's GPU pools (MB). Keeps 8 GB GPUs safely under WDDM paging. */
    public int vramBudgetMb = 2200;

    /** Enable Tier 2 async multi-core CPU structure rasterization (villages, mansions, modded structures). */
    public boolean enableStructures = true;

    /** Optional manual seed override for multiplayer servers that do not expose the world seed. */
    public Long manualMultiplayerSeed = null;

    /** Incremented whenever curve/structure settings change to refresh non-player-modified bricks. */
    public int generationEpoch = 1;
}
