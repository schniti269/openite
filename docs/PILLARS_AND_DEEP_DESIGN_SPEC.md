# Four-Pillar Deep Design Specification & Coding Agent Scaffolding

This document is the master engineering blueprint for `nvidium-lod-seedgen`. It translates the project's four core pillars, cold-start unbaked-world bootstrapping, ML-inspired GPU memory architecture, and six required glue systems into concrete Java and GLSL contracts already scaffolded in `src/main/`.

---

## Pillar 1: GPU-Accelerated SeedGen Approximations & Cold-Start Bootstrapping

### 1.1 Solving the "Unbaked World" Cold-Start Problem
When joining a brand-new world with zero disk cache, existing LOD engines suffer from two failure modes:
- **Bottom-up mipping (standard Voxy):** Leaves empty void until real chunks are generated at LOD 0 and mipped upward.
- **Naive N-sized filling (Voxy SeedGen):** Generates at target distance detail, which causes visible popping/snapping as finer LODs overwrite coarser ones, misses structures until later passes, and locks cached areas from redrawing when settings change.

**Our Solution — Top-Down Coarse-to-Fine Bootstrapping + Brick Provenance:**
1. **Priority Order on Cold Start:** Dispatch **LOD 5 → LOD 4 → LOD 3 → LOD 2 → LOD 1 → LOD 0** (coarse-first). LOD 5 and LOD 4 cover a 2,048-chunk radius in <100 ms on an RTX 4070 Mobile, eliminating empty void immediately.
2. **Monotonic Provenance State Machine (`BrickProvenance.java`):**
   `EMPTY (0) < SEEDGEN_COARSE (1) < SEEDGEN_TERRAIN (2) < SEEDGEN_STRUCTURED (3) < REAL_CACHED (4) < PLAYER_MODIFIED (5)`
   - Higher provenance or finer LOD atomically replaces lower states.
   - `PLAYER_MODIFIED` bricks are immune to SeedGen overwrites and epoch resets.
   - Changing the LOD curve or structure toggles increments `generationEpoch`, allowing clean background upgrades of procedural bricks without touching player builds.
3. **Temporal Bayer Crossfade:** When a finer brick replaces a coarse bootstrap brick, blend via 4x4 Bayer dithering over 0.35s–0.5s so upgrades fade in smoothly instead of popping.

