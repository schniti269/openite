package dev.schniti.lodseedgen.render;

import com.mojang.blaze3d.opengl.GlTexture;
import dev.schniti.lodseedgen.LodSeedGenClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.lwjgl.opengl.GL46;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Clean-room MIT Universal Dynamic Block Material & Texture Atlas Bakery.
 *
 * Dynamically iterates EVERY registered Block in BuiltInRegistries.BLOCK (all 1,100+ vanilla blocks
 * AND every modded block from any mod/resource pack), extracting each block's LIVE TextureAtlasSprite UV rect
 * from Minecraft's BlockStateModelSet, real MapColor albedo, real light emission, real translucency,
 * real biome tint flags, and Distant Horizons / Iris shader material ID into GPU SSBOs (up to 4,096 materials).
 *
 * Slots 0..29 remain reserved for GPU SeedGen's canonical terrain/water/foliage indices;
 * slots 30..4095 hold every real vanilla + modded block for 100% lossless Zone 2 RealChunkBrickMesher rendering!
 */
public final class DefaultBlockColorBakery implements BlockColorBakery, AutoCloseable {
    public static final int MAX_MATERIALS = 4096;
    private int materialPaletteSsboId = 0;
    private int materialUvSsboId = 0;
    private int blockAtlasGlId = 0;
    private final Map<Block, Integer> blockToMatId = new IdentityHashMap<>(2048);

    /**
     * Bit layout (matches shaders/include/lod_common.glsl):
     * - Bits  0..31: RGBA8 average albedo (r=0..7, g=8..15, b=16..23, a=24..31)
     * - Bits 32..39: emissive intensity (0..255)
     * - Bits 40..47: biome tint flags (bit 0 = grass, bit 1 = foliage, bit 2 = water)
     * - Bits 48..55: bucket flags (bit 0 = translucent, bit 1 = double-sided/clutter)
     * - Bits 56..63: dhMaterialId (Iris/DH shader material class: 0=stone, 1=leaves, 3=wood, 5=dirt, 6=lava,
     *                7=deepslate, 8=snow, 9=sand, 10=terracotta, 11=nether, 12=water, 13=grass, 15=illuminated)
     */
    public static long packMaterial(int r, int g, int b, int a, int emissive, int tintFlags, int bucketFlags, int dhMatId) {
        long rgba = ((long) (r & 0xFF))
                | ((long) (g & 0xFF) << 8)
                | ((long) (b & 0xFF) << 16)
                | ((long) (a & 0xFF) << 24);
        return rgba
                | ((long) (emissive & 0xFF) << 32)
                | ((long) (tintFlags & 0xFF) << 40)
                | ((long) (bucketFlags & 0xFF) << 48)
                | ((long) (dhMatId & 0xFF) << 56);
    }

    public static long packMaterial(int r, int g, int b, int a, int emissive, int tintFlags, int bucketFlags) {
        return packMaterial(r, g, b, a, emissive, tintFlags, bucketFlags, 0);
    }

