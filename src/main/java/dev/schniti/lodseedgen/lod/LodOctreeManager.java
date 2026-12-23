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
    public static final int MAX_LOD_LEVEL = 12;  // Up to 4096-block voxels (131,072m bricks -> 1.57M blocks / 98k chunks!)

    private record PendingTask(long nodeKey, float priority) {}

    private final LodEngineConfig config;
    private int maxResidentBricks;
    private final Map<Long, BrickState> residentBricks = new HashMap<>();
    private final PriorityQueue<PendingTask> pendingQueue =
            new PriorityQueue<>(Comparator.comparingDouble(PendingTask::priority).reversed());

    private long frameCounter = 0;
    private boolean worldBootstrapped = false;
    private int forceLod = -1;
    private int activeRingR = 18; // Dynamically scales 18..26 from live screen-space angular FOV (zoom mods / spyglass!)

    public void setMaxResidentBricks(int max) {
        this.maxResidentBricks = Math.max(256, max);
    }

    public int getForceLod() {
        return forceLod;
    }

    public void setForceLod(int lod) {
        this.forceLod = lod;
    }

    /**
     * v0.3 Axis B Screen-Space Error (SSE) Mip Selection:
     * Computes ring reach directly from projected screen-space pixel error (target <= 1.5 px per voxel)
     * given live viewport height & vertical FOV. Zooming in or higher resolutions automatically promote
     * distant mountains and structures to finer mip levels!
     */
    public void updateSseProjection(double fovDeg, int screenHeightPx) {
        double clampedFov = Math.max(15.0, Math.min(90.0, fovDeg));
        double h = Math.max(480.0, screenHeightPx);
        double sseDistBlocks = h / (2.0 * Math.tan(Math.toRadians(clampedFov * 0.5)) * 1.5);
        int rawBricks = (int) Math.round(sseDistBlocks / (double) SECTION_VOXELS);
        int evenR = (rawBricks + 1) & ~1;
        this.activeRingR = Math.max(18, Math.min(26, evenR));
    }

    public void updateFovScale(double fovDeg) {
        updateSseProjection(fovDeg, 1080);
    }

    /** Queues a resident parent brick (LOD 1..3) for bottom-up mip-pooling replacement once a child enters Tier B RAM. */
    public void queueBottomUpMipRebuild(long parentKey) {
        BrickState st = residentBricks.get(parentKey);
        if (st != null && st.provenance != BrickProvenance.PLAYER_MODIFIED) {
            st.dirty = true;
            pendingQueue.add(new PendingTask(parentKey, 5000.0f - LodNodeKey.unpackLod(parentKey) * 100.0f));
        }
    }

    public int getActiveRingR() {
        return activeRingR;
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

        int camXi = (int) Math.floor(camX);
        int camZi = (int) Math.floor(camZ);
        final int ringR = (forceLod >= 0) ? 8 : activeRingR; // Clinical mode only needs 8-brick radius (generates in 1 frame!)
        final int holeR = ringR / 2;

        for (int lod = MAX_LOD_LEVEL; lod >= 0; lod--) {
            if (forceLod >= 0 && lod != forceLod) {
                continue;
            }
            int brickWorldSize = LodNodeKey.brickWorldSizeBlocks(lod);
            float outerEdgeChunks = (ringR * brickWorldSize) * (1.0f / 16.0f);
            if (forceLod < 0 && lod > 0 && outerEdgeChunks * 0.5f > config.rMaxChunks) {
                continue;
            }

            // Parent-aligned even center so [center - ringR, center + ringR - 1] maps BIT-FOR-BIT to lod+1's inner hole!
            int centerBx = Math.floorDiv(camXi, brickWorldSize * 2) * 2;
            int centerBz = Math.floorDiv(camZi, brickWorldSize * 2) * 2;
            int holeCenterBx = Math.floorDiv(camXi, brickWorldSize);
            int holeCenterBz = Math.floorDiv(camZi, brickWorldSize);

            // Cover ocean seabed, sea level (Y=62), AND tall Tectonic alpine peaks up to Y=191 (LOD0) / Y=255 (LOD1+)!
            // Phase-1 SM early-exit skips empty sky bricks in ~0.05ms, eliminating see-through mountain tops at near-zero cost!
            int minBy = (lod == 0) ? 1 : 0;
            int maxBy = (lod == 0) ? 7 : (lod == 1 ? 3 : (lod == 2 ? 1 : 0));

            for (int bz = centerBz - ringR; bz < centerBz + ringR; bz++) {
                for (int bx = centerBx - ringR; bx < centerBx + ringR; bx++) {
                    // Exact non-overlapping inner cutout matching (lod - 1)'s outer box bit-for-bit!
                    if (forceLod < 0 && lod > 0
                            && bx >= holeCenterBx - holeR && bx < holeCenterBx + holeR
                            && bz >= holeCenterBz - holeR && bz < holeCenterBz + holeR) {
                        continue;
                    }
                    float distBlocks = (float) Math.hypot((bx + 0.5) * brickWorldSize - camX, (bz + 0.5) * brickWorldSize - camZ);
                    float distChunks = distBlocks * (1.0f / 16.0f);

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
        return evictCount(excess, onEvict);
    }

    /** Forces eviction of at least {@code count} LRU bricks (SeedGen first) when GPU slot pool is full. */
    public int evictCount(int count, LongConsumer onEvict) {
        if (count <= 0 || residentBricks.isEmpty()) return 0;
        List<BrickState> candidates = new ArrayList<>();
        for (BrickState s : residentBricks.values()) {
            if (s.provenance != BrickProvenance.PLAYER_MODIFIED) {
                candidates.add(s);
            }
        }
        // Evict unvisited SeedGen bricks FIRST so visited lossless REAL_CACHED bricks stay resident in Zone 2 VRAM!
        candidates.sort(Comparator.comparingInt((BrickState s) -> s.provenance.rank)
                .thenComparingLong(s -> s.lastTouchedFrame));
        int evicted = 0;
        for (int i = 0; i < Math.min(count, candidates.size()); i++) {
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
