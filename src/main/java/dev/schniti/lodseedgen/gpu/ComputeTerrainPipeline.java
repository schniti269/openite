package dev.schniti.lodseedgen.gpu;

import dev.schniti.lodseedgen.LodSeedGenClient;
import dev.schniti.lodseedgen.lod.LodNodeKey;
import dev.schniti.lodseedgen.lod.LodOctreeManager;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL46;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Dispatches N-sized terrain generation directly on the GPU via OpenGL 4.6 Compute Shaders.
 * Output stays resident in a Shader Storage Buffer Object (SSBO) so a mesh shader can
 * consume it with zero CPU readback.
 */
public final class ComputeTerrainPipeline {
    private static final int WORKGROUP_SIZE = 4; // 4x4x4 = 64 invocations per workgroup
    private static final int VOXELS_PER_BRICK =
            LodOctreeManager.SECTION_VOXELS * LodOctreeManager.SECTION_VOXELS * LodOctreeManager.SECTION_VOXELS;
    private static final int MAX_RESIDENT_BRICKS = 4096;

    private int programId = 0;
    private int voxelSsboId = 0;
    private int uWorldSeedLoc;
    private int uBrickOriginLoc;
    private int uVoxelStepLoc;
    private int uBrickSlotLoc;

    public void init() {
        String source = loadShaderResource("/assets/lodseedgen/shaders/lod_terrain.comp");
        int shaderId = GL46.glCreateShader(GL43.GL_COMPUTE_SHADER);
        GL46.glShaderSource(shaderId, source);
        GL46.glCompileShader(shaderId);

        if (GL46.glGetShaderi(shaderId, GL46.GL_COMPILE_STATUS) == GL46.GL_FALSE) {
            String log = GL46.glGetShaderInfoLog(shaderId);
            throw new IllegalStateException("Failed to compile lod_terrain.comp:\n" + log);
        }

        programId = GL46.glCreateProgram();
        GL46.glAttachShader(programId, shaderId);
        GL46.glLinkProgram(programId);
        GL46.glDeleteShader(shaderId);

        if (GL46.glGetProgrami(programId, GL46.GL_LINK_STATUS) == GL46.GL_FALSE) {
            String log = GL46.glGetProgramInfoLog(programId);
            throw new IllegalStateException("Failed to link compute program:\n" + log);
        }

        uWorldSeedLoc = GL46.glGetUniformLocation(programId, "uWorldSeed");
        uBrickOriginLoc = GL46.glGetUniformLocation(programId, "uBrickOrigin");
        uVoxelStepLoc = GL46.glGetUniformLocation(programId, "uVoxelStep");
        uBrickSlotLoc = GL46.glGetUniformLocation(programId, "uBrickSlot");

        // Allocate GPU-resident brick pool: 4 bytes (packed uint32) per voxel
        long totalBytes = (long) MAX_RESIDENT_BRICKS * VOXELS_PER_BRICK * Integer.BYTES;
        voxelSsboId = GL46.glCreateBuffers();
        GL46.glNamedBufferStorage(voxelSsboId, totalBytes, 0);

        LodSeedGenClient.LOGGER.info("Allocated GPU LOD Voxel Pool: {} MB", totalBytes / (1024 * 1024));
    }

    /**
     * Generates one 32x32x32 LOD brick at the exact N-sized resolution of its LOD level.
     */
    public void dispatchBrickGeneration(long nodeKey, int brickSlot, long worldSeed) {
        int lod = LodNodeKey.unpackLod(nodeKey);
        int voxelStep = LodNodeKey.voxelSizeBlocks(lod);
        int brickWorldSize = LodOctreeManager.SECTION_VOXELS * voxelStep;

        int originX = LodNodeKey.unpackX(nodeKey) * brickWorldSize;
        int originY = LodNodeKey.unpackY(nodeKey) * brickWorldSize;
        int originZ = LodNodeKey.unpackZ(nodeKey) * brickWorldSize;

        GL46.glUseProgram(programId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, voxelSsboId);

        GL46.glUniform1i(uWorldSeedLoc, (int) (worldSeed ^ (worldSeed >>> 32)));
        GL46.glUniform3i(uBrickOriginLoc, originX, originY, originZ);
        GL46.glUniform1i(uVoxelStepLoc, voxelStep);
        GL46.glUniform1i(uBrickSlotLoc, brickSlot);

        int groups = LodOctreeManager.SECTION_VOXELS / WORKGROUP_SIZE; // 32 / 4 = 8
        GL46.glDispatchCompute(groups, groups, groups);
    }

    /**
     * Call once per batch after all dispatches before mesh shader reads the SSBO.
     */
    public void insertBarrier() {
        GL43.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public int getVoxelSsboId() {
        return voxelSsboId;
    }

    public void close() {
        if (voxelSsboId != 0) GL46.glDeleteBuffers(voxelSsboId);
        if (programId != 0) GL46.glDeleteProgram(programId);
    }

    private static String loadShaderResource(String path) {
        try (InputStream in = ComputeTerrainPipeline.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Shader resource not found: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Error reading shader: " + path, e);
        }
    }
}
