# Openite

**Open-source (MIT) OpenGL 4.6 GPU-accelerated LOD worldgen & rendering engine for Minecraft 26.2 (Fabric, Sodium, Iris).**

Openite compiles Minecraft's live `NoiseRouter` and `SurfaceRules` directly to GLSL 460 compute shaders, generating distant terrain straight from the world seed on your GPU—no pre-generating gigabytes of vanilla chunks, no closed-source JARs, no CUDA or native DLLs, and full compatibility with **Iris Shaders** (including volumetric clouds and water reflections) and **modded worldgen** (Tectonic, Terralith, datapacks, all dimensions).

---

## Key Capabilities

- **GPU-Accelerated SeedGen (Zero Pre-Gen Wait):** Compiles the active dimension's `NoiseRouter` and `SurfaceRules` ASTs to flat SSA GLSL 460 compute shaders. Generates **1.33M+ ch/s at LOD 0** and **16.4M+ ch/s at LOD 2** on an RTX 4070 Laptop GPU.
- **1,048,576-Block View Distance at 170+ FPS:** Renders out to 65,536 chunks with **0.09 ms** LOD draw time while staying inside a strict **2,200 MB VRAM budget** (safe for 8 GB GPUs with shaders enabled).
- **Dual Render Backend (Shaders OFF & ON):**
  - **Path A (Shaders OFF, NVIDIA):** Hardware `GL_NV_mesh_shader` rendering.
  - **Path B (Iris Shaders ON + AMD/Intel):** Zero-VBO `glMultiDrawElementsIndirect` hooked natively into Iris's `dh_terrain` and `dh_water` G-Buffer passes with Minecraft 26.2 Reverse-Z (`GL_ZERO_TO_ONE`) depth parity.
- **v0.3 Two-Axis Architecture:**
  - **5-Stage Additive Feature Pipeline:** GPU 3D Terrain Shape (`NoiseRouter`) → GPU 6D Biomes → GPU Compiled `SurfaceRules` AST → Hybrid Real `StructureStart` GPU Template Stamping → Zone 2 Exact CPU `FEATURES` via async 2D GPU readback.
  - **Sparse Virtual Mipmap Pyramid:** Decouples storage (off-heap Java 25 `MemorySegment` System RAM + Zstd disk cache) from a 2.2 GB VRAM L1 render cache (`2 KB` paged 64-bit quad pool) with bottom-up occupancy-weighted GPU mip-pooling.
- **Native Video Settings & Fog Control:** Configures directly inside **Options → Video Settings** (Sodium 0.9.2+ native Config API) and cleanly removes Minecraft's vanilla render-distance fog wall while preserving underwater/lava/blindness fog.
- **100% Mod-Agnostic & Clean-Room MIT:** Dynamically bakes all registered blocks from `BuiltInRegistries.BLOCK` and the active resource pack's `blocks.png` atlas. Zero hardcoded block or biome whitelists.

---

## Verified Benchmarks (RTX 4070 Laptop GPU 8 GB, MC 26.2, Photon v1.4, Tectonic 3.0.28)

| Metric | Measured Result |
| :--- | :--- |
| **LOD 0 GPU Generation (`1×1`)** | **1,329,787 ch/s** (`0.58 ms` via `GL_TIME_ELAPSED`) |
| **LOD 1 GPU Generation (`2×2`)** | **3,271,537 ch/s** (`0.94 ms`) |
| **LOD 2 GPU Generation (`4×4`)** | **16,427,104 ch/s** (`0.50 ms`) |
| **1,048,576-Block Horizon (Photon ON)** | **173 FPS** (`0.09 ms` total LOD draw; vanilla `RD=16` = `164 FPS`) |
| **VRAM Budget (8 GB GPU)** | `<= 2,200 MB` hard cap |

Full benchmark history, clinical semantic negative-image strips, and experiment logs live in [`docs/BENCHMARKS.md`](docs/BENCHMARKS.md) and [`docs/EXPERIMENTS.md`](docs/EXPERIMENTS.md).

---

## Requirements

- **Minecraft:** `26.2` (OpenGL backend)
- **Mod Loader:** Fabric Loader `>= 0.20.1` + Fabric API
- **Java:** Java `25`
- **GPU:** OpenGL 4.6 capable GPU (NVIDIA, AMD, or Intel; `GL_NV_mesh_shader` used automatically on RTX GPUs when shaders are off)
- **Optional (Recommended):** Sodium `>= 0.9.2`, Iris `>= 1.11.4`

## Building from Source

```bash
git clone https://github.com/schniti269/openite.git
cd openite
./gradlew build
```

## License & Credits

Licensed under the **MIT License** ([`LICENSE`](LICENSE)).

Openite is written completely clean-room from scratch. Architectural concepts were informed by the open Minecraft rendering community, including Nvidium, Voxy, Sodium, Iris, and SeedLOD.
