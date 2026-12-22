package dev.schniti.lodseedgen.mixin;

import dev.schniti.lodseedgen.LodSeedGenClient;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks GameRenderer.renderLevel at RETURN — after BOTH vanilla sky/fog AND Iris's
 * finalizeLevelRendering() composite pass, and right before the 2D HUD — so distant
 * LOD terrain is never overwritten by vanilla sky or Iris final.fsh.
 */
@Mixin(GameRenderer.class)
public final class GameRendererLodMixin {
    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void lodseedgen$renderLodAfterLevel(DeltaTracker deltaTracker, CallbackInfo ci) {
        LodSeedGenClient.onAfterLevelRender();
    }
}
