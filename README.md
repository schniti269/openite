<p align="center">
  <img width="1493" height="640" alt="image" src="https://github.com/user-attachments/assets/c38f82e8-53b3-4f12-bccd-054b98dcebc9" />


</p>
<p align="left">
  <img width="2816" height="352" alt="image" src="https://github.com/user-attachments/assets/99ebf565-dcea-41f7-9b7c-9f4a0deba57f" />

</p>


---

**Openite** compiles Minecraft's live `NoiseRouter` and `SurfaceRules` directly into **GLSL 460 compute shaders**, generating distant terrain straight from the world seed on your GPU—no pre-generating gigabytes of vanilla chunks, no closed-source JARs, no YouTuber-only gatekeeping, no CUDA or native DLLs, and full compatibility with **Iris Shaders** and **modded worldgen** (Tectonic, Terralith, datapacks, all dimensions).

---
<p align="center">
  <img width="2816" height="352" alt="image" src="https://github.com/user-attachments/assets/c4a55bd0-ad77-48bf-9e37-bf34dd955a5e" />

  <strong>15,000,000+ Chunks/Sec · 1,048,576-Block Horizons · 170+ FPS · Pure OpenGL 4.6 · Open Source</strong>
</p>



- **15,000,000+ Chunks/Sec on a Laptop GPU:** Single-dispatch SM-shared GLSL 460 compute shaders hit **1.33M ch/s at LOD 0 (`1×1`)**, **3.27M ch/s at LOD 1 (`2×2`)**, and **16.4M ch/s at LOD 2 (`4×4`)** on an RTX 4070 Laptop GPU (`GL_TIME_ELAPSED` hardware-verified).
- **1,048,576-Block View Distance at 173 FPS:** Renders out to 65,536 chunks in **0.09 ms** LOD draw time while staying strictly under a **2,200 MB VRAM budget** (safe for 8 GB GPUs with Photon shaders enabled).
- **Zero Pre-Gen Wait:** Join a brand-new world and watch continents 100+ km away resolve in seconds.

---

<p align="left">
  <img src="docs/assets/header_architecture.png" alt="v0.3 Two-Axis Architecture" height="44" />
</p>

Openite replaces fragmented 4-mod LOD stacks with one unified engine built on two orthogonal axes:

1. **5-Stage Additive Feature Pipeline:** GPU 3D Terrain Shape (`NoiseRouter`) → GPU 6D Climate Biomes → GPU Compiled `SurfaceRules` AST → Hybrid Real `StructureStart` GPU Template Stamping → Zone 2 Exact CPU `FEATURES` via async 2D GPU readback.
2. **Sparse Virtual Mipmap Pyramid:** Decouples storage (off-heap Java 25 `MemorySegment` System RAM + Zstd disk cache) from a 2.2 GB VRAM L1 render cache (`2 KB` paged 64-bit quad pool) with bottom-up occupancy-weighted GPU mip-pooling.
3. **Dual Render Backend (Shaders OFF & ON):**
   - **Path A (Shaders OFF, NVIDIA):** Hardware `GL_NV_mesh_shader`.
   - **Path B (Iris Shaders ON + AMD/Intel):** Zero-VBO `glMultiDrawElementsIndirect` hooked natively into Iris's `dh_terrain` and `dh_water` G-Buffer passes with Minecraft 26.2 Reverse-Z (`GL_ZERO_TO_ONE`) depth parity.

---

<p align="left">
  <img src="docs/assets/header_benchmarks.png" alt="Verified Benchmarks" height="44" />
</p>

Tested on **NVIDIA RTX 4070 Laptop GPU (8 GB)**, **Minecraft 26.2**, **Sodium 0.9.2**, **Iris 1.11.4 (Photon v1.4)**, **Tectonic 3.0.28**:

| Metric | Measured Result |
| :--- | :--- |
| **LOD 0 GPU Generation (`1×1`)** | **1,329,787 ch/s** (`0.58 ms` via `GL_TIME_ELAPSED`) |
| **LOD 1 GPU Generation (`2×2`)** | **3,271,537 ch/s** (`0.94 ms`) |
| **LOD 2 GPU Generation (`4×4`)** | **16,427,104 ch/s** (`0.50 ms`) |
| **1,048,576-Block Horizon (Photon ON)** | **173 FPS** (`0.09 ms` total LOD draw; vanilla `RD=16` = `164 FPS`) |
| **VRAM Budget (8 GB GPU)** | `<= 2,200 MB` hard cap |

Full benchmark history, clinical semantic negative-image strips, and experiment logs live in [`docs/BENCHMARKS.md`](docs/BENCHMARKS.md) and [`docs/EXPERIMENTS.md`](docs/EXPERIMENTS.md).

---

<p align="left">
  <img src="docs/assets/header_compatibility.png" alt="Compatibility & Requirements" height="44" />
</p>

- **Minecraft:** `26.2` (OpenGL backend)
- **Mod Loader:** Fabric Loader `>= 0.20.1` + Fabric API
- **Java:** Java `25`
- **GPU:** OpenGL 4.6 capable GPU (NVIDIA, AMD, or Intel)
- **Optional (Recommended):** Sodium `>= 0.9.2` (native **Options → Video Settings → Openite** tab), Iris `>= 1.11.4`
- **Worldgen & Resource Packs:** Mod-agnostic (`BuiltInRegistries.BLOCK` + live `blocks.png` atlas; Tectonic, Terralith, datapacks, Nether, End).

## Building from Source

```bash
git clone https://github.com/schniti269/openite.git
cd openite
./gradlew build
```

## License & Credits

See [`LICENSE`](LICENSE). Openite is written completely clean-room from scratch. Architectural concepts were informed by the open Minecraft rendering community, including Nvidium, Voxy, Sodium, Iris, and SeedLOD.



<img width="1024" height="1024" alt="image" src="https://github.com/user-attachments/assets/294649d3-48ba-4337-ad7f-98ba1876bc1a" />
Openite icon
