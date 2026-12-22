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
