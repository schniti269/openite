package dev.schniti.lodseedgen.lod;

import dev.schniti.lodseedgen.config.LodEngineConfig;

/**
 * Deterministic 4-zone spatial classifier, tunable LOD curve, Bayer dither band,
 * and coarse-to-fine cold-start priority rule.
 */
public final class LodZonePolicy {
    public enum Zone {
        ZONE_1_REAL_MC,
        ZONE_2_NVIDIUM_HYBRID,
        ZONE_3_LOD_TRANSITION,
        ZONE_4_SEEDGEN_HORIZON,
        OUT_OF_RANGE
    }

    private LodZonePolicy() {}

    public static Zone classify(float distanceChunks, LodEngineConfig cfg) {
        if (distanceChunks <= cfg.rSimChunks) {
            return Zone.ZONE_1_REAL_MC;
        }
        if (distanceChunks <= cfg.rFullChunks) {
            return Zone.ZONE_2_NVIDIUM_HYBRID;
        }
        float rMid = cfg.rMidChunks();
        if (distanceChunks <= rMid) {
            return Zone.ZONE_3_LOD_TRANSITION;
        }
        if (distanceChunks <= cfg.rMaxChunks) {
            return Zone.ZONE_4_SEEDGEN_HORIZON;
        }
        return Zone.OUT_OF_RANGE;
    }

    /**
     * Exact Java mirror of computeTargetLod() in shaders/include/lod_common.glsl.
     */
    public static int computeTargetLod(float distanceChunks, float rFullChunks, float sharpnessK) {
        if (distanceChunks <= rFullChunks) {
            return 0;
        }
        double raw = sharpnessK * (Math.log(distanceChunks / rFullChunks) / Math.log(2.0)) + 1.0;
        int lod = (int) Math.floor(raw);
        return Math.max(1, Math.min(LodOctreeManager.MAX_LOD_LEVEL, lod));
    }

    /**
     * Exact Java mirror of computeDitherAlpha() in shaders/include/lod_common.glsl.
     */
    public static float computeDitherAlpha(float distanceChunks, float boundaryChunks, float blendWidth) {
        if (blendWidth <= 0.001f) {
            return distanceChunks >= boundaryChunks ? 1.0f : 0.0f;
        }
        float t = (distanceChunks - (boundaryChunks - blendWidth * 0.5f)) / blendWidth;
        return Math.max(0.0f, Math.min(1.0f, t));
    }

    /**
     * Cold-start priority score: higher values dispatch first.
     * Prioritizes coarse LODs (5 -> 4 -> 3) first so the entire horizon fills in <100ms,
     * then refines closer rings inward toward the player.
     */
    public static float computeBootstrapPriority(int lodLevel, float distanceChunks, boolean worldBootstrapped) {
        if (!worldBootstrapped) {
            return (lodLevel * 10_000.0f) - distanceChunks;
        }
        return -distanceChunks - (lodLevel * 32.0f);
    }
}
