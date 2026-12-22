package dev.schniti.lodseedgen.lod;

import dev.schniti.lodseedgen.config.LodEngineConfig;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.LongConsumer;

/**
 * Schedules N-sized LOD bricks around the camera with:
 * - Top-down coarse-to-fine cold-start bootstrapping (LOD 5 -> 4 -> 3 -> 2 -> 1 -> 0)
 * - Monotonic BrickProvenance protection (PLAYER_MODIFIED immune to SeedGen overwrites)
 * - LRU eviction when resident brick count approaches the GPU pool cap
 */
public final class LodOctreeManager {
    public static final int SECTION_VOXELS = 32; // 32x32x32 voxel brick per LOD node
    public static final int MAX_LOD_LEVEL = 5;   // Up to 32-block voxels (1024-block bricks)

    private record PendingTask(long nodeKey, float priority) {}

    private final LodEngineConfig config;
    private final int maxResidentBricks;
    private final Map<Long, BrickState> residentBricks = new HashMap<>();
    private final PriorityQueue<PendingTask> pendingQueue =
            new PriorityQueue<>(Comparator.comparingDouble(PendingTask::priority).reversed());

    private long frameCounter = 0;
    private boolean worldBootstrapped = false;
    private int forceLod = -1;

    public void setForceLod(int lod) {
        this.forceLod = lod;
    }

    public LodOctreeManager(int maxRadiusChunks) {
        this(createLegacyConfig(maxRadiusChunks), 4096);
    }

    public LodOctreeManager(LodEngineConfig config, int maxResidentBricks) {
        this.config = config;
        this.maxResidentBricks = Math.max(256, maxResidentBricks);
    }

    private static LodEngineConfig createLegacyConfig(int maxRadiusChunks) {
        LodEngineConfig cfg = new LodEngineConfig();
        cfg.rMaxChunks = maxRadiusChunks;
        cfg.validate();
        return cfg;
    }

    /**
     * Evaluates concentric LOD bricks around the camera and queues missing or stale ones.
     */
    public void updateAroundCamera(double camX, double camY, double camZ) {
        frameCounter++;
        long nowMs = System.currentTimeMillis();

        for (int lod = MAX_LOD_LEVEL; lod >= 0; lod--) {
            if (forceLod >= 0 && lod != forceLod) {
                continue;
            }
            int brickWorldSize = LodNodeKey.brickWorldSizeBlocks(lod);
            float brickRadiusChunks = brickWorldSize * 0.0625f;

            // Compute exact [minDist, maxDist] in chunks using effectiveRFull (capped at 32c so LOD 0..5 have ZERO gaps!)
            float effectiveRFull = Math.min(config.rFullChunks, 32.0f);
            float minDistChunks = (forceLod >= 0 || lod == 0) ? 0.0f : (float) (effectiveRFull * Math.pow(2.0, (lod - 1.0) / config.lodCurveSharpness));
            float maxDistChunks = (forceLod >= 0)
                    ? Math.min(48.0f, (float) config.rMaxChunks)
                    : ((lod == MAX_LOD_LEVEL)
                    ? (float) config.rMaxChunks
                    : Math.min((float) config.rMaxChunks, (float) (effectiveRFull * Math.pow(2.0, (double) lod / config.lodCurveSharpness))));
            if (minDistChunks > config.rMaxChunks) {
                continue;
            }

            // Exact continuous non-overlapping coverage from 0 to R_max with zero gaps!
            // Cap LOD 0 to <= 16 bricks (32 chunks) and ensure rFull aligns cleanly with LOD 1..5.
            int maxRingBricks = (lod == 0) ? 16 : (lod == 1 ? 16 : 18);
            int outerBricks = Math.min(maxRingBricks, (int) Math.ceil((maxDistChunks + brickRadiusChunks) * 16.0f / brickWorldSize));
            int centerBx = Math.floorDiv((int) Math.floor(camX), brickWorldSize);
            int centerBz = Math.floorDiv((int) Math.floor(camZ), brickWorldSize);

            // Cover ocean seabed (Y=0..31, by=0), sea level (Y=32..63, by=1), AND surface hills (Y=64..127, by=2..3)!
            // Ensures dhDepthTex1 always has real seabed depth under dh_water (fixes 24km void layerDist!).
            int minBy = 0;
            int maxBy = (lod == 0) ? 3 : (lod == 1 ? 1 : 0);

            for (int dz = -outerBricks; dz <= outerBricks; dz++) {
                for (int dx = -outerBricks; dx <= outerBricks; dx++) {
                    int bx = centerBx + dx;
                    int bz = centerBz + dz;
                    float distBlocks = (float) Math.hypot((bx + 0.5) * brickWorldSize - camX, (bz + 0.5) * brickWorldSize - camZ);
                    float distChunks = distBlocks * (1.0f / 16.0f);

                    if (distChunks > maxDistChunks + brickRadiusChunks) {
                        continue;
                    }
                    if (lod > 0 && distChunks + brickRadiusChunks < minDistChunks) {
                        continue;
                    }

                    for (int by = minBy; by <= maxBy; by++) {
                        long key = LodNodeKey.pack(lod, bx, by, bz);
                        BrickState existing = residentBricks.get(key);
                        if (existing != null) {
                            existing.lastTouchedFrame = frameCounter;
                            if (existing.generationEpoch < config.generationEpoch
                                    && existing.provenance != BrickProvenance.PLAYER_MODIFIED) {
                                existing.generationEpoch = config.generationEpoch;
                                existing.dirty = true;
                                float prio = LodZonePolicy.computeBootstrapPriority(lod, distChunks, worldBootstrapped);
                                pendingQueue.add(new PendingTask(key, prio));
                            }
                            continue;
                        }

                        BrickState state = new BrickState(key, config.generationEpoch);
                        state.lastTouchedFrame = frameCounter;
                        state.fadeStartMs = nowMs;
                        residentBricks.put(key, state);

                        float prio = LodZonePolicy.computeBootstrapPriority(lod, distChunks, worldBootstrapped);
                        pendingQueue.add(new PendingTask(key, prio));
                    }
                }
            }
        }

        if (!worldBootstrapped && pendingQueue.isEmpty()) {
            worldBootstrapped = true;
        }
    }

