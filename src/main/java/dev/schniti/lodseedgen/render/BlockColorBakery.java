package dev.schniti.lodseedgen.render;

/**
 * Glue System #1: Bakes active resource pack textures and biome colormaps into a compact
 * GPU palette SSBO so LOD bricks match vanilla and modded resource packs automatically.
 */
public interface BlockColorBakery {
    /**
     * Packed 64-bit material entry uploaded to the GPU MaterialPalette SSBO:
     * - Bits  0..31: Top/side average RGBA8 albedo
     * - Bits 32..39: Emissive intensity (0..255, e.g. lava, glowstone, torches)
     * - Bits 40..47: Biome tint flags (bit 0 = grass, bit 1 = foliage, bit 2 = water)
     * - Bits 48..55: Render bucket flags (bit 0 = translucent, bit 1 = double-sided/foliage)
     * - Bits 56..63: Reserved
     */
    void rebakeFromActiveResourcePacks();

    int getMaterialPaletteSsboId();
}
