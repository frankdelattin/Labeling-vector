package com.labelingvector.timelapse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.image.BufferedImage;
import java.util.List;

/**
 * Stage 3: Color and lighting normalization for timelapse frames.
 *
 * Uses Reinhard's color transfer method in Lab color space to normalize
 * all frames to a consistent target appearance. The target statistics are
 * computed as the median across all frames, so no single frame dominates.
 *
 * The normalization is applied to the face region first, then feathered
 * outward to keep the background looking natural.
 */
public class TimelapseColorNormalizer {

    private static final Logger logger = LoggerFactory.getLogger(TimelapseColorNormalizer.class);

    /** Blend radius as fraction of image size for feathering the correction outward. */
    private static final float FEATHER_FRACTION = 0.15f;

    /**
     * Normalize a batch of aligned frames to consistent color/lighting.
     * Modifies the images in place.
     *
     * Pipeline: white balance → histogram equalization on L → Reinhard color transfer.
     *
     * @param frames aligned frame images (all same size)
     */
    public void normalizeSequence(List<BufferedImage> frames) {
        if (frames.isEmpty()) return;

        int n = frames.size();
        logger.info("[TIMELAPSE-COLOR] Normalizing {} frames", n);

        int w = frames.get(0).getWidth();
        int h = frames.get(0).getHeight();

        // Face region: center 50% of the frame (where the face is after alignment)
        int faceX1 = w / 4;
        int faceY1 = (int) (h * 0.2);
        int faceX2 = w * 3 / 4;
        int faceY2 = (int) (h * 0.7);

        // Step 1: Gray-world white balance correction per frame
        for (int i = 0; i < n; i++) {
            applyWhiteBalance(frames.get(i), faceX1, faceY1, faceX2, faceY2);
        }
        logger.info("[TIMELAPSE-COLOR] White balance applied to {} frames", n);

        // Step 2: Adaptive histogram equalization on L channel (face region)
        for (int i = 0; i < n; i++) {
            applyAdaptiveHistEq(frames.get(i), faceX1, faceY1, faceX2, faceY2);
        }
        logger.info("[TIMELAPSE-COLOR] Histogram equalization applied to {} frames", n);

        // Step 3: Compute Lab statistics for Reinhard transfer
        double[][] labStats = new double[n][6]; // [meanL, meanA, meanB, stdL, stdA, stdB]
        for (int i = 0; i < n; i++) {
            labStats[i] = computeLabStats(frames.get(i), faceX1, faceY1, faceX2, faceY2);
        }

        // Step 4: Compute target statistics as median across all frames
        double[] targetStats = computeMedianStats(labStats);
        logger.info("[TIMELAPSE-COLOR] Target Lab stats: meanL={:.1f}, meanA={:.1f}, meanB={:.1f}, stdL={:.1f}",
                targetStats[0], targetStats[1], targetStats[2], targetStats[3]);

        // Step 5: Apply Reinhard transfer to each frame
        for (int i = 0; i < n; i++) {
            applyReinhardTransfer(frames.get(i), labStats[i], targetStats);
        }

        logger.info("[TIMELAPSE-COLOR] Normalization complete");
    }

    /**
     * Compute mean and std-dev of L, a, b channels in the specified region.
     * Returns [meanL, meanA, meanB, stdL, stdA, stdB].
     */
    private double[] computeLabStats(BufferedImage image, int x1, int y1, int x2, int y2) {
        int count = 0;
        double sumL = 0, sumA = 0, sumB = 0;
        double sumL2 = 0, sumA2 = 0, sumB2 = 0;

        for (int y = y1; y < y2; y++) {
            for (int x = x1; x < x2; x++) {
                int rgb = image.getRGB(x, y);
                double[] lab = rgbToLab(rgb);
                sumL += lab[0]; sumA += lab[1]; sumB += lab[2];
                sumL2 += lab[0] * lab[0];
                sumA2 += lab[1] * lab[1];
                sumB2 += lab[2] * lab[2];
                count++;
            }
        }

        if (count == 0) return new double[6];

        double meanL = sumL / count;
        double meanA = sumA / count;
        double meanB = sumB / count;
        double stdL = Math.sqrt(Math.max(0, sumL2 / count - meanL * meanL));
        double stdA = Math.sqrt(Math.max(0, sumA2 / count - meanA * meanA));
        double stdB = Math.sqrt(Math.max(0, sumB2 / count - meanB * meanB));

        return new double[]{meanL, meanA, meanB, stdL, stdA, stdB};
    }

    /**
     * Compute median of each statistic across all frames.
     */
    private double[] computeMedianStats(double[][] allStats) {
        int n = allStats.length;
        double[] result = new double[6];

        for (int col = 0; col < 6; col++) {
            double[] values = new double[n];
            for (int i = 0; i < n; i++) {
                values[i] = allStats[i][col];
            }
            java.util.Arrays.sort(values);
            result[col] = (n % 2 == 0) ?
                    (values[n / 2 - 1] + values[n / 2]) / 2.0 :
                    values[n / 2];
        }

        return result;
    }

