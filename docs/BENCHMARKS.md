# Benchmark & Visual Parity Progress Log (`nvidium-lod-seedgen`)

**Test Rig:** NVIDIA RTX 4070 Laptop GPU (AD106, 8 GB VRAM) + AMD Ryzen 9 7940HS  
**Stack:** Minecraft `26.2` | Fabric Loader `0.20.1` | Sodium `0.9.2+mc26.2` | Iris `1.11.4+mc26.2` (`photon_v1.4.zip`) | Tectonic `3.0.28`

---

## Iteration 37 — MC 26.2 Reverse-Z DH Depth Fix (**30.78 dB PSNR, MAE 4.92/255, 118–119 FPS!**)

**Root-Cause Breakthrough:** Iris 1.11.4 on Minecraft 26.2 patches `dh_terrain` / `dh_water` to **Reverse-Z (`GL_ZERO_TO_ONE`, sky = `0.0`, closer = larger)**; our bridge had been forcing `GL_NEGATIVE_ONE_TO_ONE` + `glClearDepth(1.0)` + `GL_LEQUAL`, which caused seabed to occlude water, killed volumetric clouds, and distorted water wave scale. Switching `IrisDhPipelineBridge` to MC 26.2's native Reverse-Z (`GL_ZERO_TO_ONE`, `glClearDepth(0.0)`, `GL_GEQUAL`) fixed all three in one shot:

| Stage | View | FPS | True GPU Gen (`GL_TIME_ELAPSED`) | Draw (`cull` / `opaque` / `water`) | Resident / Pending | **PSNR** | **MAE** |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: | :---: |
| Stage 0 | Ground-Truth Reference (`RD=16`, Photon ON) | **114** | — | — | — | ref | ref |
| Stage 1 | `RD=6` + Live Tectonic GPU `LOD 0` | **118** | **48,981 ch/s** (`0.33 ms`) | `0.03 / 0.05 / 0.05 ms` | `4,356` / `0` | **30.78 dB** | **4.92/255** |
| Stage 2 | `RD=6` + Live Tectonic GPU `LOD 1` | **103** | **88,310 ch/s** (`1.36 ms`) | `0.01 / 0.04 / 0.03 ms` | `1,054` / `0` | **29.80 dB** | **5.69/255** |
| Stage 3 | `RD=6` + Live Tectonic GPU `LOD 2` | **118** | **85,647 ch/s** (`1.07 ms`) | `0.02 / 0.07 / 0.05 ms` | `151` / `0` | **28.83 dB** | **6.37/255** |
| Stage 4 | `500m` Aerial Horizon (`1,024` chunks!) | **119** | — | — | `7,290` / `16` | — | — |
| Stage 4 | Full Curve Yellow / `500m` Yellow | **114 / 116** | — | — | `7,290` / `0` | — | — |

### Iteration 37 Visual Captures
| Ground Truth (`RD=16`, 114 FPS) | `LOD 0` (`RD=6`, 118 FPS, **30.78 dB / MAE 4.92**) |
| :---: | :---: |
| ![Reference](benchmarks/iter37/bench_0_reference_real.png) | ![LOD 0](benchmarks/iter37/bench_1_lod0.png) |

| `LOD 1` (`RD=6`, 103 FPS, **29.80 dB / MAE 5.69**) | `LOD 2` (`RD=6`, 118 FPS, **28.83 dB / MAE 6.37**) |
| :---: | :---: |
| ![LOD 1](benchmarks/iter37/bench_2_lod1.png) | ![LOD 2](benchmarks/iter37/bench_3_lod2.png) |

| Full Curve Yellow (`114 FPS`, cloud shadows + distant hills) | `500m` Aerial Above Volumetric Clouds (`1,024c`, **119 FPS**) |
| :---: | :---: |
| ![Curve Yellow](benchmarks/iter37/bench_4_curve_yellow.png) | ![500m Horizon](benchmarks/iter37/bench_5_horizon_500m.png) |

---

## Historical Progress Table

| Iteration | Key Change | `LOD 0` FPS | `500m` FPS | Peak GPU Gen (`GL_TIME_ELAPSED`) | `LOD 0` PSNR | `LOD 0` MAE |
| :---: | :--- | :---: | :---: | :---: | :---: | :---: |
| Iter 26 | Live Tectonic 575-fn recursive AST | 3 | 0 | — | 18.40 dB | 19.61/255 |
| Iter 28 | Batched barrier + `cellH=16` | 12 | 1 | — | 16.48 dB | 26.61/255 |
| Iter 29 | **Flat Topological SSA 2D Hoisting** | 101 | 117 | 86,651 ch/s | 16.77 dB | 27.35/255 |
| Iter 32 | Collision-free 64-slot scratch + smooth shore | 117 | 119 | 99,024 ch/s | 20.30 dB | 16.99/255 |
| **Iter 37** | **MC 26.2 Reverse-Z DH Depth (`GL_ZERO_TO_ONE` + `GL_GEQUAL`)** | **118** | **119** | **88,310 ch/s** | **30.78 dB** | **4.92/255** |
