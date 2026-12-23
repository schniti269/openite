# Openite — Modrinth Page Copy (With Asset Placeholders)

## Project Name
**Openite**

## Icon Asset
`docs/assets/openite_icon.png` (512×512 PNG)

## Short Summary (Modrinth tagline, < 150 chars)
Open-source OpenGL 4.6 GPU LOD engine hitting 15M+ chunks/sec. 1M+ block horizons in seconds with Sodium, Iris shaders, and modded worldgen.

## Recommended Modrinth Metadata
- **Categories:** `Optimization`, `World Generation`, `Technology`
- **Environment:** `Client`
- **Source URL:** `https://github.com/schniti269/openite`
- **Issues URL:** `https://github.com/schniti269/openite/issues`

---

## Full Modrinth Description (Copy-Paste Ready — Replace Image URLs After Upload)

![Openite Hero Banner](https://raw.githubusercontent.com/schniti269/openite/main/docs/assets/hero_banner.png)

**Openite** is a **100% open-source**, **OpenGL 4.6** GPU-driven Level-of-Detail (LOD) terrain generator and renderer for Fabric.

No waiting hours for CPU chunk pre-generation. No closed-source JARs shipped to hand-picked YouTubers. No CUDA or native DLLs. Openite compiles your world's live `NoiseRouter` and `SurfaceRules` directly into **GLSL 460 compute shaders** and generates distant terrain straight from the world seed on your GPU at **15,000,000+ chunks/sec**.

---

![15M+ Chunks/Sec Performance](https://raw.githubusercontent.com/schniti269/openite/main/docs/assets/header_performance.png)

- **15,000,000+ Chunks/Sec GPU SeedGen:** Verified via hardware `GL_TIME_ELAPSED` queries on a laptop RTX 4070: **1.33M ch/s at LOD 0 (`1×1`)**, **3.27M ch/s at LOD 1 (`2×2`)**, and **16.4M ch/s at LOD 2 (`4×4`)**.
- **1,048,576-Block Horizons at 173 FPS:** Renders out to 65,536 chunks in **0.09 ms** LOD draw time while staying under a **2,200 MB VRAM cap** (8 GB GPU safe, even with Photon shaders active).
- **Zero Pre-Gen Wait:** Join a brand-new world and see mountains 100+ km away in seconds.

---

![Architecture](https://raw.githubusercontent.com/schniti269/openite/main/docs/assets/header_architecture.png)

Openite replaces fragmented 4-mod LOD stacks with one unified engine built on two axes:
1. **5-Stage Additive Feature Pipeline:** GPU 3D Terrain Shape → GPU 6D Biomes → GPU Compiled `SurfaceRules` → Hybrid Real Structure Templates → Near-Zone Exact Features.
2. **Sparse Virtual Mipmap Pyramid:** Real near-to-mid chunks live in off-heap System RAM (`MemorySegment`) and pool bottom-up into consistent LODs, while the far horizon fills instantaneously via GPU compute.
3. **Full Iris Shaderpack Integration:** Hooks natively into Iris's `dh_terrain` and `dh_water` G-Buffer passes with Minecraft 26.2 Reverse-Z depth parity—volumetric clouds, deferred shadows, and animated water reflections work seamlessly across the entire horizon.
4. **Built Right Into Video Settings:** Configure everything inside **Options → Video Settings → Openite** (Sodium native Config API), with automatic vanilla render-distance fog suppression.

---

![Benchmarks](https://raw.githubusercontent.com/schniti269/openite/main/docs/assets/header_benchmarks.png)

Tested on **RTX 4070 Laptop GPU (8 GB)**, **Minecraft 26.2**, **Photon v1.4**, **Tectonic 3.0.28**:
- **LOD 0 GPU Gen (`1×1`):** `1,329,787 ch/s` (`0.58 ms`)
- **LOD 1 GPU Gen (`2×2`):** `3,271,537 ch/s` (`0.94 ms`)
- **LOD 2 GPU Gen (`4×4`):** `16,427,104 ch/s` (`0.50 ms`)
- **1M-Block Panorama (Photon ON):** `173 FPS` (`0.09 ms` LOD draw time)

---

![Compatibility](https://raw.githubusercontent.com/schniti269/openite/main/docs/assets/header_compatibility.png)

- **Requires:** Minecraft `26.2` (OpenGL backend), Fabric Loader `>= 0.20.1`, Fabric API, Java `25`.
- **Recommended:** Sodium `>= 0.9.2`, Iris `>= 1.11.4`.
- **Works With Modded Worldgen & Resource Packs:** Tectonic, Terralith, datapacks, Nether, End, and any active resource pack (`BuiltInRegistries.BLOCK` + live `blocks.png` atlas).
- **Multiplayer Note:** Generating unvisited terrain requires the world seed. Singleplayer works automatically; on servers without a known seed, Openite safely falls back to caching visited chunks unless a seed is configured.
- **Incompatible With:** Other LOD renderers (Distant Horizons, Voxy) and Nvidium.
