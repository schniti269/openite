package dev.schniti.lodseedgen.render;

import com.mojang.blaze3d.opengl.GlTexture;
import dev.schniti.lodseedgen.LodSeedGenClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import org.lwjgl.opengl.GL46;

/**
 * Glue System #1: Default GPU MaterialPalette + real Minecraft blocks.png-atlas UV bakery.
 * Bakes 64-bit MaterialEntry values AND real block texture UV rects (u0, v0, du, dv)
 * directly from Minecraft's active resource-pack TextureAtlas.
 */
public final class DefaultBlockColorBakery implements BlockColorBakery, AutoCloseable {
    public static final int MAX_MATERIALS = 1024;
    private int materialPaletteSsboId = 0;
    private int materialUvSsboId = 0;
    private int blockAtlasGlId = 0;

    /**
     * Bit layout (matches shaders/include/lod_common.glsl):
     * - Bits  0..31: RGBA8 average albedo (r=0..7, g=8..15, b=16..23, a=24..31)
     * - Bits 32..39: emissive intensity (0..255)
     * - Bits 40..47: biome tint flags (bit 0 = grass, bit 1 = foliage, bit 2 = water)
     * - Bits 48..55: bucket flags (bit 0 = translucent, bit 1 = double-sided)
     */
    public static long packMaterial(int r, int g, int b, int a, int emissive, int tintFlags, int bucketFlags) {
        long rgba = ((long) (r & 0xFF))
                | ((long) (g & 0xFF) << 8)
                | ((long) (b & 0xFF) << 16)
                | ((long) (a & 0xFF) << 24);
        return rgba
                | ((long) (emissive & 0xFF) << 32)
                | ((long) (tintFlags & 0xFF) << 40)
                | ((long) (bucketFlags & 0xFF) << 48);
    }

    /** Builds the base vanilla + multi-dimension material palette table. */
    public static long[] buildDefaultPalette() {
        long[] p = new long[MAX_MATERIALS];
        p[0]  = packMaterial(  0,   0,   0,   0,   0, 0, 0); // air
        p[1]  = packMaterial(125, 125, 125, 255,   0, 0, 0); // stone
        p[2]  = packMaterial( 98, 153,  68, 255,   0, 1, 0); // grass
        p[3]  = packMaterial(242, 245, 248, 255,   0, 0, 0); // snow
        p[4]  = packMaterial( 52, 108, 210, 185,   0, 4, 1); // water (translucent + water tint)
        p[5]  = packMaterial(218, 206, 158, 255,   0, 0, 0); // sand
        p[6]  = packMaterial(112,  52,  49, 255,   0, 0, 0); // netherrack
        p[7]  = packMaterial(245, 112,  24, 255, 255, 0, 0); // lava (full emissive)
        p[8]  = packMaterial(219, 222, 158, 255,   0, 0, 0); // end_stone
        p[9]  = packMaterial( 76,  76,  80, 255,   0, 0, 0); // deepslate
        p[10] = packMaterial(134,  96,  67, 255,   0, 0, 0); // dirt
        p[11] = packMaterial(136, 126, 126, 255,   0, 0, 0); // gravel
        p[12] = packMaterial( 78,  78,  86, 255,   0, 0, 0); // basalt
        p[13] = packMaterial( 20,  18,  29, 255,   0, 0, 0); // obsidian
        p[14] = packMaterial(158, 200, 245, 200,   0, 0, 1); // ice (translucent)
        p[15] = packMaterial(249, 214, 116, 255, 255, 0, 0); // glowstone (full emissive)
        p[16] = packMaterial( 68, 114,  44, 255,   0, 2, 0); // oak / forest leaves
        p[17] = packMaterial( 52,  86,  52, 255,   0, 2, 0); // spruce / taiga leaves
        p[18] = packMaterial( 92, 134,  58, 255,   0, 2, 0); // birch / plains canopy
        p[19] = packMaterial(184, 112,  76, 255,   0, 0, 0); // terracotta / badlands
        p[20] = packMaterial( 84, 112,  62, 255,   0, 1, 0); // swamp grass
        p[21] = packMaterial(109,  85,  50, 255,   0, 0, 0); // oak_log (trunks & timber)
        p[22] = packMaterial(162, 130,  78, 255,   0, 0, 0); // oak_planks (structures)
        p[23] = packMaterial(127, 127, 127, 255,   0, 0, 0); // cobblestone (structures)
        p[24] = packMaterial( 58, 108,  46, 255,   0, 2, 0); // underwater kelp/seagrass
        p[25] = packMaterial(145, 189,  89, 255,   0, 1, 1); // short_grass (#91BD59 grass tint)
        p[26] = packMaterial(248, 226,  56, 255,   0, 0, 1); // dandelion
        p[27] = packMaterial(226,  48,  42, 255,   0, 0, 1); // poppy
        p[28] = packMaterial(216, 128,  32, 255,   0, 0, 0); // pumpkin_side
        p[29] = packMaterial(228, 225, 218, 255,   0, 0, 0); // birch_log (white birch bark)
        return p;
    }

