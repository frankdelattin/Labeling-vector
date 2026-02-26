package com.labelingvector.timelapse;

import com.labelingvector.timelapse.TimelapseDataService.TimelapseFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Main orchestrator for timelapse generation.
 * Coordinates all stages: data loading → alignment → color normalization → rendering → encoding.
 */
public class TimelapseGenerator {

    private static final Logger logger = LoggerFactory.getLogger(TimelapseGenerator.class);

    /** Default output frame size (pixels, square). */
    public static final int DEFAULT_OUTPUT_SIZE = 768;

    /** Default FPS for the output video. */
    public static final int DEFAULT_FPS = 30;

    /** Default hold duration per photo (seconds). */
    public static final float DEFAULT_HOLD_DURATION = 0.6f;

    /** Default cross-dissolve transition duration (seconds). */
    public static final float DEFAULT_TRANSITION_DURATION = 0.7f;

    private final Connection dbConnection;
    private final Path workDir;

    private int outputSize = DEFAULT_OUTPUT_SIZE;
    private int fps = DEFAULT_FPS;
    private float holdDuration = DEFAULT_HOLD_DURATION;
    private float transitionDuration = DEFAULT_TRANSITION_DURATION;
    private boolean colorNormalization = true;

    private Consumer<TimelapseProgress> progressCallback;

    public TimelapseGenerator(Connection dbConnection, Path workDir) {
        this.dbConnection = dbConnection;
        this.workDir = workDir;
    }

    // --- Configuration ---

    public TimelapseGenerator setOutputSize(int size) { this.outputSize = size; return this; }
    public TimelapseGenerator setFps(int fps) { this.fps = fps; return this; }
    public TimelapseGenerator setHoldDuration(float seconds) { this.holdDuration = seconds; return this; }
    public TimelapseGenerator setTransitionDuration(float seconds) { this.transitionDuration = seconds; return this; }
    public TimelapseGenerator setColorNormalization(boolean enabled) { this.colorNormalization = enabled; return this; }
    public TimelapseGenerator setProgressCallback(Consumer<TimelapseProgress> callback) {
        this.progressCallback = callback;
        return this;
    }

