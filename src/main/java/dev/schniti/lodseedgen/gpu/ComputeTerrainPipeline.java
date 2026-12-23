package dev.schniti.lodseedgen.gpu;

import dev.schniti.lodseedgen.LodSeedGenClient;
import dev.schniti.lodseedgen.lod.LodNodeKey;
import dev.schniti.lodseedgen.lod.LodOctreeManager;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL46;

/**
 * Dispatches N-sized terrain generation (lod_terrain.comp) and GPU greedy meshing
 * (lod_mesher.comp) directly on OpenGL 4.6 Compute with zero CPU readback.
 */
public final class ComputeTerrainPipeline implements AutoCloseable {
    private static final int WORKGROUP_SIZE = 4; // 4x4x4 = 64 invocations per workgroup
    private static final int VOXELS_PER_BRICK = QuantizedBrickPool.BRICK_VOXELS;
    public static final int DEFAULT_MAX_RESIDENT_BRICKS = 49152;
    private static final int SCRATCH_VOXEL_SLOTS = 256; // 32 MB ring buffer for 256-brick parallel GPU batches!

    private final int maxResidentBricks;
    private int terrainProgramId = 0;
    private int mesherProgramId = 0;
    private int fusedProgramId = 0;
    private int mipDownsampleProgramId = 0;
    private int voxelSsboId = 0;
    private int quadCounterSsboId = 0;
    private int brickFlagsSsboId = 0;
    private int fusedBatchSsboId = 0;
    private final PersistentStagingRing stagingRing = new PersistentStagingRing();
    private final int[] fusedBatchCpu = new int[SCRATCH_VOXEL_SLOTS * 8];
    private int mipChildSlotsLoc = -1;
    private int mipParentSlotLoc = -1;
    private long bottomUpMipsDispatched = 0L;

    private int uWorldSeedLoc;
    private int uBrickOriginLoc;
    private int uVoxelStepLoc;
    private int uBrickSlotLoc;
    private int uDimensionTypeLoc;

    private int fWorldSeedLoc;
    private int fBrickOriginLoc;
    private int fVoxelStepLoc;
    private int fBrickIdxLoc;
    private int fQuadBaseOffsetLoc;
    private int fQuadCapacityLoc;
    private int fDimensionTypeLoc;

    private int mBrickSlotLoc;
    private int mBrickIdxLoc;
    private int mQuadBaseOffsetLoc;
    private int mQuadCapacityLoc;

    public ComputeTerrainPipeline() {
        this(DEFAULT_MAX_RESIDENT_BRICKS);
    }

    public ComputeTerrainPipeline(int maxResidentBricks) {
        this.maxResidentBricks = maxResidentBricks;
    }

    public void init() {
        init(null);
    }

