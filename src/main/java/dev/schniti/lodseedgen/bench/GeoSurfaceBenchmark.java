package dev.schniti.lodseedgen.bench;

import dev.schniti.lodseedgen.LodSeedGenClient;
import dev.schniti.lodseedgen.worldgen.NoiseRouterGlslCompiler;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.Arrays;

/**
 * Fast 3D Chunk Surface Geometry Benchmark (-PgeoBench=true).
 * Compares REAL LevelChunk surface heights against:
 *   1. Minecraft's own live ChunkGenerator.getBaseHeight(OCEAN_FLOOR_WG)
 *   2. Live router.finalDensity() 3D zero-crossing
 *   3. Our GPU-compiled caveFreeFinalDensity surface height
 *
 * Reports: Height MAE, RMSE, 3D Column IoU, 1D Height EMD, Slope MAE, and Pearson r
 * across both saved spawn-area patches AND a freshly generated unvisited chunk!
 */
public final class GeoSurfaceBenchmark {
    private GeoSurfaceBenchmark() {}

    public static void runAll(ServerLevel level) {
        LodSeedGenClient.LOGGER.info("======================================================================");
        LodSeedGenClient.LOGGER.info("[GeoBench3D] Starting 3D Chunk Surface Geometry Audit (MAE / RMSE / IoU / EMD / r)");
        LodSeedGenClient.LOGGER.info("======================================================================");

        // Probe exact 1D density column at TectonicMountain center (3096, 1552) to pinpoint the 13.75-blk difference!
        var gen = level.getChunkSource().getGenerator();
        var rs = level.getChunkSource().randomState();
        var fd = rs.router().finalDensity();
        int px = 3096, pz = 1552;
        int bh = gen.getBaseHeight(px, pz, Heightmap.Types.OCEAN_FLOOR_WG, level, rs) - 1;
        int ck = level.getChunk(px >> 4, pz >> 4).getHeight(Heightmap.Types.OCEAN_FLOOR_WG, px & 15, pz & 15) - 1;
        LodSeedGenClient.LOGGER.info("[GeoProbe] ({},{}) chunkY={} getBaseHeightY={} evalContZero={}",
                px, pz, ck, bh, String.format("%.2f", NoiseRouterGlslCompiler.evalContinuousZero(fd, px, pz)));
        if (gen instanceof net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator nbcg) {
            for (int y = 232; y >= 152; y -= 8) {
                var ctx = new DensityFunction.SinglePointContext(px, y, pz);
                double rawD = fd.compute(ctx);
                double interpD = nbcg.getInterpolatedNoiseValue(rs, ctx);
                LodSeedGenClient.LOGGER.info("[GeoProbe]   y={} | rawFinalDens={} | NoiseChunk.interpDens={}",
                        y, String.format("%+.4f", rawD), String.format("%+.4f", interpD));
            }
        }

        // Scout 3 sunlit, east-facing (+X -> -X), 100%-unobstructed live Tectonic 3.0.28 patches!
        scoutSunlitTectonicPatches(level);

        // Audit the current clinical patches!
        for (var patch : SemanticBenchmarkHarness.PATCHES) {
            auditPatch(level, patch.name() + " (live)", patch.minX(), patch.maxX(), patch.minZ(), patch.maxZ());
        }

        LodSeedGenClient.LOGGER.info("[GeoBench3D] GEO_BENCHMARK_COMPLETE");
    }

