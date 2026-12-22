package dev.schniti.lodseedgen.render;

import com.mojang.blaze3d.opengl.GlTexture;
import dev.schniti.lodseedgen.LodSeedGenClient;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Reflection-safe bridge to Iris Shaders (IrisApi + IrisRenderingPipeline.renderTargets).
 * Provides Iris's REAL terrain depthtex0 so LODs never clip through trees/blocks when shaders are active.
 */
public final class IrisCompatBridge {
    private boolean irisPresent;
    private Object irisApiInstance;
    private Method isShaderPackInUseMethod;
    private Method getPipelineManagerMethod;
    private Method getPipelineNullableMethod;
    private Field renderTargetsField;
    private Method getDepthTextureMethod;
    private boolean loggedIrisDepth = false;

    public void init() {
        try {
            Class<?> apiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            Method getInstance = apiClass.getMethod("getInstance");
            irisApiInstance = getInstance.invoke(null);
            isShaderPackInUseMethod = apiClass.getMethod("isShaderPackInUse");
            irisPresent = true;

            try {
                Class<?> irisClass = Class.forName("net.irisshaders.iris.Iris");
                getPipelineManagerMethod = irisClass.getMethod("getPipelineManager");
                Class<?> pmClass = Class.forName("net.irisshaders.iris.pipeline.PipelineManager");
                getPipelineNullableMethod = pmClass.getMethod("getPipelineNullable");
                Class<?> irpClass = Class.forName("net.irisshaders.iris.pipeline.IrisRenderingPipeline");
                renderTargetsField = irpClass.getDeclaredField("renderTargets");
                renderTargetsField.setAccessible(true);
                Class<?> rtClass = Class.forName("net.irisshaders.iris.targets.RenderTargets");
                getDepthTextureMethod = rtClass.getMethod("getDepthTextureNoHand");
            } catch (ReflectiveOperationException e) {
                LodSeedGenClient.LOGGER.warn("Could not bind Iris RenderTargets.getDepthTexture via reflection", e);
            }

            LodSeedGenClient.LOGGER.info("Detected Iris Shaders API; Path B (IRIS_INDIRECT) & depthtex0 bridge armed.");
        } catch (ReflectiveOperationException e) {
            irisPresent = false;
            LodSeedGenClient.LOGGER.info("Iris Shaders not detected; running standalone Path A/B selection.");
        }
    }

    public boolean isIrisPresent() {
        return irisPresent;
    }

    public boolean isShaderPackInUse() {
        if (!irisPresent || irisApiInstance == null || isShaderPackInUseMethod == null) {
            return false;
        }
        try {
            Object result = isShaderPackInUseMethod.invoke(irisApiInstance);
            return Boolean.TRUE.equals(result);
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /**
     * Returns Iris's real terrain depthtex0 OpenGL texture ID when a shaderpack is active,
     * falling back to Minecraft's main depth texture when shaders are off.
     */
    public int getActiveTerrainDepthGlId(int fallbackMcDepthGlId) {
        if (!isShaderPackInUse() || getPipelineManagerMethod == null || renderTargetsField == null || getDepthTextureMethod == null) {
            return fallbackMcDepthGlId;
        }
        try {
            Object pm = getPipelineManagerMethod.invoke(null);
            Object pipeline = pm != null ? getPipelineNullableMethod.invoke(pm) : null;
            if (pipeline != null && renderTargetsField.getDeclaringClass().isInstance(pipeline)) {
                Object rts = renderTargetsField.get(pipeline);
                if (rts != null) {
                    Object gpuTex = getDepthTextureMethod.invoke(rts);
                    if (gpuTex instanceof GlTexture glTex) {
                        int id = glTex.glId();
                        if (!loggedIrisDepth) {
                            loggedIrisDepth = true;
                            LodSeedGenClient.LOGGER.info("Bound Iris preserved terrain depthtexNoHand glId={} (fallbackMcDepth={})", id, fallbackMcDepthGlId);
                        }
                        return id;
                    }
                }
            }
        } catch (ReflectiveOperationException ignored) {
            // Fall back cleanly
        }
        return fallbackMcDepthGlId;
    }

    /**
     * Computes extended far-plane distance for Iris volumetric cloud shaders (dhFarPlane).
     */
    public static float computeDhFarPlane(int rMaxChunks) {
        return rMaxChunks * 16.0f * 1.5f;
    }

    /**
     * Computes safe near plane for LOD projection maximizing 24-bit/32-bit depth precision.
     */
    public static float computeLodNearPlane(int rSimChunks) {
        return Math.max(16.0f, rSimChunks * 0.5f * 16.0f);
    }

    /**
     * Converts a Reverse-Z column-major 4x4 projection matrix (depth [1..0]) to standard
     * OpenGL NDC depth [-1..1] by transforming row 2: row2 = row2 * -2.0 + row3.
     */
    public static float[] convertReverseZToStandardGl(float[] colMajorMat4) {
        float[] out = colMajorMat4.clone();
        for (int col = 0; col < 4; col++) {
            int row2Idx = col * 4 + 2;
            int row3Idx = col * 4 + 3;
            out[row2Idx] = out[row2Idx] * -2.0f + out[row3Idx];
        }
        return out;
    }
}
