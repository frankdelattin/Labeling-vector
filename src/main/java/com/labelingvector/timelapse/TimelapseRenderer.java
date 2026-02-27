package com.labelingvector.timelapse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Stage 4: Renders the final timelapse frame sequence.
 *
 * Features:
 *  - Ease-in/ease-out cross-dissolve transitions (smoothstep)
 *  - Adaptive hold duration (longer pause when large time gaps between photos)
 *  - Ken Burns subtle zoom/pan for a cinematic feel
 *  - Fade-in from black at start, fade-out to black at end
 *  - Year text overlay when the year changes between consecutive photos
 */
public class TimelapseRenderer {

    private static final Logger logger = LoggerFactory.getLogger(TimelapseRenderer.class);

    /** Base hold duration per photo (seconds). */
    private final float holdDuration;

    /** Duration of cross-dissolve transition between photos (seconds). */
    private final float transitionDuration;

    /** Output frames per second. */
    private final int fps;

    /** Ken Burns max zoom (fraction above 1.0, e.g. 0.03 = 3% zoom). */
    private static final float KB_MAX_ZOOM = 0.03f;

    /** Time gap thresholds for adaptive hold (seconds). */
    private static final long GAP_MEDIUM_SECONDS = 30 * 24 * 3600L;   // 30 days
    private static final long GAP_LARGE_SECONDS  = 180 * 24 * 3600L;  // 6 months

    /** Extra hold multiplier for medium / large gaps. */
    private static final float HOLD_MULT_MEDIUM = 1.5f;
    private static final float HOLD_MULT_LARGE  = 2.0f;

    /** Fade-in/fade-out duration in seconds. */
    private static final float FADE_DURATION = 0.5f;

    /** Duration (in frames) for the year overlay to be visible. */
    private static final int YEAR_OVERLAY_FRAMES = 20;

    /** Vignette darkening strength (0 = none, 1 = full black at corners). */
    private static final float VIGNETTE_STRENGTH = 0.35f;

    /** Cinematic color grade: slight warm shift (shadow teal, highlight warmth). */
    private static final float GRADE_WARMTH = 0.08f;

    /** Temporal brightness smoothing window (number of neighboring frames each side). */
    private static final int BRIGHTNESS_SMOOTH_WINDOW = 2;

    public TimelapseRenderer(float holdDuration, float transitionDuration, int fps) {
        this.holdDuration = holdDuration;
        this.transitionDuration = transitionDuration;
        this.fps = fps;
    }

