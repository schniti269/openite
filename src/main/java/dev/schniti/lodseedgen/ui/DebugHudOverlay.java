package dev.schniti.lodseedgen.ui;

import dev.schniti.lodseedgen.gpu.GpuPagedQuadAllocator;
import dev.schniti.lodseedgen.gpu.UnifiedLodRenderer;
import dev.schniti.lodseedgen.lod.BrickProvenance;
import dev.schniti.lodseedgen.lod.LodOctreeManager;
import dev.schniti.lodseedgen.worldgen.DimensionWorldgenPipeline;

import java.util.Map;

/**
 * Formats compact two-line debug HUD telemetry so it never clips on small windows.
 */
public final class DebugHudOverlay {
    private DebugHudOverlay() {}

    public static String formatLine(
            UnifiedLodRenderer.BackendMode backend,
            LodOctreeManager octree,
            GpuPagedQuadAllocator quadAllocator,
            DimensionWorldgenPipeline.Tier1Backend tier1Backend) {
        Map<BrickProvenance, Integer> hist = octree.getProvenanceHistogram();
        int real = hist.getOrDefault(BrickProvenance.REAL_CACHED, 0);
        return String.format("[Openite] %s | %s | Bricks: %d (real=%d) | Pending: %d",
                backend.name(), tier1Backend.name(), octree.getResidentCount(), real, octree.getPendingCount());
    }

    public static String formatSubLine(GpuPagedQuadAllocator quadAllocator, int rFull, int rMax) {
        return formatSubLine(quadAllocator, rFull, rMax, false);
    }

    public static String formatSubLine(GpuPagedQuadAllocator quadAllocator, int rFull, int rMax, boolean yellowDebug) {
        long usedMb = quadAllocator != null ? quadAllocator.getUsedBytes() / (1024 * 1024) : 0;
        long budgetMb = quadAllocator != null ? quadAllocator.getBudgetBytes() / (1024 * 1024) : 0;
        return String.format("R_full=%dc R_max=%dc | VRAM: %d/%dMB | [Key O] Config [P] Yellow:%s [F8] HUD",
                rFull, rMax, usedMb, budgetMb, yellowDebug ? "ON" : "OFF");
    }
}
