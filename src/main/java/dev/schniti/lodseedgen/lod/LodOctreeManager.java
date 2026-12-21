package dev.schniti.lodseedgen.lod;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Queue;
import java.util.Set;

/**
 * Schedules N-sized LOD regions around the camera for GPU compute generation.
 * Uses concentric detail rings so far terrain is sampled at 2^L block steps.
 */
public final class LodOctreeManager {
    public static final int SECTION_VOXELS = 32; // 32x32x32 voxel brick per LOD node
    public static final int MAX_LOD_LEVEL = 5;   // Up to 32-block voxels (1024-block bricks)

    private final int maxRadiusChunks;
    private final Set<Long> residentNodes = new HashSet<>();
    private final Queue<Long> pendingGpuGen = new ArrayDeque<>();

    public LodOctreeManager(int maxRadiusChunks) {
        this.maxRadiusChunks = maxRadiusChunks;
    }

    /**
     * Evaluates which LOD bricks should exist around the camera and queues missing ones.
     */
    public void updateAroundCamera(double camX, double camY, double camZ) {
        for (int lod = 0; lod <= MAX_LOD_LEVEL; lod++) {
            int brickWorldSize = SECTION_VOXELS * LodNodeKey.voxelSizeBlocks(lod);
            int ringRadiusBricks = computeRingRadius(lod);

            int centerBx = Math.floorDiv((int) Math.floor(camX), brickWorldSize);
            int centerBz = Math.floorDiv((int) Math.floor(camZ), brickWorldSize);

            for (int dz = -ringRadiusBricks; dz <= ringRadiusBricks; dz++) {
                for (int dx = -ringRadiusBricks; dx <= ringRadiusBricks; dx++) {
                    if (dx * dx + dz * dz > ringRadiusBricks * ringRadiusBricks) {
                        continue;
                    }
                    // Prototype uses a single vertical brick column (by = 0) covering Y=0..32*2^lod
                    long key = LodNodeKey.pack(lod, centerBx + dx, 0, centerBz + dz);
                    if (residentNodes.add(key)) {
                        pendingGpuGen.add(key);
                    }
                }
            }
        }
    }

    private int computeRingRadius(int lod) {
        // Each LOD level doubles brick size; keep brick count roughly constant per ring
        int maxWorldBlocks = maxRadiusChunks * 16;
        int brickBlocks = SECTION_VOXELS * LodNodeKey.voxelSizeBlocks(lod);
        return Math.min(8, Math.max(2, maxWorldBlocks / (brickBlocks * (1 << (MAX_LOD_LEVEL - lod)))));
    }

    public Long pollNextGenTask() {
        return pendingGpuGen.poll();
    }

    public int getPendingCount() {
        return pendingGpuGen.size();
    }

    public int getResidentCount() {
        return residentNodes.size();
    }
}