    public void init(String customDensityGlsl) {
        terrainProgramId = ShaderCompiler.compileComputeProgram("lod_terrain.comp", customDensityGlsl);
        refreshTerrainUniforms();

        try {
            fusedProgramId = ShaderCompiler.compileComputeProgram("lod_heightfield_fused.comp", customDensityGlsl);
            refreshFusedUniforms();
        } catch (Throwable t) {
            LodSeedGenClient.LOGGER.warn("Fused heightfield shader unavailable; using 2-pass pipeline: {}", t.getMessage());
            fusedProgramId = 0;
        }

        mesherProgramId = ShaderCompiler.compileComputeProgram("lod_mesher.comp");
        mBrickSlotLoc = GL46.glGetUniformLocation(mesherProgramId, "uBrickSlot");
        mBrickIdxLoc = GL46.glGetUniformLocation(mesherProgramId, "uBrickIdx");
        mQuadBaseOffsetLoc = GL46.glGetUniformLocation(mesherProgramId, "uQuadBaseOffset");
        mQuadCapacityLoc = GL46.glGetUniformLocation(mesherProgramId, "uQuadCapacity");

        try {
            mipDownsampleProgramId = ShaderCompiler.compileComputeProgram("mip_downsample.comp");
            mipChildSlotsLoc = GL46.glGetUniformLocation(mipDownsampleProgramId, "uChildSlots");
            mipParentSlotLoc = GL46.glGetUniformLocation(mipDownsampleProgramId, "uParentSlot");
            stagingRing.init();
            LodSeedGenClient.LOGGER.info("v0.3 Axis B Bottom-Up GPU Mip-Pooling (mip_downsample.comp) + Persistent Staging Ring ready!");
        } catch (Throwable t) {
            LodSeedGenClient.LOGGER.warn("Bottom-up mip_downsample.comp unavailable: {}", t.getMessage());
            mipDownsampleProgramId = 0;
        }

        long totalBytes = (long) SCRATCH_VOXEL_SLOTS * VOXELS_PER_BRICK * Integer.BYTES;
        voxelSsboId = GL46.glCreateBuffers();
        GL46.glNamedBufferStorage(voxelSsboId, totalBytes, GL46.GL_DYNAMIC_STORAGE_BIT);

        // Per-slot QuadCounters: 128 slots * 16 uint32 (64-byte cache-line aligned = 8 KB total, zero serialization!)
        quadCounterSsboId = GL46.glCreateBuffers();
        GL46.glNamedBufferStorage(quadCounterSsboId, (long) SCRATCH_VOXEL_SLOTS * 16L * Integer.BYTES, GL46.GL_DYNAMIC_STORAGE_BIT);

        // Per-slot 16+16 tile occupancy flags (256 * uint32 = 1 KB)
        brickFlagsSsboId = GL46.glCreateBuffers();
        GL46.glNamedBufferStorage(brickFlagsSsboId, (long) SCRATCH_VOXEL_SLOTS * Integer.BYTES, GL46.GL_DYNAMIC_STORAGE_BIT);

        // Single-dispatch FusedBatchBuffer (256 * 8 uint32 = 8 KB) -> launches all 256 bricks in 1 glDispatchCompute!
        fusedBatchSsboId = GL46.glCreateBuffers();
        GL46.glNamedBufferStorage(fusedBatchSsboId, (long) SCRATCH_VOXEL_SLOTS * 8L * Integer.BYTES, GL46.GL_DYNAMIC_STORAGE_BIT);

        LodSeedGenClient.LOGGER.info("Allocated GPU Scratch Voxel Ring: {} MB ({} scratch slots for {} resident bricks)",
                totalBytes / (1024L * 1024L), SCRATCH_VOXEL_SLOTS, maxResidentBricks);
    }

    public boolean recompileTerrainWithRouterGlsl(String compiledRouterGlsl) {
        if (compiledRouterGlsl == null || compiledRouterGlsl.isBlank()) {
            return false;
        }
        try {
            int newProg = ShaderCompiler.compileComputeProgram("lod_terrain.comp", compiledRouterGlsl);
            if (terrainProgramId != 0) {
                GL46.glDeleteProgram(terrainProgramId);
            }
            terrainProgramId = newProg;
            refreshTerrainUniforms();
            try {
                int newFused = ShaderCompiler.compileComputeProgram("lod_heightfield_fused.comp", compiledRouterGlsl);
                if (fusedProgramId != 0) GL46.glDeleteProgram(fusedProgramId);
                fusedProgramId = newFused;
                refreshFusedUniforms();
                LodSeedGenClient.LOGGER.info("Hot-swapped FUSED single-pass SM-shared heightfield kernel (LOD >= 2) with live NoiseRouter AST!");
            } catch (Throwable ft) {
                LodSeedGenClient.LOGGER.warn("Fused heightfield kernel failed to compile: {}", ft.getMessage());
            }
            LodSeedGenClient.LOGGER.info("Hot-swapped GPU lod_terrain.comp with live mod-agnostic NoiseRouter AST!");
            return true;
        } catch (Throwable t) {
            LodSeedGenClient.LOGGER.warn("Compiled NoiseRouter GLSL failed to compile on GPU; keeping fallback shader: {}", t.getMessage());
            return false;
        }
    }

    private void refreshTerrainUniforms() {
        uWorldSeedLoc = GL46.glGetUniformLocation(terrainProgramId, "uWorldSeed");
        uBrickOriginLoc = GL46.glGetUniformLocation(terrainProgramId, "uBrickOrigin");
        uVoxelStepLoc = GL46.glGetUniformLocation(terrainProgramId, "uVoxelStep");
        uBrickSlotLoc = GL46.glGetUniformLocation(terrainProgramId, "uBrickSlot");
        uDimensionTypeLoc = GL46.glGetUniformLocation(terrainProgramId, "uDimensionType");
    }

