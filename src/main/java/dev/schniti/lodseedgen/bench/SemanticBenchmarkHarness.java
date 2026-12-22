package dev.schniti.lodseedgen.bench;

import dev.schniti.lodseedgen.LodSeedGenClient;
import dev.schniti.lodseedgen.worldgen.NoiseRouterGlslCompiler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import org.joml.Matrix4f;
import org.joml.Vector4f;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Clinical Semantic Negative-Image & FLIP-Inspired Edge+Color Verification Harness (-PsemanticBench=true).
 *
 * Projects every real LevelChunk visible surface block inside an isolated 4-6 chunk patch into screen space
 * using the exact locked camera View-Projection matrix, then compares the Real Ground Truth render against
 * LOD 0 / 1 / 2 / 3 renders to produce:
 *   1. Color-Coded Semantic Negative Image (neg_<patch>_<mode>_lod<L>.png):
 *        - BLACK  (#000000): Match within perceptual tolerance
 *        - RED    (#FF2020): Terrain Geometry / Elevation loss (|realY - lodY| >= 1.5)
 *        - GREEN  (#00FF40): Trees & Canopy loss (logs, leaves)
 *        - LIME   (#D8FF00): Surface Clutter & Flora loss (tall grass, ferns, flowers, pumpkins, snow layers)
 *        - MAGENTA(#FF00FF): Structures & Buildings loss (planks, cobble, roofs, fences, torches, paths)
 *        - CYAN   (#00E5FF): Water / Ice / Seabed / Kelp loss
 *        - ORANGE (#FF8800): Material / Texture / Shading mismatch (right geometry & class, wrong albedo/light)
 *   2. 3-Panel Diagnostic Strip (strip_<patch>_<mode>_lod<L>.png): [ Real | LOD | Semantic Negative ]
 *   3. Structured FLIP-inspired Edge+Color score + Pixel MAE + exact Per-Class Loss %.
 */
public final class SemanticBenchmarkHarness {
    public static final int CLS_SKY     = 0;
    public static final int CLS_GEO     = 1;
    public static final int CLS_TREE    = 2;
    public static final int CLS_CLUTTER = 3;
    public static final int CLS_STRUCT  = 4;
    public static final int CLS_WATER   = 5;
    public static final int CLS_SHADE   = 6;

    private static final int COL_MATCH   = 0xFF000000;
    private static final int COL_GEO     = 0xFFFF2020; // Red
    private static final int COL_TREE    = 0xFF00FF40; // Bright Green
    private static final int COL_CLUTTER = 0xFFD8FF00; // Lime Yellow
    private static final int COL_STRUCT  = 0xFFFF00FF; // Magenta
    private static final int COL_WATER   = 0xFF00E5FF; // Cyan
    private static final int COL_SHADE   = 0xFFFF8800; // Orange

    public record PatchSpec(
            String name,
            int minX, int maxX, int minZ, int maxZ,
            double closeCamX, double closeCamY, double closeCamZ, float closeYaw, float closePitch, float closeFov,
            double distCamX, double distCamY, double distCamZ, float distYaw, float distPitch, float distFov
    ) {}

    public static final PatchSpec[] PATCHES = new PatchSpec[] {
            // 100% live Tectonic 3.0.28 SUNLIT EAST-FACING (+X -> -X) patches!
            // At /time set 4000, sun is in the EAST (+X), so cameras sit on the sunlit +X side over open valley/ocean
            // looking WEST (yaw = +104 deg) at the brightly sunlit East face with ZERO foreground hills or trees!
            // Patch 1: Sunlit Forest Hills (biome=forest, h=[69..103], W=103 -> E=69, open valley fgMax=71)
            new PatchSpec("SunlitForest", 1024, 1072, 0, 32,
                    1120.0, 126.0, 34.0, 104.0f, 29.5f, 55.0f,
                    1200.0, 158.0, 54.0, 104.0f, 25.3f, 30.0f),
            // Patch 2: Sunlit Ocean Coast (biome=stony_shore, h=[47..93], W=86 -> E=47, 100% open ocean fgMax=54)
            new PatchSpec("SunlitCoast", 1792, 1840, -512, -480,
                    1888.0, 113.6, -478.0, 104.0f, 29.5f, 55.0f,
                    1968.0, 145.6, -458.0, 104.0f, 25.3f, 30.0f),
            // Patch 3: Sunlit Alpine Grove Peak (biome=grove, h=[168..209], W=203 -> E=174, open valley fgMax=160)
            new PatchSpec("SunlitAlpine", 3328, 3376, 1536, 1568,
                    3424.0, 234.0, 1570.0, 104.0f, 29.5f, 55.0f,
                    3504.0, 266.0, 1590.0, 104.0f, 25.3f, 30.0f)
    };

    private SemanticBenchmarkHarness() {}

    /** Classifies any vanilla or modded Minecraft BlockState into one of our 5 ground-truth semantic classes. */
    public static int classifyBlock(BlockState state) {
        if (state == null || state.isAir()) return CLS_SKY;
        String id = state.getBlock().toString().toLowerCase();
        if (id.contains("water") || id.contains("ice") || id.contains("kelp") || id.contains("seagrass") || id.contains("bubble")) {
            return CLS_WATER;
        }
        if (id.contains("leaves") || id.contains("log") || id.contains("wood") && !id.contains("planks") && !id.contains("stairs") && !id.contains("slab") && !id.contains("fence")) {
            return CLS_TREE;
        }
        if (id.contains("planks") || id.contains("cobblestone") || id.contains("bricks") || id.contains("stairs")
                || id.contains("slab") || id.contains("fence") || id.contains("door") || id.contains("glass")
                || id.contains("torch") || id.contains("lantern") || id.contains("hay") || id.contains("dirt_path")
                || id.contains("wall") || id.contains("chest") || id.contains("bed") || id.contains("wool")
                || id.contains("crafting") || id.contains("furnace") || id.contains("farmland") || id.contains("wheat")
                || id.contains("carrots") || id.contains("potatoes") || id.contains("composter")) {
            return CLS_STRUCT;
        }
        if (id.contains("short_grass") || id.contains("tall_grass") || id.contains("fern") || id.contains("flower")
                || id.contains("poppy") || id.contains("dandelion") || id.contains("daisy") || id.contains("tulip")
                || id.contains("cornflower") || id.contains("bluet") || id.contains("allium") || id.contains("orchid")
                || id.contains("lily") || id.contains("rose") || id.contains("lilac") || id.contains("peony")
                || id.contains("bush") || id.contains("pumpkin") || id.contains("melon") || id.contains("vine")
                || id.contains("sugar_cane") || id.contains("mushroom") || id.contains("bamboo") || id.contains("leaf_litter")
                || id.contains("wildflowers") || id.contains("pink_petals") || id.equals("block{minecraft:snow}")) {
            return CLS_CLUTTER;
        }
        return CLS_GEO;
    }

    /**
     * Projects the real LevelChunk surface blocks inside patch [minX..maxX, minZ..maxZ] into screen space
     * and evaluates the LOD image against the Real Ground Truth image, generating:
     *   - neg_<patch>_<mode>_lod<L>.png (Color-Coded Semantic Negative Image)
     *   - strip_<patch>_<mode>_lod<L>.png (3-Panel [ Real | LOD | Negative ] Strip)
     *   - Structured console report with FLIP-inspired Edge+Color score, Pixel MAE, and LossByClass %.
     */
    public static void evaluateAndSave(
            ServerLevel level,
            PatchSpec patch,
            String mode,
            int lodLevel,
            double camX, double camY, double camZ,
            float yawDeg, float pitchDeg, float fovDeg,
            File realFile,
            File lodFile,
            Path outDir
    ) {
        try {
            if (!realFile.exists() || !lodFile.exists()) {
                LodSeedGenClient.LOGGER.warn("[ClinicalSemantic] Missing capture for {} {} lod={}", patch.name, mode, lodLevel);
                return;
            }
            Files.createDirectories(outDir);
            BufferedImage realImg = ImageIO.read(realFile);
            BufferedImage lodImg = ImageIO.read(lodFile);
            int w = realImg.getWidth();
            int h = realImg.getHeight();

            // 1. Build exact screen-space semantic class + block-ID + depth + height-error z-buffer from REAL LevelChunks!
            int[] semMap = new int[w * h];
            float[] zBuf = new float[w * h];
            boolean[] geoErrMap = new boolean[w * h];
            float[] heightErrMap = new float[w * h];
            String[] blockNameMap = new String[w * h];
            Arrays.fill(zBuf, Float.POSITIVE_INFINITY);

            int[] patchBounds = new int[] {w, -1, h, -1}; // [minSX, maxSX, minSY, maxSY]
            Matrix4f vp = buildViewProj(camX, camY, camZ, yawDeg, pitchDeg, fovDeg, (float) w / (float) h);
            projectRealChunksToScreen(level, patch, vp, w, h, semMap, zBuf, geoErrMap, heightErrMap, blockNameMap, patchBounds);

            // 2. Compute luminance arrays for 3x3 Sobel edge-feature detection (FLIP-inspired feature channel!)
            float[] realLum = new float[w * h];
            float[] lodLum = new float[w * h];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int rRgb = realImg.getRGB(x, y);
                    int lRgb = lodImg.getRGB(x, y);
                    realLum[y * w + x] = (0.2126f * ((rRgb >> 16) & 255) + 0.7152f * ((rRgb >> 8) & 255) + 0.0722f * (rRgb & 255)) / 255.0f;
                    lodLum[y * w + x]  = (0.2126f * ((lRgb >> 16) & 255) + 0.7152f * ((lRgb >> 8) & 255) + 0.0722f * (lRgb & 255)) / 255.0f;
                }
            }

            // Exact tight screen-space bounding box of the isolated 6-chunk patch (eliminates skyband & background hills!)
            int boxMinX = Math.max(0, patchBounds[0] - 10);
            int boxMaxX = Math.min(w - 1, patchBounds[1] + 10);
            int boxMinY = Math.max(0, patchBounds[2] - 18);
            int boxMaxY = Math.min(h - 1, patchBounds[3] + 10);

            BufferedImage negImg = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            BufferedImage heatImg = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            long totalPatchPx = 0;
            double sumMae = 0.0;
            double sumFlip = 0.0;
            long[] classErrCount = new long[7];

            // Per-Block-ID error attribution (with signed dR, dG, dB = LOD - Real!) + Shadow-vs-Sunlit + Depth-binned stats
            // st = [px, sumMae, sumHeightErr, severePx, sumDR, sumDG, sumDB]
            java.util.Map<String, double[]> blockStats = new java.util.HashMap<>();
            long[] depthPx = new long[5];
            double[] depthMaeSum = new double[5];
            double[] depthHeightErrSum = new double[5];
            long shadowPx = 0, sunlitPx = 0;
            double shadowMaeSum = 0.0, shadowBiasSum = 0.0;
            double sunlitMaeSum = 0.0, sunlitBiasSum = 0.0;

            for (int y = 0; y < h; y++) {
                // Sample sky reference on the EXACT same scanline y so vertical sky gradient NEVER falsely triggers lodDrawn!
                int skyRgb = lodImg.getRGB(Math.min(16, w - 1), y);
                int skyR = (skyRgb >> 16) & 255, skyG = (skyRgb >> 8) & 255, skyB = skyRgb & 255;
                for (int x = 0; x < w; x++) {
                    int idx = y * w + x;
                    int cls = semMap[idx];
                    // Strictly evaluate ONLY the real visible surface pixels of the 6-chunk patch (never occluded underground cliff sides!)
                    if (cls == CLS_SKY) {
                        negImg.setRGB(x, y, 0xFF0E1016);
                        heatImg.setRGB(x, y, 0xFF0A0C12);
                        continue;
                    }
                    int lRgb = lodImg.getRGB(x, y);
                    int lR = (lRgb >> 16) & 255, lG = (lRgb >> 8) & 255, lB = lRgb & 255;
                    totalPatchPx++;
                    int rRgb = realImg.getRGB(x, y);
                    int rR = (rRgb >> 16) & 255, rG = (rRgb >> 8) & 255, rB = rRgb & 255;

                    // Perceptual color error (weighted RGB approx of CIELAB delta-E, 0..1)
                    float dr = (rR - lR) / 255.0f;
                    float dg = (rG - lG) / 255.0f;
                    float db = (rB - lB) / 255.0f;
                    float colorErr = (float) Math.sqrt(0.30f * dr * dr + 0.59f * dg * dg + 0.11f * db * db);
                    double maePx = (Math.abs(rR - lR) + Math.abs(rG - lG) + Math.abs(rB - lB)) / 3.0;
                    sumMae += maePx;

                    // Continuous inaccuracy heatmap pixel (|Real - LOD| * 4 thermal scale)
                    heatImg.setRGB(x, y, mapThermalColor(maePx));

                    // Accumulate per-block-ID (including signed RGB bias LOD-Real), shadow-vs-sunlit, and depth-bin stats
                    float depth = zBuf[idx];
                    if (depth < Float.POSITIVE_INFINITY) {
                        double dLuma = (lodLum[idx] - realLum[idx]) * 255.0;
                        if (realLum[idx] < 0.25f) {
                            shadowPx++;
                            shadowMaeSum += maePx;
                            shadowBiasSum += dLuma;
                        } else {
                            sunlitPx++;
                            sunlitMaeSum += maePx;
                            sunlitBiasSum += dLuma;
                        }
                        int dBin = (depth < 64f) ? 0 : (depth < 128f ? 1 : (depth < 256f ? 2 : (depth < 512f ? 3 : 4)));
                        depthPx[dBin]++;
                        depthMaeSum[dBin] += maePx;
                        depthHeightErrSum[dBin] += heightErrMap[idx];
                        String bName = blockNameMap[idx];
                        if (bName != null) {
                            double[] st = blockStats.computeIfAbsent(bName, k -> new double[7]);
                            st[0] += 1.0;
                            st[1] += maePx;
                            st[2] += heightErrMap[idx];
                            if (maePx > 20.0) st[3] += 1.0;
                            st[4] += (lR - rR);
                            st[5] += (lG - rG);
                            st[6] += (lB - rB);
                        }
                    }

                    // Sobel 3x3 edge-feature difference (catches missing grass blades, tree leaves, roofs!)
                    float edgeDiff = 0.0f;
                    if (x > 0 && x < w - 1 && y > 0 && y < h - 1) {
                        float rEdge = sobelMag(realLum, w, x, y);
                        float lEdge = sobelMag(lodLum, w, x, y);
                        edgeDiff = Math.min(1.0f, Math.abs(rEdge - lEdge));
                    }
                    float flipPx = Math.min(1.0f, 0.65f * colorErr + 0.35f * edgeDiff);
                    sumFlip += flipPx;

                    // Perceptual match threshold (~0.065 FLIP / ~14/255)
                    if (flipPx < 0.065f) {
                        negImg.setRGB(x, y, COL_MATCH);
                    } else {
                        int errCls;
                        if (cls == CLS_TREE) errCls = CLS_TREE;
                        else if (cls == CLS_CLUTTER) errCls = CLS_CLUTTER;
                        else if (cls == CLS_STRUCT) errCls = CLS_STRUCT;
                        else if (cls == CLS_WATER) errCls = CLS_WATER;
                        else if (cls == CLS_SKY || geoErrMap[idx]) errCls = CLS_GEO;
                        else errCls = CLS_SHADE;

                        classErrCount[errCls]++;
                        int baseCol = switch (errCls) {
                            case CLS_GEO     -> COL_GEO;
                            case CLS_TREE    -> COL_TREE;
                            case CLS_CLUTTER -> COL_CLUTTER;
                            case CLS_STRUCT  -> COL_STRUCT;
                            case CLS_WATER   -> COL_WATER;
                            default          -> COL_SHADE;
                        };
                        // Modulate brightness by error severity so severe missing objects glow vividly
                        float intensity = Math.min(1.0f, 0.35f + flipPx * 2.2f);
                        int oR = Math.min(255, (int) (((baseCol >> 16) & 255) * intensity));
                        int oG = Math.min(255, (int) (((baseCol >> 8) & 255) * intensity));
                        int oB = Math.min(255, (int) ((baseCol & 255) * intensity));
                        negImg.setRGB(x, y, 0xFF000000 | (oR << 16) | (oG << 8) | oB);
                    }
                }
            }

            String tag = patch.name + "_" + mode + "_lod" + lodLevel;
            ImageIO.write(negImg, "png", outDir.resolve("neg_" + tag + ".png").toFile());
            ImageIO.write(heatImg, "png", outDir.resolve("heat_" + tag + ".png").toFile());

            // 3. Compose Tightly-Cropped 1:1 Zoomed 4-Panel Diagnostic Strip around the EXACT 6-chunk patch!
            // Cropping tightly around [boxMinX..boxMaxX, boxMinY..boxMaxY] makes every block, tree, and shadow 5-8x larger
            // and draws a crisp cyan mask outline on REAL so you immediately see the exact pixels compared!
            int pad = 28;
            int cropX0 = Math.max(0, boxMinX - pad);
            int cropY0 = Math.max(0, boxMinY - pad);
            int cropX1 = Math.min(w, boxMaxX + pad);
            int cropY1 = Math.min(h, boxMaxY + pad);
            int cropW = Math.max(64, cropX1 - cropX0);
            int cropH = Math.max(64, cropY1 - cropY0);

            // Overlay a crisp 1px cyan contour around the exact evaluated patch mask on BOTH REAL and LOD for 1:1 visual alignment!
            BufferedImage realMarked = new BufferedImage(cropW, cropH, BufferedImage.TYPE_INT_RGB);
            BufferedImage lodMarked  = new BufferedImage(cropW, cropH, BufferedImage.TYPE_INT_RGB);
            for (int cy = 0; cy < cropH; cy++) {
                int sy = cropY0 + cy;
                for (int cx = 0; cx < cropW; cx++) {
                    int sx = cropX0 + cx;
                    int idx = sy * w + sx;
                    boolean inside = semMap[idx] != CLS_SKY;
                    boolean edge = false;
                    if (inside && sx > 0 && sx < w - 1 && sy > 0 && sy < h - 1) {
                        edge = (semMap[idx - 1] == CLS_SKY || semMap[idx + 1] == CLS_SKY
                                || semMap[idx - w] == CLS_SKY || semMap[idx + w] == CLS_SKY);
                    }
                    realMarked.setRGB(cx, cy, edge ? 0xFF00F0FF : realImg.getRGB(sx, sy));
                    lodMarked.setRGB(cx, cy, edge ? 0xFF00F0FF : lodImg.getRGB(sx, sy));
                }
            }

            int pw = 420;
            int ph = Math.max(220, Math.min(480, (int) Math.round((double) cropH * pw / cropW)));
            int barH = 34;
            BufferedImage strip = new BufferedImage(pw * 4, ph + barH, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = strip.createGraphics();
            g.setColor(new Color(14, 16, 22));
            g.fillRect(0, 0, pw * 4, ph + barH);
            g.drawImage(realMarked, 0, barH, pw, ph, null);
            g.drawImage(lodMarked, pw, barH, pw, ph, null);
            g.drawImage(heatImg, pw * 2, barH, pw * 3, barH + ph, cropX0, cropY0, cropX1, cropY1, null);
            g.drawImage(negImg, pw * 3, barH, pw * 4, barH + ph, cropX0, cropY0, cropX1, cropY1, null);
            g.setFont(new Font("SansSerif", Font.BOLD, 12));
            g.setColor(Color.WHITE);
            g.drawString("REAL ZOOMED (" + patch.name + " " + mode + ")", 8, 22);
            g.drawString("LOD " + lodLevel + " RENDER (ZOOMED)", pw + 8, 22);
            double denom = Math.max(1.0, (double) totalPatchPx);
            double flipMean = sumFlip / denom;
            double maeMean = sumMae / denom;
            g.drawString(String.format("INACCURACY | MAE=%.1f/255 FLIP=%.3f", maeMean, flipMean), pw * 2 + 8, 22);
            String legend = String.format("SEM | Geo %.0f%% Tr %.0f%% Cl %.0f%% St %.0f%% Wt %.0f%% Sh %.0f%%",
                    100.0 * classErrCount[CLS_GEO] / denom,
                    100.0 * classErrCount[CLS_TREE] / denom,
                    100.0 * classErrCount[CLS_CLUTTER] / denom,
                    100.0 * classErrCount[CLS_STRUCT] / denom,
                    100.0 * classErrCount[CLS_WATER] / denom,
                    100.0 * classErrCount[CLS_SHADE] / denom);
            g.setFont(new Font("SansSerif", Font.BOLD, 10));
            g.drawString(legend, pw * 3 + 6, 21);
            g.dispose();
            ImageIO.write(strip, "png", outDir.resolve("strip_" + tag + ".png").toFile());

            // Log Top-6 Worst Offending Block IDs + Depth-Binned Error Breakdown!
            final double totalMaeForShare = sumMae;
            StringBuilder topBlocks = new StringBuilder();
            blockStats.entrySet().stream()
                    .sorted((a, b) -> Double.compare(b.getValue()[1], a.getValue()[1]))
                    .limit(6)
                    .forEach(e -> {
                        double[] st = e.getValue();
                        double cnt = Math.max(1.0, st[0]);
                        double sharePct = (totalMaeForShare > 0.0) ? (100.0 * st[1] / totalMaeForShare) : 0.0;
                        topBlocks.append(String.format("%s(sh=%.1f%%, mae=%.1f, dRGB=[%+.0f,%+.0f,%+.0f], dH=%.1fb) ",
                                e.getKey(), sharePct, st[1] / cnt, st[4] / cnt, st[5] / cnt, st[6] / cnt, st[2] / cnt));
                    });
            String[] depthLabels = {"0-64m", "64-128m", "128-256m", "256-512m", "512m+"};
            StringBuilder depthStr = new StringBuilder();
            for (int b = 0; b < 5; b++) {
                if (depthPx[b] > 0) {
                    depthStr.append(String.format("%s[mae=%.1f, dH=%.1fb, px=%d] ",
                            depthLabels[b], depthMaeSum[b] / depthPx[b], depthHeightErrSum[b] / depthPx[b], depthPx[b]));
                }
            }
            if (lodLevel == 0 || lodLevel == 1) {
                LodSeedGenClient.LOGGER.info(
                        "[InaccuracyTelemetry] {} {} lod={} | Shadow(mae={}, dL={}, px={}) Sunlit(mae={}, dL={}, px={}) | TopBlocks: {} | ByDepth: {}",
                        patch.name, mode, lodLevel,
                        String.format("%.1f", shadowMaeSum / Math.max(1L, shadowPx)),
                        String.format("%+.1f", shadowBiasSum / Math.max(1L, shadowPx)),
                        shadowPx,
                        String.format("%.1f", sunlitMaeSum / Math.max(1L, sunlitPx)),
                        String.format("%+.1f", sunlitBiasSum / Math.max(1L, sunlitPx)),
                        sunlitPx,
                        topBlocks.toString().trim(),
                        depthStr.toString().trim()
                );
            }

            LodSeedGenClient.LOGGER.info(
                    "[ClinicalSemantic] patch={} mode={} lod={} | FLIP_EdgeColor={} | PixelMAE={}/255 | LossByClass: Geo={}% Tree={}% Clutter={}% Struct={}% Water={}% Shade={}% (px={})",
                    patch.name, mode, lodLevel,
                    String.format("%.4f", flipMean),
                    String.format("%.2f", maeMean),
                    String.format("%.1f", 100.0 * classErrCount[CLS_GEO] / denom),
                    String.format("%.1f", 100.0 * classErrCount[CLS_TREE] / denom),
                    String.format("%.1f", 100.0 * classErrCount[CLS_CLUTTER] / denom),
                    String.format("%.1f", 100.0 * classErrCount[CLS_STRUCT] / denom),
                    String.format("%.1f", 100.0 * classErrCount[CLS_WATER] / denom),
                    String.format("%.1f", 100.0 * classErrCount[CLS_SHADE] / denom),
                    totalPatchPx
            );
        } catch (Throwable t) {
            LodSeedGenClient.LOGGER.warn("[ClinicalSemantic] Failed on {} {} lod={}: {}", patch.name, mode, lodLevel, t.getMessage());
        }
    }

    private static float sobelMag(float[] lum, int w, int x, int y) {
        int i = y * w + x;
        float gx = -lum[i - w - 1] + lum[i - w + 1] - 2f * lum[i - 1] + 2f * lum[i + 1] - lum[i + w - 1] + lum[i + w + 1];
        float gy = -lum[i - w - 1] - 2f * lum[i - w] - lum[i - w + 1] + lum[i + w - 1] + 2f * lum[i + w] + lum[i + w + 1];
        return (float) Math.sqrt(gx * gx + gy * gy) * 0.25f;
    }

    private static Matrix4f buildViewProj(double camX, double camY, double camZ, float yawDeg, float pitchDeg, float fovDeg, float aspect) {
        // Minecraft camera convention: yaw=0 faces +Z, yaw=-90 faces +X; pitch>0 looks down
        double yawRad = Math.toRadians(yawDeg);
        double pitchRad = Math.toRadians(pitchDeg);
        float fx = (float) (-Math.sin(yawRad) * Math.cos(pitchRad));
        float fy = (float) (-Math.sin(pitchRad));
        float fz = (float) (Math.cos(yawRad) * Math.cos(pitchRad));
        Matrix4f view = new Matrix4f().lookAt(
                (float) camX, (float) (camY + 1.62), (float) camZ,
                (float) camX + fx, (float) (camY + 1.62) + fy, (float) camZ + fz,
                0.0f, 1.0f, 0.0f
        );
        Matrix4f proj = new Matrix4f().perspective((float) Math.toRadians(fovDeg), aspect, 0.1f, 2048.0f);
        return proj.mul(view);
    }

    private static int mapThermalColor(double maePx) {
        double v = Math.min(1.0, (maePx * 4.0) / 255.0);
        if (v < 0.08) return 0xFF000000;
        if (v < 0.35) {
            float t = (float) ((v - 0.08) / 0.27);
            return (0xFF << 24) | ((int) (t * 20) << 16) | ((int) (90 + t * 165) << 8) | (int) (180 + t * 75);
        }
        if (v < 0.70) {
            float t = (float) ((v - 0.35) / 0.35);
            return (0xFF << 24) | ((int) (20 + t * 235) << 16) | 255 << 8 | (int) (255 * (1f - t));
        }
        float t = (float) ((v - 0.70) / 0.30);
        return (0xFF << 24) | (255 << 16) | ((int) (255 * (1f - t)) << 8) | (int) (t * 80);
    }

    private static String shortBlockName(BlockState bs) {
        String s = bs.getBlock().toString();
        int colon = s.indexOf(':');
        int end = s.indexOf('}');
        if (colon >= 0 && end > colon) {
            return s.substring(colon + 1, end);
        }
        return s;
    }

    private static void projectRealChunksToScreen(
            ServerLevel level, PatchSpec patch, Matrix4f vp, int w, int h,
            int[] semMap, float[] zBuf, boolean[] geoErrMap, float[] heightErrMap, String[] blockNameMap, int[] patchBounds
    ) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        Vector4f clip = new Vector4f();
        double[][] gpuYGrid = new double[patch.maxZ - patch.minZ][patch.maxX - patch.minX];
        int pw = patch.maxX - patch.minX, pd = patch.maxZ - patch.minZ;
        for (int dz = 0; dz < pd; dz += 4) {
            for (int dx = 0; dx < pw; dx += 4) {
                gpuYGrid[dz][dx] = NoiseRouterGlslCompiler.evalGpuMatchedSurfaceY(patch.minX + dx, patch.minZ + dz);
            }
        }
        for (int cz = patch.minZ >> 4; cz < (patch.maxZ >> 4); cz++) {
            for (int cx = patch.minX >> 4; cx < (patch.maxX >> 4); cx++) {
                var chunk = level.getChunk(cx, cz);
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        int wx = (cx << 4) + lx;
                        int wz = (cz << 4) + lz;
                        int floorY = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR, lx, lz);
                        int topY = Math.max(floorY, chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz));
                        double gpuY = gpuYGrid[(wz - patch.minZ) & ~3][(wx - patch.minX) & ~3];
                        float hErr = (float) Math.abs((floorY - 1.0) - gpuY);
                        boolean geoErr = hErr >= 1.5f;

                        int yStart = Math.max(0, floorY - 3);
                        int yEnd = Math.min(319, topY + 1);
                        for (int wy = yEnd; wy >= yStart; wy--) {
                            pos.set(wx, wy, wz);
                            BlockState bs = chunk.getBlockState(pos);
                            int cls = classifyBlock(bs);
                            if (cls == CLS_SKY) continue;
                            String bName = shortBlockName(bs);

                            clip.set(wx + 0.5f, wy + 0.5f, wz + 0.5f, 1.0f).mul(vp);
                            if (clip.w <= 0.1f) continue;
                            float ndcX = clip.x / clip.w;
                            float ndcY = clip.y / clip.w;
                            if (ndcX < -1.05f || ndcX > 1.05f || ndcY < -1.05f || ndcY > 1.05f) continue;
                            int sx = (int) ((ndcX * 0.5f + 0.5f) * w);
                            int sy = (int) ((0.5f - ndcY * 0.5f) * h);
                            // Splat size proportional to 1 / distance so 1x1x1 blocks cover their true screen footprint
                            int rad = Math.max(1, Math.min(10, (int) Math.ceil((h * 0.65f) / clip.w)));
                            int x0 = Math.max(0, sx - rad), x1 = Math.min(w - 1, sx + rad);
                            int y0 = Math.max(0, sy - rad), y1 = Math.min(h - 1, sy + rad);
                            if (x0 < patchBounds[0]) patchBounds[0] = x0;
                            if (x1 > patchBounds[1]) patchBounds[1] = x1;
                            if (y0 < patchBounds[2]) patchBounds[2] = y0;
                            if (y1 > patchBounds[3]) patchBounds[3] = y1;
                            for (int py = y0; py <= y1; py++) {
                                int row = py * w;
                                for (int px = x0; px <= x1; px++) {
                                    int idx = row + px;
                                    if (clip.w < zBuf[idx]) {
                                        zBuf[idx] = clip.w;
                                        semMap[idx] = cls;
                                        geoErrMap[idx] = geoErr;
                                        heightErrMap[idx] = hErr;
                                        blockNameMap[idx] = bName;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
