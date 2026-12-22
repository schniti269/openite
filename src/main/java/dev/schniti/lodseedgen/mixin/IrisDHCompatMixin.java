package dev.schniti.lodseedgen.mixin;

import dev.schniti.lodseedgen.render.IrisDhPipelineBridge;
import net.irisshaders.iris.compat.dh.DHCompat;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Feeds our GPU LOD renderer's depth texture, projection matrix, and near/far planes into
 * Iris 1.11.4's DHCompat uniforms (dhDepthTex0/1, dhProjection, dhNearPlane, dhFarPlane).
 */
@Mixin(value = DHCompat.class, remap = false)
public abstract class IrisDHCompatMixin {
    @Shadow
    static Matrix4f getProjection(float near, float far) {
        throw new AssertionError();
    }

    @Inject(method = "hasRenderingEnabled", at = @At("HEAD"), cancellable = true)
    private static void lodseedgen$hasRenderingEnabled(CallbackInfoReturnable<Boolean> cir) {
        if (IrisDhPipelineBridge.isActive()) {
            cir.setReturnValue(true);
        }
    }

    @Inject(method = "getNearPlane", at = @At("HEAD"), cancellable = true)
    private static void lodseedgen$getNearPlane(CallbackInfoReturnable<Float> cir) {
        if (IrisDhPipelineBridge.isActive()) {
            cir.setReturnValue(IrisDhPipelineBridge.getNearPlane());
        }
    }

    @Inject(method = "getFarPlane", at = @At("HEAD"), cancellable = true)
    private static void lodseedgen$getFarPlane(CallbackInfoReturnable<Float> cir) {
        if (IrisDhPipelineBridge.isActive()) {
            cir.setReturnValue(IrisDhPipelineBridge.getFarPlane());
        }
    }

    @Inject(method = "getRenderDistance", at = @At("HEAD"), cancellable = true)
    private static void lodseedgen$getRenderDistance(CallbackInfoReturnable<Integer> cir) {
        if (IrisDhPipelineBridge.isActive()) {
            cir.setReturnValue(IrisDhPipelineBridge.getRenderDistance());
        }
    }

    @Inject(method = "getProjection()Lorg/joml/Matrix4f;", at = @At("HEAD"), cancellable = true)
    private static void lodseedgen$getProjection(CallbackInfoReturnable<Matrix4f> cir) {
        if (IrisDhPipelineBridge.isActive()) {
            cir.setReturnValue(getProjection(IrisDhPipelineBridge.getNearPlane(), IrisDhPipelineBridge.getFarPlane()));
        }
    }

    @Inject(method = "getDepthTex", at = @At("HEAD"), cancellable = true)
    private void lodseedgen$getDepthTex(CallbackInfoReturnable<Integer> cir) {
        int tex = IrisDhPipelineBridge.getDepthTexFullGlId();
        if (tex != 0) {
            cir.setReturnValue(tex);
        }
    }

    @Inject(method = "getDepthTexNoTranslucent", at = @At("HEAD"), cancellable = true)
    private void lodseedgen$getDepthTexNoTranslucent(CallbackInfoReturnable<Integer> cir) {
        int tex = IrisDhPipelineBridge.getDepthTexOpaqueGlId();
        if (tex != 0) {
            cir.setReturnValue(tex);
        }
    }
}
