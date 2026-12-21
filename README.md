# Nvidium-Style LOD SeedGen (Fabric Prototype)

A Fabric 26.4 architectural prototype demonstrating **GPU-driven N-sized LOD terrain generation** (OpenGL 4.6 Compute Shaders -> SSBO Brick Pool -> `GL_NV_mesh_shader` pipeline), inspired by Voxy SeedGen and SeedGen Vulkanite.

## Why This Project Exists
- **Nvidium** renders full-resolution (1x1x1) chunks using NVIDIA mesh shaders, so VRAM caps render distance around 64 to 128 chunks.
- **Voxy SeedGen** achieves 330k+ chunks/sec across 2,048-chunk radii by generating terrain at the exact LOD resolution (`2^L` block steps).
- This prototype combines **N-sized seed generation on the GPU** (GLSL Compute Shaders, avoiding CUDA interop overhead) with a **GPU-resident octree brick pool** ready for `GL_NV_mesh_shader` rendering.

## Project Layout
- `src/main/java/dev/schniti/lodseedgen/lod/` — 64-bit packed `LodNodeKey` and concentric ring `LodOctreeManager`.
- `src/main/java/dev/schniti/lodseedgen/gpu/` — LWJGL OpenGL 4.6 `ComputeTerrainPipeline` (SSBO allocation + compute dispatch) and `MeshShaderRendererStub`.
- `src/main/java/dev/schniti/lodseedgen/worldgen/` — `DensityFunctionCompiler` concept for modded terrain support + CPU fallback strategy.
- `src/main/resources/assets/lodseedgen/shaders/` — `lod_terrain.comp` (working GLSL 460 N-sized terrain compute shader) and `lod_mesh.mesh` (NVIDIA mesh shader stub).
- `docs/ARCHITECTURE.md` — Detailed memory budget, pipeline design, and edge-case audit.

## Requirements
- Java 25 (required by Minecraft 26.4 + Fabric Loom 1.19)
- Gradle 9.8+
- OpenGL 4.6 GPU (NVIDIA Turing/RTX 20-series or newer for `GL_NV_mesh_shader`)

## Roadmap
- [x] Fabric 26.4 project scaffold (unobfuscated Loom 1.19)
- [x] 64-bit packed LOD octree key & ring scheduler
- [x] GLSL 460 N-sized terrain compute shader + LWJGL SSBO dispatcher
- [ ] GPU greedy-meshing compute pass (32x32x32 brick -> packed quad buffer)
- [ ] Complete `lod_mesh.mesh` + `glMultiDrawMeshTasksIndirectNV` frustum culling
- [ ] Minecraft `LevelRenderEvents` / Sodium hook integration
- [ ] `DensityFunction` AST-to-GLSL compiler
