# Openite — Known Issues & Optimization Backlog

Tracked bugs and performance targets discovered during live playtesting (`v0.3.0-alpha`, Minecraft 26.2 + Fabric + Sodium 0.9.2 + Iris 1.11.4 + Photon v1.4 + Tectonic 3.0.28).

---

## Open Issues

### [ISSUE-001] Underground / Player-Edited Ghost LOD Blocks Overhead
- **Severity:** High (Visual / Gameplay)
- **Repro:** Excavate a hole (e.g., TNT blast) inside the active chunk radius, stand underground inside the crater, and look straight up.
- **Observed:** Ghost LOD terrain blocks remain visible directly overhead where terrain was destroyed.
- **Root Cause Hypothesis:** Inside `R_sim`, LOD bricks overlapping loaded/player-modified vanilla chunks are either not evicted cleanly when a `PLAYER_MODIFIED` delta occurs, or the `chunkHandoffMask` / depth-clip discard fails for sky-exposed caves looking upward through `dh_terrain`.
- **Planned Fix:** Enforce strict `R_sim` brick masking in `lod_cull.comp` / `lod_terrain.frag` for all loaded vanilla chunks (including vertical caves) and immediately invalidate/evict cached LOD bricks on block-break events.

### [ISSUE-002] Cutout Flora / Shrub Depth Punch-Through Against Background LODs
- **Severity:** Medium (Visual)
- **Repro:** Look through mid-distance transparent cutout vegetation (shrubs, short/tall grass at native mip transition) toward distant Openite LOD chunks.
- **Observed:** Cutout grass/shrubs exhibit a graphical glitch where occluded/invisible LOD grass blocks punch through behind the foliage.
- **Root Cause Hypothesis:** Alpha-cutout pixels (`alpha < threshold`) in Sodium's `cutout_mipped` pass either write partial depth or interact with `dh_depth` / `IrisDhPipelineBridge` reverse-Z depth testing when Photon composites `dh_terrain` behind translucent/cutout vanilla geometry.
- **Planned Fix:** Audit `IrisDhPipelineBridge` depth-test comparison against `depthtex1` vs `depthtex0` (solid vs cutout/translucent depth buffers) so `dh_terrain` never punches through cutout vanilla geometry.

### [ISSUE-003] Live Gameplay FPS During Active Generation (79 FPS → 120+ FPS Target)
- **Severity:** Medium (Performance)
- **Repro:** Fly around in survival/creative with Photon v1.4 volumetric clouds ON and active Stage 1–5 generation.
- **Observed:** ~79 FPS during live play + generation on RTX 4070 Laptop GPU (8 GB).
- **Target:** Steady **120+ FPS** even while actively generating and flying.
- **Planned Optimizations:**
  - Profile frame breakdown (Photon volumetric clouds + shadow pass vs. Sodium RD=12 vs. `IrisDhPipelineBridge` FBO/blit vs. Stage-5 upload).
  - Move `computePipeline.uploadCpuBrick()` onto a zero-stall persistent mapped staging ring (`GL_MAP_PERSISTENT_BIT`) instead of synchronous `glBufferSubData`.
  - Add an adaptive frame-time budget governor that dynamically throttles Stage-5 uploads and mip rebuilds whenever frame time exceeds `7.5 ms` (133 FPS target).
