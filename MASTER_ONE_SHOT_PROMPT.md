# MASTER ONE-SHOT BUILD PROMPT & DESIGN DOCUMENT: `nvidium-lod-seedgen`

You are an autonomous GPU systems, graphics, and Minecraft Fabric engineering agent running on the user's local PC (**NVIDIA RTX 4070 Laptop GPU / AD106 / 8 GB VRAM**, Modrinth App installed).

Your mission is to complete **`https://github.com/schniti269/nvidium-lod-seedgen`** into a working, high-performance, **MIT-licensed, clean-room Fabric client mod**: a **unified Nvidium-style GPU-driven LOD renderer + universal GPU/CPU SeedGen engine** that works with **Fabric, Sodium, and Iris Shaders** (including volumetric cloud shaders, modded terrain like Tectonic/Terralith, structures/buildings, and all dimensions).

---

## 1. PRODUCT VISION & USER PHILOSOPHY

1. **One Unified Mod (Kill the 4-Mod Voxy Stack):**
   Players currently need 4 disconnected mods (Voxy + VoxyGen + Voxy SeedGen + an external LOD dithering mod) with confusing, opaque configs. This mod replaces all of them with **one cohesive Nvidium-style engine** controlled by **5 simple sliders** and a single tunable **LOD Curve**.
2. **Keep Nvidium's Superpower, Remove Its 1-Hour Wait:**
   Pure Nvidium renders full `1x1x1` blocks out to 64–128+ chunks on the GPU, but leaves empty void until the CPU generates real chunks and hits a quadratic $O(R^2)$ VRAM wall past ~128 chunks. We keep a razor-sharp **Zone 2 `1x1x1` Nvidium hybrid plateau** (`R_sim .. R_full`), fill unvisited areas instantly with N-sized GPU SeedGen + async CPU structures, iteratively upgrade Zone 2 bricks to real `1x1x1` chunks as you explore, and transition smoothly into logarithmic $O(\log R)$ LODs out to **2,048 chunks**.
3. **Leave Standard Minecraft Alone:**
   Do NOT mess with Minecraft's Zone 1 simulation, server ticking, entities, redstone, or Sodium's `ChunkBuilder`. Coexist cleanly.
4. **Apply ML/AI Inference-Engine Systems Tricks to Graphics:**
   Treat real-time voxel rendering as a memory-bandwidth and cache-locality problem (just like LLM serving):
   - **4-Bit Per-Brick Palette Quantization (AWQ/GPTQ pattern):** Store a 16-entry local block palette per `32x32x32` brick and pack voxels at 4 bits (**16 KB/brick** instead of 128 KB — 8x VRAM reduction; spill to 8-bit 32 KB only if a brick has >16 unique materials).
   - **Fused SRAM Gen + Mesh Kernel (FlashAttention pattern):** Generate `32x32x32` (+1 border halo) inside Ada SM `shared` memory (`<= 32 KB`), `barrier()`, and greedy-mesh exposed faces directly to 8-byte `uint64_t` quads without writing raw voxels to GDDR6. (Automatically fall back to 2-pass `VoxelPool` if a deep modded `DensityFunction` AST exceeds ~80 registers/thread.)
   - **Paged Quad Pool (PagedAttention / vLLM KV-Cache pattern):** Manage `QuadPool` as fixed **2 KB pages** (`256 × uint64_t` quads) mapped by a GPU page-table SSBO (`PagedQuadAllocator.java`). Zero VRAM fragmentation when Zone 2 bricks upgrade from SeedGen to real `1x1x1` chunks. Evicted pages spill to off-heap Java 25 `MemorySegment` System RAM + async Zstd disk cache.
   - **Speculative Decoding (Draft + Verify):** Tier 1 GPU SeedGen drafts 2,048 chunks in seconds; Tier 2 CPU structures and Tier 3 real Sodium chunks verify and atomically upgrade.
   - **Warp Stream Compaction:** Use `GL_KHR_shader_subgroup` (`subgroupExclusiveAdd`, `subgroupClusteredMax`, `subgroupElect`) to eliminate global `atomicAdd` contention.
