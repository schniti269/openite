package dev.schniti.lodseedgen.worldgen;

import dev.schniti.lodseedgen.lod.BrickProvenance;

/**
 * Per-dimension 3-tier worldgen coordinator (Overworld, Nether, End, and modded dimensions).
 * Supports GPU-lowered DensityFunction graphs with automatic per-dimension CPU fallback,
 * async multi-core STRUCTURE_STARTS Jigsaw rasterization, and multiplayer seed-absent mode.
 */
public interface DimensionWorldgenPipeline {
    enum Tier1Backend {
        /** Fused SRAM gen+mesh or 2-pass GPU compute shader lowered from NoiseRouter AST. */
        GPU_COMPILED_GLSL,
        /** Multi-core ForkJoinPool N-sized CPU fallback for opaque modded DensityFunctions. */
        CPU_FALLBACK_FORKJOIN,
        /** Multiplayer server with unknown seed: SeedGen disabled, visited-chunk cache only. */
        DISABLED_NO_SEED
    }

    String getDimensionId();

    Tier1Backend getActiveTier1Backend();

    /** Queues Tier 1 N-sized terrain generation for a brick. */
    void enqueueTier1Terrain(long brickKey, int generationEpoch);

    /** Queues Tier 2 async multi-core CPU STRUCTURE_STARTS Jigsaw rasterization for a brick. */
    void enqueueTier2Structures(long brickKey, int generationEpoch);

    /** Tier 3: Atomically upgrades a Zone 2 brick with real Sodium 1x1x1 chunk geometry. */
    void onRealChunkReady(int chunkX, int chunkZ, BrickProvenance provenance);
}
