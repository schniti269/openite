# Openite — Modrinth Page Copy

## Project Name
**Openite**

## Short Summary (Modrinth tagline, < 150 chars)
Open-source OpenGL 4.6 GPU-accelerated LOD terrain generator & renderer. 1M+ block horizons in seconds with Sodium, Iris shaders, and modded worldgen.

## Recommended Modrinth Metadata
- **Categories:** `Optimization`, `World Generation`, `Technology`
- **Environment:** `Client`
- **License:** `MIT`
- **Source URL:** `https://github.com/schniti269/openite`
- **Issues URL:** `https://github.com/schniti269/openite/issues`

---

## Full Modrinth Description (Copy-Paste Ready)

**Openite** is a **100% open-source (MIT)**, **OpenGL 4.6** GPU-driven Level-of-Detail (LOD) terrain generator and renderer for Fabric.

Instead of forcing your CPU to pre-generate gigabytes of chunks for hours—or locking long-distance rendering behind closed-source JARs and unreleased Vulkan rewrites—Openite compiles your world's actual `NoiseRouter` and `SurfaceRules` directly into **GLSL 460 compute shaders** and generates distant terrain straight from the world seed on your GPU in milliseconds.

---

### Why Openite?

- **Instant 1,000,000+ Block Horizons:** Generate distant LOD terrain straight from the seed at **1.3M+ chunks/sec (LOD 0)** up to **16M+ chunks/sec (LOD 2)** on a laptop RTX 4070. Join a brand-new world and see mountains 100+ km away in seconds.
- **Full Iris Shaderpack Support:** Hooks natively into Iris's `dh_terrain` and `dh_water` G-Buffer passes with Minecraft 26.2 Reverse-Z depth parity. Volumetric clouds, deferred shadows, atmospheric haze, and animated water reflections work seamlessly across the entire horizon (tested with Photon, Complementary, and other DH-compatible packs).
- **Works With Modded Worldgen & Resource Packs:** No hardcoded vanilla block lists. Openite compiles live datapack/mod `NoiseRouter` and `SurfaceRules` graphs (including **Tectonic**, **Terralith**, Nether, End, and custom dimensions) and bakes textures directly from your active resource pack's block atlas.
- **Pure OpenGL 4.6 — Zero Native DLLs:** Runs on NVIDIA (`GL_NV_mesh_shader` when shaders are off; `glMultiDrawElementsIndirect` when Iris is on) as well as AMD and Intel OpenGL 4.6 GPUs.
- **8 GB VRAM Friendly:** Uses 8-byte packed 64-bit quads in a 2 KB paged VRAM L1 cache (`<= 2.2 GB` cap) backed by off-heap System RAM so Windows never stutters or pages over PCIe.
- **Built Right Into Video Settings:** No cluttered multi-mod stack. Configure everything directly inside **Options → Video Settings → Openite** (via Sodium's native Config API), with automatic vanilla render-distance fog suppression.

---

### Architecture at a Glance (v0.3)

Openite replaces fragmented 4-mod LOD stacks with one unified engine built on two axes:
1. **5-Stage Additive Feature Pipeline:** GPU 3D Terrain Shape → GPU 6D Biomes → GPU Compiled `SurfaceRules` → Hybrid Real Structure Templates → Near-Zone Exact Features.
2. **Sparse Virtual Mipmap Pyramid:** Real near-to-mid chunks live in off-heap System RAM (`MemorySegment`) and pool bottom-up into consistent LODs, while the far horizon fills instantaneously via GPU compute.

---

### Benchmarks (RTX 4070 Laptop GPU 8 GB, MC 26.2, Photon v1.4, Tectonic)
- **LOD 0 GPU Gen:** `1.33M ch/s` (`0.58 ms`)
- **LOD 1 GPU Gen:** `3.27M ch/s` (`0.94 ms`)
- **LOD 2 GPU Gen:** `16.4M ch/s` (`0.50 ms`)
- **1M-Block Panorama (Photon ON):** `173 FPS` (`0.09 ms` LOD draw time)

---

### Compatibility & Requirements
- **Requires:** Minecraft `26.2` (OpenGL backend), Fabric Loader `>= 0.20.1`, Fabric API, Java `25`.
- **Recommended:** Sodium `>= 0.9.2`, Iris `>= 1.11.4`.
- **Multiplayer Note:** Generating unvisited terrain from the seed requires the world seed. Singleplayer works automatically; on multiplayer servers without a known seed, Openite safely falls back to caching visited chunks unless a seed is configured.
- **Incompatible With:** Other LOD renderers (Distant Horizons, Voxy) and Nvidium (Openite includes its own mesh-shader + indirect renderer).

---

### Open Source Forever (MIT)
Openite is clean-room MIT licensed. Inspect the code, run the automated clinical benchmarks, or contribute on [GitHub](https://github.com/schniti269/openite).
