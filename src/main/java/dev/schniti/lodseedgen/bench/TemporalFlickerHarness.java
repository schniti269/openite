package dev.schniti.lodseedgen.bench;

import dev.schniti.lodseedgen.LodSeedGenClient;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Temporal Stability & Flicker Visualizer (-PflickerBench=true).
 *
 * Captures N consecutive frames with a 100% STILL locked camera (locked sun, weather clear, HUD hidden,
 * clouds OFF) and computes per-pixel Temporal Range = max(frame[t]) - min(frame[t]) and Frame-to-Frame
 * Mean Absolute Difference across all frames.
 *
 * Outputs:
 *   1. Color-coded Flicker Heatmap (flicker_<scene>.png):
 *        - BLACK       (#000000): Rock-solid stable (range <= 2 / 255)
 *        - BLUE/CYAN   (#00A0FF): Mild shimmer / TAA / water ripples (3..8 / 255)
 *        - YELLOW/ORG  (#FFB000): Noticeable jitter / aliasing (9..20 / 255)
 *        - HOT RED/MAG (#FF0060): Severe flicker / Z-fighting (> 20 / 255)
 *   2. 2-Panel Diagnostic Strip (strip_flicker_<scene>.png): [ Reference Frame | Flicker Heatmap (8x amplified) ]
 *   3. Exact metrics: MeanRange, MeanStepDiff, FlickerPct(>8), SeverePct(>20), MaxRange, plus Upper/Horizon half vs Lower/Near half!
 */
public final class TemporalFlickerHarness {

    public record SceneSpec(
            String name,
            double camX, double camY, double camZ,
            float yaw, float pitch, float fov,
            int renderDistChunks
    ) {}

    public static final SceneSpec[] SCENES = new SceneSpec[] {
            // Scene 1: 1,000m+ Far Horizon Panorama (elevated overlooking forests, hills, water, distant mountains)
            new SceneSpec("Horizon1km", 10.0, 145.0, 10.0, -45.0f, 12.0f, 70.0f, 6),
            // Scene 2: Telephoto Zoom on 1,000m+ Distant Mountain & Forest Ridge (exposes sub-pixel shimmer at 1k+ blocks!)
            new SceneSpec("Zoom1kmRidge", 10.0, 155.0, 10.0, -118.0f, 8.0f, 30.0f, 6),
            // Scene 3: Ground-Level Meadow + Forest + Water Edge (checks near clutter/grass vs far LOD seam)
            new SceneSpec("NearToFarGround", 195.0, 96.0, -188.0, -120.0f, 10.0f, 70.0f, 6)
    };

    public static final int FRAMES_PER_SCENE = 8;

    private TemporalFlickerHarness() {}

    public static void evaluateAndSave(String sceneName, List<File> frameFiles, Path outDir) {
        try {
            if (frameFiles.size() < 2) {
                return;
            }
            Files.createDirectories(outDir);
            BufferedImage[] imgs = new BufferedImage[frameFiles.size()];
            for (int i = 0; i < frameFiles.size(); i++) {
                if (!frameFiles.get(i).exists()) {
                    LodSeedGenClient.LOGGER.warn("[TemporalFlicker] Missing frame {}", frameFiles.get(i).getName());
                    return;
                }
                imgs[i] = ImageIO.read(frameFiles.get(i));
            }
            int w = imgs[0].getWidth();
            int h = imgs[0].getHeight();
            int n = imgs.length;

            // Compute per-pixel temporal min, max, and consecutive frame step sum
            int[] minR = new int[w * h], maxR = new int[w * h];
            int[] minG = new int[w * h], maxG = new int[w * h];
            int[] minB = new int[w * h], maxB = new int[w * h];
            double[] stepSum = new double[w * h];
            for (int i = 0; i < w * h; i++) {
                minR[i] = minG[i] = minB[i] = 255;
            }

            int[] prevRgb = null;
            for (int f = 0; f < n; f++) {
                int[] rgb = imgs[f].getRGB(0, 0, w, h, null, 0, w);
                for (int i = 0; i < w * h; i++) {
                    int c = rgb[i];
                    int r = (c >> 16) & 0xFF;
                    int g = (c >> 8) & 0xFF;
                    int b = c & 0xFF;
                    if (r < minR[i]) minR[i] = r;
                    if (r > maxR[i]) maxR[i] = r;
                    if (g < minG[i]) minG[i] = g;
                    if (g > maxG[i]) maxG[i] = g;
                    if (b < minB[i]) minB[i] = b;
                    if (b > maxB[i]) maxB[i] = b;
                    if (prevRgb != null) {
                        int p = prevRgb[i];
                        double d = (Math.abs(r - ((p >> 16) & 0xFF))
                                + Math.abs(g - ((p >> 8) & 0xFF))
                                + Math.abs(b - (p & 0xFF))) / 3.0;
                        stepSum[i] += d;
                    }
                }
                prevRgb = rgb;
            }

            BufferedImage heatImg = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            double sumRange = 0.0;
            double sumStep = 0.0;
            double maxRange = 0.0;
            long mildPx = 0, flickerPx = 0, severePx = 0;
            long horizonFlickerPx = 0, horizonTotalPx = 0;
            long nearFlickerPx = 0, nearTotalPx = 0;
            int totalPx = w * h;

            // Ignore top 32% pure skyband when measuring horizon terrain vs near foreground
            int horizonY0 = (int) (h * 0.35);
            int horizonY1 = (int) (h * 0.65);

            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int idx = y * w + x;
                    double range = ((maxR[idx] - minR[idx]) + (maxG[idx] - minG[idx]) + (maxB[idx] - minB[idx])) / 3.0;
                    double step = stepSum[idx] / Math.max(1, n - 1);
                    sumRange += range;
                    sumStep += step;
                    if (range > maxRange) maxRange = range;

                    if (range > 20.0) severePx++;
                    if (range > 8.0) flickerPx++;
                    if (range > 2.5) mildPx++;

                    if (y >= horizonY0 && y < horizonY1) {
                        horizonTotalPx++;
                        if (range > 8.0) horizonFlickerPx++;
                    } else if (y >= horizonY1) {
                        nearTotalPx++;
                        if (range > 8.0) nearFlickerPx++;
                    }

                    heatImg.setRGB(x, y, mapFlickerColor(range));
                }
            }

            double meanRange = sumRange / totalPx;
            double meanStep = sumStep / totalPx;
            double mildPct = 100.0 * mildPx / totalPx;
            double flickerPct = 100.0 * flickerPx / totalPx;
            double severePct = 100.0 * severePx / totalPx;
            double horizonPct = 100.0 * horizonFlickerPx / Math.max(1, horizonTotalPx);
            double nearPct = 100.0 * nearFlickerPx / Math.max(1, nearTotalPx);

            File heatFile = outDir.resolve("flicker_" + sceneName + ".png").toFile();
            ImageIO.write(heatImg, "png", heatFile);

            // Save 2-panel side-by-side strip: [ Reference Frame | Temporal Flicker Heatmap ]
            int pw = Math.min(w, 640);
            int ph = (int) Math.round(h * (pw / (double) w));
            int bannerH = 26;
            BufferedImage strip = new BufferedImage(pw * 2, ph + bannerH, BufferedImage.TYPE_INT_RGB);
            Graphics2D g2 = strip.createGraphics();
            g2.setColor(new Color(14, 18, 26));
            g2.fillRect(0, 0, pw * 2, ph + bannerH);
            g2.drawImage(imgs[0], 0, bannerH, pw, ph, null);
            g2.drawImage(heatImg, pw, bannerH, pw, ph, null);
            g2.setColor(Color.WHITE);
            g2.setFont(new Font("SansSerif", Font.BOLD, 12));
            g2.drawString("STILL CAMERA SCENE (" + sceneName + ", " + n + " frames)", 8, 17);
            g2.drawString(String.format(
                    "FLICKER HEATMAP | Mean=%.2f Step=%.2f | >8: %.2f%% (Horiz=%.2f%% Near=%.2f%%) | >20: %.2f%%",
                    meanRange, meanStep, flickerPct, horizonPct, nearPct, severePct), pw + 8, 17);
            g2.dispose();

            File stripFile = outDir.resolve("strip_flicker_" + sceneName + ".png").toFile();
            ImageIO.write(strip, "png", stripFile);

            LodSeedGenClient.LOGGER.info(
                    "[TemporalFlicker] scene={} | MeanRange={}/255 | MeanStepDiff={}/255 | MaxRange={} | Mild(>2.5)={}% | Flicker(>8)={}% (Horizon={}%, Near={}%) | Severe(>20)={}%",
                    sceneName,
                    String.format("%.2f", meanRange),
                    String.format("%.2f", meanStep),
                    String.format("%.1f", maxRange),
                    String.format("%.2f", mildPct),
                    String.format("%.2f", flickerPct),
                    String.format("%.2f", horizonPct),
                    String.format("%.2f", nearPct),
                    String.format("%.2f", severePct)
            );
        } catch (Throwable t) {
            LodSeedGenClient.LOGGER.warn("[TemporalFlicker] Evaluation failed for {}: {}", sceneName, t.getMessage());
        }
    }

    private static int mapFlickerColor(double range) {
        if (range <= 2.0) {
            return 0xFF000000; // Black: rock-solid temporally stable
        } else if (range <= 8.0) {
            // Mild shimmer: dark blue -> bright cyan
            float t = (float) ((range - 2.0) / 6.0);
            int r = 0;
            int g = (int) (80 + 175 * t);
            int b = (int) (180 + 75 * t);
            return (0xFF << 24) | (r << 16) | (g << 8) | b;
        } else if (range <= 20.0) {
            // Noticeable jitter/shimmer: bright yellow -> hot orange
            float t = (float) ((range - 8.0) / 12.0);
            int r = 255;
            int g = (int) (245 - 145 * t);
            int b = 0;
            return (0xFF << 24) | (r << 16) | (g << 8) | b;
        } else {
            // Severe flicker / Z-fighting: hot red -> bright magenta
            float t = (float) Math.min(1.0, (range - 20.0) / 40.0);
            int r = 255;
            int g = 0;
            int b = (int) (60 + 195 * t);
            return (0xFF << 24) | (r << 16) | (g << 8) | b;
        }
    }
}
