package dev.schniti.lodseedgen.ui;

import dev.schniti.lodseedgen.LodSeedGenClient;
import dev.schniti.lodseedgen.config.LodEngineConfig;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Unified 5-slider in-game configuration screen for nvidium-lod-seedgen.
 * Zero external UI library dependency required (works standalone in any Fabric 26.2 profile).
 */
public final class LodConfigScreen extends Screen {
    private final Screen parent;
    private final LodEngineConfig config;

    public LodConfigScreen(Screen parent) {
        super(Component.literal("Nvidium-Style LOD SeedGen"));
        this.parent = parent;
        this.config = LodSeedGenClient.getConfig();
    }

    @Override
    protected void init() {
        int centerX = this.width / 2;
        int w = 260;
        int x = centerX - w / 2;
        int y = 44;
        int step = 26;

        // 1. Real Sim Radius (R_sim)
        addRenderableWidget(new IntSlider(x, y, w, 20, config.rSimChunks, 2, 64,
                v -> Component.literal("Zone 1 Real Sim (R_sim): " + v + " chunks"),
                v -> config.rSimChunks = v));
        y += step;

        // 2. Full-Res Nvidium Plateau (R_full)
        addRenderableWidget(new IntSlider(x, y, w, 20, config.rFullChunks, 32, 160,
                v -> Component.literal("Zone 2 Nvidium Full-Res (R_full): " + v + " chunks"),
                v -> config.rFullChunks = v));
        y += step;

        // 3. Total Horizon (R_max)
        addRenderableWidget(new IntSlider(x, y, w, 20, config.rMaxChunks, 256, 2048,
                v -> Component.literal("Zone 4 Total Horizon (R_max): " + v + " chunks"),
                v -> config.rMaxChunks = v));
        y += step;

        // 4. LOD Curve Sharpness (k)
        addRenderableWidget(new FloatSlider(x, y, w, 20, config.lodCurveSharpness, 0.60f, 2.00f,
                v -> Component.literal(String.format("LOD Curve Sharpness (k): %.2f", v)),
                v -> config.lodCurveSharpness = v));
        y += step;

        // 5. Bayer Dither Blend Width (W)
        addRenderableWidget(new IntSlider(x, y, w, 20, config.ditherBlendChunks, 0, 24,
                v -> Component.literal("Bayer Dither Blend (W): " + v + " chunks"),
                v -> config.ditherBlendChunks = v));
        y += step;

        // Tier 2 Structures toggle
        addRenderableWidget(Button.builder(
                Component.literal("Tier 2 Structures: " + (config.enableStructures ? "ON" : "OFF")),
                btn -> {
                    config.enableStructures = !config.enableStructures;
                    btn.setMessage(Component.literal("Tier 2 Structures: " + (config.enableStructures ? "ON" : "OFF")));
                }).bounds(x, y, w, 20).build());
        y += step + 8;

        // Save & Close
        addRenderableWidget(Button.builder(Component.literal("Save & Apply"), btn -> {
            config.generationEpoch++;
            config.validate();
            try {
                config.save(Path.of("config", "lodseedgen.properties"));
            } catch (IOException e) {
                LodSeedGenClient.LOGGER.warn("Failed to save config/lodseedgen.properties", e);
            }
            onClose();
        }).bounds(x, y, w, 20).build());
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        graphics.centeredText(this.font, this.title, this.width / 2, 16, 0xFFFFFFFF);
        graphics.centeredText(this.font,
                Component.literal(String.format("VRAM Budget: %d MB | R_mid: %d chunks | %s",
                        config.vramBudgetMb,
                        config.rMidChunks(),
                        LodSeedGenClient.isMeshShadersSupported() ? "NV_MESH Ready" : "INDIRECT Mode")),
                this.width / 2, 28, 0xFFAAAAAA);
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) {
            this.minecraft.gui.setScreen(parent);
        }
    }

    private static final class IntSlider extends AbstractSliderButton {
        private final int min;
        private final int max;
        private final Function<Integer, Component> label;
        private final Consumer<Integer> setter;

        IntSlider(int x, int y, int w, int h, int current, int min, int max,
                  Function<Integer, Component> label, Consumer<Integer> setter) {
            super(x, y, w, h, label.apply(current), (double) (current - min) / Math.max(1, max - min));
            this.min = min;
            this.max = max;
            this.label = label;
            this.setter = setter;
        }

        private int currentValue() {
            return min + (int) Math.round(this.value * (max - min));
        }

        @Override
        protected void updateMessage() {
            setMessage(label.apply(currentValue()));
        }

        @Override
        protected void applyValue() {
            setter.accept(currentValue());
        }
    }

    private static final class FloatSlider extends AbstractSliderButton {
        private final float min;
        private final float max;
        private final Function<Float, Component> label;
        private final Consumer<Float> setter;

        FloatSlider(int x, int y, int w, int h, float current, float min, float max,
                    Function<Float, Component> label, Consumer<Float> setter) {
            super(x, y, w, h, label.apply(current), (double) (current - min) / Math.max(0.001f, max - min));
            this.min = min;
            this.max = max;
            this.label = label;
            this.setter = setter;
        }

        private float currentValue() {
            return min + (float) (this.value * (max - min));
        }

        @Override
        protected void updateMessage() {
            setMessage(label.apply(currentValue()));
        }

        @Override
        protected void applyValue() {
            setter.accept(currentValue());
        }
    }
}
