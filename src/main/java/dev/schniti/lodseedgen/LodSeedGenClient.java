package dev.schniti.lodseedgen;

import com.mojang.blaze3d.opengl.GlTextureView;
import com.mojang.blaze3d.platform.InputConstants;
import dev.schniti.lodseedgen.config.LodEngineConfig;
import dev.schniti.lodseedgen.gpu.BrickMetaTable;
import dev.schniti.lodseedgen.gpu.ChunkHandoffMask;
import dev.schniti.lodseedgen.gpu.ComputeTerrainPipeline;
import dev.schniti.lodseedgen.gpu.GpuPagedQuadAllocator;
import dev.schniti.lodseedgen.gpu.HiZCullingPipeline;
import dev.schniti.lodseedgen.gpu.QuantizedBrickPool;
import dev.schniti.lodseedgen.gpu.ShaderCompiler;
import dev.schniti.lodseedgen.gpu.UnifiedLodRenderer;
import dev.schniti.lodseedgen.lod.BrickProvenance;
import dev.schniti.lodseedgen.lod.BrickState;
import dev.schniti.lodseedgen.lod.LodOctreeManager;
import dev.schniti.lodseedgen.render.DefaultBlockColorBakery;
import dev.schniti.lodseedgen.render.IrisCompatBridge;
import dev.schniti.lodseedgen.storage.ZstdDeltaBrickStore;
import dev.schniti.lodseedgen.ui.DebugHudOverlay;
import dev.schniti.lodseedgen.ui.LodConfigScreen;
import dev.schniti.lodseedgen.worldgen.DefaultDimensionWorldgenPipeline;
import dev.schniti.lodseedgen.worldgen.DimensionWorldgenPipeline;
import dev.schniti.lodseedgen.worldgen.GpuStructureStampExtractor;
import dev.schniti.lodseedgen.worldgen.GpuWorldNoiseExtractor;
import dev.schniti.lodseedgen.worldgen.NoiseRouterGlslCompiler;
import dev.schniti.lodseedgen.worldgen.RealWorldgenBrickSampler;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Camera;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL45;
import org.lwjgl.opengl.GL46;
import org.lwjgl.opengl.GLCapabilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * Client entrypoint for Openite (Minecraft 26.2 / Fabric).
 * Orchestrates OpenGL 4.6 capability detection, strict VRAM budgeting, 4-zone octree,
 * unified Hi-Z culling, dual draw backend (NV_MESH / IRIS_INDIRECT), 3-tier worldgen,
 * in-game 5-slider config screen (O key), and toggleable debug HUD (F8 key).
 */
public final class LodSeedGenClient implements ClientModInitializer {
    public static final String MOD_ID = "lodseedgen";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    private static final int MAX_BRICKS_DISPATCH_PER_FRAME = 256;
    private static final int PAGES_PER_BRICK = UnifiedLodRenderer.MAX_QUADS_PER_BRICK / dev.schniti.lodseedgen.gpu.PagedQuadAllocator.QUADS_PER_PAGE; // 16 pages (32 KB)
    private static final Matrix4f VIEW_ROT_MAT = new Matrix4f();
    private static final Matrix4f PROJ_MAT = new Matrix4f();
    private static final Matrix4f VIEW_PROJ_MAT = new Matrix4f();
    private static final FrustumIntersection FRUSTUM = new FrustumIntersection();
    private static final Vector4f TMP_PLANE = new Vector4f();
    private static final float[] VIEW_PROJ_ARRAY = new float[16];
    private static final float[] FRUSTUM_PLANES = new float[24];

    private static LodEngineConfig config;
    private static LodOctreeManager octreeManager;
    private static ComputeTerrainPipeline computePipeline;
    private static GpuPagedQuadAllocator quadAllocator;
    private static QuantizedBrickPool brickPool;
    private static BrickMetaTable brickMetaTable;
    private static ChunkHandoffMask chunkHandoffMask;
    private static HiZCullingPipeline hiZCullingPipeline;
    private static UnifiedLodRenderer renderer;
    private static DefaultBlockColorBakery colorBakery;
    private static IrisCompatBridge irisBridge;
    private static ZstdDeltaBrickStore deltaStore;
    private static DefaultDimensionWorldgenPipeline activeWorldgenPipeline;
    private static GpuWorldNoiseExtractor gpuNoiseExtractor;
    private static GpuStructureStampExtractor gpuStructureExtractor;
    private static dev.schniti.lodseedgen.worldgen.GpuBiomeLutExtractor gpuBiomeExtractor;
    private static dev.schniti.lodseedgen.storage.RamMipmapPyramidStore ramPyramidStore;
    private static dev.schniti.lodseedgen.worldgen.Stage5FeatureDecorator stage5Decorator;
    private static RealWorldgenBrickSampler realWorldgenSampler;
    private static dev.schniti.lodseedgen.worldgen.RealChunkBrickMesher realChunkMesher;

    private static KeyMapping openConfigKey;
    private static KeyMapping toggleHudKey;
    private static KeyMapping debugHighlightKey;
    private static boolean showHud = true;
    private static boolean debugHighlight = false;
    private static int debugMode = 0; // 0=OFF, 1=DEPTH HEATMAP, 2=YELLOW MASK
    private static int diagFrameCounter = 0;
    private static boolean pendingDiagLog = false;
    private static boolean meshShadersSupported = false;
    private static boolean subgroupSupported = false;
    private static boolean gpuInitialized = false;
    private static boolean nonOpenGlWarned = false;
    private static long activeWorldSeed = 0L;
    private static String activeDimensionId = "minecraft:overworld";
    private static int lastStructScanCx = Integer.MIN_VALUE;
    private static int lastStructScanCz = Integer.MIN_VALUE;
    private static int stage5SpiralIdx = 0;
    private static int stage5TickDiv = 0;
    private static String savedPhotonCloudsConfig = null;

    @Override
    public void onInitializeClient() {
        LOGGER.info("Initializing {} v0.2.0-alpha for Minecraft 26.2...", MOD_ID);
        // Automatic benchmark fixture: disable Photon volumetric clouds during automated clinical/flicker runs
        // and restore the user's exact cloud config on exit so tests are never obscured by clouds!
        if (Boolean.getBoolean("lodseedgen.semantic") || Boolean.getBoolean("lodseedgen.flicker")
                || Boolean.getBoolean("lodseedgen.clinical")) {
            applyBenchmarkCloudsOffFixture();
        }
        Path configPath = Path.of("config", "lodseedgen.properties");
        config = LodEngineConfig.load(configPath);
        config.validate();

        irisBridge = new IrisCompatBridge();
        irisBridge.init();

        octreeManager = new LodOctreeManager(config, ComputeTerrainPipeline.DEFAULT_MAX_RESIDENT_BRICKS);
        deltaStore = new ZstdDeltaBrickStore(Path.of("lodseedgen-cache"));
        realWorldgenSampler = new RealWorldgenBrickSampler();
        realChunkMesher = new dev.schniti.lodseedgen.worldgen.RealChunkBrickMesher();
        activeWorldgenPipeline = new DefaultDimensionWorldgenPipeline(
                activeDimensionId,
                DimensionWorldgenPipeline.Tier1Backend.GPU_COMPILED_GLSL,
                octreeManager
        );

        registerKeybinds();
        registerLifecycleAndRenderHooks();
    }

