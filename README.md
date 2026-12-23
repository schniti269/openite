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

<p align="center">
  <img src="docs/assets/openite_horizon_demo.gif" alt="Openite slow-motion visualization of GPU piece-by-piece 1,048,576-block horizon generation with Photon shaders" width="720" />
  <br />
  <em>Slow-motion visualization of Openite's GPU world generator resolving out to a 1,048,576-block horizon from the foreground forest (real-time GPU resolution completes in ~1.5 s on an RTX 4070 Laptop GPU — Minecraft 26.2 + Sodium + Iris/Photon + Tectonic).</em>
</p>

---

<p align="left">
  <img src="docs/assets/header_architecture.png" alt="v0.3 Two-Axis Architecture" height="44" />
</p>

### Why This Architecture?

Modern GPU-driven renderers already proved that *drawing* hundreds of chunks is fast — the real bottleneck has always been **CPU chunk generation**. Waiting on CPU chunk loaders to fill a horizon takes hours, bolting separate seed-generators onto separate LOD renderers fragments the stack, and generating coarse LODs independently from scratch causes terrain and trees to pop when real chunks arrive.

Openite takes a different path: **generate real terrain iteratively on the GPU first**, keep it in off-heap RAM without drawing every `1×1` block at distance, and **sample/pool LODs bottom-up** from that exact terrain for rendering. Stages **1–3** (3D noise, biomes, surface rules) already run **100% on GPU**; Stages **4–5** (Jigsaw structures and exact `PlacedFeature` trees/flora) currently use a **GPU-assisted hybrid CPU pass** because Minecraft's Java feature APIs are CPU-bound. *If you have a clean, mod-agnostic way to push Stages 4–5 further onto the GPU, pull requests are very welcome!*

### How It Works: Generate Once → Simplify for Distance

1. **Native Rendering Right Around You (Zone 1, `0..R_sim`):**
   Standard Minecraft + Sodium handles the chunks immediately around the player (block interactions, mobs, redstone, entities). Right past that border, Openite takes over seamlessly with `depthtex0` sky-masking and `4×4` Bayer dithering — no gaps, no vanilla fog wall.
2. **First, Generate Real Chunks Additively (The 5 Feature Levels):**
   Instead of throwing away fake distant terrain when you get closer, each stage builds directly on top of the previous stage's exact math:
<img width="1493" height="640" alt="image" src="https://github.com/user-attachments/assets/59ad48b3-1d45-4ff4-b189-f5ab1c6e0b79" />

| Level | Where It Runs | Component | What It Adds |
| :--- | :--- | :--- | :--- |
| **Stage 1 — Terrain Shape** | **GPU** (`GLSL 460`) | `NoiseRouterGlslCompiler` | Compiles Minecraft + modded `NoiseRouter` SSA trees directly into GLSL 460 (`57` live `NormalNoise` channels, `372` octaves, `0` fallback nodes, exact `BlendedNoise` smear). |
| **Stage 2 — 6D Climate Biomes** | **GPU** (`L2 SSBO`) | `GpuBiomeLutExtractor` | Evaluates a `153 KB` 5D climate LUT (`10T × 10H × 24C × 8E × 8W`) + live `defaultBlock`/`defaultFluid` for all vanilla & modded biomes. |
| **Stage 3 — Surface Rules** | **GPU** (`GLSL 460`) | `SurfaceRulesGlslCompiler` | Compiles the full live `NoiseGeneratorSettings.surfaceRule()` AST (`64` branches, `0` unknown rules/conditions) + live `Biome.getHeightAdjustedTemperature()` altitude-lapse snowline (`-0.00125/blk` above `Y=80`). |
| **Stage 4 — Real Structures** | **Hybrid CPU → GPU** | `GpuStructureStampExtractor` | Asynchronously runs `Structure.generate()` + `StructureStart.placeInChunk()` into a lightweight virtual `WorldGenLevel`, packing exact real 3D piece block voxels (pitched roofs, walls, windows, foundations) into a `2.16 MB` GPU SSBO (`2,048` pieces, up to `1M` packed `uint16` voxels). |
| **Stage 5 — Exact Zone 2 Features** | **Async 4 KB GPU → CPU** | `lod_surface_readback.comp` + `Stage5FeatureDecorator` | Reads back only `4 KB/brick` (`32×32` packed `heightY \| biomeId \| surfaceMatId`) via a persistent coherent mapped ring (`glFenceSync`, zero Render-thread stall). Background CPU threads run Minecraft's real `VEGETAL_DECORATION` + `TOP_LAYER_MODIFICATION` `PlacedFeature`s (exact vanilla/modded trees, giant trees, flora, snow layers) into a virtual `WorldGenLevel` without recalculating CPU `NoiseChunk` math. |

