package dev.schniti.lodseedgen.ui;

import dev.schniti.lodseedgen.LodSeedGenClient;
import dev.schniti.lodseedgen.config.LodEngineConfig;
import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.StorageEventHandler;
import net.caffeinemc.mods.sodium.api.config.option.ControlValueFormatter;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Native Sodium 0.9.2+mc26.2 Video Settings integration (sodium:config_api_user).
 * Exposes LOD SeedGen directly inside Options -> Video Settings alongside Sodium and Iris.
 */
public final class SodiumConfigIntegration implements ConfigEntryPoint {
    private static final Path CONFIG_PATH = Path.of("config", "lodseedgen.properties");

    @Override
    public void registerConfigLate(ConfigBuilder builder) {
        StorageEventHandler saveHandler = () -> {
            LodEngineConfig cfg = LodSeedGenClient.getConfig();
            if (cfg != null) {
                cfg.generationEpoch++;
                cfg.validate();
                try {
                    cfg.save(CONFIG_PATH);
                } catch (IOException e) {
                    LodSeedGenClient.LOGGER.warn("Failed to save lodseedgen config from Sodium Video Settings", e);
                }
            }
        };

        var mainGroup = builder.createOptionGroup()
                .setName(Component.literal("LOD Engine & Horizon"))
                .addOption(builder.createBooleanOption(id("enabled"))
                        .setName(Component.literal("Enable LOD Engine"))
                        .setTooltip(Component.literal("Master toggle for GPU LOD terrain generation and rendering."))
                        .setDefaultValue(true)
                        .setBinding(v -> LodSeedGenClient.getConfig().enabled = v,
                                () -> LodSeedGenClient.getConfig().enabled)
                        .setStorageHandler(saveHandler))
                .addOption(builder.createBooleanOption(id("disable_vanilla_fog"))
                        .setName(Component.literal("Disable Vanilla Distance Fog"))
                        .setTooltip(Component.literal("Removes Minecraft's render-distance blur wall while keeping underwater/lava/blindness fog."))
                        .setDefaultValue(true)
                        .setBinding(v -> LodSeedGenClient.getConfig().disableVanillaFog = v,
                                () -> LodSeedGenClient.getConfig().disableVanillaFog)
                        .setStorageHandler(saveHandler))
                .addOption(builder.createIntegerOption(id("r_full_chunks"))
                        .setName(Component.literal("Zone 2 Full-Res Plateau (R_full)"))
                        .setTooltip(Component.literal("Radius in chunks for full-resolution Nvidium hybrid plateau (64c recommended for 8 GB VRAM)."))
                        .setRange(32, 160, 8)
                        .setDefaultValue(64)
                        .setValueFormatter(v -> Component.literal(v + " chunks"))
                        .setBinding(v -> LodSeedGenClient.getConfig().rFullChunks = v,
                                () -> LodSeedGenClient.getConfig().rFullChunks)
                        .setStorageHandler(saveHandler))
                .addOption(builder.createIntegerOption(id("r_max_chunks"))
                        .setName(Component.literal("Total LOD Horizon (R_max)"))
                        .setTooltip(Component.literal("Maximum GPU SeedGen horizon distance in chunks (up to 2,048 chunks)."))
                        .setRange(256, 2048, 64)
                        .setDefaultValue(1024)
                        .setValueFormatter(v -> Component.literal(v + " chunks"))
                        .setBinding(v -> LodSeedGenClient.getConfig().rMaxChunks = v,
                                () -> LodSeedGenClient.getConfig().rMaxChunks)
                        .setStorageHandler(saveHandler))
                .addOption(builder.createIntegerOption(id("lod_curve_sharpness"))
                        .setName(Component.literal("LOD Curve Sharpness (k)"))
                        .setTooltip(Component.literal("Lower = higher distant detail; higher = faster/less VRAM (default 1.10)."))
                        .setRange(60, 200, 5)
                        .setDefaultValue(110)
                        .setValueFormatter(v -> Component.literal(String.format("%.2f", v / 100.0)))
                        .setBinding(v -> LodSeedGenClient.getConfig().lodCurveSharpness = v / 100.0f,
                                () -> Math.round(LodSeedGenClient.getConfig().lodCurveSharpness * 100.0f))
                        .setStorageHandler(saveHandler))
                .addOption(builder.createIntegerOption(id("dither_blend_chunks"))
                        .setName(Component.literal("Bayer Dither Blend (W)"))
                        .setTooltip(Component.literal("Width in chunks for 4x4 Bayer screen-space crossfade between vanilla and LOD terrain."))
                        .setRange(0, 24, 2)
                        .setDefaultValue(8)
                        .setValueFormatter(v -> Component.literal(v == 0 ? "Off" : (v + " chunks")))
                        .setBinding(v -> LodSeedGenClient.getConfig().ditherBlendChunks = v,
                                () -> LodSeedGenClient.getConfig().ditherBlendChunks)
                        .setStorageHandler(saveHandler));

        var debugGroup = builder.createOptionGroup()
                .setName(Component.literal("Diagnostics & Features"))
                .addOption(builder.createBooleanOption(id("enable_structures"))
                        .setName(Component.literal("Tier 2 Structures"))
                        .setTooltip(Component.literal("Enable async CPU structure rasterization for distant landmarks."))
                        .setDefaultValue(true)
                        .setBinding(v -> LodSeedGenClient.getConfig().enableStructures = v,
                                () -> LodSeedGenClient.getConfig().enableStructures)
                        .setStorageHandler(saveHandler))
                .addOption(builder.createBooleanOption(id("debug_hud"))
                        .setName(Component.literal("Show LOD Debug HUD"))
                        .setTooltip(Component.literal("Displays backend mode, brick count, and VRAM usage (also toggleable via F8)."))
                        .setDefaultValue(true)
                        .setBinding(LodSeedGenClient::setShowHud, LodSeedGenClient::isShowHud)
                        .setStorageHandler(saveHandler))
                .addOption(builder.createBooleanOption(id("yellow_debug"))
                        .setName(Component.literal("Yellow LOD Debug Highlight"))
                        .setTooltip(Component.literal("Renders all LOD terrain in bright neon yellow to verify coverage (also toggleable via P)."))
                        .setDefaultValue(false)
                        .setBinding(LodSeedGenClient::setDebugHighlight, LodSeedGenClient::isDebugHighlight)
                        .setStorageHandler(saveHandler));

        var page = builder.createOptionPage()
                .setName(Component.literal("LOD SeedGen"))
                .addOptionGroup(mainGroup)
                .addOptionGroup(debugGroup);

        builder.registerOwnModOptions()
                .setName("LOD SeedGen")
                .addPage(page);
    }

    private static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(LodSeedGenClient.MOD_ID, path);
    }
}