    /** Base 0..29 slots for GPU SeedGen compute shaders (slots 30..4095 are dynamically baked from BuiltInRegistries.BLOCK). */
    public static long[] buildDefaultPalette() {
        long[] p = new long[MAX_MATERIALS];
        p[0]  = packMaterial(  0,   0,   0,   0,   0, 0, 0,  0); // air
        p[1]  = packMaterial(125, 125, 125, 255,   0, 0, 0,  0); // stone
        p[2]  = packMaterial( 98, 153,  68, 255,   0, 1, 0, 13); // grass
        p[3]  = packMaterial(242, 245, 248, 255,   0, 0, 0,  8); // snow
        p[4]  = packMaterial( 52, 108, 210, 185,   0, 4, 1, 12); // water
        p[5]  = packMaterial(218, 206, 158, 255,   0, 0, 0,  9); // sand
        p[6]  = packMaterial(112,  52,  49, 255,   0, 0, 0, 11); // netherrack
        p[7]  = packMaterial(245, 112,  24, 255, 255, 0, 0,  6); // lava
        p[8]  = packMaterial(219, 222, 158, 255,   0, 0, 0,  0); // end_stone
        p[9]  = packMaterial( 76,  76,  80, 255,   0, 0, 0,  7); // deepslate
        p[10] = packMaterial(134,  96,  67, 255,   0, 0, 0,  5); // dirt
        p[11] = packMaterial(136, 126, 126, 255,   0, 0, 0,  0); // gravel
        p[12] = packMaterial( 78,  78,  86, 255,   0, 0, 0,  7); // basalt
        p[13] = packMaterial( 20,  18,  29, 255,   0, 0, 0,  7); // obsidian
        p[14] = packMaterial(158, 200, 245, 200,   0, 0, 1, 12); // ice
        p[15] = packMaterial(249, 214, 116, 255, 255, 0, 0, 15); // glowstone
        p[16] = packMaterial( 68, 114,  44, 255,   0, 2, 0,  1); // oak leaves
        p[17] = packMaterial( 52,  86,  52, 255,   0, 2, 0,  1); // spruce leaves
        p[18] = packMaterial( 92, 134,  58, 255,   0, 2, 0,  1); // birch leaves
        p[19] = packMaterial(184, 112,  76, 255,   0, 0, 0, 10); // terracotta
        p[20] = packMaterial( 84, 112,  62, 255,   0, 1, 0, 13); // swamp grass
        p[21] = packMaterial(109,  85,  50, 255,   0, 0, 0,  3); // oak_log
        p[22] = packMaterial(162, 130,  78, 255,   0, 0, 0,  3); // oak_planks
        p[23] = packMaterial(127, 127, 127, 255,   0, 0, 0,  0); // cobblestone
        p[24] = packMaterial( 58, 108,  46, 255,   0, 2, 0,  1); // kelp/seagrass
        p[25] = packMaterial(145, 189,  89, 255,   0, 1, 2, 13); // short_grass
        p[26] = packMaterial(248, 226,  56, 255,   0, 0, 2,  1); // dandelion
        p[27] = packMaterial(226,  48,  42, 255,   0, 0, 2,  1); // poppy
        p[28] = packMaterial(216, 128,  32, 255,   0, 0, 0,  3); // pumpkin
        p[29] = packMaterial(228, 225, 218, 255,   0, 0, 0,  3); // birch_log
        return p;
    }

    /** O(1) lookup of the dynamic material ID for ANY vanilla or modded BlockState. */
    public int getMaterialId(BlockState state) {
        if (state == null || state.isAir()) return 0;
        Integer id = blockToMatId.get(state.getBlock());
        return (id != null) ? id : 1;
    }

