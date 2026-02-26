package com.labelingvector.timelapse;

import org.junit.jupiter.api.*;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for TimelapseColorNormalizer (Stage 3).
 * Creates synthetic images with known colors and verifies normalization behavior.
 */
class TimelapseColorNormalizerTest {

    private BufferedImage createSolidImage(int w, int h, Color color) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = img.createGraphics();
        g2.setColor(color);
        g2.fillRect(0, 0, w, h);
        g2.dispose();
        return img;
    }

    private BufferedImage createGradientImage(int w, int h, Color from, Color to) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = img.createGraphics();
        g2.setPaint(new GradientPaint(0, 0, from, w, h, to));
        g2.fillRect(0, 0, w, h);
        g2.dispose();
        return img;
    }

    private double[] getAverageRGB(BufferedImage img) {
        long rSum = 0, gSum = 0, bSum = 0;
        int count = img.getWidth() * img.getHeight();
        for (int y = 0; y < img.getHeight(); y++) {
            for (int x = 0; x < img.getWidth(); x++) {
                int rgb = img.getRGB(x, y);
                rSum += (rgb >> 16) & 0xFF;
                gSum += (rgb >> 8) & 0xFF;
                bSum += rgb & 0xFF;
            }
        }
        return new double[]{(double) rSum / count, (double) gSum / count, (double) bSum / count};
    }

    @Test
    void testEmptySequence() {
        TimelapseColorNormalizer normalizer = new TimelapseColorNormalizer();
        List<BufferedImage> empty = new ArrayList<>();
        normalizer.normalizeSequence(empty); // Should not throw
        assertTrue(empty.isEmpty());
    }

    @Test
    void testSingleFrame() {
        TimelapseColorNormalizer normalizer = new TimelapseColorNormalizer();
        BufferedImage img = createSolidImage(200, 200, Color.RED);
        List<BufferedImage> frames = List.of(img);
        // Single frame normalization — target stats = frame stats, so it should be near-identity
        normalizer.normalizeSequence(new ArrayList<>(frames));
    }

    @Test
    void testNormalizationReducesDifference() {
        TimelapseColorNormalizer normalizer = new TimelapseColorNormalizer();

        // Create frames with very different brightness
        BufferedImage dark = createSolidImage(200, 200, new Color(40, 40, 40));
        BufferedImage mid = createSolidImage(200, 200, new Color(128, 128, 128));
        BufferedImage bright = createSolidImage(200, 200, new Color(220, 220, 220));

        double[] darkBefore = getAverageRGB(dark);
        double[] brightBefore = getAverageRGB(bright);
        double diffBefore = Math.abs(darkBefore[0] - brightBefore[0]);

        List<BufferedImage> frames = new ArrayList<>(List.of(dark, mid, bright));
        normalizer.normalizeSequence(frames);

        double[] darkAfter = getAverageRGB(frames.get(0));
        double[] brightAfter = getAverageRGB(frames.get(2));
        double diffAfter = Math.abs(darkAfter[0] - brightAfter[0]);

        // After normalization, the brightness difference should be smaller
        assertTrue(diffAfter < diffBefore,
                "Brightness diff should decrease: before=" + diffBefore + " after=" + diffAfter);
    }

    @Test
    void testIdenticalFramesUnchanged() {
        TimelapseColorNormalizer normalizer = new TimelapseColorNormalizer();

        Color testColor = new Color(150, 100, 80);
        List<BufferedImage> frames = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            frames.add(createSolidImage(200, 200, testColor));
        }

        double[] before = getAverageRGB(frames.get(0));
        normalizer.normalizeSequence(frames);
        double[] after = getAverageRGB(frames.get(0));

        // Identical frames → target stats match source stats → minimal change
        assertEquals(before[0], after[0], 3.0, "Red channel should barely change");
        assertEquals(before[1], after[1], 3.0, "Green channel should barely change");
        assertEquals(before[2], after[2], 3.0, "Blue channel should barely change");
    }

    @Test
    void testOutputPixelsValidRange() {
        TimelapseColorNormalizer normalizer = new TimelapseColorNormalizer();

        List<BufferedImage> frames = new ArrayList<>();
        frames.add(createSolidImage(100, 100, new Color(10, 10, 10)));
        frames.add(createSolidImage(100, 100, new Color(245, 245, 245)));
        frames.add(createGradientImage(100, 100, Color.RED, Color.BLUE));

        normalizer.normalizeSequence(frames);

        // All pixels should be in valid [0, 255] range
        for (BufferedImage img : frames) {
            for (int y = 0; y < img.getHeight(); y++) {
                for (int x = 0; x < img.getWidth(); x++) {
                    int rgb = img.getRGB(x, y);
                    int r = (rgb >> 16) & 0xFF;
                    int g = (rgb >> 8) & 0xFF;
                    int b = rgb & 0xFF;
                    assertTrue(r >= 0 && r <= 255, "Red out of range: " + r);
                    assertTrue(g >= 0 && g <= 255, "Green out of range: " + g);
                    assertTrue(b >= 0 && b <= 255, "Blue out of range: " + b);
                }
            }
        }
    }

    @Test
    void testImageSizePreserved() {
        TimelapseColorNormalizer normalizer = new TimelapseColorNormalizer();
        int w = 300, h = 250;

        List<BufferedImage> frames = new ArrayList<>();
        frames.add(createSolidImage(w, h, Color.CYAN));
        frames.add(createSolidImage(w, h, Color.MAGENTA));

        normalizer.normalizeSequence(frames);

        for (BufferedImage img : frames) {
            assertEquals(w, img.getWidth());
            assertEquals(h, img.getHeight());
        }
    }

    @Test
    void testColorCastReduction() {
        TimelapseColorNormalizer normalizer = new TimelapseColorNormalizer();

        // One frame has strong warm cast, one neutral, one cool cast
        BufferedImage warm = createSolidImage(200, 200, new Color(200, 140, 100));
        BufferedImage neutral = createSolidImage(200, 200, new Color(150, 150, 150));
        BufferedImage cool = createSolidImage(200, 200, new Color(100, 140, 200));

        List<BufferedImage> frames = new ArrayList<>(List.of(warm, neutral, cool));

        double[] warmBefore = getAverageRGB(warm);
        double warmCastBefore = warmBefore[0] - warmBefore[2]; // R-B difference

        normalizer.normalizeSequence(frames);

        double[] warmAfter = getAverageRGB(frames.get(0));
        double warmCastAfter = warmAfter[0] - warmAfter[2];

        // The warm cast should be reduced (R-B difference smaller)
        assertTrue(Math.abs(warmCastAfter) < Math.abs(warmCastBefore),
                "Color cast should be reduced: before=" + warmCastBefore + " after=" + warmCastAfter);
    }
}
