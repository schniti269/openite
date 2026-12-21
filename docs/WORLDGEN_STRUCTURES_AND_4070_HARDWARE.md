# Universal Worldgen (Mods, Structures, All Dimensions), Cloud Shaders & RTX 4070 Mobile (8 GB) Hardware Architecture

This document defines how `nvidium-lod-seedgen` achieves universal compatibility (vanilla, Tectonic, Terralith, all dimensions, and buildings/structures) while staying strictly inside an **8 GB VRAM budget** (targeted at an **RTX 4070 Laptop GPU: AD106, 4,608 CUDA cores, 36 SMs, 32 MB L2 cache, 128-bit 8 GB GDDR6**).

---

## 1. Universal 3-Tier Worldgen Architecture (Terrain + Structures + All Dimensions)

Pure GPU noise shaders can generate terrain at 300k+ chunks/sec, but they **cannot** run arbitrary modded Java Jigsaw structure placement (villages, mansions, bastions, ancient cities, YUNG's structures). To get both instant horizon fill AND real buildings across Overworld, Nether, End, and modded dimensions, split generation into three asynchronous tiers:

### Tier 1: N-Sized Terrain & Biomes (Instant Horizon Fill)
- **What it generates:** 3D terrain density, biomes, sea/lava level, Nether ceiling/floor, End void/islands, and surface block rules (grass, sand, snow, netherrack, end stone).
- **How it supports ALL mods & dimensions:**
  - Every dimension in Minecraft exposes a `NoiseGeneratorSettings` + `NoiseRouter` (`DensityFunction` AST) + `SurfaceRules.RuleSource`.
  - **Fast Path (JIT Graph Compiler — like `torch.compile`):** On world/dimension load, walk the active `NoiseRouter.finalDensity()` and `BiomeSource` AST. Lower standard datapack nodes (`Noise`, `ShiftedNoise`, `Spline`, `Add`, `Mul`, `Clamp`, `YClampedGradient`, `EndIslands`) into a fused GLSL 460 compute shader (`lod_terrain.comp`) compiled once per dimension. Most datapacks (including **Tectonic** and **Terralith**) are pure JSON `DensityFunction` graphs and lower directly to GPU!
  - **Universal Fallback (Multi-Core CPU N-Sized Sampler):** If a dimension or mod injects opaque Java `DensityFunction` lambdas that cannot be lowered to GLSL, automatically fall back to a lock-free multi-threaded `ForkJoinPool` using all CPU cores to evaluate `NoiseChunk` / `DensityFunction.compute()` at `2^LOD` spacing and stream packed `32x32x32` bricks into the exact same `VoxelPool` SSBO.

### Tier 2: Async Multi-Core CPU Structure & Feature Rasterizer (Buildings & Trees)
- **Why CPU:** Minecraft's `ChunkStatus.STRUCTURE_STARTS` runs structure placement math and recursive Jigsaw layout in Java without full block ticking, carvers, or lighting. It is fast enough to run asynchronously across all background CPU cores.
- **How it works:**
  1. A dedicated background worker pool (`Runtime.getRuntime().availableProcessors() - 2` threads) runs `ChunkGenerator.createStructures()` for chunks in Zone 2 & Zone 3 (and major landmarks like villages/mansions/monuments in Zone 4).
  2. For each placed `StructureStart`, iterate its `StructurePiece` bounding boxes and rasterize their block palettes directly into the corresponding LOD brick's `32x32x32` voxel array (downsampled to `2^LOD`), then flag the brick dirty so `lod_mesher.comp` re-meshes it on the GPU in <0.1 ms.
  3. **Result:** Horizon terrain appears in <2 seconds (Tier 1), and buildings/villages/trees stream in cleanly right behind it across all CPU cores (Tier 2) without ever stalling the main render thread.

### Tier 3: Iterative Real-Chunk Upgrade (Zone 2 Nvidium Plateau)
- Inside `R_full` (default 64–96 chunks), whenever real Minecraft/Sodium chunks finish generating or loading, their exact `1x1x1` geometry atomically replaces the Tier 1/2 LOD brick in VRAM.

---

## 2. Cloud Shaders & Far-Distance Iris Compatibility

Volumetric cloud shaders (Complementary, Photon, Bliss) commonly clip through or draw *in front of* distant LOD mountains for two reasons:
1. **Depth Buffer Separation:** Cloud shaders raymarch up to the distance stored in `depthtex0` (which only contains vanilla chunks out to `R_sim`, leaving `1.0` / `0.0` sky depth everywhere beyond).
2. **Far-Plane Clipping:** Cloud raymarchers clamp their maximum trace distance to `far` or `dhFarPlane`.

**Required Implementation Contract:**
- Expose **DH-compatible depth samplers and uniforms** (`dhDepthTex0`, `dhDepthTex1`, `dhNearPlane`, `dhFarPlane`, `dhRenderDistance`, `dhProjection`, `dhProjectionInverse`, `dhPreviousProjection`) and define `DISTANT_HORIZONS` (or `VOXY` when the shaderpack supports Voxy natively).
- Populate `dhDepthTex0` (opaque + translucent LOD depth) and `dhDepthTex1` (opaque-only LOD depth) using our extended far-plane projection.
- Cloud raymarchers automatically read `dhDepthTex0` + `dhProjectionInverse` to reconstruct true world-space mountain distances, so clouds wrap naturally *around* and *behind* distant peaks 1,000+ chunks away.

---

## 3. RTX 4070 Mobile (8 GB VRAM) Hardware Budget & Scaling Contract

Target Silicon: **AD106 (Ada Lovelace)** — 4,608 CUDA/shader cores (36 SMs), 32 MB L2 cache, 8 GB GDDR6 (128-bit, 256 GB/s).

### Strict 8 GB VRAM Allocation Budget
Exceeding ~7.2 GB causes Windows WDDM to page VRAM over PCIe into system RAM, cutting FPS by 50–80%. Reserve headroom for the OS, Minecraft, Sodium, and Iris:

| Consumer | Budget (8 GB Card) | Notes |
| :--- | :--- | :--- |
| Windows DWM + Driver Overhead | ~0.8 GB | Unavoidable baseline |
| Minecraft + Sodium + Resource Packs | ~1.2 GB | Textures, Zone 1 chunks, entities |
| Iris Shaders (G-Buffers + 2048–4096 Shadow Map) | ~1.5–2.0 GB | Heavy packs (Complementary/Photon) |
| **Our Mod: Zone 2 Full-Res Nvidium Pool (`R_full=64c`)** | **~1.1 GB** | Packed compact quads; LRU evicted |
| **Our Mod: Zone 3/4 LOD Voxel + 64-Bit Quad Pool** | **~1.1 GB** | 4,096 active bricks + 64-bit quads + Hi-Z |
| **Safety Margin** | **~1.8 GB** | Prevents PCIe paging stutter |

### Hardware-Bound Scaling Design
- **FPS bound by GPU Shader/CUDA Cores:** Keep all per-frame work (culling, Hi-Z, meshlet expansion, shading) 100% GPU-resident with zero CPU readbacks. Packing quads to 8 bytes (`uint64_t`) maximizes hit rate inside the AD106's **32 MB L2 cache**, offsetting its narrow 128-bit memory bus.
- **Render Distance / History bound by System RAM + Disk:** Keep the active GPU ring strictly capped to the 2.2 GB VRAM pool. Store evicted bricks in off-heap System RAM (using Java 25 `MemorySegment` / `Arena` to avoid GC pauses) backed by an async Zstd disk cache. Streaming a 128 KB brick over PCIe 4.0 x16 takes ~5 microseconds.

---

## 4. Graphics API Strategy (MC 26.4 OpenGL vs. Vulkan + AMD/Intel Compatibility)

- **Minecraft 26.4 Default:** Mojang switched Java Edition 26.4's default to **Prefer Vulkan** (with **Prefer OpenGL** selectable in Video Settings). Java Edition does **not** use DirectX.
- **Why OpenGL 4.6 First:**
  - Iris shaderpacks and Nvidium's mesh-shader pipeline are mature on OpenGL 4.6.
  - Instruct users on MC 26.4 to set `Options -> Video Settings -> Graphics API -> Prefer OpenGL` until Iris's Vulkan shader pipeline stabilizes.
- **Built-In AMD & Intel Compatibility (Zero Extra Mod Needed):**
  - Because **Path B** (required for Iris Shaders) already uses standard **OpenGL 4.6 Compute Shaders + `glMultiDrawElementsIndirect`** with zero NVIDIA-only extensions, AMD and Intel GPUs automatically run on Path B out of the box—while NVIDIA RTX cards unlock Path A (`GL_NV_mesh_shader`) whenever shaders are off.
