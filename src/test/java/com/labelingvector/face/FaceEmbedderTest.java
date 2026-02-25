package com.labelingvector.face;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for FaceEmbedder (ArcFace R50).
 * Requires w600k_r50.onnx model to be present in models/face/.
 * Tests are automatically skipped if the model file is not available.
 */
@EnabledIf("modelExists")
class FaceEmbedderTest {

    private static final Path MODEL_PATH = Path.of("models", "face", "w600k_r50.onnx");
    private static FaceEmbedder embedder;

    static boolean modelExists() {
        return Files.exists(MODEL_PATH);
    }

    @BeforeAll
    static void setUp() {
        embedder = new FaceEmbedder(MODEL_PATH);
        assertTrue(embedder.initialize(), "FaceEmbedder should initialize successfully");
    }

    @AfterAll
    static void tearDown() {
        if (embedder != null) embedder.close();
    }

    private static BufferedImage createAlignedFace(int seed) {
        BufferedImage img = new BufferedImage(112, 112, BufferedImage.TYPE_3BYTE_BGR);
        Graphics2D g = img.createGraphics();
        // Distinct colors per seed so embeddings differ
        g.setColor(new Color((seed * 73) % 256, (seed * 137) % 256, (seed * 211) % 256));
        g.fillRect(0, 0, 112, 112);
        g.setColor(Color.WHITE);
        g.fillOval(25, 25, 20, 20);
        g.fillOval(65, 25, 20, 20);
        g.drawArc(30, 60, 50, 30, 200, 140);
        g.dispose();
        return img;
    }

    @Test
    void testInitialization() {
        assertTrue(embedder.isInitialized(), "Embedder should report initialized");
        assertEquals(512, embedder.getEmbeddingDim(), "Embedding dimension should be 512");
    }

    @Test
    void testEmbedProduces512DimVector() {
        BufferedImage face = createAlignedFace(1);
        float[] emb = embedder.embed(face);

        assertNotNull(emb, "Embedding should not be null");
        assertEquals(512, emb.length, "Embedding should be 512-dimensional");
    }

    @Test
    void testEmbeddingIsL2Normalized() {
        BufferedImage face = createAlignedFace(1);
        float[] emb = embedder.embed(face);
        assertNotNull(emb);

        float norm = 0;
        for (float v : emb) norm += v * v;
        norm = (float) Math.sqrt(norm);

        assertEquals(1.0f, norm, 0.01f, "Embedding should be L2-normalized (norm ≈ 1.0)");
    }

    @Test
    void testEmbeddingDeterministic() {
        BufferedImage face = createAlignedFace(42);
        float[] emb1 = embedder.embed(face);
        float[] emb2 = embedder.embed(face);

        assertNotNull(emb1);
        assertNotNull(emb2);
        assertArrayEquals(emb1, emb2, 1e-6f,
                "Same input should produce identical embeddings");
    }

    @Test
    void testDifferentFacesProduceDifferentEmbeddings() {
        BufferedImage faceA = createAlignedFace(1);
        BufferedImage faceB = createAlignedFace(100);

        float[] embA = embedder.embed(faceA);
        float[] embB = embedder.embed(faceB);

        assertNotNull(embA);
        assertNotNull(embB);

        float sim = FaceEmbedder.cosineSimilarity(embA, embB);
        System.out.println("[FaceEmbedderTest] Similarity between different faces: " + sim);
        // Different synthetic faces should not be perfectly similar
        assertTrue(sim < 0.99f, "Different faces should have similarity < 0.99, got " + sim);
    }

    @Test
    void testSameFaceHighSimilarity() {
        BufferedImage face = createAlignedFace(42);
        float[] emb1 = embedder.embed(face);
        float[] emb2 = embedder.embed(face);

        float sim = FaceEmbedder.cosineSimilarity(emb1, emb2);
        assertEquals(1.0f, sim, 0.001f, "Same face should have similarity ≈ 1.0");
    }

    @Test
    void testNullInputReturnsNull() {
        float[] emb = embedder.embed(null);
        assertNull(emb, "Null input should return null embedding");
    }

    @Test
    void testNon112x112InputStillWorks() {
        // 200x200 image — should be resized internally to 112x112
        BufferedImage large = new BufferedImage(200, 200, BufferedImage.TYPE_3BYTE_BGR);
        Graphics2D g = large.createGraphics();
        g.setColor(Color.BLUE);
        g.fillRect(0, 0, 200, 200);
        g.dispose();

        float[] emb = embedder.embed(large);
        assertNotNull(emb, "Non-112x112 input should still produce an embedding");
        assertEquals(512, emb.length);
    }

    @Test
    void testBatchEmbed() {
        java.util.List<BufferedImage> faces = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            faces.add(createAlignedFace(i));
        }

        java.util.List<float[]> results = embedder.embedBatch(faces);
        assertEquals(5, results.size(), "Batch should return same number of embeddings as inputs");
        for (float[] emb : results) {
            assertNotNull(emb, "Each batch result should be non-null");
            assertEquals(512, emb.length);
        }
    }

    @Test
    void testEmbeddingTimingReasonable() {
        BufferedImage face = createAlignedFace(1);

        // Warm up
        embedder.embed(face);

        // Time 10 embeddings
        long start = System.currentTimeMillis();
        int n = 10;
        for (int i = 0; i < n; i++) {
            embedder.embed(face);
        }
        long elapsed = System.currentTimeMillis() - start;
        double msPerFace = (double) elapsed / n;

        System.out.printf("[FaceEmbedderTest] %d embeddings in %dms (%.1fms/face)%n", n, elapsed, msPerFace);
        // Generous limit: should be well under 2 seconds per face on any hardware
        assertTrue(msPerFace < 2000, "Embedding should take < 2000ms/face, took " + msPerFace);
    }
}
