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

Openite replaces fragmented 4-mod LOD stacks with one unified engine built on **two orthogonal axes** — feature generation and spatial resolution are decoupled so detail is added strictly additively without ever throwing away and regenerating terrain:

### Axis A — 5-Stage Strictly Additive Feature Pipeline

| Stage | Execution | Implementation | What It Produces |
| :--- | :--- | :--- | :--- |
| **1. Terrain Shape** | **GPU** (`GLSL 460`) | `NoiseRouterGlslCompiler` | Compiles Minecraft + modded `NoiseRouter` SSA trees directly into GLSL 460 (`57` live `NormalNoise` channels, `372` octaves, `0` fallback nodes, exact `BlendedNoise` smear). |
| **2. 6D Climate Biomes** | **GPU** (`L2 SSBO`) | `GpuBiomeLutExtractor` | Extracts a `153 KB` 5D climate LUT (`10T × 10H × 24C × 8E × 8W`) + live `defaultBlock`/`defaultFluid` for all vanilla & modded biomes. |
| **3. Surface Rules** | **GPU** (`GLSL 460`) | `SurfaceRulesGlslCompiler` | Compiles the full live `NoiseGeneratorSettings.surfaceRule()` AST (`64` branches, `0` unknown rules/conditions) + live `Biome.getHeightAdjustedTemperature()` altitude-lapse snowline (`-0.00125/blk` above `Y=80`). |
| **4. Real Structures** | **Hybrid CPU → GPU** | `GpuStructureStampExtractor` | Asynchronously runs `Structure.generate()` + `StructureStart.placeInChunk()` into a lightweight virtual `WorldGenLevel`, packing exact real 3D piece block voxels (pitched roofs, walls, windows, foundations) into a `2.16 MB` GPU SSBO (`2,048` pieces, up to `1M` packed `uint16` voxels). |
| **5. Zone 2 Exact Features** | **Async 4 KB GPU → CPU** | `lod_surface_readback.comp` + `Stage5FeatureDecorator` | Reads back only `4 KB/brick` (`32×32` packed `heightY \| biomeId \| surfaceMatId`) via a persistent coherent mapped ring (`GL_MAP_READ_BIT \| GL_MAP_PERSISTENT_BIT`) fenced with `glFenceSync`. Four background CPU threads run Minecraft's real `VEGETAL_DECORATION` + `TOP_LAYER_MODIFICATION` `PlacedFeature`s (exact vanilla/modded trees, giant trees, flora, snow layers) into a virtual `WorldGenLevel` without recalculating CPU `NoiseChunk` math. |

### Axis B — Sparse Virtual Mipmap Pyramid & Memory Hierarchy

- **Tier A — VRAM L1 Render Cache (`<= 2,200 MB` hard cap):** Holds only currently visible meshed **64-bit packed quads** (`8 bytes/quad`, `2 KB` pages in `GpuPagedQuadAllocator`) + `BrickMetaTable`.
- **Tier B — Off-Heap System RAM (`RamMipmapPyramidStore`):** Java 25 `MemorySegment` (`Arena.ofShared()`, zero GC pressure, `512 MB` default / scalable to `2–4 GB`, `R_ram = 256c`) storing real `1×1` `32³` surface bricks (Stages 1–5 + visited real chunks from `RealChunkBrickMesher`) and their downsampled parents.
- **Tier C — NVMe Disk Cache (`ZstdDeltaBrickStore`):** Persists evicted chunks and `PLAYER_MODIFIED` deltas across sessions.
- **Zero-Stall PCIe Streaming (`PersistentStagingRing`):** `4 MB` (`32 × 128 KB`) persistent coherent mapped ring buffer (`GL_MAP_WRITE_BIT | GL_MAP_PERSISTENT_BIT | GL_MAP_COHERENT_BIT`, fenced per slot with `glFenceSync`) streaming bricks from Tier B RAM to GPU SSBOs with zero synchronous `glBufferSubData` stalls.
- **Occupancy-Weighted Bottom-Up GPU Mip-Pooling (`mip_downsample.comp`):** Inside `R_ram`, `LOD 1..3` are pooled `2×2×2` bottom-up from real `LOD 0` bricks rather than re-sampling coarse noise independently. Non-air surface/leaf/roof blocks win whenever occupancy `>= 25%` (`2+` of `8` child voxels), preserving exact tree positions, silhouettes, and colors across `LOD 0 ↔ LOD 1` transitions. Beyond `R_ram`, top-down GPU Stages 1–3 fill coarse horizon slots out to `65,536c` (`1,048,576` blocks).
- **Screen-Space Error (SSE) Selection & Dithering:** Ring reach scales dynamically from live viewport height & vertical FOV (`<= 1.5 px` projected voxel error), paired with `4×4` ordered Bayer dithering and `ChunkHandoffMask` / `depthtex0` sky-masking for gap-free Zone 1 ↔ Zone 2 transitions.

