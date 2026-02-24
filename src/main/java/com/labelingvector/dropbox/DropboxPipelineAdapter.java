package com.labelingvector.dropbox;

import com.labelingvector.clip.ClipModel;
import com.labelingvector.clip.SimilarityScorer;
import com.labelingvector.clip.TextEmbeddings;
import com.labelingvector.model.Cluster;
import com.labelingvector.model.ImageMetadata;
import com.labelingvector.model.Photo;
import com.labelingvector.service.*;
import com.labelingvector.util.ImageUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Bridges Dropbox-synced thumbnails into the existing labeling pipeline.
 * 
 * Flow:
 *   1. Load cached thumbnails as BufferedImages
 *   2. Run through ClipModel → embeddings
 *   3. Score against TextEmbeddings → tags
 *   4. PostProcess → normalized tags
 *   5. Group into clusters (by Dropbox folder path + time)
 *   6. Score event types → titles
 *   7. Store results back to SQLite
 *
 * The existing LabelingService, EventTypeScorer, ClusterDescriptionService
 * are reused unchanged.
 */
public class DropboxPipelineAdapter {

    private static final Logger logger = LoggerFactory.getLogger(DropboxPipelineAdapter.class);

    /** Dropbox client_modified is always UTC; convert to user's home timezone for clustering. */
    private static final ZoneId HOME_TIMEZONE = ZoneId.of("Europe/Brussels");

    private final DropboxDatabase db;
    private final ClipModel clipModel;
    private final TextEmbeddings textEmbeddings;
    private final LabelingService labelingService;
    private final EventTypeScorer eventTypeScorer;
    private final ClusterDescriptionService descriptionService;
    private final ClusteringService clusteringService;
    private final Path cacheDir;

    public DropboxPipelineAdapter(DropboxDatabase db, ClipModel clipModel,
                                   TextEmbeddings textEmbeddings,
                                   LabelingService labelingService,
                                   EventTypeScorer eventTypeScorer,
                                   ClusterDescriptionService descriptionService,
                                   ClusteringService clusteringService,
                                   Path cacheDir) {
        this.db = db;
        this.clipModel = clipModel;
        this.textEmbeddings = textEmbeddings;
        this.labelingService = labelingService;
        this.eventTypeScorer = eventTypeScorer;
        this.descriptionService = descriptionService;
        this.clusteringService = clusteringService;
        this.cacheDir = cacheDir;
    }

    /**
     * Create a ThumbEmbedder that uses the existing LabelingService pipeline.
     * This processes each thumbnail through the full CLIP + tagging pipeline,
     * not just raw embedding — so we get tags per photo.
     */
    public DropboxSyncService.ThumbEmbedder createEmbedder() {
        return thumbnailPath -> {
            // Load thumbnail as BufferedImage
            BufferedImage image = ImageUtils.loadImage(thumbnailPath);
            if (image == null) {
                throw new Exception("Failed to load thumbnail: " + thumbnailPath);
            }

            // Create a temporary Photo object for the labeling pipeline
            Photo tempPhoto = new Photo(thumbnailPath);
            logger.debug("[EMBEDDER] Processing thumbnail: {} ({}x{})", thumbnailPath.getFileName(), image.getWidth(), image.getHeight());

            // Run through full labeling pipeline (same as local folder processing)
            long labelStart = System.currentTimeMillis();
            ImageMetadata metadata = labelingService.processPhoto(tempPhoto);
            tempPhoto.setMetadata(metadata);
            logger.debug("[EMBEDDER] Labeling done in {}ms: tags={}, scenes={}, objects={}, activities={}",
                    System.currentTimeMillis() - labelStart,
                    metadata.getTopTags().size(), metadata.getScenes().size(),
                    metadata.getObjects().size(), metadata.getActivities().size());

            // Also generate the raw embedding for storage
            BufferedImage centerCrop = ImageUtils.centerCrop(image, 0.8);
            BufferedImage fitResize = ImageUtils.fitResize(image, 224);
            float[] e1 = clipModel.embedImage(centerCrop);
            float[] e2 = clipModel.embedImage(fitResize);
            float[] globalEmb = SimilarityScorer.averageAndNormalize(e1, e2);

            // Store the metadata as JSON alongside the embedding
            // (we'll retrieve it later for clustering)
            storePhotoMetadata(thumbnailPath, tempPhoto);

            return globalEmb;
        };
    }

