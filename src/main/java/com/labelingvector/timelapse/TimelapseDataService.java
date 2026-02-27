package com.labelingvector.timelapse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Stage 1: Prepares face data for timelapse generation.
 *
 * Queries all faces for a given person cluster, reads timestamps,
 * sorts chronologically, deduplicates (one best face per source image),
 * and filters low-quality detections.
 */
public class TimelapseDataService {

    private static final Logger logger = LoggerFactory.getLogger(TimelapseDataService.class);

    /** Minimum face bbox width to include in timelapse (skip tiny/blurry faces). */
    private static final int MIN_FACE_WIDTH = 60;

    /** Minimum detection confidence to include. */
    private static final float MIN_CONFIDENCE = 0.65f;

    /** Cosine similarity threshold for visual dedup — frames above this are too similar. */
    private static final float VISUAL_DEDUP_SIM_THRESHOLD = 0.85f;


    private final Connection dbConnection;

    /** Cache: maps thumbnail hash filenames to original high-res image paths. */
    private Map<String, Path> thumbnailToOriginalMap;

    public TimelapseDataService(Connection dbConnection) {
        this.dbConnection = dbConnection;
        ensureSchemaColumns();
    }

    /**
     * Load all faces for a person, sorted chronologically, deduplicated per source image.
     *
     * @param clusterId the person cluster ID
     * @return chronologically ordered list of TimelapseFrame objects
     */
    public List<TimelapseFrame> loadFramesForPerson(int clusterId) throws SQLException {
        List<TimelapseFrame> allFaces = new ArrayList<>();

        // Determine which columns exist in the DB (old DBs may lack landmarks/photo_timestamp)
        boolean hasLandmarks = columnExists("face_images", "landmarks");
        boolean hasTimestamp = columnExists("face_images", "photo_timestamp");

        String cols = "face_id, image_path, bbox_x1, bbox_y1, bbox_x2, bbox_y2, confidence, crop_path, embedding";
        if (hasLandmarks) cols += ", landmarks";
        if (hasTimestamp) cols += ", photo_timestamp";

        try (PreparedStatement ps = dbConnection.prepareStatement(
                "SELECT " + cols + " FROM face_images WHERE cluster_id = ? AND embedding IS NOT NULL")) {
            ps.setInt(1, clusterId);
            ResultSet rs = ps.executeQuery();

            while (rs.next()) {
                TimelapseFrame frame = new TimelapseFrame();
                frame.faceId = rs.getInt("face_id");
                frame.imagePath = rs.getString("image_path");
                frame.bboxX1 = rs.getInt("bbox_x1");
                frame.bboxY1 = rs.getInt("bbox_y1");
                frame.bboxX2 = rs.getInt("bbox_x2");
                frame.bboxY2 = rs.getInt("bbox_y2");
                frame.confidence = rs.getFloat("confidence");
                frame.cropPath = rs.getString("crop_path");

                // Parse embedding for visual similarity dedup
                byte[] embBlob = rs.getBytes("embedding");
                if (embBlob != null) {
                    frame.embedding = blobToFloatArray(embBlob);
                }

                // Parse landmarks from BLOB (10 floats: x0,y0,x1,y1,...,x4,y4)
                if (hasLandmarks) {
                    byte[] landmarkBlob = rs.getBytes("landmarks");
                    if (landmarkBlob != null && landmarkBlob.length == 40) {
                        float[] flat = blobToFloatArray(landmarkBlob);
                        frame.landmarks = new float[5][2];
                        for (int i = 0; i < 5; i++) {
                            frame.landmarks[i][0] = flat[i * 2];
                            frame.landmarks[i][1] = flat[i * 2 + 1];
                        }
                    }
                }

                // Parse timestamp from DB if available
                if (hasTimestamp) {
                    String tsStr = rs.getString("photo_timestamp");
                    frame.timestamp = parseTimestamp(tsStr);
                }

                allFaces.add(frame);
            }
        }

        logger.info("[TIMELAPSE-DATA] Loaded {} raw faces for cluster {} (DB has landmarks={}, timestamp={})",
                allFaces.size(), clusterId, hasLandmarks, hasTimestamp);

        // ── Resolve original high-res images from thumbnail paths ──
        int resolved = resolveOriginalImages(allFaces);
        if (resolved > 0) {
            logger.info("[TIMELAPSE-DATA] Resolved {} thumbnail paths to original high-res images", resolved);
        }

        // ── Backfill timestamps from EXIF if missing ──
        int backfilled = backfillTimestamps(allFaces);
        if (backfilled > 0) {
            logger.info("[TIMELAPSE-DATA] Backfilled {} timestamps from EXIF/file metadata", backfilled);
        }

        // Filter: skip faces that are too small or low confidence
        List<TimelapseFrame> filtered = allFaces.stream()
                .filter(f -> (f.bboxX2 - f.bboxX1) >= MIN_FACE_WIDTH)
                .filter(f -> f.confidence >= MIN_CONFIDENCE)
                .collect(Collectors.toList());

        logger.info("[TIMELAPSE-DATA] After quality filter: {} faces (removed {} too-small or low-conf)",
                filtered.size(), allFaces.size() - filtered.size());

        // ── #4: Compute sharpness scores on face crops ──
        int sharpnessScored = computeSharpnessScores(filtered);
        logger.info("[TIMELAPSE-DATA] Sharpness scored: {}/{} faces", sharpnessScored, filtered.size());

        // Deduplicate: if same source image has multiple faces of this person, keep sharpest
        Map<String, TimelapseFrame> bestPerImage = new LinkedHashMap<>();
        for (TimelapseFrame f : filtered) {
            TimelapseFrame existing = bestPerImage.get(f.imagePath);
            if (existing == null || f.sharpness > existing.sharpness) {
                bestPerImage.put(f.imagePath, f);
            }
        }

        List<TimelapseFrame> deduped = new ArrayList<>(bestPerImage.values());
        logger.info("[TIMELAPSE-DATA] After per-image dedup: {} unique images (removed {} duplicates)",
                deduped.size(), filtered.size() - deduped.size());

        // Sort chronologically
        deduped.sort((a, b) -> {
            if (a.timestamp == null && b.timestamp == null) return 0;
            if (a.timestamp == null) return 1;
            if (b.timestamp == null) return -1;
            return a.timestamp.compareTo(b.timestamp);
        });

        // ── #5: Visual similarity dedup (remove near-duplicate consecutive frames) ──
        List<TimelapseFrame> visualDeduped = removeVisualDuplicates(deduped);
        logger.info("[TIMELAPSE-DATA] After visual dedup: {} frames (removed {} near-duplicates)",
                visualDeduped.size(), deduped.size() - visualDeduped.size());

        // Log time range
        if (!visualDeduped.isEmpty()) {
            TimelapseFrame first = visualDeduped.get(0);
            TimelapseFrame last = visualDeduped.get(visualDeduped.size() - 1);
            long withTs = visualDeduped.stream().filter(f -> f.timestamp != null).count();
            logger.info("[TIMELAPSE-DATA] Time range: {} to {} ({} frames, {}/{} with timestamps)",
                    first.timestamp, last.timestamp, visualDeduped.size(), withTs, visualDeduped.size());
        }

        return visualDeduped;
    }