### 1.2 ML-Inspired GPU Memory & Compute Optimizations (RTX 4070 Mobile 8 GB Target)
- **4-Bit Per-Brick Palette Quantization (AWQ/GPTQ Pattern):** Each `32x32x32` brick stores a local 16-entry palette (`uint16_t palette[16]` = 32 bytes) + 4-bit voxel indices (`16 KB` per brick instead of `128 KB` — **8x VRAM reduction**). Bricks with >16 unique materials spill to an 8-bit (`32 KB`) format flag.
- **Fused SRAM Gen + Mesh Kernel (FlashAttention Pattern):** For supported `DensityFunction` graphs (vanilla, Tectonic, clean datapacks), generate the `32x32x32` (+1 border halo) tile directly inside Ada SM `shared` memory (SRAM), `barrier()`, and greedy-mesh exposed faces before writing only final 8-byte `uint64_t` quads to global VRAM. If a modded graph exceeds register pressure thresholds, split into a 2-pass pipeline using the 16 KB quantized `VoxelPool` SSBO.
- **PagedAttention 2 KB Quad Paging (`PagedQuadAllocator.java`):** Manage `QuadPool` as fixed 2 KB pages (`256 × uint64_t` quads) indexed by a GPU page-table SSBO. Zero VRAM fragmentation when Zone 2 bricks upgrade from SeedGen to real `1x1x1` geometry. Evicted pages spill to off-heap Java 25 `MemorySegment` RAM + async Zstd disk cache.
- **Per-Dimension Worldgen Compatibility:**
  - Walk each dimension's `NoiseRouter` / `DensityFunction` AST (leveraging Minecraft 26.3+'s native `DensityFunctionCompiler` / `DensitySampler` where available).
  - Lower standard JSON nodes to GLSL per dimension. If a specific dimension (e.g., a heavily modded custom dimension) contains an opaque Java `DensityFunction`, fall back to multi-core CPU `ForkJoinPool` N-sized sampling **for that dimension only**, keeping Overworld/Nether/End on the GPU (matching C2ME's per-dimension fallback design).

---

## Pillar 2: High-Quality Close-Up Zone 2 (Nvidium Hybrid Plateau + Structures)

- **Zone 2 (`R_sim .. R_full`, default `32..64c` on 8 GB GPUs, `32..96c` on 12 GB+ GPUs):**
  - Visited real chunks remain resident at full `1x1x1` resolution in GPU VRAM after the server unloads them (true Nvidium behavior).
  - Unvisited Zone 2 areas immediately receive Tier 1 GPU SeedGen + Tier 2 async CPU structures so there is zero 1-hour cold-start void.
- **Tier 2 Async Multi-Core CPU Structure & Feature Rasterizer (`DimensionWorldgenPipeline.java`):**
  - Runs `ChunkGenerator.createStructures()` (`ChunkStatus.STRUCTURE_STARTS`) on `availableProcessors() - 2` background threads—evaluating Jigsaw layouts without slow carvers, lighting, or entity ticks.
  - Rasterizes `StructurePiece` bounding boxes and block palettes into affected `32x32x32` bricks (downsampled to `2^LOD`), flags bricks dirty, and re-meshes on GPU in <0.1 ms.
- **Tier 3 Iterative Refinement:** Whenever Sodium finishes building a real chunk inside Zone 2, its `1x1x1` geometry atomically replaces the Tier 1/2 brick and promotes provenance to `REAL_CACHED`.

---

## Pillar 3: Untouched Standard Minecraft CPU (Zone 1) & Sodium Coexistence

- **Zero Simulation Interference:** Zone 1 (`0 .. R_sim`, synced to vanilla Render Distance) runs vanilla Minecraft server ticking, entities, redstone, lighting, and Sodium `ChunkBuilder` completely unmodified.
- **No Stacked Wrapper Mods:** This mod replaces the fragmented 4-mod Voxy stack (Voxy + VoxyGen + Voxy SeedGen + external dither mod) with one cohesive engine.
- **Clean Render Hook:** Injects once into Sodium's `DefaultChunkRenderer.render(...)` (forcing `shouldDraw[CUTOUT] = true` in `prepare()`), guarded by `target.getDepthTextureView() instanceof GlTextureView` for MC 26.x `RenderPearl` safety.

---

## Pillar 4: Unified Nvidium-Style LOD Renderer & The 6 Glue Systems

### 4.1 Dual Draw Backend (Shared GPU Compute Front-End)
- **Front-End (Always GPU):** `lod_terrain.comp` → `lod_mesher.comp` (8 directional face buckets + 64-bit quads) → `hiz.comp` (6-mip occlusion pyramid) → `lod_cull.comp` (frustum + directional + Hi-Z + `computeTargetLod`).
- **Path A (Iris Shaders OFF — NVIDIA):** `GL_NV_mesh_shader` (`16` quads/workgroup, subpixel degenerate triangle culling, `subgroupExclusiveAdd` compaction).
- **Path B (Iris Shaders ON + Automatic AMD/Intel Fallback):** Zero-VBO `glMultiDrawElementsIndirect` (`quadIndex = gl_VertexID >> 2`) with `dhDepthTex0` / `dhDepthTex1` + `dhProjection` + `DISTANT_HORIZONS` / `VOXY` macro injection so volumetric cloud shaders and deferred lighting compose cleanly over 2,048-chunk horizons.

### 4.2 The 6 Mandatory Glue Systems (Scaffolded in `src/main/`)
1. **Resource Pack & Biome Color Bakery (`BlockColorBakery.java`):** On resource reload, bakes top/side/bottom average albedo + emissive flag + opacity + biome tint mask (grass/foliage/water) for every registered `BlockState` into a GPU palette SSBO.
2. **Fast Lighting Approximation (`lod_common.glsl`):** Heightmap sky-light attenuation, directional face shading (top `1.0`, N/S `0.8`, E/W `0.6`, bottom `0.5`), and emissive material bit so lava/glowstone/lanterns glow at night without running Minecraft's CPU light engine.
3. **Seam & Crack Hiding:** Vertical skirt quad extension on LOD boundary edges combined with early-stencil (`GL_DEPTH24_STENCIL8`) + 4x4 Bayer dithering across `R_full` and LOD transitions.
4. **Player-Edit Delta Persistence (`DeltaBrickStore.java`):** Only bricks promoted to `PLAYER_MODIFIED` (player block place/break) are Zstd-compressed and saved to disk; unmodified terrain stays 100% procedural (zero gigabyte disk bloat).
5. **Translucent Water Sorting:** Translucent bucket (bucket 0) sorted back-to-front by Manhattan distance to camera and rendered into `fbTranslucent` after `glTextureBarrier()` + depth/stencil blit.
6. **Multiplayer Seed Fallback:** Detects whether the client has access to the world seed. If absent on a remote server, disables Tier 1/2 SeedGen cleanly and operates in pure visited-chunk cache + delta persistence mode unless the user supplies a seed manually.
