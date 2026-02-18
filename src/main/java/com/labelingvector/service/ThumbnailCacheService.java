package com.labelingvector.service;

import com.labelingvector.model.Photo;
import com.labelingvector.util.ImageUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Generates and manages cached JPEG thumbnails for photos.
 * Thumbnails are stored in .labeling-cache/thumbnails/ inside the photo folder.
 * 
 * On first processing, each photo gets a small JPEG thumbnail generated.
 * On subsequent loads, PhotoTile reads from the cache instead of converting
 * HEIC on-the-fly, making cluster switching instant.
 */
public class ThumbnailCacheService {

    private static final Logger logger = LoggerFactory.getLogger(ThumbnailCacheService.class);

    private static final int THUMBNAIL_SIZE = 200;
    private static final float JPEG_QUALITY = 0.85f;

    private final ClusterCacheService cacheService;

    public ThumbnailCacheService(ClusterCacheService cacheService) {
        this.cacheService = cacheService;
    }

    /**
     * Generate a cached thumbnail for a single photo.
     * If the thumbnail already exists, this is a no-op.
     *
     * @return the path to the cached thumbnail, or null if generation failed
     */
    public Path generateThumbnail(Photo photo, Path photoFolder) {
        Path thumbDir = cacheService.getThumbnailDir(photoFolder);
        String thumbName = ClusterCacheService.getThumbFileName(photo.getFileName());
        Path thumbPath = thumbDir.resolve(thumbName);

        if (Files.exists(thumbPath)) {
            return thumbPath;
        }

        try {
            Files.createDirectories(thumbDir);

            BufferedImage thumbnail = ImageUtils.loadThumbnail(photo.getFilePath(), THUMBNAIL_SIZE);
            if (thumbnail != null) {
                ImageIO.write(thumbnail, "jpg", thumbPath.toFile());
                thumbnail.flush();
                logger.debug("Generated thumbnail: {} ({}x{})", thumbName,
                    thumbnail.getWidth(), thumbnail.getHeight());
                return thumbPath;
            }
        } catch (Exception e) {
            logger.warn("Failed to generate thumbnail for '{}': {}", photo.getFileName(), e.getMessage());
        }
        return null;
    }

    /**
     * Generate thumbnails for all photos in a list.
     * Skips photos that already have cached thumbnails.
     *
     * @return number of thumbnails generated (not counting already cached)
     */
    public int generateThumbnails(List<Photo> photos, Path photoFolder) {
        Path thumbDir = cacheService.getThumbnailDir(photoFolder);
        try {
            Files.createDirectories(thumbDir);
        } catch (IOException e) {
            logger.error("Failed to create thumbnail directory: {}", e.getMessage());
            return 0;
        }

        int generated = 0;
        int skipped = 0;
        int failed = 0;

        for (Photo photo : photos) {
            String thumbName = ClusterCacheService.getThumbFileName(photo.getFileName());
            Path thumbPath = thumbDir.resolve(thumbName);

            if (Files.exists(thumbPath)) {
                skipped++;
                continue;
            }

            try {
                BufferedImage thumbnail = ImageUtils.loadThumbnail(photo.getFilePath(), THUMBNAIL_SIZE);
                if (thumbnail != null) {
                    ImageIO.write(thumbnail, "jpg", thumbPath.toFile());
                    thumbnail.flush();
                    generated++;
                } else {
                    failed++;
                }
            } catch (Exception e) {
                logger.warn("Failed to generate thumbnail for '{}': {}", photo.getFileName(), e.getMessage());
                failed++;
            }
        }

        logger.info("Thumbnail generation: {} generated, {} cached, {} failed (total: {})",
            generated, skipped, failed, photos.size());
        return generated;
    }

    /**
     * Get the cached thumbnail path for a photo, or null if not cached.
     */
    public Path getCachedThumbnail(Photo photo, Path photoFolder) {
        Path thumbDir = cacheService.getThumbnailDir(photoFolder);
        String thumbName = ClusterCacheService.getThumbFileName(photo.getFileName());
        Path thumbPath = thumbDir.resolve(thumbName);
        return Files.exists(thumbPath) ? thumbPath : null;
    }

    /**
     * Check if a thumbnail exists in the cache for a given photo.
     */
    public boolean hasCachedThumbnail(Photo photo, Path photoFolder) {
        return getCachedThumbnail(photo, photoFolder) != null;
    }

    /**
     * Delete all cached thumbnails for a photo folder.
     */
    public void clearThumbnails(Path photoFolder) {
        Path thumbDir = cacheService.getThumbnailDir(photoFolder);
        if (!Files.exists(thumbDir)) return;

        try {
            long count = Files.list(thumbDir)
                .filter(p -> p.toString().endsWith(".jpg"))
                .peek(p -> {
                    try { Files.delete(p); } catch (IOException ignored) {}
                })
                .count();
            logger.info("Cleared {} cached thumbnails from {}", count, thumbDir);
        } catch (IOException e) {
            logger.error("Failed to clear thumbnails: {}", e.getMessage());
        }
    }
}
