# Benchmark & Visual Parity Progress Log (`nvidium-lod-seedgen`)

**Test Rig:** NVIDIA RTX 4070 Laptop GPU (AD106, 8 GB VRAM) + AMD Ryzen 9 7940HS  
**Stack:** Minecraft `26.2` | Fabric Loader `0.20.1` | Sodium `0.9.2+mc26.2` | Iris `1.11.4+mc26.2` (`photon_v1.4.zip`) | Tectonic `3.0.28`

---

## Iteration 32 — Flat Topological SSA GPU `NoiseRouter` + Collision-Free Scratch Ring

| Stage | View | FPS | True GPU Gen (`GL_TIME_ELAPSED`) | Draw (`cull` / `opaque` / `water`) | Resident / Pending | PSNR | MAE |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: | :---: |
| Stage 0 | Ground-Truth Reference (`RD=16`, Photon ON) | **118** | — | — | — | ref | ref |
| Stage 1 | `RD=6` + Live Tectonic GPU `LOD 0` | **117** | **36,393 ch/s** (`0.33 ms`) | `0.03 / 0.06 / 0.05 ms` | `3,267` / `0` | **20.30 dB** | **16.99/255** |
| Stage 2 | `RD=6` + Live Tectonic GPU `LOD 1` | **106** | **99,024 ch/s** (`1.53 ms`) | `0.03 / 0.08 / 0.05 ms` | `1,062` / `0` | **17.19 dB** | **23.02/255** |
| Stage 3 | `RD=6` + Live Tectonic GPU `LOD 2` | **118** | **86,877 ch/s** (`1.24 ms`) | `0.02 / 0.07 / 0.05 ms` | `155` / `0` | **16.67 dB** | **24.31/255** |
| Stage 4 | `500m` Aerial Horizon (`1,024` chunks!) | **119** | — | — | `6,387` / `0` | — | — |

### Key Milestones Reached
- **100% Mod-Agnostic Live `NoiseRouter` SSA GPU Compiler:** Walks live Tectonic 3.0.28 `NoiseRouter` (`263` 2D SSA locals, `17` `NormalNoise`s, `160` octaves, `0` fallback nodes), hoisting all Y-independent nodes out of `FindTopSurface` for a **~100× GPU speedup** (`12 FPS → 119 FPS`, **99,024 real GPU chunks/sec**).
- **VRAM Caching:** All `6,387` bricks out to `1,024` chunks generate once in ~1.5s (`pending = 0`) and render purely from VRAM cache at **117–119 FPS** with Photon shaders ON.

### Iteration 32 Visual Captures
| Ground Truth (`RD=16`, 118 FPS) | `LOD 0` (`RD=6`, 117 FPS, 20.30 dB) |
| :---: | :---: |
| ![Reference](benchmarks/iter32/bench_0_reference_real.png) | ![LOD 0](benchmarks/iter32/bench_1_lod0.png) |

| `LOD 1` (`RD=6`, 106 FPS, 17.19 dB) | `500m` Horizon (`1,024c`, 119 FPS) |
| :---: | :---: |
| ![LOD 1](benchmarks/iter32/bench_2_lod1.png) | ![500m Horizon](benchmarks/iter32/bench_5_horizon_500m.png) |

### Known Visual Flaws Targeted Next (Iteration 33)
1. **Grazing-angle `dh_water` radial wave stretch & brightness** in `bench_1_lod0.png` (vs calm dark navy ripples in `bench_0_reference_real.png`).
2. **Missing volumetric clouds / peach sky** in `bench_1_lod0.png`..`bench_3_lod2.png` once `dhDepthTex` is active.
3. **1-block / 2-block shallow shore transparency parity** between real water and LOD `dh_water`.
