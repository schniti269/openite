package dev.schniti.lodseedgen.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Unified 5-slider user configuration contract replacing multi-mod LOD setups.
 * Defaults are tuned for an 8 GB VRAM GPU (e.g., RTX 4070 Laptop GPU).
 */
public final class LodEngineConfig {
    /** Master toggle for GPU LOD generation and rendering. */
    public boolean enabled = true;

    /** Disables Minecraft's render-distance blur/fog wall while keeping underwater/lava/blindness fog. */
    public boolean disableVanillaFog = true;

    /** Zone 1: Synced to vanilla Minecraft render distance (chunks). */
    public int rSimChunks = 16;

    /** Zone 2: Full 1x1x1 Nvidium hybrid plateau radius (chunks). 64 for 8 GB VRAM, 96+ for 12 GB+. */
    public int rFullChunks = 64;

    /** Zone 4: Maximum GPU SeedGen horizon radius (chunks). Up to 65,536 chunks (1,048,576 blocks = 1M blocks)! */
    public int rMaxChunks = 65536;

    /** Single LOD curve sharpness parameter k in [0.6, 2.0]. Lower = flatter/higher quality. */
    public float lodCurveSharpness = 1.10f;

    /** Screen-space 4x4 Bayer dither blend band width (chunks) across zone/LOD boundaries. */
    public int ditherBlendChunks = 8;

    /** Hard VRAM cap for this mod's GPU pools (MB). Keeps 8 GB GPUs safely under WDDM paging. */
    public int vramBudgetMb = 2200;

    /** Enable Tier 2 async multi-core CPU structure rasterization (villages, mansions, modded structures). */
    public boolean enableStructures = true;

    /** Optional manual seed override for multiplayer servers that do not expose the world seed. */
    public Long manualMultiplayerSeed = null;

    /** Incremented whenever curve/structure settings change to refresh non-player-modified bricks. */
    public int generationEpoch = 1;

    /** Zone 3 outer radius in chunks: min(rMax, 3 * rFull). */
    public int rMidChunks() {
        return Math.min(rMaxChunks, rFullChunks * 3);
    }

    /** Clamps all 5 user sliders and VRAM budget into safe operating ranges. */
    public void validate() {
        rSimChunks = clamp(rSimChunks, 2, 64);
        rFullChunks = clamp(rFullChunks, Math.max(rSimChunks + 8, 32), 160);
        rMaxChunks = clamp(rMaxChunks, Math.max(rFullChunks + 32, 256), 65536);
        lodCurveSharpness = Math.max(0.6f, Math.min(2.0f, lodCurveSharpness));
        ditherBlendChunks = clamp(ditherBlendChunks, 0, 24);
        vramBudgetMb = clamp(vramBudgetMb, 512, 8192);
        if (generationEpoch < 1) {
            generationEpoch = 1;
        }
    }

    /** Returns recommended defaults scaled to detected GPU dedicated VRAM (MB). */
    public static LodEngineConfig forVramMb(long totalVramMb) {
        LodEngineConfig cfg = new LodEngineConfig();
        if (totalVramMb >= 11_500) {
            cfg.rFullChunks = 96;
            cfg.rMaxChunks = 16384;
            cfg.lodCurveSharpness = 0.95f;
            cfg.vramBudgetMb = 4096;
        } else if (totalVramMb >= 7_500) {
            // RTX 4070 Laptop GPU (8 GB) contract
            cfg.rFullChunks = 64;
            cfg.rMaxChunks = 8192;
            cfg.lodCurveSharpness = 1.05f;
            cfg.vramBudgetMb = 2200;
        } else {
            cfg.rFullChunks = 48;
            cfg.rMaxChunks = 4096;
            cfg.lodCurveSharpness = 1.25f;
            cfg.vramBudgetMb = 1200;
        }
        cfg.validate();
        return cfg;
    }

    public static LodEngineConfig load(Path file) {
        LodEngineConfig cfg = new LodEngineConfig();
        if (!Files.exists(file)) {
            return cfg;
        }
        Properties props = new Properties();
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(reader);
            cfg.enabled = Boolean.parseBoolean(props.getProperty("enabled", String.valueOf(cfg.enabled)));
            cfg.disableVanillaFog = Boolean.parseBoolean(props.getProperty("disableVanillaFog", String.valueOf(cfg.disableVanillaFog)));
            cfg.rSimChunks = parseInt(props, "rSimChunks", cfg.rSimChunks);
            cfg.rFullChunks = parseInt(props, "rFullChunks", cfg.rFullChunks);
            cfg.rMaxChunks = parseInt(props, "rMaxChunks", cfg.rMaxChunks);
            cfg.lodCurveSharpness = parseFloat(props, "lodCurveSharpness", cfg.lodCurveSharpness);
            cfg.ditherBlendChunks = parseInt(props, "ditherBlendChunks", cfg.ditherBlendChunks);
            cfg.vramBudgetMb = parseInt(props, "vramBudgetMb", cfg.vramBudgetMb);
            cfg.enableStructures = Boolean.parseBoolean(props.getProperty("enableStructures", String.valueOf(cfg.enableStructures)));
            cfg.generationEpoch = parseInt(props, "generationEpoch", cfg.generationEpoch);
            String manualSeed = props.getProperty("manualMultiplayerSeed", "").trim();
            if (!manualSeed.isEmpty()) {
                cfg.manualMultiplayerSeed = Long.parseLong(manualSeed);
            }
        } catch (IOException | RuntimeException ignored) {
            // Fall back to safe defaults if config file is corrupted
        }
        cfg.validate();
        return cfg;
    }

    public void save(Path file) throws IOException {
        validate();
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        Properties props = new Properties();
        props.setProperty("enabled", String.valueOf(enabled));
        props.setProperty("disableVanillaFog", String.valueOf(disableVanillaFog));
        props.setProperty("rSimChunks", String.valueOf(rSimChunks));
        props.setProperty("rFullChunks", String.valueOf(rFullChunks));
        props.setProperty("rMaxChunks", String.valueOf(rMaxChunks));
        props.setProperty("lodCurveSharpness", String.valueOf(lodCurveSharpness));
        props.setProperty("ditherBlendChunks", String.valueOf(ditherBlendChunks));
        props.setProperty("vramBudgetMb", String.valueOf(vramBudgetMb));
        props.setProperty("enableStructures", String.valueOf(enableStructures));
        props.setProperty("generationEpoch", String.valueOf(generationEpoch));
        if (manualMultiplayerSeed != null) {
            props.setProperty("manualMultiplayerSeed", String.valueOf(manualMultiplayerSeed));
        }
        try (var writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            props.store(writer, "nvidium-lod-seedgen unified 5-slider configuration");
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int parseInt(Properties props, String key, int fallback) {
        String raw = props.getProperty(key);
        return raw == null ? fallback : Integer.parseInt(raw.trim());
    }

    private static float parseFloat(Properties props, String key, float fallback) {
        String raw = props.getProperty(key);
        return raw == null ? fallback : Float.parseFloat(raw.trim());
    }
}
