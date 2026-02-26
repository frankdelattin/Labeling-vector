package com.labelingvector.timelapse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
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

    /** Maximum number of frames to keep per 1-hour time window. */
    private static final int MAX_PER_HOUR = 3;

    /** Maximum gap (seconds) between consecutive photos to be considered a burst. */
    private static final long BURST_THRESHOLD_SECONDS = 5;

    private final Connection dbConnection;

    public TimelapseDataService(Connection dbConnection) {
        this.dbConnection = dbConnection;
    }

    /**
     * Load all faces for a person, sorted chronologically, deduplicated per source image.
     *
     * @param clusterId the person cluster ID
     * @return chronologically ordered list of TimelapseFrame objects
     */
    public List<TimelapseFrame> loadFramesForPerson(int clusterId) throws SQLException {
        List<TimelapseFrame> allFaces = new ArrayList<>();

        try (PreparedStatement ps = dbConnection.prepareStatement(
                "SELECT face_id, image_path, bbox_x1, bbox_y1, bbox_x2, bbox_y2, " +
                "confidence, crop_path, landmarks, photo_timestamp " +
                "FROM face_images WHERE cluster_id = ? AND embedding IS NOT NULL")) {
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

                // Parse landmarks from BLOB (10 floats: x0,y0,x1,y1,...,x4,y4)
                byte[] landmarkBlob = rs.getBytes("landmarks");
                if (landmarkBlob != null && landmarkBlob.length == 40) {
                    float[] flat = blobToFloatArray(landmarkBlob);
                    frame.landmarks = new float[5][2];
                    for (int i = 0; i < 5; i++) {
                        frame.landmarks[i][0] = flat[i * 2];
                        frame.landmarks[i][1] = flat[i * 2 + 1];
                    }
                }

                // Parse timestamp
                String tsStr = rs.getString("photo_timestamp");
                frame.timestamp = parseTimestamp(tsStr);

                allFaces.add(frame);
            }
        }

        logger.info("[TIMELAPSE-DATA] Loaded {} raw faces for cluster {}", allFaces.size(), clusterId);

        // Filter: skip faces that are too small or low confidence
        List<TimelapseFrame> filtered = allFaces.stream()
                .filter(f -> (f.bboxX2 - f.bboxX1) >= MIN_FACE_WIDTH)
                .filter(f -> f.confidence >= MIN_CONFIDENCE)
                .collect(Collectors.toList());

        logger.info("[TIMELAPSE-DATA] After quality filter: {} faces (removed {} too-small or low-conf)",
                filtered.size(), allFaces.size() - filtered.size());

        // Deduplicate: if same source image has multiple faces of this person, keep largest
        Map<String, TimelapseFrame> bestPerImage = new LinkedHashMap<>();
        for (TimelapseFrame f : filtered) {
            TimelapseFrame existing = bestPerImage.get(f.imagePath);
            if (existing == null || f.getFaceWidth() > existing.getFaceWidth()) {
                bestPerImage.put(f.imagePath, f);
            }
        }

        List<TimelapseFrame> deduped = new ArrayList<>(bestPerImage.values());
        logger.info("[TIMELAPSE-DATA] After dedup: {} unique images (removed {} duplicates)",
                deduped.size(), filtered.size() - deduped.size());

        // Sort chronologically
        deduped.sort((a, b) -> {
            if (a.timestamp == null && b.timestamp == null) return 0;
            if (a.timestamp == null) return 1;
            if (b.timestamp == null) return -1;
            return a.timestamp.compareTo(b.timestamp);
        });

        // ── Burst detection: group consecutive photos taken within BURST_THRESHOLD_SECONDS ──
        // Burst groups get a shared burstGroupId so the renderer can animate them.
        int nextBurstId = 1;
        for (int i = 0; i < deduped.size(); i++) {
            TimelapseFrame curr = deduped.get(i);
            if (i == 0 || curr.timestamp == null || deduped.get(i - 1).timestamp == null) {
                continue;
            }
            long gapSeconds = java.time.Duration.between(deduped.get(i - 1).timestamp, curr.timestamp).getSeconds();
            if (gapSeconds >= 0 && gapSeconds <= BURST_THRESHOLD_SECONDS) {
                TimelapseFrame prev = deduped.get(i - 1);
                if (prev.burstGroupId == 0) {
                    prev.burstGroupId = nextBurstId;
                }
                curr.burstGroupId = prev.burstGroupId;
            } else if (deduped.get(i - 1).burstGroupId != 0 && curr.burstGroupId == 0) {
                // Previous frame ended a burst, advance the ID for the next potential burst
                nextBurstId++;
            }
        }
        // Advance past the last burst if it exists
        if (!deduped.isEmpty() && deduped.get(deduped.size() - 1).burstGroupId != 0) {
            nextBurstId++;
        }

        // Count burst groups
        Set<Integer> burstIds = new HashSet<>();
        for (TimelapseFrame f : deduped) {
            if (f.burstGroupId != 0) burstIds.add(f.burstGroupId);
        }
        long burstFrameCount = deduped.stream().filter(f -> f.burstGroupId != 0).count();
        if (!burstIds.isEmpty()) {
            logger.info("[TIMELAPSE-DATA] Detected {} burst groups ({} photos within {}s threshold)",
                    burstIds.size(), burstFrameCount, BURST_THRESHOLD_SECONDS);
        }

        // ── Time-window deduplication: max MAX_PER_HOUR images per 1-hour window. ──
        // Burst groups are always kept intact (all members pass through).
        // Non-burst photos are capped at MAX_PER_HOUR per 1-hour window.
        List<TimelapseFrame> timeFiltered = new ArrayList<>();
        LocalDateTime windowStart = null;
        int windowCount = 0;

        for (TimelapseFrame f : deduped) {
            if (f.burstGroupId != 0) {
                // Always keep burst frames — they will be animated
                timeFiltered.add(f);
                continue;
            }
            if (f.timestamp == null) {
                timeFiltered.add(f);
                continue;
            }
            if (windowStart == null || f.timestamp.isAfter(windowStart.plusHours(1))) {
                windowStart = f.timestamp;
                windowCount = 1;
                timeFiltered.add(f);
            } else if (windowCount < MAX_PER_HOUR) {
                windowCount++;
                timeFiltered.add(f);
            }
            // else: skip — already have MAX_PER_HOUR non-burst photos in this window
        }

        int timeSkipped = deduped.size() - timeFiltered.size();
        if (timeSkipped > 0) {
            logger.info("[TIMELAPSE-DATA] Time-window filter: kept {} of {} (skipped {} non-burst photos, max {} per hour)",
                    timeFiltered.size(), deduped.size(), timeSkipped, MAX_PER_HOUR);
        }

        // Log time range
        if (!timeFiltered.isEmpty()) {
            TimelapseFrame first = timeFiltered.get(0);
            TimelapseFrame last = timeFiltered.get(timeFiltered.size() - 1);
            logger.info("[TIMELAPSE-DATA] Time range: {} to {} ({} frames)",
                    first.timestamp, last.timestamp, timeFiltered.size());
        }

        return timeFiltered;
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

    private static float[] blobToFloatArray(byte[] bytes) {
        float[] arr = new float[bytes.length / 4];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(arr);
        return arr;
    }

    /**
     * Data class representing a single frame candidate for the timelapse.
     */
    public static class TimelapseFrame {
        public int faceId;
        public String imagePath;
        public int bboxX1, bboxY1, bboxX2, bboxY2;
        public float confidence;
        public String cropPath;
        public float[][] landmarks;  // 5 x [x, y], may be null for old DB entries
        public LocalDateTime timestamp;
        /** Non-zero if this frame belongs to a burst group (photos taken within 5s). */
        public int burstGroupId = 0;

        public int getFaceWidth() { return bboxX2 - bboxX1; }
        public int getFaceHeight() { return bboxY2 - bboxY1; }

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
