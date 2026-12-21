# Architecture: Nvidium-Style LOD SeedGen

## 1. Why Nvidium Cannot Directly Do Voxy-Scale LODs
Nvidium replaces Sodium's rendering backend using NVIDIA mesh shaders (`GL_NV_mesh_shader`), but it still renders full-resolution 1x1x1 block geometry. At 512 to 2,048 chunks, full-res geometry exceeds GPU VRAM.

To achieve Voxy / SeedGen Vulkanite render distances with Nvidium-style GPU-driven rendering, three layers are required:
1. **Octree LOD Manager (CPU):** Maintains concentric detail rings where voxel size doubles (`2^L` blocks) with distance.
2. **N-Sized GPU Terrain Generator (Compute Shader):** Samples terrain math directly at `2^L` spacing into a GPU-resident SSBO brick pool (`32x32x32` voxels per brick, 128 KB per brick at 4 bytes/voxel).
3. **GPU Greedy Mesher + Mesh Shader Renderer:** Compacts exposed faces into packed quad buffers and issues `glMultiDrawMeshTasksIndirectNV` (OpenGL) or `vkCmdDrawMeshTasksIndirectEXT` (Vulkan).

## 2. Why Compute Shaders Beat CUDA Here
- Zero CUDA/OpenGL or CUDA/Vulkan interop overhead.
- No external native DLLs (`cudart`, JCuda) or driver version lock-in.
- Runs on the exact same NVIDIA shader cores while writing directly into the rendering SSBO.

## 3. Modded Terrain Compatibility (`DensityFunction` Compiler)
Hardcoding noise in GLSL works for vanilla-like prototypes but ignores terrain mods and datapacks.
- **Primary path:** Walk Minecraft's `DensityFunction` AST once on world load and emit a generated GLSL file for supported node types (`Noise`, `Spline`, `Add`, `Mul`, `Clamp`, `YClampedGradient`).
- **Contingency path:** If a mod registers an opaque custom `DensityFunction`, fall back to multi-threaded CPU sampling (like Voxy SeedGen) and stream the finished `32x32x32` voxel bricks into the same GPU SSBO.

## 4. Memory Budget Example
- 1 brick (`32x32x32` packed `uint32` voxels) = 131,072 bytes (128 KB).
- 4,096 resident bricks = 512 MB VRAM.
- At LOD 4 (`16`-block voxels, `512`-block bricks), 4,096 bricks cover a massive horizon while staying well inside 8 GB VRAM GPUs.