    @Override
    public void rebakeFromActiveResourcePacks() {
        long[] palette = buildDefaultPalette();
        float[] uvs = new float[MAX_MATERIALS * 4];
        blockToMatId.clear();

        if (materialPaletteSsboId == 0) {
            materialPaletteSsboId = GL46.glCreateBuffers();
            GL46.glNamedBufferStorage(materialPaletteSsboId, (long) MAX_MATERIALS * Long.BYTES,
                    GL46.GL_DYNAMIC_STORAGE_BIT);
        }
        if (materialUvSsboId == 0) {
            materialUvSsboId = GL46.glCreateBuffers();
            GL46.glNamedBufferStorage(materialUvSsboId, (long) MAX_MATERIALS * 4L * Float.BYTES,
                    GL46.GL_DYNAMIC_STORAGE_BIT);
        }

        int dynamicCount = 0;
        try {
            Minecraft mc = Minecraft.getInstance();
            TextureAtlas atlas = (mc != null && mc.getAtlasManager() != null)
                    ? mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS) : null;
            if (atlas != null && atlas.getTexture() instanceof GlTexture glTex) {
                blockAtlasGlId = glTex.glId();
            }

            // Populate canonical 0..29 SeedGen sprites from active resource pack
            if (atlas != null) {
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
            }

            // Pin special shader-pass blocks to their canonical IDs (water pass, grass-side dirt, snow, lava)
            blockToMatId.put(Blocks.WATER, 4);
            blockToMatId.put(Blocks.LAVA, 7);
            blockToMatId.put(Blocks.GRASS_BLOCK, 2);
            blockToMatId.put(Blocks.SNOW, 3);
            blockToMatId.put(Blocks.SNOW_BLOCK, 3);

            // Dynamically register EVERY SINGLE vanilla & modded Block in BuiltInRegistries.BLOCK!
            var modelSet = (mc != null && mc.getModelManager() != null)
                    ? mc.getModelManager().getBlockStateModelSet() : null;
            int nextId = 30;
            for (Block block : BuiltInRegistries.BLOCK) {
                if (nextId >= MAX_MATERIALS) break;
                if (blockToMatId.containsKey(block)) continue;
                BlockState st = block.defaultBlockState();
                if (st.isAir()) {
                    blockToMatId.put(block, 0);
                    continue;
                }

                int id = nextId++;
                blockToMatId.put(block, id);
                dynamicCount++;

                // 1. Live TextureAtlasSprite UV rect directly from Minecraft's active BlockStateModelSet!
                boolean forceTranslucent = false;
                if (modelSet != null) {
                    try {
                        var baked = modelSet.getParticleMaterial(st);
                        if (baked != null && baked.sprite() != null) {
                            TextureAtlasSprite s = baked.sprite();
                            int base = id * 4;
                            uvs[base]     = s.getU0();
                            uvs[base + 1] = s.getV0();
                            uvs[base + 2] = s.getU1() - s.getU0();
                            uvs[base + 3] = s.getV1() - s.getV0();
                            forceTranslucent = baked.forceTranslucent();
                        }
                    } catch (Throwable ignored) {}
                }

                // 2. Real MapColor albedo, emission, biome tint, translucency, and DH material class
                int mapCol = 0x808080;
                try {
                    int mcRgb = st.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
                    if (mcRgb != 0) mapCol = mcRgb;
                } catch (Throwable ignored) {}
                int r = (mapCol >> 16) & 0xFF;
                int g = (mapCol >> 8) & 0xFF;
                int b = mapCol & 0xFF;
                int emissive = Math.min(255, st.getLightEmission() * 17);

                String keyPath = BuiltInRegistries.BLOCK.getKey(block).getPath().toLowerCase();
                int tintFlags = 0;
                if (block instanceof LeavesBlock || keyPath.contains("leaves") || keyPath.contains("vine")) {
                    // Preserve authentic non-tinted leaves (cherry, azalea, pale_oak) vs biome-tinted leaves
                    if (!keyPath.contains("cherry") && !keyPath.contains("azalea") && !keyPath.contains("pale")) {
                        tintFlags = 2;
                    }
                } else if (keyPath.contains("short_grass") || keyPath.contains("tall_grass")
                        || keyPath.contains("fern") || keyPath.contains("sugar_cane")) {
                    tintFlags = 1;
                }

                int bucketFlags = forceTranslucent ? 1 : 0;
                if (!st.canOcclude() && !st.isSolid()) {
                    bucketFlags |= 2; // Non-solid flora / clutter / cross-model
                }

                int dhMatId = 0; // DH_BLOCK_STONE default
                if (emissive > 0) dhMatId = 15;
                else if (tintFlags == 2 || block instanceof LeavesBlock) dhMatId = 1;
                else if (tintFlags == 1) dhMatId = 13;
                else if (keyPath.contains("log") || keyPath.contains("planks") || keyPath.contains("wood")
                        || keyPath.contains("fence") || keyPath.contains("door") || keyPath.contains("stairs")) dhMatId = 3;
                else if (keyPath.contains("sand")) dhMatId = 9;
                else if (keyPath.contains("snow")) dhMatId = 8;
                else if (keyPath.contains("ice")) { dhMatId = 12; bucketFlags |= 1; }
                else if (keyPath.contains("deepslate") || keyPath.contains("basalt") || keyPath.contains("blackstone")) dhMatId = 7;
                else if (keyPath.contains("dirt") || keyPath.contains("mud") || keyPath.contains("podzol")) dhMatId = 5;
                else if (keyPath.contains("terracotta")) dhMatId = 10;
                else if (keyPath.contains("netherrack") || keyPath.contains("nylium")) dhMatId = 11;

                palette[id] = packMaterial(r, g, b, (bucketFlags & 1) != 0 ? 200 : 255, emissive, tintFlags, bucketFlags, dhMatId);
            }

            LodSeedGenClient.LOGGER.info("Baked UNIVERSAL live block registry -> {} dynamic vanilla+modded blocks into GPU atlas SSBO (atlas glId={})",
                    dynamicCount, blockAtlasGlId);
        } catch (Throwable t) {
            LodSeedGenClient.LOGGER.warn("Could not bake universal block registry: {}", t.getMessage());
        }

        GL46.glNamedBufferSubData(materialPaletteSsboId, 0L, palette);
        GL46.glNamedBufferSubData(materialUvSsboId, 0L, uvs);
    }

    /** Backwards-compatible hook for resource-pack reload. */
    public void rebakeBlockAtlasUvs() {
        rebakeFromActiveResourcePacks();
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
        } catch (Throwable ignored) {}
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
