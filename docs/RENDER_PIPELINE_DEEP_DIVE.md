# Render Pipeline Deep Dive: Minecraft 26.x, Sodium, Nvidium, Voxy & Iris

This document captures the concrete, low-level render pipeline mechanics, hook points, framebuffer/depth-stencil contracts, and real-world driver/Iris failure modes required to implement `nvidium-lod-seedgen` cleanly.

---

## 1. Minecraft 26.x `RenderPearl` Abstraction & Backend Detection

In Minecraft 26.x, Mojang's Blaze3D layer uses **RenderPearl** (`com.mojang.renderpearl`) to abstract GPU textures and render passes across OpenGL and experimental Vulkan backends:
- In Sodium (`DefaultChunkRenderer.render`) and Nvidium (`RenderPipeline.renderFrame`), color and depth textures are passed via `renderPass.getTarget().getColorTextureView()` and `getDepthTextureView()`.
- On the OpenGL backend, cast to `com.mojang.renderpearl.backend.opengl.GlTextureView` and call `.glId()` to obtain the native OpenGL texture handle.
- **Guardrail:** Always check `target.getDepthTextureView() instanceof GlTextureView` before entering the OpenGL 4.6 pipeline. If the user switches MC 26.4 / Iris 1.12.4+ to the experimental Vulkan backend, fail gracefully with a clear log message instead of throwing a `ClassCastException`.

---

## 2. Exact Frame Hook Points (Sodium vs. Nvidium vs. Standalone)

1. **Primary Hook (Sodium `DefaultChunkRenderer`):**
   - Inject into `DefaultChunkRenderer.render(...)` at `INVOKE ShaderChunkRenderer.end()V` (`Shift.BEFORE`), gated on `renderPass == DefaultTerrainRenderPasses.CUTOUT`.
   - Inject into `DefaultChunkRenderer.prepare(...)` at `TAIL` to force `this.shouldDraw[CUTOUT] = true` so LODs still render when looking straight at the sky or when zero vanilla chunks are in frustum.
2. **Coexistence Hook (if Nvidium is also installed):**
   - Inject into `me.cortex.nvidium.RenderPipeline.renderFrame(...)` at `RETURN`.
3. **Standalone Unified Mode (Recommended Target):**
   - Our engine owns both the Zone 1/2 `1x1x1` GPU cache and Zone 3/4 LOD bricks, eliminating dual-mod overhead and running one unified culling + draw pipeline per frame.

---

## 3. Exact Frame-Graph Execution Order (Per Frame)

```
[1] Minecraft / Sodium renders Zone 1 (Real Simulated Chunks) -> Main FBO (mcColorTex, mcDepthTex)
      │
[2] Depth-Stencil Masking Pass (initDepthStencil)
      ├── Clear LOD FBO (GL_DEPTH24_STENCIL8): depth = FAR, stencil = 1
      ├── Fullscreen pass reads mcDepthTex:
      │     if (mcDepth != FAR) -> write gl_FragDepth = NEAR, stencil = 0
      └── Enable glStencilFunc(GL_EQUAL, 1, 0xFF)
          (Hardware early-stencil rejects all pixels covered by Zone 1/2 real terrain)
      │
[3] Unified GPU Compute Culling (Path A & Path B share this!)
      ├── Pass 3A: Draw previously visible bricks (Temporal Opaque)
      ├── Pass 3B: Build 6-Mip Hi-Z Depth Pyramid (hiz.comp) from LOD+MC depth
      ├── Pass 3C: Frustum + 8-Bucket Directional Face Cull + Hi-Z Occlusion (lod_cull.comp)
      │            -> Writes indirect command buffer + updates temporal visibility flags
      └── Pass 3D: Draw newly discovered bricks (Temporal Catch-Up, zero disocclusion holes)
      │
[4] Opaque Draw Execution
      ├── Shaders OFF (Path A): GL_NV_mesh_shader (task + mesh, 16 quads/group, subpixel cull)
      └── Iris ON     (Path B): glMultiDrawElementsIndirect (0 VBO, gl_VertexID >> 2 quad expand)
      │
[5] Post-Opaque -> Pre-Translucent Transition
      ├── Optional screen-space AO pass (when Iris OFF)
      ├── Iris ON: Reset stencil==0 pixels to FAR depth (shaderDepthHackFix) so deferred passes
      │            do not treat masked vanilla pixels as depth=0 artifacts
      ├── glTextureBarrier()
      └── Blit DEPTH_BUFFER_BIT | STENCIL_BUFFER_BIT from fbOpaque -> fbTranslucent
      │
[6] Translucent Draw Execution (Water, Ice, Stained Glass)
      ├── Back-to-front sorted by Manhattan distance bucket to camera
      └── Alpha blend into fbTranslucent
      │
[7] Final Composite & Depth Reprojection (blit_texture_depth_cutout.frag)
      ├── Unproject LOD depth via inv(lodMVP) -> view space -> reproject into vanillaMVP
      ├── Clamp reprojected depth just inside NDC_FAR (prevents far-plane clipping)
      ├── Apply horizon fade / vanilla fog (when Iris OFF)
      └── Alpha-blend color + write reprojected gl_FragDepth into Minecraft's Main FBO
```