    /**
     * After all embeddings are computed, cluster using the EXISTING
     * ClusteringService (time + geo proximity), then run event type
     * scoring + title generation on each cluster.
     *
     * This loads both EMBED_OK and CLUSTERED items so a re-run
     * never requires re-computing thumbnails or embeddings.
     */
    public List<Cluster> clusterAndLabel() throws SQLException {
        logger.info("========== CLUSTER AND LABEL START ==========");

        // Load all items that have embeddings (both new and previously clustered)
        List<DropboxDatabase.DropboxItem> embedOk = db.getItemsByStatus("EMBED_OK");
        List<DropboxDatabase.DropboxItem> clustered = db.getItemsByStatus("CLUSTERED");
        List<DropboxDatabase.DropboxItem> allItems = new ArrayList<>(embedOk);
        allItems.addAll(clustered);

        logger.info("[CLUSTER] Loaded {} items (EMBED_OK={}, CLUSTERED={})",
                allItems.size(), embedOk.size(), clustered.size());

        if (allItems.isEmpty()) {
            logger.info("No items with embeddings to cluster");
            return Collections.emptyList();
        }

        // Build Photo objects with timestamp + GPS + cached metadata
        // IMPORTANT: Photos without a valid timestamp are SKIPPED (not added to any cluster)
        List<Photo> photos = new ArrayList<>();
        Map<Photo, String> photoToDropboxId = new HashMap<>();
        int withTimestamp = 0, withGps = 0, withMeta = 0, skippedNoTimestamp = 0;

        for (DropboxDatabase.DropboxItem item : allItems) {
            String thumbPath = db.getThumbPath(item.dropboxId);
            if (thumbPath == null) continue;

            // Parse timestamp from Dropbox client_modified date (UTC → Brussels local time)
            LocalDateTime localDt = null;
            if (item.modified != null) {
                try {
                    // Dropbox client_modified is always UTC (ends with 'Z')
                    Instant utcInstant = Instant.parse(item.modified);
                    ZonedDateTime brusselsTime = utcInstant.atZone(HOME_TIMEZONE);
                    localDt = brusselsTime.toLocalDateTime();
                } catch (Exception e) {
                    logger.trace("Failed to parse timestamp '{}' for {}", item.modified, item.name);
                }
            }

            // Skip photos without a valid timestamp — they would corrupt clustering
            if (localDt == null) {
                skippedNoTimestamp++;
                logger.debug("[CLUSTER] Skipping {} — no valid timestamp", item.name);
                continue;
            }

            Photo photo = new Photo(Path.of(thumbPath));
            photo.setTimestamp(localDt);
            withTimestamp++;

            // Extract GPS from media_info_json if present
            if (item.mediaInfoJson != null && !item.mediaInfoJson.isEmpty()) {
                try {
                    extractGps(photo, item.mediaInfoJson);
                    if (photo.hasGps()) withGps++;
                } catch (Exception e) {
                    logger.trace("Failed to parse GPS from media_info for {}", item.name);
                }
            }

            // Load cached metadata (tags, scenes, objects, activities) from JSON
            ImageMetadata metadata = loadPhotoMetadata(Path.of(thumbPath));
            if (metadata != null) {
                photo.setMetadata(metadata);
                withMeta++;
            }

            photos.add(photo);
            photoToDropboxId.put(photo, item.dropboxId);
        }

        logger.info("[CLUSTER] Built {} Photo objects: {} with timestamps, {} with GPS, {} with metadata, {} skipped (no timestamp)",
                photos.size(), withTimestamp, withGps, withMeta, skippedNoTimestamp);
        logger.info("[CLUSTER] Timestamps converted from UTC to {} (e.g. UTC+1 winter, UTC+2 summer)",
                HOME_TIMEZONE);
        // Debug: write timezone conversion samples to a file for verification
        try {
            Path debugFile = Path.of(System.getProperty("user.home"), ".labeling-vector", "dropbox-cache", "tz_debug.txt");
            java.util.List<String> debugLines = new java.util.ArrayList<>();
            debugLines.add("Timezone debug - " + java.time.Instant.now());
            debugLines.add("HOME_TIMEZONE = " + HOME_TIMEZONE);
            debugLines.add("Total photos built: " + photos.size());
            debugLines.add("");
            // Log specific test cases
            for (DropboxDatabase.DropboxItem dbgItem : allItems) {
                if (dbgItem.name != null && (dbgItem.name.contains("20190806_120436") || dbgItem.name.contains("20190805_203107"))) {
                    String utcStr = dbgItem.modified;
                    Instant utc = Instant.parse(utcStr);
                    ZonedDateTime bru = utc.atZone(HOME_TIMEZONE);
                    LocalDateTime loc = bru.toLocalDateTime();
                    debugLines.add(String.format("ITEM: %s | DB modified=%s | UTC=%s | Brussels=%s | LocalDt=%s",
                            dbgItem.name, utcStr, utc, bru, loc));
                }
            }
            debugLines.add("");
            // Log first 10 photos
            for (int dbgI = 0; dbgI < Math.min(10, photos.size()); dbgI++) {
                Photo dbgP = photos.get(dbgI);
                debugLines.add(String.format("Photo[%d] file=%s timestamp=%s", dbgI, dbgP.getFileName(), dbgP.getTimestamp()));
            }
            java.nio.file.Files.write(debugFile, debugLines);
            logger.info("[CLUSTER-DEBUG] Wrote timezone debug to {}", debugFile);
        } catch (Exception dbgEx) {
            logger.warn("[CLUSTER-DEBUG] Failed to write debug file: {}", dbgEx.getMessage());
        }

        // --- Use the EXISTING ClusteringService (time + geo proximity) ---
        List<Cluster> clusters = clusteringService.clusterByTimestamp(photos);
        logger.info("[CLUSTER] ClusteringService produced {} clusters from {} photos",
                clusters.size(), photos.size());

        // Score and title each cluster using the existing pipeline
        for (Cluster cluster : clusters) {
            try {
                EventTypeScorer.WeightResult weightResult = eventTypeScorer.computeNormalizedWeights(cluster);
                Map<String, Double> scores = eventTypeScorer.scoreEventTypes(
                        weightResult.weightedTags, weightResult);
                cluster.setEventTypeScores(scores);

                // Generate title using existing ClusterDescriptionService
                descriptionService.describeCluster(cluster);

                logger.info("[CLUSTER] Cluster {} '{}': {} photos, time={} → {}",
                        cluster.getId(), cluster.getLabel(), cluster.getPhotoCount(),
                        cluster.getStartTime(), cluster.getEndTime());
            } catch (Exception e) {
                logger.warn("Failed to score/title cluster {}: {}", cluster.getId(), e.getMessage(), e);
                cluster.setLabel("Cluster " + cluster.getId());
            }
        }

        // Update all items in DB to CLUSTERED status
        for (Photo photo : photos) {
            String dbId = photoToDropboxId.get(photo);
            if (dbId != null) {
                db.updateItemStatus(dbId, "CLUSTERED");
            }
        }
        db.commit();

        logger.info("========== CLUSTER AND LABEL COMPLETE ==========");
        logger.info("[CLUSTER] {} clusters created from {} photos", clusters.size(), photos.size());
        // Debug: dump all cluster contents to file for investigation
        try {
            Path dumpFile = Path.of(System.getProperty("user.home"), ".labeling-vector", "dropbox-cache", "cluster_dump.txt");
            java.util.List<String> lines = new java.util.ArrayList<>();
            lines.add("Cluster dump - " + java.time.Instant.now());
            lines.add("Total clusters: " + clusters.size());
            lines.add("");
            for (Cluster c : clusters) {
                lines.add(String.format("=== CLUSTER %d '%s' — %d photos (%s → %s) ===",
                        c.getId(), c.getLabel(), c.getPhotoCount(), c.getStartTime(), c.getEndTime()));
                for (Photo p : c.getPhotos()) {
                    String dbxId = photoToDropboxId.get(p);
                    lines.add(String.format("  %s | ts=%s | dbxId=%s", p.getFileName(), p.getTimestamp(), dbxId));
                }
                lines.add("");
            }
            java.nio.file.Files.write(dumpFile, lines);
            logger.info("[CLUSTER-DEBUG] Wrote cluster dump to {}", dumpFile);
        } catch (Exception dumpEx) {
            logger.warn("[CLUSTER-DEBUG] Failed to write cluster dump: {}", dumpEx.getMessage());
        }
        for (Cluster c : clusters) {
            logger.info("[CLUSTER]   #{} '{}' — {} photos ({} → {})",
                    c.getId(), c.getLabel(), c.getPhotoCount(), c.getStartTime(), c.getEndTime());
        }
        return clusters;
    }

