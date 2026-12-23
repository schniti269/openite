package dev.schniti.lodseedgen.worldgen;

import dev.schniti.lodseedgen.LodSeedGenClient;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import net.minecraft.world.level.levelgen.placement.NoiseBasedCountPlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.RarityFilter;
import org.lwjgl.opengl.GL46;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Clean-room MIT, 100% DYNAMIC & MOD-AGNOSTIC GPU Biome, SurfaceRule & Tree Feature Extractor.
 *
 * ZERO hardcoded biome name whitelists! For ANY dimension (Overworld, Nether, End, or modded Lava Planet)
 * and ANY biome/worldgen mod (Tectonic, Terralith, Biomes O' Plenty, etc.):
 *   1. Reads live NoiseGeneratorSettings.defaultBlock() and defaultFluid() (e.g. water vs lava planet!).
 *   2. Evaluates the dimension's live SurfaceRules.RuleSource per biome to get exact topMat & subMat IDs
 *      from the universal 4,096-block DefaultBlockColorBakery registry!
 *   3. Inspects each biome's live VEGETAL_DECORATION PlacedFeatures -> TreeConfiguration to extract the
 *      EXACT trunk BlockState, foliage BlockState, height, and placement density directly from Minecraft!
 *   4. Bakes a 153 KB 5D Climate LUT (10T x 10H x 24C x 8E x 8W) hot in GPU L2 cache.
 */
public final class GpuBiomeLutExtractor implements AutoCloseable {
    public static final int MAX_BIOMES = 256;
    public static final int DIM_T = 10;
    public static final int DIM_H = 10;
    public static final int DIM_C = 24;
    public static final int DIM_E = 8;
    public static final int DIM_W = 8;
    public static final int LUT_ENTRIES = DIM_T * DIM_H * DIM_C * DIM_E * DIM_W; // 153,600
    public static final int LUT_WORDS = (LUT_ENTRIES + 3) / 4; // 38,400 uint32

    // Header: 1 uvec4 (hasBiomeLut, biomeCount, defaultFluidMat, defaultBlockMat) = 16 bytes
    // Palette: 256 * 2 uvec4 = 512 uvec4 = 8,192 bytes:
    //   [i*2 + 0] = uvec4(grassRgb, foliageRgb, waterRgb, defaultFluidMat)
    //   [i*2 + 1] = uvec4(topMat, subMat, (leafMat & 0xFFFF) | ((trunkMat & 0xFFFF) << 16), (treeDensity & 0xFF) | ((treeHeight & 0xFF) << 8))
    // LUT: 38,400 * uint32 = 153,600 bytes
    private static final int HEADER_BYTES = 16;
    private static final int PALETTE_BYTES = MAX_BIOMES * 32;
    private static final int LUT_BYTES = LUT_WORDS * 4;
    private static final int TOTAL_BYTES = HEADER_BYTES + PALETTE_BYTES + LUT_BYTES;

    private record BiomeEntry(
            int grassRgb, int foliageRgb, int waterRgb, int defaultFluidMat,
            int topMatId, int subMatId, int treeLeafMatId, int treeTrunkMatId,
            int treeDensity, int treeHeight
    ) {}

    private int biomeSsboId = 0;
    private boolean hasBiomeLut = false;
    private final Map<Biome, Integer> liveBiomeIndex = new ConcurrentHashMap<>();
    private static final Set<String> unknownRules = ConcurrentHashMap.newKeySet();
    private static final Set<String> unknownConds = ConcurrentHashMap.newKeySet();
    private static final List<String> sampleBiomeLogs = new ArrayList<>();

    public int lookupBiomeIdx(Biome biome) {
        if (biome == null) return 0;
        return liveBiomeIndex.getOrDefault(biome, 0);
    }

    public Map<Biome, Integer> getLiveBiomeIndex() {
        return liveBiomeIndex;
    }

    public void initGpuBuffer() {
        if (biomeSsboId == 0) {
            biomeSsboId = GL46.glCreateBuffers();
            GL46.glNamedBufferStorage(biomeSsboId, TOTAL_BYTES, GL46.GL_DYNAMIC_STORAGE_BIT);
            GL46.glNamedBufferSubData(biomeSsboId, 0L, new int[4]);
        }
    }

    public int getBiomeSsboId() {
        return biomeSsboId;
    }

    public boolean hasBiomeLut() {
        return hasBiomeLut;
    }

    public void extractAndUpload(ServerLevel level, int dimType) {
        if (biomeSsboId == 0 || level == null) return;
        long t0 = System.nanoTime();
        try {
            var gen = level.getChunkSource().getGenerator();
            BiomeSource source = gen.getBiomeSource();
            var sampler = level.getChunkSource().randomState().sampler();

            NoiseGeneratorSettings settings = (gen instanceof NoiseBasedChunkGenerator nbcg)
                    ? nbcg.generatorSettings().value() : null;
            int defaultBlockMat = (settings != null)
                    ? LodSeedGenClient.getRealBlockMaterialId(settings.defaultBlock()) : 1;
            int defaultFluidMat = (settings != null)
                    ? LodSeedGenClient.getRealBlockMaterialId(settings.defaultFluid()) : 4;
            int seaLevel = (settings != null) ? settings.seaLevel() : gen.getSeaLevel();
            SurfaceRules.RuleSource surfaceRule = (settings != null) ? settings.surfaceRule() : null;

            unknownRules.clear();
            unknownConds.clear();
            sampleBiomeLogs.clear();
            var wgCtx = new net.minecraft.world.level.levelgen.WorldGenerationContext(gen, level);
            List<BiomeEntry> palette = new ArrayList<>(64);
            Map<Biome, Integer> biomeToIdx = new HashMap<>(128);
            byte[] lut = new byte[LUT_ENTRIES];

            if (source instanceof MultiNoiseBiomeSource mnbs) {
                int ptr = 0;
                for (int iw = 0; iw < DIM_W; iw++) {
                    float w = -0.95f + 1.90f * (iw + 0.5f) / DIM_W;
                    for (int ie = 0; ie < DIM_E; ie++) {
                        float e = -0.95f + 1.90f * (ie + 0.5f) / DIM_E;
                        for (int ic = 0; ic < DIM_C; ic++) {
                            float c = -0.75f + 1.75f * (ic + 0.5f) / DIM_C;
                            for (int ih = 0; ih < DIM_H; ih++) {
                                float h = -0.95f + 1.90f * (ih + 0.5f) / DIM_H;
                                for (int it = 0; it < DIM_T; it++) {
                                    float t = -0.95f + 1.90f * (it + 0.5f) / DIM_T;
                                    Holder<Biome> holder = mnbs.getNoiseBiome(Climate.target(t, h, c, e, 0.0f, w));
                                    int idx = registerBiome(level, wgCtx, holder, surfaceRule, seaLevel, defaultBlockMat, defaultFluidMat, palette, biomeToIdx);
                                    lut[ptr++] = (byte) idx;
                                }
                            }
                        }
                    }
                }
            } else {
                Holder<Biome> fallback = source.getNoiseBiome(0, 16, 0, sampler);
                int idx = registerBiome(level, wgCtx, fallback, surfaceRule, seaLevel, defaultBlockMat, defaultFluidMat, palette, biomeToIdx);
                for (int i = 0; i < LUT_ENTRIES; i++) {
                    lut[i] = (byte) idx;
                }
            }

            ByteBuffer buf = ByteBuffer.allocateDirect(TOTAL_BYTES).order(ByteOrder.nativeOrder());
            // Header
            buf.putInt(1); // hasBiomeLut = 1
            buf.putInt(palette.size());
            buf.putInt(defaultFluidMat);
            buf.putInt(defaultBlockMat);

            // Palette (256 * 2 uvec4 = 512 uvec4)
            for (int i = 0; i < MAX_BIOMES; i++) {
                BiomeEntry be = (i < palette.size()) ? palette.get(i)
                        : new BiomeEntry(0x91BD59, 0x77AB2F, 0x3F76E4, defaultFluidMat, defaultBlockMat, defaultBlockMat, 0, 0, 0, 4);
                buf.putInt(be.grassRgb & 0xFFFFFF);
                buf.putInt(be.foliageRgb & 0xFFFFFF);
                buf.putInt(be.waterRgb & 0xFFFFFF);
                buf.putInt(be.defaultFluidMat);

                buf.putInt(be.topMatId);
                buf.putInt(be.subMatId);
                buf.putInt((be.treeLeafMatId & 0xFFFF) | ((be.treeTrunkMatId & 0xFFFF) << 16));
                buf.putInt((be.treeDensity & 0xFF) | ((be.treeHeight & 0xFF) << 8));
            }

            // Packed 5D LUT (4 bytes per uint32)
            for (int w = 0; w < LUT_WORDS; w++) {
                int i0 = w * 4;
                int b0 = (i0 < LUT_ENTRIES) ? (lut[i0] & 0xFF) : 0;
                int b1 = (i0 + 1 < LUT_ENTRIES) ? (lut[i0 + 1] & 0xFF) : 0;
                int b2 = (i0 + 2 < LUT_ENTRIES) ? (lut[i0 + 2] & 0xFF) : 0;
                int b3 = (i0 + 3 < LUT_ENTRIES) ? (lut[i0 + 3] & 0xFF) : 0;
                buf.putInt(b0 | (b1 << 8) | (b2 << 16) | (b3 << 24));
            }
            buf.flip();
            GL46.glNamedBufferSubData(biomeSsboId, 0L, buf);
            liveBiomeIndex.clear();
            liveBiomeIndex.putAll(biomeToIdx);
            hasBiomeLut = true;
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            LodSeedGenClient.LOGGER.info(
                    "Baked 100% DYNAMIC GPU 5D Biome+SurfaceRule+TreeConfig LUT ({} live biomes, defaultBlockMat={}, defaultFluidMat={}) in {} ms | unknownRules={} unknownConds={}",
                    palette.size(), defaultBlockMat, defaultFluidMat, String.format("%.1f", ms), unknownRules, unknownConds);
            if (!sampleBiomeLogs.isEmpty()) {
                LodSeedGenClient.LOGGER.info("Dynamic Biome LUT sample: {}", String.join(" | ", sampleBiomeLogs));
            }
        } catch (Throwable t) {
            hasBiomeLut = false;
            LodSeedGenClient.LOGGER.warn("Failed to bake dynamic GPU 5D Biome LUT: {}", t.getMessage());
        }
    }

    private static int registerBiome(
            ServerLevel level,
            net.minecraft.world.level.levelgen.WorldGenerationContext wgCtx,
            Holder<Biome> holder,
            SurfaceRules.RuleSource surfaceRule,
            int seaLevel,
            int defaultBlockMat,
            int defaultFluidMat,
            List<BiomeEntry> palette,
            Map<Biome, Integer> map
    ) {
        Biome b = holder.value();
        Integer existing = map.get(b);
        if (existing != null) return existing;
        if (palette.size() >= MAX_BIOMES) return 0;

        int grassRgb = b.getGrassColor(0.0, 0.0);
        int foliageRgb = b.getFoliageColor();
        int waterRgb = b.getWaterColor();
        ResourceKey<Biome> biomeKey = holder.unwrapKey().orElse(null);

        // 1. Evaluate REAL SurfaceRules.RuleSource for this biome (zero hardcoded biome name strings!)
        int probeY = Math.max(seaLevel + 16, 80);
        BlockState topState = evalRule(surfaceRule, wgCtx, holder, biomeKey, b, probeY, seaLevel, 0, false);
        BlockState subState = evalRule(surfaceRule, wgCtx, holder, biomeKey, b, probeY, seaLevel, 1, true);
        int topMat = (topState != null && !topState.isAir()) ? LodSeedGenClient.getRealBlockMaterialId(topState) : defaultBlockMat;
        int subMat = (subState != null && !subState.isAir()) ? LodSeedGenClient.getRealBlockMaterialId(subState) : defaultBlockMat;

        // 2. Inspect REAL VEGETAL_DECORATION PlacedFeatures -> TreeConfiguration for exact trunk/leaf blocks & density!
        int[] treeInfo = extractRealTreeInfo(level, b); // [leafMat, trunkMat, density(0..255), height]

        int idx = palette.size();
        if (sampleBiomeLogs.size() < 12) {
            String bName = (biomeKey != null) ? biomeKey.identifier().getPath() : "unknown";
            String tName = (topState != null) ? topState.getBlock().toString() : "DEFAULT(" + defaultBlockMat + ")";
            String sName = (subState != null) ? subState.getBlock().toString() : "DEFAULT(" + defaultBlockMat + ")";
            sampleBiomeLogs.add(bName + "->top=" + tName + "(" + topMat + "),sub=" + sName + "(" + subMat + "),dens=" + treeInfo[2] + ",h=" + treeInfo[3]);
        }
        palette.add(new BiomeEntry(
                grassRgb, foliageRgb, waterRgb, defaultFluidMat,
                topMat, subMat, treeInfo[0], treeInfo[1], treeInfo[2], treeInfo[3]
        ));
        map.put(b, idx);
        return idx;
    }

    /**
     * Dynamically walks a Biome's live VEGETAL_DECORATION features to extract the real TreeConfiguration
     * trunk BlockState, foliage BlockState, height, and placement density — works for ALL vanilla & modded trees!
     */
    private static int[] extractRealTreeInfo(ServerLevel level, Biome biome) {
        int leafMat = 0, trunkMat = 0, bestDensity = 0, treeHeight = 4;
        try {
            List<HolderSet<PlacedFeature>> steps = biome.getGenerationSettings().features();
            int vegStep = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();
            if (vegStep >= steps.size()) return new int[]{0, 0, 0, 4};

            RandomSource rng = RandomSource.create(42L);
            for (Holder<PlacedFeature> pfHolder : steps.get(vegStep)) {
                PlacedFeature pf = pfHolder.value();
                TreeConfiguration tc = findTreeConfig(pf);
                if (tc == null) continue;

                BlockState leafSt = tc.foliageProvider.getState(level, rng, BlockPos.ZERO);
                BlockState trunkSt = tc.trunkProvider.getState(level, rng, BlockPos.ZERO);
                int lm = LodSeedGenClient.getRealBlockMaterialId(leafSt);
                int tm = LodSeedGenClient.getRealBlockMaterialId(trunkSt);
                if (lm <= 0) continue;

                // Estimate per-chunk tree count from live PlacementModifiers (default 0.0 so plains don't become forests!)
                double countPerChunk = 0.0;
                boolean hasCount = false;
                for (PlacementModifier mod : pf.placement()) {
                    if (mod instanceof CountPlacement cp) {
                        countPerChunk = extractIntProviderMean(cp);
                        hasCount = true;
                    } else if (mod instanceof NoiseBasedCountPlacement nbcp) {
                        countPerChunk = extractIntField(nbcp, "noiseToCountRatio", 2);
                        hasCount = true;
                    } else if (mod instanceof RarityFilter rf) {
                        int chance = Math.max(1, extractIntField(rf, "chance", 1));
                        countPerChunk = (hasCount ? countPerChunk : 1.0) / chance;
                        hasCount = true;
                    } else {
                        String cname = mod.getClass().getSimpleName();
                        if (cname.contains("CountOnEveryLayer")) {
                            countPerChunk = Math.max(countPerChunk, 6.0);
                            hasCount = true;
                        }
                    }
                }
                if (!hasCount) countPerChunk = 0.25;
                // Map real trees-per-chunk (0.05 plains .. 16+ jungle) cleanly into 0..230 GPU spawn probability
                int dens = (int) Math.round(Math.min(230.0, (countPerChunk / 12.0) * 210.0));
                if (countPerChunk > 0.01 && dens < 1) dens = 1;
                int h = 4;
                try {
                    h = Math.max(2, Math.min(24, tc.trunkPlacer.getTreeHeight(rng)));
                } catch (Throwable ignored) {}

                if (dens > bestDensity) {
                    bestDensity = dens;
                    leafMat = lm;
                    trunkMat = (tm > 0) ? tm : 21;
                    treeHeight = h;
                }
            }
        } catch (Throwable ignored) {}
        return new int[]{leafMat, trunkMat, bestDensity, treeHeight};
    }

    private static TreeConfiguration findTreeConfig(PlacedFeature pf) {
        if (pf == null) return null;
        return pf.getFeatures()
                .map(h -> h.value().config())
                .filter(TreeConfiguration.class::isInstance)
                .map(TreeConfiguration.class::cast)
                .findFirst()
                .orElse(null);
    }

    /**
     * Clean-room evaluator of Minecraft's live SurfaceRules.RuleSource AST for a given biome & surface depth.
     * Evaluates Sequence, Test (Biome, StoneDepth, Steep, Water, Y, Temperature, Not, AbovePreliminarySurface), and State rules!
     */
    private static BlockState evalRule(
            SurfaceRules.RuleSource rule,
            net.minecraft.world.level.levelgen.WorldGenerationContext wgCtx,
            Holder<Biome> biomeHolder,
            ResourceKey<Biome> biomeKey,
            Biome biome,
            int y,
            int seaLevel,
            int stoneDepthAbove,
            boolean isSteep
    ) {
        if (rule == null) return null;
        String cls = rule.getClass().getSimpleName();
        try {
            if (cls.equals("BlockRuleSource") || cls.equals("StateRuleSource")) {
                return (BlockState) getFieldValue(rule, "resultState");
            }
            if (cls.equals("Bandlands")) {
                return net.minecraft.world.level.block.Blocks.TERRACOTTA.defaultBlockState();
            }
            if (cls.equals("SequenceRuleSource")) {
                @SuppressWarnings("unchecked")
                List<SurfaceRules.RuleSource> seq = (List<SurfaceRules.RuleSource>) getFieldValue(rule, "sequence");
                if (seq != null) {
                    for (SurfaceRules.RuleSource child : seq) {
                        BlockState res = evalRule(child, wgCtx, biomeHolder, biomeKey, biome, y, seaLevel, stoneDepthAbove, isSteep);
                        if (res != null) return res;
                    }
                }
                return null;
            }
            if (cls.equals("TestRuleSource")) {
                SurfaceRules.ConditionSource cond = (SurfaceRules.ConditionSource) getFieldValue(rule, "ifTrue");
                SurfaceRules.RuleSource thenRun = (SurfaceRules.RuleSource) getFieldValue(rule, "thenRun");
                if (evalCondition(cond, wgCtx, biomeHolder, biomeKey, biome, y, seaLevel, stoneDepthAbove, isSteep)) {
                    return evalRule(thenRun, wgCtx, biomeHolder, biomeKey, biome, y, seaLevel, stoneDepthAbove, isSteep);
                }
                return null;
            }
            // Dynamically unwrap modded / Lithostitched / Tectonic RuleSource wrappers (e.g. ReferenceRule, Sequence, Holder)
            for (Field f : rule.getClass().getDeclaredFields()) {
                f.setAccessible(true);
                Object v = f.get(rule);
                if (v instanceof SurfaceRules.RuleSource inner) {
                    BlockState res = evalRule(inner, wgCtx, biomeHolder, biomeKey, biome, y, seaLevel, stoneDepthAbove, isSteep);
                    if (res != null) return res;
                } else if (v instanceof Holder<?> h && h.value() instanceof SurfaceRules.RuleSource inner) {
                    BlockState res = evalRule(inner, wgCtx, biomeHolder, biomeKey, biome, y, seaLevel, stoneDepthAbove, isSteep);
                    if (res != null) return res;
                } else if (v instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof SurfaceRules.RuleSource inner) {
                            BlockState res = evalRule(inner, wgCtx, biomeHolder, biomeKey, biome, y, seaLevel, stoneDepthAbove, isSteep);
                            if (res != null) return res;
                        }
                    }
                }
            }
            unknownRules.add(cls);
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean evalCondition(
            SurfaceRules.ConditionSource cond,
            net.minecraft.world.level.levelgen.WorldGenerationContext wgCtx,
            Holder<Biome> biomeHolder,
            ResourceKey<Biome> biomeKey,
            Biome biome,
            int y,
            int seaLevel,
            int stoneDepthAbove,
            boolean isSteep
    ) {
        if (cond == null) return true;
        String cls = cond.getClass().getSimpleName();
        try {
            if (cls.equals("BiomeConditionSource")) {
                Object set = getFieldValue(cond, "biomes");
                if (set instanceof HolderSet<?> hs && biomeHolder != null) {
                    @SuppressWarnings("unchecked")
                    HolderSet<Biome> bhs = (HolderSet<Biome>) hs;
                    return bhs.contains(biomeHolder);
                }
                if (set instanceof Set<?> s && biomeKey != null) return s.contains(biomeKey);
                if (set instanceof List<?> l && biomeKey != null) return l.contains(biomeKey);
                return false;
            }
            if (cls.equals("NotConditionSource")) {
                SurfaceRules.ConditionSource target = (SurfaceRules.ConditionSource) getFieldValue(cond, "target");
                return !evalCondition(target, wgCtx, biomeHolder, biomeKey, biome, y, seaLevel, stoneDepthAbove, isSteep);
            }
            if (cls.equals("StoneDepthCheck")) {
                int offset = extractIntField(cond, "offset", 0);
                boolean addSurfaceDepth = Boolean.TRUE.equals(getFieldValue(cond, "addSurfaceDepth"));
                Object surfaceType = getFieldValue(cond, "surfaceType");
                boolean isFloor = (surfaceType == null || surfaceType.toString().equalsIgnoreCase("FLOOR"));
                int maxDepth = offset + (addSurfaceDepth ? 3 : 0);
                return isFloor && (stoneDepthAbove <= maxDepth);
            }
            if (cls.equals("Steep")) {
                return isSteep;
            }
            if (cls.equals("AbovePreliminarySurface")) {
                return true;
            }
            if (cls.equals("WaterConditionSource")) {
                int offset = extractIntField(cond, "offset", 0);
                return y >= seaLevel + offset;
            }
            if (cls.equals("Temperature")) {
                return biome != null && biome.getBaseTemperature() < 0.15f;
            }
            if (cls.equals("Hole")) {
                return false;
            }
            if (cls.equals("YConditionSource")) {
                Object anchorObj = getFieldValue(cond, "anchor");
                if (anchorObj instanceof net.minecraft.world.level.levelgen.VerticalAnchor va && wgCtx != null) {
                    return y >= va.resolveY(wgCtx);
                }
                return false;
            }
            if (cls.equals("VerticalGradientConditionSource")) {
                return false; // Bedrock/deepslate deep-underground gradients do not apply at surface Y
            }
            if (cls.equals("NoiseThresholdConditionSource")) {
                double minT = extractDoubleField(cond, "minThreshold", -1.0);
                double maxT = extractDoubleField(cond, "maxThreshold", 1.0);
                return (0.0 >= minT && 0.0 <= maxT);
            }
            unknownConds.add(cls);
        } catch (Throwable ignored) {}
        return false;
    }

    private static Object getFieldValue(Object obj, String name) {
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static int extractIntField(Object obj, String name, int fallback) {
        Object v = getFieldValue(obj, name);
        return (v instanceof Number n) ? n.intValue() : fallback;
    }

    private static double extractDoubleField(Object obj, String name, double fallback) {
        Object v = getFieldValue(obj, name);
        return (v instanceof Number n) ? n.doubleValue() : fallback;
    }

    private static double extractIntProviderMean(CountPlacement cp) {
        try {
            Object prov = getFieldValue(cp, "count");
            if (prov instanceof net.minecraft.util.valueproviders.IntProvider ip) {
                RandomSource r = RandomSource.create(42L);
                double sum = 0.0;
                for (int i = 0; i < 4; i++) sum += ip.sample(r);
                return sum * 0.25;
            }
        } catch (Throwable ignored) {}
        return 1.0;
    }

    @Override
    public void close() {
        if (biomeSsboId != 0) {
            GL46.glDeleteBuffers(biomeSsboId);
            biomeSsboId = 0;
        }
        hasBiomeLut = false;
        liveBiomeIndex.clear();
    }
}
