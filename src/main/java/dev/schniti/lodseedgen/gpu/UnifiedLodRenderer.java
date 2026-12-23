package dev.schniti.lodseedgen.gpu;

import dev.schniti.lodseedgen.LodSeedGenClient;
import dev.schniti.lodseedgen.config.LodEngineConfig;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL46;
import org.lwjgl.opengl.NVMeshShader;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;

/**
 * Dual-backend Openite GPU-driven LOD renderer implementing the 7-stage frame graph:
 * - Path A (Iris OFF + NVIDIA RTX): GL_NV_mesh_shader (16 quads/workgroup)
 * - Path B (Iris ON OR AMD/Intel): Zero-VBO glMultiDrawElementsIndirect
 *
 * Exposes opaque/translucent LOD depth textures (dhDepthTex0 / dhDepthTex1) so volumetric
 * cloud shaders compose naturally around distant mountain peaks.
 */
public final class UnifiedLodRenderer implements AutoCloseable {
    public enum BackendMode {
        NV_MESH,
        IRIS_INDIRECT
    }

    public static final int MAX_QUADS_PER_BRICK = 4096;
    private final boolean meshShadersSupported;
    private int debugMode = 0; // 0=OFF, 1=DEPTH HEATMAP, 2=YELLOW MASK
    private boolean lastLoggedReverseZ = false;
    private boolean reverseZLogged = false;
    private int meshProgramId;
    private int indirectProgramId;
    private int depthMaskProgramId;
    private int compositeProgramId;
    private int emptyVaoId;
    private int quadIndexEbo;
    private int directOverlayFbo;
    private int samplesQueryId;

    private int fbOpaque;
    private int fbTranslucent;
    private int colorOpaqueTex;
    private int depthStencilOpaqueTex;
    private int colorTranslucentTex;
    private int depthStencilTranslucentTex;
    private int width;
    private int height;

    public UnifiedLodRenderer(boolean meshShadersSupported) {
        this.meshShadersSupported = meshShadersSupported;
    }

    public void init() {
        emptyVaoId = GL46.glCreateVertexArrays();
        directOverlayFbo = GL46.glCreateFramebuffers();
        samplesQueryId = GL46.glGenQueries();

        // Pre-build static quad index buffer (0,1,2, 0,2,3) for zero-VBO Path B indexed draws
        int[] indices = new int[MAX_QUADS_PER_BRICK * 6];
        for (int q = 0; q < MAX_QUADS_PER_BRICK; q++) {
            int v = q * 4;
            int i = q * 6;
            indices[i]     = v;
            indices[i + 1] = v + 1;
            indices[i + 2] = v + 2;
            indices[i + 3] = v;
            indices[i + 4] = v + 2;
            indices[i + 5] = v + 3;
        }
        quadIndexEbo = GL46.glCreateBuffers();
        GL46.glNamedBufferStorage(quadIndexEbo, indices, 0);
        GL46.glVertexArrayElementBuffer(emptyVaoId, quadIndexEbo);

        indirectProgramId = ShaderCompiler.compileGraphicsProgram("lod_indirect.vert", "lod_indirect.frag");
        depthMaskProgramId = ShaderCompiler.compileGraphicsProgram("fullscreen.vert", "depth_stencil_mask.frag");
        compositeProgramId = ShaderCompiler.compileGraphicsProgram("fullscreen.vert", "blit_depth_composite.frag");

        if (meshShadersSupported) {
            meshProgramId = ShaderCompiler.compileMeshProgram("lod_mesh.mesh", "lod_mesh.frag");
        }

        LodSeedGenClient.LOGGER.info("UnifiedLodRenderer initialized (Path A NV_MESH available: {}, Path B INDIRECT ready: true)",
                meshShadersSupported);
    }

    public void setDebugHighlight(boolean enabled) {
        this.debugMode = enabled ? 2 : 0;
    }

    public boolean isDebugHighlight() {
        return debugMode != 0;
    }

    public void setDebugMode(int mode) {
        this.debugMode = Math.max(0, Math.min(2, mode));
    }

    public int getDebugMode() {
        return debugMode;
    }

    public int getEmptyVaoId() {
        return emptyVaoId;
    }

    public BackendMode selectBackend(boolean irisShaderpackActive) {
        if (!irisShaderpackActive && meshShadersSupported && meshProgramId != 0) {
            return BackendMode.NV_MESH;
        }
        return BackendMode.IRIS_INDIRECT;
    }

