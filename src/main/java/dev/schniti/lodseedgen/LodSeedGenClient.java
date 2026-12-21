package dev.schniti.lodseedgen;

import dev.schniti.lodseedgen.gpu.ComputeTerrainPipeline;
import dev.schniti.lodseedgen.lod.LodOctreeManager;
import net.fabricmc.api.ClientModInitializer;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Entry point for the GPU-driven LOD SeedGen prototype.
 * Verifies OpenGL 4.6 compute + NVIDIA mesh shader capabilities at startup.
 */
public final class LodSeedGenClient implements ClientModInitializer {
    public static final String MOD_ID = "lodseedgen";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static ComputeTerrainPipeline computePipeline;
    private static LodOctreeManager octreeManager;
    private static boolean meshShadersSupported = false;

    @Override
    public void onInitializeClient() {
        LOGGER.info("Initializing {} prototype...", MOD_ID);
        octreeManager = new LodOctreeManager(1024); // 1024-chunk target radius
    }

    /**
     * Call once an OpenGL context is current (e.g., after RenderSystem init).
     */
    public static void initGpuContext() {
        GLCapabilities caps = GL.getCapabilities();
        if (!caps.OpenGL46 && !caps.GL_ARB_compute_shader) {
            LOGGER.error("Compute shaders are not supported on this GPU/driver. Disabling GPU SeedGen.");
            return;
        }

        meshShadersSupported = caps.GL_NV_mesh_shader;
        LOGGER.info("GPU Capabilities -> Compute: true, NV_mesh_shader: {}", meshShadersSupported);

        computePipeline = new ComputeTerrainPipeline();
        computePipeline.init();
    }

    public static ComputeTerrainPipeline getComputePipeline() {
        return computePipeline;
    }

    public static LodOctreeManager getOctreeManager() {
        return octreeManager;
    }

    public static boolean isMeshShadersSupported() {
        return meshShadersSupported;
    }
}