    /**
     * Apply Reinhard color transfer: shift mean and scale std-dev in Lab space.
     * Modifies the image in place.
     */
    private void applyReinhardTransfer(BufferedImage image, double[] srcStats, double[] tgtStats) {
        double srcMeanL = srcStats[0], srcMeanA = srcStats[1], srcMeanB = srcStats[2];
        double srcStdL = srcStats[3], srcStdA = srcStats[4], srcStdB = srcStats[5];
        double tgtMeanL = tgtStats[0], tgtMeanA = tgtStats[1], tgtMeanB = tgtStats[2];
        double tgtStdL = tgtStats[3], tgtStdA = tgtStats[4], tgtStdB = tgtStats[5];

        // Avoid division by zero
        double scaleL = (srcStdL > 0.01) ? tgtStdL / srcStdL : 1.0;
        double scaleA = (srcStdA > 0.01) ? tgtStdA / srcStdA : 1.0;
        double scaleB = (srcStdB > 0.01) ? tgtStdB / srcStdB : 1.0;

        // Clamp scale factors to avoid extreme adjustments
        scaleL = clamp(scaleL, 0.5, 2.0);
        scaleA = clamp(scaleA, 0.5, 2.0);
        scaleB = clamp(scaleB, 0.5, 2.0);

        int w = image.getWidth();
        int h = image.getHeight();

        // Compute feather mask: full correction in center, fading at edges
        float featherPx = w * FEATHER_FRACTION;
        float centerX = w / 2.0f;
        float centerY = h / 2.0f;
        float innerRadius = Math.min(w, h) * 0.25f;
        float outerRadius = innerRadius + featherPx;

        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = image.getRGB(x, y);
                double[] lab = rgbToLab(rgb);

                // Apply Reinhard: subtract source mean, scale, add target mean
                double newL = (lab[0] - srcMeanL) * scaleL + tgtMeanL;
                double newA = (lab[1] - srcMeanA) * scaleA + tgtMeanA;
                double newB = (lab[2] - srcMeanB) * scaleB + tgtMeanB;

                // Compute blend factor based on distance from center
                float dx = x - centerX;
                float dy = y - centerY;
                float dist = (float) Math.sqrt(dx * dx + dy * dy);
                float blend;
                if (dist <= innerRadius) {
                    blend = 1.0f;
                } else if (dist >= outerRadius) {
                    blend = 0.3f;  // Still apply 30% correction at edges
                } else {
                    blend = 0.3f + 0.7f * (1.0f - (dist - innerRadius) / featherPx);
                }

                // Blend between original and corrected
                double finalL = lab[0] + (newL - lab[0]) * blend;
                double finalA = lab[1] + (newA - lab[1]) * blend;
                double finalB = lab[2] + (newB - lab[2]) * blend;

                int newRgb = labToRgb(finalL, finalA, finalB);
                image.setRGB(x, y, newRgb);
            }
        }
    }

    /**
     * Gray-world white balance: shift the average color of the face region toward neutral gray.
     * This corrects color casts from warm/cool artificial lighting or strong ambient color.
     */
    private void applyWhiteBalance(BufferedImage image, int x1, int y1, int x2, int y2) {
        long sumR = 0, sumG = 0, sumB = 0;
        int count = 0;

        for (int y = y1; y < y2; y++) {
            for (int x = x1; x < x2; x++) {
                int rgb = image.getRGB(x, y);
                sumR += (rgb >> 16) & 0xFF;
                sumG += (rgb >> 8) & 0xFF;
                sumB += rgb & 0xFF;
                count++;
            }
        }

        if (count == 0) return;

        double avgR = (double) sumR / count;
        double avgG = (double) sumG / count;
        double avgB = (double) sumB / count;
        double gray = (avgR + avgG + avgB) / 3.0;

        // Scale factors to shift each channel's average to the overall gray
        double scaleR = (avgR > 1) ? gray / avgR : 1.0;
        double scaleG = (avgG > 1) ? gray / avgG : 1.0;
        double scaleB = (avgB > 1) ? gray / avgB : 1.0;

        // Clamp scale factors to avoid extreme corrections
        scaleR = clamp(scaleR, 0.7, 1.4);
        scaleG = clamp(scaleG, 0.7, 1.4);
        scaleB = clamp(scaleB, 0.7, 1.4);

        int w = image.getWidth();
        int h = image.getHeight();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = image.getRGB(x, y);
                int r = clampByte((int) (((rgb >> 16) & 0xFF) * scaleR));
                int g = clampByte((int) (((rgb >> 8) & 0xFF) * scaleG));
                int b = clampByte((int) ((rgb & 0xFF) * scaleB));
                image.setRGB(x, y, (0xFF << 24) | (r << 16) | (g << 8) | b);
            }
        }
    }

    /**
     * Adaptive histogram equalization on the L (lightness) channel.
     * Computes a cumulative histogram from the face region and applies it
     * to the whole frame, bringing underexposed and overexposed frames
     * to a consistent brightness distribution.
     */
    private void applyAdaptiveHistEq(BufferedImage image, int faceX1, int faceY1, int faceX2, int faceY2) {
        int w = image.getWidth();
        int h = image.getHeight();

        // Build lightness histogram from the face region
        int[] histogram = new int[256];
        int facePixels = 0;
        for (int y = faceY1; y < faceY2; y++) {
            for (int x = faceX1; x < faceX2; x++) {
                int rgb = image.getRGB(x, y);
                int lum = luminance(rgb);
                histogram[lum]++;
                facePixels++;
            }
        }

        if (facePixels == 0) return;

        // Build CDF (cumulative distribution function)
        int[] cdf = new int[256];
        cdf[0] = histogram[0];
        for (int i = 1; i < 256; i++) {
            cdf[i] = cdf[i - 1] + histogram[i];
        }

        // Find first non-zero CDF entry
        int cdfMin = 0;
        for (int i = 0; i < 256; i++) {
            if (cdf[i] > 0) { cdfMin = cdf[i]; break; }
        }

        // Build lookup table (CLAHE-lite: blend 40% equalized + 60% original)
        int[] lut = new int[256];
        double blendStrength = 0.4;
        for (int i = 0; i < 256; i++) {
            int equalized = (facePixels - cdfMin > 0)
                    ? (int) ((double) (cdf[i] - cdfMin) / (facePixels - cdfMin) * 255.0)
                    : i;
            lut[i] = clampByte((int) (i * (1.0 - blendStrength) + equalized * blendStrength));
        }

        // Apply LUT to the L channel of the entire frame
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = image.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                int lum = luminance(rgb);
                int newLum = lut[lum];

                // Scale RGB proportionally to preserve color while changing lightness
                if (lum > 0) {
                    double scale = (double) newLum / lum;
                    r = clampByte((int) (r * scale));
                    g = clampByte((int) (g * scale));
                    b = clampByte((int) (b * scale));
                } else {
                    r = g = b = newLum;
                }
                image.setRGB(x, y, (0xFF << 24) | (r << 16) | (g << 8) | b);
            }
        }
    }

    private static int luminance(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        return clampByte((int) (0.299 * r + 0.587 * g + 0.114 * b));
    }

    // --- Color space conversions ---

    /**
     * Convert sRGB to CIE Lab via XYZ.
     */
    private static double[] rgbToLab(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;

        // sRGB to linear RGB
        double rl = srgbToLinear(r / 255.0);
        double gl = srgbToLinear(g / 255.0);
        double bl = srgbToLinear(b / 255.0);

        // Linear RGB to XYZ (D65 illuminant)
        double x = 0.4124564 * rl + 0.3575761 * gl + 0.1804375 * bl;
        double y = 0.2126729 * rl + 0.7151522 * gl + 0.0721750 * bl;
        double z = 0.0193339 * rl + 0.1191920 * gl + 0.9503041 * bl;

        // XYZ to Lab (D65 reference white)
        double xr = x / 0.95047;
        double yr = y / 1.00000;
        double zr = z / 1.08883;

        double fx = labF(xr);
        double fy = labF(yr);
        double fz = labF(zr);

        double L = 116.0 * fy - 16.0;
        double A = 500.0 * (fx - fy);
        double B = 200.0 * (fy - fz);

        return new double[]{L, A, B};
    }

    /**
     * Convert CIE Lab back to sRGB.
     */
    private static int labToRgb(double L, double A, double B) {
        // Lab to XYZ
        double fy = (L + 16.0) / 116.0;
        double fx = A / 500.0 + fy;
        double fz = fy - B / 200.0;

        double xr = labFInv(fx);
        double yr = labFInv(fy);
        double zr = labFInv(fz);

        double x = xr * 0.95047;
        double y = yr * 1.00000;
        double z = zr * 1.08883;

        // XYZ to linear RGB
        double rl =  3.2404542 * x - 1.5371385 * y - 0.4985314 * z;
        double gl = -0.9692660 * x + 1.8760108 * y + 0.0415560 * z;
        double bl =  0.0556434 * x - 0.2040259 * y + 1.0572252 * z;

        // Linear RGB to sRGB
        int r = (int) Math.round(linearToSrgb(rl) * 255.0);
        int g = (int) Math.round(linearToSrgb(gl) * 255.0);
        int b = (int) Math.round(linearToSrgb(bl) * 255.0);

        r = clampByte(r);
        g = clampByte(g);
        b = clampByte(b);

        return (0xFF << 24) | (r << 16) | (g << 8) | b;
    }

    private static double srgbToLinear(double v) {
        return (v <= 0.04045) ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
    }

    private static double linearToSrgb(double v) {
        v = Math.max(0, Math.min(1, v));
        return (v <= 0.0031308) ? 12.92 * v : 1.055 * Math.pow(v, 1.0 / 2.4) - 0.055;
    }

    private static double labF(double t) {
        return (t > 0.008856) ? Math.cbrt(t) : (903.3 * t + 16.0) / 116.0;
    }

    private static double labFInv(double t) {
        double t3 = t * t * t;
        return (t3 > 0.008856) ? t3 : (116.0 * t - 16.0) / 903.3;
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }
}