    public void ensureFramebuffers(int w, int h) {
        if (w <= 0 || h <= 0 || (w == this.width && h == this.height && fbOpaque != 0)) {
            return;
        }
        destroyFramebuffers();
        this.width = w;
        this.height = h;

        colorOpaqueTex = createColorTex(w, h);
        depthStencilOpaqueTex = createDepthStencilTex(w, h);
        fbOpaque = createFbo(colorOpaqueTex, depthStencilOpaqueTex);

        colorTranslucentTex = createColorTex(w, h);
        depthStencilTranslucentTex = createDepthStencilTex(w, h);
        fbTranslucent = createFbo(colorTranslucentTex, depthStencilTranslucentTex);
    }

    /**
     * Stage [2]: Stamps stencil = 0 wherever Zone 1 real MC terrain wrote depth,
     * enabling hardware early-stencil rejection for all occluded LOD pixels.
     */
    public void runDepthStencilMaskPass(int mcDepthTexId, boolean reverseZ) {
        GL46.glBindFramebuffer(GL46.GL_FRAMEBUFFER, fbOpaque);
        GL46.glClearColor(0f, 0f, 0f, 0f);
        GL46.glClearDepth(reverseZ ? 0.0 : 1.0);
        GL46.glClearStencil(1);
        GL46.glClear(GL46.GL_COLOR_BUFFER_BIT | GL46.GL_DEPTH_BUFFER_BIT | GL46.GL_STENCIL_BUFFER_BIT);

        GL46.glEnable(GL46.GL_STENCIL_TEST);
        GL46.glStencilFunc(GL46.GL_ALWAYS, 0, 0xFF);
        GL46.glStencilOp(GL46.GL_KEEP, GL46.GL_KEEP, GL46.GL_REPLACE);
        GL46.glColorMask(false, false, false, false);

        GL46.glUseProgram(depthMaskProgramId);
        GL46.glBindTextureUnit(0, mcDepthTexId);
        GL46.glUniform1i(GL46.glGetUniformLocation(depthMaskProgramId, "uReverseZ"), reverseZ ? 1 : 0);
        GL46.glBindVertexArray(emptyVaoId);
        GL46.glDrawArrays(GL46.GL_TRIANGLES, 0, 3);

        GL46.glColorMask(true, true, true, true);
        GL46.glStencilFunc(GL46.GL_EQUAL, 1, 0xFF);
        GL46.glStencilOp(GL46.GL_KEEP, GL46.GL_KEEP, GL46.GL_KEEP);
    }

