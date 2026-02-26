package com.labelingvector.timelapse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Burst animation via optical flow frame interpolation.
 *
 * For burst groups (photos taken within 5 seconds of each other), generates
 * smooth intermediate frames by computing dense optical flow between consecutive
 * pairs and warping both frames toward each intermediate time step.
 *
 * The optical flow is computed using the Lucas-Kanade method with a multi-scale
 * (pyramid) approach for robustness. Since the input frames are already face-aligned
 * (eyes at fixed positions), the flow vectors are typically small and well-behaved,
 * making this approach very effective.
 *
 * Algorithm overview for interpolating between frame A and frame B at time t ∈ (0,1):
 *   1. Compute forward flow F_AB (A → B) using pyramid Lucas-Kanade
 *   2. Estimate backward flow F_BA as -F_AB (symmetric assumption)
 *   3. Warp A forward by t * F_AB → A'
 *   4. Warp B backward by (1-t) * F_BA → B'
 *   5. Blend: result = (1-t) * A' + t * B'
 *
 * This produces smooth, natural-looking motion for small pose/expression changes.
 */
public class TimelapseBurstAnimator {

    private static final Logger logger = LoggerFactory.getLogger(TimelapseBurstAnimator.class);

    /** Number of intermediate frames to generate between each burst pair. */
    private static final int INTERP_FRAMES = 5;

    /** Number of pyramid levels for multi-scale flow computation. */
    private static final int PYRAMID_LEVELS = 3;

    /** Window radius for Lucas-Kanade local flow estimation. */
    private static final int LK_WINDOW_RADIUS = 7;

    /** Number of iterations for the Lucas-Kanade solver at each level. */
    private static final int LK_ITERATIONS = 5;

    /** Scale factor between pyramid levels (0.5 = half resolution each level). */
    private static final float PYRAMID_SCALE = 0.5f;

    /**
     * Generate interpolated frames for a burst group.
     *
     * Given N aligned burst frames, produces a smooth animation sequence:
     * [frame0, interp_0_1_a, interp_0_1_b, ..., frame1, interp_1_2_a, ..., frameN-1]
     *
     * @param burstFramePaths paths to the aligned PNG frames in the burst group (chronological)
     * @param outputDir       directory to write interpolated frame PNGs
     * @param startIndex      starting index for output file naming (out_NNNNNN.png)
     * @return list of output frame paths (originals + interpolated, in order)
     */
    public List<Path> interpolateBurst(List<Path> burstFramePaths, Path outputDir,
                                        int startIndex) throws IOException {
        if (burstFramePaths.size() < 2) {
            // Single frame, no interpolation possible
            List<Path> result = new ArrayList<>();
            for (Path p : burstFramePaths) {
                Path out = outputDir.resolve(String.format("out_%06d.png", startIndex++));
                ImageIO.write(ImageIO.read(p.toFile()), "png", out.toFile());
                result.add(out);
            }
            return result;
        }

        List<Path> allFrames = new ArrayList<>();
        BufferedImage prevImage = ImageIO.read(burstFramePaths.get(0).toFile());

        for (int i = 0; i < burstFramePaths.size() - 1; i++) {
            BufferedImage nextImage = ImageIO.read(burstFramePaths.get(i + 1).toFile());

            if (prevImage == null || nextImage == null) {
                logger.warn("[BURST-ANIM] Could not read burst frame {}", i);
                prevImage = nextImage;
                continue;
            }

            // Write the original frame first
            Path origPath = outputDir.resolve(String.format("out_%06d.png", startIndex++));
            ImageIO.write(prevImage, "png", origPath.toFile());
            allFrames.add(origPath);

            // Compute optical flow from prevImage to nextImage
            float[][][] flow = computeOpticalFlow(prevImage, nextImage);

            // Generate intermediate frames
            for (int f = 1; f <= INTERP_FRAMES; f++) {
                float t = (float) f / (INTERP_FRAMES + 1);
                BufferedImage interpolated = interpolateFrame(prevImage, nextImage, flow, t);
                Path interpPath = outputDir.resolve(String.format("out_%06d.png", startIndex++));
                ImageIO.write(interpolated, "png", interpPath.toFile());
                allFrames.add(interpPath);
            }

            prevImage = nextImage;
        }

        // Write the last frame of the burst
        if (prevImage != null) {
            Path lastPath = outputDir.resolve(String.format("out_%06d.png", startIndex++));
            ImageIO.write(prevImage, "png", lastPath.toFile());
            allFrames.add(lastPath);
        }

        logger.info("[BURST-ANIM] Generated {} frames from {} burst photos ({} interpolated)",
                allFrames.size(), burstFramePaths.size(),
                allFrames.size() - burstFramePaths.size());

        return allFrames;
    }

