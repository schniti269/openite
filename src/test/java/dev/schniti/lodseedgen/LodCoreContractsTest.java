package dev.schniti.lodseedgen;

import dev.schniti.lodseedgen.config.LodEngineConfig;
import dev.schniti.lodseedgen.gpu.GpuPagedQuadAllocator;
import dev.schniti.lodseedgen.gpu.PagedQuadAllocator;
import dev.schniti.lodseedgen.gpu.QuantizedBrickPool;
import dev.schniti.lodseedgen.lod.BrickProvenance;
import dev.schniti.lodseedgen.lod.LodNodeKey;
import dev.schniti.lodseedgen.lod.LodOctreeManager;
import dev.schniti.lodseedgen.lod.LodZonePolicy;
import dev.schniti.lodseedgen.render.DefaultBlockColorBakery;
import dev.schniti.lodseedgen.render.IrisCompatBridge;
import dev.schniti.lodseedgen.storage.ZstdDeltaBrickStore;
import dev.schniti.lodseedgen.worldgen.DensityFunctionCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

final class LodCoreContractsTest {

    @Test
    void nodeKeyRoundTripsSignedCoordinates() {
        long key = LodNodeKey.pack(3, -1234, 42, 9876);
        assertEquals(3, LodNodeKey.unpackLod(key));
        assertEquals(-1234, LodNodeKey.unpackX(key));
        assertEquals(42, LodNodeKey.unpackY(key));
        assertEquals(9876, LodNodeKey.unpackZ(key));
        assertEquals(8, LodNodeKey.voxelSizeBlocks(3));
        assertEquals(256, LodNodeKey.brickWorldSizeBlocks(3));

        long parent = LodNodeKey.parent(key);
        assertEquals(4, LodNodeKey.unpackLod(parent));
        assertEquals(-1234 >> 1, LodNodeKey.unpackX(parent));
        assertEquals(42 >> 1, LodNodeKey.unpackY(parent));
        assertEquals(9876 >> 1, LodNodeKey.unpackZ(parent));
    }

    @Test
    void zonePolicyAndLodCurveAreMonotonic() {
        LodEngineConfig cfg = LodEngineConfig.forVramMb(8188);
        assertEquals(64, cfg.rFullChunks);
        assertEquals(2200, cfg.vramBudgetMb);

        assertEquals(LodZonePolicy.Zone.ZONE_1_REAL_MC, LodZonePolicy.classify(16f, cfg));
        assertEquals(LodZonePolicy.Zone.ZONE_2_STAGE5_PYRAMID, LodZonePolicy.classify(48f, cfg));
        assertEquals(LodZonePolicy.Zone.ZONE_3_LOD_TRANSITION, LodZonePolicy.classify(128f, cfg));
        assertEquals(LodZonePolicy.Zone.ZONE_4_SEEDGEN_HORIZON, LodZonePolicy.classify(512f, cfg));
        assertEquals(LodZonePolicy.Zone.OUT_OF_RANGE, LodZonePolicy.classify(cfg.rMaxChunks + 100f, cfg));

        assertEquals(0, LodZonePolicy.computeTargetLod(64f, 64f, 1.1f));
        int prev = 0;
        for (float d = 65f; d <= 2048f; d += 32f) {
            int cur = LodZonePolicy.computeTargetLod(d, 64f, 1.1f);
            assertTrue(cur >= prev && cur <= LodOctreeManager.MAX_LOD_LEVEL);
            prev = cur;
        }
    }

    @Test
    void provenanceIsMonotonicAndProtectsPlayerEdits() {
        assertTrue(BrickProvenance.EMPTY.canBeReplacedBy(BrickProvenance.SEEDGEN_COARSE, 1, 1));
        assertTrue(BrickProvenance.SEEDGEN_COARSE.canBeReplacedBy(BrickProvenance.SEEDGEN_TERRAIN, 1, 1));
        assertFalse(BrickProvenance.SEEDGEN_TERRAIN.canBeReplacedBy(BrickProvenance.SEEDGEN_COARSE, 1, 1));
        assertTrue(BrickProvenance.SEEDGEN_TERRAIN.canBeReplacedBy(BrickProvenance.SEEDGEN_TERRAIN, 1, 2));
        assertFalse(BrickProvenance.PLAYER_MODIFIED.canBeReplacedBy(BrickProvenance.REAL_CACHED, 1, 99));
        assertTrue(BrickProvenance.PLAYER_MODIFIED.canBeReplacedBy(BrickProvenance.PLAYER_MODIFIED, 1, 2));
    }

