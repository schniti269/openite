package dev.schniti.lodseedgen.mixin;

import dev.schniti.lodseedgen.LodSeedGenClient;
import dev.schniti.lodseedgen.config.LodEngineConfig;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.environment.AtmosphericFogEnvironment;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Removes Minecraft's render-distance blur/fog wall when the LOD engine is active,
 * while leaving underwater, lava, blindness, darkness, and powdered snow fog completely untouched.
 */
@Mixin(AtmosphericFogEnvironment.class)
public final class AtmosphericFogMixin {
    @Inject(method = "setupFog", at = @At("RETURN"))
    private void lodseedgen$disableDistanceFog(
            FogData fogData, Camera camera, ClientLevel level, float renderDistance, DeltaTracker deltaTracker, CallbackInfo ci) {
        LodEngineConfig cfg = LodSeedGenClient.getConfig();
        if (cfg != null && cfg.enabled && cfg.disableVanillaFog) {
            fogData.renderDistanceStart = 1_000_000.0f;
            fogData.renderDistanceEnd = 1_000_000.0f;
            fogData.environmentalStart = 1_000_000.0f;
            fogData.environmentalEnd = 1_000_000.0f;
        }
    }
}