### Universal Block Atlas & Dual Render Backends

- **Zero-Whitelist Dynamic Block Registry (`DefaultBlockColorBakery`):** Automatically bakes all live vanilla & modded blocks from `BuiltInRegistries.BLOCK` (up to `4,096` materials) using live `blocks.png` atlas sprites, `MapColor`, light emission, translucency, and biome tint flags — works with any resource pack or worldgen mod.
- **Path A (Shaders OFF, NVIDIA):** Hardware `GL_NV_mesh_shader` (`lod_mesh.mesh` / `lod_mesh.frag`).
- **Path B (Iris Shaders ON + AMD/Intel):** Zero-VBO `glMultiDrawElementsIndirect` hooked natively into Iris's `dh_terrain` and `dh_water` G-Buffer passes (`IrisDhPipelineBridge`) with Minecraft 26.2 Reverse-Z (`GL_ZERO_TO_ONE`) depth parity, live Photon biome tint sync, and automatic vanilla border-fog suppression (`AtmosphericFogMixin`).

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

Full benchmark history, clinical semantic negative-image strips (`-PsemanticBench=true`), and experiment logs live in [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md), [`docs/BENCHMARKS.md`](docs/BENCHMARKS.md), and [`docs/EXPERIMENTS.md`](docs/EXPERIMENTS.md).

---

<p align="left">
  <img src="docs/assets/header_compatibility.png" alt="Compatibility & Requirements" height="44" />
</p>

- **Minecraft:** `26.2` (OpenGL backend)
- **Mod Loader:** Fabric Loader `>= 0.20.1` + Fabric API
- **Java:** Java `25` (uses Foreign Function & Memory API `MemorySegment` for off-heap Tier B RAM storage)
- **GPU:** OpenGL 4.6 capable GPU (NVIDIA, AMD, or Intel; `GL_NV_mesh_shader` optional fast path)
- **Optional (Recommended):** Sodium `>= 0.9.2` (native **Options → Video Settings → Openite** tab), Iris `>= 1.11.4`
- **Worldgen & Resource Packs:** Mod-agnostic (`BuiltInRegistries.BLOCK` + live `blocks.png` atlas; Tectonic, Terralith, datapacks, Overworld, Nether, End).
- **In-Game Controls:** `O` opens the Openite Config Screen · `F8` toggles the Debug HUD · `P` cycles debug visualization modes.

## Building from Source

```bash
git clone https://github.com/schniti269/openite.git
cd openite
./gradlew build
```

Run the automated 3-biome clinical semantic benchmark harness:

```bash
./gradlew runClient --no-daemon -PquickPlayWorld="New World" -PsemanticBench=true
```

## License & Credits

See [`LICENSE`](LICENSE). Openite is written completely clean-room from scratch. Architectural concepts were informed by the open Minecraft rendering community, including Nvidium, Voxy, Sodium, Iris, and SeedLOD.



<img width="1024" height="1024" alt="image" src="https://github.com/user-attachments/assets/294649d3-48ba-4337-ad7f-98ba1876bc1a" />
Openite icon