    /**
     * Returns the total number of output frames for a burst of the given size.
     * For N burst photos: N originals + (N-1) * INTERP_FRAMES interpolated.
     */
    public int getOutputFrameCount(int burstSize) {
        if (burstSize < 2) return burstSize;
        return burstSize + (burstSize - 1) * INTERP_FRAMES;
    }

    // ── Optical Flow: Pyramid Lucas-Kanade ──

    /**
     * Compute dense optical flow from imgA to imgB using pyramid Lucas-Kanade.
     *
     * @return flow field: float[height][width][2] where [y][x][0]=dx, [y][x][1]=dy
     */
    private float[][][] computeOpticalFlow(BufferedImage imgA, BufferedImage imgB) {
        int w = imgA.getWidth();
        int h = imgA.getHeight();

        // Convert to grayscale float arrays
        float[][] grayA = toGrayscale(imgA);
        float[][] grayB = toGrayscale(imgB);

        // Build image pyramids
        List<float[][]> pyramidA = buildPyramid(grayA, PYRAMID_LEVELS);
        List<float[][]> pyramidB = buildPyramid(grayB, PYRAMID_LEVELS);

        // Start flow computation at coarsest level
        float[][][] flow = null;

        for (int level = PYRAMID_LEVELS - 1; level >= 0; level--) {
            float[][] levelA = pyramidA.get(level);
            float[][] levelB = pyramidB.get(level);
            int lh = levelA.length;
            int lw = levelA[0].length;

            if (flow == null) {
                // Initialize flow to zero at coarsest level
                flow = new float[lh][lw][2];
            } else {
                // Upsample flow from coarser level and scale by 2
                flow = upsampleFlow(flow, lw, lh);
            }

            // Refine flow at this level using Lucas-Kanade
            refineLucasKanade(levelA, levelB, flow, LK_WINDOW_RADIUS, LK_ITERATIONS);
        }

        return flow;
    }

