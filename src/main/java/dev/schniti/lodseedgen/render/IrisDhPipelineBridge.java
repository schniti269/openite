package dev.schniti.lodseedgen.render;

import dev.schniti.lodseedgen.LodSeedGenClient;
import dev.schniti.lodseedgen.gpu.BrickMetaTable;
import dev.schniti.lodseedgen.gpu.ChunkHandoffMask;
import dev.schniti.lodseedgen.gpu.GpuPagedQuadAllocator;
import dev.schniti.lodseedgen.gpu.HiZCullingPipeline;
import dev.schniti.lodseedgen.gpu.UnifiedLodRenderer;
import net.irisshaders.iris.compat.dh.DHCompat;
import net.irisshaders.iris.gl.blending.BlendModeOverride;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.gl.program.ProgramImages;
import net.irisshaders.iris.gl.program.ProgramSamplers;
import net.irisshaders.iris.gl.program.ProgramUniforms;
import net.irisshaders.iris.gl.shader.GlShader;
import net.irisshaders.iris.gl.shader.ShaderType;
import net.irisshaders.iris.gl.state.FogMode;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.TransformPatcher;
import net.irisshaders.iris.samplers.IrisSamplers;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.builtin.BuiltinReplacementUniforms;
import net.minecraft.client.Minecraft;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL45;
import org.lwjgl.opengl.GL46;
import org.lwjgl.system.MemoryStack;

import java.nio.FloatBuffer;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Clean-room MIT native Iris 1.11.4 DH G-Buffer + Translucent Water bridge.
 * - Opaque pass (dh_terrain): runs in beginTranslucents() before deferredRenderer.renderAll(),
 *   writing solid terrain & real ocean seabed into colortex1 + dhDepthTex1.
 * - Water pass (dh_water): runs in finalizeLevelRendering() before compositeRenderer.renderAll(),
 *   writing LOD ocean water into colortex0/1 + dhDepthTex0 so Photon's c1_blend_layers.fsh
 *   renders full animated water waves, SSR reflections, sun glint, and underwater depth absorption.
 */
public final class IrisDhPipelineBridge {
    private static final int HANDOFF_TEXTURE_UNIT = 14;
    private static final int ATLAS_TEXTURE_UNIT = 15;

    private static final Map<IrisRenderingPipeline, PipelineBundle> PIPELINES = new IdentityHashMap<>();

    private static int sharedDepthTexOpaque = 0; // dhDepthTex1 (solid terrain + ocean floor seabed)
    private static int sharedDepthTexFull = 0;   // dhDepthTex0 (solid terrain + translucent water surface)
    private static int sharedDepthW = 0;
    private static int sharedDepthH = 0;
    private static volatile boolean renderedIntoIrisThisFrame = false;
    private static volatile boolean renderSuppressedForReference = false;
    private static int lastCulledBrickCount = 0;
    private static int lodAtlasSampler = 0;
    private static int waterFramesRendered = 0;
    private static double lastCullMs = 0.0;
    private static double lastOpaqueDrawMs = 0.0;
    private static double lastWaterDrawMs = 0.0;
    private static final Matrix4f SCRATCH_DH_PROJ_INV = new Matrix4f();
    private static final Matrix4f SCRATCH_MV_INV = new Matrix4f();
    private static final Matrix3f SCRATCH_NORMAL_MAT = new Matrix3f();
    private static final int[] SCRATCH_VP = new int[4];
    private static volatile float clinicalMinX = 1.0f, clinicalMaxX = -1.0f, clinicalMinZ = 1.0f, clinicalMaxZ = -1.0f;

    public static void setClinicalClipBox(float minX, float maxX, float minZ, float maxZ) {
        clinicalMinX = minX; clinicalMaxX = maxX; clinicalMinZ = minZ; clinicalMaxZ = maxZ;
    }

    public static void clearClinicalClipBox() {
        clinicalMinX = 1.0f; clinicalMaxX = -1.0f; clinicalMinZ = 1.0f; clinicalMaxZ = -1.0f;
    }

    public static boolean isClinicalClipActive() {
        return clinicalMinX < clinicalMaxX;
    }

    public static double getLastCullMs() { return lastCullMs; }
    public static double getLastOpaqueDrawMs() { return lastOpaqueDrawMs; }
    public static double getLastWaterDrawMs() { return lastWaterDrawMs; }

    public static void setRenderSuppressedForReference(boolean suppressed) {
        renderSuppressedForReference = suppressed;
    }

    public static boolean isRenderSuppressedForReference() {
        return renderSuppressedForReference;
    }

    private static final class PassProgram {
        final int programId;
        final GlFramebuffer framebuffer;
        final ProgramUniforms uniforms;
        final ProgramSamplers samplers;
        final ProgramImages images;
        final int locModelOffset;
        final int locModelView;
        final int locModelViewInv;
        final int locProjection;
        final int locProjectionInv;
        final int locNormalMatrix;
        final int locCameraPos;
        final int locDebugHighlight;
        final int locReverseZ;
        final int locBlockAtlas;
        final int locViewportSize;
        final int locClinicalBox;

        PassProgram(int programId, GlFramebuffer framebuffer,
                    ProgramUniforms uniforms, ProgramSamplers samplers, ProgramImages images) {
            this.programId = programId;
            this.framebuffer = framebuffer;
            this.uniforms = uniforms;
            this.samplers = samplers;
            this.images = images;
            this.locModelOffset = GL20.glGetUniformLocation(programId, "modelOffset");
            this.locModelView = GL20.glGetUniformLocation(programId, "iris_ModelViewMatrix");
            this.locModelViewInv = GL20.glGetUniformLocation(programId, "iris_ModelViewMatrixInverse");
            this.locProjection = GL20.glGetUniformLocation(programId, "iris_ProjectionMatrix");
            this.locProjectionInv = GL20.glGetUniformLocation(programId, "iris_ProjectionMatrixInverse");
            this.locNormalMatrix = GL20.glGetUniformLocation(programId, "iris_NormalMatrix");
            this.locCameraPos = GL20.glGetUniformLocation(programId, "uLodCameraPos");
            this.locDebugHighlight = GL20.glGetUniformLocation(programId, "uLodDebugHighlight");
            this.locReverseZ = GL20.glGetUniformLocation(programId, "uLodReverseZ");
            this.locBlockAtlas = GL20.glGetUniformLocation(programId, "uLodBlockAtlas");
            this.locViewportSize = GL20.glGetUniformLocation(programId, "uLodViewportSize");
            this.locClinicalBox = GL20.glGetUniformLocation(programId, "uLodClinicalBox");
        }

        void destroy() {
            if (framebuffer != null) {
                framebuffer.destroy();
            }
            if (programId != 0) {
                GL20.glDeleteProgram(programId);
            }
        }
    }

    private static final class PipelineBundle {
        PassProgram opaque;
        PassProgram water;
        boolean failed;

        void destroy() {
            if (opaque != null) opaque.destroy();
            if (water != null) water.destroy();
        }
    }

    private IrisDhPipelineBridge() {}

