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
     * Render the full frame sequence with transitions.
     *
     * @param alignedFramePaths paths to aligned PNG frames, in order
     * @param outputDir directory to write the final frame sequence
     * @param progressCallback optional callback (current frame, total frames)
     * @return list of paths to output frames, ready for video encoding
     */
    public List<Path> renderSequence(List<Path> alignedFramePaths, Path outputDir,
                                      ProgressCallback progressCallback) throws IOException {
        Files.createDirectories(outputDir);

        if (alignedFramePaths.isEmpty()) {
            logger.warn("[TIMELAPSE-RENDER] No frames to render");
            return List.of();
        }

        int holdFrames = Math.round(holdDuration * fps);
        int transFrames = Math.round(transitionDuration * fps);
        int numPhotos = alignedFramePaths.size();

        // Total output frames: for N photos:
        //   first photo: holdFrames
        //   each subsequent photo: transFrames + holdFrames
        int totalFrames = holdFrames + (numPhotos - 1) * (transFrames + holdFrames);
        logger.info("[TIMELAPSE-RENDER] Rendering {} photos → {} frames at {}fps (hold={}f, trans={}f)",
                numPhotos, totalFrames, fps, holdFrames, transFrames);

        List<Path> outputFrames = new ArrayList<>(totalFrames);
        int frameCounter = 0;

        BufferedImage currentImage = loadFrame(alignedFramePaths.get(0));
        if (currentImage == null) {
            logger.error("[TIMELAPSE-RENDER] Could not load first frame");
            return List.of();
        }

        for (int photoIdx = 0; photoIdx < numPhotos; photoIdx++) {
            // Hold phase: show current photo at full opacity
            for (int h = 0; h < holdFrames; h++) {
                Path outPath = outputDir.resolve(String.format("out_%06d.png", frameCounter));
                ImageIO.write(currentImage, "png", outPath.toFile());
                outputFrames.add(outPath);
                frameCounter++;

                if (progressCallback != null) {
                    progressCallback.onProgress(frameCounter, totalFrames);
                }
            }

            // Transition phase: cross-dissolve to next photo (skip for last photo)
            if (photoIdx < numPhotos - 1) {
                BufferedImage nextImage = loadFrame(alignedFramePaths.get(photoIdx + 1));
                if (nextImage == null) {
                    logger.warn("[TIMELAPSE-RENDER] Could not load frame {}, skipping transition",
                            photoIdx + 1);
                    continue;
                }

                for (int t = 0; t < transFrames; t++) {
                    float alpha = (t + 1) / (float) (transFrames + 1);
                    BufferedImage blended = crossDissolve(currentImage, nextImage, alpha);

                    Path outPath = outputDir.resolve(String.format("out_%06d.png", frameCounter));
                    ImageIO.write(blended, "png", outPath.toFile());
                    outputFrames.add(outPath);
                    frameCounter++;

                    if (progressCallback != null) {
                        progressCallback.onProgress(frameCounter, totalFrames);
                    }
                }

                currentImage = nextImage;
            }
        }

        logger.info("[TIMELAPSE-RENDER] Rendered {} output frames", outputFrames.size());
        return outputFrames;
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
