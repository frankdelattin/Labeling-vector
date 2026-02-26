package com.labelingvector.timelapse;

import com.labelingvector.timelapse.TimelapseDataService.TimelapseFrame;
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
 * Tests for TimelapseFaceAligner (Stage 2).
 * Creates synthetic test images with known face positions.
 */
class TimelapseFaceAlignerTest {

    @TempDir
    Path tempDir;

    private Path createTestImage(String name, int width, int height, Color color) throws IOException {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = img.createGraphics();
        g2.setColor(color);
        g2.fillRect(0, 0, width, height);
        // Draw a "face" region
        g2.setColor(new Color(255, 220, 185)); // skin tone
        int faceX = width / 2 - 50;
        int faceY = height / 2 - 60;
        g2.fillOval(faceX, faceY, 100, 120);
        g2.dispose();

        Path path = tempDir.resolve(name);
        ImageIO.write(img, "png", path.toFile());
        return path;
    }

    private TimelapseFrame createFrame(Path imagePath, int bx1, int by1, int bx2, int by2,
                                        float[][] landmarks) {
        TimelapseFrame frame = new TimelapseFrame();
        frame.faceId = 1;
        frame.imagePath = imagePath.toString();
        frame.bboxX1 = bx1;
        frame.bboxY1 = by1;
        frame.bboxX2 = bx2;
        frame.bboxY2 = by2;
        frame.confidence = 0.95f;
        frame.landmarks = landmarks;
        return frame;
    }

    @Test
    void testOutputSize() {
        TimelapseFaceAligner aligner = new TimelapseFaceAligner(512);
        assertEquals(512, aligner.getOutputSize());
    }

    @Test
    void testAlignWithLandmarks() throws Exception {
        Path imgPath = createTestImage("face1.png", 640, 480, Color.DARK_GRAY);
        Path outputDir = tempDir.resolve("aligned");

        float[][] landmarks = {
                {280f, 200f},  // left eye
                {360f, 200f},  // right eye
                {320f, 240f},  // nose
                {290f, 280f},  // left mouth
                {350f, 280f}   // right mouth
        };

        TimelapseFrame frame = createFrame(imgPath, 250, 160, 390, 320, landmarks);
        List<TimelapseFrame> frames = List.of(frame);

        TimelapseFaceAligner aligner = new TimelapseFaceAligner(512);
        List<Path> result = aligner.alignFrames(frames, outputDir, null);

        assertEquals(1, result.size());
        assertTrue(Files.exists(result.get(0)));

        BufferedImage aligned = ImageIO.read(result.get(0).toFile());
        assertNotNull(aligned);
        assertEquals(512, aligned.getWidth());
        assertEquals(512, aligned.getHeight());
    }

    @Test
    void testAlignWithBboxFallback() throws Exception {
        Path imgPath = createTestImage("face2.png", 800, 600, Color.BLUE);
        Path outputDir = tempDir.resolve("aligned_bbox");

        // No landmarks — should use bbox fallback
        TimelapseFrame frame = createFrame(imgPath, 300, 200, 500, 400, null);
        List<TimelapseFrame> frames = List.of(frame);

        TimelapseFaceAligner aligner = new TimelapseFaceAligner(768);
        List<Path> result = aligner.alignFrames(frames, outputDir, null);

        assertEquals(1, result.size());
        BufferedImage aligned = ImageIO.read(result.get(0).toFile());
        assertEquals(768, aligned.getWidth());
        assertEquals(768, aligned.getHeight());
    }

    @Test
    void testDegenerateLandmarksFallback() throws Exception {
        Path imgPath = createTestImage("face3.png", 640, 480, Color.GREEN);
        Path outputDir = tempDir.resolve("aligned_degen");

        // Eyes at almost the same position — degenerate
        float[][] landmarks = {
                {320f, 200f},  // left eye
                {320.5f, 200f},  // right eye (essentially same position)
                {320f, 240f},
                {310f, 280f},
                {330f, 280f}
        };

        TimelapseFrame frame = createFrame(imgPath, 250, 160, 390, 320, landmarks);

        TimelapseFaceAligner aligner = new TimelapseFaceAligner(512);
        List<Path> result = aligner.alignFrames(List.of(frame), outputDir, null);

        assertEquals(1, result.size());
        BufferedImage aligned = ImageIO.read(result.get(0).toFile());
        assertEquals(512, aligned.getWidth());
    }

    @Test
    void testMultipleFrames() throws Exception {
        Path outputDir = tempDir.resolve("aligned_multi");
        List<TimelapseFrame> frames = new ArrayList<>();

        for (int i = 0; i < 5; i++) {
            Path imgPath = createTestImage("multi_" + i + ".png", 640, 480,
                    new Color(50 * i, 100, 200));
            frames.add(createFrame(imgPath, 200, 150, 400, 350, null));
        }

        TimelapseFaceAligner aligner = new TimelapseFaceAligner(256);
        List<Path> result = aligner.alignFrames(frames, outputDir, null);

        assertEquals(5, result.size());
        for (Path p : result) {
            assertTrue(Files.exists(p));
            BufferedImage img = ImageIO.read(p.toFile());
            assertEquals(256, img.getWidth());
            assertEquals(256, img.getHeight());
        }
    }

    @Test
    void testProgressCallback() throws Exception {
        Path imgPath = createTestImage("progress.png", 640, 480, Color.RED);
        Path outputDir = tempDir.resolve("aligned_progress");

        List<TimelapseFrame> frames = List.of(
                createFrame(imgPath, 200, 150, 400, 350, null));

        AtomicInteger lastCurrent = new AtomicInteger(0);
        AtomicInteger callCount = new AtomicInteger(0);

        TimelapseFaceAligner aligner = new TimelapseFaceAligner(256);
        aligner.alignFrames(frames, outputDir, (current, total) -> {
            lastCurrent.set(current);
            callCount.incrementAndGet();
            assertEquals(1, total);
        });

        assertEquals(1, callCount.get());
        assertEquals(1, lastCurrent.get());
    }

    @Test
    void testMissingImageSkipped() throws Exception {
        Path outputDir = tempDir.resolve("aligned_missing");

        TimelapseFrame frame = createFrame(
                tempDir.resolve("nonexistent.png"), 100, 100, 200, 200, null);

        TimelapseFaceAligner aligner = new TimelapseFaceAligner(256);
        List<Path> result = aligner.alignFrames(List.of(frame), outputDir, null);

        assertEquals(0, result.size()); // Missing image is skipped
    }

    @Test
    void testSmallSourceImage() throws Exception {
        // Image smaller than the face crop region
        Path imgPath = createTestImage("tiny.png", 100, 80, Color.YELLOW);
        Path outputDir = tempDir.resolve("aligned_tiny");

        TimelapseFrame frame = createFrame(imgPath, 10, 10, 90, 70, null);

        TimelapseFaceAligner aligner = new TimelapseFaceAligner(512);
        List<Path> result = aligner.alignFrames(List.of(frame), outputDir, null);

        assertEquals(1, result.size());
        BufferedImage aligned = ImageIO.read(result.get(0).toFile());
        assertEquals(512, aligned.getWidth());
    }
}
