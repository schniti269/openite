package dev.schniti.lodseedgen.mixin;

import dev.schniti.lodseedgen.render.IrisDhPipelineBridge;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks IrisRenderingPipeline.beginTranslucents() right after copyPreTranslucentDepth() and
 * immediately before deferredRenderer.renderAll() so our LOD geometry writes directly into
 * the active shaderpack's G-Buffer + dhDepthTex and receives full deferred PBR lighting,
 * shadows, cloud shadows, water reflections, atmospheric scattering, and volumetric clouds.
 */
@Mixin(value = IrisRenderingPipeline.class, remap = false)
public final class IrisPipelineLodMixin {
    @Inject(
            method = "beginTranslucents",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/pipeline/CompositeRenderer;renderAll()V"
            )
    )
    private void lodseedgen$renderLodIntoDeferredGbuffer(CallbackInfo ci) {
        IrisDhPipelineBridge.renderOpaqueIntoIris((IrisRenderingPipeline) (Object) this);
    }

    @Inject(method = "finalizeLevelRendering", at = @At("HEAD"))
    private void lodseedgen$renderLodWaterBeforeComposite(CallbackInfo ci) {
        IrisDhPipelineBridge.renderWaterIntoIris((IrisRenderingPipeline) (Object) this);
    }

    @Inject(method = "destroy", at = @At("HEAD"))
    private void lodseedgen$onPipelineDestroy(CallbackInfo ci) {
        IrisDhPipelineBridge.destroyPipeline((IrisRenderingPipeline) (Object) this);
    }
}
