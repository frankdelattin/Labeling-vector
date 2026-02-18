package com.labelingvector.util;

import com.labelingvector.model.ImageMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.drew.imaging.ImageMetadataReader;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifThumbnailDirectory;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Image processing utilities for cropping, resizing, and quality analysis.
 */
public class ImageUtils {
    
    private static final Logger logger = LoggerFactory.getLogger(ImageUtils.class);
    
    private ImageUtils() {}
    
    /**
     * Load an image from file path.
     * Supports HEIC/HEIF via Openize decoder, all other formats via ImageIO.
     */
    public static BufferedImage loadImage(Path path) throws IOException {
        logger.debug("Loading image: {}", path.getFileName());
        String name = path.getFileName().toString().toLowerCase();
        
        // Try HEIC decoder for .heic/.heif files
        if (name.endsWith(".heic") || name.endsWith(".heif")) {
            return loadHeicImage(path);
        }
        
        BufferedImage image = ImageIO.read(path.toFile());
        if (image == null) {
            logger.error("ImageIO returned null for: {}", path);
            throw new IOException("Failed to load image: " + path);
        }
        logger.debug("Image loaded: {}x{} ({})", image.getWidth(), image.getHeight(), path.getFileName());
        return image;
    }
    
    /**
     * Load a HEIC/HEIF image by converting to JPEG via external tools.
     * Tries: ImageMagick → ffmpeg → Windows PowerShell BitmapDecoder.
     * Ported from agenda-diary ThumbnailService.
     */
    private static BufferedImage loadHeicImage(Path path) throws IOException {
        File heicFile = path.toFile();
        File tempJpg = Files.createTempFile("heic_conv_", ".jpg").toFile();
        
        try {
            // Try ImageMagick first (most reliable)
            if (tryImageMagickConvert(heicFile, tempJpg)) {
                return loadConvertedFile(tempJpg, path);
            }
            
            // Try ffmpeg as fallback
            if (tryFfmpegConvert(heicFile, tempJpg)) {
                return loadConvertedFile(tempJpg, path);
            }
            
            // Try Windows BitmapDecoder via PowerShell
            if (tryWindowsBitmapDecoder(heicFile, tempJpg)) {
                return loadConvertedFile(tempJpg, path);
            }
            
            throw new IOException("Could not convert HEIC file (install ImageMagick for best support): " + path);
        } finally {
            tempJpg.delete();
        }
    }
    
    private static BufferedImage loadConvertedFile(File jpgFile, Path originalPath) throws IOException {
        if (jpgFile.exists() && jpgFile.length() > 0) {
            BufferedImage img = ImageIO.read(jpgFile);
            if (img != null) {
                logger.debug("HEIC converted and loaded: {}x{} ({})", img.getWidth(), img.getHeight(), originalPath.getFileName());
                return img;
            }
        }
        throw new IOException("Converted HEIC file is empty or unreadable: " + originalPath);
    }
    
