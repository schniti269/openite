# Visual Benchmark Gallery (`nvidium-lod-seedgen`)

Browseable side-by-side comparisons of **Real Vanilla + Sodium + Iris (Photon v1.4)** vs **our GPU-driven LOD SeedGen engine** (`1,048,576`-block view distance, `171–174 FPS`, `1.30M / 5.00M / 17.20M ch/s`, RTX 4070 Laptop GPU 8 GB).

All clinical tests run in **locked Spectator Mode** (zero hand/HUD, locked sun `/time set 4000`, `weather clear`, clouds OFF) with **exact 1:1 zoomed 4-panel crops** (`[Real + Cyan Patch Outline | LOD Render | Thermal Inaccuracy Heatmap | 6-Class Semantic Negative]`).

---

## 1. Zoomed 1:1 Sunlit Clinical Patch Comparisons (Iteration 83 — Exact 3D `finalDensity()` + 153 KB Mod-Agnostic 5D GPU Biome LUT)

### A. Sunlit Forest Hillside (`SunlitForest close & dist`, `LOD 0`)
![SunlitForest close LOD 0](benchmarks/iter83/strip_SunlitForest_close_lod0.png)
![SunlitForest dist LOD 0](benchmarks/iter83/strip_SunlitForest_dist_lod0.png)

### B. Sunlit Stony Coastal Cliff & Ocean (`SunlitCoast close`, `LOD 0`)
![SunlitCoast close LOD 0](benchmarks/iter83/strip_SunlitCoast_close_lod0.png)

### C. Sunlit Alpine Frozen Peaks & Snowy Grove (`SunlitAlpine close`, `LOD 0` & `LOD 2`)
![SunlitAlpine close LOD 0](benchmarks/iter83/strip_SunlitAlpine_close_lod0.png)
![SunlitAlpine close LOD 2](benchmarks/iter83/strip_SunlitAlpine_close_lod2.png)

---

## 1b. Historical Baseline (Iteration 81 — Legacy Spawn Patches)

### A. Coastal Bay + Beach + Terraced Hills (`CoastBay dist`, `LOD 0`)
![CoastBay dist LOD 0](benchmarks/iter81/strip_CoastBay_dist_lod0.png)

### B. Meadow + Clutter + Rolling Hills (`ForestVillage close`, `LOD 0`)
![ForestVillage close LOD 0](benchmarks/iter81/strip_ForestVillage_close_lod0.png)

### C. Dense Birch + Oak Forest Hillside (`MountainSnow close`, `LOD 0` & `LOD 1`)
![MountainSnow close LOD 0](benchmarks/iter81/strip_MountainSnow_close_lod0.png)
![MountainSnow close LOD 1](benchmarks/iter81/strip_MountainSnow_close_lod1.png)

---

## 2. Still-Camera Temporal Flicker Heatmaps (Before vs After Anti-Shimmer Fix)

Color scale (`max - min` over locked still-camera frames): **Black** `<= 2/255` (rock-solid) · **Blue/Cyan** `3–8/255` · **Yellow/Orange** `9–20/255` · **Red/Magenta** `> 20/255`.

### `Zoom1kmRidge` (`1km+` Telephoto Ridge — Horizon Flicker `52.12% -> 13.24%`!)
**Before (Iter 72 Baseline — `Horizon = 52.12%`, `Severe = 5.02%`):**
![Zoom1kmRidge Before](benchmarks/iter74_flicker/before/strip_flicker_Zoom1kmRidge.png)

**After (Iter 80 — 16× Anisotropic `textureGrad`, FOV-Scaled LOD, Solid `Y<=255` Peaks — `Horizon = 13.24%`, `Severe = 1.86%`):**
![Zoom1kmRidge After](benchmarks/iter80/strip_flicker_Zoom1kmRidge.png)

### `Horizon1km` (`1km+` Panorama — Flicker `20.22% -> 8.01%`, Severe `3.25% -> 1.20%`)
**Before:**
![Horizon1km Before](benchmarks/iter74_flicker/before/strip_flicker_Horizon1km.png)

**After:**
![Horizon1km After](benchmarks/iter80/strip_flicker_Horizon1km.png)

---

## 3. Full 1,048,576-Block (`65,536` Chunks) Horizon Panoramas (`172–174 FPS`)

### Before vs After Fixing Forest Brick Lanes, Village Waffle Grid, Snowline & 9-Biome Tints
**Before (Iter 76 — straight brick-border forest lanes, empty village waffle, white tabletop mountains):**
![Horizon Before](benchmarks/iter76/bench_5_horizon_500m.png)

**After (Iter 77+ — zero forest lanes, full 3D village houses, rocky Stony Peaks, 9-biome grass/foliage tints, `172 FPS`):**
![Horizon After](benchmarks/iter77/bench_5_horizon_500m.png)

### Telephoto Mountain Ridge (`LOD 1`, `174 FPS`, Photon v1.4 ON)
![Telephoto Mountain LOD 1](benchmarks/iter77/bench_7_zoom_mountain_lod1.png)

---

## Full Scientific Experiment Log
See [EXPERIMENTS.md](EXPERIMENTS.md) for every hypothesis, Keep/Revert decision, per-block `dRGB` / shadow-vs-sunlit telemetry, and speed guardrail from Iteration 58 through Iteration 81+.
