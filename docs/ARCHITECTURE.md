# Architecture: `nvidium-lod-seedgen` (v0.3 Paradigm)

## 1. Core Architecture: Two Orthogonal Axes
`nvidium-lod-seedgen` decouples **Worldgen Feature Refinement (Axis A)** from **Geometric Mipmap Compression (Axis B)** so every stage builds strictly on top of the previous stage's exact math — never throwing away work or popping between approximate LODs.

### Axis A: The 5-Stage Strictly Additive Feature Pipeline
| Stage | Name | Compute Engine | Output (Strictly Additive) |
| :--- | :--- | :--- | :--- |
| **Stage 1** | **3D Terrain Shape (`NOISE`)** | **100% GPU** (`NoiseRouterGlslCompiler`) | Compiles live `router.finalDensity()` + smeared `BlendedNoise` + `Spline` + `IntervalSelect` + `Marker(Cache2D)` AST into GLSL 460 (`0` fallback nodes). |
| **Stage 2** | **6D Climate Biomes (`BIOMES`)** | **100% GPU** (`GpuBiomeLutExtractor`) | L2-resident 5D/6D climate LUT (`153 KB`) + live `defaultBlock`/`defaultFluid` + exact biome grass/foliage/water tints. |
| **Stage 3** | **Full `SurfaceRules` AST (`SURFACE`)** | **100% GPU** (`SurfaceRulesGlslCompiler`) | Compiles the dimension's live `NoiseGeneratorSettings.surfaceRule()` AST (`Y`, `Water`, `Steep`, `Biome`, `NoiseThreshold`, `StoneDepth`, `Bandlands`, `BlockRuleSource`, modded wrappers) natively to GLSL using the `4,096`-block universal `BuiltInRegistries.BLOCK` atlas SSBO (`DefaultBlockColorBakery`). |
| **Stage 4** | **Real Structures (`STRUCTURES`)** | **Hybrid CPU Template -> GPU Raster** (`GpuStructureStampExtractor`) | Assembles real `StructureStart` Jigsaw layouts & piece block templates once on CPU (`< 50 ms` for ~50–100 surface structures) -> uploads to GPU SSBO -> rasterizes exact real buildings on GPU. |
| **Stage 5** | **Exact Surface `FEATURES` (Zone 2)** | **Async 2D GPU Readback -> CPU Virtual `WorldGenLevel`** | Reads back `~4 KB/brick` 2D `(height, biome, surfaceMat)` from GPU Stages 1–3 into a lightweight virtual `WorldGenLevel` on background CPU workers to run Minecraft's real `FEATURES` (exact trees, giant trees, flora, snow layers, modded decorators) without repeating CPU `NoiseChunk` math (with surface-only `ProtoChunk` per-mod fallback). |

### Axis B: Sparse Virtual Mipmap Pyramid & 3-Tier Memory Hierarchy
| Tier | Medium | Budget | Role |
| :--- | :--- | :--- | :--- |
| **Tier A (L1)** | GPU VRAM (`GpuPagedQuadAllocator`) | Hard cap `<= 2,200 MB` | Only currently visible meshed 64-bit (`uint64_t`) quad pages (`2 KB` pages, zero fragmentation). |
| **Tier B (L2)** | Off-Heap System RAM (Java 25 `MemorySegment`) | `2–4 GB` (`R_ram = 256c..512c`) | Real `1×1` surface chunks (Stages 1–5 + player edits) + occupancy-weighted bottom-up GPU mip levels (`LOD 0 -> 1 -> 2 -> 3` via `mip_downsample.comp`). Streamed to VRAM via persistent mapped PCIe staging ring (`GL_MAP_PERSISTENT_BIT`). |
| **Tier C (L3)** | NVMe Zstd Disk Cache (`ZstdDeltaBrickStore`) | Disk | Persists evicted chunks & `PLAYER_MODIFIED` deltas so revisited areas reload instantaneously. |

- **Inside `R_ram` (`0 .. 256c`):** Real `1×1` chunks generate once into Tier B RAM; `LOD 1..3` are pooled **bottom-up** (`2×2×2` occupancy-weighted priority where surface/leaf/roof blocks beat air at `>= 25%` occupancy, preserving exact forest & village silhouettes and colors).
- **Beyond `R_ram` (`256c .. 65,536c` / `1,048,576` blocks):** Top-down GPU Stages 1–3 coarse fallback fills outer pyramid slots at `5M–17M ch/s`, atomically replaced if the player flies into unbaked territory.
- **Screen-Space Error (SSE) Selection:** Active mip level switches when 1 voxel projects below `~1.5 px` (naturally increasing mountain/zoom detail) with `4×4` Bayer dithering across transitions.

## 2. Dual Rendering Backend (Nvidium-Style + Iris Shaders)
- **Path A (Shaders OFF):** `GL_NV_mesh_shader` (`lod_mesh.mesh` + `lod_mesh.frag`, 16 quads/workgroup, subgroup compaction).
- **Path B (Iris Shaders ON + AMD/Intel):** Zero-VBO `glMultiDrawElementsIndirect` inside Iris's native `dh_terrain` / `dh_water` pipeline (`IrisDhPipelineBridge`, Reverse-Z `GL_ZERO_TO_ONE`, `12m` near plane + `depthtex0` sky-masking for zero flying gaps).

## 3. Target Hardware & Guardrails
- **Primary Silicon:** NVIDIA RTX 4070 Laptop GPU (AD106, 36 SMs, 4,608 cores, 32 MB L2, 8 GB GDDR6).
- **Strict Contracts:** `<= 2,200 MB` VRAM, `0` GL errors, `0` chunk load errors, `120–174 FPS` with Iris + Photon v1.4 shaders at `1,048,576`-block view distance, strict clean-room MIT code.
