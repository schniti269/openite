# Autonomous R&D Experiment Log (`nvidium-lod-seedgen`)

Strict scientific discipline: **Hypothesis → Single Experiment → Measure (`ChunkLoss` + `ViewportLoss` + FPS + GPU Gen) → Keep or Revert → Git Commit & Push**.

---

## Baseline — Iteration 58 (Locked-Environment Multi-Biome Clinical Harness)
- **Setup:** Locked sun (`/time set 4000`, `doDaylightCycle=false`), locked clear sky (`/weather clear 100000`), HUD hidden, Photon clouds OFF, 3-biome `ChunkLoss` (`4,608` real `LevelChunk` columns across Coast, Forest, Mountain), Clinical 6-Chunk Isolated Void `ViewportLoss` (`~75m` Close & `~220m` Telephoto `FOV=30°`).
- **`ChunkLoss` (4,608 real cols):**
  - `PatchA_Coast` (1,536 cols): `MAE LOD0=4.11 / LOD1=4.17 / LOD2=3.99 blk` (`RMSE 5.75`), `SurfaceMat Match = 49.5%`
  - `PatchB_Forest` (1,536 cols): `MAE LOD0=4.76 / LOD1=4.75 / LOD2=4.78 blk` (`RMSE 5.18`), `SurfaceMat Match = 100.0%`
  - `PatchC_Mountain` (1,536 cols): `MAE LOD0=2.98 / LOD1=3.03 / LOD2=3.17 blk` (`RMSE 3.62`), `SurfaceMat Match = 100.0%`
  - **3-Biome Mean:** `Terrain MAE = 3.95 blk`, `SurfaceMat Match = 83.2%`
- **`ViewportLoss` (Clinical Island-Only Masked Pixel MAE `/255` & PSNR `dB`):**
  - Close (`~75m`): `LOD 0 = 36.23 / 255 (13.03 dB)` | `LOD 1 = 36.80 / 255 (12.99 dB)` | `LOD 2 = 33.09 / 255 (13.68 dB)`
  - Distance Telephoto (`~220m, FOV=30°`): `LOD 0 = 16.50 / 255 (17.24 dB)` | `LOD 1 = 17.39 / 255 (16.90 dB)` | `LOD 2 = 16.49 / 255 (17.04 dB)`
- **AST Discovery:** `router.finalDensity()` = `Ap2(ADD, Ap2(MIN, Mapped(SQUEEZE, MulOrAdd(MUL 0.64, sloped_cheese_with_slides)), caves), noodles)`.
- **Decision:** **KEEP** (Clean locked baseline established; zero uncontrolled lighting/weather drift).

---

## Iteration 59 — Extract Only `Mapped(SQUEEZE, ...)` Subtree from `router.finalDensity()`
- **Hypothesis:** Extracting only the `Mapped(SQUEEZE, MulOrAdd(MUL 0.64, ...))` child from `router.finalDensity()` gives cave-free `sloped_cheese` and reduces 3-biome `ChunkLoss` from `3.95 blk` to `< 1.0 blk`.
- **Measured Result:**
  - `PatchA_Coast`: `MAE 4.11 -> 5.45 blk`, `SurfaceMat 49.5% -> 39.8%` (**REGRESSED**)
  - `PatchB_Forest`: `MAE 4.76 -> 7.01 blk`, `SurfaceMat 100.0% -> 94.5%` (**REGRESSED**)
  - Clinical Dist MAE: `LOD 0: 16.50 -> 18.16`, `LOD 1: 17.39 -> 23.09`, `LOD 2: 16.49 -> 20.75` (**REGRESSED**)
- **Root Cause:** Tectonic 3.0.28 adds a positive terrain-lift term in the outer `Ap2(ADD, Ap2(MIN, SQUEEZE(...), caves), tectonic_lift)` — extracting only the `SQUEEZE` subtree dropped Tectonic's outer `ADD` lift (~7 blocks too low).
- **Decision:** **REVERTED** (`git checkout -- src/`). Next hypothesis (Iter 60): keep the full outer `Ap2(ADD, ...)` of `router.finalDensity()` and prune ONLY the cave argument of `Ap2(MIN, SQUEEZE(...), caves)`.

---

## Iteration 60 — Full `router.finalDensity()` with Cave Branch Pruned
- **Hypothesis:** Keeping the outer `Ap2(ADD, ...)` of `router.finalDensity()` while pruning only the cave child of `Ap2(MIN, SQUEEZE, caves)` will hit `< 1.0 blk` MAE across all 3 biomes.
- **Measured Result:**
  - `PatchA_Coast`: `MAE 5.45 blk` (`SurfaceMat 39.8%`) — identical regression to Iter 59!
  - `PatchB_Forest`: `MAE 7.01 blk` (`RMSE 7.29`, nearly constant 7-block offset!).
- **Root Cause Investigation:** Identical 7-block offset on `PatchB_Forest` even with outer `ADD` included indicates a systematic difference between `chunk.getHeight(OCEAN_FLOOR)` vs `gen.getBaseHeight(OCEAN_FLOOR_WG)` vs `finalDensity > 0.0` (e.g. Tectonic `NoiseChunk` cell-height / surface rule / `New World` saved chunks vs live router).
- **Decision:** **REVERTED** (`git checkout -- src/`). Next step: print exact 5-way diagnostic `(chunkFloor, getBaseHeight, rawFinalDensY, pslY, gpuSurfY)` on Patch A/B/C to isolate the exact 4–7 block source before making the next edit.