    private static void scoutSunlitTectonicPatches(ServerLevel level) {
        var gen = level.getChunkSource().getGenerator();
        var rs = level.getChunkSource().randomState();

        String bestMeadow = null; double bestMeadowScore = -1e9;
        String bestCoast  = null; double bestCoastScore  = -1e9;
        String bestAlpine = null; double bestAlpineScore = -1e9;

        for (int bz = -1536; bz <= 1536; bz += 256) {
            for (int bx = -1024; bx <= 3584; bx += 256) {
                int hMin = 999, hMax = -999, land = 0, sea = 0;
                double hSum = 0, westSum = 0, eastSum = 0;
                int wCnt = 0, eCnt = 0, tot = 0;
                for (int dz = 0; dz <= 32; dz += 16) {
                    for (int dx = 0; dx <= 48; dx += 16) {
                        int h = gen.getBaseHeight(bx + dx, bz + dz, Heightmap.Types.OCEAN_FLOOR_WG, level, rs) - 1;
                        if (h < hMin) hMin = h;
                        if (h > hMax) hMax = h;
                        if (h > 63) land++; else sea++;
                        hSum += h; tot++;
                        if (dx == 0) { westSum += h; wCnt++; }
                        if (dx == 48) { eastSum += h; eCnt++; }
                    }
                }
                double hAvg = hSum / tot;
                double westAvg = westSum / wCnt;
                double eastAvg = eastSum / eCnt;
                double eastFacingSlope = westAvg - eastAvg; // Positive = faces EAST (+X, sunlit at /time set 4000!)
                if (eastFacingSlope < 6.0) continue;

                double cx = bx + 24.0, cz = bz + 16.0;
                double closeCamX = cx + 72.0, closeCamZ = cz + 18.0;
                double closeCamY = Math.max(hMax + 14.0, hAvg + 42.0);
                double distCamX  = cx + 152.0, distCamZ  = cz + 38.0;
                double distCamY  = Math.max(hMax + 28.0, hAvg + 74.0);

                // Verify 100% open foreground corridor between patch East edge and distCam!
                int fgMax = -999;
                for (int s = 1; s <= 5; s++) {
                    double t = s / 5.0;
                    int sx = (int) Math.round((bx + 52) + t * (distCamX + 16 - (bx + 52)));
                    int sz = (int) Math.round(cz + t * (distCamZ - cz));
                    int fh = gen.getBaseHeight(sx, sz, Heightmap.Types.OCEAN_FLOOR_WG, level, rs) - 1;
                    if (fh > fgMax) fgMax = fh;
                }
                // Foreground must be well below the camera AND not taller than the East base of the slope
                if (fgMax > closeCamY - 32.0) continue;
                if (fgMax > eastAvg + 10.0) continue;

                // Pure noise biome lookup — ZERO chunk generation!
                String biome = gen.getBiomeSource().getNoiseBiome(((int) cx) >> 2, Math.max(16, ((int) hAvg) >> 2), ((int) cz) >> 2, rs.sampler())
                        .unwrapKey().map(k -> k.identifier().getPath()).orElse("unknown");
                if (biome.contains("jungle") || biome.contains("mangrove")) continue; // avoid canopy walls blocking sightline

                float cYaw = (float) Math.toDegrees(Math.atan2(-(cx - closeCamX), cz - closeCamZ));
                float cPitch = (float) Math.toDegrees(Math.atan2(-(hAvg - closeCamY), Math.hypot(cx - closeCamX, cz - closeCamZ)));
                float dYaw = (float) Math.toDegrees(Math.atan2(-(cx - distCamX), cz - distCamZ));
                float dPitch = (float) Math.toDegrees(Math.atan2(-(hAvg - distCamY), Math.hypot(cx - distCamX, cz - distCamZ)));

                String spec = String.format(java.util.Locale.US,
                        "biome=%s [%d..%d, %d..%d] h=[%d..%d] avg=%.0f W=%.0f E=%.0f fgMax=%d | close(%.1f,%.1f,%.1f yaw=%.1f pitch=%.1f) dist(%.1f,%.1f,%.1f yaw=%.1f pitch=%.1f)",
                        biome, bx, bx + 48, bz, bz + 32, hMin, hMax, hAvg, westAvg, eastAvg, fgMax,
                        closeCamX, closeCamY, closeCamZ, cYaw, cPitch,
                        distCamX, distCamY, distCamZ, dYaw, dPitch);

                // 1. Sunlit Meadow / Hills (open grass/forest slope, gentle-to-moderate relief, low open East valley)
                if (hMin >= 64 && hMax <= 120 && eastFacingSlope >= 10.0 && (biome.contains("plains") || biome.contains("meadow") || biome.contains("forest") || biome.contains("savanna") || biome.contains("birch") || biome.contains("taiga"))) {
                    double sc = eastFacingSlope * 2.0 + (hMax - hMin) - Math.max(0, fgMax - 68) * 1.5;
                    if (sc > bestMeadowScore) { bestMeadowScore = sc; bestMeadow = spec; }
                }
                // 2. Sunlit Beach / Ocean Coast (sunlit East-facing shore dropping into open ocean fgMax <= 62!)
                if (land >= 4 && sea >= 4 && fgMax <= 62 && eastFacingSlope >= 10.0) {
                    double sc = eastFacingSlope * 2.0 + (hMax - hMin) + (biome.contains("beach") ? 20.0 : 0.0);
                    if (sc > bestCoastScore) { bestCoastScore = sc; bestCoast = spec; }
                }
                // 3. Sunlit Alpine Mountain Face (tall peak >= 145m, dramatic East-facing cliff/slope, low open valley!)
                if (hMax >= 145 && eastFacingSlope >= 28.0 && fgMax <= hAvg - 25.0) {
                    double sc = eastFacingSlope * 2.5 + (hMax - 140) * 1.2 - Math.max(0, fgMax - 80);
                    if (sc > bestAlpineScore) { bestAlpineScore = sc; bestAlpine = spec; }
                }
            }
        }
        LodSeedGenClient.LOGGER.info("[GeoBench3D] SUNLIT_SCOUT Meadow: {}", bestMeadow);
        LodSeedGenClient.LOGGER.info("[GeoBench3D] SUNLIT_SCOUT Coast:  {}", bestCoast);
        LodSeedGenClient.LOGGER.info("[GeoBench3D] SUNLIT_SCOUT Alpine: {}", bestAlpine);
    }

