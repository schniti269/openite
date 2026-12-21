# Scouted Architecture & Graphics Theory Reference

This document distills proven GPU-driven Minecraft LOD techniques scouted from public open-source repositories (`MCRcortex/voxy`, `MCRcortex/nvidium`, `MCRcortex/vulkanite`, `IrisShaders/Iris`, and `Voxy-Iris-Revz-Fix`). All code written in this repository must be clean-room MIT-licensed implementations inspired by these architectural patterns—never copy-pasted from third-party LGPL/ARR codebases.

---

## 1. Compact 64-Bit Quad Encoding (Zero Vertex Buffers)

Instead of storing 4 full vertices (64–128 bytes) per voxel face, encode an entire greedy-merged quad into a single **`uint64_t` (8 bytes)** inside an SSBO (`QuadPool`).

### Recommended 64-Bit Layout (32x32x32 Brick)
| Bits | Width | Field | Notes |
| :--- | :--- | :--- | :--- |
| `0..2` | 3 bits | `face` | `0=Down, 1=Up, 2=North, 3=South, 4=West, 5=East` |
| `3..7` | 5 bits | `width - 1` | Greedy span U (`1..32` voxels) |
| `8..12` | 5 bits | `height - 1` | Greedy span V (`1..32` voxels) |
| `13..17` | 5 bits | `localX` | `0..31` inside brick |
| `18..22` | 5 bits | `localY` | `0..31` inside brick |
| `23..27` | 5 bits | `localZ` | `0..31` inside brick |
| `28..43` | 16 bits | `materialId` | Block state / palette ID |
| `44..52` | 9 bits | `biomeId` | Biome color tint index |
| `53..60` | 8 bits | `light` | 4-bit sky + 4-bit block light |
| `61..63` | 3 bits | `flags` | Translucent, double-sided, foliage |

*Why this matters:* 1 million greedy-merged quads consume only **8 MB of VRAM**, and the GPU can expand them on the fly in either a mesh shader (Path A) or a vertex shader (Path B).

---

## 2. Directional Face-Bucket Culling (Free ~50% Geometry Reduction)

Every `32x32x32` LOD brick should group its meshed quads into **8 contiguous slices** inside `QuadPool`:
1. `Translucent` (water, ice — sorted back-to-front by Manhattan distance to camera)
2. `DoubleSided` (leaves, foliage, plants)
3. `Down (-Y)`
4. `Up (+Y)`
5. `North (-Z)`
6. `South (+Z)`
7. `West (-X)`
8. `East (+X)`

Store the 8 quad counts in a compact `uvec4` (two 16-bit counts per `uint`) inside `BrickMetadata`.
During `lod_cull.comp`, compute the brick's grid offset relative to the camera's brick (`ivec3 rel = brickPos - (camBrickPos >> lod)`):
- Emit `Down` faces only if `rel.y > -1`
- Emit `Up` faces only if `rel.y < 1`
- Emit `North` faces only if `rel.z > -1`
- Emit `South` faces only if `rel.z < 1`
- Emit `West` faces only if `rel.x > -1`
- Emit `East` faces only if `rel.x < 1`

This skips back-facing brick slices *before* emitting indirect draw commands.

---

## 3. Dual Draw Backends (Why Both Are Needed)

### Draw Path A: `GL_NV_mesh_shader` (Nvidium-Style, Iris Shaders OFF)
Key lessons from `MCRcortex/nvidium` (`task.glsl` + `mesh.glsl`):
1. **Workgroup Sweet Spot:** `layout(local_size_x = 16) in; layout(triangles, max_vertices = 64, max_primitives = 32) out;` — 16 quads per meshlet workgroup maximizes NVIDIA Turing/Ampere/Ada/Blackwell warp efficiency.
2. **Subpixel Degenerate Culling:** After projecting the 4 corners (`pV0..pV3`) to screen space, compute the 2D screen-space bounding box of each triangle `(0,1,2)` and `(2,3,0)`. If `all(equal(round(tMin), round(tMax)))`, the triangle does not cover any pixel center—discard it inside the mesh shader before rasterization!
3. **Subgroup Compaction:** Use `GL_KHR_shader_subgroup_arithmetic` (`subgroupExclusiveAdd`) to pack only surviving vertices and triangle indices tightly, then have `subgroupElect()` write `gl_PrimitiveCountNV = totalTris`.
4. **Task Shader (`task.glsl`):** One task workgroup per visible brick checks visibility flags and emits `gl_TaskCountNV = (quadCount + 15) / 16` meshlet workgroups.