    /**
     * Render the full frame sequence.
     *
     * @param alignedFramePaths paths to aligned PNG frames, in chronological order
     * @param timestamps        timestamp per frame (may contain nulls), same length as paths
     * @param outputDir         directory to write the final frame PNGs
     * @param progressCallback  optional progress callback
     * @return list of output frame paths, ready for video encoding
     */
    public List<Path> renderSequence(List<Path> alignedFramePaths,
                                      List<LocalDateTime> timestamps,
                                      Path outputDir,
                                      ProgressCallback progressCallback) throws IOException {
        Files.createDirectories(outputDir);

        if (alignedFramePaths.isEmpty()) {
            logger.warn("[TIMELAPSE-RENDER] No frames to render");
            return List.of();
        }

        int baseHoldFrames = Math.round(holdDuration * fps);
        int transFrames = Math.round(transitionDuration * fps);
        int numPhotos = alignedFramePaths.size();

        int estimatedFrames = numPhotos * baseHoldFrames + (numPhotos > 1 ? (numPhotos - 1) * transFrames : 0);
        logger.info("[TIMELAPSE-RENDER] Rendering {} photos → ~{} frames at {}fps (baseHold={}f, trans={}f)",
                numPhotos, estimatedFrames, fps, baseHoldFrames, transFrames);

        // ── Pre-process all aligned frames: brightness smoothing + vignette + color grade ──
        // Applied BEFORE rendering so every source photo is already treated consistently.
        // This eliminates visible per-frame lighting/color transitions during dissolves.
        preprocessAlignedFrames(alignedFramePaths);

        // Pre-compute random zoom directions for Ken Burns
        Random kbRandom = new Random(numPhotos * 31L + 42L);
        boolean[] zoomDirs = new boolean[numPhotos];
        for (int i = 0; i < numPhotos; i++) {
            zoomDirs[i] = kbRandom.nextBoolean();
        }

        int fadeInFrames = Math.round(FADE_DURATION * fps);
        int fadeOutFrames = Math.round(FADE_DURATION * fps);

        // Pre-compute year for each photo (for year overlay)
        int[] years = new int[numPhotos];
        for (int i = 0; i < numPhotos; i++) {
            if (timestamps != null && i < timestamps.size() && timestamps.get(i) != null) {
                years[i] = timestamps.get(i).getYear();
            } else {
                years[i] = 0;
            }
        }

        List<Path> outputFrames = new ArrayList<>();
        int frameCounter = 0;

        // ── #6: Fade-in from black (before first photo) ──
        BufferedImage firstImage = loadFrame(alignedFramePaths.get(0));
        if (firstImage != null) {
            for (int f = 0; f < fadeInFrames; f++) {
                float alpha = smoothstep((float) (f + 1) / fadeInFrames);
                BufferedImage faded = applyBlackFade(firstImage, alpha);
                Path outPath = outputDir.resolve(String.format("out_%06d.png", frameCounter));
                ImageIO.write(faded, "png", outPath.toFile());
                outputFrames.add(outPath);
                frameCounter++;
            }
        }

        for (int photoIdx = 0; photoIdx < numPhotos; photoIdx++) {
            BufferedImage currentImage = (photoIdx == 0 && firstImage != null)
                    ? firstImage : loadFrame(alignedFramePaths.get(photoIdx));
            if (currentImage == null) continue;

            // ── Adaptive hold duration ──
            int holdFrames = computeAdaptiveHold(baseHoldFrames, timestamps, photoIdx);

            // ── Ken Burns: random zoom direction per photo ──
            boolean zoomIn = zoomDirs[photoIdx];

            // ── #7: Detect year change for overlay ──
            boolean showYear = false;
            int yearToShow = years[photoIdx];
            if (yearToShow > 0) {
                if (photoIdx == 0) {
                    showYear = true; // Always show year on first photo
                } else if (years[photoIdx - 1] > 0 && years[photoIdx] != years[photoIdx - 1]) {
                    showYear = true;
                }
            }

            // Hold phase with Ken Burns + optional year overlay
            for (int h = 0; h < holdFrames; h++) {
                float progress = holdFrames > 1 ? (float) h / (holdFrames - 1) : 0.5f;
                BufferedImage kbFrame = applyKenBurns(currentImage, progress, zoomIn);

                // Year overlay: fade in, hold, fade out
                if (showYear && h < YEAR_OVERLAY_FRAMES) {
                    float overlayAlpha;
                    int fadeFrames = YEAR_OVERLAY_FRAMES / 4;
                    if (h < fadeFrames) {
                        overlayAlpha = smoothstep((float) h / fadeFrames);
                    } else if (h > YEAR_OVERLAY_FRAMES - fadeFrames) {
                        overlayAlpha = smoothstep((float) (YEAR_OVERLAY_FRAMES - h) / fadeFrames);
                    } else {
                        overlayAlpha = 1.0f;
                    }
                    kbFrame = drawYearOverlay(kbFrame, yearToShow, overlayAlpha);
                }

                Path outPath = outputDir.resolve(String.format("out_%06d.png", frameCounter));
                ImageIO.write(kbFrame, "png", outPath.toFile());
                outputFrames.add(outPath);
                frameCounter++;
            }

            if (progressCallback != null) {
                progressCallback.onProgress(frameCounter, estimatedFrames);
            }

            // ── Cross-dissolve with continuous Ken Burns ──
            // Both photos keep animating through the transition — no static freeze
            if (photoIdx + 1 < numPhotos) {
                BufferedImage nextImage = loadFrame(alignedFramePaths.get(photoIdx + 1));
                if (nextImage != null) {
                    boolean nextZoomIn = zoomDirs[photoIdx + 1];
                    float kbTransExtent = (float) transFrames / (holdFrames + transFrames);

                    for (int t = 0; t < transFrames; t++) {
                        float linear = (t + 1) / (float) (transFrames + 1);
                        float alpha = smoothstep(linear);

                        // Outgoing: continue zoom beyond hold end
                        float currKb = 1.0f + kbTransExtent * linear;
                        BufferedImage currFrame = applyKenBurns(currentImage,
                                Math.min(currKb, 1.5f), zoomIn);

                        // Incoming: start zoom immediately (0 → kbTransExtent)
                        float nextKb = kbTransExtent * linear;
                        BufferedImage nextFrame = applyKenBurns(nextImage,
                                nextKb, nextZoomIn);

                        BufferedImage blended = crossDissolve(currFrame, nextFrame, alpha);
                        Path outPath = outputDir.resolve(String.format("out_%06d.png", frameCounter));
                        ImageIO.write(blended, "png", outPath.toFile());
                        outputFrames.add(outPath);
                        frameCounter++;
                    }
                }
            }
        }

        // ── #6: Fade-out to black (after last photo) ──
        BufferedImage lastImage = loadFrame(alignedFramePaths.get(numPhotos - 1));
        if (lastImage != null) {
            boolean lastZoom = zoomDirs[numPhotos - 1];
            BufferedImage lastEnd = applyKenBurns(lastImage, 1.0f, lastZoom);
            for (int f = 0; f < fadeOutFrames; f++) {
                float alpha = smoothstep(1.0f - (float) (f + 1) / fadeOutFrames);
                BufferedImage faded = applyBlackFade(lastEnd, alpha);
                Path outPath = outputDir.resolve(String.format("out_%06d.png", frameCounter));
                ImageIO.write(faded, "png", outPath.toFile());
                outputFrames.add(outPath);
                frameCounter++;
            }
        }

        logger.info("[TIMELAPSE-RENDER] Rendered {} output frames from {} photos", outputFrames.size(), numPhotos);
        return outputFrames;
    }

