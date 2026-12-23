# Changelog

## [0.3.0-alpha] - 2026-12-23
### Highlights
- **v0.3 Two-Axis Architecture:** 5-Stage Strictly Additive Feature Pipeline paired with a Sparse Virtual Mipmap Pyramid (Tier A 2.2 GB VRAM L1 cache + Tier B 1 GB off-heap Java 25 `MemorySegment` RAM + Tier C NVMe Zstd delta cache).
- **100% GPU Stages 1–3 (GLSL 460):** Live `NoiseRouter` + 6D Climate Biome LUT + Full `SurfaceRules` AST compiler (vanilla + Tectonic + modded worldgen, zero fallback).
- **Stage 4 Hybrid Structures:** Async `O(1)` `RandomSpread` Jigsaw `StructureStart` piece extraction stamped directly into GPU voxels.
- **Stage 5 Exact CPU Features:** Async 4 KB persistent-mapped GPU surface readback feeding exact Minecraft `PlacedFeature` trees/flora out to 64 chunks, with chained bottom-up occupancy-weighted mip-pooling (`LOD 0 → 1 → 2 → 3`).
- **Extreme Horizons & Distant Canopies:** 1,048,576-block (`65,536`-chunk) view distance with top-canopy distant tree impostors out to ~64 km, full **Iris Shaders** (`dh_terrain` / `dh_water` reverse-Z) compatibility, and native **Sodium** Video Settings integration.