    /**
     * Get the person name for a cluster, or "Person N" fallback.
     */
    public String getPersonName(int clusterId) throws SQLException {
        try (PreparedStatement ps = dbConnection.prepareStatement(
                "SELECT person_name FROM face_clusters WHERE cluster_id = ?")) {
            ps.setInt(1, clusterId);
            ResultSet rs = ps.executeQuery();
            if (rs.next()) {
                String name = rs.getString("person_name");
                if (name != null && !name.isBlank()) return name;
            }
        }
        return "Person " + clusterId;
    }

    // ── Schema migration ──

    /**
     * Ensure the DB has photo_timestamp and landmarks columns.
     * Safe to call on old databases that lack these columns.
     */
    private void ensureSchemaColumns() {
        try (Statement stmt = dbConnection.createStatement()) {
            try { stmt.execute("ALTER TABLE face_images ADD COLUMN landmarks BLOB"); }
            catch (SQLException ignored) { /* already exists */ }
            try { stmt.execute("ALTER TABLE face_images ADD COLUMN photo_timestamp TEXT"); }
            catch (SQLException ignored) { /* already exists */ }
            dbConnection.commit();
        } catch (SQLException e) {
            logger.debug("[TIMELAPSE-DATA] Schema migration note: {}", e.getMessage());
        }
    }

