# `nvidium-lod-seedgen` — V2 Architecture: 5-Stage Progressive Refinement Pipeline

> **Core Paradigm Shift (Iter 90+):**
> Stop treating distant LODs as separate fake procedural approximations that throw away work and pop when you get closer.
> Instead, our engine is a **5-Stage Strictly Additive Progressive Worldgen Refinement Pipeline** where **Stages 1–3 run 100% natively on the GPU at 5M+ ch/s**, **Stage 4 uses Hybrid CPU Templates -> GPU Rasterization**, and **Stage 5 runs lightweight surface-only `FEATURES` on background CPU workers** strictly on top of already-computed terrain!

---

## The 5 Progressive Refinement Stages

| Stage | Worldgen Phase | Compute Engine | What It Adds (Strictly Additive) | Reach |
| :--- | :--- | :--- | :--- | :--- |
| **Stage 1** | **`NOISE` (3D Terrain Shape)** | **100% GPU** (`NoiseRouterGlslCompiler` -> GLSL 460) | Compiles Minecraft's live `router.finalDensity()` + smeared `BlendedNoise` + `IntervalSelect` + `Spline` + `Marker(Cache2D)` AST directly to GPU compute (`0` fallbacks). Generates watertight terrain surfaces to the world border in `< 0.2s`. | `0 .. 65,536` chunks (`1,048,576` blocks) |
| **Stage 2** | **`BIOMES` (Climate & Tints)** | **100% GPU** (`GpuBiomeLutExtractor` 5D LUT in L2) | Queries Minecraft's live `MultiNoiseBiomeSource` (or non-MultiNoise fallback for End/modded dims) into a `153 KB` L2-resident 5D LUT providing exact live biome IDs, grass/foliage/water tints, and `defaultBlock`/`defaultFluid` (e.g. lava planets work automatically). | `0 .. 65,536` chunks (fused with Stage 1) |
| **Stage 3** | **`SURFACE` (Full `SurfaceRules`)** | **100% GPU** (`SurfaceRulesGlslCompiler` -> GLSL 460) | Compiles the dimension's **entire live `NoiseGeneratorSettings.surfaceRule()` AST** (`Sequence`, `Test`, `Biome`, `Y`, `Water`, `Steep`, `StoneDepth`, `NoiseThreshold`, `Temperature`, `Bandlands`, `Not`, `BlockRule`, + modded/Lithostitched wrappers) directly into GLSL 460 using the universal `4,096`-block `BuiltInRegistries.BLOCK` atlas SSBO. **Zero hardcoded biome/block whitelists.** | `0 .. 65,536` chunks (fused with Stage 1+2 @ `5M+ ch/s`) |
| **Stage 4** | **`STRUCTURES` (Real Buildings)** | **Hybrid CPU Template -> GPU Raster** (`GpuStructureTemplateBaker`) | Computes real `StructureStart` Jigsaw piece bounding boxes & block templates once on CPU for the ~50–100 surface structures within 4 km (`< 50 ms`), uploads them to a GPU SSBO, and stamps **100% real villages, temples, outposts, and modded structures** onto Stage 1–3 terrain on the GPU. | `0 .. 256+` chunks (`4 km+`) |
| **Stage 5** | **`FEATURES` & Real Blocks (`REAL_CACHED`)** | **Multi-Threaded CPU Surface-Only -> Zone 2 `QuadPool`** | Runs Minecraft's real surface `FEATURES` (exact real trees, giant jungle/redwood/pine trees, flora, modded decorators) and live `LevelChunk` capture (`RealChunkBrickMesher`, `34³` halo, top-down 2D greedy mesh) into Zone 2 VRAM — never overwritten by lower stages (`BrickProvenance.REAL_CACHED` / `PLAYER_MODIFIED`). **Zero close-range popping.** | `0 .. 64+` chunks + all visited chunks |

---

## Two Orthogonal Axes: Spatial LOD (`0..12`) × Feature Stage (`1..5`)

Spatial downsampling (our watertight `LOD 0..12` Chebyshev clipmap) and worldgen feature refinement (`Stages 1..5`) are **two orthogonal axes**, never replacements for each other:

| Distance Ring | Spatial LOD (Chebyshev Clipmap) | Feature Stage (5-Stage Additive Ladder) |
| :--- | :--- | :--- |
| **Zone 1 (`0 .. 16c`)** | `1×1` (Vanilla / Sodium) | Full Minecraft (all 5 stages + ticks/entities) |
| **Zone 2 (`16 .. 48c`)** | `1×1` (`LOD 0`, `32³` bricks) | Stages 1–3 (GPU) + Stage 4 (GPU Real Structure Stamps) + **Stage 5 (Exact CPU `FEATURES` Trees/Flora)** |
| **Zone 3 (`48 .. 256c`)** | `2×2` to `4×4` (`LOD 1–2`) | Stages 1–3 (GPU) + Stage 4 (GPU Real Structure Stamps) + GPU Tree Impostors |
| **Zone 4 (`256 .. 65,536c`)** | `8×8` to `4096×4096` (`LOD 3–12`) | Stages 1–3 (Full GPU `NoiseRouter` + `Biomes` + compiled `SurfaceRules` AST) |

### Stage 5 Execution Strategy (Zero Redundant CPU Noise Math)
- **Approach A (Primary — Async 2D GPU Readback):** After the GPU finishes Stages 1–3 for a Zone 2 brick (`32×32` columns), read back only the tiny 2D `(height, biomeId, surfaceMatId)` array (`~4 KB/brick`) asynchronously over PCIe into a lightweight virtual `WorldGenLevel` on CPU worker threads so `Feature.place()` places exact trees & flora **without ever running CPU `NoiseChunk`**.
- **Approach B (Per-Mod Fallback):** For mods whose custom `Feature.place()` requires full 3D `ProtoChunk` internals, fall back cleanly to surface-only Zone 2 `ChunkStatus.FEATURES` -> `RealChunkBrickMesher`.

## Key Engineering Invariants
1. **Zero Hardcoded Block or Biome Whitelists:** Every block comes from `BuiltInRegistries.BLOCK` (`1,189+` live vanilla + modded blocks with real `BlockStateModelSet` atlas UVs); every biome, fluid, and surface rule comes from Minecraft's live `NoiseGeneratorSettings` and `BiomeSource`.
2. **Spatial LOD (`0..12`) is Pure Rendering Compression, Not a Separate Generator:** The same 5-Stage worldgen pipeline feeds all spatial scales (`32m .. 131km` bricks) inside a strict `<= 2,200 MB` VRAM budget on an 8 GB RTX 4070 Laptop GPU at `120–174 FPS` with Iris + Photon v1.4 shaders.
3. **Watertight & Zero-Gap Handoff:** `12m` DH near plane + `depthtex0` sky-masking keeps LOD drawn over unloaded/generating chunks at any flight speed, and `6`-voxel brick skirts + vertical brick-boundary bridges eliminate all cliff void holes.
4. **Automatic Benchmark Fixtures:** Clinical & flicker benchmarks automatically disable Photon clouds during capture and restore the user's cloud config on exit.
