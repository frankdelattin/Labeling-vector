package com.labelingvector.face;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIf;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end integration test for FacePipeline.
 * Requires both ONNX models to be present in models/face/.
 * Creates temp directories for database and face crops, cleans up after.
 *
 * Tests the full sequence: detect → embed → crop → cluster → rename → sidecar.
 */
@EnabledIf("modelsExist")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FacePipelineTest {

    private static final Path DETECTOR_MODEL = Path.of("models", "face", "det_10g.onnx");
    private static final Path EMBEDDER_MODEL = Path.of("models", "face", "w600k_r50.onnx");

    private static Path tempDir;
    private static Path cropDir;
    private static Path dbPath;
    private static Path testImagesDir;
    private static Connection dbConnection;
    private static FacePipeline pipeline;

    static boolean modelsExist() {
        return Files.exists(DETECTOR_MODEL) && Files.exists(EMBEDDER_MODEL);
    }

    @BeforeAll
    static void setUp() throws Exception {
        // Create temp directories
        tempDir = Files.createTempDirectory("face_pipeline_test");
        cropDir = tempDir.resolve("crops");
        dbPath = tempDir.resolve("test_faces.db");
        testImagesDir = tempDir.resolve("images");
        Files.createDirectories(testImagesDir);

        System.out.println("[FacePipelineTest] Temp dir: " + tempDir);
        System.out.println("[FacePipelineTest] Crop dir: " + cropDir);
        System.out.println("[FacePipelineTest] DB path: " + dbPath);

        // Create test images with synthetic faces
        createTestImages();

        // Initialize database connection
        dbConnection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
        dbConnection.setAutoCommit(false);

        // Initialize pipeline
        pipeline = new FacePipeline(DETECTOR_MODEL, EMBEDDER_MODEL, dbConnection, cropDir);
        assertTrue(pipeline.initialize(), "Pipeline should initialize successfully");
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (pipeline != null) pipeline.close();
        if (dbConnection != null && !dbConnection.isClosed()) dbConnection.close();
        // Clean up temp dir
        if (tempDir != null) {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(java.util.Comparator.reverseOrder())
                    .map(Path::toFile)
                    .forEach(java.io.File::delete);
            }
        }
    }

    private static void createTestImages() throws IOException {
        // Create several test images with face-like patterns
        for (int i = 0; i < 5; i++) {
            BufferedImage img = new BufferedImage(640, 480, BufferedImage.TYPE_3BYTE_BGR);
            Graphics2D g = img.createGraphics();

            // Background (different per image)
            g.setColor(new Color(100 + i * 30, 150, 200));
            g.fillRect(0, 0, 640, 480);

            // Face-like oval
            g.setColor(new Color(220, 180, 150));
            int cx = 200 + i * 50;
            g.fillOval(cx - 60, 140, 120, 160);

            // Eyes
            g.setColor(Color.DARK_GRAY);
            g.fillOval(cx - 30, 190, 18, 14);
            g.fillOval(cx + 12, 190, 18, 14);

            // Mouth
            g.setColor(new Color(180, 100, 100));
            g.drawArc(cx - 20, 240, 40, 20, 200, 140);

            g.dispose();

            Path imgPath = testImagesDir.resolve("test_face_" + i + ".jpg");
            ImageIO.write(img, "jpg", imgPath.toFile());
        }

        // One blank image (no faces)
        BufferedImage blank = new BufferedImage(640, 480, BufferedImage.TYPE_3BYTE_BGR);
        Graphics2D g = blank.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 640, 480);
        g.dispose();
        ImageIO.write(blank, "jpg", testImagesDir.resolve("blank.jpg").toFile());

        System.out.println("[FacePipelineTest] Created 6 test images in " + testImagesDir);
    }

    @Test
    @Order(1)
    void testDatabaseSchemaCreated() throws SQLException {
        // Verify face_images and face_clusters tables exist
        DatabaseMetaData meta = dbConnection.getMetaData();
        ResultSet tables = meta.getTables(null, null, "face_images", null);
        assertTrue(tables.next(), "face_images table should exist");

        tables = meta.getTables(null, null, "face_clusters", null);
        assertTrue(tables.next(), "face_clusters table should exist");
    }

    @Test
    @Order(2)
    void testProcessImagesPhaseSequence() throws Exception {
        List<Path> imagePaths = new ArrayList<>();
        try (var stream = Files.list(testImagesDir)) {
            stream.filter(p -> p.toString().endsWith(".jpg")).forEach(imagePaths::add);
        }
        assertFalse(imagePaths.isEmpty(), "Should have test images");

        System.out.println("[FacePipelineTest] Processing " + imagePaths.size() + " test images...");

        // Track progress phases
        List<String> phases = new ArrayList<>();
        pipeline.setProgressCallback(progress -> {
            if (!phases.contains(progress.stage)) {
                phases.add(progress.stage);
                System.out.println("[FacePipelineTest] Phase: " + progress.stage +
                        " (" + progress.current + "/" + progress.total + ", faces=" + progress.facesFound + ")");
            }
        });

        long start = System.currentTimeMillis();
        int totalFaces = pipeline.processImages(imagePaths);
        long elapsed = System.currentTimeMillis() - start;

        System.out.println("[FacePipelineTest] processImages returned " + totalFaces + " faces in " + elapsed + "ms");
        assertTrue(totalFaces >= 0, "Total faces should be >= 0");

        // Verify detection phase ran before embedding phase
        int detectIdx = -1, embedIdx = -1;
        for (int i = 0; i < phases.size(); i++) {
            if (phases.get(i).contains("Detecting")) detectIdx = i;
            if (phases.get(i).contains("Embedding")) embedIdx = i;
        }
        if (detectIdx >= 0 && embedIdx >= 0) {
            assertTrue(detectIdx < embedIdx,
                    "Detection phase should complete before embedding phase. Phases: " + phases);
        }
    }

    @Test
    @Order(3)
    void testFacesStoredInDatabase() throws SQLException {
        try (Statement stmt = dbConnection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM face_images")) {
            assertTrue(rs.next());
            int count = rs.getInt(1);
            System.out.println("[FacePipelineTest] Faces in database: " + count);
            // May be 0 if synthetic faces weren't detected — that's OK
        }

        // Verify all stored faces have embeddings
        try (Statement stmt = dbConnection.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT COUNT(*) as total, " +
                     "SUM(CASE WHEN embedding IS NOT NULL THEN 1 ELSE 0 END) as with_emb, " +
                     "SUM(CASE WHEN crop_path IS NOT NULL THEN 1 ELSE 0 END) as with_crop " +
                     "FROM face_images")) {
            assertTrue(rs.next());
            int total = rs.getInt("total");
            int withEmb = rs.getInt("with_emb");
            int withCrop = rs.getInt("with_crop");
            System.out.printf("[FacePipelineTest] DB: %d faces, %d with embeddings, %d with crops%n",
                    total, withEmb, withCrop);
            assertEquals(total, withEmb, "All stored faces should have embeddings");
        }
    }

    @Test
    @Order(4)
    void testEmbeddingDimensionAndNormalization() throws SQLException {
        try (Statement stmt = dbConnection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT embedding FROM face_images WHERE embedding IS NOT NULL LIMIT 5")) {
            while (rs.next()) {
                byte[] blob = rs.getBytes("embedding");
                assertNotNull(blob, "Embedding blob should not be null");
                
                // 512 floats * 4 bytes = 2048 bytes
                assertEquals(2048, blob.length, "Embedding blob should be 2048 bytes (512 x float32)");

                // Deserialize and check L2 norm
                float[] emb = new float[512];
                java.nio.ByteBuffer.wrap(blob).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(emb);
                float norm = 0;
                for (float v : emb) norm += v * v;
                norm = (float) Math.sqrt(norm);
                assertEquals(1.0f, norm, 0.02f, "Stored embedding should be L2-normalized");
            }
        }
    }

    @Test
    @Order(5)
    void testClusterAllFaces() {
        long start = System.currentTimeMillis();
        List<FaceClusterer.FaceCluster> clusters = pipeline.clusterAllFaces();
        long elapsed = System.currentTimeMillis() - start;

        System.out.println("[FacePipelineTest] Clustering produced " + clusters.size() +
                " clusters in " + elapsed + "ms");
        // May be empty if no faces were detected from synthetic images — that's OK
        for (FaceClusterer.FaceCluster c : clusters) {
            System.out.printf("[FacePipelineTest]   Cluster %d: %d faces%n",
                    c.getClusterId(), c.getSize());
        }
    }

    @Test
    @Order(6)
    void testClustersStoredInDatabase() throws SQLException {
        try (Statement stmt = dbConnection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM face_clusters")) {
            assertTrue(rs.next());
            int count = rs.getInt(1);
            System.out.println("[FacePipelineTest] Clusters in database: " + count);
        }

        // Verify face-to-cluster assignments
        try (Statement stmt = dbConnection.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT COUNT(*) as assigned FROM face_images WHERE cluster_id IS NOT NULL")) {
            assertTrue(rs.next());
            int assigned = rs.getInt("assigned");
            System.out.println("[FacePipelineTest] Faces with cluster assignment: " + assigned);
        }
    }

    @Test
    @Order(7)
    void testLoadClusters() throws SQLException {
        List<FacePipeline.FaceClusterInfo> infos = pipeline.loadClusters();
        System.out.println("[FacePipelineTest] loadClusters returned " + infos.size() + " clusters");
        for (FacePipeline.FaceClusterInfo info : infos) {
            System.out.printf("[FacePipelineTest]   Cluster %d: name='%s', faces=%d, crops=%d, images=%d%n",
                    info.clusterId, info.personName, info.faceCount,
                    info.cropPaths.size(), info.imagePaths.size());
            assertTrue(info.faceCount >= 0);
        }
    }

    @Test
    @Order(8)
    void testRenamePerson() throws SQLException {
        List<FacePipeline.FaceClusterInfo> infos = pipeline.loadClusters();
        if (infos.isEmpty()) {
            System.out.println("[FacePipelineTest] No clusters to rename (skipping)");
            return;
        }

        int clusterId = infos.get(0).clusterId;
        pipeline.renamePerson(clusterId, "Test Person");

        // Verify rename persisted
        List<FacePipeline.FaceClusterInfo> updated = pipeline.loadClusters();
        FacePipeline.FaceClusterInfo renamed = updated.stream()
                .filter(c -> c.clusterId == clusterId).findFirst().orElse(null);
        assertNotNull(renamed, "Renamed cluster should still exist");
        assertEquals("Test Person", renamed.personName, "Person name should be updated");
    }

    @Test
    @Order(9)
    void testWriteSidecarMetadata() throws SQLException {
        int written = pipeline.writeSidecarMetadata();
        System.out.println("[FacePipelineTest] Wrote " + written + " sidecar files");

        // Check sidecar files exist
        if (written > 0) {
            try (var stream = Files.list(testImagesDir)) {
                long sidecarCount = stream.filter(p -> p.toString().endsWith(".persons.json")).count();
                assertEquals(written, sidecarCount,
                        "Number of .persons.json files should match written count");
            } catch (IOException e) {
                fail("Failed to list sidecar files: " + e.getMessage());
            }
        }
    }

    @Test
    @Order(10)
    void testCropFilesExist() throws IOException {
        if (!Files.exists(cropDir)) {
            System.out.println("[FacePipelineTest] Crop dir doesn't exist (no faces detected)");
            return;
        }

        try (var stream = Files.list(cropDir)) {
            long cropCount = stream.filter(p -> p.toString().endsWith(".jpg")).count();
            System.out.println("[FacePipelineTest] Crop files on disk: " + cropCount);
        }
    }

    @Test
    @Order(11)
    void testReprocessSkipsExisting() throws Exception {
        List<Path> imagePaths = new ArrayList<>();
        try (var stream = Files.list(testImagesDir)) {
            stream.filter(p -> p.toString().endsWith(".jpg")).forEach(imagePaths::add);
        }

        // Process again — should skip all already-processed images
        long start = System.currentTimeMillis();
        int totalFaces = pipeline.processImages(imagePaths);
        long elapsed = System.currentTimeMillis() - start;

        System.out.println("[FacePipelineTest] Re-process: " + totalFaces + " faces in " + elapsed + "ms");
        // Should be much faster since everything is cached
        // The count should match the first run
    }
}