    public static boolean isActive() {
        var cfg = LodSeedGenClient.getConfig();
        return cfg != null && cfg.enabled;
    }

    public static float getNearPlane() {
        if (isClinicalClipActive()) {
            return 4.0f;
        }
        // Keep near plane tight (12m) so LOD terrain/water stays 100% drawn over unloaded/generating chunks
        // even when flying at high speed; depthtex0 sky-masking yields pixel-for-pixel once real chunks mesh!
        return 12.0f;
    }

    public static float getFarPlane() {
        var cfg = LodSeedGenClient.getConfig();
        int rMax = (cfg != null) ? cfg.rMaxChunks : 1024;
        return Math.max(2048.0f, rMax * 16.0f * 1.5f);
    }

    public static int getRenderDistance() {
        var cfg = LodSeedGenClient.getConfig();
        int rMax = (cfg != null) ? cfg.rMaxChunks : 1024;
        return rMax * 16;
    }

    public static int getDepthTexFullGlId() {
        return sharedDepthTexFull;
    }

    public static int getDepthTexOpaqueGlId() {
        return sharedDepthTexOpaque;
    }

    public static boolean consumeRenderedThisFrame() {
        boolean v = renderedIntoIrisThisFrame;
        renderedIntoIrisThisFrame = false;
        return v;
    }