5. **Strict Clean-Room MIT Code:**
   All architectural patterns inspired by open-source repos (`MCRcortex/nvidium`, `MCRcortex/voxy`, `MCRcortex/vulkanite`, `CaffeineMC/sodium`, `IrisShaders/Iris`) must be written cleanly from scratch under MIT. Never copy-paste LGPL or All-Rights-Reserved code.

---

## 2. TARGET HARDWARE & STRICT 8 GB VRAM CONTRACT

- **Primary Silicon:** NVIDIA RTX 4070 Laptop GPU (**AD106**, Ada Lovelace, Compute Capability **8.9**):
  - **4,608 CUDA/shader cores** across **36 SMs**, **32 MB L2 cache**, **8 GB GDDR6 (128-bit bus, 256 GB/s)**.
  - **Ada SM 8.9 Hard Limits:** Warp size `32`; max `48` warps/SM; max `24` workgroups/SM; `64K` 32-bit registers/SM (stay `<= ~80` regs/thread for `>= 50%` occupancy); `128 KB` unified L1/shared per SM (keep static `shared` memory `<= 32 KB` per workgroup).
- **Scaling Law:** **FPS must be bound by GPU shader cores** (100% GPU-resident culling/meshing/drawing, 8-byte quads hot in 32 MB L2 cache); **Render Distance / World History must be bound by System RAM + Disk** (off-heap `MemorySegment` + Zstd).
- **Strict 2,200 MB Mod VRAM Budget (8 GB Card):**
  Windows DWM (~0.8 GB) + MC/Sodium (~1.2 GB) + Iris G-Buffers/Shadows (~1.5–2.0 GB) + **Our Mod (`<= 2.2 GB`: ~1.1 GB Zone 2 Nvidium cache + ~1.1 GB Zone 3/4 LOD pools)** leaves ~1.8 GB headroom so Windows WDDM never pages VRAM over PCIe.
- **Graphics API & Hardware Boundaries:**
  - **v1 Target:** Pure **OpenGL 4.6 (`GL46C`)** + **`GL_NV_mesh_shader`** (Path A, shaders off) + **`glMultiDrawElementsIndirect`** (Path B, Iris shaders on + automatic AMD/Intel compatibility with zero extra mod).
  - **No CUDA / JNI / Python / DirectX:** GLSL 460 compute runs on the exact same 4,608 AD106 cores with zero interop stalls. DirectX is Bedrock-only.
  - **RT & Tensor Cores (v2 Future-Proofing Only):** OpenGL has no API for RT or Tensor cores. Keep `VoxelPool` and `QuadPool` (`std430`) API-agnostic so GLSL compute shaders compile to SPIR-V later when MC 26.4+ Vulkan and Iris Vulkan mature (unlocking `VK_KHR_ray_query` infinite LOD shadows and `VK_KHR_cooperative_matrix` neural denoising).

---

## 3. THE 4 UNIFIED ZONES, LOD CURVE & COLD-START BOOTSTRAP

### 3.1 Four Concentric Distance Zones (`LodZonePolicy.java`)
| Zone | Radius (Chunks) | Real MC Sim? | Geometry Source | Rendered Detail |
| :--- | :--- | :--- | :--- | :--- |
| **Zone 1: Real MC** | `0 .. R_sim` (16–32c) | Yes (untouched) | MC Server + Sodium | Full `1x1x1` |
| **Zone 2: Nvidium Hybrid** | `R_sim .. R_full` (32–64c on 8GB; 96c on 12GB+) | No | **Visited:** Retained `1x1x1` VRAM cache.<br>**Unvisited:** Instant GPU SeedGen + Tier 2 structures. | `1x1x1` for visited; atomic iterative upgrade when real chunks finish. |
| **Zone 3: LOD Transition** | `R_full .. R_mid` (`min(R_max, 3*R_full)`) | No | Even visited chunks downsample to LOD 1/2 to bound VRAM. | LOD 1 (`2x2`) -> LOD 2 (`4x4`) + 4x4 Bayer dithering. |
| **Zone 4: GPU Horizon** | `R_mid .. R_max` (up to 2048c) | No | Pure N-sized GPU Compute SeedGen. | LOD 2 (`4x4`) -> LOD 5 (`32x32`). |