    @Override
    public void rebakeFromActiveResourcePacks() {
        long[] palette = buildDefaultPalette();
        if (materialPaletteSsboId == 0) {
            materialPaletteSsboId = GL46.glCreateBuffers();
            GL46.glNamedBufferStorage(materialPaletteSsboId, (long) MAX_MATERIALS * Long.BYTES,
                    GL46.GL_DYNAMIC_STORAGE_BIT);
        }
        GL46.glNamedBufferSubData(materialPaletteSsboId, 0L, palette);

        if (materialUvSsboId == 0) {
            materialUvSsboId = GL46.glCreateBuffers();
            GL46.glNamedBufferStorage(materialUvSsboId, (long) MAX_MATERIALS * 4L * Float.BYTES,
                    GL46.GL_DYNAMIC_STORAGE_BIT);
        }
        rebakeBlockAtlasUvs();
    }

    /** Samples real sprite UV rectangles (u0, v0, uSpan, vSpan) from Minecraft's live block atlas. */
    public void rebakeBlockAtlasUvs() {
        float[] uvs = new float[MAX_MATERIALS * 4];
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getAtlasManager() != null) {
                TextureAtlas atlas = mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
                if (atlas.getTexture() instanceof GlTexture glTex) {
                    blockAtlasGlId = glTex.glId();
                }
                putSprite(uvs, atlas, 1,  "block/stone");
                putSprite(uvs, atlas, 2,  "block/grass_block_top");
                putSprite(uvs, atlas, 3,  "block/snow");
                putSprite(uvs, atlas, 4,  "block/water_still");
                putSprite(uvs, atlas, 5,  "block/sand");
                putSprite(uvs, atlas, 6,  "block/netherrack");
                putSprite(uvs, atlas, 7,  "block/lava_still");
                putSprite(uvs, atlas, 8,  "block/end_stone");
                putSprite(uvs, atlas, 9,  "block/deepslate");
                putSprite(uvs, atlas, 10, "block/dirt");
                putSprite(uvs, atlas, 11, "block/gravel");
                putSprite(uvs, atlas, 12, "block/basalt_side");
                putSprite(uvs, atlas, 13, "block/obsidian");
                putSprite(uvs, atlas, 14, "block/ice");
                putSprite(uvs, atlas, 15, "block/glowstone");
                putSprite(uvs, atlas, 16, "block/oak_leaves");
                putSprite(uvs, atlas, 17, "block/spruce_leaves");
                putSprite(uvs, atlas, 18, "block/birch_leaves");
                putSprite(uvs, atlas, 19, "block/terracotta");
                putSprite(uvs, atlas, 20, "block/grass_block_top");
                putSprite(uvs, atlas, 21, "block/oak_log");
                putSprite(uvs, atlas, 22, "block/oak_planks");
                putSprite(uvs, atlas, 23, "block/cobblestone");
                putSprite(uvs, atlas, 24, "block/kelp");
                putSprite(uvs, atlas, 25, "block/short_grass");
                putSprite(uvs, atlas, 26, "block/dandelion");
                putSprite(uvs, atlas, 27, "block/poppy");
                putSprite(uvs, atlas, 28, "block/pumpkin_side");
                putSprite(uvs, atlas, 29, "block/birch_log");
                LodSeedGenClient.LOGGER.info("Baked real Minecraft block atlas UVs (atlas glId={})", blockAtlasGlId);
            }
        } catch (Throwable t) {
            LodSeedGenClient.LOGGER.warn("Could not bake live block atlas UVs; using palette fallback: {}", t.getMessage());
        }
        if (materialUvSsboId != 0) {
            GL46.glNamedBufferSubData(materialUvSsboId, 0L, uvs);
        }
    }

    private static void putSprite(float[] uvs, TextureAtlas atlas, int matId, String spritePath) {
        try {
            TextureAtlasSprite s = atlas.getSprite(Identifier.withDefaultNamespace(spritePath));
            if (s != null) {
                int base = matId * 4;
                uvs[base]     = s.getU0();
                uvs[base + 1] = s.getV0();
                uvs[base + 2] = s.getU1() - s.getU0();
                uvs[base + 3] = s.getV1() - s.getV0();
            }
        } catch (Throwable ignored) {
            // Keep zeroed UV (falls back cleanly to material albedo)
        }
    }

    public int getMaterialUvSsboId() {
        return materialUvSsboId;
    }

    public int getBlockAtlasGlId() {
        return blockAtlasGlId;
    }

    @Override
    public int getMaterialPaletteSsboId() {
        return materialPaletteSsboId;
    }

    @Override
    public void close() {
        if (materialUvSsboId != 0) {
            GL46.glDeleteBuffers(materialUvSsboId);
            materialUvSsboId = 0;
        }
        if (materialPaletteSsboId != 0) {
            GL46.glDeleteBuffers(materialPaletteSsboId);
            materialPaletteSsboId = 0;
        }
    }
}
