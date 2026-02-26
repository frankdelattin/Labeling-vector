package com.labelingvector.timelapse;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for TimelapseEncoder (Stage 5).
 * Tests FFmpeg detection and encoding logic. Encoding tests are conditional
 * on FFmpeg availability.
 */
class TimelapseEncoderTest {

    @TempDir
    Path tempDir;

    private void createFrameSequence(Path dir, int count, int size) throws IOException {
        Files.createDirectories(dir);
        for (int i = 0; i < count; i++) {
            BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
            Graphics2D g2 = img.createGraphics();
            // Gradient color based on frame index
            float hue = (float) i / count;
            g2.setColor(Color.getHSBColor(hue, 0.8f, 0.9f));
            g2.fillRect(0, 0, size, size);
            g2.dispose();
            ImageIO.write(img, "png", dir.resolve(String.format("out_%06d.png", i)).toFile());
        }
    }

    @Test
    void testFFmpegAvailabilityCheck() {
        // This should not throw — just returns true or false
        boolean available = TimelapseEncoder.isFFmpegAvailable();
        // We can't assert true/false since it depends on the system
        // Just verify it doesn't crash
        assertNotNull(Boolean.valueOf(available));
    }

    @Test
    void testConstructorDefaults() {
        TimelapseEncoder encoder = new TimelapseEncoder(30);
        assertNotNull(encoder);
    }

    @Test
    void testConstructorCustomCRF() {
        TimelapseEncoder encoder = new TimelapseEncoder(24, 23);
        assertNotNull(encoder);
    }

    @Test
    void testEncodeEmptyDirectory() throws Exception {
        Path emptyDir = tempDir.resolve("empty_frames");
        Files.createDirectories(emptyDir);
        Path output = tempDir.resolve("empty.mp4");

        TimelapseEncoder encoder = new TimelapseEncoder(30);
        // Should return false — no frames found
        if (TimelapseEncoder.isFFmpegAvailable()) {
            boolean result = encoder.encode(emptyDir, output);
            assertFalse(result, "Encoding should fail with no frames");
        }
    }

    @Test
    void testEncodeWithFFmpeg() throws Exception {
        if (!TimelapseEncoder.isFFmpegAvailable()) {
            System.out.println("FFmpeg not available, skipping encode test");
            return;
        }

        Path frameDir = tempDir.resolve("frames");
        createFrameSequence(frameDir, 30, 256); // 30 frames at 256x256

        Path output = tempDir.resolve("test_output.mp4");

        TimelapseEncoder encoder = new TimelapseEncoder(30);
        boolean result = encoder.encode(frameDir, output);

        assertTrue(result, "Encoding should succeed with FFmpeg");
        assertTrue(Files.exists(output), "Output file should exist");
        assertTrue(Files.size(output) > 0, "Output file should not be empty");
    }

    @Test
    void testEncodeWithFallbackNoFFmpeg() throws Exception {
        Path frameDir = tempDir.resolve("frames_fb");
        createFrameSequence(frameDir, 5, 100);
        Path output = tempDir.resolve("fallback.mp4");

        TimelapseEncoder encoder = new TimelapseEncoder(30);
        boolean result = encoder.encodeWithFallback(frameDir, output);

        if (TimelapseEncoder.isFFmpegAvailable()) {
            assertTrue(result, "Should succeed when FFmpeg is available");
            assertTrue(Files.exists(output));
        } else {
            assertFalse(result, "Should return false when FFmpeg not available");
        }
    }

    @Test
    void testEncodeWithCustomCRF() throws Exception {
        if (!TimelapseEncoder.isFFmpegAvailable()) {
            System.out.println("FFmpeg not available, skipping CRF test");
            return;
        }

        Path frameDir = tempDir.resolve("frames_crf");
        createFrameSequence(frameDir, 10, 128);

        Path outputLow = tempDir.resolve("low_quality.mp4");
        Path outputHigh = tempDir.resolve("high_quality.mp4");

        // CRF 30 = lower quality, smaller file
        new TimelapseEncoder(30, 30).encode(frameDir, outputLow);
        // CRF 10 = higher quality, larger file
        new TimelapseEncoder(30, 10).encode(frameDir, outputHigh);

        if (Files.exists(outputLow) && Files.exists(outputHigh)) {
            assertTrue(Files.size(outputHigh) > Files.size(outputLow),
                    "Higher quality (lower CRF) should produce larger file");
        }
    }

    @Test
    void testEncodeOverwritesExisting() throws Exception {
        if (!TimelapseEncoder.isFFmpegAvailable()) return;

        Path frameDir = tempDir.resolve("frames_ow");
        createFrameSequence(frameDir, 10, 100);
        Path output = tempDir.resolve("overwrite.mp4");

        // Create a dummy file first
        Files.writeString(output, "dummy content");
        assertTrue(Files.exists(output));

        // Encode should overwrite (ffmpeg -y flag)
        TimelapseEncoder encoder = new TimelapseEncoder(30);
        boolean result = encoder.encode(frameDir, output);
        assertTrue(result);
        assertTrue(Files.size(output) > 20, "Should be a real video, not dummy content");
    }
}