### 3.2 Single Tunable LOD Curve (`lod_common.glsl` & `LodZonePolicy.java`)
```glsl
int computeTargetLod(float distChunks, float rFullChunks, float sharpnessK) {
    if (distChunks <= rFullChunks) return 0;
    return clamp(int(floor(sharpnessK * log2(distChunks / rFullChunks) + 1.0)), 1, 5);
}
```
Expose **5 controls** in one unified ModMenu / Sodium tab (`LodEngineConfig.java`): `rSimChunks`, `rFullChunks`, `rMaxChunks`, `lodCurveSharpness` (`k ∈ [0.6, 2.0]`, default `1.1`), and `ditherBlendChunks` (`W ∈ [0, 24]`, default `8`).

### 3.3 Cold-Start Unbaked World Fix & Provenance (`BrickProvenance.java`)
- **Coarse-First Bootstrap:** On an unbaked world, dispatch **LOD 5 -> 4 -> 3 -> 2 -> 1 -> 0** so the full 2,048-chunk horizon fills in <100 ms with zero void.
- **Monotonic Provenance State Machine:**
  `EMPTY (0) < SEEDGEN_COARSE (1) < SEEDGEN_TERRAIN (2) < SEEDGEN_STRUCTURED (3) < REAL_CACHED (4) < PLAYER_MODIFIED (5)`
- **`generationEpoch`:** Changing LOD curve or structure toggles increments `generationEpoch` so procedural bricks refresh cleanly without ever overwriting `PLAYER_MODIFIED` builds.
- **Temporal Bayer Crossfade:** Blend finer replacement bricks over 0.35–0.5s using 4x4 Bayer dithering to eliminate popping.

---

## 4. UNIVERSAL 3-TIER WORLDGEN (MODS, STRUCTURES, ALL DIMENSIONS)

1. **Tier 1 — Per-Dimension N-Sized Terrain (`DimensionWorldgenPipeline.java` + `DensityFunctionCompiler.java`):**
   - Inspect each dimension's `NoiseRouter` / `DensityFunction` AST + `SurfaceRules` (leveraging MC 26.3+'s native `DensityFunctionCompiler`/`DensitySampler` where available).
   - **GPU Fast Path:** Lower standard JSON nodes (`Noise`, `ShiftedNoise`, `Spline`, `Add`, `Mul`, `Clamp`, `YClampedGradient`, `EndIslands`) to fused GLSL 460 per dimension (works natively for Vanilla, **Tectonic**, **Terralith**, Overworld, Nether, End).
   - **Per-Dimension CPU Fallback:** If a specific modded dimension uses opaque Java lambdas, automatically fall back to a multi-core `ForkJoinPool` N-sized sampler **for that dimension only**, uploading `32x32x32` bricks into the same GPU SSBO.
2. **Tier 2 — Async Multi-Core CPU Structure & Feature Rasterizer:**
   - Run `ChunkGenerator.createStructures()` (`ChunkStatus.STRUCTURE_STARTS`) on `availableProcessors() - 2` background threads (fast Jigsaw bounding boxes + NBT palettes without carvers/lighting/ticks).
   - Rasterize `StructurePiece` blocks into affected `32x32x32` LOD bricks (downsampled to `2^LOD`), flag dirty, and re-mesh on GPU in <0.1 ms.
3. **Tier 3 — Iterative Real-Chunk Upgrade:**
   - Atomically replace Zone 2 bricks with real `1x1x1` Sodium geometry upon chunk completion (`REAL_CACHED`).

---

## 5. RENDER PIPELINE, IRIS SHADERS, CLOUD SHADERS & THE 6 GLUE SYSTEMS

