package com.labelingvector.face;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.Iterator;
import java.util.function.Consumer;

/**
 * Orchestrates the full face recognition pipeline:
 *   1. Scan images (reuse existing image list)
 *   2. Detect faces in each image (SCRFD)
 *   3. Align and embed each face (ArcFace)
 *   4. Save face crops to disk
 *   5. Cluster all face embeddings
 *   6. Allow naming of person clusters
 *   7. Write sidecar metadata
 *
 * Stores all data in the same SQLite database used by the main app.
 */
public class FacePipeline implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(FacePipeline.class);

    private final FaceDetector detector;
    private final FaceEmbedder embedder;
    private final FaceClusterer clusterer;
    private final Connection dbConnection;
    private final Path faceCropDir;

    private Consumer<FaceProgress> progressCallback;

    public FacePipeline(Path detectorModel, Path embedderModel, Connection dbConnection, Path faceCropDir) {
        this.detector = new FaceDetector(detectorModel);
        this.embedder = new FaceEmbedder(embedderModel);
        this.clusterer = new FaceClusterer();
        this.dbConnection = dbConnection;
        this.faceCropDir = faceCropDir;
    }

    public void setProgressCallback(Consumer<FaceProgress> callback) {
        this.progressCallback = callback;
    }

    /**
     * Initialize only the database schema (no model loading).
     * Use this for cache loading where only DB access is needed.
     */
    public boolean initializeDbOnly() {
        try {
            createFaceSchema();
            Files.createDirectories(faceCropDir);
            logger.info("[FACE-PIPE] DB-only init complete. Crops dir: {}", faceCropDir);
            return true;
        } catch (Exception e) {
            logger.error("[FACE-PIPE] DB-only init failed: {}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * Initialize models and database schema.
     */
    public boolean initialize() {
        long initStart = System.currentTimeMillis();
        logger.info("[FACE-PIPE] ========== PIPELINE INITIALIZATION START ==========");

        try {
            createFaceSchema();
            logger.info("[FACE-PIPE] Database schema verified");
        } catch (SQLException e) {
            logger.error("[FACE-PIPE] Failed to create face schema: {}", e.getMessage(), e);
            return false;
        }

        long detStart = System.currentTimeMillis();
        if (!detector.initialize()) {
            logger.error("[FACE-PIPE] Face detector failed to initialize");
            return false;
        }
        logger.info("[FACE-PIPE] Face detector (SCRFD) loaded in {}ms", System.currentTimeMillis() - detStart);

        long embStart = System.currentTimeMillis();
        if (!embedder.initialize()) {
            logger.error("[FACE-PIPE] Face embedder failed to initialize");
            return false;
        }
        logger.info("[FACE-PIPE] Face embedder (ArcFace R50) loaded in {}ms", System.currentTimeMillis() - embStart);

        try {
            Files.createDirectories(faceCropDir);
        } catch (IOException e) {
            logger.error("[FACE-PIPE] Failed to create face crop dir: {}", faceCropDir, e);
            return false;
        }

        logger.info("[FACE-PIPE] Pipeline initialized in {}ms. Crops dir: {}", System.currentTimeMillis() - initStart, faceCropDir);
        logger.info("[FACE-PIPE] ========== PIPELINE INITIALIZATION COMPLETE ==========");
        return true;
    }

    /**
     * Create face-specific tables in the database.
     */
    private void createFaceSchema() throws SQLException {
        try (Statement stmt = dbConnection.createStatement()) {
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS face_images (
                    face_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    image_path TEXT NOT NULL,
                    bbox_x1 INTEGER NOT NULL,
                    bbox_y1 INTEGER NOT NULL,
                    bbox_x2 INTEGER NOT NULL,
                    bbox_y2 INTEGER NOT NULL,
                    confidence REAL NOT NULL,
                    crop_path TEXT,
                    embedding BLOB,
                    cluster_id INTEGER,
                    landmarks BLOB,
                    photo_timestamp TEXT,
                    created_at TEXT NOT NULL DEFAULT (datetime('now'))
                )
            """);

            // Migration: add columns to existing databases
            try { stmt.execute("ALTER TABLE face_images ADD COLUMN landmarks BLOB"); } catch (SQLException ignored) {}
            try { stmt.execute("ALTER TABLE face_images ADD COLUMN photo_timestamp TEXT"); } catch (SQLException ignored) {}

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS face_clusters (
                    cluster_id INTEGER PRIMARY KEY,
                    person_name TEXT,
                    face_count INTEGER DEFAULT 0,
                    centroid BLOB,
                    created_at TEXT NOT NULL DEFAULT (datetime('now')),
                    updated_at TEXT NOT NULL DEFAULT (datetime('now'))
                )
            """);

            stmt.execute("CREATE INDEX IF NOT EXISTS idx_face_images_path ON face_images(image_path)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_face_images_cluster ON face_images(cluster_id)");
        }
        dbConnection.commit();
        logger.info("[FACE-PIPE] Face schema created/verified");
    }

    /**
     * Process a batch of images in proper sequence:
     *   Phase 1: Face detection — detect all faces in all images
     *   Phase 2: Face embedding — embed all detected aligned faces
     *   Phase 3: Crop storage — save all face crops to disk
     *   Phase 4: Database storage — persist all results
     *
     * Each phase completes for ALL images before the next begins.
     *
     * @param imagePaths list of image file paths to process
     * @return number of faces detected
     */
    public int processImages(List<Path> imagePaths) {
        long batchStart = System.currentTimeMillis();
        logger.info("[FACE-PIPE] ========== BATCH IMAGE PROCESSING START ==========");
        logger.info("[FACE-PIPE] Total images to process: {}", imagePaths.size());

        int totalFaces = 0;
        int processed = 0;
        int skipped = 0;
        int failed = 0;
        int cropsWritten = 0;
        int embeddingsComputed = 0;

        // Per-image data holder for batch sequencing
        List<ImageFaceResult> batchResults = new ArrayList<>();

        // ── Phase 1: Face detection (all images) ──
        long phase1Start = System.currentTimeMillis();
        logger.info("[FACE-PIPE] ── Phase 1/3: FACE DETECTION ──");
        for (Path imagePath : imagePaths) {
            processed++;

            // Skip already processed images
            if (isImageProcessed(imagePath)) {
                int existing = countFacesForImage(imagePath);
                totalFaces += existing;
                skipped++;
                if (skipped % 50 == 0) {
                    logger.info("[FACE-PIPE] Skipped {}/{} already-processed images ({} cached faces)",
                            skipped, imagePaths.size(), totalFaces);
                }
                continue;
            }

            long imgStart = System.currentTimeMillis();
            try {
                BufferedImage image = loadImageForDetection(imagePath, MAX_DETECT_DIM);
                if (image == null) {
                    logger.warn("[FACE-PIPE] Could not read image: {}", imagePath);
                    failed++;
                    continue;
                }

                long detectStart = System.currentTimeMillis();
                List<DetectedFace> faces = detector.detect(image);
                long detectMs = System.currentTimeMillis() - detectStart;

                if (faces.isEmpty()) {
                    logger.debug("[FACE-PIPE] No faces in {} ({}x{}, detect={}ms)",
                            imagePath.getFileName(), image.getWidth(), image.getHeight(), detectMs);
                    continue;
                }

                logger.debug("[FACE-PIPE] Detected {} face(s) in {} ({}x{}, detect={}ms)",
                        faces.size(), imagePath.getFileName(), image.getWidth(), image.getHeight(), detectMs);

                batchResults.add(new ImageFaceResult(imagePath, faces));
                totalFaces += faces.size();

            } catch (Exception e) {
                logger.error("[FACE-PIPE] Error detecting faces in {}: {}", imagePath.getFileName(), e.getMessage());
                failed++;
            }

            reportProgress("Detecting faces", processed, imagePaths.size(), totalFaces);
        }
        long phase1Ms = System.currentTimeMillis() - phase1Start;
        logger.info("[FACE-PIPE] Phase 1 complete: {} faces detected in {} new images, {} skipped, {} failed ({}ms)",
                totalFaces, batchResults.size(), skipped, failed, phase1Ms);

        // ── Phase 2: Embed + crop + store (per face, sequentially) ──
        long phase2Start = System.currentTimeMillis();
        logger.info("[FACE-PIPE] ── Phase 2/3: FACE EMBEDDING + CROP + STORE ──");
        int imageIdx = 0;
        for (ImageFaceResult result : batchResults) {
            imageIdx++;
            for (DetectedFace face : result.faces) {
                try {
                    // Embed
                    long embedStart = System.currentTimeMillis();
                    float[] embedding = embedder.embed(face.getAlignedFace());
                    long embedMs = System.currentTimeMillis() - embedStart;
                    if (embedding == null) {
                        logger.warn("[FACE-PIPE] Embedding returned null for face in {}", result.imagePath.getFileName());
                        continue;
                    }
                    embeddingsComputed++;
                    logger.debug("[FACE-PIPE] Embedded face at [{},{},{},{}] in {} (dim={}, {}ms)",
                            face.getX1(), face.getY1(), face.getX2(), face.getY2(),
                            result.imagePath.getFileName(), embedding.length, embedMs);

                    // Save crop to disk
                    String cropPath = saveFaceCrop(face, result.imagePath);
                    if (cropPath != null) cropsWritten++;

                    // Save to database
                    saveFaceToDb(result.imagePath, face, embedding, cropPath);

                } catch (Exception e) {
                    logger.error("[FACE-PIPE] Error embedding/storing face from {}: {}",
                            result.imagePath.getFileName(), e.getMessage());
                }
            }

            try {
                dbConnection.commit();
            } catch (SQLException e) {
                logger.error("[FACE-PIPE] DB commit failed for {}: {}", result.imagePath.getFileName(), e.getMessage());
            }

            if (imageIdx % 10 == 0 || imageIdx == batchResults.size()) {
                logger.info("[FACE-PIPE] Phase 2 progress: {}/{} images, {} embeddings, {} crops",
                        imageIdx, batchResults.size(), embeddingsComputed, cropsWritten);
            }
            reportProgress("Embedding faces", skipped + imageIdx, imagePaths.size(), totalFaces);
        }
        long phase2Ms = System.currentTimeMillis() - phase2Start;
        logger.info("[FACE-PIPE] Phase 2 complete: {} embeddings computed, {} crops written ({}ms)",
                embeddingsComputed, cropsWritten, phase2Ms);

        long totalMs = System.currentTimeMillis() - batchStart;
        logger.info("[FACE-PIPE] ========== BATCH IMAGE PROCESSING COMPLETE ==========");
        logger.info("[FACE-PIPE] Summary: {} images, {} faces, {} embeddings, {} crops, {} skipped, {} failed",
                imagePaths.size(), totalFaces, embeddingsComputed, cropsWritten, skipped, failed);
        logger.info("[FACE-PIPE] Timing: detect={}ms, embed+crop+store={}ms, total={}ms",
                phase1Ms, phase2Ms, totalMs);
        if (totalFaces > 0 && totalMs > 0) {
            logger.info("[FACE-PIPE] Throughput: {}ms/image, {}ms/face",
                    String.format("%.1f", (float) totalMs / imagePaths.size()),
                    String.format("%.1f", (float) totalMs / totalFaces));
        }

        return totalFaces;
    }

    /**
     * Phase 3: Cluster all face embeddings in the database.
     */
    public List<FaceClusterer.FaceCluster> clusterAllFaces() {
        long clusterStart = System.currentTimeMillis();
        logger.info("[FACE-PIPE] ── Phase 3/3: FACE CLUSTERING ──");
        reportProgress("Clustering faces", 0, 1, 0);

        List<Integer> faceIds = new ArrayList<>();
        List<float[]> embeddings = new ArrayList<>();

        try (PreparedStatement ps = dbConnection.prepareStatement(
                "SELECT face_id, embedding FROM face_images WHERE embedding IS NOT NULL")) {
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                faceIds.add(rs.getInt("face_id"));
                byte[] blob = rs.getBytes("embedding");
                embeddings.add(blobToFloatArray(blob));
            }
        } catch (SQLException e) {
            logger.error("[FACE-PIPE] Failed to load embeddings: {}", e.getMessage(), e);
            return Collections.emptyList();
        }

        logger.info("[FACE-PIPE] Loaded {} face embeddings from database (dim={})",
                faceIds.size(), embeddings.isEmpty() ? 0 : embeddings.get(0).length);

        if (faceIds.size() < 2) {
            logger.warn("[FACE-PIPE] Not enough faces for clustering: {}", faceIds.size());
            return Collections.emptyList();
        }

        long clAlgoStart = System.currentTimeMillis();
        List<FaceClusterer.FaceCluster> clusters = clusterer.cluster(faceIds, embeddings);
        long clAlgoMs = System.currentTimeMillis() - clAlgoStart;
        logger.info("[FACE-PIPE] Clustering algorithm produced {} clusters in {}ms", clusters.size(), clAlgoMs);

        // Log cluster summary
        for (FaceClusterer.FaceCluster c : clusters) {
            if (c.getClusterId() >= 0) {
                logger.info("[FACE-PIPE]   Cluster {}: {} faces, name='{}'",
                        c.getClusterId(), c.getSize(), c.getPersonName());
            }
        }

        // Save cluster results to database
        try {
            saveClustersToDb(clusters, embeddings, faceIds);
        } catch (SQLException e) {
            logger.error("[FACE-PIPE] Failed to save clusters: {}", e.getMessage(), e);
        }

        long totalMs = System.currentTimeMillis() - clusterStart;
        logger.info("[FACE-PIPE] Phase 3 complete: {} clusters from {} faces ({}ms total)",
                clusters.size(), faceIds.size(), totalMs);

        reportProgress("Clustering complete", 1, 1, faceIds.size());
        return clusters;
    }

    /**
     * Recluster from cached embeddings in the DB — no detection/embedding needed.
     * Clears old cluster assignments, reclusters, saves new clusters.
     * Requires only DB connection + FaceClusterer (no ONNX models).
     */
    public List<FaceClusterer.FaceCluster> reclusterFromCache() throws SQLException {
        logger.info("[FACE-PIPE] ── RECLUSTER FROM CACHE ──");

        // Clear old cluster assignments
        try (Statement stmt = dbConnection.createStatement()) {
            stmt.execute("DELETE FROM face_clusters");
            stmt.execute("UPDATE face_images SET cluster_id = NULL");
        }
        dbConnection.commit();
        logger.info("[FACE-PIPE] Cleared old cluster data");

        // Delegate to clusterAllFaces which loads embeddings from DB
        return clusterAllFaces();
    }

    /**
     * Clear all face data from the database for a clean reprocess.
     */
    public void clearAllData() throws SQLException {
        try (Statement stmt = dbConnection.createStatement()) {
            stmt.execute("DELETE FROM face_clusters");
            stmt.execute("DELETE FROM face_images");
        }
        dbConnection.commit();
        logger.info("[FACE-PIPE] Cleared all face data from database");
    }

    /**
     * Check if the database already has cluster data (for persistence/caching).
     */
    public boolean hasClusters() {
        try (Statement stmt = dbConnection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM face_clusters WHERE cluster_id >= 0")) {
            return rs.next() && rs.getInt(1) > 0;
        } catch (SQLException e) {
            return false;
        }
    }

    /**
     * Check if there are any processed face images in the database.
     */
    public int countProcessedImages() {
        try (Statement stmt = dbConnection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(DISTINCT image_path) FROM face_images")) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            return 0;
        }
    }

    /**
     * Rename a person cluster.
     */
    public void renamePerson(int clusterId, String personName) throws SQLException {
        try (PreparedStatement ps = dbConnection.prepareStatement(
                "UPDATE face_clusters SET person_name = ?, updated_at = datetime('now') WHERE cluster_id = ?")) {
            ps.setString(1, personName);
            ps.setInt(2, clusterId);
            ps.executeUpdate();
        }
        dbConnection.commit();
        logger.info("[FACE-PIPE] Renamed cluster {} to '{}'", clusterId, personName);
    }

    /** Minimum number of faces for a cluster to appear in the UI. */
    public static final int MIN_CLUSTER_FACES = 10;

    /** Minimum average face bbox width (px) — clusters below this are tiny-face junk. */
    private static final int MIN_AVG_FACE_PX = 50;

    /**
     * Load all face clusters from the database.
     * Filters out noise cluster (id -1) and clusters below MIN_CLUSTER_FACES.
     */
    public List<FaceClusterInfo> loadClusters() throws SQLException {
        return loadClusters(MIN_CLUSTER_FACES);
    }

    /**
     * Load face clusters from the database with a minimum face count filter.
     * Always excludes the noise cluster (cluster_id = -1) and clusters
     * where the average face bbox width is below MIN_AVG_FACE_PX (tiny-face junk).
     */
    public List<FaceClusterInfo> loadClusters(int minFaces) throws SQLException {
        List<FaceClusterInfo> clusters = new ArrayList<>();
        try (PreparedStatement ps = dbConnection.prepareStatement(
                     "SELECT fc.cluster_id, fc.person_name, fc.face_count, " +
                     "GROUP_CONCAT(fi.crop_path) as crop_paths, " +
                     "GROUP_CONCAT(fi.image_path) as image_paths, " +
                     "AVG(fi.bbox_x2 - fi.bbox_x1) as avg_bbox_w " +
                     "FROM face_clusters fc " +
                     "LEFT JOIN face_images fi ON fi.cluster_id = fc.cluster_id " +
                     "WHERE fc.cluster_id >= 0 AND fc.face_count >= ? " +
                     "GROUP BY fc.cluster_id ORDER BY fc.face_count DESC")) {
            ps.setInt(1, minFaces);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                double avgW = rs.getDouble("avg_bbox_w");
                int clusterId = rs.getInt("cluster_id");
                if (avgW < MIN_AVG_FACE_PX) {
                    logger.info("[FACE-PIPE] Hiding junk cluster {} (avg bbox width {}px < {}px threshold)",
                            clusterId, (int) avgW, MIN_AVG_FACE_PX);
                    continue;
                }

                FaceClusterInfo info = new FaceClusterInfo();
                info.clusterId = clusterId;
                info.personName = rs.getString("person_name");
                info.faceCount = rs.getInt("face_count");
                String cropPaths = rs.getString("crop_paths");
                info.cropPaths = cropPaths != null ? Arrays.asList(cropPaths.split(",")) : Collections.emptyList();
                String imagePaths = rs.getString("image_paths");
                info.imagePaths = imagePaths != null ? new ArrayList<>(new LinkedHashSet<>(Arrays.asList(imagePaths.split(",")))) : Collections.emptyList();
                clusters.add(info);
            }
        }
        logger.info("[FACE-PIPE] Loaded {} clusters (minFaces={}, minAvgFaceWidth={}px)", clusters.size(), minFaces, MIN_AVG_FACE_PX);
        return clusters;
    }

    /**
     * Get all image paths that contain a specific person.
     */
    public List<String> getImagesForPerson(int clusterId) throws SQLException {
        List<String> paths = new ArrayList<>();
        try (PreparedStatement ps = dbConnection.prepareStatement(
                "SELECT DISTINCT image_path FROM face_images WHERE cluster_id = ?")) {
            ps.setInt(1, clusterId);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) paths.add(rs.getString("image_path"));
        }
        return paths;
    }

    /**
     * Write sidecar .persons.json files for all images with detected faces.
     */
    public int writeSidecarMetadata() throws SQLException {
        int written = 0;
        // Get cluster names
        Map<Integer, String> clusterNames = new HashMap<>();
        try (Statement stmt = dbConnection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT cluster_id, person_name FROM face_clusters")) {
            while (rs.next()) {
                String name = rs.getString("person_name");
                if (name != null && !name.isBlank()) {
                    clusterNames.put(rs.getInt("cluster_id"), name);
                }
            }
        }

        // Get all images with faces
        Map<String, List<FaceSidecarEntry>> imageEntries = new LinkedHashMap<>();
        try (Statement stmt = dbConnection.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT image_path, bbox_x1, bbox_y1, bbox_x2, bbox_y2, confidence, cluster_id " +
                     "FROM face_images ORDER BY image_path")) {
            while (rs.next()) {
                String path = rs.getString("image_path");
                FaceSidecarEntry entry = new FaceSidecarEntry();
                entry.bbox = new int[]{rs.getInt("bbox_x1"), rs.getInt("bbox_y1"),
                                       rs.getInt("bbox_x2"), rs.getInt("bbox_y2")};
                entry.confidence = rs.getFloat("confidence");
                int cid = rs.getInt("cluster_id");
                entry.personName = clusterNames.getOrDefault(cid, null);
                imageEntries.computeIfAbsent(path, k -> new ArrayList<>()).add(entry);
            }
        }

        // Write sidecar files
        com.google.gson.Gson gson = new com.google.gson.GsonBuilder().setPrettyPrinting().create();
        for (Map.Entry<String, List<FaceSidecarEntry>> e : imageEntries.entrySet()) {
            Path imagePath = Path.of(e.getKey());
            Path sidecarPath = imagePath.resolveSibling(imagePath.getFileName() + ".persons.json");
            try {
                Set<String> people = new LinkedHashSet<>();
                for (FaceSidecarEntry fe : e.getValue()) {
                    if (fe.personName != null) people.add(fe.personName);
                }

                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("image_path", imagePath.getFileName().toString());
                metadata.put("people", new ArrayList<>(people));
                metadata.put("faces", e.getValue());
                metadata.put("analyzed_at", java.time.Instant.now().toString());

                Files.writeString(sidecarPath, gson.toJson(metadata));
                written++;
            } catch (IOException ex) {
                logger.warn("[FACE-PIPE] Failed to write sidecar for {}: {}", imagePath.getFileName(), ex.getMessage());
            }
        }

        logger.info("[FACE-PIPE] Wrote {} sidecar files", written);
        return written;
    }

    // --- Internal helpers ---

    private boolean isImageProcessed(Path imagePath) {
        try (PreparedStatement ps = dbConnection.prepareStatement(
                "SELECT COUNT(*) FROM face_images WHERE image_path = ?")) {
            ps.setString(1, imagePath.toString());
            ResultSet rs = ps.executeQuery();
            return rs.next() && rs.getInt(1) > 0;
        } catch (SQLException e) {
            return false;
        }
    }

    private int countFacesForImage(Path imagePath) {
        try (PreparedStatement ps = dbConnection.prepareStatement(
                "SELECT COUNT(*) FROM face_images WHERE image_path = ?")) {
            ps.setString(1, imagePath.toString());
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            return 0;
        }
    }

    private String saveFaceCrop(DetectedFace face, Path imagePath) {
        if (face.getCropFace() == null) return null;
        try {
            String baseName = imagePath.getFileName().toString().replaceAll("\\.[^.]+$", "");
            String cropName = baseName + "_face_" + face.getX1() + "_" + face.getY1() + ".jpg";
            Path cropPath = faceCropDir.resolve(cropName);
            ImageIO.write(face.getCropFace(), "jpg", cropPath.toFile());
            return cropPath.toString();
        } catch (IOException e) {
            logger.warn("[FACE-PIPE] Failed to save face crop: {}", e.getMessage());
            return null;
        }
    }

    private void saveFaceToDb(Path imagePath, DetectedFace face, float[] embedding, String cropPath) throws SQLException {
        try (PreparedStatement ps = dbConnection.prepareStatement(
                "INSERT INTO face_images (image_path, bbox_x1, bbox_y1, bbox_x2, bbox_y2, confidence, crop_path, embedding, landmarks, photo_timestamp) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, imagePath.toString());
            ps.setInt(2, face.getX1());
            ps.setInt(3, face.getY1());
            ps.setInt(4, face.getX2());
            ps.setInt(5, face.getY2());
            ps.setFloat(6, face.getConfidence());
            ps.setString(7, cropPath);
            ps.setBytes(8, floatArrayToBlob(embedding));
            // Persist landmarks as flat float array: [x0,y0,x1,y1,...,x4,y4] = 10 floats
            if (face.getLandmarks() != null) {
                float[] flat = new float[10];
                for (int i = 0; i < 5; i++) {
                    flat[i * 2] = face.getLandmarks()[i][0];
                    flat[i * 2 + 1] = face.getLandmarks()[i][1];
                }
                ps.setBytes(9, floatArrayToBlob(flat));
            } else {
                ps.setNull(9, Types.BLOB);
            }
            // Read EXIF timestamp for chronological ordering
            String timestamp = readPhotoTimestamp(imagePath);
            if (timestamp != null) {
                ps.setString(10, timestamp);
            } else {
                ps.setNull(10, Types.VARCHAR);
            }
            ps.executeUpdate();
        }
    }

    /**
     * Read photo timestamp from EXIF or file modification time.
     * Returns ISO-8601 string or null.
     */
    private String readPhotoTimestamp(Path imagePath) {
        try {
            com.labelingvector.model.Photo tempPhoto = new com.labelingvector.model.Photo(imagePath);
            com.labelingvector.util.ExifUtils.readExif(tempPhoto);
            if (tempPhoto.getTimestamp() != null) {
                return tempPhoto.getTimestamp().toString();
            }
            // Fallback to file timestamp
            java.time.LocalDateTime fileTs = com.labelingvector.util.ExifUtils.getFileTimestamp(imagePath);
            return fileTs != null ? fileTs.toString() : null;
        } catch (Exception e) {
            logger.debug("[FACE-PIPE] Could not read timestamp for {}: {}", imagePath.getFileName(), e.getMessage());
            return null;
        }
    }

    private void saveClustersToDb(List<FaceClusterer.FaceCluster> clusters,
                                   List<float[]> embeddings, List<Integer> faceIds) throws SQLException {
        // Preserve existing person names BEFORE clearing (skip auto-generated names like 'Unknown', 'Person N')
        Map<Integer, String> existingNames = new HashMap<>();
        try (Statement stmt = dbConnection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT cluster_id, person_name FROM face_clusters WHERE person_name IS NOT NULL")) {
            while (rs.next()) {
                String name = rs.getString("person_name");
                if (name != null && !name.equals("Unknown") && !name.matches("Person \\d+")) {
                    existingNames.put(rs.getInt("cluster_id"), name);
                }
            }
        } catch (SQLException ignored) {}

        // Clear old clusters
        try (Statement stmt = dbConnection.createStatement()) {
            stmt.execute("DELETE FROM face_clusters");
            stmt.execute("UPDATE face_images SET cluster_id = NULL");
        }

        for (FaceClusterer.FaceCluster cluster : clusters) {
            if (cluster.getClusterId() < 0) continue; // Skip noise

            // Restore previously assigned person name if available
            String name = existingNames.getOrDefault(cluster.getClusterId(), cluster.getPersonName());

            // Insert cluster
            try (PreparedStatement ps = dbConnection.prepareStatement(
                    "INSERT OR REPLACE INTO face_clusters (cluster_id, person_name, face_count, centroid) VALUES (?, ?, ?, ?)")) {
                ps.setInt(1, cluster.getClusterId());
                ps.setString(2, name);
                ps.setInt(3, cluster.getSize());
                ps.setBytes(4, cluster.getCentroid() != null ? floatArrayToBlob(cluster.getCentroid()) : null);
                ps.executeUpdate();
            }

            // Update face-to-cluster assignments
            for (int faceId : cluster.getFaceIds()) {
                try (PreparedStatement ps = dbConnection.prepareStatement(
                        "UPDATE face_images SET cluster_id = ? WHERE face_id = ?")) {
                    ps.setInt(1, cluster.getClusterId());
                    ps.setInt(2, faceId);
                    ps.executeUpdate();
                }
            }
        }

        dbConnection.commit();
        logger.info("[FACE-PIPE] Saved {} clusters to database", clusters.size());
    }

    private void reportProgress(String stage, int current, int total, int facesFound) {
        if (progressCallback != null) {
            progressCallback.accept(new FaceProgress(stage, current, total, facesFound));
        }
    }

    private static byte[] floatArrayToBlob(float[] arr) {
        byte[] bytes = new byte[arr.length * 4];
        java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(arr);
        return bytes;
    }

    private static float[] blobToFloatArray(byte[] bytes) {
        float[] arr = new float[bytes.length / 4];
        java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(arr);
        return arr;
    }

    @Override
    public void close() {
        detector.close();
        embedder.close();
        logger.info("[FACE-PIPE] Pipeline closed");
    }

    // --- Data classes ---

    public static class FaceProgress {
        public final String stage;
        public final int current;
        public final int total;
        public final int facesFound;

        public FaceProgress(String stage, int current, int total, int facesFound) {
            this.stage = stage;
            this.current = current;
            this.total = total;
            this.facesFound = facesFound;
        }
    }

    public static class FaceClusterInfo {
        public int clusterId;
        public String personName;
        public int faceCount;
        public List<String> cropPaths;
        public List<String> imagePaths;
    }

    public static class FaceSidecarEntry {
        public int[] bbox;
        public float confidence;
        public String personName;
    }

    /**
     * Holds detection results for a single image, used for batch sequencing.
     */
    private static class ImageFaceResult {
        final Path imagePath;
        final List<DetectedFace> faces;

        ImageFaceResult(Path imagePath, List<DetectedFace> faces) {
            this.imagePath = imagePath;
            this.faces = faces;
        }
    }

    /** Min face bbox size in pixels — faces smaller than this are skipped. */
    private static final int MIN_FACE_PX = 20;

    /** Max dimension for loading images into memory for face detection. */
    private static final int MAX_DETECT_DIM = 1280;

    /**
     * Load an image with subsampling to keep memory bounded.
     * If the image is larger than maxDim in either dimension, it is subsampled
     * during JPEG decode so the full-res pixels never enter the heap.
     */
    private static BufferedImage loadImageForDetection(Path imagePath, int maxDim) {
        try (ImageInputStream iis = ImageIO.createImageInputStream(imagePath.toFile())) {
            if (iis == null) return null;
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) return null;

            ImageReader reader = readers.next();
            reader.setInput(iis, true, true);

            int origW = reader.getWidth(0);
            int origH = reader.getHeight(0);
            int subsample = 1;
            while (origW / subsample > maxDim || origH / subsample > maxDim) {
                subsample++;
            }

            if (subsample > 1) {
                ImageReadParam param = reader.getDefaultReadParam();
                param.setSourceSubsampling(subsample, subsample, 0, 0);
                BufferedImage img = reader.read(0, param);
                reader.dispose();
                return img;
            } else {
                BufferedImage img = reader.read(0);
                reader.dispose();
                return img;
            }
        } catch (IOException e) {
            LoggerFactory.getLogger(FacePipeline.class)
                    .warn("[FACE-PIPE] Failed to load image {}: {}", imagePath.getFileName(), e.getMessage());
            return null;
        }
    }
}
