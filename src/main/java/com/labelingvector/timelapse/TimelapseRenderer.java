package com.labelingvector.timelapse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Stage 4: Renders the final timelapse frame sequence with cross-dissolve transitions.
 *
 * Takes aligned (and optionally color-normalized) frames and produces a continuous
 * sequence of output frames at a target FPS, with configurable hold and transition durations.
 */
public class TimelapseRenderer {

    private static final Logger logger = LoggerFactory.getLogger(TimelapseRenderer.class);

    /** How long each real photo is held on screen (in seconds). */
    private final float holdDuration;

    /** Duration of cross-dissolve transition between photos (in seconds). */
    private final float transitionDuration;

    /** Output frames per second. */
    private final int fps;

    /**
     * @param holdDuration seconds each photo is shown at full opacity
     * @param transitionDuration seconds for cross-dissolve between photos
     * @param fps output frame rate
     */
    public TimelapseRenderer(float holdDuration, float transitionDuration, int fps) {
        this.holdDuration = holdDuration;
        this.transitionDuration = transitionDuration;
        this.fps = fps;
    }

    /**
     * Render the full frame sequence with transitions (no burst animation).
     *
     * @param alignedFramePaths paths to aligned PNG frames, in order
     * @param outputDir directory to write the final frame sequence
     * @param progressCallback optional callback (current frame, total frames)
     * @return list of paths to output frames, ready for video encoding
     */
    public List<Path> renderSequence(List<Path> alignedFramePaths, Path outputDir,
                                      ProgressCallback progressCallback) throws IOException {
        // No burst info — treat all frames as non-burst
        int[] noBursts = new int[alignedFramePaths.size()];
        return renderSequence(alignedFramePaths, noBursts, outputDir, progressCallback);
    }

