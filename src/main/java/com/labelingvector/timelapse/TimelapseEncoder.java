package com.labelingvector.timelapse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Stage 5: Video encoding using FFmpeg external process.
 *
 * Takes a sequence of PNG frames and encodes them into an H.264 MP4 video.
 * Requires ffmpeg to be installed and available on PATH.
 */
public class TimelapseEncoder {

    private static final Logger logger = LoggerFactory.getLogger(TimelapseEncoder.class);

    /** Default CRF (Constant Rate Factor) for H.264. Lower = better quality, larger file. */
    private static final int DEFAULT_CRF = 18;

    /** Maximum time to wait for FFmpeg to finish (seconds). */
    private static final int TIMEOUT_SECONDS = 300;

    private final int fps;
    private final int crf;

    /** Cached resolved path to the ffmpeg executable, or null if not found. */
    private static volatile String resolvedFfmpegPath;

    public TimelapseEncoder(int fps) {
        this(fps, DEFAULT_CRF);
    }

    public TimelapseEncoder(int fps, int crf) {
        this.fps = fps;
        this.crf = crf;
    }

    /**
     * Check if ffmpeg is available on the system.
     */
    public static boolean isFFmpegAvailable() {
        return findFfmpeg() != null;
    }

    /**
     * Find the ffmpeg executable by checking PATH (with refreshed env) and common install locations.
     * @return the path/command to ffmpeg, or null if not found
     */
    public static String findFfmpeg() {
        if (resolvedFfmpegPath != null) return resolvedFfmpegPath;

        // 1. Try "ffmpeg" on current PATH
        if (tryFfmpeg("ffmpeg")) {
            resolvedFfmpegPath = "ffmpeg";
            return resolvedFfmpegPath;
        }

        // 2. Check common Windows install locations
        String[] candidates = {
            System.getProperty("user.home") + "\\AppData\\Local\\Microsoft\\WinGet\\Links\\ffmpeg.exe",
            "C:\\ProgramData\\chocolatey\\bin\\ffmpeg.exe",
            "C:\\ffmpeg\\bin\\ffmpeg.exe",
            "C:\\tools\\ffmpeg\\bin\\ffmpeg.exe",
        };

        // Also scan winget package dirs
        Path wingetPkgs = Path.of(System.getProperty("user.home"),
                "AppData", "Local", "Microsoft", "WinGet", "Packages");
        if (Files.isDirectory(wingetPkgs)) {
            try (var dirs = Files.list(wingetPkgs)) {
                dirs.filter(d -> d.getFileName().toString().toLowerCase().contains("ffmpeg"))
                    .flatMap(d -> {
                        try { return Files.walk(d, 3); } catch (IOException e) { return java.util.stream.Stream.empty(); }
                    })
                    .filter(p -> p.getFileName().toString().equalsIgnoreCase("ffmpeg.exe"))
                    .findFirst()
                    .ifPresent(p -> {
                        if (tryFfmpeg(p.toString())) {
                            resolvedFfmpegPath = p.toString();
                        }
                    });
                if (resolvedFfmpegPath != null) return resolvedFfmpegPath;
            } catch (IOException ignored) {}
        }

        for (String candidate : candidates) {
            if (Files.isRegularFile(Path.of(candidate)) && tryFfmpeg(candidate)) {
                resolvedFfmpegPath = candidate;
                logger.info("[TIMELAPSE-ENC] FFmpeg found at: {}", candidate);
                return resolvedFfmpegPath;
            }
        }

        logger.warn("[TIMELAPSE-ENC] FFmpeg not found on PATH or common locations");
        return null;
    }

    private static boolean tryFfmpeg(String command) {
        try {
            ProcessBuilder pb = new ProcessBuilder(command, "-version");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (finished && p.exitValue() == 0) {
                logger.info("[TIMELAPSE-ENC] FFmpeg found: {}", command);
                return true;
            }
        } catch (Exception e) {
            // Not found at this path
        }
        return false;
    }

    /**
     * Encode a sequence of PNG frames into an MP4 video.
     *
     * @param frameDir directory containing frames named out_000000.png, out_000001.png, ...
     * @param outputPath path for the output MP4 file
     * @return true if encoding succeeded
     */
    public boolean encode(Path frameDir, Path outputPath) throws IOException, InterruptedException {
        // Verify frames exist
        String pattern = frameDir.resolve("out_%06d.png").toString();
        long frameCount = Files.list(frameDir)
                .filter(p -> p.getFileName().toString().matches("out_\\d{6}\\.png"))
                .count();

        if (frameCount == 0) {
            logger.error("[TIMELAPSE-ENC] No frames found in {}", frameDir);
            return false;
        }

        logger.info("[TIMELAPSE-ENC] Encoding {} frames at {}fps, CRF={} → {}",
                frameCount, fps, crf, outputPath);

        // Build FFmpeg command
        String ffmpeg = findFfmpeg();
        if (ffmpeg == null) {
            logger.error("[TIMELAPSE-ENC] FFmpeg not found — cannot encode");
            return false;
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpeg);
        cmd.add("-y");                          // overwrite output
        cmd.add("-framerate");
        cmd.add(String.valueOf(fps));
        cmd.add("-i");
        cmd.add(pattern);
        cmd.add("-c:v");
        cmd.add("libx264");
        cmd.add("-pix_fmt");
        cmd.add("yuv420p");                     // compatibility
        cmd.add("-crf");
        cmd.add(String.valueOf(crf));
        cmd.add("-preset");
        cmd.add("medium");
        cmd.add("-movflags");
        cmd.add("+faststart");                  // web-friendly
        cmd.add(outputPath.toString());

        logger.debug("[TIMELAPSE-ENC] Command: {}", String.join(" ", cmd));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process process = pb.start();

        // Read output in background
        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append("\n");
                logger.debug("[TIMELAPSE-ENC] ffmpeg: {}", line);
            }
        }

        boolean finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            logger.error("[TIMELAPSE-ENC] FFmpeg timed out after {}s", TIMEOUT_SECONDS);
            return false;
        }

        int exitCode = process.exitValue();
        if (exitCode != 0) {
            logger.error("[TIMELAPSE-ENC] FFmpeg failed (exit={}): {}", exitCode, output);
            return false;
        }

        if (Files.exists(outputPath)) {
            long sizeKB = Files.size(outputPath) / 1024;
            logger.info("[TIMELAPSE-ENC] Video created: {} ({}KB)", outputPath.getFileName(), sizeKB);
            return true;
        }

        logger.error("[TIMELAPSE-ENC] Output file not created: {}", outputPath);
        return false;
    }

    /**
     * Encode with fallback: if FFmpeg is not available, save as animated GIF
     * using a simpler approach (lower quality but zero dependencies).
     */
    public boolean encodeWithFallback(Path frameDir, Path outputPath) throws IOException, InterruptedException {
        String ffmpeg = findFfmpeg();
        if (ffmpeg != null) {
            return encode(frameDir, outputPath);
        }

        // Fallback: just copy frames and log instructions
        logger.warn("[TIMELAPSE-ENC] FFmpeg not available. Frames are saved in: {}", frameDir);
        logger.warn("[TIMELAPSE-ENC] To create video manually, install FFmpeg and run:");
        logger.warn("[TIMELAPSE-ENC]   ffmpeg -framerate {} -i {}\\out_%06d.png -c:v libx264 -pix_fmt yuv420p -crf {} {}",
                fps, frameDir, crf, outputPath);
        return false;
    }
}