3. **Then, Simplify Bottom-Up for Distance (Sparse Virtual Mipmap Pyramid):**
   Drawing full `1×1` blocks 10 km away wastes VRAM and causes shimmering sub-pixel overdraw — you can't see individual blocks at that distance anyway. Openite generates real `1×1` chunks **once** into off-heap System RAM, then simplifies them bottom-up on the GPU:
   - **Occupancy-Weighted Mip-Pooling (`mip_downsample.comp`):** Pools `2×2×2` blocks from real `LOD 0` bricks into `LOD 1`, `LOD 2`, and `LOD 3`. Solid surface, leaf, and roof blocks beat air whenever occupancy `>= 25%` (`2+` of `8` child voxels), so trees, roofs, and mountain ridges keep their exact world positions, silhouettes, and colors instead of dissolving or popping as you move.
   - **Three-Tier Memory Hierarchy:**
     - **Tier A — VRAM L1 Render Cache (`<= 2,200 MB` hard cap):** Holds only currently visible meshed **64-bit packed quads** (`8 bytes/quad`, `2 KB` pages in `GpuPagedQuadAllocator`).
     - **Tier B — Off-Heap System RAM (`RamMipmapPyramidStore`):** Java 25 `MemorySegment` (`Arena.ofShared()`, zero GC pauses, `512 MB` default / scalable to `2–4 GB`, `R_ram = 256c`) storing real `1×1` `32³` bricks (Stages 1–5 + visited real chunks from `RealChunkBrickMesher`) and their mip parents.
     - **Tier C — NVMe Disk Cache (`ZstdDeltaBrickStore`):** Persists evicted chunks and `PLAYER_MODIFIED` edits across sessions.
   - **Far Horizon Beyond `R_ram` (`R_ram .. 65,536c`):** Beyond the RAM cache radius, GPU Stages 1–3 directly fill coarse horizon slots out to **1,048,576 blocks**; as you fly into new territory, real `1×1` chunks enter Tier B RAM, mip-pool upward, and atomically replace the coarse slots.

### Visual Example: Stage 5 `LOD 0` (`1×1`) → Bottom-Up Pooled `LOD 1` (`2×2`)

Every tree and surface feature placed by Stage 5 (`LOD 0`) pools directly into `LOD 1` at the exact same world coordinates with zero popping:

| Biome | `LOD 0` (`1×1` Stage 5 Real Features) | `LOD 1` (`2×2` Bottom-Up `mip_downsample.comp`) |
| :--- | :---: | :---: |
| **Forest** | ![Forest LOD 0](docs/benchmarks/v03_phase4/sem_SunlitForest_close_lod0.png) | ![Forest LOD 1](docs/benchmarks/v03_phase4/sem_SunlitForest_close_lod1.png) |
| **Alpine Peak** | ![Alpine LOD 0](docs/benchmarks/v03_phase4/sem_SunlitAlpine_close_lod0.png) | ![Alpine LOD 1](docs/benchmarks/v03_phase4/sem_SunlitAlpine_close_lod1.png) |

### How Openite Keeps 170+ FPS (and Saves Even More FPS)

- **Screen-Space Error (SSE) Mip Selection:** Each ring's reach scales from your live viewport height & FOV so a voxel switches to the next mip level once it projects below `~1.5` screen pixels — spending geometry only where your eye can actually see it (and automatically upgrading distant mountains when you zoom in).
- **GPU Frustum + Hi-Z Occlusion Culling (`lod_cull.comp`):** Culls off-screen and mountain-occluded bricks on the GPU before emitting a single indirect draw call (`0.09 ms` total LOD draw time).
- **Zero-Stall PCIe Streaming (`PersistentStagingRing`):** Streams bricks from off-heap RAM to GPU SSBOs over a `4 MB` persistent coherent mapped ring (`GL_MAP_PERSISTENT_BIT | GL_MAP_COHERENT_BIT` + `glFenceSync`) with zero synchronous `glBufferSubData` stalls.
- **Lower Vanilla Render Distance = Free FPS Boost:** Because Openite seamlessly renders everything past Zone 1 with native Iris/Photon shading, you can lower Minecraft's vanilla **Render Distance** down to `6–10` chunks. That dramatically reduces Sodium chunk-build and Iris shadow-map geometry work — often giving **higher FPS with a 1,048,576-block Openite horizon than vanilla at 16 chunks**.
- **Universal Block Atlas & Dual Render Backends:**
  - `DefaultBlockColorBakery` dynamically bakes all live vanilla & modded blocks from `BuiltInRegistries.BLOCK` (up to `4,096` materials) from `blocks.png`.
  - **Path A (Shaders OFF, NVIDIA):** Hardware `GL_NV_mesh_shader`.
  - **Path B (Iris Shaders ON + AMD/Intel):** Zero-VBO `glMultiDrawElementsIndirect` hooked natively into Iris's `dh_terrain` and `dh_water` G-Buffer passes with Minecraft 26.2 Reverse-Z (`GL_ZERO_TO_ONE`) depth parity and automatic vanilla border-fog removal (`AtmosphericFogMixin`).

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

See [`LICENSE`](LICENSE). Openite is written completely clean-room from scratch. Its architecture was informed by studying open-source projects in the Minecraft rendering community, including [Nvidium](https://github.com/MCRcortex/nvidium), [Voxy](https://github.com/MCRcortex/voxy), [Voxygen](https://github.com/lyuwenhan/minecraft-java-edition-mods), [Distant Horizons](https://gitlab.com/distant-horizons-team/distant-horizons). Looking closely at what each does well and where their trade-offs lie helped shape a new contender that aims to push things further.

Huge thanks and gratitude to everyone who makes these mods open source. They are an incredible resource for learning real-world computer graphics techniques. My own GPU background comes mostly from machine learning rather than graphics, so my goal with Openite was to take the intuition I've built optimizing heavy compute pipelines and channel it into a rendering pipeline.

A quick message to everyone building cool things: **open-source your work!** You never know who will learn from it.

<p align="center">
  <img width="180" alt="Openite icon" src="https://github.com/user-attachments/assets/294649d3-48ba-4337-ad7f-98ba1876bc1a" />
</p>