### Draw Path B: Zero-VBO `glMultiDrawElementsIndirect` (Voxy-Style, Iris Shaders ON)
Iris shaderpacks execute standard vertex/fragment programs and cannot run `GL_NV_mesh_shader`.
Key lessons from `MCRcortex/voxy` (`cmdgen.comp` + `quads3.vert`):
1. Bind one static shared index buffer containing the repeating quad pattern (`0, 1, 2, 2, 3, 0, 4, 5, 6, ...`).
2. `lod_cull.comp` writes `DrawElementsIndirectCommand` structs:
   - `count = quadCount * 6`
   - `instanceCount = 1`
   - `firstIndex = 0`
   - `baseVertex = int(quadOffset) << 2`
   - `baseInstance = drawId` (indexes into a per-draw `PositionScratch` SSBO containing the brick's world origin and LOD scale).
3. In the vertex shader:
   - `uint quadIndex = uint(gl_VertexID) >> 2;`
   - `uint cornerId  = uint(gl_VertexID) & 3u;`
   - Fetch `QuadPool[quadIndex]`, unpack position/size/face, emit corner position and UV.

---

## 4. Two-Pass Temporal Hi-Z Occlusion Culling

To avoid rendering distant mountains hidden behind closer hills:
1. **Pass 1 (Temporal):** Draw bricks that were visible in the previous frame (`(vis & 0x80000000u) != 0`).
2. **Hi-Z Pyramid Build (`hiz.comp`):** Downsample the depth buffer by 6 mip levels (`64x64 -> 1x1`) in a single compute dispatch using 256 threads, Z-curve swizzling, `textureGather` + `max()` (or `min()` if Reverse-Z), and `subgroupClusteredMax(val, 4)` / `subgroupClusteredMax(val, 16)`.
3. **Pass 2 (Discovery):** Test all remaining frustum-visible bricks' screen-space AABBs against the Hi-Z mip matching their projected size. Draw newly visible bricks and update their visibility bit for the next frame.

---

## 5. Iris Shaders Integration & Reverse-Z Pitfall

Key lessons from `MCRcortex/voxy` (`VoxyUniforms.java`, `MixinStandardMacros.java`), `IrisShaders/Iris#3455`, and `Voxy-Iris-Revz-Fix`:

1. **Macro & Uniform Injection:**
   - Shaderpacks only compile their LOD path if `DISTANT_HORIZONS` or `VOXY` is defined in Iris's `StandardMacros`.
   - Providing a DH-compatible or Voxy-compatible uniform set (`vxProj`, `vxProjInv`, `vxViewProj`, `vxNearPlane`, `vxFarPlane`, `vxRenderDistance` — or `dhProjection`, `dhNearPlane`, `dhFarPlane`, `dhDepthTex`) lets existing shaderpacks (Photon, Complementary, Bliss) apply fog, atmospheric scattering, and water reflections without erasing the LODs.
2. **Reverse-Z Warning (MC 26.2+ & Iris 1.11.4+):**
   - Modern Minecraft / Iris uses Reverse-Z (`1.0` near, `0.0` far, `[0, 1]` clip depth) for precision at long distances.
   - If your LOD projection matrix uses Reverse-Z, either advertise Reverse-Z to Iris or undo Reverse-Z on row 2 of the projection matrix (`row2 = row2 * -2.0 + row3`) when handing matrices to shaderpacks expecting standard OpenGL `[-1, 1]` depth.
3. **Depth-Plane Separation:**
   - Render LODs with a dedicated far projection matrix (e.g., `near = 16.0`, `far = 32768.0`) into a separate depth buffer, then composite cleanly behind vanilla chunks so distant geometry never z-fights with vanilla `near = 0.05`.

---

## 6. N-Sized GPU Seed Generation (Worldgen Theory)

Why Voxy SeedGen & VRGen reach 300,000+ chunks/sec:
- They do **not** run Minecraft's full chunk pipeline (carvers, structures, block ticks, lighting propagation).
- They evaluate terrain density / surface height directly at `2^LOD` block spacing (`1, 2, 4, 8, 16, 32` blocks).
- Underground is left solid stone (no cave carving) so meshing only generates surface + sea-level quads.
- **Modded Terrain Strategy:**
  1. **Tier 1 (Fastest — GPU):** Walk Minecraft's `NoiseRouter` / `DensityFunction` AST once on world load and lower supported nodes (`Noise`, `ShiftedNoise`, `Spline`, `Add`, `Mul`, `Clamp`, `YClampedGradient`, `Cache2D`) into generated GLSL injected into `lod_terrain.comp`.
  2. **Tier 2 (Universal Fallback — Multi-threaded CPU):** If a mod (Terralith, Tectonic, JJThunder, custom biomes) uses opaque Java `DensityFunction` lambdas, sample them on a `ForkJoinPool` at `2^LOD` spacing and upload the packed `32x32x32` voxel brick directly to `VoxelPool` SSBO. Meshing, culling, and rendering still run 100% on the GPU.

---

## 7. OpenGL vs. Vulkan Note (MC 26.3 vs 26.4)
- `MCRcortex/vulkanite` demonstrates OpenGL-to-Vulkan external memory/semaphore interop (`VGBuffer`, `VGImage`, `VGSemaphore`) for hardware raytracing.
- For this mod: if the user's active Modrinth profile is **OpenGL-based** (MC `1.21.x` or `26.3`), stay 100% OpenGL 4.6 (`Compute` + `GL_NV_mesh_shader` + `glMultiDrawElementsIndirect`) to avoid interop overhead. Only target Vulkan (`VK_EXT_mesh_shader`) if the target Modrinth profile runs an exclusively Vulkan rendering stack (e.g., Iris 1.12 Vulkan on MC `26.4`).