    /**
     * Compute adaptive hold frames based on time gap to the NEXT photo.
     * Large gaps (months/years apart) get a longer pause to signal passage of time.
     */
    private int computeAdaptiveHold(int baseHoldFrames, List<LocalDateTime> timestamps, int idx) {
        if (timestamps == null || idx + 1 >= timestamps.size()) return baseHoldFrames;

        LocalDateTime curr = timestamps.get(idx);
        LocalDateTime next = timestamps.get(idx + 1);
        if (curr == null || next == null) return baseHoldFrames;

        long gapSeconds = Math.abs(Duration.between(curr, next).getSeconds());

        if (gapSeconds >= GAP_LARGE_SECONDS) {
            int frames = Math.round(baseHoldFrames * HOLD_MULT_LARGE);
            logger.debug("[TIMELAPSE-RENDER] Photo {} → {} gap={}d → extended hold {}f (large)",
                    idx, idx + 1, gapSeconds / 86400, frames);
            return frames;
        } else if (gapSeconds >= GAP_MEDIUM_SECONDS) {
            int frames = Math.round(baseHoldFrames * HOLD_MULT_MEDIUM);
            logger.debug("[TIMELAPSE-RENDER] Photo {} → {} gap={}d → extended hold {}f (medium)",
                    idx, idx + 1, gapSeconds / 86400, frames);
            return frames;
        }
        return baseHoldFrames;
    }

    /**
     * Apply a subtle Ken Burns zoom/pan effect.
     *
     * @param image    source image
     * @param progress 0.0 (start of hold) to 1.0 (end of hold)
     * @param zoomIn   true = zoom in over time, false = zoom out
     * @return image with Ken Burns effect applied (same dimensions)
     */
    private BufferedImage applyKenBurns(BufferedImage image, float progress, boolean zoomIn) {
        int w = image.getWidth();
        int h = image.getHeight();

        // Clamp progress to [0, 1.5] to allow overshoot during transitions
        float p = Math.max(0f, Math.min(1.5f, progress));

        // Scale goes from 1.0 to 1+KB_MAX_ZOOM (zoomIn) or reverse (zoomOut)
        float scale;
        if (zoomIn) {
            scale = 1.0f + KB_MAX_ZOOM * smoothstep(Math.min(p, 1f));
        } else {
            scale = 1.0f + KB_MAX_ZOOM * (1.0f - smoothstep(Math.min(p, 1f)));
        }

        // Crop from center at the computed scale
        int cropW = Math.round(w / scale);
        int cropH = Math.round(h / scale);
        int cropX = (w - cropW) / 2;
        int cropY = (h - cropH) / 2;

        BufferedImage cropped = image.getSubimage(cropX, cropY, cropW, cropH);

        // Scale back up to original dimensions
        BufferedImage result = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = result.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.drawImage(cropped, 0, 0, w, h, null);
        g2.dispose();

        return result;
    }

    /**
     * Smoothstep ease-in/ease-out: f(t) = t² × (3 − 2t).
     */
    private static float smoothstep(float t) {
        t = Math.max(0f, Math.min(1f, t));
        return t * t * (3f - 2f * t);
    }

