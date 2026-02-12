package com.labelingvector;

import com.labelingvector.model.ImageMetadata;
import com.labelingvector.util.ImageUtils;
import org.junit.jupiter.api.Test;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for ImageUtils: cropping, resizing, quality/color analysis.
 */
class ImageUtilsTest {
    
    private BufferedImage createTestImage(int width, int height, Color color) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, width, height);
        g.dispose();
        return image;
    }
    
    private BufferedImage createGradientImage(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int r = (x * 255) / width;
                int g = (y * 255) / height;
                int b = 128;
                image.setRGB(x, y, (r << 16) | (g << 8) | b);
            }
        }
        return image;
    }
    
    @Test
    void testCenterCrop_80percent() {
        BufferedImage image = createTestImage(100, 100, Color.RED);
        BufferedImage cropped = ImageUtils.centerCrop(image, 0.8);
        
        assertEquals(80, cropped.getWidth());
        assertEquals(80, cropped.getHeight());
    }
    
    @Test
    void testCenterCrop_50percent() {
        BufferedImage image = createTestImage(200, 100, Color.BLUE);
        BufferedImage cropped = ImageUtils.centerCrop(image, 0.5);
        
        assertEquals(100, cropped.getWidth());
        assertEquals(50, cropped.getHeight());
    }
    
    @Test
    void testCenterCrop_fullSize() {
        BufferedImage image = createTestImage(100, 100, Color.GREEN);
        BufferedImage cropped = ImageUtils.centerCrop(image, 1.0);
        
        assertEquals(100, cropped.getWidth());
        assertEquals(100, cropped.getHeight());
    }
    
    @Test
    void testFitResize_landscape() {
        BufferedImage image = createTestImage(400, 200, Color.RED);
        BufferedImage resized = ImageUtils.fitResize(image, 100);
        
        assertEquals(100, resized.getWidth());
        assertEquals(50, resized.getHeight());
    }
    
    @Test
    void testFitResize_portrait() {
        BufferedImage image = createTestImage(200, 400, Color.RED);
        BufferedImage resized = ImageUtils.fitResize(image, 100);
        
        assertEquals(50, resized.getWidth());
        assertEquals(100, resized.getHeight());
    }
    
    @Test
    void testFitResize_square() {
        BufferedImage image = createTestImage(300, 300, Color.RED);
        BufferedImage resized = ImageUtils.fitResize(image, 100);
        
        assertEquals(100, resized.getWidth());
        assertEquals(100, resized.getHeight());
    }
    
    @Test
    void testResize_exactDimensions() {
        BufferedImage image = createTestImage(400, 300, Color.RED);
        BufferedImage resized = ImageUtils.resize(image, 200, 150);
        
        assertEquals(200, resized.getWidth());
        assertEquals(150, resized.getHeight());
    }
    
    @Test
    void testResize_upscale() {
        BufferedImage image = createTestImage(50, 50, Color.RED);
        BufferedImage resized = ImageUtils.resize(image, 200, 200);
        
        assertEquals(200, resized.getWidth());
        assertEquals(200, resized.getHeight());
    }
    
    @Test
    void testGenerateCrops_count() {
        BufferedImage image = createTestImage(400, 300, Color.RED);
        List<BufferedImage> crops = ImageUtils.generateCrops(image);
        
        assertEquals(12, crops.size());
    }
    
    @Test
    void testGenerateCrops_firstIsOriginal() {
        BufferedImage image = createTestImage(400, 300, Color.RED);
        List<BufferedImage> crops = ImageUtils.generateCrops(image);
        
        assertSame(image, crops.get(0));
    }
    
    @Test
    void testGenerateCrops_secondIsCenterCrop() {
        BufferedImage image = createTestImage(400, 300, Color.RED);
        List<BufferedImage> crops = ImageUtils.generateCrops(image);
        
        assertEquals(320, crops.get(1).getWidth());
        assertEquals(240, crops.get(1).getHeight());
    }
    
    @Test
    void testGenerateCrops_allNonZeroDimensions() {
        BufferedImage image = createTestImage(400, 300, Color.RED);
        List<BufferedImage> crops = ImageUtils.generateCrops(image);
        
        for (int i = 0; i < crops.size(); i++) {
            assertTrue(crops.get(i).getWidth() > 0, "Crop " + i + " width should be > 0");
            assertTrue(crops.get(i).getHeight() > 0, "Crop " + i + " height should be > 0");
        }
    }
    
    @Test
    void testComputeQualityStats_brightImage() {
        BufferedImage image = createTestImage(100, 100, Color.WHITE);
        ImageMetadata.QualityStats stats = ImageUtils.computeQualityStats(image);
        
        assertTrue(stats.getBrightness() > 0.9, "White image should have high brightness");
        assertTrue(stats.getContrast() < 0.1, "Uniform image should have low contrast");
    }
    
    @Test
    void testComputeQualityStats_darkImage() {
        BufferedImage image = createTestImage(100, 100, Color.BLACK);
        ImageMetadata.QualityStats stats = ImageUtils.computeQualityStats(image);
        
        assertTrue(stats.getBrightness() < 0.1, "Black image should have low brightness");
    }
    
    @Test
    void testComputeQualityStats_gradientImage() {
        BufferedImage image = createGradientImage(100, 100);
        ImageMetadata.QualityStats stats = ImageUtils.computeQualityStats(image);
        
        assertTrue(stats.getBrightness() > 0.2 && stats.getBrightness() < 0.8,
            "Gradient should have medium brightness");
        assertTrue(stats.getContrast() > 0.1, "Gradient should have some contrast");
    }
    
    @Test
    void testComputeQualityStats_sharpnessRange() {
        BufferedImage image = createGradientImage(200, 200);
        ImageMetadata.QualityStats stats = ImageUtils.computeQualityStats(image);
        
        assertTrue(stats.getSharpness() >= 0.0 && stats.getSharpness() <= 1.0,
            "Sharpness should be between 0 and 1");
        assertTrue(stats.getBlurScore() >= 0.0 && stats.getBlurScore() <= 1.0,
            "Blur score should be between 0 and 1");
        assertEquals(1.0, stats.getSharpness() + stats.getBlurScore(), 0.0001,
            "Sharpness + blur should equal 1.0");
    }
    
    @Test
    void testComputeColorStats_redImage() {
        BufferedImage image = createTestImage(100, 100, Color.RED);
        ImageMetadata.ColorStats stats = ImageUtils.computeColorStats(image);
        
        assertNotNull(stats.getDominantColors());
        assertFalse(stats.getDominantColors().isEmpty());
        assertTrue(stats.isColorful(), "Pure red should be colorful");
        assertFalse(stats.isMonochrome(), "Pure red should not be monochrome");
    }
    
    @Test
    void testComputeColorStats_grayImage() {
        BufferedImage image = createTestImage(100, 100, Color.GRAY);
        ImageMetadata.ColorStats stats = ImageUtils.computeColorStats(image);
        
        assertFalse(stats.isColorful(), "Gray should not be colorful");
        assertTrue(stats.isMonochrome(), "Gray should be monochrome");
    }
    
    @Test
    void testComputeColorStats_dominantColorsMax5() {
        BufferedImage image = createGradientImage(100, 100);
        ImageMetadata.ColorStats stats = ImageUtils.computeColorStats(image);
        
        assertTrue(stats.getDominantColors().size() <= 5,
            "Should return at most 5 dominant colors");
    }
    
    @Test
    void testComputeColorStats_percentagesSum() {
        BufferedImage image = createTestImage(100, 100, Color.BLUE);
        ImageMetadata.ColorStats stats = ImageUtils.computeColorStats(image);
        
        double totalPercentage = stats.getDominantColors().stream()
            .mapToDouble(ImageMetadata.DominantColor::getPercentage)
            .sum();
        assertTrue(totalPercentage <= 1.01, "Total percentage should not exceed 100%");
    }
}
