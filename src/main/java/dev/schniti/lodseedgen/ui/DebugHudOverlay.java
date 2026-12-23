package dev.schniti.lodseedgen.ui;

import dev.schniti.lodseedgen.gpu.GpuPagedQuadAllocator;
import dev.schniti.lodseedgen.gpu.UnifiedLodRenderer;
import dev.schniti.lodseedgen.lod.BrickProvenance;
import dev.schniti.lodseedgen.lod.LodOctreeManager;
import dev.schniti.lodseedgen.storage.RamMipmapPyramidStore;
import dev.schniti.lodseedgen.worldgen.DimensionWorldgenPipeline;

import java.util.Map;

/**
 * Formats compact two-line live Openite v0.3 telemetry HUD (toggled via F8).
 */
public final class DebugHudOverlay {
    private DebugHudOverlay() {}

    public static String formatLine(
            UnifiedLodRenderer.BackendMode backend,
            LodOctreeManager octree,
            GpuPagedQuadAllocator quadAllocator,
            DimensionWorldgenPipeline.Tier1Backend tier1Backend) {
        return formatLine(backend, octree, tier1Backend, 0, 0L, 0L);
    }

    public static String formatLine(
            UnifiedLodRenderer.BackendMode backend,
            LodOctreeManager octree,
            DimensionWorldgenPipeline.Tier1Backend tier1Backend,
            int stage4Pieces,
            long stage5Bricks,
            long bottomUpMips) {
        Map<BrickProvenance, Integer> hist = octree.getProvenanceHistogram();
        int real = hist.getOrDefault(BrickProvenance.REAL_CACHED, 0);
        return String.format("[Openite] %s | S1-3:%s | S4:%dp | S5:%db | Mips:%d | Bricks:%d (real=%d, q=%d)",
                backend.name(),
                tier1Backend == DimensionWorldgenPipeline.Tier1Backend.GPU_COMPILED_GLSL ? "GPU" : tier1Backend.name(),
                stage4Pieces, stage5Bricks, bottomUpMips,
                octree.getResidentCount(), real, octree.getPendingCount());
    }

    public static String formatSubLine(GpuPagedQuadAllocator quadAllocator, int rFull, int rMax, boolean yellowDebug) {
        return formatSubLine(quadAllocator, null, rFull, rMax, yellowDebug);
    }

    public static String formatSubLine(
            GpuPagedQuadAllocator quadAllocator,
            RamMipmapPyramidStore ramStore,
            int rFull, int rMax, boolean yellowDebug) {
        long vramUsedMb = quadAllocator != null ? quadAllocator.getUsedBytes() / (1024 * 1024) : 0;
        long vramBudgetMb = quadAllocator != null ? quadAllocator.getBudgetBytes() / (1024 * 1024) : 0;
        long ramUsedMb = ramStore != null ? ramStore.getUsedBytes() / (1024 * 1024) : 0;
        long ramBudgetMb = ramStore != null ? ((long) ramStore.getMaxSlots() * RamMipmapPyramidStore.BRICK_BYTES) / (1024 * 1024) : 0;
        int rRam = ramStore != null ? ramStore.getRRamChunks() : 256;
        return String.format("S5=128c RAM=%dc Max=%dc | RAM:%d/%dMB VRAM:%d/%dMB | [O] Config [P] Debug:%s [F8] HUD",
                rRam, rMax, ramUsedMb, ramBudgetMb, vramUsedMb, vramBudgetMb, yellowDebug ? "ON" : "OFF");
    }
}