    /**
     * Marks a Zone 2 brick as upgraded from real Sodium 1x1x1 chunk geometry or player edits.
     */
    public boolean promoteBrick(long key, BrickProvenance provenance, int generationEpoch) {
        BrickState state = residentBricks.computeIfAbsent(key, k -> new BrickState(k, generationEpoch));
        state.lastTouchedFrame = frameCounter;
        return state.tryPromote(provenance, generationEpoch, System.currentTimeMillis());
    }

    /**
     * Evicts the least-recently-used non-player-modified bricks when over capacity.
     */
    public int evictIfOverBudget(LongConsumer onEvict) {
        int excess = residentBricks.size() - maxResidentBricks;
        if (excess <= 0) {
            return 0;
        }
        List<BrickState> candidates = new ArrayList<>();
        for (BrickState s : residentBricks.values()) {
            if (s.provenance != BrickProvenance.PLAYER_MODIFIED) {
                candidates.add(s);
            }
        }
        candidates.sort(Comparator.comparingLong(s -> s.lastTouchedFrame));
        int evicted = 0;
        for (int i = 0; i < Math.min(excess, candidates.size()); i++) {
            BrickState victim = candidates.get(i);
            residentBricks.remove(victim.nodeKey);
            if (onEvict != null) {
                onEvict.accept(victim.nodeKey);
            }
            evicted++;
        }
        return evicted;
    }

    private int computeRingRadius(int lod) {
        int maxWorldBlocks = config.rMaxChunks * 16;
        int brickBlocks = LodNodeKey.brickWorldSizeBlocks(lod);
        int raw = maxWorldBlocks / (brickBlocks * (1 << Math.max(0, MAX_LOD_LEVEL - lod - 1)));
        return Math.min(14, Math.max(2, raw));
    }

    public Long pollNextGenTask() {
        PendingTask task = pendingQueue.poll();
        if (task == null) {
            worldBootstrapped = true;
            return null;
        }
        return task.nodeKey();
    }

    public BrickState getBrickState(long key) {
        return residentBricks.get(key);
    }

    public Collection<BrickState> getAllBricks() {
        return residentBricks.values();
    }

    public Map<BrickProvenance, Integer> getProvenanceHistogram() {
        Map<BrickProvenance, Integer> counts = new EnumMap<>(BrickProvenance.class);
        for (BrickProvenance p : BrickProvenance.values()) {
            counts.put(p, 0);
        }
        for (BrickState s : residentBricks.values()) {
            counts.merge(s.provenance, 1, Integer::sum);
        }
        return counts;
    }

    public boolean isWorldBootstrapped() {
        return worldBootstrapped;
    }

    public int getPendingCount() {
        return pendingQueue.size();
    }

    public int getResidentCount() {
        return residentBricks.size();
    }

    public void clear() {
        residentBricks.clear();
        pendingQueue.clear();
        worldBootstrapped = false;
        frameCounter = 0;
    }
}