    private static boolean tryImageMagickConvert(File heicFile, File outputJpg) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                "magick", "convert", heicFile.getAbsolutePath(), outputJpg.getAbsolutePath()
            );
            pb.redirectErrorStream(true);
            Process process = pb.start();
            boolean completed = process.waitFor(15, TimeUnit.SECONDS);
            if (!completed) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0 && outputJpg.exists();
        } catch (Exception e) {
            return false;
        }
    }
    
    private static boolean tryFfmpegConvert(File heicFile, File outputJpg) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                "ffmpeg", "-y", "-i", heicFile.getAbsolutePath(), "-vframes", "1", outputJpg.getAbsolutePath()
            );
            pb.redirectErrorStream(true);
            Process process = pb.start();
            boolean completed = process.waitFor(15, TimeUnit.SECONDS);
            if (!completed) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0 && outputJpg.exists();
        } catch (Exception e) {
            return false;
        }
    }
    
    private static boolean tryWindowsBitmapDecoder(File heicFile, File outputJpg) {
        try {
            String inputPath = heicFile.getAbsolutePath();
            String outputPath = outputJpg.getAbsolutePath();
            
            ProcessBuilder pb = new ProcessBuilder(
                "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command",
                "Add-Type -AssemblyName PresentationCore; " +
                "$inputFile = [System.IO.FileInfo]::new('" + inputPath.replace("'", "''") + "'); " +
                "$outputFile = '" + outputPath.replace("'", "''") + "'; " +
                "try { " +
                "$stream = $inputFile.OpenRead(); " +
                "$decoder = [System.Windows.Media.Imaging.BitmapDecoder]::Create($stream, " +
                "[System.Windows.Media.Imaging.BitmapCreateOptions]::PreservePixelFormat, " +
                "[System.Windows.Media.Imaging.BitmapCacheOption]::OnLoad); " +
                "$encoder = [System.Windows.Media.Imaging.JpegBitmapEncoder]::new(); " +
                "$encoder.Frames.Add([System.Windows.Media.Imaging.BitmapFrame]::Create($decoder.Frames[0])); " +
                "$outStream = [System.IO.File]::Create($outputFile); " +
                "$encoder.Save($outStream); " +
                "$outStream.Close(); " +
                "$stream.Close(); " +
                "} catch { Write-Error $_.Exception.Message; exit 1 }"
            );
            pb.redirectErrorStream(true);
            Process process = pb.start();
            
            // Consume output in a separate thread to prevent blocking
            Thread outputDrainer = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                    while (reader.readLine() != null) { /* drain */ }
                } catch (IOException ignored) {}
            });
            outputDrainer.setDaemon(true);
            outputDrainer.start();
            
            boolean completed = process.waitFor(30, TimeUnit.SECONDS);
            if (!completed) {
                process.destroyForcibly();
                outputDrainer.interrupt();
                logger.debug("HEIC PowerShell conversion timed out: {}", heicFile.getName());
                return false;
            }
            
            return process.exitValue() == 0 && outputJpg.exists() && outputJpg.length() > 0;
        } catch (Exception e) {
            logger.debug("HEIC PowerShell conversion failed: {}", e.getMessage());
            return false;
        }
    }
    
    /**
     * Load a small thumbnail for display purposes. For HEIC, converts to a small JPEG
     * instead of loading the full-resolution image. This saves massive amounts of memory.
     */
    public static BufferedImage loadThumbnail(Path path, int maxSize) throws IOException {
        String name = path.getFileName().toString().toLowerCase();
        
        if (name.endsWith(".heic") || name.endsWith(".heif")) {
            return loadHeicThumbnail(path, maxSize);
        }
        
        // For non-HEIC, use ImageIO with a small read
        BufferedImage full = ImageIO.read(path.toFile());
        if (full == null) {
            throw new IOException("Failed to load thumbnail: " + path);
        }
        if (full.getWidth() <= maxSize && full.getHeight() <= maxSize) {
            return full;
        }
        BufferedImage thumb = fitResize(full, maxSize);
        full.flush();
        return thumb;
    }
    
    private static BufferedImage loadHeicThumbnail(Path path, int maxSize) throws IOException {
        File heicFile = path.toFile();
        File tempJpg = Files.createTempFile("heic_thumb_", ".jpg").toFile();
        
        try {
            // Try ImageMagick with thumbnail flag (much faster, uses embedded thumbnail when available)
            if (tryImageMagickThumbnail(heicFile, tempJpg, maxSize)) {
                BufferedImage img = ImageIO.read(tempJpg);
                if (img != null) return img;
            }
            
            // Fallback: load full image and resize
            BufferedImage full = loadHeicImage(path);
            BufferedImage thumb = fitResize(full, maxSize);
            full.flush();
            return thumb;
        } finally {
            tempJpg.delete();
        }
    }
    
    private static boolean tryImageMagickThumbnail(File heicFile, File outputJpg, int maxSize) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                "magick", heicFile.getAbsolutePath(), "-thumbnail", maxSize + "x" + maxSize, outputJpg.getAbsolutePath()
            );
            pb.redirectErrorStream(true);
            Process process = pb.start();
            // Drain output
            Thread drainer = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                    while (r.readLine() != null) {}
                } catch (IOException ignored) {}
            });
            drainer.setDaemon(true);
            drainer.start();
            boolean completed = process.waitFor(10, TimeUnit.SECONDS);
            if (!completed) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0 && outputJpg.exists() && outputJpg.length() > 0;
        } catch (Exception e) {
            return false;
        }
    }
    
    /**
     * Center crop an image by a factor (e.g., 0.8 = 80% of original).
     */
    public static BufferedImage centerCrop(BufferedImage image, double factor) {
        int newWidth = (int) (image.getWidth() * factor);
        int newHeight = (int) (image.getHeight() * factor);
        int x = (image.getWidth() - newWidth) / 2;
        int y = (image.getHeight() - newHeight) / 2;
        
        return image.getSubimage(x, y, newWidth, newHeight);
    }
    
    /**
     * Resize image to fit within target size while maintaining aspect ratio.
     */
    public static BufferedImage fitResize(BufferedImage image, int targetSize) {
        int width = image.getWidth();
        int height = image.getHeight();
        
        double scale;
        if (width > height) {
            scale = (double) targetSize / width;
        } else {
            scale = (double) targetSize / height;
        }
        
        int newWidth = (int) (width * scale);
        int newHeight = (int) (height * scale);
        
        BufferedImage resized = new BufferedImage(newWidth, newHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = resized.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(image, 0, 0, newWidth, newHeight, null);
        g.dispose();
        
        return resized;
    }
    
    /**
     * Resize image to exact dimensions.
     */
    public static BufferedImage resize(BufferedImage image, int width, int height) {
        BufferedImage resized = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = resized.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(image, 0, 0, width, height, null);
        g.dispose();
        return resized;
    }
    
    /**
     * Generate 13 crops for detailed object detection.
     */
    public static List<BufferedImage> generateCrops(BufferedImage image) {
        logger.debug("Generating 13 crops from {}x{} image", image.getWidth(), image.getHeight());
        List<BufferedImage> crops = new ArrayList<>();
        int w = image.getWidth();
        int h = image.getHeight();
        
        crops.add(image);
        crops.add(centerCrop(image, 0.8));
        
        int qw = (int) (w * 0.6);
        int qh = (int) (h * 0.6);
        crops.add(image.getSubimage(0, 0, qw, qh));
        crops.add(image.getSubimage(w - qw, 0, qw, qh));
        crops.add(image.getSubimage(0, h - qh, qw, qh));
        crops.add(image.getSubimage(w - qw, h - qh, qw, qh));
        
        int tw = (int) (w * 0.4);
        crops.add(image.getSubimage(0, 0, tw, h));
        crops.add(image.getSubimage((w - tw) / 2, 0, tw, h));
        crops.add(image.getSubimage(w - tw, 0, tw, h));
        
        int th = (int) (h * 0.4);
        crops.add(image.getSubimage(0, 0, w, th));
        crops.add(image.getSubimage(0, (h - th) / 2, w, th));
        crops.add(image.getSubimage(0, h - th, w, th));
        
        logger.debug("Generated {} crops", crops.size());
        return crops;
    }
    
    /**
     * Compute quality statistics for an image.
     */
    public static ImageMetadata.QualityStats computeQualityStats(BufferedImage image) {
        logger.debug("Computing quality stats for {}x{} image", image.getWidth(), image.getHeight());
        ImageMetadata.QualityStats stats = new ImageMetadata.QualityStats();
        
        BufferedImage small = fitResize(image, 100);
        int w = small.getWidth();
        int h = small.getHeight();
        
        double sumBrightness = 0;
        double sumBrightnessSq = 0;
        int pixelCount = w * h;
        
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = small.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                
                double brightness = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0;
                sumBrightness += brightness;
                sumBrightnessSq += brightness * brightness;
            }
        }
        
        double meanBrightness = sumBrightness / pixelCount;
        double variance = (sumBrightnessSq / pixelCount) - (meanBrightness * meanBrightness);
        double contrast = Math.sqrt(variance);
        
        stats.setBrightness(meanBrightness);
        stats.setContrast(Math.min(1.0, contrast * 2));
        
        double blurScore = computeBlurScore(small);
        stats.setBlurScore(blurScore);
        stats.setSharpness(1.0 - blurScore);
        
        logger.debug("Quality stats: brightness={}, contrast={}, blur={}, sharpness={}",
            String.format("%.3f", stats.getBrightness()), String.format("%.3f", stats.getContrast()),
            String.format("%.3f", stats.getBlurScore()), String.format("%.3f", stats.getSharpness()));
        return stats;
    }
    
    private static double computeBlurScore(BufferedImage image) {
        int w = image.getWidth();
        int h = image.getHeight();
        
        double sumLaplacian = 0;
        int count = 0;
        
        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                int center = getGray(image, x, y);
                int left = getGray(image, x - 1, y);
                int right = getGray(image, x + 1, y);
                int top = getGray(image, x, y - 1);
                int bottom = getGray(image, x, y + 1);
                
                int laplacian = Math.abs(4 * center - left - right - top - bottom);
                sumLaplacian += laplacian;
                count++;
            }
        }
        
        double avgLaplacian = sumLaplacian / count;
        double normalized = Math.min(1.0, avgLaplacian / 50.0);
        return 1.0 - normalized;
    }
    
    private static int getGray(BufferedImage image, int x, int y) {
        int rgb = image.getRGB(x, y);
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        return (int) (0.299 * r + 0.587 * g + 0.114 * b);
    }
    
    /**
     * Compute dominant colors using simple k-means clustering.
     */
    public static ImageMetadata.ColorStats computeColorStats(BufferedImage image) {
        logger.debug("Computing color stats for {}x{} image", image.getWidth(), image.getHeight());
        ImageMetadata.ColorStats stats = new ImageMetadata.ColorStats();
        
        BufferedImage small = fitResize(image, 50);
        int w = small.getWidth();
        int h = small.getHeight();
        
        Map<Integer, Integer> colorCounts = new HashMap<>();
        double totalSaturation = 0;
        int pixelCount = w * h;
        
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = small.getRGB(x, y);
                int quantized = quantizeColor(rgb);
                colorCounts.merge(quantized, 1, Integer::sum);
                
                totalSaturation += getSaturation(rgb);
            }
        }
        
        List<Map.Entry<Integer, Integer>> sorted = new ArrayList<>(colorCounts.entrySet());
        sorted.sort((a, b) -> b.getValue().compareTo(a.getValue()));
        
        List<ImageMetadata.DominantColor> dominantColors = new ArrayList<>();
        int topCount = Math.min(5, sorted.size());
        for (int i = 0; i < topCount; i++) {
            Map.Entry<Integer, Integer> entry = sorted.get(i);
            String hex = String.format("#%06X", entry.getKey() & 0xFFFFFF);
            double percentage = (double) entry.getValue() / pixelCount;
            dominantColors.add(new ImageMetadata.DominantColor(hex, percentage));
        }
        stats.setDominantColors(dominantColors);
        
        double avgSaturation = totalSaturation / pixelCount;
        stats.setColorful(avgSaturation > 0.3);
        stats.setMonochrome(avgSaturation < 0.1);
        
        logger.debug("Color stats: {} dominant colors, colorful={}, monochrome={}, avgSaturation={}",
            dominantColors.size(), stats.isColorful(), stats.isMonochrome(), String.format("%.3f", avgSaturation));
        return stats;
    }
    
    private static int quantizeColor(int rgb) {
        int r = ((rgb >> 16) & 0xFF) / 32 * 32;
        int g = ((rgb >> 8) & 0xFF) / 32 * 32;
        int b = (rgb & 0xFF) / 32 * 32;
        return (r << 16) | (g << 8) | b;
    }
    
    private static double getSaturation(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        
        if (max == 0) return 0;
        return (double) (max - min) / max;
    }
}