    /**
     * Convert a BufferedImage to a grayscale float array [height][width] in range [0, 255].
     */
    private float[][] toGrayscale(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        float[][] gray = new float[h][w];

        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = img.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                gray[y][x] = 0.299f * r + 0.587f * g + 0.114f * b;
            }
        }

        return gray;
    }

    /**
     * Build a Gaussian image pyramid with the specified number of levels.
     * Level 0 is the original resolution, level N-1 is the coarsest.
     */
    private List<float[][]> buildPyramid(float[][] image, int levels) {
        List<float[][]> pyramid = new ArrayList<>();
        pyramid.add(image);

        float[][] current = image;
        for (int l = 1; l < levels; l++) {
            current = downsample(current);
            pyramid.add(current);
        }

        return pyramid;
    }

    /**
     * Downsample an image by 2x using a simple 2x2 box filter.
     */
    private float[][] downsample(float[][] image) {
        int h = image.length;
        int w = image[0].length;
        int nh = h / 2;
        int nw = w / 2;
        float[][] result = new float[nh][nw];

        for (int y = 0; y < nh; y++) {
            for (int x = 0; x < nw; x++) {
                int sy = y * 2;
                int sx = x * 2;
                result[y][x] = (image[sy][sx] + image[sy][sx + 1] +
                                image[sy + 1][sx] + image[sy + 1][sx + 1]) * 0.25f;
            }
        }

        return result;
    }

    /**
     * Upsample a flow field to a new resolution, scaling vectors by 2.
     */
    private float[][][] upsampleFlow(float[][][] flow, int newW, int newH) {
        int oldH = flow.length;
        int oldW = flow[0].length;
        float[][][] result = new float[newH][newW][2];

        for (int y = 0; y < newH; y++) {
            for (int x = 0; x < newW; x++) {
                int oy = Math.min(y / 2, oldH - 1);
                int ox = Math.min(x / 2, oldW - 1);
                result[y][x][0] = flow[oy][ox][0] * 2.0f;
                result[y][x][1] = flow[oy][ox][1] * 2.0f;
            }
        }

        return result;
    }

    /**
     * Refine optical flow using Lucas-Kanade at a single pyramid level.
     *
     * For each pixel, solves the local least-squares problem within the window:
     *   minimize Σ_w (Ix * u + Iy * v + It)^2
     *
     * where Ix, Iy are spatial gradients and It is the temporal gradient.
     * Solution: [u, v] = (A^T A)^{-1} A^T b
     *   where A = [Ix, Iy] for each pixel in window, b = -It
     *
     * The flow array is updated in place (additive refinement).
     */
    private void refineLucasKanade(float[][] imgA, float[][] imgB, float[][][] flow,
                                    int windowRadius, int iterations) {
        int h = imgA.length;
        int w = imgA[0].length;

        // Precompute spatial gradients of image A
        float[][] Ix = new float[h][w];
        float[][] Iy = new float[h][w];

        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                Ix[y][x] = (imgA[y][x + 1] - imgA[y][x - 1]) * 0.5f;
                Iy[y][x] = (imgA[y + 1][x] - imgA[y - 1][x]) * 0.5f;
            }
        }

        for (int iter = 0; iter < iterations; iter++) {
            for (int y = windowRadius; y < h - windowRadius; y++) {
                for (int x = windowRadius; x < w - windowRadius; x++) {
                    // Current flow estimate at this pixel
                    float u = flow[y][x][0];
                    float v = flow[y][x][1];

                    // Build the normal equations A^T A and A^T b
                    float sumIxIx = 0, sumIxIy = 0, sumIyIy = 0;
                    float sumIxIt = 0, sumIyIt = 0;

                    for (int wy = -windowRadius; wy <= windowRadius; wy++) {
                        for (int wx = -windowRadius; wx <= windowRadius; wx++) {
                            int py = y + wy;
                            int px = x + wx;

                            float ix = Ix[py][px];
                            float iy = Iy[py][px];

                            // Sample imgB at warped position (px + u, py + v)
                            float bVal = sampleBilinear(imgB, px + u, py + v);
                            float it = bVal - imgA[py][px];

                            sumIxIx += ix * ix;
                            sumIxIy += ix * iy;
                            sumIyIy += iy * iy;
                            sumIxIt += ix * it;
                            sumIyIt += iy * it;
                        }
                    }

                    // Solve 2x2 system: [sumIxIx, sumIxIy; sumIxIy, sumIyIy] * [du, dv] = -[sumIxIt, sumIyIt]
                    float det = sumIxIx * sumIyIy - sumIxIy * sumIxIy;
                    if (Math.abs(det) > 1e-4f) {
                        float du = -(sumIyIy * sumIxIt - sumIxIy * sumIyIt) / det;
                        float dv = -(sumIxIx * sumIyIt - sumIxIy * sumIxIt) / det;

                        // Clamp updates to avoid explosion
                        du = clamp(du, -2.0f, 2.0f);
                        dv = clamp(dv, -2.0f, 2.0f);

                        flow[y][x][0] += du;
                        flow[y][x][1] += dv;
                    }
                }
            }
        }
    }

    // ── Frame Interpolation ──

    /**
     * Interpolate a frame at time t ∈ (0, 1) between imgA (t=0) and imgB (t=1).
     *
     * Uses the forward flow (A→B) to warp both images toward time t:
     *   - Warp A forward by t * flow
     *   - Warp B backward by (1-t) * (-flow)
     *   - Blend: (1-t) * warpedA + t * warpedB
     */
    private BufferedImage interpolateFrame(BufferedImage imgA, BufferedImage imgB,
                                            float[][][] flow, float t) {
        int w = imgA.getWidth();
        int h = imgA.getHeight();
        BufferedImage result = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);

        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                // Get flow at this pixel (may need clamping if flow array is smaller due to pyramid)
                float fx = 0, fy = 0;
                if (y < flow.length && x < flow[0].length) {
                    fx = flow[y][x][0];
                    fy = flow[y][x][1];
                }

                // Warp A forward by t * flow
                float srcAx = x + t * fx;
                float srcAy = y + t * fy;

                // Warp B backward by (1-t) * flow
                float srcBx = x - (1.0f - t) * fx;
                float srcBy = y - (1.0f - t) * fy;

                // Sample both images at warped positions
                int rgbA = sampleBilinearRGB(imgA, srcAx, srcAy);
                int rgbB = sampleBilinearRGB(imgB, srcBx, srcBy);

                // Blend
                float oneMinusT = 1.0f - t;
                int rA = (rgbA >> 16) & 0xFF, gA = (rgbA >> 8) & 0xFF, bA = rgbA & 0xFF;
                int rB = (rgbB >> 16) & 0xFF, gB = (rgbB >> 8) & 0xFF, bB = rgbB & 0xFF;

                int r = clampByte(Math.round(rA * oneMinusT + rB * t));
                int g = clampByte(Math.round(gA * oneMinusT + gB * t));
                int b = clampByte(Math.round(bA * oneMinusT + bB * t));

                result.setRGB(x, y, (0xFF << 24) | (r << 16) | (g << 8) | b);
            }
        }

        return result;
    }

    // ── Sampling utilities ──

    /**
     * Bilinear sampling of a grayscale float image at sub-pixel position (x, y).
     */
    private float sampleBilinear(float[][] image, float x, float y) {
        int h = image.length;
        int w = image[0].length;

        int x0 = (int) Math.floor(x);
        int y0 = (int) Math.floor(y);
        int x1 = x0 + 1;
        int y1 = y0 + 1;

        // Clamp to bounds
        x0 = Math.max(0, Math.min(x0, w - 1));
        x1 = Math.max(0, Math.min(x1, w - 1));
        y0 = Math.max(0, Math.min(y0, h - 1));
        y1 = Math.max(0, Math.min(y1, h - 1));

        float fx = x - (int) Math.floor(x);
        float fy = y - (int) Math.floor(y);

        return image[y0][x0] * (1 - fx) * (1 - fy)
             + image[y0][x1] * fx * (1 - fy)
             + image[y1][x0] * (1 - fx) * fy
             + image[y1][x1] * fx * fy;
    }

    /**
     * Bilinear sampling of a color BufferedImage at sub-pixel position (x, y).
     * Returns packed RGB int.
     */
    private int sampleBilinearRGB(BufferedImage image, float x, float y) {
        int w = image.getWidth();
        int h = image.getHeight();

        int x0 = (int) Math.floor(x);
        int y0 = (int) Math.floor(y);
        int x1 = x0 + 1;
        int y1 = y0 + 1;

        x0 = Math.max(0, Math.min(x0, w - 1));
        x1 = Math.max(0, Math.min(x1, w - 1));
        y0 = Math.max(0, Math.min(y0, h - 1));
        y1 = Math.max(0, Math.min(y1, h - 1));

        float fx = x - (int) Math.floor(x);
        float fy = y - (int) Math.floor(y);

        int rgb00 = image.getRGB(x0, y0);
        int rgb10 = image.getRGB(x1, y0);
        int rgb01 = image.getRGB(x0, y1);
        int rgb11 = image.getRGB(x1, y1);

        float w00 = (1 - fx) * (1 - fy);
        float w10 = fx * (1 - fy);
        float w01 = (1 - fx) * fy;
        float w11 = fx * fy;

        int r = clampByte(Math.round(
                ((rgb00 >> 16) & 0xFF) * w00 + ((rgb10 >> 16) & 0xFF) * w10 +
                ((rgb01 >> 16) & 0xFF) * w01 + ((rgb11 >> 16) & 0xFF) * w11));
        int g = clampByte(Math.round(
                ((rgb00 >> 8) & 0xFF) * w00 + ((rgb10 >> 8) & 0xFF) * w10 +
                ((rgb01 >> 8) & 0xFF) * w01 + ((rgb11 >> 8) & 0xFF) * w11));
        int b = clampByte(Math.round(
                (rgb00 & 0xFF) * w00 + (rgb10 & 0xFF) * w10 +
                (rgb01 & 0xFF) * w01 + (rgb11 & 0xFF) * w11));

        return (0xFF << 24) | (r << 16) | (g << 8) | b;
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    private static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }
}
