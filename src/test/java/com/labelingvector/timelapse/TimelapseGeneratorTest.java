package com.labelingvector.timelapse;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration test for TimelapseGenerator (full pipeline).
 * Creates an in-memory DB with synthetic face data, synthetic source images,
 * and runs the entire pipeline end-to-end.
 */
class TimelapseGeneratorTest {

    @TempDir
    Path tempDir;

    private Connection conn;

    @BeforeEach
    void setUp() throws Exception {
        conn = DriverManager.getConnection("jdbc:sqlite::memory:");
        conn.setAutoCommit(false);

        try (Statement stmt = conn.createStatement()) {
            stmt.execute("""
                CREATE TABLE face_images (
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
            stmt.execute("""
                CREATE TABLE face_clusters (
                    cluster_id INTEGER PRIMARY KEY,
                    person_name TEXT,
                    face_count INTEGER DEFAULT 0,
                    centroid BLOB,
                    created_at TEXT NOT NULL DEFAULT (datetime('now')),
                    updated_at TEXT NOT NULL DEFAULT (datetime('now'))
                )
            """);
        }
        conn.commit();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (conn != null && !conn.isClosed()) conn.close();
    }

    private Path createTestImage(String name, int width, int height, Color color) throws IOException {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = img.createGraphics();
        g2.setColor(color);
        g2.fillRect(0, 0, width, height);
        // Draw a fake face oval
        g2.setColor(new Color(255, 220, 185));
        g2.fillOval(width / 2 - 60, height / 2 - 70, 120, 140);
        g2.dispose();

        Path path = tempDir.resolve("images").resolve(name);
        Files.createDirectories(path.getParent());
        ImageIO.write(img, "png", path.toFile());
        return path;
    }

    private void insertFace(String imagePath, int x1, int y1, int x2, int y2,
                            float confidence, int clusterId, String timestamp,
                            float[][] landmarks) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO face_images (image_path, bbox_x1, bbox_y1, bbox_x2, bbox_y2, " +
                "confidence, embedding, cluster_id, landmarks, photo_timestamp) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, imagePath);
            ps.setInt(2, x1);
            ps.setInt(3, y1);
            ps.setInt(4, x2);
            ps.setInt(5, y2);
            ps.setFloat(6, confidence);
            ps.setBytes(7, new byte[]{1, 2, 3, 4}); // dummy non-null embedding
            ps.setInt(8, clusterId);
            if (landmarks != null) {
                float[] flat = new float[10];
                for (int i = 0; i < 5; i++) {
                    flat[i * 2] = landmarks[i][0];
                    flat[i * 2 + 1] = landmarks[i][1];
                }
                ByteBuffer bb = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
                for (float f : flat) bb.putFloat(f);
                ps.setBytes(9, bb.array());
            } else {
                ps.setNull(9, Types.BLOB);
            }
            if (timestamp != null) ps.setString(10, timestamp);
            else ps.setNull(10, Types.VARCHAR);
            ps.executeUpdate();
        }
        conn.commit();
    }

    private void insertCluster(int clusterId, String name) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO face_clusters (cluster_id, person_name) VALUES (?, ?)")) {
            ps.setInt(1, clusterId);
            ps.setString(2, name);
            ps.executeUpdate();
        }
        conn.commit();
    }

    @Test
    void testGenerateTooFewFrames() throws Exception {
        insertCluster(1, "Alice");
        // Only 2 frames — minimum is 3
        Path img1 = createTestImage("a1.png", 640, 480, Color.RED);
        Path img2 = createTestImage("a2.png", 640, 480, Color.BLUE);
        insertFace(img1.toString(), 200, 150, 400, 350, 0.9f, 1, "2020-01-01T00:00:00", null);
        insertFace(img2.toString(), 200, 150, 400, 350, 0.9f, 1, "2020-02-01T00:00:00", null);

        Path workDir = tempDir.resolve("work");
        TimelapseGenerator gen = new TimelapseGenerator(conn, workDir);
        Path result = gen.generate(1);
        assertNull(result, "Should return null with fewer than 3 frames");
    }

    @Test
    void testGenerateEmptyCluster() throws Exception {
        Path workDir = tempDir.resolve("work_empty");
        TimelapseGenerator gen = new TimelapseGenerator(conn, workDir);
        Path result = gen.generate(999);
        assertNull(result, "Should return null for empty cluster");
    }

    @Test
    void testFullPipelineWithBboxOnly() throws Exception {
        insertCluster(1, "Bob");

        List<Path> images = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Color c = new Color(50 + i * 40, 100, 200 - i * 30);
            Path img = createTestImage("bob_" + i + ".png", 640, 480, c);
            images.add(img);
            String ts = String.format("2020-%02d-15T12:00:00", i + 1);
            insertFace(img.toString(), 220, 140, 420, 340, 0.9f, 1, ts, null);
        }

        Path workDir = tempDir.resolve("work_bbox");
        TimelapseGenerator gen = new TimelapseGenerator(conn, workDir)
                .setOutputSize(256)
                .setFps(10)
                .setHoldDuration(0.2f)
                .setTransitionDuration(0.2f)
                .setColorNormalization(true);

        Path result = gen.generate(1);
        assertNotNull(result, "Should produce output");
        assertTrue(Files.exists(result), "Output path should exist");
    }

    @Test
    void testFullPipelineWithLandmarks() throws Exception {
        insertCluster(2, "Carol");

        for (int i = 0; i < 4; i++) {
            Color c = new Color(200, 150 + i * 20, 100);
            Path img = createTestImage("carol_" + i + ".png", 800, 600, c);
            String ts = String.format("2021-%02d-10T10:00:00", i + 1);

            float[][] landmarks = {
                    {340f + i * 2, 240f},   // left eye
                    {460f + i * 2, 240f},   // right eye
                    {400f, 290f},            // nose
                    {360f, 330f},            // left mouth
                    {440f, 330f}             // right mouth
            };
            insertFace(img.toString(), 300, 180, 500, 380, 0.92f, 2, ts, landmarks);
        }

        Path workDir = tempDir.resolve("work_lm");
        TimelapseGenerator gen = new TimelapseGenerator(conn, workDir)
                .setOutputSize(512)
                .setFps(15)
                .setHoldDuration(0.3f)
                .setTransitionDuration(0.3f)
                .setColorNormalization(true);

        Path result = gen.generate(2);
        assertNotNull(result);
        assertTrue(Files.exists(result));
    }

    @Test
    void testWithoutColorNormalization() throws Exception {
        insertCluster(3, "Dave");

        for (int i = 0; i < 3; i++) {
            Path img = createTestImage("dave_" + i + ".png", 400, 300,
                    new Color(100 + i * 50, 80, 80));
            String ts = String.format("2022-%02d-01T08:00:00", i + 1);
            insertFace(img.toString(), 150, 100, 250, 200, 0.88f, 3, ts, null);
        }

        Path workDir = tempDir.resolve("work_nocol");
        TimelapseGenerator gen = new TimelapseGenerator(conn, workDir)
                .setOutputSize(128)
                .setFps(10)
                .setColorNormalization(false);

        Path result = gen.generate(3);
        assertNotNull(result);
    }

    @Test
    void testProgressCallback() throws Exception {
        insertCluster(4, "Eve");

        for (int i = 0; i < 3; i++) {
            Path img = createTestImage("eve_" + i + ".png", 400, 300, Color.GRAY);
            String ts = String.format("2023-%02d-01T12:00:00", i + 1);
            insertFace(img.toString(), 100, 50, 300, 250, 0.9f, 4, ts, null);
        }

        Path workDir = tempDir.resolve("work_progress");
        AtomicReference<String> lastMessage = new AtomicReference<>();
        List<Integer> percents = new ArrayList<>();

        TimelapseGenerator gen = new TimelapseGenerator(conn, workDir)
                .setOutputSize(128)
                .setFps(10)
                .setHoldDuration(0.1f)
                .setTransitionDuration(0.1f)
                .setProgressCallback(p -> {
                    lastMessage.set(p.message);
                    percents.add(p.percent);
                });

        gen.generate(4);

        assertNotNull(lastMessage.get(), "Should have received progress callbacks");
        assertFalse(percents.isEmpty(), "Should have received percent updates");
        // Percents should be generally increasing
        for (int i = 1; i < percents.size(); i++) {
            assertTrue(percents.get(i) >= percents.get(i - 1),
                    "Progress should be non-decreasing: " + percents);
        }
    }

    @Test
    void testFluentConfiguration() {
        TimelapseGenerator gen = new TimelapseGenerator(conn, tempDir)
                .setOutputSize(1024)
                .setFps(60)
                .setHoldDuration(0.5f)
                .setTransitionDuration(0.8f)
                .setColorNormalization(false)
                .setProgressCallback(p -> {});
        assertNotNull(gen);
    }

    @Test
    void testDefaultConstants() {
        assertEquals(768, TimelapseGenerator.DEFAULT_OUTPUT_SIZE);
        assertEquals(30, TimelapseGenerator.DEFAULT_FPS);
        assertEquals(0.25f, TimelapseGenerator.DEFAULT_HOLD_DURATION, 0.001f);
        assertEquals(0.35f, TimelapseGenerator.DEFAULT_TRANSITION_DURATION, 0.001f);
    }
}
