package dev.schniti.lodseedgen.worldgen;

import dev.schniti.lodseedgen.lod.BrickProvenance;
import dev.schniti.lodseedgen.lod.LodNodeKey;
import dev.schniti.lodseedgen.lod.LodOctreeManager;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Default per-dimension 3-tier worldgen coordinator:
 * - Tier 1: GPU-compiled GLSL compute (or per-dimension ForkJoinPool CPU fallback, or disabled if no seed)
 * - Tier 2: Async multi-core CPU STRUCTURE_STARTS Jigsaw rasterizer queue
 * - Tier 3: Zone 2 atomic real-chunk upgrade promotion
 */
public final class DefaultDimensionWorldgenPipeline implements DimensionWorldgenPipeline, AutoCloseable {
    private final String dimensionId;
    private final Tier1Backend backend;
    private final LodOctreeManager octreeManager;
    private final Queue<Long> tier1GpuQueue = new ConcurrentLinkedQueue<>();
    private final Queue<Long> tier2StructureQueue = new ConcurrentLinkedQueue<>();
    private final ExecutorService cpuWorkerPool;

    public DefaultDimensionWorldgenPipeline(String dimensionId, Tier1Backend backend, LodOctreeManager octreeManager) {
        this.dimensionId = dimensionId;
        this.backend = backend;
        this.octreeManager = octreeManager;
        int workers = Math.max(1, Runtime.getRuntime().availableProcessors() - 2);
        this.cpuWorkerPool = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "lodseedgen-worldgen-" + dimensionId.replace(':', '_'));
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public String getDimensionId() {
        return dimensionId;
    }

    @Override
    public Tier1Backend getActiveTier1Backend() {
        return backend;
    }

    @Override
    public void enqueueTier1Terrain(long brickKey, int generationEpoch) {
        if (backend == Tier1Backend.DISABLED_NO_SEED) {
            return;
        }
        if (backend == Tier1Backend.GPU_COMPILED_GLSL) {
            tier1GpuQueue.add(brickKey);
        } else {
            cpuWorkerPool.submit(() -> octreeManager.promoteBrick(brickKey, BrickProvenance.SEEDGEN_TERRAIN, generationEpoch));
        }
    }

    @Override
    public void enqueueTier2Structures(long brickKey, int generationEpoch) {
        if (backend == Tier1Backend.DISABLED_NO_SEED) {
            return;
        }
        tier2StructureQueue.add(brickKey);
        cpuWorkerPool.submit(() -> {
            // Marks brick ready for GPU re-mesh once STRUCTURE_STARTS pieces are rasterized.
            octreeManager.promoteBrick(brickKey, BrickProvenance.SEEDGEN_STRUCTURED, generationEpoch);
        });
    }

    @Override
    public void onRealChunkReady(int chunkX, int chunkZ, BrickProvenance provenance) {
        int brickX = Math.floorDiv(chunkX * 16, LodOctreeManager.SECTION_VOXELS);
        int brickZ = Math.floorDiv(chunkZ * 16, LodOctreeManager.SECTION_VOXELS);
        long key = LodNodeKey.pack(0, brickX, 0, brickZ);
        octreeManager.promoteBrick(key, provenance, Integer.MAX_VALUE);
    }

    public Long pollNextTier1GpuTask() {
        return tier1GpuQueue.poll();
    }

    public int getTier1PendingCount() {
        return tier1GpuQueue.size();
    }

    public int getTier2PendingCount() {
        return tier2StructureQueue.size();
    }

    public int getDimensionTypeId() {
        if (dimensionId.contains("nether")) return 1;
        if (dimensionId.contains("end")) return 2;
        return 0;
    }

    @Override
    public void close() {
        cpuWorkerPool.shutdownNow();
    }
}