### 5.1 7-Stage Frame Graph (`docs/RENDER_PIPELINE_DEEP_DIVE.md`)
1. **Sodium Hook:** Inject into `DefaultChunkRenderer.render(...)` right before `ShaderChunkRenderer.end()` on `CUTOUT`, and force `shouldDraw[CUTOUT] = true` in `prepare()`. Guard MC 26.x `RenderPearl` with `target.getDepthTextureView() instanceof GlTextureView`.
2. **Early-Stencil Depth Mask (`GL_DEPTH24_STENCIL8`):** Clear LOD FBO (`depth = FAR, stencil = 1`). Run fullscreen pass over `mcDepthTex`: where `mcDepth != FAR`, write `gl_FragDepth = NEAR, stencil = 0`. Render LODs with `glStencilFunc(GL_EQUAL, 1, 0xFF)`. Discarded Zone 2 Bayer-dithered pixels automatically get `stencil = 1` and are filled seamlessly by Zone 3 LODs.
3. **Unified GPU Compute Front-End (Shared by Path A & Path B):**
   - Compact **64-bit quads** (`lod_common.glsl`: 8 bytes/quad) grouped into **8 directional face buckets** (`Translucent`, `DoubleSided`, `Down`, `Up`, `North`, `South`, `West`, `East`).
   - Single-pass **6-Mip Hi-Z Occlusion Pyramid (`hiz.comp`)** using Z-curve swizzling + `subgroupClusteredMax`.
   - **`lod_cull.comp`:** Frustum cull + 8-bucket directional face cull + Hi-Z occlusion + vanilla `R_sim` exclusion + two-pass temporal catch-up.
4. **Dual Opaque Draw Backend:**
   - **Path A (Iris OFF, NVIDIA):** `GL_NV_mesh_shader` (`local_size_x = 16`, `max_vertices = 64`, `max_primitives = 32`, screen-space subpixel degenerate triangle culling, `subgroupExclusiveAdd` compaction).
   - **Path B (Iris ON + AMD/Intel):** Zero-VBO `glMultiDrawElementsIndirect` with static shared quad index buffer (`quadIndex = gl_VertexID >> 2`, `cornerId = gl_VertexID & 3`).
5. **Post-Opaque -> Translucent Handoff:** Reset `stencil == 0` pixels to `FAR` depth for Iris deferred passes; call `glTextureBarrier()`; blit `DEPTH_BUFFER_BIT | STENCIL_BUFFER_BIT` to `fbTranslucent`.
6. **Translucent Pass:** Render bucket 0 (water/ice) sorted back-to-front by Manhattan distance to camera.
7. **Depth-Reprojecting Composite:** Unproject LOD depth via `inv(lodMVP)` -> reproject into `vanillaMVP` clamped inside `NDC_FAR` -> composite color/fog/depth into main FBO.

### 5.2 Iris & Volumetric Cloud Shader Compatibility
- Inject `DISTANT_HORIZONS` (and/or `VOXY`) standard macros synchronously during mod init to prevent the Iris first-launch pipeline race condition (`Iris#3352`); call `Iris.reload()` if state toggles at runtime.
- Populate and expose `dhDepthTex0` (opaque + translucent LOD depth), `dhDepthTex1` (opaque-only LOD depth), `dhProjection`, `dhProjectionInverse`, `dhPreviousProjection`, `dhNearPlane`, `dhFarPlane`, and `dhRenderDistance` so volumetric cloud shaders (Complementary, Photon, Bliss) raymarch accurately around distant mountains.
- Conditionally undo Reverse-Z on row 2 (`row2 = row2 * -2.0 + row3`) when handing projection matrices to shaderpacks expecting standard OpenGL `[-1, 1]` depth.

### 5.3 Six Mandatory Glue Systems (Pre-Scaffolded in `src/main/`)
1. **Resource Pack & Biome Color Bakery (`BlockColorBakery.java`):** Bake active resource pack albedo + emissive + opacity + biome tint flags into a GPU `MaterialPalette` SSBO on resource reload.
2. **Fast Lighting Approximation (`lod_common.glsl`):** Heightmap sky-light + directional face shading + emissive material bit (lava/glowstone/torches glow at night).
3. **Seam & Crack Hiding:** Vertical skirt quad extension on LOD edges + early-stencil 4x4 Bayer dithering.
4. **Player-Edit Delta Persistence (`DeltaBrickStore.java`):** Zstd-compress and save ONLY `PLAYER_MODIFIED` bricks; unmodified terrain stays 100% procedural.
5. **Water & Translucency Sorting:** Dedicated bucket 0 back-to-front Manhattan sort.
6. **Multiplayer Seed Fallback:** Detect missing server seed -> `DISABLED_NO_SEED` mode (visited-chunk caching + delta store only, unless user sets `manualMultiplayerSeed`).

