package dev.schniti.lodseedgen.gpu;

import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL46;

/**
 * Unified 6-mip Hi-Z occlusion pyramid (hiz.comp) + frustum/curve/Hi-Z culling pass (lod_cull.comp).
 * Produces indirect draw command buffers for both Path A (NV mesh shader) and Path B (glMultiDrawElementsIndirect).
 */
public final class HiZCullingPipeline implements AutoCloseable {
    public static final int HIZ_MIP_LEVELS = 6;
    private static final int DRAW_CMD_B_BYTES = 20; // 5 * uint32
    private static final int DRAW_CMD_A_BYTES = 8;  // 2 * uint32

    private final int maxBricks;
    private int hizProgramId;
    private int cullProgramId;
    private int indirectPathBSsbo;
    private int indirectPathASsbo;
    private int cullCounterSsbo;

    private int hDstSizeLoc;
    private int hReverseZLoc;

    private int cBrickCountLoc;
    private int cViewProjLoc;
    private int cFrustumPlanesLoc;
    private int cCameraPosLoc;
    private int cRSimLoc;
    private int cRFullLoc;
    private int cSharpnessLoc;
    private int cDitherWidthLoc;
    private int cHiZLevelsLoc;
    private int cReverseZLoc;
    private int cForceLodLoc;
    private int cRingRLoc;
    private int forceLod = -1;
    private int activeRingR = 18;

    public void setActiveRingR(int ringR) {
        this.activeRingR = Math.max(12, Math.min(26, ringR & ~1));
    }

    public HiZCullingPipeline(int maxBricks) {
        this.maxBricks = maxBricks;
    }

    public void init() {
        hizProgramId = ShaderCompiler.compileComputeProgram("hiz.comp");
        hDstSizeLoc = GL46.glGetUniformLocation(hizProgramId, "uDstSize");
        hReverseZLoc = GL46.glGetUniformLocation(hizProgramId, "uReverseZ");

        cullProgramId = ShaderCompiler.compileComputeProgram("lod_cull.comp");
        cBrickCountLoc = GL46.glGetUniformLocation(cullProgramId, "uBrickCount");
        cViewProjLoc = GL46.glGetUniformLocation(cullProgramId, "uViewProj");
        cFrustumPlanesLoc = GL46.glGetUniformLocation(cullProgramId, "uFrustumPlanes");
        cCameraPosLoc = GL46.glGetUniformLocation(cullProgramId, "uCameraPos");
        cRSimLoc = GL46.glGetUniformLocation(cullProgramId, "uRSimChunks");
        cRFullLoc = GL46.glGetUniformLocation(cullProgramId, "uRFullChunks");
        cSharpnessLoc = GL46.glGetUniformLocation(cullProgramId, "uSharpnessK");
        cDitherWidthLoc = GL46.glGetUniformLocation(cullProgramId, "uDitherWidth");
        cHiZLevelsLoc = GL46.glGetUniformLocation(cullProgramId, "uHiZLevels");
        cReverseZLoc = GL46.glGetUniformLocation(cullProgramId, "uReverseZ");
        cForceLodLoc = GL46.glGetUniformLocation(cullProgramId, "uForceLod");
        cRingRLoc = GL46.glGetUniformLocation(cullProgramId, "uRingR");

        indirectPathBSsbo = GL46.glCreateBuffers();
        GL46.glNamedBufferStorage(indirectPathBSsbo, (long) maxBricks * DRAW_CMD_B_BYTES, 0);

        indirectPathASsbo = GL46.glCreateBuffers();
        GL46.glNamedBufferStorage(indirectPathASsbo, (long) maxBricks * DRAW_CMD_A_BYTES, 0);

        cullCounterSsbo = GL46.glCreateBuffers();
        GL46.glNamedBufferStorage(cullCounterSsbo, 2L * Integer.BYTES, GL46.GL_DYNAMIC_STORAGE_BIT);
    }

    public void dispatchCull(
            int brickMetaSsbo,
            int brickCount,
            int hiZTextureId,
            int hiZLevels,
            float[] viewProjMat4,
            float[] frustumPlanes24,
            float camX, float camY, float camZ,
            float rSimChunks,
            float rFullChunks,
            float sharpnessK,
            float ditherWidth,
            boolean reverseZ) {
        if (brickCount <= 0) {
            return;
        }
        GL46.glNamedBufferSubData(cullCounterSsbo, 0, new int[]{0, 0});

        GL46.glUseProgram(cullProgramId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, brickMetaSsbo);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, indirectPathBSsbo);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 2, indirectPathASsbo);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 3, cullCounterSsbo);

        GL46.glBindTextureUnit(0, hiZTextureId);

        GL46.glUniform1ui(cBrickCountLoc, brickCount);
        GL46.glUniformMatrix4fv(cViewProjLoc, false, viewProjMat4);
        GL46.glUniform4fv(cFrustumPlanesLoc, frustumPlanes24);
        GL46.glUniform3f(cCameraPosLoc, camX, camY, camZ);
        GL46.glUniform1f(cRSimLoc, rSimChunks);
        GL46.glUniform1f(cRFullLoc, rFullChunks);
        GL46.glUniform1f(cSharpnessLoc, sharpnessK);
        GL46.glUniform1f(cDitherWidthLoc, ditherWidth);
        GL46.glUniform1i(cHiZLevelsLoc, hiZLevels);
        GL46.glUniform1i(cReverseZLoc, reverseZ ? 1 : 0);
        if (cForceLodLoc >= 0) {
            GL46.glUniform1i(cForceLodLoc, forceLod);
        }
        if (cRingRLoc >= 0) {
            GL46.glUniform1i(cRingRLoc, activeRingR);
        }

        int groups = (brickCount + 63) / 64;
        GL46.glDispatchCompute(groups, 1, 1);
        GL43.glMemoryBarrier(GL43.GL_COMMAND_BARRIER_BIT | GL43.GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public void setForceLod(int lod) {
        this.forceLod = lod;
    }

    public int getIndirectPathBSsbo() {
        return indirectPathBSsbo;
    }

    public int getIndirectPathASsbo() {
        return indirectPathASsbo;
    }

    public int getCullCounterSsbo() {
        return cullCounterSsbo;
    }

    /** Reads [visibleBrickCount, visibleQuadCount] from the last cull pass (debug-only, call sparingly). */
    public int[] readLastCullStats() {
        int[] stats = new int[2];
        if (cullCounterSsbo != 0) {
            GL46.glGetNamedBufferSubData(cullCounterSsbo, 0L, stats);
        }
        return stats;
    }

    @Override
    public void close() {
        if (cullCounterSsbo != 0) GL46.glDeleteBuffers(cullCounterSsbo);
        if (indirectPathASsbo != 0) GL46.glDeleteBuffers(indirectPathASsbo);
        if (indirectPathBSsbo != 0) GL46.glDeleteBuffers(indirectPathBSsbo);
        if (cullProgramId != 0) GL46.glDeleteProgram(cullProgramId);
        if (hizProgramId != 0) GL46.glDeleteProgram(hizProgramId);
    }
}