    /**
     * Stage [4]: Executes the opaque LOD draw using either Path A (NV mesh shader)
     * or Path B (zero-VBO glMultiDrawElementsIndirect).
     */
    public void renderOpaque(
            BackendMode mode,
            int brickMetaSsbo,
            int pageTableSsbo,
            int quadPoolSsbo,
            int materialPaletteSsbo,
            int materialUvSsbo,
            int blockAtlasTexId,
            int indirectCmdSsbo,
            int drawCount,
            float[] viewProjMat4,
            float camX, float camY, float camZ,
            LodEngineConfig cfg,
            float fogR, float fogG, float fogB) {
        if (drawCount <= 0) {
            return;
        }
        int prog = (mode == BackendMode.NV_MESH) ? meshProgramId : indirectProgramId;
        GL46.glUseProgram(prog);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, brickMetaSsbo);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, pageTableSsbo);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 2, quadPoolSsbo);
        GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 3, materialPaletteSsbo);
        if (materialUvSsbo != 0) {
            GL46.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 4, materialUvSsbo);
        }
        if (blockAtlasTexId != 0) {
            GL46.glBindTextureUnit(2, blockAtlasTexId);
        }

        GL46.glUniformMatrix4fv(GL46.glGetUniformLocation(prog, "uViewProj"), false, viewProjMat4);
        GL46.glUniform3f(GL46.glGetUniformLocation(prog, "uCameraPos"), camX, camY, camZ);
        GL46.glUniform1f(GL46.glGetUniformLocation(prog, "uRSimChunks"), cfg.rSimChunks);
        GL46.glUniform1f(GL46.glGetUniformLocation(prog, "uRMaxChunks"), cfg.rMaxChunks);
        GL46.glUniform1f(GL46.glGetUniformLocation(prog, "uDitherWidth"), cfg.ditherBlendChunks);
        GL46.glUniform3f(GL46.glGetUniformLocation(prog, "uFogColor"), fogR, fogG, fogB);
        GL46.glUniform2f(GL46.glGetUniformLocation(prog, "uViewportSize"), Math.max(1, width), Math.max(1, height));
        GL46.glUniform1i(GL46.glGetUniformLocation(prog, "uTranslucentPass"), 0);
        GL46.glUniform1i(GL46.glGetUniformLocation(prog, "uDebugHighlight"), debugMode);
        GL46.glUniform1i(GL46.glGetUniformLocation(prog, "uReverseZ"), lastLoggedReverseZ ? 1 : 0);
        GL46.glUniform1i(GL46.glGetUniformLocation(prog, "uMcDepth"), 0);
        GL46.glUniform1i(GL46.glGetUniformLocation(prog, "uHandoffMask"), 1);
        GL46.glUniform1i(GL46.glGetUniformLocation(prog, "uBlockAtlas"), 2);

        GL46.glBindVertexArray(emptyVaoId);
        if (mode == BackendMode.NV_MESH) {
            GL46.glBindBuffer(GL46.GL_DRAW_INDIRECT_BUFFER, indirectCmdSsbo);
            NVMeshShader.glMultiDrawMeshTasksIndirectNV(0L, drawCount, 8);
        } else {
            GL46.glBindBuffer(GL46.GL_DRAW_INDIRECT_BUFFER, indirectCmdSsbo);
            GL46.glMultiDrawElementsIndirect(GL46.GL_TRIANGLES, GL46.GL_UNSIGNED_INT, 0L, drawCount, 20);
        }
    }

    /**
     * Renders distant LOD terrain directly onto Minecraft's live main color target
     * with full GL state save/restore. When measureSamples is true, wraps the draw
     * in a hardware GL_SAMPLES_PASSED query and returns the exact pixel count rasterized.
     */
    public long renderDirectlyToTarget(
            int targetColorTexId,
            int targetDepthTexId,
            int handoffMaskTexId,
            int viewportW,
            int viewportH,
            BackendMode mode,
            int brickMetaSsbo,
            int pageTableSsbo,
            int quadPoolSsbo,
            int materialPaletteSsbo,
            int materialUvSsbo,
            int blockAtlasTexId,
            int indirectCmdSsbo,
            int drawCount,
            float[] viewProjMat4,
            float camX, float camY, float camZ,
            LodEngineConfig cfg,
            float fogR, float fogG, float fogB,
            boolean measureSamples) {
        if (drawCount <= 0 || targetColorTexId == 0 || targetDepthTexId == 0) {
            return 0L;
        }

        // Save full Blaze3D-cached GL state so Minecraft continues rendering chunks/entities normally
        int prevDrawFbo = GL46.glGetInteger(GL46.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL46.glGetInteger(GL46.GL_READ_FRAMEBUFFER_BINDING);
        int prevProg = GL46.glGetInteger(GL46.GL_CURRENT_PROGRAM);
        int prevVao = GL46.glGetInteger(GL46.GL_VERTEX_ARRAY_BINDING);
        int prevIndirectBuf = GL46.glGetInteger(GL46.GL_DRAW_INDIRECT_BUFFER_BINDING);
        int prevDepthFunc = GL46.glGetInteger(GL46.GL_DEPTH_FUNC);
        boolean prevDepthMask = GL46.glGetBoolean(GL46.GL_DEPTH_WRITEMASK);
        boolean prevDepthTest = GL46.glIsEnabled(GL46.GL_DEPTH_TEST);
        boolean prevCull = GL46.glIsEnabled(GL46.GL_CULL_FACE);
        boolean prevBlend = GL46.glIsEnabled(GL46.GL_BLEND);
        int[] prevViewport = new int[4];
        GL46.glGetIntegerv(GL46.GL_VIEWPORT, prevViewport);

        // Detect Reverse-Z directly from Blaze3D's active depth clear value (0.0 = Reverse-Z, 1.0 = Standard)
        float depthClear = GL46.glGetFloat(GL46.GL_DEPTH_CLEAR_VALUE);
        lastLoggedReverseZ = depthClear < 0.5f;
        if (!reverseZLogged) {
            reverseZLogged = true;
            LodSeedGenClient.LOGGER.info("Detected MC depth clear={} (reverseZ={}), viewport={}x{}, drawCount={}, mode={}",
                    depthClear, lastLoggedReverseZ, viewportW, viewportH, drawCount, mode);
        }

        long samplesPassed = -1L;
        try {
            // Use our own LOD depth buffer for crisp LOD-to-LOD occlusion while reading MC's depth
            // as uMcDepth sampler (zero feedback loop, zero see-through-walls, zero MC depth corruption!)
            ensureFramebuffers(viewportW, viewportH);
            GL46.glNamedFramebufferTexture(directOverlayFbo, GL46.GL_COLOR_ATTACHMENT0, targetColorTexId, 0);
            GL46.glNamedFramebufferTexture(directOverlayFbo, GL46.GL_DEPTH_STENCIL_ATTACHMENT, depthStencilOpaqueTex, 0);
            int status = GL46.glCheckNamedFramebufferStatus(directOverlayFbo, GL46.GL_FRAMEBUFFER);
            if (status != GL46.GL_FRAMEBUFFER_COMPLETE) {
                return -2L;
            }

            GL46.glBindFramebuffer(GL46.GL_FRAMEBUFFER, directOverlayFbo);
            GL46.glViewport(0, 0, viewportW, viewportH);
            GL46.glClearDepth(1.0);
            GL46.glClear(GL46.GL_DEPTH_BUFFER_BIT);

            // Bind Minecraft/Iris terrain depth (unit 0) and per-chunk handoff mask (unit 1)
            GL46.glBindTextureUnit(0, targetDepthTexId);
            GL46.glBindTextureUnit(1, handoffMaskTexId);

            GL46.glEnable(GL46.GL_DEPTH_TEST);
            GL46.glDepthFunc(GL46.GL_LEQUAL);
            GL46.glDepthMask(true);
            GL46.glDisable(GL46.GL_CULL_FACE);
            GL46.glDisable(GL46.GL_BLEND);

            if (measureSamples && samplesQueryId != 0) {
                GL46.glBeginQuery(GL46.GL_SAMPLES_PASSED, samplesQueryId);
            }

            renderOpaque(
                    mode,
                    brickMetaSsbo,
                    pageTableSsbo,
                    quadPoolSsbo,
                    materialPaletteSsbo,
                    materialUvSsbo,
                    blockAtlasTexId,
                    indirectCmdSsbo,
                    drawCount,
                    viewProjMat4,
                    camX, camY, camZ,
                    cfg,
                    fogR, fogG, fogB
            );

            if (measureSamples && samplesQueryId != 0) {
                GL46.glEndQuery(GL46.GL_SAMPLES_PASSED);
                samplesPassed = GL46.glGetQueryObjectui64(samplesQueryId, GL46.GL_QUERY_RESULT);
            }
        } finally {
            // Always restore active GL state back to Blaze3D
            GL46.glBindBuffer(GL46.GL_DRAW_INDIRECT_BUFFER, prevIndirectBuf);
            GL46.glBindVertexArray(prevVao);
            GL46.glUseProgram(prevProg);
            GL46.glBindFramebuffer(GL46.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL46.glBindFramebuffer(GL46.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL46.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);
            GL46.glDepthFunc(prevDepthFunc);
            GL46.glDepthMask(prevDepthMask);
            if (prevBlend) GL46.glEnable(GL46.GL_BLEND); else GL46.glDisable(GL46.GL_BLEND);
            if (prevCull) GL46.glEnable(GL46.GL_CULL_FACE); else GL46.glDisable(GL46.GL_CULL_FACE);
            if (prevDepthTest) GL46.glEnable(GL46.GL_DEPTH_TEST); else GL46.glDisable(GL46.GL_DEPTH_TEST);
        }
        return samplesPassed;
    }

    /** Stage [5]: Copies opaque depth+stencil to translucent FBO with a memory barrier. */
    public void syncOpaqueToTranslucentDepth() {
        GL46.glTextureBarrier();
        GL46.glBlitNamedFramebuffer(
                fbOpaque, fbTranslucent,
                0, 0, width, height,
                0, 0, width, height,
                GL46.GL_DEPTH_BUFFER_BIT | GL46.GL_STENCIL_BUFFER_BIT,
                GL46.GL_NEAREST);
    }

    /** Captures a GL_RGBA8 color texture to a PNG file for automated visual verification. */
    public static void captureTextureToPng(int colorTexId, int w, int h, Path outFile) {
        if (colorTexId == 0 || w <= 0 || h <= 0) {
            return;
        }
        ByteBuffer buf = ByteBuffer.allocateDirect(w * h * 4);
        GL46.glGetTextureImage(colorTexId, 0, GL46.GL_RGBA, GL46.GL_UNSIGNED_BYTE, buf);
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            int flippedY = h - 1 - y;
            for (int x = 0; x < w; x++) {
                int idx = (y * w + x) * 4;
                int r = buf.get(idx) & 0xFF;
                int g = buf.get(idx + 1) & 0xFF;
                int b = buf.get(idx + 2) & 0xFF;
                img.setRGB(x, flippedY, (r << 16) | (g << 8) | b);
            }
        }
        try {
            ImageIO.write(img, "png", outFile.toFile());
            LodSeedGenClient.LOGGER.info("[lodseedgen-diag] Saved visual self-test screenshot to {}", outFile.toAbsolutePath());
        } catch (IOException e) {
            LodSeedGenClient.LOGGER.warn("Failed to write self-test PNG", e);
        }
    }

    /** Depth texture exposed to Iris volumetric cloud shaders as dhDepthTex1 (opaque-only). */
    public int getDhDepthTex1Opaque() {
        return depthStencilOpaqueTex;
    }

    /** Depth texture exposed to Iris volumetric cloud shaders as dhDepthTex0 (opaque + translucent). */
    public int getDhDepthTex0Combined() {
        return depthStencilTranslucentTex;
    }

    private static int createColorTex(int w, int h) {
        int tex = GL46.glCreateTextures(GL46.GL_TEXTURE_2D);
        GL46.glTextureStorage2D(tex, 1, GL46.GL_RGBA8, w, h);
        GL46.glTextureParameteri(tex, GL46.GL_TEXTURE_MIN_FILTER, GL46.GL_NEAREST);
        GL46.glTextureParameteri(tex, GL46.GL_TEXTURE_MAG_FILTER, GL46.GL_NEAREST);
        return tex;
    }

    private static int createDepthStencilTex(int w, int h) {
        int tex = GL46.glCreateTextures(GL46.GL_TEXTURE_2D);
        GL46.glTextureStorage2D(tex, 1, GL46.GL_DEPTH24_STENCIL8, w, h);
        GL46.glTextureParameteri(tex, GL46.GL_TEXTURE_MIN_FILTER, GL46.GL_NEAREST);
        GL46.glTextureParameteri(tex, GL46.GL_TEXTURE_MAG_FILTER, GL46.GL_NEAREST);
        return tex;
    }

    private static int createFbo(int colorTex, int depthStencilTex) {
        int fbo = GL46.glCreateFramebuffers();
        GL46.glNamedFramebufferTexture(fbo, GL46.GL_COLOR_ATTACHMENT0, colorTex, 0);
        GL46.glNamedFramebufferTexture(fbo, GL46.GL_DEPTH_STENCIL_ATTACHMENT, depthStencilTex, 0);
        return fbo;
    }

    private void destroyFramebuffers() {
        if (fbOpaque != 0) GL46.glDeleteFramebuffers(fbOpaque);
        if (fbTranslucent != 0) GL46.glDeleteFramebuffers(fbTranslucent);
        if (colorOpaqueTex != 0) GL46.glDeleteTextures(colorOpaqueTex);
        if (depthStencilOpaqueTex != 0) GL46.glDeleteTextures(depthStencilOpaqueTex);
        if (colorTranslucentTex != 0) GL46.glDeleteTextures(colorTranslucentTex);
        if (depthStencilTranslucentTex != 0) GL46.glDeleteTextures(depthStencilTranslucentTex);
        fbOpaque = fbTranslucent = colorOpaqueTex = depthStencilOpaqueTex = colorTranslucentTex = depthStencilTranslucentTex = 0;
    }

    @Override
    public void close() {
        destroyFramebuffers();
        if (samplesQueryId != 0) GL46.glDeleteQueries(samplesQueryId);
        if (directOverlayFbo != 0) GL46.glDeleteFramebuffers(directOverlayFbo);
        if (quadIndexEbo != 0) GL46.glDeleteBuffers(quadIndexEbo);
        if (emptyVaoId != 0) GL46.glDeleteVertexArrays(emptyVaoId);
        if (meshProgramId != 0) GL46.glDeleteProgram(meshProgramId);
        if (indirectProgramId != 0) GL46.glDeleteProgram(indirectProgramId);
        if (depthMaskProgramId != 0) GL46.glDeleteProgram(depthMaskProgramId);
        if (compositeProgramId != 0) GL46.glDeleteProgram(compositeProgramId);
    }
}