    // --- Helpers ---

    /**
     * Extract GPS latitude/longitude from Dropbox media_info JSON.
     * Structure: {"metadata": {"location": {"latitude": ..., "longitude": ...}}}
     */
    private void extractGps(Photo photo, String mediaInfoJson) {
        com.google.gson.Gson gson = new com.google.gson.Gson();
        JsonObject root = gson.fromJson(mediaInfoJson, JsonObject.class);
        if (root.has("metadata")) {
            JsonObject meta = root.getAsJsonObject("metadata");
            if (meta.has("location")) {
                JsonObject loc = meta.getAsJsonObject("location");
                if (loc.has("latitude") && loc.has("longitude")) {
                    photo.setLatitude(loc.get("latitude").getAsDouble());
                    photo.setLongitude(loc.get("longitude").getAsDouble());
                }
            }
        }
    }

    /**
     * Store photo metadata as a JSON file next to the thumbnail.
     */
    private void storePhotoMetadata(Path thumbnailPath, Photo photo) {
        try {
            if (photo.getMetadata() == null) return;
            Path metaPath = thumbnailPath.resolveSibling(
                    thumbnailPath.getFileName().toString().replace(".jpg", "_meta.json"));
            com.google.gson.Gson gson = new com.google.gson.Gson();
            java.nio.file.Files.writeString(metaPath, gson.toJson(photo.getMetadata()));
        } catch (Exception e) {
            logger.debug("Failed to store metadata for {}: {}", thumbnailPath, e.getMessage());
        }
    }

    /**
     * Load photo metadata from the JSON file next to the thumbnail.
     */
    private ImageMetadata loadPhotoMetadata(Path thumbnailPath) {
        try {
            Path metaPath = thumbnailPath.resolveSibling(
                    thumbnailPath.getFileName().toString().replace(".jpg", "_meta.json"));
            if (!java.nio.file.Files.exists(metaPath)) return null;
            String json = java.nio.file.Files.readString(metaPath);
            return new com.google.gson.Gson().fromJson(json, ImageMetadata.class);
        } catch (Exception e) {
            logger.debug("Failed to load metadata for {}: {}", thumbnailPath, e.getMessage());
            return null;
        }
    }
}