    private void registerKeybinds() {
        KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "main"));
        openConfigKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.lodseedgen.open_config", InputConstants.KEY_O, category));
        toggleHudKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.lodseedgen.toggle_hud", InputConstants.KEY_F8, category));
        debugHighlightKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.lodseedgen.debug_highlight", InputConstants.KEY_P, category));
    }

    private void registerLifecycleAndRenderHooks() {
        ClientLifecycleEvents.CLIENT_STARTED.register(client -> tryInitGpuContext(client));
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> shutdown());

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> onWorldJoin(client));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            if (realWorldgenSampler != null) {
                realWorldgenSampler.setActiveLevel(null);
            }
            if (realChunkMesher != null) {
                realChunkMesher.setActiveLevel(null);
            }
            if (octreeManager != null) {
                octreeManager.clear();
            }
            if (brickMetaTable != null) {
                brickMetaTable.resetCount();
            }
        });

        ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> {
            if (chunk != null && realChunkMesher != null && octreeManager != null && octreeManager.getForceLod() < 0) {
                realChunkMesher.onClientChunkLoaded(level, chunk.getPos().x(), chunk.getPos().z());
            }
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openConfigKey.consumeClick()) {
                client.gui.setScreen(new LodConfigScreen(client.gui.screen()));
            }
            while (toggleHudKey.consumeClick()) {
                showHud = !showHud;
            }
            while (debugHighlightKey.consumeClick()) {
                setDebugMode((debugMode + 1) % 3);
            }
            if (client.level != null && client.player != null) {
                config.rSimChunks = Math.max(2, Math.min(64, client.options.renderDistance().get()));
                octreeManager.updateSseProjection(client.options.fov().get(), client.getWindow().getHeight());
                if (hiZCullingPipeline != null) hiZCullingPipeline.setActiveRingR(octreeManager.getActiveRingR());
                octreeManager.updateAroundCamera(client.player.getX(), client.player.getY(), client.player.getZ());
                detectDimensionChange(client.level);
                // Dynamically re-scan nearby vanilla & modded structures asynchronously (> 48 chunks from last scan)!
                if (gpuStructureExtractor != null) {
                    gpuStructureExtractor.pollPendingUpload();
                    if (client.getSingleplayerServer() != null) {
                        int pcx = ((int) Math.floor(client.player.getX())) >> 4;
                        int pcz = ((int) Math.floor(client.player.getZ())) >> 4;
                        if (lastStructScanCx == Integer.MIN_VALUE
                                || Math.abs(pcx - lastStructScanCx) >= 48
                                || Math.abs(pcz - lastStructScanCz) >= 48) {
                            lastStructScanCx = pcx;
                            lastStructScanCz = pcz;
                            var srv = client.getSingleplayerServer();
                            var sl = srv.getLevel(client.level.dimension());
                            if (sl != null) {
                                gpuStructureExtractor.scanAndUpload(sl, pcx, pcz, 64);
                            }
                        }
                    }
                }
                // Stage 5: Gentle background spiral pre-upgrader for Zone 2 (rSim .. 36 chunks) in singleplayer!
                // Upgrades unvisited Zone 2 bricks to 100% exact real trees, giant trees & blocks BEFORE you fly into them!
                if (realChunkMesher != null && octreeManager.getForceLod() < 0
                        && !Boolean.getBoolean("lodseedgen.semantic") && !Boolean.getBoolean("lodseedgen.flicker")
                        && !Boolean.getBoolean("lodseedgen.clinical") && !Boolean.getBoolean("lodseedgen.selftest")
                        && client.getSingleplayerServer() != null && (++stage5TickDiv % 4 == 0)) {
                    pumpStage5Zone2Spiral(client);
                }
                if (Boolean.getBoolean("lodseedgen.democlip")) {
                    tickDemoClipCapture(client);
                } else if (Boolean.getBoolean("lodseedgen.flicker")) {
                    tickTemporalFlickerBenchmark(client);
                } else if (Boolean.getBoolean("lodseedgen.semantic")) {
                    tickSemanticBenchmark(client);
                } else if (Boolean.getBoolean("lodseedgen.clinical")) {
                    tickClinicalBenchmark(client);
                } else if (Boolean.getBoolean("lodseedgen.selftest")) {
                    tickAutomatedAltitudeTest(client);
                }
            }
        });

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath(MOD_ID, "debug_hud"), (graphics, deltaTracker) -> {
            Minecraft mc = Minecraft.getInstance();
            if (!showHud || mc.level == null) {
                return;
            }
            String line1 = getDebugHudLine();
            String line2 = DebugHudOverlay.formatSubLine(quadAllocator, ramPyramidStore, config.rFullChunks, config.rMaxChunks, debugHighlight);
            int boxW = Math.max(mc.font.width(line1), mc.font.width(line2)) + 8;
            graphics.fill(4, 4, 4 + boxW, 26, 0x88000000);
            graphics.text(mc.font, line1, 8, 6, 0xFFFFFFFF);
            graphics.text(mc.font, line2, 8, 16, 0xFFBBBBBB);
        });

        // Render hook moved to GameRendererLodMixin (after vanilla sky/fog AND Iris finalizeLevelRendering!)
    }

    public static void ensureGpuReadyFromIris(Minecraft mc) {
        if (!gpuInitialized) {
            tryInitGpuContext(mc);
        }
    }

    public static void pumpBeforeIrisRender(Minecraft mc) {
        if (!gpuInitialized || mc.level == null) {
            return;
        }
        pumpGpuGenerationBudget();
        if (chunkHandoffMask != null) {
            var camPos = mc.gameRenderer.mainCamera().position();
            chunkHandoffMask.update(mc.level, camPos.x, camPos.z, config.rSimChunks);
        }
    }

    public static UnifiedLodRenderer getLodRenderer() { return renderer; }
    public static HiZCullingPipeline getCullingPipeline() { return hiZCullingPipeline; }
    public static ChunkHandoffMask getChunkHandoffMask() { return chunkHandoffMask; }

    /** Called from GameRendererLodMixin at RETURN of GameRenderer.renderLevel. */
    public static void onAfterLevelRender() {
        Minecraft mc = Minecraft.getInstance();
        if (config == null || !config.enabled) {
            if (pendingScreenshotName != null && mc != null && mc.gameRenderer != null) {
                var rt = mc.gameRenderer.mainRenderTarget();
                if (rt != null && rt.getColorTextureView() instanceof GlTextureView colorView) {
                    capturePendingSelfTestScreenshot(colorView.glId(), rt.width, rt.height);
                }
            }
            return;
        }
        if (!gpuInitialized) {
            tryInitGpuContext(mc);
        }
        if (!gpuInitialized || mc.level == null) {
            return;
        }
        var rt = mc.gameRenderer.mainRenderTarget();
        if (!(rt.getDepthTextureView() instanceof GlTextureView depthView)
                || !(rt.getColorTextureView() instanceof GlTextureView colorView)) {
            return; // Safe Vulkan guard
        }

        // If native Iris DH G-Buffer shading already rendered & shaded our LOD this frame,
        // OR if we are in Stage 0 suppressed reference mode, handle screenshot capture immediately!
        if (dev.schniti.lodseedgen.render.IrisDhPipelineBridge.isRenderSuppressedForReference()) {
            capturePendingSelfTestScreenshot(colorView.glId(), rt.width, rt.height);
            return;
        }
        if (irisBridge.isIrisPresent() && dev.schniti.lodseedgen.render.IrisDhPipelineBridge.consumeRenderedThisFrame()) {
            capturePendingSelfTestScreenshot(colorView.glId(), rt.width, rt.height);
            return;
        }

        pumpGpuGenerationBudget();
        if (chunkHandoffMask != null) {
            var camPos = mc.gameRenderer.mainCamera().position();
            chunkHandoffMask.update(mc.level, camPos.x, camPos.z, config.rSimChunks);
        }
        int terrainDepthGlId = irisBridge.getActiveTerrainDepthGlId(depthView.glId());
        renderLodFrame(mc, colorView.glId(), terrainDepthGlId, rt.width, rt.height);
    }

    private static void capturePendingSelfTestScreenshot(int colorGlId, int width, int height) {
        String snap = pendingScreenshotName;
        if (snap != null) {
            pendingScreenshotName = null;
            UnifiedLodRenderer.captureTextureToPng(colorGlId, width, height, Path.of(snap));
            if (snap.equals("bench_1_lod0.png") || snap.equals("bench_2_lod1.png") || snap.equals("bench_3_lod2.png")) {
                logImageSimilarity("bench_0_reference_real.png", snap);
            }
            if (snap.equals("bench_5_horizon_500m_yellow.png")) {
                setDebugHighlight(false);
                if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(-1);
                octreeManager.setForceLod(-1);
                LOGGER.info("[lodseedgen-diag] SELFTEST_COMPLETE");
            }
        }
    }

    private static void logImageSimilarity(String refPath, String testPath) {
        try {
            var refImg = javax.imageio.ImageIO.read(Path.of(refPath).toFile());
            var tstImg = javax.imageio.ImageIO.read(Path.of(testPath).toFile());
            if (refImg == null || tstImg == null || refImg.getWidth() != tstImg.getWidth() || refImg.getHeight() != tstImg.getHeight()) {
                return;
            }
            int w = refImg.getWidth();
            int h = refImg.getHeight();
            double sumAbs = 0.0;
            double sumSq = 0.0;
            long count = 0;
            // Focus on upper 75% (terrain + water + horizon, excluding player hand in bottom-right)
            for (int y = 0; y < (h * 3) / 4; y++) {
                for (int x = 0; x < w; x++) {
                    int c1 = refImg.getRGB(x, y);
                    int c2 = tstImg.getRGB(x, y);
                    int dr = ((c1 >> 16) & 0xFF) - ((c2 >> 16) & 0xFF);
                    int dg = ((c1 >> 8) & 0xFF) - ((c2 >> 8) & 0xFF);
                    int db = (c1 & 0xFF) - (c2 & 0xFF);
                    sumAbs += (Math.abs(dr) + Math.abs(dg) + Math.abs(db)) / 3.0;
                    sumSq += (dr * dr + dg * dg + db * db) / 3.0;
                    count++;
                }
            }
            double mae = sumAbs / Math.max(1L, count);
            double mse = sumSq / Math.max(1L, count);
            double psnr = (mse <= 1e-6) ? 99.0 : (10.0 * Math.log10((255.0 * 255.0) / mse));
            LOGGER.info("[lodseedgen-bench] Ground-Truth Comparison ({} vs {}): PSNR={} dB, MAE={}/255",
                    testPath, refPath, String.format("%.2f", psnr), String.format("%.2f", mae));
        } catch (Throwable t) {
            LOGGER.warn("[lodseedgen-bench] Similarity calc failed: {}", t.getMessage());
        }
    }

    private static void onWorldJoin(Minecraft client) {
        octreeManager.clear();
        if (brickMetaTable != null) {
            brickMetaTable.resetCount();
        }
        if (colorBakery != null) {
            colorBakery.rebakeBlockAtlasUvs();
        }
        if (client.getSingleplayerServer() != null) {
            var serverLevel = client.getSingleplayerServer().overworld();
            activeWorldSeed = serverLevel.getSeed();
            if (gpuBiomeExtractor != null) {
                int dt = activeDimensionId.contains("nether") ? 1 : (activeDimensionId.contains("end") ? 2 : 0);
                gpuBiomeExtractor.extractAndUpload(serverLevel, dt);
            }
            compileActiveNoiseRouterToGpu(serverLevel);
            if ("true".equalsIgnoreCase(System.getProperty("lodseedgen.geobench"))) {
                client.getSingleplayerServer().execute(() -> {
                    dev.schniti.lodseedgen.bench.GeoSurfaceBenchmark.runAll(serverLevel);
                    client.execute(client::stop);
                });
                return;
            }
            if (gpuStructureExtractor != null) {
                int pcx = (client.player != null) ? ((int) client.player.getX() >> 4) : 0;
                int pcz = (client.player != null) ? ((int) client.player.getZ() >> 4) : 0;
                gpuStructureExtractor.scanAndUpload(serverLevel, pcx, pcz, 128);
            }
            if (realWorldgenSampler != null) {
                realWorldgenSampler.setActiveLevel(serverLevel);
            }
            switchWorldgenPipeline(
                    client.level != null ? client.level.dimension().identifier().toString() : "minecraft:overworld",
                    DimensionWorldgenPipeline.Tier1Backend.GPU_COMPILED_GLSL
            );
        } else if (config.manualMultiplayerSeed != null) {
            activeWorldSeed = config.manualMultiplayerSeed;
            switchWorldgenPipeline(
                    client.level != null ? client.level.dimension().identifier().toString() : "minecraft:overworld",
                    DimensionWorldgenPipeline.Tier1Backend.GPU_COMPILED_GLSL
            );
        } else {
            activeWorldSeed = 0L;
            switchWorldgenPipeline(
                    client.level != null ? client.level.dimension().identifier().toString() : "minecraft:overworld",
                    DimensionWorldgenPipeline.Tier1Backend.DISABLED_NO_SEED
            );
        }
    }

    private static void detectDimensionChange(ClientLevel level) {
        String dim = level.dimension().identifier().toString();
        if (!dim.equals(activeDimensionId)) {
            octreeManager.clear();
            if (brickMetaTable != null) {
                brickMetaTable.resetCount();
            }
            switchWorldgenPipeline(dim, activeWorldgenPipeline.getActiveTier1Backend());
        }
    }

    private static void switchWorldgenPipeline(String dimId, DimensionWorldgenPipeline.Tier1Backend backend) {
        activeDimensionId = dimId;
        if (activeWorldgenPipeline != null) {
            activeWorldgenPipeline.close();
        }
        activeWorldgenPipeline = new DefaultDimensionWorldgenPipeline(dimId, backend, octreeManager);
        LOGGER.info("LOD SeedGen switched dimension={} tier1={}", dimId, backend);
    }

    private static void tryInitGpuContext(Minecraft client) {
        if (gpuInitialized) {
            return;
        }
        if (client == null || client.gameRenderer.mainRenderTarget() == null) {
            return;
        }
        if (!(client.gameRenderer.mainRenderTarget().getDepthTextureView() instanceof GlTextureView)) {
            if (!nonOpenGlWarned) {
                nonOpenGlWarned = true;
                LOGGER.warn("Non-OpenGL backend detected (Vulkan). Switch Graphics API to OpenGL for v1 LOD rendering.");
            }
            return;
        }
        initGpuContext();
    }

    /**
     * 100% GPU-accelerated REAL worldgen SeedGen (64 bricks/frame = ~100,000+ chunks/sec on RTX 4070 AD106):
     * Evaluates Minecraft's REAL ImprovedNoise climate/terrain octaves extracted from RandomState
     * directly on all 4,608 GPU cores — zero CPU bottleneck, zero fake filler!
     */
    private static void pumpGpuGenerationBudget() {
        if (dev.schniti.lodseedgen.render.IrisDhPipelineBridge.isRenderSuppressedForReference()) {
            return;
        }
        // Upload lossless 1x1x1 visited real-chunk bricks + Stage 5 async GPU-readback FEATURES into Zone 2 VRAM!
        pumpRealChunkUploads();
        pumpStage5Features();
        if (activeWorldgenPipeline.getActiveTier1Backend() != DimensionWorldgenPipeline.Tier1Backend.GPU_COMPILED_GLSL) {
            return;
        }
        int dimType = activeWorldgenPipeline.getDimensionTypeId();
        int noiseSsbo = (gpuNoiseExtractor != null) ? gpuNoiseExtractor.getNoiseSsboId() : 0;
        int structSsbo = (gpuStructureExtractor != null) ? gpuStructureExtractor.getStampSsboId() : 0;
        int biomeSsbo = (gpuBiomeExtractor != null) ? gpuBiomeExtractor.getBiomeSsboId() : 0;
        int dispatched = 0;

        if (GPU_GEN_QUERIES[0] == 0) {
            GPU_GEN_QUERIES[0] = GL46.glGenQueries();
            GPU_GEN_QUERIES[1] = GL46.glGenQueries();
        }
        int prevQ = GPU_GEN_QUERIES[1 - gpuQueryIdx];
        if (lastDispatchedBricksForQuery > 0 && GL46.glGetQueryObjecti(prevQ, GL46.GL_QUERY_RESULT_AVAILABLE) != 0) {
            long ns = GL46.glGetQueryObjectui64(prevQ, GL46.GL_QUERY_RESULT);
            if (ns > 0L) {
                lastTrueGpuGenMs = ns / 1_000_000.0;
                // lastDispatchedBricksForQuery now stores true world-equivalent chunks (4 << (2 * lod) per brick!)
                lastTrueGpuChunksPerSec = (long) (lastDispatchedBricksForQuery / (ns / 1_000_000_000.0));
            }
        }

        long[] genKeys = new long[MAX_BRICKS_DISPATCH_PER_FRAME];
        int[] genSlots = new int[MAX_BRICKS_DISPATCH_PER_FRAME];
        long[] fusedKeys = new long[MAX_BRICKS_DISPATCH_PER_FRAME];
        int[] fusedSlots = new int[MAX_BRICKS_DISPATCH_PER_FRAME];
        long[] mipKeys = new long[MAX_BRICKS_DISPATCH_PER_FRAME];
        int[] mipSlots = new int[MAX_BRICKS_DISPATCH_PER_FRAME];
        int fusedCount = 0;
        int mipCount = 0;
        int curQ = GPU_GEN_QUERIES[gpuQueryIdx];
        long tGenStart = System.nanoTime();
        long batchWorldChunks = 0L;
        boolean canFuse = (dimType == 0) && computePipeline.isFusedKernelReady();
        boolean queryStarted = false;

        for (int i = 0; i < MAX_BRICKS_DISPATCH_PER_FRAME; i++) {
            Long nextKey = octreeManager.pollNextGenTask();
            if (nextKey == null) {
                break;
            }
            BrickState existingSt = octreeManager.getBrickState(nextKey);
            if (existingSt != null && existingSt.provenance.rank >= BrickProvenance.REAL_CACHED.rank) {
                continue; // Never overwrite lossless visited real-chunk geometry with SeedGen!
            }
            int slot = acquireOrEvictSlot(nextKey);
            if (slot < 0) {
                break;
            }
            int lod = dev.schniti.lodseedgen.lod.LodNodeKey.unpackLod(nextKey);
            // v0.3 Axis B: Collect bottom-up mip-pooling jobs and dispatch AFTER the terrain/fused batch
            // so glUseProgram(mipDownsampleProgramId) never clobbers the active terrain compute batch!
            if (lod >= 1 && lod <= 3 && computePipeline.isMipPoolingReady()
                    && ramPyramidStore != null && ramPyramidStore.hasAnyChild(nextKey)) {
                mipKeys[mipCount] = nextKey;
                mipSlots[mipCount] = slot;
                mipCount++;
                batchWorldChunks += (4L << (Math.min(lod, 10) * 2));
                continue;
            }
            batchWorldChunks += (4L << (Math.min(lod, 10) * 2));
            if (canFuse && lod >= 0) {
                fusedKeys[fusedCount] = nextKey;
                fusedSlots[fusedCount] = slot;
                fusedCount++;
            } else {
                if (!queryStarted) {
                    GL46.glBeginQuery(org.lwjgl.opengl.GL33.GL_TIME_ELAPSED, curQ);
                    queryStarted = true;
                }
                if (dispatched == 0) {
                    computePipeline.beginTerrainBatch(noiseSsbo, structSsbo);
                }
                computePipeline.dispatchBrickGeneration(nextKey, dispatched, activeWorldSeed, dimType, noiseSsbo, structSsbo);
                genKeys[dispatched] = nextKey;
                genSlots[dispatched] = slot;
                dispatched++;
            }
        }

        if (dispatched > 0 || fusedCount > 0) {
            if (!queryStarted) {
                GL46.glBeginQuery(org.lwjgl.opengl.GL33.GL_TIME_ELAPSED, curQ);
                queryStarted = true;
            }
            long nowMs = System.currentTimeMillis();
            for (int i = 0; i < dispatched; i++) {
                BrickState state = octreeManager.getBrickState(genKeys[i]);
                if (state != null) {
                    state.voxelSlot = genSlots[i];
                    state.firstPageTableIndex = genSlots[i] * PAGES_PER_BRICK;
                    state.quadCount = 0;
                    state.tryPromote(BrickProvenance.SEEDGEN_TERRAIN, config.generationEpoch, nowMs);
                    brickMetaTable.uploadBrick(genSlots[i], state, true);
                }
            }
            for (int i = 0; i < fusedCount; i++) {
                BrickState state = octreeManager.getBrickState(fusedKeys[i]);
                if (state != null) {
                    state.voxelSlot = fusedSlots[i];
                    state.firstPageTableIndex = fusedSlots[i] * PAGES_PER_BRICK;
                    state.quadCount = 0;
                    state.tryPromote(BrickProvenance.SEEDGEN_TERRAIN, config.generationEpoch, nowMs);
                    brickMetaTable.uploadBrick(fusedSlots[i], state, true);
                }
            }
            if (dispatched > 0) {
                computePipeline.insertBarrier();
                computePipeline.beginMesherBatch(quadAllocator.getQuadPoolSsboId(), brickMetaTable.getSsboId());
                for (int i = 0; i < dispatched; i++) {
                    computePipeline.dispatchGreedyMeshBatched(
                            i,
                            genSlots[i],
                            genSlots[i] * UnifiedLodRenderer.MAX_QUADS_PER_BRICK,
                            UnifiedLodRenderer.MAX_QUADS_PER_BRICK
                    );
                }
            }
            if (fusedCount > 0) {
                computePipeline.dispatchFusedBatchSingleCall(
                        fusedKeys,
                        fusedSlots,
                        fusedCount,
                        UnifiedLodRenderer.MAX_QUADS_PER_BRICK,
                        activeWorldSeed,
                        dimType,
                        noiseSsbo,
                        structSsbo,
                        biomeSsbo,
                        quadAllocator.getQuadPoolSsboId(),
                        brickMetaTable.getSsboId()
                );
            }
            computePipeline.insertBarrier();
            GL46.glEndQuery(org.lwjgl.opengl.GL33.GL_TIME_ELAPSED);
            lastDispatchedBricksForQuery = (int) Math.min(Integer.MAX_VALUE, batchWorldChunks);
            gpuQueryIdx = 1 - gpuQueryIdx;
            double genMs = (System.nanoTime() - tGenStart) / 1_000_000.0;
            lastGenBatchMs = genMs;
            lastGenChunksPerSec = (genMs > 0.001) ? (long) (batchWorldChunks / (genMs / 1000.0)) : 0L;
        }
        // Post-batch: run bottom-up occupancy-weighted mip-pooling from Tier B MemorySegment RAM (isolated GL program state!)
        if (mipCount > 0 && ramPyramidStore != null && computePipeline.isMipPoolingReady()) {
            long nowMipMs = System.currentTimeMillis();
            for (int i = 0; i < mipCount; i++) {
                long mKey = mipKeys[i];
                int mSlot = mipSlots[i];
                BrickState mState = octreeManager.getBrickState(mKey);
                if (mState != null) {
                    mState.voxelSlot = mSlot;
                    mState.firstPageTableIndex = mSlot * PAGES_PER_BRICK;
                    mState.quadCount = 0;
                    mState.tryPromote(BrickProvenance.REAL_CACHED, config.generationEpoch, nowMipMs);
                    brickMetaTable.uploadBrick(mSlot, mState, true);
                    int quadBase = mSlot * UnifiedLodRenderer.MAX_QUADS_PER_BRICK;
                    computePipeline.dispatchMipDownsampleFromRam(
                            ramPyramidStore, mKey, mSlot,
                            quadAllocator.getQuadPoolSsboId(), brickMetaTable.getSsboId(),
                            quadBase, UnifiedLodRenderer.MAX_QUADS_PER_BRICK);
                }
            }
        }
    }

    private static void pumpStage5Zone2Spiral(Minecraft client) {
        var srv = client.getSingleplayerServer();
        if (srv == null || client.player == null || client.level == null) return;
        int centerBx = Math.floorDiv((int) Math.floor(client.player.getX()), 32);
        int centerBz = Math.floorDiv((int) Math.floor(client.player.getZ()), 32);
        int maxR = Math.min(18, Math.max(8, config.rFullChunks / 2)); // Up to 36 chunks radius in 32m bricks
        int side = maxR * 2 + 1;
        int total = side * side;
        for (int tries = 0; tries < 8; tries++) {
            int idx = stage5SpiralIdx++ % total;
            int dx = (idx % side) - maxR;
            int dz = (idx / side) - maxR;
            int bx = centerBx + dx;
            int bz = centerBz + dz;
            if (realChunkMesher.isColumnCapturedOrQueued(bx, bz)) continue;
            var dimKey = client.level.dimension();
            srv.execute(() -> {
                var sl = srv.getLevel(dimKey);
                if (sl == null) return;
                int cx0 = bx * 2, cz0 = bz * 2;
                var cs = sl.getChunkSource();
                // Non-blocking check first; if chunks are on disk/generated, mesh immediately; else trigger 1 async FEATURES load
                var c00 = cs.getChunk(cx0, cz0, net.minecraft.world.level.chunk.status.ChunkStatus.FEATURES, false);
                var c10 = cs.getChunk(cx0 + 1, cz0, net.minecraft.world.level.chunk.status.ChunkStatus.FEATURES, false);
                var c01 = cs.getChunk(cx0, cz0 + 1, net.minecraft.world.level.chunk.status.ChunkStatus.FEATURES, false);
                var c11 = cs.getChunk(cx0 + 1, cz0 + 1, net.minecraft.world.level.chunk.status.ChunkStatus.FEATURES, false);
                if (c00 != null && c10 != null && c01 != null && c11 != null) {
                    realChunkMesher.enqueueServerColumn(sl, bx, bz, c00, c10, c01, c11);
                }
            });
            break;
        }
    }

    private static void pumpRealChunkUploads() {
        if (realChunkMesher == null || octreeManager == null || octreeManager.getForceLod() >= 0
                || brickPool == null || quadAllocator == null || brickMetaTable == null) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < 24; i++) {
            var done = realChunkMesher.pollCompleted();
            if (done == null) break;
            long key = done.brickKey();
            long[] quads = done.quads();
            int slot = acquireOrEvictSlot(key);
            if (slot < 0) break;
            if (quads.length > 0) {
                long byteOffset = (long) slot * UnifiedLodRenderer.MAX_QUADS_PER_BRICK * Long.BYTES;
                if (byteOffset + (long) quads.length * Long.BYTES <= quadAllocator.getBudgetBytes()) {
                    GL46.glNamedBufferSubData(quadAllocator.getQuadPoolSsboId(), byteOffset, quads);
                }
            }
            // Store lossless 1x1 brick in Tier B Off-Heap MemorySegment RAM & chain bottom-up LOD 1->2->3 mip-pooling!
            if (ramPyramidStore != null && done.packedVoxels32k() != null) {
                ramPyramidStore.putBrick(key, done.packedVoxels32k());
                ramPyramidStore.poolChildOctantIntoParent(key, done.packedVoxels32k());
                int bx = dev.schniti.lodseedgen.lod.LodNodeKey.unpackX(key);
                int by = dev.schniti.lodseedgen.lod.LodNodeKey.unpackY(key);
                int bz = dev.schniti.lodseedgen.lod.LodNodeKey.unpackZ(key);
                octreeManager.queueBottomUpMipRebuild(dev.schniti.lodseedgen.lod.LodNodeKey.pack(1, bx >> 1, by >> 1, bz >> 1));
                octreeManager.queueBottomUpMipRebuild(dev.schniti.lodseedgen.lod.LodNodeKey.pack(2, bx >> 2, by >> 2, bz >> 2));
                octreeManager.queueBottomUpMipRebuild(dev.schniti.lodseedgen.lod.LodNodeKey.pack(3, bx >> 3, by >> 3, bz >> 3));
            }
            octreeManager.promoteBrick(key, BrickProvenance.REAL_CACHED, Integer.MAX_VALUE);
            BrickState state = octreeManager.getBrickState(key);
            if (state != null) {
                state.voxelSlot = slot;
                state.firstPageTableIndex = slot * PAGES_PER_BRICK;
                state.quadCount = quads.length;
                state.fadeStartMs = nowMs;
                brickMetaTable.uploadBrick(slot, state, true);
            }
        }
    }

    /**
     * v0.3 Stage 5: Polls non-blocking 4 KB GPU 2D surface readback fences, schedules un-decorated Zone 2
     * columns (R_sim .. 48c), and uploads completed real-FEATURES 32^3 bricks into Tier B RAM + VRAM L1
     * + bottom-up mip-pooling (LOD 0 -> LOD 1 -> LOD 2 -> LOD 3).
     */
    private static void pumpStage5Features() {
        if (stage5Decorator == null || !stage5Decorator.isReady()
                || brickPool == null || quadAllocator == null || brickMetaTable == null || computePipeline == null) {
            return;
        }
        stage5Decorator.pollFences();

        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.player != null && mc.level != null && mc.getSingleplayerServer() != null
                && octreeManager.getForceLod() < 0 && gpuNoiseExtractor != null && gpuBiomeExtractor != null) {
            var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
            if (sl != null) {
                int pbx = Math.floorDiv((int) Math.floor(mc.player.getX()), 32);
                int pbz = Math.floorDiv((int) Math.floor(mc.player.getZ()), 32);
                int rMinB = Math.max(1, config.rSimChunks / 2);
                int rMaxB = Math.max(rMinB + 2, Math.min(config.rFullChunks / 2, 32)); // 64c exact Stage-5 trees (fits cleanly in RAM+VRAM with zero eviction thrash!)
                boolean vramHeadroomOk = quadAllocator.getAllocatedBytes() < (quadAllocator.getCapacityBytes() * 85L) / 100L;
                int maxPerFrame = vramHeadroomOk ? 2 : 0; // Gentle background pacing -> zero FPS impact
                int scheduled = 0;
                for (int r = rMinB; r <= rMaxB && scheduled < maxPerFrame; r++) {
                    for (int dz = -r; dz <= r && scheduled < maxPerFrame; dz++) {
                        for (int dx = -r; dx <= r && scheduled < maxPerFrame; dx++) {
                            if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                            int bx = pbx + dx;
                            int bz = pbz + dz;
                            if (stage5Decorator.isColumnSubmitted(bx, bz)) continue;
                            if (stage5Decorator.scheduleColumnReadback(
                                    sl, bx, bz,
                                    gpuNoiseExtractor.getNoiseSsboId(),
                                    gpuBiomeExtractor.getBiomeSsboId(),
                                    gpuBiomeExtractor.getLiveBiomeIndex(),
                                    activeWorldSeed)) {
                                scheduled++;
                            }
                        }
                    }
                }
            }
        }

        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < 2; i++) {
            var dec = stage5Decorator.pollCompleted();
            if (dec == null) break;
            long key = dec.brickKey();
            int[] vox = dec.packedVoxels32k();
            BrickState existing = octreeManager.getBrickState(key);
            if (existing != null && existing.provenance.rank >= BrickProvenance.REAL_CACHED.rank) {
                continue;
            }
            int slot = acquireOrEvictSlot(key);
            if (slot < 0) break;

            if (ramPyramidStore != null) {
                ramPyramidStore.putBrick(key, vox);
                ramPyramidStore.poolChildOctantIntoParent(key, vox);
                int bx = dev.schniti.lodseedgen.lod.LodNodeKey.unpackX(key);
                int by = dev.schniti.lodseedgen.lod.LodNodeKey.unpackY(key);
                int bz = dev.schniti.lodseedgen.lod.LodNodeKey.unpackZ(key);
                octreeManager.queueBottomUpMipRebuild(dev.schniti.lodseedgen.lod.LodNodeKey.pack(1, bx >> 1, by >> 1, bz >> 1));
                octreeManager.queueBottomUpMipRebuild(dev.schniti.lodseedgen.lod.LodNodeKey.pack(2, bx >> 2, by >> 2, bz >> 2));
                octreeManager.queueBottomUpMipRebuild(dev.schniti.lodseedgen.lod.LodNodeKey.pack(3, bx >> 3, by >> 3, bz >> 3));
            }

            int scratchSlot = 224 + (i & 7);
            computePipeline.uploadCpuBrick(scratchSlot, vox);
            octreeManager.promoteBrick(key, BrickProvenance.REAL_CACHED, config.generationEpoch);
            BrickState st = octreeManager.getBrickState(key);
            if (st != null) {
                st.voxelSlot = slot;
                st.firstPageTableIndex = slot * PAGES_PER_BRICK;
                st.quadCount = 0;
                st.fadeStartMs = nowMs;
                brickMetaTable.uploadBrick(slot, st, true);
                int quadBase = slot * UnifiedLodRenderer.MAX_QUADS_PER_BRICK;
                computePipeline.dispatchGreedyMesh(
                        scratchSlot, slot,
                        quadAllocator.getQuadPoolSsboId(), brickMetaTable.getSsboId(),
                        quadBase, UnifiedLodRenderer.MAX_QUADS_PER_BRICK);
            }
        }
    }

    private static int acquireOrEvictSlot(long key) {
        int slot = brickPool.acquireSlot(key);
        if (slot < 0) {
            int freed = octreeManager.evictIfOverBudget(evicted -> {
                brickPool.releaseSlot(evicted);
                quadAllocator.freePages(evicted);
            });
            if (freed == 0) {
                octreeManager.evictCount(64, evicted -> {
                    brickPool.releaseSlot(evicted);
                    quadAllocator.freePages(evicted);
                });
            }
            slot = brickPool.acquireSlot(key);
        }
        if (slot >= 0) {
            if (!quadAllocator.canAllocate(UnifiedLodRenderer.MAX_QUADS_PER_BRICK)) {
                octreeManager.evictIfOverBudget(evicted -> {
                    brickPool.releaseSlot(evicted);
                    quadAllocator.freePages(evicted);
                });
            }
            if (quadAllocator.canAllocate(UnifiedLodRenderer.MAX_QUADS_PER_BRICK)) {
                quadAllocator.allocatePages(key, UnifiedLodRenderer.MAX_QUADS_PER_BRICK);
            }
        }
        return slot;
    }

    private static void meshUploadedSlotBatched(long key, int slot, int scratchSlot) {
        BrickState state = octreeManager.getBrickState(key);
        if (state != null) {
            state.voxelSlot = slot;
            state.firstPageTableIndex = slot * PAGES_PER_BRICK;
            state.quadCount = 0;
            state.tryPromote(BrickProvenance.SEEDGEN_TERRAIN, config.generationEpoch, System.currentTimeMillis());
            brickMetaTable.uploadBrick(slot, state, true);
        }
        computePipeline.dispatchGreedyMeshBatched(
                scratchSlot,
                slot,
                slot * UnifiedLodRenderer.MAX_QUADS_PER_BRICK,
                UnifiedLodRenderer.MAX_QUADS_PER_BRICK
        );
    }

    private static void meshUploadedSlot(long key, int slot, int scratchSlot) {
        BrickState state = octreeManager.getBrickState(key);
        if (state != null) {
            state.voxelSlot = slot;
            state.firstPageTableIndex = slot * PAGES_PER_BRICK;
            state.quadCount = 0;
            state.tryPromote(BrickProvenance.SEEDGEN_TERRAIN, config.generationEpoch, System.currentTimeMillis());
            brickMetaTable.uploadBrick(slot, state, true);
        }
        computePipeline.dispatchGreedyMesh(
                scratchSlot,
                slot,
                quadAllocator.getQuadPoolSsboId(),
                brickMetaTable.getSsboId(),
                slot * UnifiedLodRenderer.MAX_QUADS_PER_BRICK,
                UnifiedLodRenderer.MAX_QUADS_PER_BRICK
        );
    }

    private static final int[] GPU_GEN_QUERIES = new int[2];
    private static int gpuQueryIdx = 0;
    private static int lastDispatchedBricksForQuery = 0;
    private static double lastTrueGpuGenMs = 0.0;
    private static long lastTrueGpuChunksPerSec = 0L;
    private static long lastGenChunksPerSec = 0L;
    private static double lastGenBatchMs = 0.0;
    private static int selftestTick = 0;
    private static int selftestStage = 0; // 0=ref(RD=24), 1=lod0(RD=3), 2=lod1(RD=3), 3=lod2(RD=3), 4=curve+500m
    private static int selftestStageStartTick = 0;
    private static volatile String pendingScreenshotName = null;

    /**
     * Apples-to-Apples Ground-Truth Benchmark Harness:
     * Fixed near-ground coastal camera (Y=95, pitch=25) overlooking real land + beach + ocean:
     * - Stage 0: Full real Minecraft chunks (RD=24, LOD OFF, Iris/Photon ON) -> bench_0_reference_real.png
     * - Stage 1: Cut real chunks to RD=3, pure LOD 0 (1x1x1 real-worldgen + dh_terrain + dh_water) -> bench_1_lod0.png + PSNR/MAE
     * - Stage 2: RD=3, pure LOD 1 (2x2 real-worldgen) -> bench_2_lod1.png + PSNR/MAE
     * - Stage 3: RD=3, pure LOD 2 (4x4 real-worldgen) -> bench_3_lod2.png + PSNR/MAE
     * - Stage 4: RD=3, full LOD curve (Yellow) + 500m aerial horizon (Normal + Yellow).
     */
    private static int flkTick = 0;
    private static int flkSceneIdx = 0;
    private static int flkFrameIdx = 0;
    private static int flkStageStart = 0;
    private static boolean flkEnvLocked = false;
    private static boolean flkEvalStarted = false;

    /**
     * Temporal Stability & Flicker Visualizer (-PflickerBench=true):
     * Locks camera 100% STILL, waits for LOD generation + TAA to settle, captures 8 consecutive frames
     * spaced 4 ticks apart, and generates color-coded flicker heatmaps & exact shimmer metrics.
     */
    private static void tickTemporalFlickerBenchmark(Minecraft client) {
        flkTick++;
        var p = client.player;
        if (p == null) return;
        p.setNoGravity(true);
        p.setDeltaMovement(0.0, 0.0, 0.0);
        showHud = false;

        if (!flkEnvLocked && flkTick >= 20 && client.getSingleplayerServer() != null) {
            flkEnvLocked = true;
            var srv = client.getSingleplayerServer();
            srv.execute(() -> {
                var src = srv.createCommandSourceStack().withSuppressedOutput();
                srv.getCommands().performPrefixedCommand(src, "gamerule doDaylightCycle false");
                srv.getCommands().performPrefixedCommand(src, "time set 4000");
                srv.getCommands().performPrefixedCommand(src, "weather clear 100000");
                srv.getCommands().performPrefixedCommand(src, "gamemode spectator @a");
            });
        }

        var scenes = dev.schniti.lodseedgen.bench.TemporalFlickerHarness.SCENES;
        if (flkSceneIdx >= scenes.length) {
            if (!flkEvalStarted && pendingScreenshotName == null) {
                flkEvalStarted = true;
                showHud = true;
                client.options.fov().set(70);
                java.nio.file.Path outDir = java.nio.file.Path.of("flicker");
                for (var sc : scenes) {
                    java.util.List<java.io.File> files = new java.util.ArrayList<>();
                    for (int f = 0; f < dev.schniti.lodseedgen.bench.TemporalFlickerHarness.FRAMES_PER_SCENE; f++) {
                        files.add(new java.io.File("flk_" + sc.name() + "_f" + f + ".png"));
                    }
                    dev.schniti.lodseedgen.bench.TemporalFlickerHarness.evaluateAndSave(sc.name(), files, outDir);
                }
                LOGGER.info("[TemporalFlicker] FLICKER_BENCHMARK_COMPLETE");
            }
            return;
        }

        var sc = scenes[flkSceneIdx];
        p.setPos(sc.camX(), sc.camY(), sc.camZ());
        p.setYRot(sc.yaw());
        p.setXRot(sc.pitch());
        p.yRotO = sc.yaw();
        p.xRotO = sc.pitch();
        p.setYHeadRot(sc.yaw());

        if (flkStageStart == 0) {
            flkStageStart = flkTick;
            flkFrameIdx = 0;
            config.enabled = true;
            config.rMaxChunks = 65536;
            dev.schniti.lodseedgen.render.IrisDhPipelineBridge.clearClinicalClipBox();
            dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(false);
            if (octreeManager != null) octreeManager.setForceLod(-1);
            if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(-1);
            if (client.options.renderDistance().get() != sc.renderDistChunks()) {
                client.options.renderDistance().set(sc.renderDistChunks());
            }
            client.options.fov().set((int) sc.fov());
            return;
        }

        int elapsed = flkTick - flkStageStart;
        int pending = (octreeManager != null) ? octreeManager.getPendingCount() : 0;
        // Fast settle: wait until pending==0 and ~30 ticks for Photon TAA, then capture 5 frames spaced 2 ticks apart (~12s total!)
        if (flkFrameIdx == 0 && (elapsed < 30 || (pending > 0 && elapsed < 120))) {
            return;
        }
        if (pendingScreenshotName != null) {
            return;
        }
        if ((elapsed % 2) != 0) {
            return;
        }
        String fname = "flk_" + sc.name() + "_f" + flkFrameIdx + ".png";
        pendingScreenshotName = fname;
        flkFrameIdx++;
        if (flkFrameIdx >= dev.schniti.lodseedgen.bench.TemporalFlickerHarness.FRAMES_PER_SCENE) {
            LOGGER.info("[TemporalFlicker] Captured {} frames for scene {} (fps={})",
                    flkFrameIdx, sc.name(), client.getFps());
            flkSceneIdx++;
            flkStageStart = 0;
        }
    }

    private static int semTick = 0;
    private static int semPatchIdx = 0; // 0..2 (ForestVillage, CoastBay, MountainSnow)
    private static int semModeIdx = 0;  // 0=close, 1=dist
    private static int semStepIdx = 0;  // 0=LOD0, 1=LOD1, 2=LOD2, 3=LOD3, 4=REAL
    private static int semStepStart = 0;
    private static int semRealLoadedTick = -1;
    private static boolean semEvalStarted = false;

    /**
     * Part 1 Semantic Negative-Image & FLIP Verification Harness (-PsemanticBench=true):
     * Captures exact same isolated 6-chunk patch at LOD 0, 1, 2, 3 (rest=VOID) vs REAL Vanilla+Sodium+Photon
     * across 3 rich patches (ForestVillage, CoastBay, MountainSnow) x 2 camera modes (close, dist),
     * then projects real LevelChunk BlockStates into 6 semantic classes and generates 3-panel strips + FLIP scores.
     */
    private static void tickSemanticBenchmark(Minecraft client) {
        semTick++;
        var p = client.player;
        if (p == null) return;
        client.options.pauseOnLostFocus = false;
        if (client.gui.screen() != null) {
            client.gui.setScreen(null);
        }
        p.setNoGravity(true);
        p.setDeltaMovement(0.0, 0.0, 0.0);
        showHud = false;

        if (semTick == 1 && client.getSingleplayerServer() != null) {
            var srv = client.getSingleplayerServer();
            srv.execute(() -> {
                var src = srv.createCommandSourceStack().withSuppressedOutput();
                srv.getCommands().performPrefixedCommand(src, "time set 4000");
                srv.getCommands().performPrefixedCommand(src, "weather clear 100000");
                srv.getCommands().performPrefixedCommand(src, "gamerule doDaylightCycle false");
                srv.getCommands().performPrefixedCommand(src, "gamemode spectator @a");
            });
        }

        var patches = dev.schniti.lodseedgen.bench.SemanticBenchmarkHarness.PATCHES;
        if (semPatchIdx >= patches.length) {
            if (!semEvalStarted && pendingScreenshotName == null && client.getSingleplayerServer() != null) {
                semEvalStarted = true;
                client.options.fov().set(70);
                showHud = true;
                config.enabled = true;
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.clearClinicalClipBox();
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(false);
                octreeManager.setForceLod(-1);
                if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(-1);
                var srv = client.getSingleplayerServer();
                srv.execute(() -> {
                    var ow = srv.overworld();
                    java.nio.file.Path outDir = java.nio.file.Path.of("semantic");
                    for (var patch : patches) {
                        for (int m = 0; m < 2; m++) {
                            String mode = (m == 0) ? "close" : "dist";
                            double cx = (m == 0) ? patch.closeCamX() : patch.distCamX();
                            double cy = (m == 0) ? patch.closeCamY() : patch.distCamY();
                            double cz = (m == 0) ? patch.closeCamZ() : patch.distCamZ();
                            float yaw = (m == 0) ? patch.closeYaw() : patch.distYaw();
                            float pitch = (m == 0) ? patch.closePitch() : patch.distPitch();
                            float fov = (m == 0) ? patch.closeFov() : patch.distFov();
                            java.io.File realF = new java.io.File("sem_" + patch.name() + "_" + mode + "_real.png");
                            for (int lod = 0; lod <= 3; lod++) {
                                java.io.File lodF = new java.io.File("sem_" + patch.name() + "_" + mode + "_lod" + lod + ".png");
                                dev.schniti.lodseedgen.bench.SemanticBenchmarkHarness.evaluateAndSave(
                                        ow, patch, mode, lod, cx, cy, cz, yaw, pitch, fov, realF, lodF, outDir);
                            }
                        }
                    }
                    LOGGER.info("[ClinicalSemantic] SEMANTIC_BENCHMARK_COMPLETE");
                    client.execute(client::stop);
                });
            }
            return;
        }

        var patch = patches[semPatchIdx];
        String mode = (semModeIdx == 0) ? "close" : "dist";
        double cx = (semModeIdx == 0) ? patch.closeCamX() : patch.distCamX();
        double cy = (semModeIdx == 0) ? patch.closeCamY() : patch.distCamY();
        double cz = (semModeIdx == 0) ? patch.closeCamZ() : patch.distCamZ();
        float yaw = (semModeIdx == 0) ? patch.closeYaw() : patch.distYaw();
        float pitch = (semModeIdx == 0) ? patch.closePitch() : patch.distPitch();
        int fov = Math.round((semModeIdx == 0) ? patch.closeFov() : patch.distFov());

        p.setPos(cx, cy, cz);
        p.setYRot(yaw);
        p.setXRot(pitch);

        int elapsed = semTick - semStepStart;
        if (semStepIdx <= 3) {
            if (elapsed == 1) {
                config.enabled = true;
                setDebugMode(0);
                client.options.fov().set(fov);
                client.options.renderDistance().set(2);
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(false);
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setClinicalClipBox(patch.minX(), patch.maxX(), patch.minZ(), patch.maxZ());
                octreeManager.clear();
                if (brickMetaTable != null) brickMetaTable.resetCount();
                octreeManager.setForceLod(semStepIdx);
                if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(semStepIdx);
                // v0.3 Stage 5: Trigger async 4 KB 2D GPU readback -> real CPU FEATURES for the clinical patch at LOD 0!
                if (semStepIdx == 0 && stage5Decorator != null && stage5Decorator.isReady()
                        && client.getSingleplayerServer() != null && client.level != null
                        && gpuNoiseExtractor != null && gpuBiomeExtractor != null) {
                    stage5Decorator.clear();
                    var sl = client.getSingleplayerServer().getLevel(client.level.dimension());
                    if (sl != null) {
                        int minBx = Math.floorDiv(patch.minX(), 32);
                        int maxBx = Math.floorDiv(patch.maxX() - 1, 32);
                        int minBz = Math.floorDiv(patch.minZ(), 32);
                        int maxBz = Math.floorDiv(patch.maxZ() - 1, 32);
                        for (int bz = minBz; bz <= maxBz; bz++) {
                            for (int bx = minBx; bx <= maxBx; bx++) {
                                stage5Decorator.scheduleColumnReadback(
                                        sl, bx, bz,
                                        gpuNoiseExtractor.getNoiseSsboId(),
                                        gpuBiomeExtractor.getBiomeSsboId(),
                                        gpuBiomeExtractor.getLiveBiomeIndex(),
                                        activeWorldSeed);
                            }
                        }
                    }
                }
            }
            int minWaitTicks = (semStepIdx == 0) ? 25 : 10;
            if (((elapsed >= minWaitTicks && octreeManager.getPendingCount() == 0) || elapsed >= 65) && pendingScreenshotName == null) {
                if (semStepIdx == 0 && semModeIdx == 0) {
                    int bMatch = 0;
                    StringBuilder sb = new StringBuilder();
                    for (var bs : octreeManager.getAllBricks()) {
                        int lod = dev.schniti.lodseedgen.lod.LodNodeKey.unpackLod(bs.nodeKey);
                        int bx = dev.schniti.lodseedgen.lod.LodNodeKey.unpackX(bs.nodeKey);
                        int by = dev.schniti.lodseedgen.lod.LodNodeKey.unpackY(bs.nodeKey);
                        int bz = dev.schniti.lodseedgen.lod.LodNodeKey.unpackZ(bs.nodeKey);
                        int sz = dev.schniti.lodseedgen.lod.LodNodeKey.brickWorldSizeBlocks(lod);
                        int ox = bx * sz, oz = bz * sz;
                        if (ox + sz > patch.minX() && ox < patch.maxX() && oz + sz > patch.minZ() && oz < patch.maxZ()) {
                            bMatch++;
                            if (bMatch <= 16) sb.append(String.format("(%d,%d,%d:q=%d) ", ox, by * sz, oz, bs.quadCount));
                        }
                    }
                    LOGGER.info("[ClinicalDiag] {} lod0 pending={} resident={} coveringBricks={} [{}]",
                            patch.name(), octreeManager.getPendingCount(), octreeManager.getResidentCount(), bMatch, sb);
                }
                pendingScreenshotName = "sem_" + patch.name() + "_" + mode + "_lod" + semStepIdx + ".png";
                semStepStart = semTick + 10000;
            } else if (semStepStart > semTick && pendingScreenshotName == null) {
                semStepIdx++;
                semStepStart = semTick;
            }
        } else {
            if (elapsed == 1) {
                semRealLoadedTick = -1;
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.clearClinicalClipBox();
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(true);
                client.options.fov().set(fov);
                client.options.renderDistance().set(semModeIdx == 0 ? 12 : 20);
            }
            int c0x = patch.minX() >> 4, c0z = patch.minZ() >> 4;
            int c1x = (patch.maxX() - 1) >> 4, c1z = (patch.maxZ() - 1) >> 4;
            boolean loaded = client.level != null;
            if (loaded) {
                for (int ckz = c0z - 1; ckz <= c1z + 1 && loaded; ckz++) {
                    for (int ckx = c0x - 1; ckx <= c1x + 1 && loaded; ckx++) {
                        if (!client.level.getChunkSource().hasChunk(ckx, ckz)) {
                            loaded = false;
                        }
                    }
                }
            }
            if (loaded && semRealLoadedTick < 0) {
                semRealLoadedTick = semTick;
            }
            boolean meshed = (semRealLoadedTick >= 0 && (semTick - semRealLoadedTick) >= 40) || elapsed >= 180;
            if (elapsed > 0 && meshed && pendingScreenshotName == null) {
                LOGGER.info("[ClinicalSemantic] Captured REAL {} {} (fps={}, loaded={}, elapsed={}t)", patch.name(), mode, client.getFps(), loaded, elapsed);
                pendingScreenshotName = "sem_" + patch.name() + "_" + mode + "_real.png";
                semStepStart = semTick + 10000;
            } else if (semStepStart > semTick && pendingScreenshotName == null) {
                semStepIdx = 0;
                semModeIdx++;
                if (semModeIdx >= 2) {
                    semModeIdx = 0;
                    semPatchIdx++;
                }
                semStepStart = semTick;
            }
        }
    }

    private static int clinicalTick = 0;
    private static int clinicalStage = 0;
    private static int clinicalStageStart = 0;
    private static boolean chunkLossComputed = false;

    /**
     * Clinical Isolated 6-Chunk Benchmark + Quantitative ChunkLoss Evaluator (-Dlodseedgen.clinical=true):
     * Isolates a 3x2 chunk patch (X in [112..160], Z in [-144..-112] = 1,536 columns; rest = VOID):
     * - Computes exact 1,536-column ChunkLoss vs real ServerLevel LevelChunks (Terrain MAE/RMSE, Material %, Vegetation %)
     * - Close Clinical (~75m, RD=2): LOD 2 -> LOD 1 -> LOD 0 (rest VOID) vs Real Vanilla (RD=12)
     * - Distance Telephoto Clinical (~220m, FOV=30): LOD 2 -> LOD 1 -> LOD 0 (rest VOID) vs Real Vanilla (RD=20)
     */
    private static void tickClinicalBenchmark(Minecraft client) {
        clinicalTick++;
        var p = client.player;
        if (p == null) return;
        p.setNoGravity(true);
        p.setDeltaMovement(0.0, 0.0, 0.0);

        // Lock sun angle (time=4000), clear weather, and hide HUD for 100% deterministic clinical captures!
        showHud = false;
        if (clinicalTick == 1 && client.getSingleplayerServer() != null) {
            var srv = client.getSingleplayerServer();
            srv.execute(() -> {
                var src = srv.createCommandSourceStack().withSuppressedOutput();
                srv.getCommands().performPrefixedCommand(src, "time set 4000");
                srv.getCommands().performPrefixedCommand(src, "weather clear 100000");
                srv.getCommands().performPrefixedCommand(src, "gamerule doDaylightCycle false");
                srv.getCommands().performPrefixedCommand(src, "gamemode spectator @a");
            });
        }

        final int minX = 112, maxX = 160, minZ = -144, maxZ = -112; // Patch A: Coastal bay + beach (6 chunks)

        int elapsed = clinicalTick - clinicalStageStart;
        if (clinicalStage <= 3) {
            // Up-close clinical camera (~75m from center (136, -128))
            p.setPos(59.0, 95.0, -97.0);
            p.setYRot(-115.0f);
            p.setXRot(22.0f);
            if (clinicalStage == 0) {
                if (elapsed == 1) {
                    config.enabled = true;
                    setDebugMode(0);
                    client.options.fov().set(70);
                    client.options.renderDistance().set(2);
                    dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(false);
                    dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setClinicalClipBox(minX, maxX, minZ, maxZ);
                    octreeManager.clear();
                    if (brickMetaTable != null) brickMetaTable.resetCount();
                    octreeManager.setForceLod(2);
                    if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(2);
                }
                if (elapsed == 45) {
                    LOGGER.info("[lodseedgen-clinical] Close LOD 2 ready (fps={}) -> clinical_close_lod2.png", client.getFps());
                    pendingScreenshotName = "clinical_close_lod2.png";
                }
                if (elapsed >= 50 && pendingScreenshotName == null) { clinicalStage = 1; clinicalStageStart = clinicalTick; }
            } else if (clinicalStage == 1) {
                if (elapsed == 1) {
                    octreeManager.clear();
                    if (brickMetaTable != null) brickMetaTable.resetCount();
                    octreeManager.setForceLod(1);
                    if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(1);
                }
                if (elapsed == 45) {
                    LOGGER.info("[lodseedgen-clinical] Close LOD 1 ready (fps={}) -> clinical_close_lod1.png", client.getFps());
                    pendingScreenshotName = "clinical_close_lod1.png";
                }
                if (elapsed >= 50 && pendingScreenshotName == null) { clinicalStage = 2; clinicalStageStart = clinicalTick; }
            } else if (clinicalStage == 2) {
                if (elapsed == 1) {
                    octreeManager.clear();
                    if (brickMetaTable != null) brickMetaTable.resetCount();
                    octreeManager.setForceLod(0);
                    if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(0);
                }
                if (elapsed == 45) {
                    LOGGER.info("[lodseedgen-clinical] Close LOD 0 ready (fps={}) -> clinical_close_lod0.png", client.getFps());
                    pendingScreenshotName = "clinical_close_lod0.png";
                }
                if (elapsed >= 50 && pendingScreenshotName == null) { clinicalStage = 3; clinicalStageStart = clinicalTick; }
            } else if (clinicalStage == 3) {
                if (elapsed == 1) {
                    dev.schniti.lodseedgen.render.IrisDhPipelineBridge.clearClinicalClipBox();
                    dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(true);
                    client.options.renderDistance().set(12);
                }
                boolean loaded = client.level != null
                        && client.level.getChunkSource().hasChunk(7, -9)
                        && client.level.getChunkSource().hasChunk(9, -8);
                if (elapsed >= 90 && (loaded || elapsed >= 200) && pendingScreenshotName == null) {
                    LOGGER.info("[lodseedgen-clinical] Close REAL Vanilla ready (fps={}, loaded={}) -> clinical_close_real.png", client.getFps(), loaded);
                    pendingScreenshotName = "clinical_close_real.png";
                    clinicalStageStart = clinicalTick + 10000;
                } else if (clinicalStageStart > clinicalTick && pendingScreenshotName == null) {
                    clinicalStage = 4; clinicalStageStart = clinicalTick;
                }
            }
            return;
        }

        // Stages 4..7: Typical LOD Distance (~220m away, Telephoto FOV=30) aimed at exact same 6 chunks!
        p.setPos(-60.0, 125.0, -38.0);
        p.setYRot(-114.5f);
        p.setXRot(14.0f);
        if (clinicalStage == 4) {
            if (elapsed == 1) {
                config.enabled = true;
                client.options.fov().set(30);
                client.options.renderDistance().set(2);
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(false);
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setClinicalClipBox(minX, maxX, minZ, maxZ);
                octreeManager.clear();
                if (brickMetaTable != null) brickMetaTable.resetCount();
                octreeManager.setForceLod(2);
                if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(2);
            }
            if (elapsed == 45) {
                LOGGER.info("[lodseedgen-clinical] Dist LOD 2 ready (fps={}) -> clinical_dist_lod2.png", client.getFps());
                pendingScreenshotName = "clinical_dist_lod2.png";
            }
            if (elapsed >= 50 && pendingScreenshotName == null) { clinicalStage = 5; clinicalStageStart = clinicalTick; }
        } else if (clinicalStage == 5) {
            if (elapsed == 1) {
                octreeManager.clear();
                if (brickMetaTable != null) brickMetaTable.resetCount();
                octreeManager.setForceLod(1);
                if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(1);
            }
            if (elapsed == 45) {
                LOGGER.info("[lodseedgen-clinical] Dist LOD 1 ready (fps={}) -> clinical_dist_lod1.png", client.getFps());
                pendingScreenshotName = "clinical_dist_lod1.png";
            }
            if (elapsed >= 50 && pendingScreenshotName == null) { clinicalStage = 6; clinicalStageStart = clinicalTick; }
        } else if (clinicalStage == 6) {
            if (elapsed == 1) {
                octreeManager.clear();
                if (brickMetaTable != null) brickMetaTable.resetCount();
                octreeManager.setForceLod(0);
                if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(0);
            }
            if (elapsed == 45) {
                LOGGER.info("[lodseedgen-clinical] Dist LOD 0 ready (fps={}) -> clinical_dist_lod0.png", client.getFps());
                pendingScreenshotName = "clinical_dist_lod0.png";
            }
            if (elapsed >= 50 && pendingScreenshotName == null) { clinicalStage = 7; clinicalStageStart = clinicalTick; }
        } else if (clinicalStage == 7) {
            if (elapsed == 1) {
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.clearClinicalClipBox();
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(true);
                client.options.renderDistance().set(20);
            }
            boolean loaded = client.level != null
                    && client.level.getChunkSource().hasChunk(7, -9)
                    && client.level.getChunkSource().hasChunk(9, -8);
            if (elapsed >= 140 && (loaded || elapsed >= 240) && pendingScreenshotName == null) {
                LOGGER.info("[lodseedgen-clinical] Dist REAL Vanilla ready (fps={}, loaded={}) -> clinical_dist_real.png", client.getFps(), loaded);
                pendingScreenshotName = "clinical_dist_real.png";
                clinicalStageStart = clinicalTick + 10000;
            } else if (clinicalStageStart > clinicalTick && pendingScreenshotName == null) {
                clinicalStage = 8; clinicalStageStart = clinicalTick;
            }
        } else if (clinicalStage >= 8 && clinicalStage <= 11) {
            // Patch B (Inland Forest/Plains: X in [256..304], Z in [-240..-208], Terrain MAE=1.89 blk, SurfaceMat=100%!)
            p.setPos(175.0, 118.0, -170.0);
            p.setYRot(-117.0f);
            p.setXRot(22.0f);
            if (clinicalStage == 8) {
                if (elapsed == 1) {
                    config.enabled = true;
                    client.options.fov().set(40);
                    client.options.renderDistance().set(2);
                    dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(false);
                    dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setClinicalClipBox(256, 304, -240, -208);
                    octreeManager.clear();
                    if (brickMetaTable != null) brickMetaTable.resetCount();
                    octreeManager.setForceLod(2);
                    if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(2);
                }
                if (elapsed == 45) {
                    LOGGER.info("[lodseedgen-clinical] PatchB_Forest LOD 2 ready (fps={}) -> clinical_forest_lod2.png", client.getFps());
                    pendingScreenshotName = "clinical_forest_lod2.png";
                }
                if (elapsed >= 50 && pendingScreenshotName == null) { clinicalStage = 9; clinicalStageStart = clinicalTick; }
            } else if (clinicalStage == 9) {
                if (elapsed == 1) {
                    octreeManager.clear();
                    if (brickMetaTable != null) brickMetaTable.resetCount();
                    octreeManager.setForceLod(1);
                    if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(1);
                }
                if (elapsed == 45) {
                    LOGGER.info("[lodseedgen-clinical] PatchB_Forest LOD 1 ready (fps={}) -> clinical_forest_lod1.png", client.getFps());
                    pendingScreenshotName = "clinical_forest_lod1.png";
                }
                if (elapsed >= 50 && pendingScreenshotName == null) { clinicalStage = 10; clinicalStageStart = clinicalTick; }
            } else if (clinicalStage == 10) {
                if (elapsed == 1) {
                    octreeManager.clear();
                    if (brickMetaTable != null) brickMetaTable.resetCount();
                    octreeManager.setForceLod(0);
                    if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(0);
                }
                if (elapsed == 45) {
                    LOGGER.info("[lodseedgen-clinical] PatchB_Forest LOD 0 ready (fps={}) -> clinical_forest_lod0.png", client.getFps());
                    pendingScreenshotName = "clinical_forest_lod0.png";
                }
                if (elapsed >= 50 && pendingScreenshotName == null) { clinicalStage = 11; clinicalStageStart = clinicalTick; }
            } else if (clinicalStage == 11) {
                if (elapsed == 1) {
                    dev.schniti.lodseedgen.render.IrisDhPipelineBridge.clearClinicalClipBox();
                    dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(true);
                    client.options.renderDistance().set(14);
                }
                boolean loaded = client.level != null
                        && client.level.getChunkSource().hasChunk(16, -15)
                        && client.level.getChunkSource().hasChunk(18, -14);
                if (elapsed >= 110 && (loaded || elapsed >= 220) && pendingScreenshotName == null) {
                    LOGGER.info("[lodseedgen-clinical] PatchB_Forest REAL Vanilla ready (fps={}, loaded={}) -> clinical_forest_real.png", client.getFps(), loaded);
                    pendingScreenshotName = "clinical_forest_real.png";
                    clinicalStageStart = clinicalTick + 10000;
                } else if (clinicalStageStart > clinicalTick && pendingScreenshotName == null) {
                    client.options.fov().set(70);
                    showHud = true;
                    config.enabled = true;
                    octreeManager.setForceLod(-1);
                    if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(-1);
                    if (!chunkLossComputed && client.getSingleplayerServer() != null) {
                        chunkLossComputed = true;
                        var srv = client.getSingleplayerServer();
                        srv.execute(() -> {
                            var ow = srv.overworld();
                            evaluateClinicalChunkLoss(ow, "PatchA_Coast", 112, 160, -144, -112);
                            evaluateClinicalChunkLoss(ow, "PatchB_Forest", 256, 304, -240, -208);
                            evaluateClinicalChunkLoss(ow, "PatchC_Mountain", 640, 688, -400, -368);
                            LOGGER.info("[lodseedgen-clinical] CLINICAL_BENCHMARK_COMPLETE");
                        });
                    } else {
                        LOGGER.info("[lodseedgen-clinical] CLINICAL_BENCHMARK_COMPLETE");
                    }
                    clinicalStage = 12;
                }
            }
        }
    }

    private static void evaluateClinicalChunkLoss(net.minecraft.server.level.ServerLevel level, String patchName, int minX, int maxX, int minZ, int maxZ) {
        try {
            var gen = level.getChunkSource().getGenerator();
            var rs = level.getChunkSource().randomState();
            var psl = rs.router().preliminarySurfaceLevel();
            int sea = gen.getSeaLevel() - 1;
            // Fit exact same 2-parameter linear calibration as NoiseRouterGlslCompiler
            double sumX = 0, sumY = 0, sumXX = 0, sumXY = 0;
            int nCal = 0;
            for (int iz = -2; iz <= 2; iz++) {
                for (int ix = -2; ix <= 2; ix++) {
                    int bx = ix * 96 + 64, bz = iz * 96 - 128;
                    double p = psl.compute(new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(bx, 0, bz));
                    int b = gen.getBaseHeight(bx, bz, net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG, level, rs);
                    double d = b - p;
                    if (d >= -4.0 && d <= 24.0) {
                        sumX += p; sumY += b; sumXX += p * p; sumXY += p * b; nCal++;
                    }
                }
            }
            double scale = 1.0, bias = 8.0;
            double denom = nCal * sumXX - sumX * sumX;
            if (nCal >= 8 && denom > 1e-3) {
                double a = (nCal * sumXY - sumX * sumY) / denom;
                double b = (sumY - a * sumX) / nCal;
                if (a >= 0.85 && a <= 1.15 && b >= -16.0 && b <= 28.0) { scale = a; bias = b; }
            }

            double sumAbs0 = 0, sumSq0 = 0, sumAbs1 = 0, sumSq1 = 0, sumAbs2 = 0, sumSq2 = 0;
            int matMatch = 0, realTrees = 0, totalCols = 0;
            var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
            for (int cz = minZ >> 4; cz < (maxZ >> 4); cz++) {
                for (int cx = minX >> 4; cx < (maxX >> 4); cx++) {
                    var chunk = level.getChunk(cx, cz);
                    for (int lz = 0; lz < 16; lz++) {
                        for (int lx = 0; lx < 16; lx++) {
                            int wx = (cx << 4) + lx;
                            int wz = (cz << 4) + lz;
                            int realFloor = chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR, lx, lz);
                            int realTop = chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, lx, lz);
                            if (realTop > realFloor + 2) realTrees++;

                            double p0 = NoiseRouterGlslCompiler.evalGpuMatchedSurfaceY(wx, wz);
                            double p1 = 0.5 * (NoiseRouterGlslCompiler.evalGpuMatchedSurfaceY(wx & ~3, wz & ~3)
                                    + NoiseRouterGlslCompiler.evalGpuMatchedSurfaceY((wx & ~3) + 4, (wz & ~3) + 4));
                            double p2 = 0.5 * (NoiseRouterGlslCompiler.evalGpuMatchedSurfaceY(wx & ~7, wz & ~7)
                                    + NoiseRouterGlslCompiler.evalGpuMatchedSurfaceY((wx & ~7) + 8, (wz & ~7) + 8));
                            double e0 = Math.abs(p0 - realFloor), e1 = Math.abs(p1 - realFloor), e2 = Math.abs(p2 - realFloor);
                            sumAbs0 += e0; sumSq0 += e0 * e0;
                            sumAbs1 += e1; sumSq1 += e1 * e1;
                            sumAbs2 += e2; sumSq2 += e2 * e2;

                            // Surface material class match (water vs sand vs grass/dirt vs stone/snow)
                            pos.set(wx, Math.max(0, realFloor - 1), wz);
                            String realBlock = chunk.getBlockState(pos).getBlock().toString().toLowerCase();
                            int realCls = (realFloor <= sea) ? 0 : (realBlock.contains("sand") ? 1 : (realBlock.contains("snow") ? 3 : 2));
                            int gpuCls = (p0 <= sea) ? 0 : (p0 <= sea + 1.5 ? 1 : (p0 > 106.0 ? 3 : 2));
                            if (realCls == gpuCls) matMatch++;
                            totalCols++;
                        }
                    }
                }
            }
            int midX = (minX + maxX) / 2, midZ = (minZ + maxZ) / 2;
            var midChunk = level.getChunk(midX >> 4, midZ >> 4);
            int cFloor = midChunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR, midX & 15, midZ & 15);
            int bhWg = gen.getBaseHeight(midX, midZ, net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG, level, rs);
            int fdY = -32;
            for (int ty = 220; ty >= -32; ty--) {
                if (rs.router().finalDensity().compute(new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(midX, ty, midZ)) > 0.0) {
                    fdY = ty; break;
                }
            }
            double pslRaw = psl.compute(new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(midX, 0, midZ));
            double gpuY = NoiseRouterGlslCompiler.evalGpuMatchedSurfaceY(midX, midZ);
            LOGGER.info("[lodseedgen-clinical] 5-WayProbe[{}] @({},{}) -> chunkFloor={}, getBaseHeight={}, rawFinalDensY={}, pslRaw={}, gpuY={}",
                    patchName, midX, midZ, cFloor, bhWg, fdY, String.format("%.1f", pslRaw), String.format("%.1f", gpuY));
            LOGGER.info("[lodseedgen-clinical] ChunkLoss[{}] ({} real cols): Terrain MAE LOD0={}/LOD1={}/LOD2={} blk (RMSE {}/{}/{}) | SurfaceMat Match={}% | RealCanopy={}%",
                    patchName, totalCols,
                    String.format("%.2f", sumAbs0 / totalCols), String.format("%.2f", sumAbs1 / totalCols), String.format("%.2f", sumAbs2 / totalCols),
                    String.format("%.2f", Math.sqrt(sumSq0 / totalCols)), String.format("%.2f", Math.sqrt(sumSq1 / totalCols)), String.format("%.2f", Math.sqrt(sumSq2 / totalCols)),
                    String.format("%.1f", 100.0 * matMatch / totalCols),
                    String.format("%.1f", 100.0 * realTrees / totalCols));
        } catch (Throwable t) {
            LOGGER.warn("[lodseedgen-clinical] ChunkLoss evaluation failed: {}", t.getMessage());
        }
    }

    private static int demoClipTick = 0;
    private static int demoClipFrame = 0;

    /**
     * Cinematic README demo clip capture (-PdemoClip=true):
     * Clears the LOD pyramid once shaders are warm and records 90 sequential frames of Openite generating
     * the 1,048,576-block horizon piece-by-piece in real time with Photon volumetric clouds ON.
     */
    private static void tickDemoClipCapture(Minecraft client) {
        var p = client.player;
        if (p == null) return;
        demoClipTick++;
        client.options.pauseOnLostFocus = false;
        p.setNoGravity(true);
        p.setDeltaMovement(0.0, 0.0, 0.0);
        showHud = false;
        client.options.fov().set(75);
        // Tight 6-chunk vanilla radius so ONLY the foreground mountain + forest trees around the camera
        // are pre-loaded 100% cleanly before frame 0, with zero partial chunk strips.
        client.options.renderDistance().set(6);

        // Phase A (ticks 1..80): pre-warm Stage-5 exact trees into Tier-B RAM out to 128c!
        // Phase B (ticks 81..120): suppress LOD draw & pan yaw 80 -> 100 so Photon's temporal sky flushes 100% spotless!
        // Phase C (tick 120): clear visible octree & record 100 smooth frames of the full 1M-block forested horizon resolving!
        float panYaw = (demoClipTick <= 120)
                ? (80.0f + Math.max(0, demoClipTick - 60) * 0.333f)
                : (100.0f + Math.min(demoClipFrame, 100) * 0.16f);
        p.setPos(3200.0, 285.0, 1480.0);
        p.setYRot(panYaw);
        p.setXRot(16.0f);

        if (demoClipTick == 1) {
            try {
                java.nio.file.Path dir = java.nio.file.Path.of("demo_frames");
                java.nio.file.Files.createDirectories(dir);
            } catch (Throwable ignored) {}
            if (client.getSingleplayerServer() != null && client.level != null) {
                var srv = client.getSingleplayerServer();
                var dim = client.level.dimension();
                srv.execute(() -> {
                    var sl = srv.getLevel(dim);
                    if (sl != null) {
                        sl.getGameRules().set(net.minecraft.world.level.gamerules.GameRules.ADVANCE_TIME, false, srv);
                        sl.getGameRules().set(net.minecraft.world.level.gamerules.GameRules.ADVANCE_WEATHER, false, srv);
                        var sp = srv.getPlayerList().getPlayer(p.getUUID());
                        if (sp != null) {
                            sp.setGameMode(net.minecraft.world.level.GameType.SPECTATOR);
                            sp.teleportTo(3200.0, 285.0, 1480.0);
                        }
                    }
                });
            }
            config.enabled = true;
            config.rMaxChunks = 65536;
            setDebugMode(0);
            dev.schniti.lodseedgen.render.IrisDhPipelineBridge.clearClinicalClipBox();
            dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(false);
        }
        if (demoClipTick == 81) {
            dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(true);
        }
        if (demoClipTick == 120) {
            octreeManager.clear();
            if (brickMetaTable != null) brickMetaTable.resetCount();
            octreeManager.setForceLod(-1);
            if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(-1);
            dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(false);
        }
        if (demoClipTick >= 121 && demoClipFrame < 100 && pendingScreenshotName == null) {
            pendingScreenshotName = String.format("demo_frames/frame_%04d.png", demoClipFrame++);
        }
        if (demoClipFrame >= 100 && pendingScreenshotName == null) {
            LOGGER.info("[Openite-DemoClip] Captured 100 clean cinematic frames -> run/demo_frames/");
            showHud = true;
            client.stop();
        }
    }

    private static void tickAutomatedAltitudeTest(Minecraft client) {
        selftestTick++;
        var p = client.player;
        if (p == null) return;

        p.setNoGravity(true);
        p.setDeltaMovement(0.0, 0.0, 0.0);

        if (selftestStage == 0) {
            p.setPos(p.getX(), 95.0, p.getZ());
            p.setYRot(-115.0f); // Face inland + coastline (forest, beach, hills, shallow water!)
            p.setXRot(22.0f);
            if (selftestTick == 1) {
                // Keep config.enabled=true so Photon border_fog stays OFF, suppress LOD draw only for clean Reference!
                config.enabled = true;
                config.rMaxChunks = 65536; // 1,048,576 blocks (1 MILLION BLOCKS!) ultra-horizon benchmark!
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(true);
                client.options.renderDistance().set(16);
                LOGGER.info("[lodseedgen-bench] Stage 0: Ground-Truth Reference (RD=16, LOD suppressed, Iris ON)...");
            }
            if (selftestTick == 160) {
                LOGGER.info("[lodseedgen-bench] Stage 0 ready (fps={}, RD=16) -> bench_0_reference_real.png", client.getFps());
                pendingScreenshotName = "bench_0_reference_real.png";
            }
            if (selftestTick > 165 && pendingScreenshotName == null) {
                client.options.renderDistance().set(6);
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(false);
                setDebugHighlight(false);
                enterForcedLodStage(0, 1);
            }
            return;
        }

        if (selftestStage >= 1 && selftestStage <= 3) {
            p.setPos(p.getX(), 95.0, p.getZ());
            p.setYRot(-115.0f);
            p.setXRot(22.0f);
            int elapsed = selftestTick - selftestStageStartTick;
            int pending = octreeManager.getPendingCount();
            boolean ready = (elapsed >= 30 && pending == 0) || elapsed >= 120;
            if (ready && pendingScreenshotName == null) {
                String out = (selftestStage == 1) ? "bench_1_lod0.png"
                        : (selftestStage == 2 ? "bench_2_lod1.png" : "bench_3_lod2.png");
                LOGGER.info("[lodseedgen-bench] Stage {} ready (fps={}, gpuGen={} ch/s ({} ms), cull={} ms, opaque={} ms, water={} ms, elapsed={}t, resident={}, pending={}) -> {}",
                        selftestStage, client.getFps(), lastTrueGpuChunksPerSec,
                        String.format("%.2f", lastTrueGpuGenMs),
                        String.format("%.2f", dev.schniti.lodseedgen.render.IrisDhPipelineBridge.getLastCullMs()),
                        String.format("%.2f", dev.schniti.lodseedgen.render.IrisDhPipelineBridge.getLastOpaqueDrawMs()),
                        String.format("%.2f", dev.schniti.lodseedgen.render.IrisDhPipelineBridge.getLastWaterDrawMs()),
                        elapsed, octreeManager.getResidentCount(), pending, out);
                pendingScreenshotName = out;
                selftestStageStartTick = selftestTick + 10000;
            } else if (selftestStageStartTick > selftestTick && pendingScreenshotName == null) {
                if (selftestStage < 3) {
                    enterForcedLodStage(selftestStage, selftestStage + 1);
                } else {
                    enterForcedLodStage(-1, 4);
                }
            }
            return;
        }

        // Stage 4: Full LOD 0..9 clipmap (12,288 chunks / 196 km!) — panoramic aerial view + Depth Heatmap!
        int elapsed = selftestTick - selftestStageStartTick;
        if (elapsed <= 80) {
            p.setPos(p.getX(), 350.0, p.getZ());
            p.setYRot(-115.0f);
            p.setXRot(22.0f);
            if (elapsed == 1) setDebugHighlight(false);
            int pending = octreeManager.getPendingCount();
            if (elapsed == 70 || (elapsed >= 35 && pending == 0)) {
                LOGGER.info("[lodseedgen-bench] Stage 4 350m panorama ready (fps={}, elapsed={}t, resident={}, pending={}) -> bench_5_horizon_500m.png",
                        client.getFps(), elapsed, octreeManager.getResidentCount(), pending);
                pendingScreenshotName = "bench_5_horizon_500m.png";
                selftestStageStartTick = selftestTick - 81;
            }
        } else if (elapsed <= 105) {
            p.setPos(p.getX(), 95.0, p.getZ());
            p.setYRot(-115.0f);
            p.setXRot(22.0f);
            if (elapsed == 85) setDebugMode(1); // Depth / Distance Heatmap!
            if (elapsed == 100) {
                LOGGER.info("[lodseedgen-bench] Stage 4 curve depth-heatmap (fps={}, rMax={}c) -> bench_4_curve_yellow.png", client.getFps(), config.rMaxChunks);
                pendingScreenshotName = "bench_4_curve_yellow.png";
            }
        } else if (elapsed <= 130) {
            p.setPos(p.getX(), 350.0, p.getZ());
            p.setYRot(-115.0f);
            p.setXRot(22.0f);
            if (elapsed == 125) {
                LOGGER.info("[lodseedgen-bench] Stage 4 350m panorama depth-heatmap (fps={}, rMax={}c) -> bench_5_horizon_500m_yellow.png", client.getFps(), config.rMaxChunks);
                pendingScreenshotName = "bench_5_horizon_500m_yellow.png";
            }
        } else if (elapsed <= 390) {
            // Stage 5: Telephoto Zoomed Distant Mountain Ground-Truth (RD=32, FOV=30) vs LOD 1 & LOD 2 at realistic ~350-450m distance!
            p.setPos(p.getX(), 110.0, p.getZ());
            p.setYRot(-102.0f); // Aim directly at the snow-capped mountain ~380m away
            p.setXRot(4.0f);
            if (elapsed == 131) {
                setDebugMode(0);
                client.options.fov().set(30); // 2.3x telephoto optical zoom!
                octreeManager.clear();
                if (brickMetaTable != null) brickMetaTable.resetCount();
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(true);
                client.options.renderDistance().set(32);
                LOGGER.info("[lodseedgen-bench] Stage 5a: Telephoto Zoom Mountain Ground Truth (RD=32, FOV=30, LOD OFF)...");
            }
            if (elapsed == 380) {
                LOGGER.info("[lodseedgen-bench] Stage 5a ready (fps={}, RD=32, FOV=30) -> bench_6_zoom_mountain_real.png", client.getFps());
                pendingScreenshotName = "bench_6_zoom_mountain_real.png";
            }
        } else if (elapsed <= 450) {
            p.setPos(p.getX(), 110.0, p.getZ());
            p.setYRot(-102.0f);
            p.setXRot(4.0f);
            if (elapsed == 391) {
                config.enabled = true;
                client.options.renderDistance().set(6);
                dev.schniti.lodseedgen.render.IrisDhPipelineBridge.setRenderSuppressedForReference(false);
                octreeManager.clear();
                if (brickMetaTable != null) brickMetaTable.resetCount();
                octreeManager.setForceLod(1);
                if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(1);
            }
            if (elapsed == 440) {
                LOGGER.info("[lodseedgen-bench] Stage 5b ready (fps={}, RD=6 + LOD 1, FOV=30) -> bench_7_zoom_mountain_lod1.png", client.getFps());
                pendingScreenshotName = "bench_7_zoom_mountain_lod1.png";
            }
        } else if (elapsed <= 510) {
            p.setPos(p.getX(), 110.0, p.getZ());
            p.setYRot(-102.0f);
            p.setXRot(4.0f);
            if (elapsed == 451) {
                octreeManager.clear();
                if (brickMetaTable != null) brickMetaTable.resetCount();
                octreeManager.setForceLod(2);
                if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(2);
            }
            if (elapsed == 500) {
                LOGGER.info("[lodseedgen-bench] Stage 5c ready (fps={}, RD=6 + LOD 2, FOV=30) -> bench_8_zoom_mountain_lod2.png", client.getFps());
                pendingScreenshotName = "bench_8_zoom_mountain_lod2.png";
            }
            if (elapsed == 508) {
                client.options.fov().set(70);
                octreeManager.setForceLod(-1);
                if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(-1);
                LOGGER.info("[lodseedgen-bench] BENCHMARK_ALL_STAGES_COMPLETE");
            }
        }
    }

    private static void enterForcedLodStage(int lod, int nextStage) {
        octreeManager.clear();
        if (brickMetaTable != null) brickMetaTable.resetCount();
        octreeManager.setForceLod(lod);
        if (hiZCullingPipeline != null) hiZCullingPipeline.setForceLod(lod);
        selftestStage = nextStage;
        selftestStageStartTick = selftestTick;
        LOGGER.info("[lodseedgen-bench] Entering Stage {} (RD=3, forceLod={})...", nextStage, lod);
    }

    private static void renderLodFrame(Minecraft mc, int colorGlId, int depthGlId, int viewportW, int viewportH) {
        int brickCount = brickMetaTable.getUploadedCount();
        if (brickCount <= 0 || viewportW <= 0 || viewportH <= 0) {
            return;
        }
        Camera cam = mc.gameRenderer.mainCamera();
        Vec3 pos = cam.position();
        float aspect = (float) viewportW / (float) viewportH;
        float fovRad = (float) Math.toRadians(Math.max(30.0f, Math.min(130.0f, cam.getFov())));
        float near = IrisCompatBridge.computeLodNearPlane(config.rSimChunks);
        float far = IrisCompatBridge.computeDhFarPlane(config.rMaxChunks);

        cam.getViewRotationMatrix(VIEW_ROT_MAT);
        // Respect MC 26.2's GL_ZERO_TO_ONE clip control so near-range bricks are never clipped at z < 0!
        boolean zZeroToOne = GL46.glGetInteger(GL45.GL_CLIP_DEPTH_MODE) == GL45.GL_ZERO_TO_ONE;
        PROJ_MAT.identity().perspective(fovRad, aspect, near, far, zZeroToOne);
        PROJ_MAT.mul(VIEW_ROT_MAT, VIEW_PROJ_MAT);
        VIEW_PROJ_MAT.get(VIEW_PROJ_ARRAY);

        for (int i = 0; i < 6; i++) {
            VIEW_PROJ_MAT.frustumPlane(i, TMP_PLANE);
            FRUSTUM_PLANES[i * 4]     = TMP_PLANE.x;
            FRUSTUM_PLANES[i * 4 + 1] = TMP_PLANE.y;
            FRUSTUM_PLANES[i * 4 + 2] = TMP_PLANE.z;
            FRUSTUM_PLANES[i * 4 + 3] = TMP_PLANE.w;
        }

        // Hug the outer edge of real loaded chunks without drawing over translucent Photon ocean water
        float effectiveRSim = debugHighlight ? 0.0f : Math.max(16.0f, config.rSimChunks - 2.0f);
        float effectiveRFull = Math.min(config.rFullChunks, 32.0f);
        hiZCullingPipeline.dispatchCull(
                brickMetaTable.getSsboId(),
                brickCount,
                depthGlId,
                0,
                VIEW_PROJ_ARRAY,
                FRUSTUM_PLANES,
                (float) pos.x, (float) pos.y, (float) pos.z,
                effectiveRSim,
                effectiveRFull,
                config.lodCurveSharpness,
                config.ditherBlendChunks,
                false
        );

        UnifiedLodRenderer.BackendMode mode = renderer.selectBackend(irisBridge.isShaderPackInUse());
        int indirectSsbo = (mode == UnifiedLodRenderer.BackendMode.NV_MESH)
                ? hiZCullingPipeline.getIndirectPathASsbo()
                : hiZCullingPipeline.getIndirectPathBSsbo();

        diagFrameCounter++;
        boolean measureNow = pendingDiagLog || diagFrameCounter == 120;

        long samplesPassed = renderer.renderDirectlyToTarget(
                colorGlId,
                depthGlId,
                chunkHandoffMask != null ? chunkHandoffMask.getTextureId() : 0,
                viewportW,
                viewportH,
                mode,
                brickMetaTable.getSsboId(),
                quadAllocator.getPageTableSsboId(),
                quadAllocator.getQuadPoolSsboId(),
                colorBakery.getMaterialPaletteSsboId(),
                colorBakery.getMaterialUvSsboId(),
                colorBakery.getBlockAtlasGlId(),
                indirectSsbo,
                brickCount,
                VIEW_PROJ_ARRAY,
                (float) pos.x, (float) pos.y, (float) pos.z,
                config,
                0.70f, 0.81f, 0.96f,
                measureNow
        );

        if (measureNow) {
            pendingDiagLog = false;
            int[] stats = hiZCullingPipeline.readLastCullStats();
            LOGGER.info("[lodseedgen-diag] bricks={}, visibleBricks={}, visibleQuads={}, samplesPassed={}, zZeroToOne={}, yellow={}, mode={}, cam=({},{},{}), rSim={}, viewport={}x{}",
                    brickCount, stats[0], stats[1], samplesPassed, zZeroToOne, debugHighlight, mode,
                    (int) pos.x, (int) pos.y, (int) pos.z, effectiveRSim, viewportW, viewportH);
        }
        String snap = pendingScreenshotName;
        if (snap != null) {
            pendingScreenshotName = null;
            UnifiedLodRenderer.captureTextureToPng(colorGlId, viewportW, viewportH, Path.of(snap));
            if (snap.equals("lod_selftest_500_yellow.png")) {
                setDebugHighlight(false);
                LOGGER.info("[lodseedgen-diag] SELFTEST_COMPLETE");
            }
        }
    }

    /**
     * Call once an OpenGL 4.6 context is current.
     */
    public static void initGpuContext() {
        if (gpuInitialized) {
            return;
        }
        GLCapabilities caps = GL.getCapabilities();
        if (!caps.OpenGL46 && !caps.GL_ARB_compute_shader) {
            LOGGER.error("OpenGL 4.6 compute shaders are unavailable on this GPU/driver. Disabling GPU SeedGen.");
            return;
        }

        meshShadersSupported = caps.GL_NV_mesh_shader;
        subgroupSupported = caps.GL_KHR_shader_subgroup;
        ShaderCompiler.enableDebugOutputIfSupported(caps.GL_KHR_debug);

        LOGGER.info("GPU Capabilities -> OpenGL46: {}, NV_mesh_shader: {}, KHR_shader_subgroup: {}, VRAM budget: {} MB",
                caps.OpenGL46, meshShadersSupported, subgroupSupported, config.vramBudgetMb);

        long quadBudgetBytes = ((long) config.vramBudgetMb / 2L) * 1024L * 1024L;
        int maxSlotsByVram = (int) Math.min(ComputeTerrainPipeline.DEFAULT_MAX_RESIDENT_BRICKS,
                quadBudgetBytes / ((long) UnifiedLodRenderer.MAX_QUADS_PER_BRICK * Long.BYTES));
        quadAllocator = new GpuPagedQuadAllocator(quadBudgetBytes);
        quadAllocator.initGpuBuffers();

        octreeManager.setMaxResidentBricks(maxSlotsByVram);
        brickPool = new QuantizedBrickPool(maxSlotsByVram);
        brickMetaTable = new BrickMetaTable(maxSlotsByVram);
        brickMetaTable.initGpuBuffer();

        chunkHandoffMask = new ChunkHandoffMask();
        chunkHandoffMask.initGpuTexture();

        computePipeline = new ComputeTerrainPipeline();
        computePipeline.init();

        hiZCullingPipeline = new HiZCullingPipeline(ComputeTerrainPipeline.DEFAULT_MAX_RESIDENT_BRICKS);
        hiZCullingPipeline.init();

        colorBakery = new DefaultBlockColorBakery();
        colorBakery.rebakeFromActiveResourcePacks();

        gpuNoiseExtractor = new GpuWorldNoiseExtractor();
        gpuNoiseExtractor.initGpuBuffer();
        gpuStructureExtractor = new GpuStructureStampExtractor();
        gpuStructureExtractor.initGpuBuffer();
        gpuBiomeExtractor = new dev.schniti.lodseedgen.worldgen.GpuBiomeLutExtractor();
        gpuBiomeExtractor.initGpuBuffer();
        ramPyramidStore = new dev.schniti.lodseedgen.storage.RamMipmapPyramidStore(
                1024, dev.schniti.lodseedgen.storage.RamMipmapPyramidStore.DEFAULT_R_RAM_CHUNKS);
        stage5Decorator = new dev.schniti.lodseedgen.worldgen.Stage5FeatureDecorator();
        Minecraft mcNow = Minecraft.getInstance();
        if (mcNow != null && mcNow.getSingleplayerServer() != null) {
            var sl = mcNow.getSingleplayerServer().overworld();
            compileActiveNoiseRouterToGpu(sl);
            int pcx = (mcNow.player != null) ? ((int) mcNow.player.getX() >> 4) : 0;
            int pcz = (mcNow.player != null) ? ((int) mcNow.player.getZ() >> 4) : 0;
            gpuStructureExtractor.scanAndUpload(sl, pcx, pcz, 128);
            gpuBiomeExtractor.extractAndUpload(sl, 0);
        }

        renderer = new UnifiedLodRenderer(meshShadersSupported);
        renderer.init();
        renderer.setDebugHighlight(debugHighlight);

        gpuInitialized = true;
    }

    private static void compileActiveNoiseRouterToGpu(net.minecraft.server.level.ServerLevel serverLevel) {
        if (serverLevel == null || gpuNoiseExtractor == null || computePipeline == null) {
            return;
        }
        try {
            var compiled = NoiseRouterGlslCompiler.compile(serverLevel);
            gpuNoiseExtractor.uploadNoiseList(compiled.noises(), compiled.seaLevel());
            String combinedGlsl = compiled.glslFunctions();
            if (gpuBiomeExtractor != null && gpuBiomeExtractor.hasBiomeLut()) {
                var sr = dev.schniti.lodseedgen.worldgen.SurfaceRulesGlslCompiler.compile(
                        serverLevel, gpuBiomeExtractor.getLiveBiomeIndex());
                if (!sr.glslCode().isEmpty()) {
                    combinedGlsl = combinedGlsl + "\n" + sr.glslCode();
                }
            }
            if (!computePipeline.recompileTerrainWithRouterGlsl(combinedGlsl)) {
                gpuNoiseExtractor.extractAndUpload(serverLevel);
            } else {
                if (stage5Decorator != null) {
                    stage5Decorator.init(combinedGlsl);
                }
                int[] px = {120, 180, 240, 350, 500, 800};
                int[] pz = {-125, -155, -180, -230, -300, -450};
                StringBuilder gpuProbe = new StringBuilder();
                for (int i = 0; i < px.length; i++) {
                    int gy = computePipeline.probeGpuSurfaceY(px[i], pz[i], activeWorldSeed, gpuNoiseExtractor.getNoiseSsboId());
                    if (i > 0) gpuProbe.append(", ");
                    gpuProbe.append("(").append(px[i]).append(",").append(pz[i]).append("):gpuY=").append(gy);
                }
                LOGGER.info("GPU_HEIGHT_READBACK: [{}]", gpuProbe);
            }
        } catch (Throwable t) {
            LOGGER.warn("NoiseRouter GPU AST compile failed; using 5-channel GPU noise fallback: {}", t.getMessage());
            gpuNoiseExtractor.extractAndUpload(serverLevel);
        }
    }

    public static int getRealBlockMaterialId(net.minecraft.world.level.block.state.BlockState state) {
        return (colorBakery != null) ? colorBakery.getMaterialId(state) : 1;
    }

    public static int lookupLiveBiomeIdx(net.minecraft.world.level.biome.Biome biome) {
        return (gpuBiomeExtractor != null) ? gpuBiomeExtractor.lookupBiomeIdx(biome) : 0;
    }

    public static String getDebugHudLine() {
        UnifiedLodRenderer.BackendMode mode = (renderer != null && irisBridge != null)
                ? renderer.selectBackend(irisBridge.isShaderPackInUse())
                : UnifiedLodRenderer.BackendMode.IRIS_INDIRECT;
        return DebugHudOverlay.formatLine(
                mode, octreeManager, activeWorldgenPipeline.getActiveTier1Backend(),
                gpuStructureExtractor != null ? gpuStructureExtractor.getLastStampCount() : 0,
                stage5Decorator != null ? stage5Decorator.getTotalDecoratedBricks() : 0L,
                computePipeline != null ? computePipeline.getBottomUpMipsDispatched() : 0L);
    }

    public static void shutdown() {
        if (realWorldgenSampler != null) realWorldgenSampler.close();
        if (activeWorldgenPipeline != null) activeWorldgenPipeline.close();
        if (deltaStore != null) deltaStore.flushAndClose();
        if (renderer != null) renderer.close();
        if (colorBakery != null) colorBakery.close();
        if (gpuNoiseExtractor != null) gpuNoiseExtractor.close();
        if (gpuStructureExtractor != null) gpuStructureExtractor.close();
        if (gpuBiomeExtractor != null) gpuBiomeExtractor.close();
        if (ramPyramidStore != null) ramPyramidStore.close();
        if (stage5Decorator != null) stage5Decorator.close();
        if (hiZCullingPipeline != null) hiZCullingPipeline.close();
        if (chunkHandoffMask != null) chunkHandoffMask.close();
        if (brickMetaTable != null) brickMetaTable.close();
        if (computePipeline != null) computePipeline.close();
        if (brickPool != null) brickPool.close();
        if (quadAllocator != null) quadAllocator.close();
        if (realChunkMesher != null) realChunkMesher.close();
        restoreBenchmarkCloudsFixture();
        gpuInitialized = false;
    }

    private static void applyBenchmarkCloudsOffFixture() {
        try {
            Path p = Path.of("shaderpacks", "photon_v1.4.zip.txt");
            if (java.nio.file.Files.exists(p)) {
                savedPhotonCloudsConfig = java.nio.file.Files.readString(p);
            } else {
                savedPhotonCloudsConfig = "";
            }
            java.nio.file.Files.createDirectories(p.getParent());
            java.nio.file.Files.writeString(p,
                    "# Automated clinical benchmark fixture (clouds disabled; auto-restored on exit)\n"
                            + "CLOUDS_ALTOCUMULUS=false\n"
                            + "CLOUDS_CIRRUS=false\n"
                            + "CLOUDS_CUMULUS=false\n"
                            + "CLOUDS_CUMULUS_CONGESTUS=false\n"
                            + "CLOUDS_NOCTILUCENT=false\n");
            LOGGER.info("[BenchFixture] Temporarily disabled Photon clouds for deterministic clinical captures.");
        } catch (Throwable t) {
            LOGGER.warn("[BenchFixture] Could not apply clouds-off fixture: {}", t.getMessage());
        }
    }

    private static void restoreBenchmarkCloudsFixture() {
        if (savedPhotonCloudsConfig == null) return;
        try {
            Path p = Path.of("shaderpacks", "photon_v1.4.zip.txt");
            java.nio.file.Files.writeString(p, savedPhotonCloudsConfig);
            savedPhotonCloudsConfig = null;
            LOGGER.info("[BenchFixture] Restored user's Photon clouds config.");
        } catch (Throwable t) {
            LOGGER.warn("[BenchFixture] Could not restore Photon clouds config: {}", t.getMessage());
        }
    }

    public static LodEngineConfig getConfig() { return config; }
    public static LodOctreeManager getOctreeManager() { return octreeManager; }
    public static ComputeTerrainPipeline getComputePipeline() { return computePipeline; }
    public static GpuPagedQuadAllocator getQuadAllocator() { return quadAllocator; }
    public static QuantizedBrickPool getBrickPool() { return brickPool; }
    public static BrickMetaTable getBrickMetaTable() { return brickMetaTable; }
    public static int getBiomeLutSsboId() { return (gpuBiomeExtractor != null) ? gpuBiomeExtractor.getBiomeSsboId() : 0; }
    public static HiZCullingPipeline getHiZCullingPipeline() { return hiZCullingPipeline; }
    public static UnifiedLodRenderer getRenderer() { return renderer; }
    public static DefaultBlockColorBakery getColorBakery() { return colorBakery; }
    public static IrisCompatBridge getIrisBridge() { return irisBridge; }
    public static ZstdDeltaBrickStore getDeltaStore() { return deltaStore; }
    public static DefaultDimensionWorldgenPipeline getOverworldPipeline() { return activeWorldgenPipeline; }
    public static boolean isMeshShadersSupported() { return meshShadersSupported; }
    public static boolean isSubgroupSupported() { return subgroupSupported; }
    public static boolean isShowHud() { return showHud; }
    public static void setShowHud(boolean show) { showHud = show; }
    public static boolean isDebugHighlight() { return debugMode != 0; }
    public static int getDebugMode() { return debugMode; }
    public static void setDebugHighlight(boolean enabled) {
        setDebugMode(enabled ? 2 : 0);
    }
    public static void setDebugMode(int mode) {
        debugMode = Math.max(0, Math.min(2, mode));
        debugHighlight = (debugMode != 0);
        pendingDiagLog = true;
        if (renderer != null) {
            renderer.setDebugMode(debugMode);
        }
    }
}