    /**
     * Render the full frame sequence with transitions and burst micro-animations.
     *
     * Burst groups (consecutive frames with the same non-zero burstGroupId) are rendered
     * using optical flow interpolation via TimelapseBurstAnimator, producing smooth
     * micro-animations. Non-burst frames use the normal hold + cross-dissolve pattern.
     *
     * @param alignedFramePaths paths to aligned PNG frames, in order
     * @param burstGroupIds     burst group ID for each frame (0 = not a burst)
     * @param outputDir         directory to write the final frame sequence
     * @param progressCallback  optional callback (current frame, total frames)
     * @return list of paths to output frames, ready for video encoding
     */
    public List<Path> renderSequence(List<Path> alignedFramePaths, int[] burstGroupIds,
                                      Path outputDir,
                                      ProgressCallback progressCallback) throws IOException {
        Files.createDirectories(outputDir);

        if (alignedFramePaths.isEmpty()) {
            logger.warn("[TIMELAPSE-RENDER] No frames to render");
            return List.of();
        }

        int holdFrames = Math.round(holdDuration * fps);
        int transFrames = Math.round(transitionDuration * fps);
        int numPhotos = alignedFramePaths.size();

        // Identify burst group runs for frame count estimation
        TimelapseBurstAnimator burstAnimator = new TimelapseBurstAnimator();
        int estimatedFrames = estimateTotalFrames(numPhotos, burstGroupIds, holdFrames, transFrames, burstAnimator);
        logger.info("[TIMELAPSE-RENDER] Rendering {} photos → ~{} frames at {}fps (hold={}f, trans={}f)",
                numPhotos, estimatedFrames, fps, holdFrames, transFrames);

        List<Path> outputFrames = new ArrayList<>();
        int frameCounter = 0;
        int photoIdx = 0;

        while (photoIdx < numPhotos) {
            int burstId = burstGroupIds[photoIdx];

            if (burstId != 0) {
                // ── Burst group: collect all frames with the same burstGroupId ──
                int burstStart = photoIdx;
                while (photoIdx < numPhotos && burstGroupIds[photoIdx] == burstId) {
                    photoIdx++;
                }
                int burstEnd = photoIdx; // exclusive
                List<Path> burstPaths = alignedFramePaths.subList(burstStart, burstEnd);

                logger.info("[TIMELAPSE-RENDER] Rendering burst group {} ({} photos) with optical flow interpolation",
                        burstId, burstPaths.size());

                // Generate interpolated burst animation
                List<Path> burstFrames = burstAnimator.interpolateBurst(burstPaths, outputDir, frameCounter);
                outputFrames.addAll(burstFrames);
                frameCounter += burstFrames.size();

                if (progressCallback != null) {
                    progressCallback.onProgress(frameCounter, estimatedFrames);
                }

                // Transition to next non-burst frame (if there is one)
                if (photoIdx < numPhotos) {
                    BufferedImage lastBurstImage = loadFrame(alignedFramePaths.get(burstEnd - 1));
                    BufferedImage nextImage = loadFrame(alignedFramePaths.get(photoIdx));
                    if (lastBurstImage != null && nextImage != null) {
                        for (int t = 0; t < transFrames; t++) {
                            float alpha = (t + 1) / (float) (transFrames + 1);
                            BufferedImage blended = crossDissolve(lastBurstImage, nextImage, alpha);
                            Path outPath = outputDir.resolve(String.format("out_%06d.png", frameCounter));
                            ImageIO.write(blended, "png", outPath.toFile());
                            outputFrames.add(outPath);
                            frameCounter++;
                        }
                    }
                }
            } else {
                // ── Normal (non-burst) frame: hold + transition ──
                BufferedImage currentImage = loadFrame(alignedFramePaths.get(photoIdx));
                if (currentImage == null) {
                    photoIdx++;
                    continue;
                }

                // Hold phase
                for (int h = 0; h < holdFrames; h++) {
                    Path outPath = outputDir.resolve(String.format("out_%06d.png", frameCounter));
                    ImageIO.write(currentImage, "png", outPath.toFile());
                    outputFrames.add(outPath);
                    frameCounter++;
                }

                if (progressCallback != null) {
                    progressCallback.onProgress(frameCounter, estimatedFrames);
                }

                // Transition to next frame (skip for last)
                photoIdx++;
                if (photoIdx < numPhotos) {
                    // Peek: if next frame is a burst, transition into it normally
                    BufferedImage nextImage = loadFrame(alignedFramePaths.get(photoIdx));
                    if (nextImage != null) {
                        for (int t = 0; t < transFrames; t++) {
                            float alpha = (t + 1) / (float) (transFrames + 1);
                            BufferedImage blended = crossDissolve(currentImage, nextImage, alpha);
                            Path outPath = outputDir.resolve(String.format("out_%06d.png", frameCounter));
                            ImageIO.write(blended, "png", outPath.toFile());
                            outputFrames.add(outPath);
                            frameCounter++;
                        }
                    }
                }
            }
        }

        logger.info("[TIMELAPSE-RENDER] Rendered {} output frames", outputFrames.size());
        return outputFrames;
    }

    /**
     * Estimate total output frames for progress reporting.
     */
    private int estimateTotalFrames(int numPhotos, int[] burstGroupIds,
                                     int holdFrames, int transFrames,
                                     TimelapseBurstAnimator animator) {
        int total = 0;
        int i = 0;
        while (i < numPhotos) {
            int burstId = burstGroupIds[i];
            if (burstId != 0) {
                int burstSize = 0;
                while (i < numPhotos && burstGroupIds[i] == burstId) {
                    burstSize++;
                    i++;
                }
                total += animator.getOutputFrameCount(burstSize);
                if (i < numPhotos) total += transFrames; // transition out of burst
            } else {
                total += holdFrames;
                i++;
                if (i < numPhotos) total += transFrames;
            }
        }
        return total;
    }

    /**
     * Cross-dissolve blend: result = (1 - alpha) * imgA + alpha * imgB.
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