---

## 6. EXISTING REPO SCAFFOLD & EXECUTION PROTOCOL

Clone `https://github.com/schniti269/nvidium-lod-seedgen` and read all docs in `docs/` (`ARCHITECTURE.md`, `SCOUTED_ARCHITECTURE_THEORY.md`, `UNIFIED_ZONE_AND_CURVE_SPEC.md`, `RENDER_PIPELINE_DEEP_DIVE.md`, `WORLDGEN_STRUCTURES_AND_4070_HARDWARE.md`, `PILLARS_AND_DEEP_DESIGN_SPEC.md`, `AGENT_REFERENCES.md`). Implement directly against the existing interfaces in `src/main/java/dev/schniti/lodseedgen/` and `shaders/include/lod_common.glsl`.

### Mandatory Milestones (Never Skip a Verification Gate; Commit After Each)
- **Phase 0 (Discovery & Alignment):** Inspect `%APPDATA%\ModrinthApp\profiles\` (or `~/.config/ModrinthApp/profiles/`) for the user's active Fabric + Sodium + Iris profile. Record exact MC, Fabric Loader, Fabric API, Sodium, Iris, and JDK versions. Align `gradle.properties`, run `./gradlew genSources` to inspect local unobfuscated Minecraft classes, and confirm `./gradlew build` passes cleanly. Verify MC 26.4 is set to `Prefer OpenGL` for v1.
- **Milestone 1 (End-to-End GPU Pipeline):** Wire `LodSeedGenClient`, `LodOctreeManager` (coarse-first LOD 5->0 bootstrap), `PagedQuadAllocator`, `ComputeTerrainPipeline` (4-bit quantized bricks + `lod_mesher.comp` 8-bucket 64-bit quads), `BlockColorBakery`, and Path A (`lod_mesh.mesh` + `lod_mesh.frag`) hooked into Sodium `DefaultChunkRenderer` with `GL_DEPTH24_STENCIL8` masking. **Gate 1:** Visible LOD horizon at 512+ chunks with zero `GL_KHR_debug` errors.
- **Milestone 2 (Culling, Curve & Dithering):** Implement `hiz.comp` (6-mip pyramid), `lod_cull.comp` (frustum + 8-bucket directional + Hi-Z + `computeTargetLod`), Zone 2 `1x1x1` Nvidium cache + atomic swap, and 4x4 Bayer dithering across `R_full` and LOD transitions. **Gate 2:** Draw count drops when looking away; zero popping or cracks at zone seams; VRAM strictly `<= 2,200 MB`.
- **Milestone 3 (Iris & Cloud Shaders — Path B):** Implement zero-VBO `glMultiDrawElementsIndirect`, Iris macro/uniform/`dhDepthTex0`/`dhDepthTex1` injection, Reverse-Z matrix guard, opaque/translucent FBO split, and `Iris.reload()` race fix. **Gate 3:** Toggle Iris shaders (`K` key) in the user's Modrinth profile with volumetric clouds enabled—zero crashes, zero sky overwrite, clouds wrap behind distant peaks.
- **Milestone 4 (Universal Worldgen & Structures):** Read real world seed (plus `DISABLED_NO_SEED` multiplayer fallback), implement `DensityFunctionCompiler` (per-dimension GLSL lowering + `ForkJoinPool` CPU fallback), and implement Tier 2 async multi-core `STRUCTURE_STARTS` Jigsaw rasterizer. **Gate 4:** Verify terrain + buildings match real Minecraft chunks across Vanilla, Tectonic/Terralith, Nether, and End.
- **Milestone 5 (Persistence, UI & Polish):** Implement `DeltaBrickStore` (Zstd player-edit persistence), off-heap `MemorySegment` RAM brick cache, unified 5-slider ModMenu/Sodium UI with live LOD curve preview, and F3 debug HUD (`NV_MESH` vs `IRIS_INDIRECT`, resident bricks, VRAM MB, active Tier 1 backend, pending queue).

Begin with **Phase 0** immediately. Report findings, build output, FPS, and VRAM usage after each milestone.