    /**
     * Cross-dissolve blend: result = (1 - alpha) × imgA + alpha × imgB.
     */
    private BufferedImage crossDissolve(BufferedImage imgA, BufferedImage imgB, float alpha) {
        int w = imgA.getWidth();
        int h = imgA.getHeight();
        BufferedImage result = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);

        float oneMinusAlpha = 1.0f - alpha;

        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgbA = imgA.getRGB(x, y);
                int rgbB = imgB.getRGB(x, y);

                int rA = (rgbA >> 16) & 0xFF, gA = (rgbA >> 8) & 0xFF, bA = rgbA & 0xFF;
                int rB = (rgbB >> 16) & 0xFF, gB = (rgbB >> 8) & 0xFF, bB = rgbB & 0xFF;

                int r = clampByte(Math.round(rA * oneMinusAlpha + rB * alpha));
                int g = clampByte(Math.round(gA * oneMinusAlpha + gB * alpha));
                int b = clampByte(Math.round(bA * oneMinusAlpha + bB * alpha));

                result.setRGB(x, y, (0xFF << 24) | (r << 16) | (g << 8) | b);
            }
        }

        return result;
    }

    /**
     * Multiply every pixel by alpha to fade to/from black.
     * alpha=0 → full black, alpha=1 → original image.
     */
    private BufferedImage applyBlackFade(BufferedImage image, float alpha) {
        int w = image.getWidth();
        int h = image.getHeight();
        BufferedImage result = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = image.getRGB(x, y);
                int r = clampByte(Math.round(((rgb >> 16) & 0xFF) * alpha));
                int g = clampByte(Math.round(((rgb >> 8) & 0xFF) * alpha));
                int b = clampByte(Math.round((rgb & 0xFF) * alpha));
                result.setRGB(x, y, (0xFF << 24) | (r << 16) | (g << 8) | b);
            }
        }
        return result;
    }

    /**
     * Draw a year text overlay in the bottom-left corner.
     * Uses a semi-transparent white text with a subtle drop shadow.
     */
    private BufferedImage drawYearOverlay(BufferedImage image, int year, float overlayAlpha) {
        int w = image.getWidth();
        int h = image.getHeight();
        BufferedImage result = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = result.createGraphics();
        g2.drawImage(image, 0, 0, null);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        String text = String.valueOf(year);
        int fontSize = Math.max(24, w / 16);
        Font font = new Font("SansSerif", Font.BOLD, fontSize);
        g2.setFont(font);

        int textX = w / 20;  // left margin
        int textY = h - w / 20;  // bottom margin

        int alpha = clampByte(Math.round(overlayAlpha * 180));

        // Drop shadow
        g2.setColor(new Color(0, 0, 0, clampByte(Math.round(overlayAlpha * 120))));
        g2.drawString(text, textX + 2, textY + 2);

        // Main text
        g2.setColor(new Color(255, 255, 255, alpha));
        g2.drawString(text, textX, textY);

        g2.dispose();
        return result;
    }

    // ── #8: Vignette ──

    /**
     * Apply a radial vignette: darken pixels based on distance from center.
     * Draws the eye to the centered face.
     */
    private BufferedImage applyVignette(BufferedImage image) {
        int w = image.getWidth();
        int h = image.getHeight();
        float cx = w / 2f;
        float cy = h / 2f;
        float maxDist = (float) Math.sqrt(cx * cx + cy * cy);

        BufferedImage result = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float dx = x - cx;
                float dy = y - cy;
                float dist = (float) Math.sqrt(dx * dx + dy * dy) / maxDist;
                // Vignette factor: 1.0 at center, decreasing toward edges
                float factor = 1.0f - VIGNETTE_STRENGTH * dist * dist;

                int rgb = image.getRGB(x, y);
                int r = clampByte(Math.round(((rgb >> 16) & 0xFF) * factor));
                int g = clampByte(Math.round(((rgb >> 8) & 0xFF) * factor));
                int b = clampByte(Math.round((rgb & 0xFF) * factor));
                result.setRGB(x, y, (0xFF << 24) | (r << 16) | (g << 8) | b);
            }
        }
        return result;
    }

    // ── Pre-processing: brightness smoothing + vignette + cinematic grade ──

    /**
     * Pre-process all aligned frames on disk BEFORE rendering.
     * Applies: (1) temporal brightness smoothing, (2) vignette, (3) cinematic color grade.
     * All effects are baked into the source PNGs so that cross-dissolves between frames
     * show no visible lighting/color transitions.
     */
    private void preprocessAlignedFrames(List<Path> framePaths) {
        int n = framePaths.size();
        if (n == 0) return;

        try {
            // Pass 1: Load all frames, compute luminances
            BufferedImage[] images = new BufferedImage[n];
            float[] luminances = new float[n];
            for (int i = 0; i < n; i++) {
                images[i] = ImageIO.read(framePaths.get(i).toFile());
                if (images[i] != null) {
                    luminances[i] = averageLuminance(images[i]);
                }
            }

            // Pass 2: Smooth luminances with moving average
            float[] smoothed = new float[n];
            for (int i = 0; i < n; i++) {
                float sum = 0;
                int count = 0;
                for (int j = Math.max(0, i - BRIGHTNESS_SMOOTH_WINDOW);
                     j <= Math.min(n - 1, i + BRIGHTNESS_SMOOTH_WINDOW); j++) {
                    sum += luminances[j];
                    count++;
                }
                smoothed[i] = sum / count;
            }

            // Pass 3: Apply brightness correction + vignette + cinematic grade, write back
            int brightAdjusted = 0;
            for (int i = 0; i < n; i++) {
                if (images[i] == null) continue;

                // Brightness correction
                if (luminances[i] > 1f) {
                    float ratio = smoothed[i] / luminances[i];
                    if (Math.abs(ratio - 1.0f) >= 0.02f) {
                        adjustBrightness(images[i], ratio);
                        brightAdjusted++;
                    }
                }

                // Vignette
                images[i] = applyVignette(images[i]);

                // Cinematic color grade
                images[i] = applyCinematicGrade(images[i]);

                // Write treated frame back to disk
                ImageIO.write(images[i], "png", framePaths.get(i).toFile());
                images[i] = null; // free memory
            }

            logger.info("[TIMELAPSE-RENDER] Pre-processed {} frames (brightness adjusted: {}, vignette+grade: all)",
                    n, brightAdjusted);

        } catch (IOException e) {
            logger.warn("[TIMELAPSE-RENDER] Pre-processing failed: {}", e.getMessage());
        }
    }

    /**
     * Adjust brightness of an image in-place by multiplying all channels by ratio.
     */
    private void adjustBrightness(BufferedImage img, float ratio) {
        int w = img.getWidth();
        int h = img.getHeight();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = img.getRGB(x, y);
                int r = clampByte(Math.round(((rgb >> 16) & 0xFF) * ratio));
                int g = clampByte(Math.round(((rgb >> 8) & 0xFF) * ratio));
                int b = clampByte(Math.round((rgb & 0xFF) * ratio));
                img.setRGB(x, y, (0xFF << 24) | (r << 16) | (g << 8) | b);
            }
        }
    }

    /**
     * Compute average luminance (0-255) of an image.
     */
    private static float averageLuminance(BufferedImage image) {
        int w = image.getWidth();
        int h = image.getHeight();
        long sum = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = image.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
                sum += (r * 299 + g * 587 + b * 114) / 1000; // ITU-R BT.601 luma
            }
        }
        return (float) sum / (w * h);
    }

    // ── #10: Cinematic color grade ──

    /**
     * Apply a subtle cinematic color grade: warm highlights, cool shadows.
     * Creates a "film" look by shifting shadows toward teal and highlights toward amber.
     */
    private BufferedImage applyCinematicGrade(BufferedImage image) {
        int w = image.getWidth();
        int h = image.getHeight();
        BufferedImage result = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);

        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = image.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;

                // Luminance for split-toning
                float luma = (r * 0.299f + g * 0.587f + b * 0.114f) / 255f;

                // Warm highlights: push R up, B down in bright areas
                float warmFactor = GRADE_WARMTH * luma;
                // Cool shadows: push B up, R down in dark areas
                float coolFactor = GRADE_WARMTH * (1f - luma) * 0.5f;

                int rOut = clampByte(Math.round(r + warmFactor * 255 - coolFactor * 128));
                int gOut = g; // green stays neutral
                int bOut = clampByte(Math.round(b - warmFactor * 128 + coolFactor * 255));

                result.setRGB(x, y, (0xFF << 24) | (rOut << 16) | (gOut << 8) | bOut);
            }
        }
        return result;
    }

    private BufferedImage loadFrame(Path path) {
        try {
            return ImageIO.read(path.toFile());
        } catch (IOException e) {
            logger.warn("[TIMELAPSE-RENDER] Failed to load frame {}: {}", path.getFileName(), e.getMessage());
            return null;
        }
    }

    private static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }

    @FunctionalInterface
    public interface ProgressCallback {
        void onProgress(int current, int total);
    }
}
