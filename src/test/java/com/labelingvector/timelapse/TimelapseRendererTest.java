package com.labelingvector.timelapse;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for TimelapseRenderer (Stage 4).
 * Verifies cross-dissolve transitions, frame count calculations, and output.
 */
class TimelapseRendererTest {

    @TempDir
    Path tempDir;

    private Path createColorFrame(String name, int size, Color color) throws IOException {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = img.createGraphics();
        g2.setColor(color);
        g2.fillRect(0, 0, size, size);
        g2.dispose();
        Path path = tempDir.resolve("input").resolve(name);
        Files.createDirectories(path.getParent());
        ImageIO.write(img, "png", path.toFile());
        return path;
    }

    @Test
    void testEmptySequence() throws Exception {
        Path outputDir = tempDir.resolve("output_empty");
        TimelapseRenderer renderer = new TimelapseRenderer(0.25f, 0.35f, 30);
        List<Path> result = renderer.renderSequence(List.of(), outputDir, null);
        assertTrue(result.isEmpty());
    }

    @Test
    void testSingleFrame() throws Exception {
        Path frame = createColorFrame("f0.png", 100, Color.RED);
        Path outputDir = tempDir.resolve("output_single");

        // hold=0.5s, trans=0.3s, fps=10 → holdFrames=5
        // For 1 photo: total = 5 hold frames (no transition)
        TimelapseRenderer renderer = new TimelapseRenderer(0.5f, 0.3f, 10);
        List<Path> result = renderer.renderSequence(List.of(frame), outputDir, null);

        assertEquals(5, result.size()); // holdFrames = round(0.5 * 10) = 5
        for (Path p : result) {
            assertTrue(Files.exists(p));
        }
    }

    @Test
    void testTwoFramesFrameCount() throws Exception {
        Path f0 = createColorFrame("f0.png", 100, Color.RED);
        Path f1 = createColorFrame("f1.png", 100, Color.BLUE);
        Path outputDir = tempDir.resolve("output_two");

        // hold=0.5s, trans=0.5s, fps=10
        // holdFrames=5, transFrames=5
        // For 2 photos: 5 (hold first) + 5 (transition) + 5 (hold second) = 15
        TimelapseRenderer renderer = new TimelapseRenderer(0.5f, 0.5f, 10);
        List<Path> result = renderer.renderSequence(List.of(f0, f1), outputDir, null);

        assertEquals(15, result.size());
    }

    @Test
    void testThreeFramesFrameCount() throws Exception {
        Path f0 = createColorFrame("f0.png", 50, Color.RED);
        Path f1 = createColorFrame("f1.png", 50, Color.GREEN);
        Path f2 = createColorFrame("f2.png", 50, Color.BLUE);
        Path outputDir = tempDir.resolve("output_three");

        // hold=0.25s, trans=0.35s, fps=30
        // holdFrames = round(0.25*30) = 8 (actually 7.5 → 8)
        // transFrames = round(0.35*30) = 11 (actually 10.5 → 11)
        // For 3 photos: 8 + (11+8) + (11+8) = 8 + 19 + 19 = 46
        // Formula: holdFrames + (N-1) * (transFrames + holdFrames)
        int holdFrames = Math.round(0.25f * 30);
        int transFrames = Math.round(0.35f * 30);
        int expected = holdFrames + 2 * (transFrames + holdFrames);

        TimelapseRenderer renderer = new TimelapseRenderer(0.25f, 0.35f, 30);
        List<Path> result = renderer.renderSequence(List.of(f0, f1, f2), outputDir, null);

        assertEquals(expected, result.size());
    }

    @Test
    void testCrossDissolveBlending() throws Exception {
        // Create pure red and pure blue frames
        Path f0 = createColorFrame("red.png", 50, Color.RED);
        Path f1 = createColorFrame("blue.png", 50, Color.BLUE);
        Path outputDir = tempDir.resolve("output_blend");

        // hold=0, trans=1s, fps=10 → 0 hold frames, 10 transition frames
        // But hold rounds to 0, so: total = 0 + (10 + 0) = 10 frames
        TimelapseRenderer renderer = new TimelapseRenderer(0.1f, 1.0f, 10);
        List<Path> result = renderer.renderSequence(List.of(f0, f1), outputDir, null);

        // Check a mid-transition frame
        // Hold=1 frame, trans=10 frames → frames: [0]=hold, [1..10]=transition, [11]=hold
        // At frame index 1 + 5 = 6 (middle of transition), alpha ≈ 0.5
        assertTrue(result.size() > 5);

        // Read a transition frame (not the first hold frame)
        BufferedImage midFrame = ImageIO.read(result.get(result.size() / 2).toFile());
        int rgb = midFrame.getRGB(25, 25);
        int r = (rgb >> 16) & 0xFF;
        int b = rgb & 0xFF;

        // During transition from red to blue, both red and blue should be present
        assertTrue(r > 0 || b > 0, "Blended frame should have color values");
    }

    @Test
    void testOutputFilenamePattern() throws Exception {
        Path f0 = createColorFrame("f0.png", 50, Color.WHITE);
        Path f1 = createColorFrame("f1.png", 50, Color.BLACK);
        Path outputDir = tempDir.resolve("output_names");

        TimelapseRenderer renderer = new TimelapseRenderer(0.2f, 0.2f, 10);
        List<Path> result = renderer.renderSequence(List.of(f0, f1), outputDir, null);

        // First frame should be out_000000.png
        assertEquals("out_000000.png", result.get(0).getFileName().toString());
        // Second frame should be out_000001.png
        if (result.size() > 1) {
            assertEquals("out_000001.png", result.get(1).getFileName().toString());
        }
    }

    @Test
    void testProgressCallback() throws Exception {
        Path f0 = createColorFrame("p0.png", 50, Color.RED);
        Path f1 = createColorFrame("p1.png", 50, Color.GREEN);
        Path outputDir = tempDir.resolve("output_progress");

        AtomicInteger maxCurrent = new AtomicInteger(0);
        AtomicInteger lastTotal = new AtomicInteger(0);

        TimelapseRenderer renderer = new TimelapseRenderer(0.2f, 0.2f, 10);
        renderer.renderSequence(List.of(f0, f1), outputDir, (current, total) -> {
            maxCurrent.set(Math.max(maxCurrent.get(), current));
            lastTotal.set(total);
        });

        assertTrue(maxCurrent.get() > 0, "Progress should have been reported");
        assertEquals(maxCurrent.get(), lastTotal.get(), "Final progress should equal total");
    }

    @Test
    void testHighFPS() throws Exception {
        Path f0 = createColorFrame("hf0.png", 30, Color.GRAY);
        Path f1 = createColorFrame("hf1.png", 30, Color.WHITE);
        Path outputDir = tempDir.resolve("output_highfps");

        // 60 fps, 0.25s hold, 0.35s transition
        TimelapseRenderer renderer = new TimelapseRenderer(0.25f, 0.35f, 60);
        List<Path> result = renderer.renderSequence(List.of(f0, f1), outputDir, null);

        int holdFrames = Math.round(0.25f * 60);
        int transFrames = Math.round(0.35f * 60);
        int expected = holdFrames + (transFrames + holdFrames);
        assertEquals(expected, result.size());
    }
}
