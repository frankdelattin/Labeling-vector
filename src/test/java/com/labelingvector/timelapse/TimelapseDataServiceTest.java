package com.labelingvector.timelapse;

import com.labelingvector.timelapse.TimelapseDataService.TimelapseFrame;
import org.junit.jupiter.api.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for TimelapseDataService (Stage 1).
 * Uses an in-memory SQLite database with synthetic face data.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TimelapseDataServiceTest {

    private static Connection conn;
    private static TimelapseDataService service;

    @BeforeAll
    static void setUp() throws Exception {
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

        service = new TimelapseDataService(conn);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (conn != null) conn.close();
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
            ps.setBytes(7, new byte[]{1, 2, 3, 4}); // dummy embedding (non-null)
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
            if (timestamp != null) {
                ps.setString(10, timestamp);
            } else {
                ps.setNull(10, Types.VARCHAR);
            }
            ps.executeUpdate();
        }
        conn.commit();
    }

    private void insertCluster(int clusterId, String personName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO face_clusters (cluster_id, person_name, face_count) VALUES (?, ?, 0)")) {
            ps.setInt(1, clusterId);
            ps.setString(2, personName);
            ps.executeUpdate();
        }
        conn.commit();
    }

    @Test
    @Order(1)
    void testEmptyCluster() throws Exception {
        List<TimelapseFrame> frames = service.loadFramesForPerson(999);
        assertNotNull(frames);
        assertTrue(frames.isEmpty());
    }

    @Test
    @Order(2)
    void testGetPersonName() throws Exception {
        insertCluster(1, "Alice");
        assertEquals("Alice", service.getPersonName(1));
    }

    @Test
    @Order(3)
    void testGetPersonNameFallback() throws Exception {
        assertEquals("Person 42", service.getPersonName(42));
    }

    @Test
    @Order(4)
    void testGetPersonNameBlank() throws Exception {
        insertCluster(2, "   ");
        assertEquals("Person 2", service.getPersonName(2));
    }

    @Test
    @Order(5)
    void testChronologicalSorting() throws Exception {
        insertFace("/photos/early.jpg", 100, 100, 200, 200, 0.9f, 1,
                "2020-01-15T10:30:00", null);
        insertFace("/photos/late.jpg", 100, 100, 200, 200, 0.9f, 1,
                "2023-06-20T14:00:00", null);
        insertFace("/photos/mid.jpg", 100, 100, 200, 200, 0.9f, 1,
                "2021-08-01T08:00:00", null);

        List<TimelapseFrame> frames = service.loadFramesForPerson(1);
        assertEquals(3, frames.size());
        assertTrue(frames.get(0).timestamp.isBefore(frames.get(1).timestamp));
        assertTrue(frames.get(1).timestamp.isBefore(frames.get(2).timestamp));
    }

    @Test
    @Order(6)
    void testFiltersSmallFaces() throws Exception {
        // This face is too small (width = 30, below MIN_FACE_WIDTH = 60)
        insertFace("/photos/tiny.jpg", 100, 100, 130, 130, 0.9f, 10,
                "2022-01-01T00:00:00", null);
        // This face is big enough (width = 100)
        insertFace("/photos/big.jpg", 100, 100, 200, 200, 0.9f, 10,
                "2022-02-01T00:00:00", null);

        insertCluster(10, "TestPerson");
        List<TimelapseFrame> frames = service.loadFramesForPerson(10);
        assertEquals(1, frames.size());
        assertEquals("/photos/big.jpg", frames.get(0).imagePath);
    }

    @Test
    @Order(7)
    void testFiltersLowConfidence() throws Exception {
        // Low confidence face (below MIN_CONFIDENCE = 0.65)
        insertFace("/photos/blurry.jpg", 100, 100, 200, 200, 0.5f, 11,
                "2022-03-01T00:00:00", null);
        // High confidence face
        insertFace("/photos/clear.jpg", 100, 100, 200, 200, 0.95f, 11,
                "2022-04-01T00:00:00", null);

        insertCluster(11, "ConfTest");
        List<TimelapseFrame> frames = service.loadFramesForPerson(11);
        assertEquals(1, frames.size());
        assertEquals("/photos/clear.jpg", frames.get(0).imagePath);
    }

    @Test
    @Order(8)
    void testDeduplicatesPerImage() throws Exception {
        // Two faces of same person in same image — keep the larger one
        insertFace("/photos/group.jpg", 100, 100, 200, 200, 0.9f, 12,
                "2022-05-01T00:00:00", null);  // width=100
        insertFace("/photos/group.jpg", 300, 300, 500, 500, 0.85f, 12,
                "2022-05-01T00:00:00", null);  // width=200

        insertCluster(12, "DedupTest");
        List<TimelapseFrame> frames = service.loadFramesForPerson(12);
        assertEquals(1, frames.size());
        assertEquals(200, frames.get(0).getFaceWidth()); // Kept the larger face
    }

    @Test
    @Order(9)
    void testLandmarkParsing() throws Exception {
        float[][] landmarks = {
                {150f, 160f}, {250f, 160f}, {200f, 200f}, {160f, 250f}, {240f, 250f}
        };
        insertFace("/photos/lm.jpg", 100, 100, 300, 300, 0.9f, 13,
                "2022-06-01T00:00:00", landmarks);

        insertCluster(13, "LandmarkTest");
        List<TimelapseFrame> frames = service.loadFramesForPerson(13);
        assertEquals(1, frames.size());
        assertNotNull(frames.get(0).landmarks);
        assertEquals(5, frames.get(0).landmarks.length);
        assertEquals(150f, frames.get(0).landmarks[0][0], 0.01f);
        assertEquals(160f, frames.get(0).landmarks[0][1], 0.01f);
    }

    @Test
    @Order(10)
    void testNullTimestampsGoLast() throws Exception {
        insertFace("/photos/nots.jpg", 100, 100, 200, 200, 0.9f, 14,
                null, null);
        insertFace("/photos/dated.jpg", 100, 100, 200, 200, 0.9f, 14,
                "2020-01-01T00:00:00", null);

        insertCluster(14, "NullTsTest");
        List<TimelapseFrame> frames = service.loadFramesForPerson(14);
        assertEquals(2, frames.size());
        assertNotNull(frames.get(0).timestamp);
        assertNull(frames.get(1).timestamp);
    }

    @Test
    @Order(11)
    void testExifStyleTimestamp() throws Exception {
        // EXIF uses "yyyy:MM:dd HH:mm:ss" format
        insertFace("/photos/exif.jpg", 100, 100, 200, 200, 0.9f, 15,
                "2021:05:20 14:30:00", null);

        insertCluster(15, "ExifTsTest");
        List<TimelapseFrame> frames = service.loadFramesForPerson(15);
        assertEquals(1, frames.size());
        assertEquals(LocalDateTime.of(2021, 5, 20, 14, 30, 0), frames.get(0).timestamp);
    }

    @Test
    @Order(12)
    void testTimelapseFrameHelpers() {
        TimelapseFrame frame = new TimelapseFrame();
        frame.bboxX1 = 100;
        frame.bboxY1 = 50;
        frame.bboxX2 = 300;
        frame.bboxY2 = 250;
        frame.confidence = 0.95f;
        frame.imagePath = "/photos/test.jpg";

        assertEquals(200, frame.getFaceWidth());
        assertEquals(200, frame.getFaceHeight());
        assertEquals(200f, frame.getFaceCenterX(), 0.01f);
        assertEquals(150f, frame.getFaceCenterY(), 0.01f);
        assertNotNull(frame.toString());
    }
}
