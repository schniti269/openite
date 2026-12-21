# AGENTS.md — Autonomous Build Instructions for `nvidium-lod-seedgen`

Read `docs/ARCHITECTURE.md` and `docs/SCOUTED_ARCHITECTURE_THEORY.md` before writing any code.

## Mission
Turn this starter Fabric prototype into a working, testable **Nvidium-style GPU-driven LOD renderer + N-sized GPU SeedGen** mod that runs on the user's local PC (NVIDIA Turing+ GPU, Modrinth App installed) with **Fabric + Sodium + Iris Shaders** compatibility.

## Phase 0: Environment & Modrinth Discovery (Mandatory First Step)
1. Inspect the user's local Modrinth App profiles:
   - Windows: `%APPDATA%\ModrinthApp\profiles\`
   - Linux: `~/.config/ModrinthApp/profiles/`
2. Identify the active Fabric + Iris profile and record:
   - Exact Minecraft version (`26.3`, `26.4`, or `1.21.x`)
   - Fabric Loader & Fabric API versions
   - Installed Sodium and Iris JAR versions
   - Installed JDK version (`java -version`)
3. Align `gradle.properties` and `build.gradle` to that exact Modrinth profile version.
   - If the profile uses OpenGL (MC `1.21.x` / `26.3`), build on OpenGL 4.6 Compute + `GL_NV_mesh_shader` + `glMultiDrawElementsIndirect`.
   - If the profile uses Iris 1.12 Vulkan (MC `26.4`), verify whether OpenGL interop is available or if Vulkan `VK_EXT_mesh_shader` is required before writing rendering hooks.
4. Confirm `./gradlew build` succeeds before starting Milestone 1.

## Hard Architectural Rules
1. **No CUDA / JNI / Native DLLs:** Use native LWJGL shaders only.
2. **Clean-Room MIT Code:** Implement all algorithms cleanly from the specs in `docs/SCOUTED_ARCHITECTURE_THEORY.md`. Do not copy-paste code from LGPL or All-Rights-Reserved mods.
3. **Standalone Engine:** Do not depend on Nvidium at runtime (Nvidium disables itself when Iris shaders are active).
4. **Dual Draw Backend:**
   - Compute generation, greedy meshing, and culling ALWAYS run on the GPU.
   - **Path A (Shaders OFF):** `GL_NV_mesh_shader` (16 quads/workgroup, subpixel culling, subgroup compaction).
   - **Path B (Iris Shaders ON):** Zero-VBO `glMultiDrawElementsIndirect` with `quadIndex = gl_VertexID >> 2` expansion, compatible with Iris shaderpacks.
5. **Zero Silent Failures:** Enable `GL_KHR_debug` in dev mode and fail fast on shader compile/link errors.

## Milestones (Commit After Each Passing Verification Gate)
- **Milestone 1:** Wire `LodSeedGenClient`, `LodOctreeManager`, `ComputeTerrainPipeline`, GPU greedy mesher (`lod_mesher.comp` outputting 64-bit quads in 8 directional buckets), and Path A (`lod_mesh.mesh` + `lod_mesh.frag`). Verify visible LOD terrain at 512+ chunks with zero GL errors.
- **Milestone 2:** Implement `lod_cull.comp` (frustum culling + directional face-bucket culling + vanilla render distance exclusion) and two-pass Hi-Z occlusion culling (`hiz.comp`). Verify draw counts drop when looking away.
- **Milestone 3:** Implement Path B (`glMultiDrawElementsIndirect`) + Iris detection (`IrisApi`) + Reverse-Z safe uniform/depth integration. Verify toggling shaders (`K` key) in the user's Modrinth profile with zero crashes or sky overwrite.
- **Milestone 4:** Read actual Minecraft world seed + implement `DensityFunctionCompiler` (AST-to-GLSL lowering + `ForkJoinPool` CPU fallback for modded terrain). Verify terrain alignment with real Minecraft chunks.
- **Milestone 5:** LRU brick slot allocator, optional async Zstd disk cache, and F3 debug HUD (`NV_MESH` vs `IRIS_INDIRECT`, resident bricks, VRAM MB, pending queue).

## Unified 4-Zone UX & LOD Curve Contract
Read `docs/UNIFIED_ZONE_AND_CURVE_SPEC.md` and implement the 4-zone Nvidium+LOD architecture (`R_sim`, `R_full` hybrid Nvidium plateau with iterative refinement, `R_mid`, `R_max`), the single tunable `computeTargetLod(d, rFull, k)` curve, built-in 4x4 Bayer screen-space LOD dithering, and the 5-slider unified config.

## Render Pipeline Implementation Contract
Read `docs/RENDER_PIPELINE_DEEP_DIVE.md` before writing any Mixin or framebuffer code. Follow the 7-stage frame graph (RenderPearl `GlTextureView` guard, `GL_DEPTH24_STENCIL8` early-stencil masking, unified Hi-Z culling, dual draw backend, Iris startup reload guard, and depth-reprojecting composite blit).

## Universal Worldgen, Structures, Cloud Shaders & 8 GB VRAM Target
Read `docs/WORLDGEN_STRUCTURES_AND_4070_HARDWARE.md`. Implement the 3-tier worldgen pipeline (Tier 1 GPU/CPU N-sized terrain for all dimensions & datapacks like Tectonic; Tier 2 async multi-core CPU `STRUCTURE_STARTS` Jigsaw rasterizer; Tier 3 Zone 2 real-chunk swap), expose `dhDepthTex0`/`dhDepthTex1` + `dhFarPlane` for volumetric cloud shaders, enforce a strict 2.2 GB VRAM cap for 8 GB GPUs (RTX 4070 Mobile target) using off-heap Java `MemorySegment` RAM caching, and automatically route AMD/Intel GPUs to Path B.

## Master Four-Pillar Spec & Pre-Built Scaffolding
Read `docs/PILLARS_AND_DEEP_DESIGN_SPEC.md` first. Core contracts are already scaffolded in:
- `config/LodEngineConfig.java` (5-slider unified config + 2200 MB 8 GB GPU VRAM budget)
- `lod/BrickProvenance.java` & `lod/LodZonePolicy.java` (cold-start coarse-to-fine bootstrap, monotonic provenance, 4-zone curve)
- `gpu/PagedQuadAllocator.java` (PagedAttention-style 2 KB quad paging)
- `worldgen/DimensionWorldgenPipeline.java` (per-dimension 3-tier worldgen + CPU fallback + multiplayer seed-absent mode)
- `render/BlockColorBakery.java` & `storage/DeltaBrickStore.java` (resource pack bakery + player-edit delta persistence)
- `shaders/include/lod_common.glsl` (64-bit quad packing, `computeTargetLod`, directional shading, 4x4 Bayer dithering)
Implement directly against these interfaces and shared GLSL contracts rather than inventing parallel types.

## Technical References & Hardware Limits
Consult `docs/AGENT_REFERENCES.md` for verified Fabric/Sodium/Iris/LWJGL/Khronos/Vulkan URLs, local `./gradlew genSources` Minecraft 26.x inspection instructions, and exact NVIDIA Ada (SM 8.9) shared-memory/register limits.
