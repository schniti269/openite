package dev.schniti.lodseedgen.gpu;

import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL46;
import org.lwjgl.opengl.NVMeshShader;

/**
 * Architectural stub demonstrating how the GPU voxel pool SSBO produced by
 * ComputeTerrainPipeline is consumed directly by GL_NV_mesh_shader without CPU meshing.
 */
public final class MeshShaderRendererStub {
    private int meshProgramId;

    public void renderVisibleBricks(int voxelSsboId, int visibleBrickCount) {
        if (meshProgramId == 0 || visibleBrickCount <= 0) {
            return;
        }
        GL46.glUseProgram(meshProgramId);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, voxelSsboId);

        // In production: replace with glMultiDrawMeshTasksIndirectNV fed by a GPU frustum-cull compute pass
        NVMeshShader.glDrawMeshTasksNV(0, visibleBrickCount);
    }
}
