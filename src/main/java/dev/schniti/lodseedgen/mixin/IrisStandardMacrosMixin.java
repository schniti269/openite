package dev.schniti.lodseedgen.mixin;

import com.google.common.collect.ImmutableList;
import net.irisshaders.iris.gl.shader.StandardMacros;
import net.irisshaders.iris.helpers.StringPair;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Injects DISTANT_HORIZONS into Iris's shader environment defines so shaderpacks (Photon,
 * Complementary, Bliss, etc.) compile their native LOD G-buffer shaders, atmospheric
 * scattering, volumetric cloud occlusion, and automatically disable vanilla border fog.
 */
@Mixin(value = StandardMacros.class, remap = false)
public final class IrisStandardMacrosMixin {
    @Inject(method = "createStandardEnvironmentDefines", at = @At("RETURN"), cancellable = true)
    private static void lodseedgen$addDistantHorizonsMacro(CallbackInfoReturnable<ImmutableList<StringPair>> cir) {
        ImmutableList<StringPair> original = cir.getReturnValue();
        if (original == null) {
            return;
        }
        for (StringPair pair : original) {
            if ("DISTANT_HORIZONS".equals(pair.key())) {
                return;
            }
        }
        ImmutableList.Builder<StringPair> builder = ImmutableList.builder();
        builder.addAll(original);
        builder.add(new StringPair("DISTANT_HORIZONS", ""));
        cir.setReturnValue(builder.build());
    }
}