    private void refreshFusedUniforms() {
        fWorldSeedLoc = GL46.glGetUniformLocation(fusedProgramId, "uWorldSeed");
        fBrickOriginLoc = GL46.glGetUniformLocation(fusedProgramId, "uBrickOrigin");
        fVoxelStepLoc = GL46.glGetUniformLocation(fusedProgramId, "uVoxelStep");
        fBrickIdxLoc = GL46.glGetUniformLocation(fusedProgramId, "uBrickIdx");
        fQuadBaseOffsetLoc = GL46.glGetUniformLocation(fusedProgramId, "uQuadBaseOffset");
        fQuadCapacityLoc = GL46.glGetUniformLocation(fusedProgramId, "uQuadCapacity");
        fDimensionTypeLoc = GL46.glGetUniformLocation(fusedProgramId, "uDimensionType");
    }

    public boolean isFusedKernelReady() {
        return fusedProgramId != 0;
    }

    /** Launches ALL fused bricks in ONE single glDispatchCompute(count, 1, 1) across all 36 AD106 SMs! */
    public void dispatchFusedBatchSingleCall(
            long[] nodeKeys, int[] brickSlots, int count,
            int quadCapacity, long worldSeed, int dimensionType,
            int noiseSsboId, int structureSsboId, int biomeLutSsboId, int quadPoolSsboId, int brickMetaSsboId
    ) {
        if (count <= 0 || fusedProgramId == 0) return;
        int n = Math.min(count, SCRATCH_VOXEL_SLOTS);
        for (int i = 0; i < n; i++) {
            long key = nodeKeys[i];
            int lod = LodNodeKey.unpackLod(key);
            int step = LodNodeKey.voxelSizeBlocks(lod);
            int bSize = LodOctreeManager.SECTION_VOXELS * step;
            int off = i * 8;
            fusedBatchCpu[off]     = LodNodeKey.unpackX(key) * bSize;
            fusedBatchCpu[off + 1] = LodNodeKey.unpackY(key) * bSize;
            fusedBatchCpu[off + 2] = LodNodeKey.unpackZ(key) * bSize;
            fusedBatchCpu[off + 3] = step;
            fusedBatchCpu[off + 4] = brickSlots[i];
            fusedBatchCpu[off + 5] = brickSlots[i] * quadCapacity;
            fusedBatchCpu[off + 6] = quadCapacity;
            fusedBatchCpu[off + 7] = dimensionType;
        }
        GL46.glNamedBufferSubData(fusedBatchSsboId, 0L, java.util.Arrays.copyOf(fusedBatchCpu, n * 8));
        GL46.glUseProgram(fusedProgramId);
        if (noiseSsboId != 0) {
            GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, noiseSsboId);
        }
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 2, quadPoolSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 3, brickMetaSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 4, fusedBatchSsboId);
        if (structureSsboId != 0) {
            GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 5, structureSsboId);
        }
        if (biomeLutSsboId != 0) {
            GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 6, biomeLutSsboId);
        }
        GL46.glUniform1i(fWorldSeedLoc, (int) (worldSeed ^ (worldSeed >>> 32)));
        GL46.glDispatchCompute(n, 1, 1);
    }

    /** Generates one 32x32x32 LOD brick at the N-sized resolution of its LOD level. */
    public void dispatchBrickGeneration(long nodeKey, int brickSlot, long worldSeed) {
        dispatchBrickGeneration(nodeKey, brickSlot, worldSeed, 0, 0);
    }

    public void dispatchBrickGeneration(long nodeKey, int brickSlot, long worldSeed, int dimensionType) {
        dispatchBrickGeneration(nodeKey, brickSlot, worldSeed, dimensionType, 0);
    }

    public void dispatchBrickGeneration(long nodeKey, int scratchSlot, long worldSeed, int dimensionType, int noiseSsboId) {
        dispatchBrickGeneration(nodeKey, scratchSlot, worldSeed, dimensionType, noiseSsboId, 0);
    }

    /** Clears brickFlags ONCE and binds terrain compute program + SSBOs for an entire batch. */
    public void beginTerrainBatch(int noiseSsboId, int structureSsboId) {
        GL46.glClearNamedBufferData(brickFlagsSsboId, GL46.GL_R32UI, GL46.GL_RED_INTEGER, GL46.GL_UNSIGNED_INT, (int[]) null);
        GL46.glUseProgram(terrainProgramId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, voxelSsboId);
        if (noiseSsboId != 0) {
            GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, noiseSsboId);
        }
        if (structureSsboId != 0) {
            GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 2, structureSsboId);
        }
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 3, brickFlagsSsboId);
    }

    /** Clears all 128 per-slot quad counters ONCE and binds mesher program + SSBOs for an entire batch. */
    public void beginMesherBatch(int quadPoolSsboId, int brickMetaSsboId) {
        GL46.glClearNamedBufferData(quadCounterSsboId, GL46.GL_R32UI, GL46.GL_RED_INTEGER, GL46.GL_UNSIGNED_INT, (int[]) null);
        GL46.glUseProgram(mesherProgramId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, voxelSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, quadPoolSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 2, quadCounterSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 3, brickMetaSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 4, brickFlagsSsboId);
    }

    public void dispatchBrickGeneration(long nodeKey, int scratchSlot, long worldSeed, int dimensionType, int noiseSsboId, int structureSsboId) {
        int lod = LodNodeKey.unpackLod(nodeKey);
        int voxelStep = LodNodeKey.voxelSizeBlocks(lod);
        int brickWorldSize = LodOctreeManager.SECTION_VOXELS * voxelStep;

        int originX = LodNodeKey.unpackX(nodeKey) * brickWorldSize;
        int originY = LodNodeKey.unpackY(nodeKey) * brickWorldSize;
        int originZ = LodNodeKey.unpackZ(nodeKey) * brickWorldSize;

        GL46.glUniform1i(uWorldSeedLoc, (int) (worldSeed ^ (worldSeed >>> 32)));
        GL46.glUniform3i(uBrickOriginLoc, originX, originY, originZ);
        GL46.glUniform1i(uVoxelStepLoc, voxelStep);
        GL46.glUniform1i(uBrickSlotLoc, Math.floorMod(scratchSlot, SCRATCH_VOXEL_SLOTS));
        GL46.glUniform1i(uDimensionTypeLoc, dimensionType);

        int colGroups = LodOctreeManager.SECTION_VOXELS / 16; // 32 / 16 = 2 (local_size_x=16, y=1, z=16 -> 31% fewer noise calls!)
        GL46.glDispatchCompute(colGroups, 1, colGroups);
    }

    /** Uploads a CPU-sampled real-worldgen 32x32x32 voxel brick directly into VoxelPool SSBO. */
    public void uploadCpuBrick(int brickSlot, int[] packedVoxels) {
        if (voxelSsboId == 0 || packedVoxels == null || packedVoxels.length != VOXELS_PER_BRICK) {
            return;
        }
        int s = Math.floorMod(brickSlot, SCRATCH_VOXEL_SLOTS);
        long byteOffset = (long) s * VOXELS_PER_BRICK * Integer.BYTES;
        GL46.glNamedBufferSubData(voxelSsboId, byteOffset, packedVoxels);
        GL46.glNamedBufferSubData(brickFlagsSsboId, (long) s * Integer.BYTES, new int[]{0x0000FFFF});
    }

    /** Runs GPU greedy meshing on a generated voxel brick (batch mode: caller called beginMesherBatch). */
    public void dispatchGreedyMeshBatched(int brickSlot, int brickIdx, int quadBaseOffset, int quadCapacity) {
        GL46.glUniform1i(mBrickSlotLoc, Math.floorMod(brickSlot, SCRATCH_VOXEL_SLOTS));
        GL46.glUniform1ui(mBrickIdxLoc, brickIdx);
        GL46.glUniform1ui(mQuadBaseOffsetLoc, quadBaseOffset);
        GL46.glUniform1ui(mQuadCapacityLoc, quadCapacity);
        GL46.glDispatchCompute(LodOctreeManager.SECTION_VOXELS, 6, 1);
    }

    /** Runs GPU greedy meshing on a single brick outside a batch (e.g. real Sodium chunk upload). */
    public void dispatchGreedyMesh(int brickSlot, int brickIdx, int quadPoolSsboId, int brickMetaSsboId, int quadBaseOffset, int quadCapacity) {
        int s = Math.floorMod(brickSlot, SCRATCH_VOXEL_SLOTS);
        GL46.glNamedBufferSubData(quadCounterSsboId, (long) s * 16L * Integer.BYTES, new int[10]);

        GL46.glUseProgram(mesherProgramId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, voxelSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, quadPoolSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 2, quadCounterSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 3, brickMetaSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 4, brickFlagsSsboId);

        dispatchGreedyMeshBatched(s, brickIdx, quadBaseOffset, quadCapacity);
    }

    /** Call once per batch after all dispatches before mesher or renderer reads the SSBO. */
    public void insertBarrier() {
        GL43.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT);
    }

    /** Dispatches a single diagnostic column brick (step=4, Y=0..124) and reads back the GPU solid surface Y. */
    public int probeGpuSurfaceY(int wx, int wz, long worldSeed, int noiseSsboId) {
        if (terrainProgramId == 0 || voxelSsboId == 0) return -1;
        GL46.glUseProgram(terrainProgramId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, voxelSsboId);
        if (noiseSsboId != 0) GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, noiseSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 3, brickFlagsSsboId);
        GL46.glUniform1i(uWorldSeedLoc, (int) (worldSeed ^ (worldSeed >>> 32)));
        GL46.glUniform3i(uBrickOriginLoc, wx, 0, wz);
        GL46.glUniform1i(uVoxelStepLoc, 8);
        GL46.glUniform1i(uBrickSlotLoc, 0);
        GL46.glUniform1i(uDimensionTypeLoc, 0);
        GL46.glDispatchCompute(1, 1, 1);
        GL46.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT | GL43.GL_BUFFER_UPDATE_BARRIER_BIT);
        int[] col = new int[32];
        for (int ly = 0; ly < 32; ly++) {
            long byteOffset = (long) (ly * 1024) * Integer.BYTES;
            int[] one = new int[1];
            GL46.glGetNamedBufferSubData(voxelSsboId, byteOffset, one);
            col[ly] = one[0] & 0xFFFF;
        }
        int topSolid = -1;
        for (int ly = 31; ly >= 0; ly--) {
            if (col[ly] != 0 && col[ly] != 4) {
                topSolid = ly * 8;
                break;
            }
        }
        return topSolid;
    }

    /** Reads back raw float debug values written by lod_terrain.comp when uVoxelStep == 99. */
    public float[] probeGpuDebugFloats(int wx, int wz, int noiseSsboId) {
        float[] out = new float[8];
        if (terrainProgramId == 0 || voxelSsboId == 0) return out;
        GL46.glUseProgram(terrainProgramId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, voxelSsboId);
        if (noiseSsboId != 0) GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, noiseSsboId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 3, brickFlagsSsboId);
        GL46.glUniform1i(uWorldSeedLoc, 0);
        GL46.glUniform3i(uBrickOriginLoc, wx, 0, wz);
        GL46.glUniform1i(uVoxelStepLoc, 99);
        GL46.glUniform1i(uBrickSlotLoc, 0);
        GL46.glUniform1i(uDimensionTypeLoc, 0);
        GL46.glDispatchCompute(1, 1, 1);
        GL46.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT | GL43.GL_BUFFER_UPDATE_BARRIER_BIT);
        int[] raw = new int[8];
        GL46.glGetNamedBufferSubData(voxelSsboId, 0L, raw);
        for (int i = 0; i < 8; i++) out[i] = Float.intBitsToFloat(raw[i]);
        return out;
    }

    public int getVoxelSsboId() {
        return voxelSsboId;
    }

    public int getQuadCounterSsboId() {
        return quadCounterSsboId;
    }

    public int getMaxResidentBricks() {
        return maxResidentBricks;
    }

    /**
     * v0.3 Axis B: Streams up to 8 child bricks from Tier B Off-Heap MemorySegment RAM via PersistentStagingRing
     * (zero synchronous glBufferSubData stalls), pools them bottom-up via occupancy-weighted mip_downsample.comp,
     * and meshes the resulting parent brick directly into the VRAM L1 QuadPool.
     */
    public boolean dispatchMipDownsampleFromRam(
            dev.schniti.lodseedgen.storage.RamMipmapPyramidStore ramStore,
            long parentKey, int brickIdx,
            int quadPoolSsboId, int brickMetaSsboId,
            int quadBaseOffset, int quadCapacity
    ) {
        if (mipDownsampleProgramId == 0 || !stagingRing.isReady() || ramStore == null) {
            return false;
        }
        int lod = LodNodeKey.unpackLod(parentKey);
        if (lod <= 0) return false;
        int px = LodNodeKey.unpackX(parentKey);
        int py = LodNodeKey.unpackY(parentKey);
        int pz = LodNodeKey.unpackZ(parentKey);

        int[] childSlots = new int[]{-1, -1, -1, -1, -1, -1, -1, -1};
        int presentCount = 0;
        // Reserve top scratch slots 240..248 exclusively for bottom-up mip-pooling (no collision with batch slots)
        final int baseScratch = SCRATCH_VOXEL_SLOTS - 16;
        for (int oz = 0; oz < 2; oz++) {
            for (int oy = 0; oy < 2; oy++) {
                for (int ox = 0; ox < 2; ox++) {
                    int oct = ox + (oy << 1) + (oz << 2);
                    long childKey = LodNodeKey.pack(lod - 1, (px << 1) + ox, (py << 1) + oy, (pz << 1) + oz);
                    int ringSlot = stagingRing.acquireSlot();
                    if (ramStore.copyBrickToStaging(childKey, stagingRing.getMappedBuffer(), stagingRing.getSlotByteOffset(ringSlot))) {
                        int dstScratch = baseScratch + oct;
                        long dstOffset = (long) dstScratch * VOXELS_PER_BRICK * Integer.BYTES;
                        stagingRing.copySlotToSsbo(ringSlot, voxelSsboId, dstOffset);
                        childSlots[oct] = dstScratch;
                        presentCount++;
                    }
                }
            }
        }
        if (presentCount == 0) {
            return false;
        }
        int parentScratch = baseScratch + 8;
        GL43.glMemoryBarrier(GL43.GL_BUFFER_UPDATE_BARRIER_BIT | GL43.GL_SHADER_STORAGE_BARRIER_BIT);

        GL46.glUseProgram(mipDownsampleProgramId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, voxelSsboId);
        GL46.glUniform1iv(mipChildSlotsLoc, childSlots);
        GL46.glUniform1i(mipParentSlotLoc, parentScratch);
        GL46.glDispatchCompute(8, 8, 8); // 32/4 = 8 workgroups per axis
        GL43.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT);

        // Mark all 16 vertical tiles active for the mesher and mesh directly into VRAM L1 QuadPool
        GL46.glNamedBufferSubData(brickFlagsSsboId, (long) parentScratch * Integer.BYTES, new int[]{0x0000FFFF});
        dispatchGreedyMesh(parentScratch, brickIdx, quadPoolSsboId, brickMetaSsboId, quadBaseOffset, quadCapacity);
        GL43.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT);
        bottomUpMipsDispatched++;
        return true;
    }

    public long getBottomUpMipsDispatched() {
        return bottomUpMipsDispatched;
    }

    public boolean isMipPoolingReady() {
        return mipDownsampleProgramId != 0 && stagingRing.isReady();
    }

    @Override
    public void close() {
        stagingRing.close();
        if (mipDownsampleProgramId != 0) GL46.glDeleteProgram(mipDownsampleProgramId);
        if (fusedBatchSsboId != 0) GL46.glDeleteBuffers(fusedBatchSsboId);
        if (brickFlagsSsboId != 0) GL46.glDeleteBuffers(brickFlagsSsboId);
        if (quadCounterSsboId != 0) GL46.glDeleteBuffers(quadCounterSsboId);
        if (voxelSsboId != 0) GL46.glDeleteBuffers(voxelSsboId);
        if (fusedProgramId != 0) GL46.glDeleteProgram(fusedProgramId);
        if (mesherProgramId != 0) GL46.glDeleteProgram(mesherProgramId);
        if (terrainProgramId != 0) GL46.glDeleteProgram(terrainProgramId);
    }
}