    @Test
    void octreeBootstrapsCoarseFirst() {
        LodEngineConfig cfg = LodEngineConfig.forVramMb(8188);
        LodOctreeManager octree = new LodOctreeManager(cfg, 4096);
        octree.updateAroundCamera(0, 64, 0);
        assertTrue(octree.getPendingCount() > 0);

        Long first = octree.pollNextGenTask();
        assertNotNull(first);
        assertTrue(LodNodeKey.unpackLod(first) >= 4, "Cold-start bootstrap must schedule coarse LODs first");
    }

    @Test
    void pagedQuadAllocatorReusesPagesAndEnforcesBudget() {
        try (GpuPagedQuadAllocator alloc = new GpuPagedQuadAllocator(PagedQuadAllocator.PAGE_SIZE_BYTES * 4L)) {
            int[] p1 = alloc.allocatePages(1L, 300); // needs 2 pages
            assertEquals(2, p1.length);
            assertEquals(2 * PagedQuadAllocator.PAGE_SIZE_BYTES, alloc.getUsedBytes());

            int[] p2 = alloc.allocatePages(2L, 512); // needs 2 pages
            assertEquals(2, p2.length);
            assertThrows(OutOfMemoryError.class, () -> alloc.allocatePages(3L, 1));

            alloc.freePages(1L);
            assertTrue(alloc.canAllocate(512));
        }
    }

    @Test
    void quantizedBrickPoolSpillsToOffHeapMemorySegment() {
        try (QuantizedBrickPool pool = new QuantizedBrickPool(2)) {
            assertEquals(0, pool.acquireSlot(10L));
            assertEquals(1, pool.acquireSlot(20L));
            assertEquals(-1, pool.acquireSlot(30L));

            byte[] sample = new byte[QuantizedBrickPool.QUANTIZED_BYTES_4BIT];
            sample[0] = 42;
            sample[sample.length - 1] = -17;
            pool.spillToRam(10L, sample);

            byte[] restored = pool.restoreFromRam(10L);
            assertNotNull(restored);
            assertArrayEquals(sample, restored);
        }
    }

    @Test
    void densityCompilerHandlesStandardAndOpaqueNodes() {
        DensityFunctionCompiler compiler = new DensityFunctionCompiler();
        var ast = new DensityFunctionCompiler.BinaryOpNode(
                "add",
                new DensityFunctionCompiler.YGradientNode(-64, 320, 1.0, -1.0),
                new DensityFunctionCompiler.ConstantNode(0.25)
        );
        var ok = compiler.compileAst(ast);
        assertTrue(ok.gpuCompatible());
        assertTrue(ok.glslFunctionBody().contains("mix("));

        var bad = compiler.compileAst(new DensityFunctionCompiler.OpaqueModdedNode("mod.custom.CrazyDensity"));
        assertFalse(bad.gpuCompatible());
        assertNotNull(bad.fallbackReason());
    }

    @Test
    void deltaStoreRoundTripsAsync(@TempDir Path dir) {
        ZstdDeltaBrickStore store = new ZstdDeltaBrickStore(dir);
        byte[] payload = new byte[]{1, 2, 3, 4, 5, 5, 5, 5, 9};
        store.saveModifiedBrickAsync("minecraft:overworld", 0xCAFEBABEL, payload);
        store.flushAndClose();

        ZstdDeltaBrickStore reader = new ZstdDeltaBrickStore(dir);
        Optional<byte[]> loaded = reader.loadModifiedBrick("minecraft:overworld", 0xCAFEBABEL);
        reader.flushAndClose();
        assertTrue(loaded.isPresent());
        assertArrayEquals(payload, loaded.get());
    }

    @Test
    void irisBridgeAndConfigRoundTrip(@TempDir Path dir) throws Exception {
        LodEngineConfig cfg = new LodEngineConfig();
        cfg.rFullChunks = 96;
        cfg.lodCurveSharpness = 0.85f;
        Path file = dir.resolve("lodseedgen.properties");
        cfg.save(file);

        LodEngineConfig loaded = LodEngineConfig.load(file);
        assertEquals(96, loaded.rFullChunks);
        assertEquals(0.85f, loaded.lodCurveSharpness, 1e-4f);

        assertEquals(16384f * 1.5f, IrisCompatBridge.computeDhFarPlane(1024), 0.1f);
        assertEquals(128f, IrisCompatBridge.computeLodNearPlane(16), 0.1f);

        long lava = DefaultBlockColorBakery.buildDefaultPalette()[7];
        assertEquals(255L, (lava >>> 32) & 0xFFL); // full emissive
    }
}