    /**
     * Generate a timelapse video for the specified person cluster.
     *
     * @param clusterId the person cluster ID
     * @return path to the generated MP4 video, or null if generation failed
     */
    public Path generate(int clusterId) {
        long startTime = System.currentTimeMillis();

        try {
            // Create work directories
            Path clusterDir = workDir.resolve("timelapse_cluster_" + clusterId);
            Path alignedDir = clusterDir.resolve("aligned");
            Path renderDir = clusterDir.resolve("rendered");
            Files.createDirectories(alignedDir);
            Files.createDirectories(renderDir);

            // ── Stage 1: Load and prepare data ──
            reportProgress("Loading face data...", 0, 100);
            logger.info("[TIMELAPSE] ══════ Stage 1: Data Preparation ══════");

            TimelapseDataService dataService = new TimelapseDataService(dbConnection);
            String personName = dataService.getPersonName(clusterId);
            List<TimelapseFrame> frames = dataService.loadFramesForPerson(clusterId);

            if (frames.size() < 3) {
                logger.warn("[TIMELAPSE] Only {} frames for cluster {} — need at least 3 for a timelapse",
                        frames.size(), clusterId);
                reportProgress("Too few photos (need at least 3)", 100, 100);
                return null;
            }

            logger.info("[TIMELAPSE] {} frames ready for '{}' (cluster {})", frames.size(), personName, clusterId);
            reportProgress("Loaded " + frames.size() + " photos", 10, 100);

            // ── Stage 2: Face alignment ──
            logger.info("[TIMELAPSE] ══════ Stage 2: Face Alignment ══════");
            reportProgress("Aligning faces...", 15, 100);

            TimelapseFaceAligner aligner = new TimelapseFaceAligner(outputSize);
            List<Path> alignedPaths = aligner.alignFrames(frames, alignedDir, (current, total) ->
                    reportProgress("Aligning face " + current + "/" + total,
                            15 + (int) (35.0 * current / total), 100));

            if (alignedPaths.size() < 3) {
                logger.warn("[TIMELAPSE] Only {} aligned frames — not enough", alignedPaths.size());
                reportProgress("Too few frames after alignment", 100, 100);
                return null;
            }

            logger.info("[TIMELAPSE] {} frames aligned at {}x{}", alignedPaths.size(), outputSize, outputSize);

            // Build burst group ID array for aligned frames.
            // The aligner returns paths in order but may skip failed frames,
            // so we need the mapping from the aligner.
            int[] burstGroupIds = aligner.getAlignedBurstGroupIds();
            int burstGroupCount = 0;
            java.util.Set<Integer> seenBurstIds = new java.util.HashSet<>();
            for (int bg : burstGroupIds) {
                if (bg != 0) seenBurstIds.add(bg);
            }
            burstGroupCount = seenBurstIds.size();
            if (burstGroupCount > 0) {
                logger.info("[TIMELAPSE] {} burst groups will be animated with optical flow interpolation",
                        burstGroupCount);
            }

            // ── Stage 3: Color normalization ──
            if (colorNormalization) {
                logger.info("[TIMELAPSE] ══════ Stage 3: Color Normalization ══════");
                reportProgress("Normalizing colors...", 55, 100);

                List<BufferedImage> alignedImages = new ArrayList<>();
                for (Path p : alignedPaths) {
                    BufferedImage img = ImageIO.read(p.toFile());
                    if (img != null) alignedImages.add(img);
                }

                TimelapseColorNormalizer normalizer = new TimelapseColorNormalizer();
                normalizer.normalizeSequence(alignedImages);

                // Write normalized frames back
                for (int i = 0; i < alignedImages.size() && i < alignedPaths.size(); i++) {
                    ImageIO.write(alignedImages.get(i), "png", alignedPaths.get(i).toFile());
                }

                logger.info("[TIMELAPSE] Color normalization applied to {} frames", alignedImages.size());
                reportProgress("Colors normalized", 63, 100);
            } else {
                logger.info("[TIMELAPSE] ══════ Stage 3: Color Normalization (SKIPPED) ══════");
            }

            // ── Stage 4: Frame rendering (transitions) ──
            logger.info("[TIMELAPSE] ══════ Stage 4: Frame Rendering ══════");
            reportProgress("Rendering transitions...", 65, 100);

            TimelapseRenderer renderer = new TimelapseRenderer(holdDuration, transitionDuration, fps);
            List<Path> renderedFrames = renderer.renderSequence(alignedPaths, burstGroupIds, renderDir,
                    (current, total) -> reportProgress("Rendering frame " + current + "/" + total,
                            65 + (int) (20.0 * current / total), 100));

            logger.info("[TIMELAPSE] {} output frames rendered", renderedFrames.size());

            // ── Stage 5: Video encoding ──
            logger.info("[TIMELAPSE] ══════ Stage 5: Video Encoding ══════");
            reportProgress("Encoding video...", 85, 100);

            String safeName = personName.replaceAll("[^a-zA-Z0-9_-]", "_");
            Path outputVideo = clusterDir.resolve("timelapse_" + safeName + ".mp4");

            TimelapseEncoder encoder = new TimelapseEncoder(fps);
            boolean encoded = encoder.encodeWithFallback(renderDir, outputVideo);

            long totalMs = System.currentTimeMillis() - startTime;

            if (encoded) {
                logger.info("[TIMELAPSE] ══════ TIMELAPSE COMPLETE ══════");
                logger.info("[TIMELAPSE] Output: {}", outputVideo);
                logger.info("[TIMELAPSE] {} photos → {} frames → {} video ({}ms total)",
                        frames.size(), renderedFrames.size(), outputVideo.getFileName(), totalMs);
                reportProgress("Timelapse complete!", 100, 100);
                return outputVideo;
            } else {
                logger.warn("[TIMELAPSE] Video encoding failed — frames are available in: {}", renderDir);
                reportProgress("Encoding failed (frames saved)", 100, 100);
                // Return the render directory as a fallback so user knows where frames are
                return renderDir;
            }

        } catch (SQLException e) {
            logger.error("[TIMELAPSE] Database error: {}", e.getMessage(), e);
            reportProgress("Error: " + e.getMessage(), 100, 100);
            return null;
        } catch (IOException e) {
            logger.error("[TIMELAPSE] I/O error: {}", e.getMessage(), e);
            reportProgress("Error: " + e.getMessage(), 100, 100);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.error("[TIMELAPSE] Interrupted: {}", e.getMessage(), e);
            reportProgress("Cancelled", 100, 100);
            return null;
        }
    }

    private void reportProgress(String message, int percent, int total) {
        if (progressCallback != null) {
            progressCallback.accept(new TimelapseProgress(message, percent, total));
        }
    }

    // --- Data classes ---

    public static class TimelapseProgress {
        public final String message;
        public final int percent;
        public final int total;

        public TimelapseProgress(String message, int percent, int total) {
            this.message = message;
            this.percent = percent;
            this.total = total;
        }
    }
}
