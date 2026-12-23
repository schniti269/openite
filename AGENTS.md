# AGENTS.md — Autonomous Engineering Contract for **Openite** (`schniti269/openite`, v0.3 Paradigm)

Read `docs/ARCHITECTURE.md` and `docs/ARCHITECTURE_V2.md` before writing any code.

## Mission (v0.3 Paradigm Shift)
Build a clean-room MIT Fabric client mod for **Minecraft 26.2 + Sodium 0.9.2 + Iris 1.11.4 (Photon v1.4) + Tectonic 3.0.28** (and ANY worldgen/biome/structure/resource-pack mod) on an **8 GB RTX 4070 Laptop GPU (AD106)** built on **two orthogonal axes**:

1. **Axis A — 5-Stage Strictly Additive Feature Pipeline** (never discard and regenerate terrain when adding detail):
   - **Stage 1 (GPU):** Exact 3D Terrain Shape (`NoiseRouterGlslCompiler` -> GLSL 460, `0` fallback nodes).
   - **Stage 2 (GPU):** 6D Climate Biomes (`GpuBiomeLutExtractor` L2-resident LUT + live `defaultBlock`/`defaultFluid`).
   - **Stage 3 (GPU):** Full Compiled `SurfaceRules` AST (`SurfaceRulesGlslCompiler` -> GLSL 460, `0` unknown rules/conditions, `4,096`-block universal `BuiltInRegistries.BLOCK` atlas SSBO).
   - **Stage 4 (Hybrid CPU Template -> GPU Raster):** Real `StructureStart` Jigsaw layouts & piece block templates baked once on CPU (`< 50 ms`) -> GPU SSBO stamping.
   - **Stage 5 (Zone 2 Exact CPU `FEATURES` via Async 2D GPU Readback):** Read back the tiny `~4 KB/brick` 2D `(height, biome, surfaceMat)` surface from GPU into a lightweight virtual `WorldGenLevel` on background CPU threads so Minecraft's real `FEATURES` (exact trees, giant trees, flora, snow layers, modded decorators) run **without ever repeating CPU `NoiseChunk` math** (with surface-only `ProtoChunk` per-mod fallback).
2. **Axis B — Sparse Virtual Mipmap Pyramid (Decoupled Storage + Bottom-Up Pooling):**
   - **Tier A (VRAM L1 Render Cache, hard cap `<= 2,200 MB`):** Only currently visible meshed 64-bit quad pages (`GpuPagedQuadAllocator`, 2 KB pages).
   - **Tier B (Off-Heap System RAM, Java 25 `MemorySegment`, 2–4 GB budget):** Real `1×1` surface chunks inside `R_ram` (default `256c`) + occupancy-weighted bottom-up GPU mip levels (`LOD 0 -> 1 -> 2 -> 3` via `mip_downsample.comp`), streamed via persistent mapped PCIe staging ring (`GL_MAP_PERSISTENT_BIT`).
   - **Tier C (NVMe Zstd Disk Cache):** Persists evicted chunks & `PLAYER_MODIFIED` deltas.
   - **Beyond `R_ram` (`R_ram .. 65,536c`):** Top-down GPU Stages 1–3 coarse fallback (`LOD 3..12`) seamlessly replaced as new `1×1` chunks enter Tier B RAM.
   - **Screen-Space Error (SSE) Mip Selection:** Switch mip level when 1 voxel projects below ~1.5 px with 4×4 Bayer dithering.

## Hard Architectural Rules
1. **No CUDA / JNI / Native DLLs:** Pure OpenGL 4.6 (`GL46C`) compute + Path A (`GL_NV_mesh_shader`, shaders OFF) + Path B (`glMultiDrawElementsIndirect` inside Iris `dh_terrain`/`dh_water`, shaders ON).
2. **Clean-Room MIT Only:** Never copy-paste LGPL or All-Rights-Reserved code from `../_references/`.
3. **Zero Hardcoded Block or Biome Whitelists:** All blocks come from `BuiltInRegistries.BLOCK` (`DefaultBlockColorBakery`, `4,096` dynamic materials); all biomes, fluids, and surface rules come from Minecraft's live `NoiseGeneratorSettings` and `BiomeSource`.
4. **Zero Silent Failures:** Keep `GL_KHR_debug` active in dev mode; zero GL errors, zero chunk load errors, VRAM strictly `<= 2,200 MB`.
5. **Automatic Benchmark Fixtures:** Clinical/flicker runs (`-PsemanticBench=true`, `-PflickerBench=true`) automatically disable Photon volumetric clouds during capture and restore user cloud settings on exit. Never run two clients concurrently on `New World`.

## Strict Phased Execution & Verification Gates (One Phase at a Time)
- **Phase 1 (Docs & Stage 3 GPU `SurfaceRulesGlslCompiler`):** Update `AGENTS.md` + `docs/ARCHITECTURE.md`; compile full live `SurfaceRules` AST to GLSL with `0` unknown rules/conditions. **Gate 1:** `-PsemanticBench=true` -> 3-biome SurfaceMat Match > 90%, zero gray continent regressions, 0 GL errors, 150–170+ FPS. Commit & push.
- **Phase 2 (Stage 4 Real `StructureStart` GPU Template Stamper):** Bake real `StructureStart` piece block templates into GPU SSBO (`StructureBaker` clean-room pattern). **Gate 2:** `Struct` (Magenta) class loss drops sharply with zero FPS drop. Commit & push.
- **Phase 3 (Sparse Virtual Mipmap Pyramid + Off-Heap `MemorySegment` RAM Cache + `mip_downsample.comp` + SSE Culling):** Build Tier B off-heap RAM store (`R_ram = 256c`), persistent mapped staging ring, occupancy-weighted `mip_downsample.comp`, coarse fallback beyond `R_ram`, and SSE mip selection. **Gate 3:** Zero `LOD 0 <-> 1 <-> 2` popping, VRAM `<= 2,200 MB`, 1M-block horizon 170+ FPS. Commit & push.
- **Phase 4 (Stage 5 Zone 2 Exact CPU `FEATURES` via Async 2D GPU Readback):** Read back `~4 KB/brick` 2D height+biome+surface into virtual `WorldGenLevel`, run exact `FEATURES`, and mip-pool bottom-up to `LOD 1..3`. **Gate 4:** `Tree` & `Clutter` loss drop sharply, Clinical Pixel MAE trends `< 10 / 255`, zero Zone 2 -> Zone 1 popping. Commit & push.

## Fast Commands
- Build & update Modrinth JAR: `gradle assemble --no-daemon`
- Clinical Semantic Gate (`~1m 25s`, auto-exits, clouds-off fixture): `gradle runClient --no-daemon -PquickPlayWorld="New World" -PsemanticBench=true`
- 3D Surface Geometry Audit (`~60s`): `gradle runClient --no-daemon -PquickPlayWorld="New World" -PgeoBench=true`
- 6s Temporal Flicker Audit: `gradle runClient --no-daemon -PquickPlayWorld="New World" -PflickerBench=true`
- Clean Playable Client (Title Screen, clouds ON): `gradle runClient --no-daemon`