    private static void scoutTectonicPatches(ServerLevel level) {
        var gen = level.getChunkSource().getGenerator();
        var rs = level.getChunkSource().randomState();
        int bestMtnX = 6144, bestMtnZ = -2048, bestMtnSpan = 0, bestMtnMax = 0;
        int bestCoastX = 4096, bestCoastZ = 4096, bestCoastScore = 0;
        int bestHillX = 4096, bestHillZ = 4096, bestHillSpan = 0;
        for (int gz = -6; gz <= 6; gz++) {
            for (int gx = 0; gx <= 12; gx++) {
                int bx = 3072 + gx * 256;
                int bz = gz * 256;
                int hMin = 999, hMax = -999, land = 0, sea = 0;
                for (int dz = 0; dz < 32; dz += 8) {
                    for (int dx = 0; dx < 48; dx += 8) {
                        int h = gen.getBaseHeight(bx + dx, bz + dz, Heightmap.Types.OCEAN_FLOOR_WG, level, rs) - 1;
                        if (h < hMin) hMin = h;
                        if (h > hMax) hMax = h;
                        if (h > 63) land++; else sea++;
                    }
                }
                int span = hMax - hMin;
                if (hMax >= 115 && span > bestMtnSpan) {
                    bestMtnSpan = span; bestMtnMax = hMax; bestMtnX = bx; bestMtnZ = bz;
                }
                if (land >= 6 && sea >= 6 && span > bestCoastScore) {
                    bestCoastScore = span; bestCoastX = bx; bestCoastZ = bz;
                }
                if (hMin >= 64 && hMax <= 105 && span > bestHillSpan) {
                    bestHillSpan = span; bestHillX = bx; bestHillZ = bz;
                }
            }
        }
        LodSeedGenClient.LOGGER.info("[GeoBench3D] SCOUT TectonicMountain: ({},{}) maxY={} span={}", bestMtnX, bestMtnZ, bestMtnMax, bestMtnSpan);
        LodSeedGenClient.LOGGER.info("[GeoBench3D] SCOUT TectonicCoast:    ({},{}) span={}", bestCoastX, bestCoastZ, bestCoastScore);
        LodSeedGenClient.LOGGER.info("[GeoBench3D] SCOUT TectonicHills:    ({},{}) span={}", bestHillX, bestHillZ, bestHillSpan);
    }