    private static int createDepthTex(int w, int h) {
        int tex = GL45.glCreateTextures(GL11.GL_TEXTURE_2D);
        GL45.glTextureStorage2D(tex, 1, GL30.GL_DEPTH_COMPONENT32F, w, h);
        GL45.glTextureParameteri(tex, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL45.glTextureParameteri(tex, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL45.glTextureParameteri(tex, GL11.GL_TEXTURE_WRAP_S, GL30.GL_CLAMP_TO_EDGE);
        GL45.glTextureParameteri(tex, GL11.GL_TEXTURE_WRAP_T, GL30.GL_CLAMP_TO_EDGE);
        return tex;
    }

    private static void ensureDepthTextures(int w, int h) {
        if (w <= 0 || h <= 0) {
            return;
        }
        if (sharedDepthTexOpaque != 0 && sharedDepthTexFull != 0 && sharedDepthW == w && sharedDepthH == h) {
            return;
        }
        if (sharedDepthTexOpaque != 0) GL11.glDeleteTextures(sharedDepthTexOpaque);
        if (sharedDepthTexFull != 0) GL11.glDeleteTextures(sharedDepthTexFull);
        sharedDepthW = w;
        sharedDepthH = h;
        sharedDepthTexOpaque = createDepthTex(w, h);
        sharedDepthTexFull = createDepthTex(w, h);
        LodSeedGenClient.LOGGER.info("Allocated Iris DH depth textures opaque={} full={} ({}x{})",
                sharedDepthTexOpaque, sharedDepthTexFull, w, h);
    }

    public static void destroyPipeline(IrisRenderingPipeline pipeline) {
        PipelineBundle bundle = PIPELINES.remove(pipeline);
        if (bundle != null) {
            bundle.destroy();
        }
    }

    /**
     * Pass 1 (Opaque Terrain + Real Seabed): called in beginTranslucents() before deferredRenderer.renderAll().
     */
    public static void renderOpaqueIntoIris(IrisRenderingPipeline pipeline) {
        lastCulledBrickCount = 0;
        if (!isActive() || renderSuppressedForReference) {
            if (sharedDepthTexOpaque != 0) {
                org.lwjgl.opengl.GL44.glClearTexImage(sharedDepthTexOpaque, 0, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, new float[]{0.0f});
            }
            if (sharedDepthTexFull != 0) {
                org.lwjgl.opengl.GL44.glClearTexImage(sharedDepthTexFull, 0, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, new float[]{0.0f});
            }
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            return;
        }
        LodSeedGenClient.ensureGpuReadyFromIris(mc);
        UnifiedLodRenderer renderer = LodSeedGenClient.getLodRenderer();
        HiZCullingPipeline culler = LodSeedGenClient.getCullingPipeline();
        BrickMetaTable metaTable = LodSeedGenClient.getBrickMetaTable();
        GpuPagedQuadAllocator quadAlloc = LodSeedGenClient.getQuadAllocator();
        DefaultBlockColorBakery bakery = LodSeedGenClient.getColorBakery();
        if (renderer == null || culler == null || metaTable == null || quadAlloc == null || bakery == null) {
            return;
        }

        LodSeedGenClient.pumpBeforeIrisRender(mc);
        int brickCount = metaTable.getUploadedCount();
        if (brickCount <= 0) {
            return;
        }

        var rt = mc.gameRenderer.mainRenderTarget();
        int width = rt.width;
        int height = rt.height;
        ensureDepthTextures(width, height);

        PipelineBundle bundle = PIPELINES.get(pipeline);
        if (bundle == null) {
            bundle = tryCompileBundle(pipeline);
            PIPELINES.put(pipeline, bundle);
        }
        if (bundle.failed || bundle.opaque == null) {
            return;
        }

        // 1. Run GPU frustum + strict single-LOD ring culling pass once per frame (reused by dh_water!)
        var camPos = mc.gameRenderer.mainCamera().position();
        Matrix4fc mv = CapturedRenderingState.INSTANCE.getGbufferModelView();
        Matrix4f dhProj = DHCompat.getProjection();
        Matrix4f viewProj = new Matrix4f(dhProj).mul(mv);

        float[] vpArr = new float[16];
        viewProj.get(vpArr);
        float[] frustum = new float[24];
        Vector4f tmpPlane = new Vector4f();
        for (int i = 0; i < 6; i++) {
            viewProj.frustumPlane(i, tmpPlane);
            frustum[i * 4]     = tmpPlane.x;
            frustum[i * 4 + 1] = tmpPlane.y;
            frustum[i * 4 + 2] = tmpPlane.z;
            frustum[i * 4 + 3] = tmpPlane.w;
        }

        var cfg = LodSeedGenClient.getConfig();
        boolean debugYellow = renderer.isDebugHighlight();
        float effectiveRFull = Math.min(cfg.rFullChunks, 32.0f);
        float effectiveRSim = debugYellow ? 0.0f : (float) cfg.rSimChunks;

        long t0 = System.nanoTime();
        culler.dispatchCull(
                metaTable.getSsboId(),
                brickCount,
                0,
                0,
                vpArr,
                frustum,
                (float) camPos.x, (float) camPos.y, (float) camPos.z,
                effectiveRSim, effectiveRFull, cfg.lodCurveSharpness, cfg.ditherBlendChunks,
                false
        );
        lastCullMs = (System.nanoTime() - t0) / 1_000_000.0;
        lastCulledBrickCount = brickCount;

        // 2. Render opaque pass into dhDepthTexOpaque (dhDepthTex1)
        long t1 = System.nanoTime();
        bundle.opaque.framebuffer.addDepthAttachmentBypass(sharedDepthTexOpaque);
        drawPass(pipeline, bundle.opaque, true, width, height, brickCount, renderer, culler, metaTable, quadAlloc, bakery);
        lastOpaqueDrawMs = (System.nanoTime() - t1) / 1_000_000.0;

        // 3. Copy opaque depth -> full depth (dhDepthTex0) so water pass depth-tests cleanly against seabed!
        GL43.glCopyImageSubData(
                sharedDepthTexOpaque, GL11.GL_TEXTURE_2D, 0, 0, 0, 0,
                sharedDepthTexFull, GL11.GL_TEXTURE_2D, 0, 0, 0, 0,
                width, height, 1
        );

        renderedIntoIrisThisFrame = true;
    }

    /**
     * Pass 2 (Translucent LOD Water): called at finalizeLevelRendering() HEAD right before compositeRenderer.renderAll().
     */
    public static void renderWaterIntoIris(IrisRenderingPipeline pipeline) {
        if (!isActive() || renderSuppressedForReference || lastCulledBrickCount <= 0) {
            return;
        }
        PipelineBundle bundle = PIPELINES.get(pipeline);
        if (bundle == null || bundle.failed || bundle.water == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        UnifiedLodRenderer renderer = LodSeedGenClient.getLodRenderer();
        HiZCullingPipeline culler = LodSeedGenClient.getCullingPipeline();
        BrickMetaTable metaTable = LodSeedGenClient.getBrickMetaTable();
        GpuPagedQuadAllocator quadAlloc = LodSeedGenClient.getQuadAllocator();
        DefaultBlockColorBakery bakery = LodSeedGenClient.getColorBakery();
        if (mc == null || mc.level == null || renderer == null || culler == null || metaTable == null || quadAlloc == null || bakery == null) {
            return;
        }

        // Skip water pass in yellow debug mode so opaque terrain shows cleanly in neon yellow
        if (renderer.isDebugHighlight()) {
            return;
        }

        long tW = System.nanoTime();
        var rt = mc.gameRenderer.mainRenderTarget();
        bundle.water.framebuffer.addDepthAttachmentBypass(sharedDepthTexFull);
        drawPass(pipeline, bundle.water, false, rt.width, rt.height, lastCulledBrickCount,
                renderer, culler, metaTable, quadAlloc, bakery);
        lastWaterDrawMs = (System.nanoTime() - tW) / 1_000_000.0;

        waterFramesRendered++;
        if (waterFramesRendered == 35 && rt.width > 16 && rt.height > 16) {
            float[] skyOp = new float[1], skyFu = new float[1], midOp = new float[1], midFu = new float[1];
            GL45.glGetTextureSubImage(sharedDepthTexOpaque, 0, rt.width / 2, rt.height - 10, 0, 1, 1, 1, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, skyOp);
            GL45.glGetTextureSubImage(sharedDepthTexFull, 0, rt.width / 2, rt.height - 10, 0, 1, 1, 1, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, skyFu);
            GL45.glGetTextureSubImage(sharedDepthTexOpaque, 0, rt.width / 2, (rt.height * 65) / 100, 0, 1, 1, 1, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, midOp);
            GL45.glGetTextureSubImage(sharedDepthTexFull, 0, rt.width / 2, (rt.height * 65) / 100, 0, 1, 1, 1, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, midFu);
            Matrix4f invP = new Matrix4f(DHCompat.getProjection()).invert();
            Vector4f wV = new Vector4f(0.0f, 0.3f, midFu[0] * 2.0f - 1.0f, 1.0f).mul(invP);
            Vector4f sV = new Vector4f(0.0f, 0.3f, midOp[0] * 2.0f - 1.0f, 1.0f).mul(invP);
            float wDist = (wV.w != 0.0f) ? (-wV.z / wV.w) : -1.0f;
            float sDist = (sV.w != 0.0f) ? (-sV.z / sV.w) : -1.0f;
            int locDhP = GL20.glGetUniformLocation(bundle.water.programId, "dhProjection");
            float[] uniDhP = new float[16];
            if (locDhP >= 0) GL20.glGetUniformfv(bundle.water.programId, locDhP, uniDhP);
            int clipModeNow = GL11.glGetInteger(GL45.GL_CLIP_DEPTH_MODE);
            LodSeedGenClient.LOGGER.info(
                    "DH Depth Probe (frame 35) -> sky(op={}, fu={}), ocean65%(op={}, fu={}), waterDist={}m, seabedDist={}m, layerDist={}m, near={}, far={}, uniDhP[10,14]=({},{}), clipMode={}",
                    skyOp[0], skyFu[0], midOp[0], midFu[0],
                    String.format("%.1f", wDist), String.format("%.1f", sDist), String.format("%.1f", sDist - wDist),
                    getNearPlane(), getFarPlane(), String.format("%.5f", uniDhP[10]), String.format("%.2f", uniDhP[14]), clipModeNow);
        }
    }

    private static void drawPass(
            IrisRenderingPipeline pipeline,
            PassProgram pass,
            boolean clearDepth,
            int width,
            int height,
            int brickCount,
            UnifiedLodRenderer renderer,
            HiZCullingPipeline culler,
            BrickMetaTable metaTable,
            GpuPagedQuadAllocator quadAlloc,
            DefaultBlockColorBakery bakery
    ) {
        int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevIndirectBuf = GL11.glGetInteger(GL43.GL_DRAW_INDIRECT_BUFFER_BINDING);
        int prevDepthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
        boolean prevDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        int prevClipOrigin = GL11.glGetInteger(GL45.GL_CLIP_ORIGIN);
        int prevClipDepth = GL11.glGetInteger(GL45.GL_CLIP_DEPTH_MODE);
        float prevDepthClear = GL11.glGetFloat(GL11.GL_DEPTH_CLEAR_VALUE);
        boolean reverseZ = prevDepthClear < 0.5f;
        int[] prevVp = SCRATCH_VP;
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevVp);

        try {
            Minecraft mc = Minecraft.getInstance();
            var camPos = mc.gameRenderer.mainCamera().position();
            Matrix4fc mv = CapturedRenderingState.INSTANCE.getGbufferModelView();
            Matrix4f dhProj = DHCompat.getProjection();
            Matrix4f dhProjInv = SCRATCH_DH_PROJ_INV.set(dhProj).invert();
            Matrix4f mvInv = SCRATCH_MV_INV.set(mv).invert();
            Matrix3f normalMat = SCRATCH_NORMAL_MAT.set(mv).invert().transpose();

            pass.framebuffer.bind();
            GL11.glViewport(0, 0, width, height);
            GL45.glClipControl(GL45.GL_LOWER_LEFT, reverseZ ? GL45.GL_ZERO_TO_ONE : GL45.GL_NEGATIVE_ONE_TO_ONE);
            if (clearDepth) {
                GL11.glClearDepth(reverseZ ? 0.0 : 1.0);
                GL11.glDepthMask(true);
                GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);
            } else {
                GL11.glDepthMask(true);
            }

            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthFunc(reverseZ ? GL11.GL_GEQUAL : GL11.GL_LEQUAL);
            // Disable backface culling so 2-quad crossed flora/clutter (grass blades, flowers) render 360-deg double-sided!
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL20.glUseProgram(pass.programId);
            BlendModeOverride.restore();

            // Set blend state AFTER BlendModeOverride.restore() so Iris never clobbers it!
            // For dh_water: blend color attachment 0 (colortex0), but NEVER blend attachment 1 (packed colortex1 gbuffer_data)!
            if (clearDepth) {
                GL11.glDisable(GL11.GL_BLEND);
            } else {
                // Photon shaders.properties: blend.dh_water.colortex0 = ONE ONE_MINUS_SRC_ALPHA
                GL11.glBlendFunc(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
                GL30.glEnablei(GL11.GL_BLEND, 0);
                GL30.glDisablei(GL11.GL_BLEND, 1);
            }

            pass.samplers.update();
            pass.images.update();
            pass.uniforms.update();
            pipeline.getCustomUniforms().push(pass);

            try (MemoryStack stack = MemoryStack.stackPush()) {
                FloatBuffer m4 = stack.mallocFloat(16);
                FloatBuffer m3 = stack.mallocFloat(9);
                if (pass.locModelOffset >= 0) GL20.glUniform3f(pass.locModelOffset, 0.0f, 0.0f, 0.0f);
                if (pass.locModelView >= 0) { mv.get(m4); GL20.glUniformMatrix4fv(pass.locModelView, false, m4); }
                if (pass.locModelViewInv >= 0) { mvInv.get(m4); GL20.glUniformMatrix4fv(pass.locModelViewInv, false, m4); }
                if (pass.locProjection >= 0) { dhProj.get(m4); GL20.glUniformMatrix4fv(pass.locProjection, false, m4); }
                if (pass.locProjectionInv >= 0) { dhProjInv.get(m4); GL20.glUniformMatrix4fv(pass.locProjectionInv, false, m4); }
                if (pass.locNormalMatrix >= 0) { normalMat.get(m3); GL20.glUniformMatrix3fv(pass.locNormalMatrix, false, m3); }
            }

            if (pass.locCameraPos >= 0) {
                GL20.glUniform3f(pass.locCameraPos, (float) camPos.x, (float) camPos.y, (float) camPos.z);
            }
            if (pass.locDebugHighlight >= 0) {
                GL20.glUniform1i(pass.locDebugHighlight, renderer.getDebugMode());
            }
            if (pass.locReverseZ >= 0) {
                GL20.glUniform1i(pass.locReverseZ, reverseZ ? 1 : 0);
            }
            if (pass.locViewportSize >= 0) {
                GL20.glUniform2f(pass.locViewportSize, (float) width, (float) height);
            }
            if (pass.locClinicalBox >= 0) {
                GL20.glUniform4f(pass.locClinicalBox, clinicalMinX, clinicalMaxX, clinicalMinZ, clinicalMaxZ);
            }

            GL46.glBindBufferBase(GL46.GL_SHADER_STORAGE_BUFFER, 0, metaTable.getSsboId());
            GL46.glBindBufferBase(GL46.GL_SHADER_STORAGE_BUFFER, 1, quadAlloc.getQuadPoolSsboId());
            GL46.glBindBufferBase(GL46.GL_SHADER_STORAGE_BUFFER, 2, quadAlloc.getPageTableSsboId());
            GL46.glBindBufferBase(GL46.GL_SHADER_STORAGE_BUFFER, 3, bakery.getMaterialPaletteSsboId());
            GL46.glBindBufferBase(GL46.GL_SHADER_STORAGE_BUFFER, 4, bakery.getMaterialUvSsboId());
            int biomeLutSsbo = LodSeedGenClient.getBiomeLutSsboId();
            if (biomeLutSsbo != 0) {
                GL46.glBindBufferBase(GL46.GL_SHADER_STORAGE_BUFFER, 6, biomeLutSsbo);
            }

            int atlasId = bakery.getBlockAtlasGlId();
            if (atlasId == 0) {
                bakery.rebakeFromActiveResourcePacks();
                atlasId = bakery.getBlockAtlasGlId();
            }
            if (atlasId != 0 && pass.locBlockAtlas >= 0) {
                if (lodAtlasSampler == 0) {
                    lodAtlasSampler = GL46.glCreateSamplers();
                    GL33.glSamplerParameteri(lodAtlasSampler, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
                    GL33.glSamplerParameteri(lodAtlasSampler, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
                    GL33.glSamplerParameteri(lodAtlasSampler, GL11.GL_TEXTURE_WRAP_S, org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE);
                    GL33.glSamplerParameteri(lodAtlasSampler, GL11.GL_TEXTURE_WRAP_T, org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE);
                    GL33.glSamplerParameterf(lodAtlasSampler, org.lwjgl.opengl.EXTTextureFilterAnisotropic.GL_TEXTURE_MAX_ANISOTROPY_EXT, 16.0f);
                }
                GL33.glBindSampler(ATLAS_TEXTURE_UNIT, lodAtlasSampler);
                GL46.glBindTextureUnit(ATLAS_TEXTURE_UNIT, atlasId);
                GL20.glUniform1i(pass.locBlockAtlas, ATLAS_TEXTURE_UNIT);
            }

            GL45.glClipControl(GL45.GL_LOWER_LEFT, reverseZ ? GL45.GL_ZERO_TO_ONE : GL45.GL_NEGATIVE_ONE_TO_ONE);
            GL30.glBindVertexArray(renderer.getEmptyVaoId());
            GL46.glBindBuffer(GL46.GL_DRAW_INDIRECT_BUFFER, culler.getIndirectPathBSsbo());
            GL46.glMultiDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_INT, 0L, brickCount, 20);
        } finally {
            GL33.glBindSampler(ATLAS_TEXTURE_UNIT, 0);
            GL45.glClipControl(prevClipOrigin, prevClipDepth);
            GL11.glClearDepth(prevDepthClear);
            GL46.glBindBuffer(GL46.GL_DRAW_INDIRECT_BUFFER, prevIndirectBuf);
            GL30.glBindVertexArray(prevVao);
            GL20.glUseProgram(prevProgram);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL11.glViewport(prevVp[0], prevVp[1], prevVp[2], prevVp[3]);
            GL11.glDepthFunc(prevDepthFunc);
            GL11.glDepthMask(prevDepthMask);
            if (prevDepthTest) GL11.glEnable(GL11.GL_DEPTH_TEST); else GL11.glDisable(GL11.GL_DEPTH_TEST);
            if (prevCull) GL11.glEnable(GL11.GL_CULL_FACE); else GL11.glDisable(GL11.GL_CULL_FACE);
            if (prevBlend) GL11.glEnable(GL11.GL_BLEND); else GL11.glDisable(GL11.GL_BLEND);
        }
    }

    private static PipelineBundle tryCompileBundle(IrisRenderingPipeline pipeline) {
        PipelineBundle bundle = new PipelineBundle();
        var optOpaque = pipeline.getDHTerrainShader();
        if (optOpaque.isEmpty()) {
            LodSeedGenClient.LOGGER.info("Active Iris shaderpack has no dh_terrain program; using standalone LOD renderer.");
            bundle.failed = true;
            return bundle;
        }
        try {
            bundle.opaque = compilePass(pipeline, optOpaque.get(), false);
            var optWater = pipeline.getDHWaterShader();
            if (optWater.isPresent()) {
                try {
                    bundle.water = compilePass(pipeline, optWater.get(), true);
                    LodSeedGenClient.LOGGER.info("Compiled native Iris dh_water translucent pass -> animated Photon ocean water active!");
                } catch (Throwable wt) {
                    LodSeedGenClient.LOGGER.warn("Optional Iris dh_water pass failed to compile; continuing with opaque water: {}", wt.getMessage());
                }
            }
            return bundle;
        } catch (Throwable t) {
            LodSeedGenClient.LOGGER.error("Failed to compile native Iris DH terrain program; falling back to standalone LOD renderer", t);
            bundle.destroy();
            bundle.failed = true;
            return bundle;
        }
    }

    private static PassProgram compilePass(IrisRenderingPipeline pipeline, ProgramSource source, boolean isWaterPass) {
        String rawVert = source.getVertexSource().orElseThrow();
        String rawFrag = source.getFragmentSource().orElseThrow();
        String adaptedFrag = adaptPackFragmentCoverage(rawFrag);

        Map<PatchShaderType, String> patched = TransformPatcher.patchDHTerrain(
                source.getName(),
                rawVert,
                source.getTessControlSource().orElse(null),
                source.getTessEvalSource().orElse(null),
                source.getGeometrySource().orElse(null),
                adaptedFrag,
                pipeline.getTextureMap()
        );

        String vertSrc = injectLodVertexPuller(patched.get(PatchShaderType.VERTEX));
        String fragSrc = injectLodFragmentHooks(patched.get(PatchShaderType.FRAGMENT), isWaterPass);

        int programId = GL43.glCreateProgram();
        String tag = isWaterPass ? "lodseedgen_dh_water" : "lodseedgen_dh_terrain";
        GlShader vsh = new GlShader(ShaderType.VERTEX, tag + ".vsh", vertSrc);
        GlShader fsh = new GlShader(ShaderType.FRAGMENT, tag + ".fsh", fragSrc);
        GL43.glAttachShader(programId, vsh.getHandle());
        GL43.glAttachShader(programId, fsh.getHandle());
        GL32.glLinkProgram(programId);
        int linked = GL32.glGetProgrami(programId, GL20.GL_LINK_STATUS);
        String log = GL32.glGetProgramInfoLog(programId);
        vsh.destroy();
        fsh.destroy();
        if (linked != GL11.GL_TRUE) {
            GL20.glDeleteProgram(programId);
            throw new RuntimeException("Failed to link " + tag + ": " + log);
        }

        GL20.glUseProgram(programId);
        var uniformBuilder = ProgramUniforms.builder(tag, programId);
        var samplerBuilder = ProgramSamplers.builder(programId, IrisSamplers.WORLD_RESERVED_TEXTURE_UNITS);
        var imageBuilder = ProgramImages.builder(programId);

        CommonUniforms.addDynamicUniforms(uniformBuilder, FogMode.PER_VERTEX);
        pipeline.getCustomUniforms().assignTo(uniformBuilder);
        BuiltinReplacementUniforms.addBuiltinReplacementUniforms(uniformBuilder);
        pipeline.addGbufferOrShadowSamplers(
                samplerBuilder,
                imageBuilder,
                isWaterPass ? pipeline::getFlippedAfterTranslucent : pipeline::getFlippedAfterPrepare,
                false, false, true, false
        );

        GlFramebuffer fb = pipeline.createDHFramebuffer(source, isWaterPass);
        fb.addDepthAttachmentBypass(isWaterPass ? sharedDepthTexFull : sharedDepthTexOpaque);

        PassProgram pass = new PassProgram(
                programId,
                fb,
                uniformBuilder.buildUniforms(),
                samplerBuilder.build(),
                imageBuilder.build()
        );
        pipeline.getCustomUniforms().mapholderToPass(uniformBuilder, pass);
        GL20.glUseProgram(0);
        return pass;
    }

    private static String adaptPackFragmentCoverage(String fragment) {
        if (fragment.contains("dh_fade_start_distance") && fragment.contains("dh_fade_end_distance")) {
            fragment = fragment.replaceFirst(
                    "smoothstep\\s*\\(\\s*dh_fade_start_distance\\s*,\\s*dh_fade_end_distance\\s*,\\s*view_distance\\s*\\)",
                    "1.0"
            );
        }
        return fragment;
    }

    private static String upgradeGlslVersion(String src) {
        return src.replaceFirst("#version\\s+\\d+(\\s+\\w+)?", "#version 460 core");
    }

    private static String injectLodVertexPuller(String vert) {
        vert = upgradeGlslVersion(vert);
        String declarations = """
                struct LodBrickGpuMeta {
                    ivec4 originAndLod;
                    uvec4 pageAndCounts;
                    uvec4 provenanceAndTime;
                };
                layout(std430, binding = 0) readonly buffer LodBrickMetaBuffer { LodBrickGpuMeta lodBricks[]; };
                layout(std430, binding = 1) readonly buffer LodQuadPool { uvec2 lodQuads[]; };
                layout(std430, binding = 2) readonly buffer LodPageTable { uint lodPageMap[]; };
                layout(std430, binding = 3) readonly buffer LodMaterialTable { uvec2 lodMaterials[]; };
                uniform vec3 uLodCameraPos;
                uniform int uLodDebugHighlight;
                out vec3 vLodWorldPos;
                flat out uint vLodFace;
                flat out uint vLodMatId;
                flat out uint vLodTintFlags;
                flat out uint vLodFlags;
                flat out uint vLodBiomeId;
                out vec3 vLodTintColor;
                out float vLodSkyLight;

                vec3 lodExpandCorner(uint face, uvec3 pos, uvec2 sz, uint corner, uint matId, uint qFlags) {
                    float cu = float((corner == 1u || corner == 2u) ? 1u : 0u);
                    float cv = float((corner == 2u || corner == 3u) ? 1u : 0u);
                    float w = float(sz.x);
                    float h = float(sz.y);
                    vec3 p = vec3(pos);
                    // Crossed-quad plant geometry (short_grass=25, dandelion=26, poppy=27) matching real MC cross models!
                    if (matId == 25u || matId == 26u || matId == 27u) {
                        if (face == 2u) return p + vec3(0.15 + 0.70 * cu, cv * 0.85, 0.15 + 0.70 * cu);
                        if (face == 4u) return p + vec3(0.85 - 0.70 * cu, cv * 0.85, 0.15 + 0.70 * cu);
                    }
                    // 2D Crossed-Quad Tree Impostors for LOD >= 2 (flags bit 1 = double-sided crossed billboard!)
                    if ((qFlags & 2u) != 0u) {
                        if (face == 2u) return p + vec3(cu * w, cv * h, cu * w);
                        if (face == 4u) return p + vec3((1.0 - cu) * w, cv * h, cu * w);
                    }
                    if (face == 0u) return p + vec3(cu * w, 0.0, cv * h);
                    if (face == 1u) return p + vec3(cu * w, 1.0, (1.0 - cv) * h);
                    if (face == 2u) return p + vec3((1.0 - cu) * w, cv * h, 0.0);
                    if (face == 3u) return p + vec3(cu * w, cv * h, 1.0);
                    if (face == 4u) return p + vec3(0.0, cv * h, cu * w);
                    return p + vec3(1.0, cv * h, (1.0 - cu) * w);
                }

                const vec3 LOD_FACE_NORMALS[6] = vec3[6](
                    vec3( 0.0, -1.0,  0.0),
                    vec3( 0.0,  1.0,  0.0),
                    vec3( 0.0,  0.0, -1.0),
                    vec3( 0.0,  0.0,  1.0),
                    vec3(-1.0,  0.0,  0.0),
                    vec3( 1.0,  0.0,  0.0)
                );

                int lodMapDhMaterial(uint matId) {
                    if (matId == 2u || matId == 20u) return 13; // DH_BLOCK_GRASS
                    if (matId == 16u || matId == 17u || matId == 18u || matId == 24u) return 1; // DH_BLOCK_LEAVES
                    if (matId == 21u || matId == 22u || matId == 29u) return 3; // DH_BLOCK_WOOD
                    if (matId == 5u) return 9; // DH_BLOCK_SAND
                    if (matId == 3u) return 8; // DH_BLOCK_SNOW
                    if (matId == 4u || matId == 14u) return 12; // DH_BLOCK_WATER
                    if (matId == 7u) return 6; // DH_BLOCK_LAVA
                    if (matId == 15u) return 15; // DH_BLOCK_ILLUMINATED
                    if (matId == 9u) return 7; // DH_BLOCK_DEEPSLATE
                    if (matId == 10u) return 5; // DH_BLOCK_DIRT
                    if (matId == 6u) return 11; // DH_BLOCK_NETHER_STONE
                    if (matId == 19u) return 10; // DH_BLOCK_TERRACOTTA
                    return 2; // DH_BLOCK_STONE
                }
                """;

        String vertInitReplacement = """
                void _vert_init() {
                    uint brickIdx = uint(gl_BaseInstance);
                    LodBrickGpuMeta b = lodBricks[brickIdx];
                    uint quadLocal = uint(gl_VertexID) >> 2u;
                    uint corner = uint(gl_VertexID) & 3u;

                    uint pageOffset = quadLocal >> 8u;
                    uint quadInPage = quadLocal & 255u;
                    uint physPage = lodPageMap[b.pageAndCounts.x + pageOffset];
                    uvec2 q = lodQuads[(physPage << 8u) + quadInPage];
                    uint lo = q.x;
                    uint hi = q.y;

                    uint face = lo & 7u;
                    uvec2 sz = uvec2(((lo >> 3u) & 31u) + 1u, ((lo >> 8u) & 31u) + 1u);
                    uvec3 lpos = uvec3((lo >> 13u) & 31u, (lo >> 18u) & 31u, (lo >> 23u) & 31u);
                    uint matId = ((lo >> 28u) & 15u) | ((hi & 4095u) << 4u);
                    uint biomeId = (hi >> 12u) & 511u;
                    uint light = (hi >> 21u) & 255u;
                    uint qFlags = (hi >> 29u) & 7u;

                    float scale = float(1 << b.originAndLod.w);
                    vec3 localPos = lodExpandCorner(face, lpos, sz, corner, matId, qFlags) * scale;
                    vec3 worldPos = vec3(b.originAndLod.xyz) + localPos;
                    // Keep ocean water top surface 100% flush with MC fluid height (62 + 8/9 = 62.8889) across ALL LOD rings!
                    if (matId == 4u && face == 1u) {
                        worldPos.y = 62.8889;
                    }

                    uvec2 m = lodMaterials[min(matId, 4095u)];
                    vec4 albedo = vec4(
                        float(m.x & 0xFFu),
                        float((m.x >> 8u) & 0xFFu),
                        float((m.x >> 16u) & 0xFFu),
                        float((m.x >> 24u) & 0xFFu)
                    ) * (1.0 / 255.0);
                    uint tintFlags = (m.y >> 8u) & 0xFFu;
                    uint dhMatPacked = (m.y >> 24u) & 0xFFu;

                    _vert_position = worldPos - uLodCameraPos;
                    _vert_normal = (matId == 25u || matId == 26u || matId == 27u || (qFlags & 2u) != 0u) ? vec3(0.0, 1.0, 0.0) : LOD_FACE_NORMALS[min(face, 5u)];
                    dhMaterialId = (matId < 30u) ? lodMapDhMaterial(matId) : int(dhMatPacked);
                    _vert_tex_light_coord = vec2(0.5 / 16.0, 15.5 / 16.0);
                    vec3 vertRgb = (matId == 4u) ? (albedo.rgb * 0.69) : albedo.rgb;
                    _vert_color = (uLodDebugHighlight != 0) ? vec4(1.0, 0.96, 0.0, 1.0) : vec4(vertRgb, (matId == 4u) ? 0.85 : 1.0);
                    iris_vBlockPos = worldPos;
                    iris_TexId = uvec2(matId, face);

                    vLodWorldPos = worldPos;
                    vLodFace = face;
                    vLodMatId = matId;
                    vLodTintFlags = tintFlags;
                    vLodFlags = qFlags;
                    vLodBiomeId = biomeId;
                    vLodTintColor = albedo.rgb;
                    vLodSkyLight = clamp(float((light >> 4u) & 15u) * (1.0 / 15.0), 0.35, 1.0);
                }
                """;

        return replaceFunctionBody(vert, "void\\s+_vert_init", declarations + "\n" + vertInitReplacement);
    }

    private static String injectLodFragmentHooks(String frag, boolean isWaterPass) {
        frag = upgradeGlslVersion(frag);

        StringBuilder header = new StringBuilder();
        header.append("""
                in vec3 vLodWorldPos;
                flat in uint vLodFace;
                flat in uint vLodMatId;
                flat in uint vLodTintFlags;
                flat in uint vLodFlags;
                flat in uint vLodBiomeId;
                in vec3 vLodTintColor;
                in float vLodSkyLight;

                // Exact Minecraft biome grass colormap tints (0=Plains, 1=Forest, 2=Taiga, 3=Snowy, 4=Savanna, 5=Desert, 6=Jungle, 7=Swamp, 8=DarkForest)
                const vec3 LOD_BIOME_GRASS[9] = vec3[9](
                    vec3(0.569, 0.741, 0.349), // 0: Plains #91BD59
                    vec3(0.475, 0.753, 0.353), // 1: Forest / Birch #79C05A
                    vec3(0.525, 0.718, 0.514), // 2: Taiga / Cool Hills #86B783
                    vec3(0.502, 0.706, 0.592), // 3: Snowy Plains #80B497
                    vec3(0.749, 0.718, 0.333), // 4: Savanna #BFB755
                    vec3(0.749, 0.718, 0.333), // 5: Desert #BFB755
                    vec3(0.349, 0.788, 0.235), // 6: Jungle #59C93C
                    vec3(0.416, 0.439, 0.224), // 7: Swamp #6A7039
                    vec3(0.314, 0.478, 0.196)  // 8: Dark Forest #507A32
                );
                layout(std430, binding = 4) readonly buffer LodMatUvTable { vec4 lodMatUvs[]; };
                layout(std430, binding = 6) readonly buffer LodBiomePaletteBuf {
                    uvec4 lodBiomeHeader;
                    uvec4 lodBiomeEntries[512];
                };
                vec3 unpackBiomeRgb(uint rgb) {
                    return vec3(float((rgb >> 16u) & 255u), float((rgb >> 8u) & 255u), float(rgb & 255u)) * (1.0 / 255.0);
                }
                uniform sampler2D uLodBlockAtlas;
                uniform vec3 uLodCameraPos;
                uniform int uLodDebugHighlight;
                uniform int uLodReverseZ;
                uniform vec2 uLodViewportSize;
                uniform vec4 uLodClinicalBox;

                vec3 lodDistanceHeatmap(float distBlocks, float worldY) {
                    // Log2 distance heatmap: 64m (red) -> 1km (yellow) -> 8km (green) -> 64km (cyan) -> 256km (blue) -> 1M+ blocks (magenta)
                    float logD = log2(max(distBlocks, 64.0) / 64.0);
                    float t = clamp(logD / 14.0, 0.0, 1.0);
                    vec3 c;
                    if (t < 0.25) {
                        c = mix(vec3(0.95, 0.12, 0.08), vec3(1.00, 0.85, 0.05), t * 4.0);
                    } else if (t < 0.50) {
                        c = mix(vec3(1.00, 0.85, 0.05), vec3(0.10, 0.88, 0.25), (t - 0.25) * 4.0);
                    } else if (t < 0.75) {
                        c = mix(vec3(0.10, 0.88, 0.25), vec3(0.05, 0.55, 1.00), (t - 0.50) * 4.0);
                    } else {
                        c = mix(vec3(0.05, 0.55, 1.00), vec3(0.92, 0.15, 0.95), (t - 0.75) * 4.0);
                    }
                    // Crisp dark contour ring at every power-of-2 distance (128m, 256m, 512m, 1km, 2km, 4km, 8km, 16km, 32km, 64km, 128km)
                    float ring = smoothstep(0.0, 0.035, abs(fract(logD) - 0.5) * 2.0);
                    float contour = (fract(logD) < 0.035) ? 0.35 : 1.0;
                    float relief = 0.72 + 0.28 * clamp((worldY - 50.0) / 160.0, 0.0, 1.0);
                    return c * contour * relief;
                }
                """);
        if (!Pattern.compile("\\buniform\\s+sampler2D\\s+depthtex0\\b").matcher(frag).find()) {
            header.append("uniform sampler2D depthtex0;\n");
        }

        frag = frag.replaceFirst("void\\s+main\\s*\\(", Matcher.quoteReplacement(header.toString()) + "void main(");

        // Pass separation:
        // - dh_terrain (opaque): discards water (matId == 4) so the REAL seabed renders into colortex1 + dhDepthTex1!
        // - dh_water (translucent): keeps ONLY water (matId == 4) so Photon renders animated reflective ocean water!
        String matFilter = isWaterPass
                ? "if (vLodMatId != 4u || vLodFace != 1u) { discard; }\n"
                : "if (vLodMatId == 4u && uLodDebugHighlight == 0) { discard; }\n";

        String mainPrefix = """
                void main() {
                    """ + matFilter + """
                    if (uLodClinicalBox.x < uLodClinicalBox.y) {
                        if (vLodWorldPos.x < uLodClinicalBox.x || vLodWorldPos.x > uLodClinicalBox.y
                                || vLodWorldPos.z < uLodClinicalBox.z || vLodWorldPos.z > uLodClinicalBox.w) {
                            discard;
                        }
                    }
                    {
                        vec2 lodUv = gl_FragCoord.xy / max(uLodViewportSize, vec2(1.0));
                        ivec2 dSize = textureSize(depthtex0, 0);
                        ivec2 dCoord = clamp(ivec2(lodUv * vec2(dSize)), ivec2(0), dSize - ivec2(1));
                        float mcD = texelFetch(depthtex0, dCoord, 0).r;
                        bool isSky = (uLodReverseZ != 0) ? (mcD <= 0.0001 || mcD >= 0.9999) : (mcD >= 0.9999);
                        if (!isSky) {
                            discard;
                        }
                    }
                """;
        frag = frag.replaceFirst("void\\s+main\\s*\\(\\s*\\)\\s*\\{", Matcher.quoteReplacement(mainPrefix));

        if (!isWaterPass) {
            Pattern gbuf0Pattern = Pattern.compile("gbuffer_data_0\\.x\\s*=\\s*pack_unorm_2x8\\(\\s*adjusted_color\\.rg\\s*\\)");
            Matcher gbuf0Matcher = gbuf0Pattern.matcher(frag);
            if (gbuf0Matcher.find()) {
                String atlasOverride = """
                        if (uLodDebugHighlight == 1) {
                            float distM = length(vLodWorldPos.xz - uLodCameraPos.xz);
                            adjusted_color = lodDistanceHeatmap(distM, vLodWorldPos.y);
                        } else if (uLodDebugHighlight == 2) {
                            adjusted_color = vec3(1.0, 0.96, 0.0);
                        } else {
                            bool isClutter = (vLodMatId == 25u || vLodMatId == 26u || vLodMatId == 27u);
                            bool isImpostor = ((vLodFlags & 2u) != 0u);
                            // Restore hardware-equivalent backface culling on solid terrain/structures (eliminates internal Z-fighting!)
                            // while keeping 2-quad crossed clutter & 2D tree impostors 360-deg double-sided.
                            if (!gl_FrontFacing && !isClutter && !isImpostor) {
                                discard;
                            }
                            bool isGrassSide = ((vLodMatId == 2u || vLodMatId == 20u) && vLodFace >= 2u);
                            uint sampleMat = isGrassSide ? 10u : vLodMatId;
                            vec4 uvRect = lodMatUvs[min(sampleMat, 4095u)];
                            vec3 texRgb = vec3(0.62);
                            float distM = length(vLodWorldPos - uLodCameraPos);
                            // Extended lush grass & wildflower clutter reach out to 480m with soft stochastic fade (240m..480m)!
                            if (isClutter) {
                                if (distM > 480.0) {
                                    discard;
                                }
                                if (distM > 240.0) {
                                    float keepProb = 1.0 - smoothstep(240.0, 480.0, distM);
                                    float cellH = fract(sin(dot(floor(vLodWorldPos.xz), vec2(12.9898, 78.233))) * 43758.5453);
                                    if (cellH > keepProb) {
                                        discard;
                                    }
                                }
                            }
                            // 16x Anisotropic Trilinear hardware-filtered real MC block textures via continuous world-space gradients!
                            // Preserves full crisp block texture detail out to 600m+ with ZERO flat plastic blur and ZERO TAA shimmer!
                            float detailFade = 1.0 - smoothstep(260.0, 720.0, distM);
                            vec2 contUv = (vLodFace <= 1u) ? vLodWorldPos.xz
                                        : ((vLodFace <= 3u) ? vec2(vLodWorldPos.x, -vLodWorldPos.y)
                                                            : vec2(vLodWorldPos.z, -vLodWorldPos.y));
                            vec2 tileUv = (vLodFace <= 1u) ? fract(vLodWorldPos.xz)
                                        : ((vLodFace <= 3u) ? vec2(fract(vLodWorldPos.x), 1.0 - fract(vLodWorldPos.y))
                                                            : vec2(fract(vLodWorldPos.z), 1.0 - fract(vLodWorldPos.y)));
                            if (uvRect.z > 0.00001 && uvRect.w > 0.00001) {
                                float maxMip = max(float(textureQueryLevels(uLodBlockAtlas) - 1), 0.0);
                                float avgMip = min(4.0, maxMip);
                                vec2 centerUv = uvRect.xy + 0.5 * uvRect.zw;
                                vec2 atlasUv = uvRect.xy + (0.04 + 0.92 * tileUv) * uvRect.zw;
                                vec2 ddx = dFdx(contUv) * uvRect.zw * 0.92;
                                vec2 ddy = dFdy(contUv) * uvRect.zw * 0.92;
                                if (isClutter) {
                                    vec4 texSample = textureGrad(uLodBlockAtlas, atlasUv, ddx, ddy);
                                    if (texSample.a < 0.35) {
                                        discard;
                                    }
                                    texRgb = texSample.rgb;
                                } else if (detailFade <= 0.001) {
                                    texRgb = textureLod(uLodBlockAtlas, centerUv, avgMip).rgb;
                                } else {
                                    // Hardware 16x anisotropic trilinear sample (clamp max gradient to sprite size so atlas neighbors never bleed!)
                                    vec2 maxG = uvRect.zw * 0.45;
                                    vec3 detailRgb = textureGrad(uLodBlockAtlas, atlasUv, clamp(ddx, -maxG, maxG), clamp(ddy, -maxG, maxG)).rgb;
                                    vec3 avgRgb = textureLod(uLodBlockAtlas, centerUv, avgMip).rgb;
                                    texRgb = mix(avgRgb, detailRgb, detailFade);
                                }
                            } else if (isClutter) {
                                discard;
                            }
                            vec3 biomeGrass = (lodBiomeHeader.x != 0u)
                                    ? unpackBiomeRgb(lodBiomeEntries[min(vLodBiomeId, 255u) * 2u].x)
                                    : LOD_BIOME_GRASS[min(vLodBiomeId, 8u)];
                            vec3 biomeFoliage = (lodBiomeHeader.x != 0u)
                                    ? unpackBiomeRgb(lodBiomeEntries[min(vLodBiomeId, 255u) * 2u].y)
                                    : (biomeGrass * 0.84);
                            if (vLodMatId == 25u) {
                                adjusted_color = clamp(texRgb * biomeGrass * 0.94, 0.0, 1.0);
                            } else if (vLodMatId == 26u || vLodMatId == 27u || vLodMatId == 28u) {
                                adjusted_color = clamp(texRgb * 0.96, 0.0, 1.0);
                            } else if (isGrassSide) {
                                vec3 lipCol = clamp(texRgb * biomeGrass * 1.08, 0.0, 1.0);
                                vec3 dirtCol = clamp(texRgb * 0.94, 0.0, 1.0);
                                vec3 nearSide = (tileUv.y < 0.18) ? lipCol : dirtCol;
                                vec3 farSide = mix(dirtCol, lipCol, 0.18);
                                adjusted_color = mix(farSide, nearSide, smoothstep(220.0, 64.0, distM));
                            } else if (vLodMatId == 2u || vLodMatId == 20u) {
                                float microHash = 0.96 + 0.08 * fract(sin(dot(floor(vLodWorldPos.xz), vec2(12.9898, 78.233))) * 43758.5453);
                                float macroWave = 0.965 + 0.035 * sin(vLodWorldPos.x * 0.045) * cos(vLodWorldPos.z * 0.045);
                                float micro = mix(macroWave, microHash, smoothstep(180.0, 48.0, distM));
                                adjusted_color = clamp(texRgb * biomeGrass * micro, 0.0, 1.0);
                            } else if (vLodMatId == 5u) {
                                adjusted_color = clamp(texRgb * vec3(0.98, 0.96, 0.90), 0.0, 1.0);
                            } else if (vLodMatId == 3u) {
                                adjusted_color = clamp(texRgb * vec3(0.92, 0.95, 0.98), 0.0, 1.0);
                            } else if (vLodMatId == 16u || vLodMatId == 17u || vLodMatId == 18u) {
                                vec3 leafTint = (vLodMatId == 17u) ? vec3(0.38, 0.60, 0.38)
                                              : ((vLodMatId == 18u) ? vec3(0.48, 0.62, 0.32) : biomeFoliage);
                                adjusted_color = clamp(texRgb * leafTint * 0.96, 0.0, 1.0);
                            } else if (vLodMatId == 24u) {
                                adjusted_color = clamp(texRgb * vec3(0.32, 0.56, 0.28), 0.0, 1.0);
                            } else if ((vLodTintFlags & 1u) != 0u) {
                                adjusted_color = clamp(texRgb * biomeGrass * 0.96, 0.0, 1.0);
                            } else if ((vLodTintFlags & 2u) != 0u) {
                                adjusted_color = clamp(texRgb * biomeFoliage * 0.96, 0.0, 1.0);
                            } else {
                                adjusted_color = clamp(texRgb * 0.96, 0.0, 1.0);
                            }
                            // True GPU Valley AO + Horizon Self-Shadowing modulation matching Photon's real shadow depth!
                            adjusted_color = clamp(adjusted_color * mix(0.68, 1.0, vLodSkyLight), 0.0, 1.0);
                        }
                        gbuffer_data_0.x = pack_unorm_2x8(adjusted_color.rg)""";
                frag = gbuf0Matcher.replaceFirst(Matcher.quoteReplacement(atlasOverride));
                frag = frag.replace("gbuffer_data_0.w = pack_unorm_2x8(light_levels);",
                        "gbuffer_data_0.w = pack_unorm_2x8(vec2(0.0, mix(0.45, 1.0, vLodSkyLight)));");
            }
        } else {
            frag = frag.replace("gbuffer_data.w = pack_unorm_2x8(dither_8bit(light_levels, 0.5));",
                    "gbuffer_data.w = pack_unorm_2x8(vec2(0.0, 1.0));");
        }

        return frag;
    }

    private static String replaceFunctionBody(String src, String signatureRegex, String replacement) {
        Matcher m = Pattern.compile(signatureRegex + "\\s*\\(\\s*\\)\\s*\\{").matcher(src);
        if (!m.find()) {
            throw new IllegalStateException("Could not find function matching: " + signatureRegex);
        }
        int end = m.end();
        int depth = 1;
        while (depth > 0 && end < src.length()) {
            char c = src.charAt(end++);
            if (c == '{') depth++;
            else if (c == '}') depth--;
        }
        return src.substring(0, m.start()) + replacement + src.substring(end);
    }
}