    /**
     * Check if a column exists in a table.
     */
    private boolean columnExists(String table, String column) {
        try (Statement stmt = dbConnection.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) return true;
            }
        } catch (SQLException e) {
            logger.debug("[TIMELAPSE-DATA] Could not check column {}.{}: {}", table, column, e.getMessage());
        }
        return false;
    }

    // ── Original image resolution ──

    /**
     * Detect when image_path points to .agenda-diary/thumbnails/ (low-res hashed thumbnails)
     * and resolve back to the original high-res photos in the parent folder.
     *
     * The thumbnails directory sits at: {photoFolder}/.agenda-diary/thumbnails/{hash}.jpg
     * The originals are at: {photoFolder}/*.heic, *.jpg, etc.
     *
     * We build a map from thumbnail hash → original path by scanning the originals folder.
     * The hash is the MD5 of the original file's content-based identifier.
     * Since we can't reverse the hash, we match by filename pattern from the originals:
     * original files like "20240405_201343.heic" correspond to timestamps we can match.
     *
     * Strategy: scan the parent photo folder for all image files, read their EXIF timestamps,
     * and match to the face DB entries by closest timestamp.
     */
    private int resolveOriginalImages(List<TimelapseFrame> frames) {
        if (frames.isEmpty()) return 0;

        // Check if any paths are thumbnail paths
        String samplePath = frames.get(0).imagePath;
        if (samplePath == null || !samplePath.contains(".agenda-diary")) {
            return 0; // Paths are already original images
        }

        // Derive the photo folder: go up from .agenda-diary/thumbnails/
        Path thumbDir = Path.of(samplePath).getParent();
        if (thumbDir == null) return 0;
        Path agendaDir = thumbDir.getParent(); // .agenda-diary
        if (agendaDir == null) return 0;
        Path photoFolder = agendaDir.getParent(); // the actual photo folder
        if (photoFolder == null || !Files.isDirectory(photoFolder)) return 0;

        logger.info("[TIMELAPSE-DATA] Detected thumbnail paths, scanning for originals in: {}", photoFolder);

        // Scan the photo folder for original image files
        List<Path> originals = new ArrayList<>();
        try (var stream = Files.list(photoFolder)) {
            stream.filter(Files::isRegularFile)
                  .filter(p -> {
                      String name = p.getFileName().toString().toLowerCase();
                      return name.endsWith(".heic") || name.endsWith(".heif") ||
                             name.endsWith(".jpg") || name.endsWith(".jpeg") ||
                             name.endsWith(".png") || name.endsWith(".tiff") ||
                             name.endsWith(".bmp") || name.endsWith(".webp");
                  })
                  .forEach(originals::add);
        } catch (IOException e) {
            logger.warn("[TIMELAPSE-DATA] Could not scan photo folder {}: {}", photoFolder, e.getMessage());
            return 0;
        }

        if (originals.isEmpty()) {
            logger.warn("[TIMELAPSE-DATA] No original images found in {}", photoFolder);
            return 0;
        }

        logger.info("[TIMELAPSE-DATA] Found {} original images in photo folder", originals.size());

        // Build a map of original filenames sorted by name (they typically have timestamps in name)
        // Read EXIF timestamps from originals and match to face entries by timestamp proximity
        // First try: match via file modification time as a fast proxy
        Map<String, Path> originalsByName = new LinkedHashMap<>();
        List<OriginalWithTimestamp> originalsWithTs = new ArrayList<>();
        for (Path orig : originals) {
            originalsByName.put(orig.getFileName().toString().toLowerCase(), orig);
            try {
                // Try to get timestamp from filename pattern like 20240405_201343
                LocalDateTime ts = parseTimestampFromFilename(orig.getFileName().toString());
                if (ts == null) {
                    // Fall back to file modification time
                    ts = LocalDateTime.ofInstant(
                            Files.getLastModifiedTime(orig).toInstant(),
                            java.time.ZoneId.systemDefault());
                }
                originalsWithTs.add(new OriginalWithTimestamp(orig, ts));
            } catch (IOException e) {
                logger.debug("[TIMELAPSE-DATA] Could not read mod time for {}", orig.getFileName());
            }
        }

        // Sort originals by timestamp
        originalsWithTs.sort(Comparator.comparing(o -> o.timestamp));

        // For each frame, try to find the best matching original.
        // Since we can't reverse the MD5 hash, we match by reading the thumbnail's
        // XMP sidecar for its CreateDate and finding the closest original.
        int resolved = 0;
        for (TimelapseFrame frame : frames) {
            Path thumbPath = Path.of(frame.imagePath);
            String hashName = thumbPath.getFileName().toString(); // e.g. "abc123.jpg"
            String baseName = hashName.replaceFirst("\\.[^.]+$", ""); // e.g. "abc123"

            // Try reading the XMP sidecar for this thumbnail
            Path xmpPath = thumbPath.getParent().resolve(baseName + ".xmp");
            LocalDateTime xmpTimestamp = readXmpCreateDate(xmpPath);

            if (xmpTimestamp != null && !originalsWithTs.isEmpty()) {
                // Find the original with the closest timestamp
                Path bestMatch = findClosestOriginal(originalsWithTs, xmpTimestamp);
                if (bestMatch != null) {
                    frame.originalImagePath = bestMatch.toString();
                    if (frame.timestamp == null) {
                        frame.timestamp = xmpTimestamp;
                    }
                    resolved++;
                    continue;
                }
            }

            // Fallback: if we have file modification time on the thumbnail, match by that
            try {
                LocalDateTime thumbModTime = LocalDateTime.ofInstant(
                        Files.getLastModifiedTime(thumbPath).toInstant(),
                        java.time.ZoneId.systemDefault());
                Path bestMatch = findClosestOriginal(originalsWithTs, thumbModTime);
                if (bestMatch != null) {
                    frame.originalImagePath = bestMatch.toString();
                    resolved++;
                }
            } catch (IOException ignored) {}
        }

        return resolved;
    }

    /**
     * Read the xmp:CreateDate from an XMP sidecar file.
     */
    private LocalDateTime readXmpCreateDate(Path xmpPath) {
        if (!Files.exists(xmpPath)) return null;
        try {
            String content = Files.readString(xmpPath);
            // Look for <xmp:CreateDate>2026-02-01T17:55:30.649</xmp:CreateDate>
            int idx = content.indexOf("<xmp:CreateDate>");
            if (idx < 0) return null;
            int start = idx + "<xmp:CreateDate>".length();
            int end = content.indexOf("</xmp:CreateDate>", start);
            if (end < 0) return null;
            String dateStr = content.substring(start, end).trim();
            // Remove fractional seconds for parsing if present
            if (dateStr.contains(".")) {
                dateStr = dateStr.substring(0, dateStr.indexOf('.'));
            }
            return LocalDateTime.parse(dateStr);
        } catch (Exception e) {
            logger.debug("[TIMELAPSE-DATA] Could not read XMP date from {}: {}", xmpPath.getFileName(), e.getMessage());
            return null;
        }
    }

    /**
     * Find the original image with the closest timestamp to the target.
     */
    private Path findClosestOriginal(List<OriginalWithTimestamp> originals, LocalDateTime target) {
        Path best = null;
        long bestGap = Long.MAX_VALUE;
        for (OriginalWithTimestamp o : originals) {
            long gap = Math.abs(java.time.Duration.between(target, o.timestamp).getSeconds());
            if (gap < bestGap) {
                bestGap = gap;
                best = o.path;
            }
        }
        // Only match if within 60 seconds — anything further is likely wrong
        if (bestGap <= 60) {
            return best;
        }
        return null;
    }

    /**
     * Parse a timestamp from a filename like "20240405_201343.heic".
     */
    private LocalDateTime parseTimestampFromFilename(String filename) {
        // Pattern: YYYYMMDD_HHMMSS
        try {
            String base = filename.replaceFirst("\\.[^.]+$", "");
            if (base.length() >= 15 && base.charAt(8) == '_') {
                return LocalDateTime.parse(base.substring(0, 15),
                        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ── Timestamp backfill ──

    /**
     * For frames with null timestamp, attempt to read EXIF from the image file.
     * Uses originalImagePath if available (resolved from thumbnail), otherwise imagePath.
     */
    private int backfillTimestamps(List<TimelapseFrame> frames) {
        int backfilled = 0;
        for (TimelapseFrame frame : frames) {
            if (frame.timestamp != null) continue;

            String pathToRead = frame.originalImagePath != null ? frame.originalImagePath : frame.imagePath;
            Path imgPath = Path.of(pathToRead);
            if (!Files.exists(imgPath)) continue;

            try {
                // Try EXIF timestamp via the same utility the face pipeline uses
                com.labelingvector.model.Photo tempPhoto = new com.labelingvector.model.Photo(imgPath);
                com.labelingvector.util.ExifUtils.readExif(tempPhoto);
                if (tempPhoto.getTimestamp() != null) {
                    frame.timestamp = tempPhoto.getTimestamp();
                    backfilled++;
                    continue;
                }
            } catch (Exception e) {
                logger.debug("[TIMELAPSE-DATA] EXIF read failed for {}: {}", imgPath.getFileName(), e.getMessage());
            }

            // Fallback: try filename-based timestamp (e.g. 20240405_201343.heic)
            LocalDateTime fnTs = parseTimestampFromFilename(imgPath.getFileName().toString());
            if (fnTs != null) {
                frame.timestamp = fnTs;
                backfilled++;
                continue;
            }

            // Last resort: file modification time
            try {
                frame.timestamp = LocalDateTime.ofInstant(
                        Files.getLastModifiedTime(imgPath).toInstant(),
                        java.time.ZoneId.systemDefault());
                backfilled++;
            } catch (IOException ignored) {}
        }
        return backfilled;
    }

    // ── Timestamp parsing ──

    private LocalDateTime parseTimestamp(String tsStr) {
        if (tsStr == null || tsStr.isBlank()) return null;
        try {
            return LocalDateTime.parse(tsStr);
        } catch (DateTimeParseException e1) {
            try {
                return LocalDateTime.parse(tsStr, DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss"));
            } catch (DateTimeParseException e2) {
                logger.trace("[TIMELAPSE-DATA] Could not parse timestamp: {}", tsStr);
                return null;
            }
        }
    }

    // ── #4: Sharpness scoring ──

    /**
     * Compute sharpness scores for face crops using Laplacian variance.
     * Higher score = sharper image. Uses the grayscale crop from disk.
     */
    private int computeSharpnessScores(List<TimelapseFrame> frames) {
        int scored = 0;
        for (TimelapseFrame frame : frames) {
            if (frame.cropPath == null) continue;
            Path cropFile = Path.of(frame.cropPath);
            if (!Files.exists(cropFile)) continue;
            try {
                BufferedImage crop = ImageIO.read(cropFile.toFile());
                if (crop != null) {
                    frame.sharpness = laplacianVariance(crop);
                    scored++;
                }
            } catch (IOException e) {
                logger.debug("[TIMELAPSE-DATA] Could not read crop for sharpness: {}", cropFile.getFileName());
            }
        }
        return scored;
    }

    /**
     * Compute Laplacian variance as a sharpness metric.
     * Applies a 3x3 Laplacian kernel to the grayscale image and returns the variance
     * of the response. Higher variance = more edges = sharper.
     */
    private static float laplacianVariance(BufferedImage image) {
        int w = image.getWidth();
        int h = image.getHeight();
        if (w < 3 || h < 3) return 0f;

        // Convert to grayscale array
        int[] gray = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = image.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
                gray[y * w + x] = (r * 299 + g * 587 + b * 114) / 1000;
            }
        }

        // Apply Laplacian kernel [0,1,0; 1,-4,1; 0,1,0]
        long sum = 0, sumSq = 0;
        int count = 0;
        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                int lap = -4 * gray[y * w + x]
                        + gray[(y - 1) * w + x]
                        + gray[(y + 1) * w + x]
                        + gray[y * w + (x - 1)]
                        + gray[y * w + (x + 1)];
                sum += lap;
                sumSq += (long) lap * lap;
                count++;
            }
        }
        if (count == 0) return 0f;
        float mean = (float) sum / count;
        return (float) sumSq / count - mean * mean; // variance
    }

    // ── #5: Visual similarity dedup ──

    /**
     * Remove near-duplicate consecutive frames based on embedding cosine similarity.
     * When two consecutive frames are too similar (same pose/angle), keep the sharper one.
     */
    private List<TimelapseFrame> removeVisualDuplicates(List<TimelapseFrame> sorted) {
        if (sorted.size() < 2) return sorted;

        List<TimelapseFrame> result = new ArrayList<>();
        result.add(sorted.get(0));

        for (int i = 1; i < sorted.size(); i++) {
            TimelapseFrame prev = result.get(result.size() - 1);
            TimelapseFrame curr = sorted.get(i);

            if (prev.embedding != null && curr.embedding != null) {
                float sim = cosineSimilarity(prev.embedding, curr.embedding);
                if (sim >= VISUAL_DEDUP_SIM_THRESHOLD) {
                    // Too similar — keep the sharper one
                    if (curr.sharpness > prev.sharpness) {
                        result.set(result.size() - 1, curr);
                    }
                    logger.debug("[TIMELAPSE-DATA] Visual dedup: dropping face {} (sim={} with {})",
                            curr.sharpness > prev.sharpness ? prev.faceId : curr.faceId,
                            String.format("%.3f", sim),
                            curr.sharpness > prev.sharpness ? curr.faceId : prev.faceId);
                    continue;
                }
            }
            result.add(curr);
        }
        return result;
    }

    /**
     * Cosine similarity between two float vectors. Returns value in [-1, 1].
     */
    private static float cosineSimilarity(float[] a, float[] b) {
        if (a.length != b.length) return 0f;
        float dot = 0f, normA = 0f, normB = 0f;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        float denom = (float) (Math.sqrt(normA) * Math.sqrt(normB));
        return denom > 0 ? dot / denom : 0f;
    }

    private static float[] blobToFloatArray(byte[] bytes) {
        float[] arr = new float[bytes.length / 4];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(arr);
        return arr;
    }

    /** Helper for timestamp-sorted original image lookup. */
    private static class OriginalWithTimestamp {
        final Path path;
        final LocalDateTime timestamp;
        OriginalWithTimestamp(Path path, LocalDateTime timestamp) {
            this.path = path;
            this.timestamp = timestamp;
        }
    }

    /**
     * Data class representing a single frame candidate for the timelapse.
     */
    public static class TimelapseFrame {
        public int faceId;
        public String imagePath;
        /** Resolved original high-res image path (set when imagePath is a thumbnail). */
        public String originalImagePath;
        public int bboxX1, bboxY1, bboxX2, bboxY2;
        public float confidence;
        public String cropPath;
        public float[][] landmarks;  // 5 x [x, y], may be null for old DB entries
        public LocalDateTime timestamp;
        public float[] embedding;     // ArcFace embedding for visual similarity dedup
        public float sharpness;       // Laplacian variance score (higher = sharper)

        public int getFaceWidth() { return bboxX2 - bboxX1; }
        public int getFaceHeight() { return bboxY2 - bboxY1; }

        /** Returns the best available image path: original high-res if resolved, else DB path. */
        public String getBestImagePath() {
            return originalImagePath != null ? originalImagePath : imagePath;
        }

        /** Center X of the face bbox in original image coordinates. */
        public float getFaceCenterX() { return (bboxX1 + bboxX2) / 2.0f; }
        /** Center Y of the face bbox in original image coordinates. */
        public float getFaceCenterY() { return (bboxY1 + bboxY2) / 2.0f; }

        @Override
        public String toString() {
            return String.format("Frame[id=%d, %s, face=%dx%d, conf=%.2f, ts=%s]",
                    faceId, imagePath != null ? java.nio.file.Path.of(imagePath).getFileName() : "null",
                    getFaceWidth(), getFaceHeight(), confidence, timestamp);
        }
    }
}
