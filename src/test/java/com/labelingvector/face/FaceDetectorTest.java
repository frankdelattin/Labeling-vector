package com.labelingvector.face;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for FaceDetector (SCRFD).
 * Requires det_10g.onnx model to be present in models/face/.
 * Tests are automatically skipped if the model file is not available.
 */
@EnabledIf("modelExists")
class FaceDetectorTest {

    private static final Path MODEL_PATH = Path.of("models", "face", "det_10g.onnx");
    private static FaceDetector detector;

    static boolean modelExists() {
        return Files.exists(MODEL_PATH);
    }

    @BeforeAll
    static void setUp() {
        detector = new FaceDetector(MODEL_PATH);
        assertTrue(detector.initialize(), "FaceDetector should initialize successfully");
    }

    @AfterAll
    static void tearDown() {
        if (detector != null) detector.close();
    }

    // --- Helper: create a synthetic image with a simple "face" pattern ---
    private static BufferedImage createSyntheticFaceImage(int width, int height) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR);
        Graphics2D g = img.createGraphics();
        // Background
        g.setColor(new Color(200, 200, 200));
        g.fillRect(0, 0, width, height);
        // Face-like oval in the center
        g.setColor(new Color(220, 180, 150)); // skin-like color
        int faceW = width / 3;
        int faceH = height / 2;
        g.fillOval(width / 2 - faceW / 2, height / 2 - faceH / 2, faceW, faceH);
        // Eyes
        g.setColor(Color.DARK_GRAY);
        int eyeY = height / 2 - faceH / 6;
        g.fillOval(width / 2 - faceW / 4, eyeY, faceW / 8, faceW / 10);
        g.fillOval(width / 2 + faceW / 8, eyeY, faceW / 8, faceW / 10);
        // Mouth
        g.drawArc(width / 2 - faceW / 6, height / 2 + faceH / 8, faceW / 3, faceH / 6, 200, 140);
        g.dispose();
        return img;
    }

    @Test
    void testInitialization() {
        assertTrue(detector.isInitialized(), "Detector should report initialized after init");
    }

    @Test
    void testDetectOnBlankImage() {
        // Pure white image — no faces expected
        BufferedImage blank = new BufferedImage(640, 480, BufferedImage.TYPE_3BYTE_BGR);
        Graphics2D g = blank.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 640, 480);
        g.dispose();

        List<DetectedFace> faces = detector.detect(blank);
        assertNotNull(faces, "Result should never be null");
        // May or may not detect faces in blank — just verify no crash
        System.out.println("[FaceDetectorTest] Blank image: " + faces.size() + " faces detected");
    }

    @Test
    void testDetectOnSyntheticFace() {
        BufferedImage faceImg = createSyntheticFaceImage(640, 480);
        List<DetectedFace> faces = detector.detect(faceImg);
        assertNotNull(faces, "Result should never be null");
        // Synthetic face may or may not be detected by SCRFD — just verify no crash and valid output
        System.out.println("[FaceDetectorTest] Synthetic face: " + faces.size() + " faces detected");
        for (DetectedFace face : faces) {
            assertTrue(face.getConfidence() > 0, "Confidence should be positive");
            assertTrue(face.getConfidence() <= 1.0f, "Confidence should be <= 1.0");
            assertTrue(face.getX1() >= 0, "X1 should be >= 0");
            assertTrue(face.getY1() >= 0, "Y1 should be >= 0");
            assertTrue(face.getX2() > face.getX1(), "X2 should be > X1");
            assertTrue(face.getY2() > face.getY1(), "Y2 should be > Y1");
            assertTrue(face.getWidth() > 0, "Width should be > 0");
            assertTrue(face.getHeight() > 0, "Height should be > 0");
        }
    }

    @Test
    void testDetectOnSmallImage() {
        // Very small image — should not crash
        BufferedImage small = new BufferedImage(32, 32, BufferedImage.TYPE_3BYTE_BGR);
        List<DetectedFace> faces = detector.detect(small);
        assertNotNull(faces, "Should handle small images without crashing");
        System.out.println("[FaceDetectorTest] Small 32x32 image: " + faces.size() + " faces");
    }

    @Test
    void testDetectOnLargeImage() {
        // Large image — should not OOM and should resize internally
        BufferedImage large = createSyntheticFaceImage(4000, 3000);
        List<DetectedFace> faces = detector.detect(large);
        assertNotNull(faces, "Should handle large images without crashing");
        System.out.println("[FaceDetectorTest] Large 4000x3000 image: " + faces.size() + " faces");
    }

    @Test
    void testDetectedFaceHasAlignedCrop() {
        BufferedImage faceImg = createSyntheticFaceImage(640, 480);
        List<DetectedFace> faces = detector.detect(faceImg);
        for (DetectedFace face : faces) {
            // Every detected face should have an aligned face for embedding
            assertNotNull(face.getAlignedFace(), "Detected face should have aligned crop");
            assertEquals(112, face.getAlignedFace().getWidth(), "Aligned face should be 112 wide");
            assertEquals(112, face.getAlignedFace().getHeight(), "Aligned face should be 112 tall");

            // Should also have display crop
            assertNotNull(face.getCropFace(), "Detected face should have display crop");
            assertTrue(face.getCropFace().getWidth() > 0, "Display crop width > 0");
            assertTrue(face.getCropFace().getHeight() > 0, "Display crop height > 0");
        }
    }

    @Test
    void testDetectedFaceHasLandmarks() {
        BufferedImage faceImg = createSyntheticFaceImage(640, 480);
        List<DetectedFace> faces = detector.detect(faceImg);
        for (DetectedFace face : faces) {
            float[][] lm = face.getLandmarks();
            assertNotNull(lm, "Detected face should have landmarks");
            assertEquals(5, lm.length, "Should have exactly 5 landmark points");
            for (float[] pt : lm) {
                assertEquals(2, pt.length, "Each landmark should be [x, y]");
            }
        }
    }

    @Test
    void testCustomThreshold() {
        BufferedImage faceImg = createSyntheticFaceImage(640, 480);

        // Very high threshold — should detect fewer/no faces
        List<DetectedFace> highThresh = detector.detect(faceImg, 0.99f);
        // Very low threshold — should detect more faces
        List<DetectedFace> lowThresh = detector.detect(faceImg, 0.01f);

        System.out.println("[FaceDetectorTest] High threshold (0.99): " + highThresh.size() + " faces");
        System.out.println("[FaceDetectorTest] Low threshold (0.01): " + lowThresh.size() + " faces");
        assertTrue(lowThresh.size() >= highThresh.size(),
                "Lower threshold should detect >= faces as higher threshold");
    }

    @Test
    void testMultipleCallsConsistent() {
        BufferedImage faceImg = createSyntheticFaceImage(640, 480);

        List<DetectedFace> run1 = detector.detect(faceImg);
        List<DetectedFace> run2 = detector.detect(faceImg);

        assertEquals(run1.size(), run2.size(),
                "Same image should produce same number of detections across runs");
    }
}