    private static void auditPatch(ServerLevel level, String label, int minX, int maxX, int minZ, int maxZ) {
        var gen = level.getChunkSource().getGenerator();
        var rs = level.getChunkSource().randomState();
        var finalDens = rs.router().finalDensity();

        int w = maxX - minX;
        int d = maxZ - minZ;
        int n = w * d;
        double[] realY = new double[n];
        double[] realWgY = new double[n];
        double[] mcGenY = new double[n];
        double[] fdY = new double[n];
        double[] gpuY = new double[n];

        for (int cz = minZ >> 4; cz < (maxZ >> 4); cz++) {
            for (int cx = minX >> 4; cx < (maxX >> 4); cx++) {
                var chunk = level.getChunk(cx, cz);
                for (int lz = 0; lz < 16; lz++) {
                    int wz = (cz << 4) + lz;
                    if (wz < minZ || wz >= maxZ) continue;
                    for (int lx = 0; lx < 16; lx++) {
                        int wx = (cx << 4) + lx;
                        if (wx < minX || wx >= maxX) continue;
                        int idx = (wz - minZ) * w + (wx - minX);
                        realY[idx] = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR, lx, lz) - 1.0;
                        realWgY[idx] = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, lx, lz) - 1.0;
                        mcGenY[idx] = gen.getBaseHeight(wx, wz, Heightmap.Types.OCEAN_FLOOR_WG, level, rs) - 1.0;
                        // Sample 3D densities on 4x4 grid to keep benchmark < 5s, exact on every 4th col
                        if (((wx - minX) & 3) == 0 && ((wz - minZ) & 3) == 0) {
                            fdY[idx] = NoiseRouterGlslCompiler.evalContinuousZero(finalDens, wx, wz);
                            gpuY[idx] = NoiseRouterGlslCompiler.evalGpuMatchedSurfaceY(wx, wz);
                        }
                    }
                }
            }
        }
        // Bilinearly fill non-4x4 cols for fdY & gpuY (mirrors GPU 9x9 NoiseChunk cell grid)
        fillBilinear4(fdY, w, d);
        fillBilinear4(gpuY, w, d);

        LodSeedGenClient.LOGGER.info("[GeoBench3D] --- {} ({}x{} = {} cols, OCEAN_FLOOR [{}..{}], OCEAN_FLOOR_WG [{}..{}], mcGenY [{}..{}]) ---",
                label, w, d, n,
                String.format("%.0f", min(realY)), String.format("%.0f", max(realY)),
                String.format("%.0f", min(realWgY)), String.format("%.0f", max(realWgY)),
                String.format("%.0f", min(mcGenY)), String.format("%.0f", max(mcGenY)));
        logStats("MC_LiveGen  vs Chunk_WG  ", realWgY, mcGenY, w, d);
        logStats("GPU_Exact3D vs Chunk_WG  ", realWgY, gpuY, w, d);
        logStats("CPU_FinalD  vs Chunk_WG  ", realWgY, fdY, w, d);
        logStats("GPU_Exact3D vs MC_LiveGen", mcGenY, gpuY, w, d);
    }

    private static void fillBilinear4(double[] arr, int w, int d) {
        for (int z = 0; z < d; z++) {
            int z0 = (z & ~3);
            int z1 = Math.min(z0 + 4, (d - 1) & ~3);
            double fz = (z1 > z0) ? (double) (z - z0) / (z1 - z0) : 0.0;
            for (int x = 0; x < w; x++) {
                if ((x & 3) == 0 && (z & 3) == 0) continue;
                int x0 = (x & ~3);
                int x1 = Math.min(x0 + 4, (w - 1) & ~3);
                double fx = (x1 > x0) ? (double) (x - x0) / (x1 - x0) : 0.0;
                double v00 = arr[z0 * w + x0], v10 = arr[z0 * w + x1];
                double v01 = arr[z1 * w + x0], v11 = arr[z1 * w + x1];
                double top = v00 + fx * (v10 - v00);
                double bot = v01 + fx * (v11 - v01);
                arr[z * w + x] = top + fz * (bot - top);
            }
        }
    }

    private static void logStats(String name, double[] ref, double[] pred, int w, int d) {
        int n = ref.length;
        double sumAbs = 0, sumSq = 0, sumRef = 0, sumPred = 0;
        double interVol = 0, unionVol = 0;
        double baseY = Math.min(min(ref), min(pred)) - 4.0;
        for (int i = 0; i < n; i++) {
            double err = pred[i] - ref[i];
            sumAbs += Math.abs(err);
            sumSq += err * err;
            sumRef += ref[i];
            sumPred += pred[i];
            double hR = Math.max(0.0, ref[i] - baseY);
            double hP = Math.max(0.0, pred[i] - baseY);
            interVol += Math.min(hR, hP);
            unionVol += Math.max(hR, hP);
        }
        double mae = sumAbs / n;
        double rmse = Math.sqrt(sumSq / n);
        double meanR = sumRef / n, meanP = sumPred / n;
        double cov = 0, varR = 0, varP = 0;
        for (int i = 0; i < n; i++) {
            double dr = ref[i] - meanR, dp = pred[i] - meanP;
            cov += dr * dp; varR += dr * dr; varP += dp * dp;
        }
        double corr = (varR > 1e-6 && varP > 1e-6) ? (cov / Math.sqrt(varR * varP)) : 0.0;
        double iou = (unionVol > 1e-6) ? (100.0 * interVol / unionVol) : 100.0;

        // 1D Wasserstein / Earth Mover's Distance (EMD) between sorted height distributions
        double[] sRef = Arrays.copyOf(ref, n);
        double[] sPred = Arrays.copyOf(pred, n);
        Arrays.sort(sRef);
        Arrays.sort(sPred);
        double emd = 0.0;
        for (int i = 0; i < n; i++) emd += Math.abs(sRef[i] - sPred[i]);
        emd /= n;

        // Surface slope MAE
        double slopeSum = 0.0;
        int slopeCnt = 0;
        for (int z = 0; z < d - 1; z++) {
            for (int x = 0; x < w - 1; x++) {
                int i = z * w + x;
                double sRx = ref[i + 1] - ref[i], sRz = ref[i + w] - ref[i];
                double sPx = pred[i + 1] - pred[i], sPz = pred[i + w] - pred[i];
                slopeSum += Math.hypot(sPx - sRx, sPz - sRz);
                slopeCnt++;
            }
        }
        double slopeMae = slopeSum / Math.max(1, slopeCnt);

        LodSeedGenClient.LOGGER.info(
                "[GeoBench3D]   {} | MAE={} blk | RMSE={} blk | 3D_IoU={}% | EMD={} blk | SlopeMAE={} | Pearson_r={}",
                name,
                String.format("%.2f", mae),
                String.format("%.2f", rmse),
                String.format("%.1f", iou),
                String.format("%.2f", emd),
                String.format("%.2f", slopeMae),
                String.format("%.3f", corr));
    }

    private static double min(double[] a) {
        double m = Double.POSITIVE_INFINITY;
        for (double v : a) if (v < m) m = v;
        return m;
    }

    private static double max(double[] a) {
        double m = Double.NEGATIVE_INFINITY;
        for (double v : a) if (v > m) m = v;
        return m;
    }
}
