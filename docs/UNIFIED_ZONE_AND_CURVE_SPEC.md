# Unified 4-Zone Nvidium+LOD Specification & Tunable LOD Curve

This document defines the exact user-facing architecture and UX contract for `nvidium-lod-seedgen`. The goal is to replace the fragmented 4-mod Voxy stack (Voxy + VoxyGen + Voxy SeedGen + external LOD dithering mod) with **one unified Nvidium-style engine** controlled by 4 transparent distance sliders and a single LOD Curve parameter.

---

## 1. The 4 Unified Distance Zones

Every chunk coordinate `(cx, cz)` at horizontal distance `d` (in chunks) from the player belongs to exactly one of four deterministic zones:

| Zone | Radius Range | Real MC Simulation? | Geometry Source | Rendered Detail |
| :--- | :--- | :--- | :--- | :--- |
| **Zone 1: Real MC** | `0 .. R_sim` (default `16–32c`) | Yes (entities, ticks, lighting, server chunks) | MC Server + Sodium `ChunkBuilder` | Full `1x1x1` (GPU Mesh Shader / Indirect) |
| **Zone 2: Nvidium Hybrid Ring** | `R_sim .. R_full` (default `32–96c`) | No (server unloads; GPU retains VRAM cache) | **Visited:** Retained `1x1x1` real chunk geometry.<br>**Unvisited:** Instant GPU `lod_terrain.comp` SeedGen (LOD 0/1) | `1x1x1` for visited chunks; instant SeedGen placeholder for unvisited chunks with **atomic iterative upgrade** when real chunks arrive |
| **Zone 3: LOD Transition Ring** | `R_full .. R_mid` (default `96–256c`) | No | Even previously visited real chunks downsample to LOD 1/2 to bound VRAM | LOD 1 (`2x2`) -> LOD 2 (`4x4`) with screen-space Bayer dithering |
| **Zone 4: GPU SeedGen Horizon** | `R_mid .. R_max` (default `256–2048c`) | No | Pure N-sized GPU Compute SeedGen (`lod_terrain.comp`) | LOD 2 (`4x4`) -> LOD 5 (`32x32`) following the user's LOD Curve |

---

## 2. Iterative Refinement (Fixing Nvidium's "1-Hour Wait" Problem)

Pure Nvidium renders 100+ chunks at 1x1x1 only *after* the CPU/server has generated and visited them. Joining a new world leaves empty void beyond `R_sim`.

In this engine:
1. On world join, `LodOctreeManager` immediately dispatches `lod_terrain.comp` for all unvisited bricks in **Zone 2, 3, and 4**. The entire 1,024–2,048 chunk horizon fills in seconds.
2. As the player explores (or optional low-priority background real-chunk generation runs within `R_full`), real Sodium chunk builds complete on the CPU.
3. The GPU slot manager atomically swaps the `1x1x1` real geometry in place of the SeedGen brick inside **Zone 2**—never leaving holes and never blocking the frame.

---

## 3. The Tunable "LOD Curve" Formula

Instead of exposing opaque per-level octree thresholds, expose **one intuitive curve control** (`lodCurveSharpness`, `k ∈ [0.6, 2.0]`, default `1.1`) plus `R_full` (`32..128` chunks) and `R_max` (`256..2048` chunks):

```glsl
// Distance d in chunks from camera
int computeTargetLod(float d, float rFull, float k) {
    if (d <= rFull) {
        return 0; // Full 1x1x1 Nvidium plateau
    }
    float rawLevel = k * log2(d / rFull) + 1.0;
    return clamp(int(floor(rawLevel)), 1, 5);
}
```

- **Higher `R_full` (e.g., `96c`):** Extends the razor-sharp Nvidium full-res plateau farther (recommended for 12 GB+ GPUs).
- **Lower `k` (e.g., `0.8`):** Flattens the curve so LOD 1 and LOD 2 stretch farther before dropping to LOD 3–5.
- **Higher `k` (e.g., `1.5`):** Aggressive VRAM/FPS saving curve for 8 GB GPUs or heavy Iris shaderpacks.

---

## 4. Built-In Screen-Space LOD Dithering (Zero Pop-In)

Eliminate harsh LOD boundary "popping" directly in `lod_mesh.frag` (Path A) and the Path B fragment shader using a **4x4 Bayer ordered dither matrix**:

1. Define a transition band width `W` (default `8` chunks, configurable `0..24` chunks) around every zone/LOD boundary `R_boundary`.
2. Compute normalized blend factor `alpha = clamp((d - (R_boundary - W * 0.5)) / W, 0.0, 1.0)`.
3. Sample `bayer4x4[int(gl_FragCoord.x) & 3][int(gl_FragCoord.y) & 3]`.
   - The **higher-detail** brick discards fragments where `alpha > threshold`.
   - The **lower-detail** brick renders underneath (or discards where `alpha <= threshold`) in the overlap band.
4. Result: smooth, stippled crossfade between `1x1x1` real chunks and LOD 1, and between every LOD step `L -> L+1`, with zero alpha-blending sorting cost.

---

## 5. Minimal User-Facing Config UI (5 Controls Total)

All settings live in one ModMenu / Sodium config tab with live visual feedback:
1. **Real Simulation Radius (`R_sim`):** Synced to vanilla Render Distance (e.g., `16–32` chunks).
2. **Full-Res Nvidium Plateau (`R_full`):** `32–128` chunks (auto-capped by detected VRAM preset).
3. **Total Horizon (`R_max`):** `256–2048` chunks.
4. **LOD Curve Sharpness (`k`):** `0.6` (Ultra Quality) to `1.8` (Performance) with a live mini-graph in the UI.
5. **LOD Dither Blend Width (`W`):** `0` (Off) to `24` chunks (default `8`).