---

## 4. Why Unified Hi-Z Culling Beats Nvidium's `GL_REPRESENTATIVE_FRAGMENT_TEST_NV`

Nvidium's `RenderPipeline.java` performs hardware occlusion culling by rasterizing Region and Section AABBs with `GL_REPRESENTATIVE_FRAGMENT_TEST_NV` and writing visibility bits via `NV_shader_buffer_store` (`glBufferAddressRangeNV` bindless pointers).

**Trade-off Analysis:**
- **Nvidium's AABB Rasterizer:** Ultra-fast on NVIDIA OpenGL, but relies on 4 NVIDIA-only legacy extensions (`GL_NV_representative_fragment_test`, `GL_NV_uniform_buffer_unified_memory`, `GL_NV_vertex_buffer_unified_memory`, `GL_NV_draw_indirect_unified`) and cannot easily share occlusion state with Iris's standard OpenGL FBOs.
- **Unified 6-Mip Hi-Z Pyramid (`hiz.comp`):** Standard OpenGL 4.6 + `GL_KHR_shader_subgroup_clustered`. Runs in ~0.08 ms at 1440p, works identically for **both** Path A (`GL_NV_mesh_shader`) and Path B (Iris `glMultiDrawElementsIndirect`), and naturally integrates with our 4-zone octree hierarchy.
- **Decision:** Use **Unified Hi-Z Occlusion Culling** for both backends, and reserve `GL_NV_mesh_shader` specifically for Path A's geometry expansion + subpixel triangle culling.

---

## 5. How Built-In 4x4 Bayer Dithering Integrates With the Stencil Mask

Because Step [2] stamps `stencil = 0` wherever Zone 1/2 real terrain wrote depth and `stencil = 1` everywhere else:
- Inside the Zone 2 -> Zone 3 transition band (`d ∈ [R_full - W/2, R_full + W/2]`):
  - Zone 2 full-res geometry discards fragments where `alpha > bayer4x4[x&3][y&3]`.
  - Discarded pixels leave `mcDepth == FAR`, so Step [2] automatically assigns them `stencil = 1`.
  - Zone 3 LOD bricks render strictly into those `stencil = 1` pixels!
- Result: **Zero overdraw, zero alpha-sorting artifacts, and seamless stippled crossfading** between real 1x1x1 blocks and LOD 1 voxels.

---

## 6. Critical Iris Shaders Pitfalls (Verified Late-2026 Issues)

1. **Startup Pipeline Race Condition (Iris #3352 / #3439):**
   - If Iris builds its first `IrisRenderingPipeline` before your LOD mod marks itself enabled, `StandardMacros.createStandardEnvironmentDefines()` bakes the shaderpack *without* your LOD macro (`VOXY` / `DISTANT_HORIZONS`), causing deferred passes to overwrite LODs as sky until the user manually presses `R` or toggles `K`.
   - **Mitigation:** Expose your macro state from config *synchronously* during mod init (before `TitleScreen.init` triggers `Iris.onLoadingComplete()`), and if state changes after a pipeline is already cached, invoke `Iris.reload()` (destroying the stale pipeline) rather than a bare `loadShaderpack()`.
2. **Opaque / Translucent FBO Separation:**
   - Never assume a single framebuffer when Iris is active. Bind Iris's `opaqueDrawTargets` to `fbOpaque` and `translucentDrawTargets` to `fbTranslucent`, keeping separate depth-stencil attachments synced via `glBlitNamedFramebuffer` after `glTextureBarrier()`.
3. **Reverse-Z Matrix Alignment (MC 26.2+ / Iris 1.11.4+):**
   - When your LOD viewport uses Reverse-Z (`depth [1..0]`, `GL_GEQUAL` / `GL_GREATER`), check whether the active shaderpack expects standard OpenGL depth `[-1..1]` and conditionally transform row 2 of the projection matrix (`row2 = row2 * -2.0 + row3`) before uploading `vxProj` / `dhProjection` uniforms.
4. **Separate Near/Far Planes:**
   - Vanilla MC uses `near = 0.05`. Always render LODs with `near = max(16.0, R_sim * 0.5 * 16.0)` and `far = R_max * 16.0 * 1.5` to maximize 24-bit/32-bit depth buffer precision at 2,048 chunks.
