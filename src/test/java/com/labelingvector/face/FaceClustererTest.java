package com.labelingvector.face;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for FaceClusterer — pure Java, no ONNX models required.
 * Tests clustering logic with synthetic face embeddings.
 */
class FaceClustererTest {

    private FaceClusterer clusterer;

    @BeforeEach
    void setUp() {
        clusterer = new FaceClusterer();
    }

    // --- Helper: create a random unit-length embedding ---
    private static float[] randomEmbedding(Random rng, int dim) {
        float[] v = new float[dim];
        float norm = 0;
        for (int i = 0; i < dim; i++) {
            v[i] = (float) rng.nextGaussian();
            norm += v[i] * v[i];
        }
        norm = (float) Math.sqrt(norm);
        for (int i = 0; i < dim; i++) v[i] /= norm;
        return v;
    }

    // --- Helper: create embedding near a centroid with controlled noise ---
    private static float[] nearEmbedding(float[] centroid, Random rng, float noiseScale) {
        float[] v = new float[centroid.length];
        float norm = 0;
        for (int i = 0; i < centroid.length; i++) {
            v[i] = centroid[i] + (float) rng.nextGaussian() * noiseScale;
            norm += v[i] * v[i];
        }
        norm = (float) Math.sqrt(norm);
        for (int i = 0; i < centroid.length; i++) v[i] /= norm;
        return v;
    }

    @Test
    void testEmptyInput() {
        List<FaceClusterer.FaceCluster> result = clusterer.cluster(new ArrayList<>(), new ArrayList<>());
        assertTrue(result.isEmpty(), "Empty input should produce empty clusters");
    }

    @Test
    void testSingleFace() {
        List<Integer> ids = List.of(1);
        List<float[]> embs = List.of(randomEmbedding(new Random(42), 512));
        List<FaceClusterer.FaceCluster> result = clusterer.cluster(ids, embs);
        assertEquals(1, result.size(), "Single face should produce exactly 1 cluster");
        assertEquals(1, result.get(0).getSize());
    }

    @Test
    void testMismatchedLengthsThrows() {
        List<Integer> ids = List.of(1, 2);
        List<float[]> embs = List.of(randomEmbedding(new Random(42), 512));
        assertThrows(IllegalArgumentException.class, () -> clusterer.cluster(ids, embs),
                "Mismatched ids/embeddings should throw");
    }

    @Test
    void testTwoDistinctPersons() {
        Random rng = new Random(42);
        int dim = 512;
        
        // Create 2 maximally separated centroids: one along +axis, one along -axis
        float[] centroidA = new float[dim];
        float[] centroidB = new float[dim];
        // Person A: strong positive in first half, negative in second half
        for (int i = 0; i < dim / 2; i++) { centroidA[i] = 1.0f; centroidB[i] = -1.0f; }
        for (int i = dim / 2; i < dim; i++) { centroidA[i] = -1.0f; centroidB[i] = 1.0f; }
        // L2-normalize
        float normA = 0, normB = 0;
        for (int i = 0; i < dim; i++) { normA += centroidA[i] * centroidA[i]; normB += centroidB[i] * centroidB[i]; }
        normA = (float) Math.sqrt(normA); normB = (float) Math.sqrt(normB);
        for (int i = 0; i < dim; i++) { centroidA[i] /= normA; centroidB[i] /= normB; }
        
        // 5 faces per person with very small noise (tight clusters)
        List<Integer> ids = new ArrayList<>();
        List<float[]> embs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(i);
            embs.add(nearEmbedding(centroidA, rng, 0.02f));
        }
        for (int i = 5; i < 10; i++) {
            ids.add(i);
            embs.add(nearEmbedding(centroidB, rng, 0.02f));
        }
        
        List<FaceClusterer.FaceCluster> result = clusterer.cluster(ids, embs);
        
        // Filter out noise cluster (id=-1)
        long realClusters = result.stream().filter(c -> c.getClusterId() >= 0).count();
        assertTrue(realClusters >= 2, "Two distinct persons should produce at least 2 clusters, got " + realClusters);
        
        // Total faces assigned should be 10 (across all clusters including noise)
        int totalAssigned = result.stream().mapToInt(FaceClusterer.FaceCluster::getSize).sum();
        assertEquals(10, totalAssigned, "All 10 faces should be assigned to clusters");
    }

    @Test
    void testIdenticalEmbeddingsSingleCluster() {
        int dim = 512;
        float[] centroid = randomEmbedding(new Random(42), dim);
        
        // 5 identical embeddings = 1 cluster
        List<Integer> ids = new ArrayList<>();
        List<float[]> embs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(i);
            embs.add(centroid.clone());
        }
        
        List<FaceClusterer.FaceCluster> result = clusterer.cluster(ids, embs);
        
        // Should produce exactly 1 real cluster (all identical)
        long realClusters = result.stream().filter(c -> c.getClusterId() >= 0).count();
        assertEquals(1, realClusters, "5 identical embeddings should produce 1 cluster");
        
        FaceClusterer.FaceCluster main = result.stream()
                .filter(c -> c.getClusterId() >= 0).findFirst().orElseThrow();
        assertEquals(5, main.getSize(), "Cluster should contain all 5 faces");
    }

    @Test
    void testThreePersonsWithNoise() {
        Random rng = new Random(42);
        int dim = 512;
        
        // 3 maximally separated centroids using orthogonal axis groups
        float[] cA = new float[dim]; // positive first third
        float[] cB = new float[dim]; // positive second third
        float[] cC = new float[dim]; // positive last third
        for (int i = 0; i < dim / 3; i++) cA[i] = 1.0f;
        for (int i = dim / 3; i < 2 * dim / 3; i++) cB[i] = 1.0f;
        for (int i = 2 * dim / 3; i < dim; i++) cC[i] = 1.0f;
        // L2-normalize
        for (float[][] arr : new float[][][]{{cA}, {cB}, {cC}}) {
            float norm = 0;
            for (float v : arr[0]) norm += v * v;
            norm = (float) Math.sqrt(norm);
            for (int i = 0; i < dim; i++) arr[0][i] /= norm;
        }
        
        List<Integer> ids = new ArrayList<>();
        List<float[]> embs = new ArrayList<>();
        int id = 0;
        
        // 4 faces per person with tight noise
        for (int i = 0; i < 4; i++) { ids.add(id++); embs.add(nearEmbedding(cA, rng, 0.02f)); }
        for (int i = 0; i < 4; i++) { ids.add(id++); embs.add(nearEmbedding(cB, rng, 0.02f)); }
        for (int i = 0; i < 4; i++) { ids.add(id++); embs.add(nearEmbedding(cC, rng, 0.02f)); }
        
        // 2 random outliers (noise)
        ids.add(id++); embs.add(randomEmbedding(new Random(999), dim));
        ids.add(id++); embs.add(randomEmbedding(new Random(888), dim));
        
        List<FaceClusterer.FaceCluster> result = clusterer.cluster(ids, embs);
        
        long realClusters = result.stream().filter(c -> c.getClusterId() >= 0).count();
        assertTrue(realClusters >= 2, "3 persons should produce at least 2 clusters, got " + realClusters);
        
        int totalAssigned = result.stream().mapToInt(FaceClusterer.FaceCluster::getSize).sum();
        assertEquals(14, totalAssigned, "All 14 faces should be accounted for");
    }

    @Test
    void testClusterCentroidsComputed() {
        Random rng = new Random(42);
        int dim = 512;
        float[] centroid = randomEmbedding(rng, dim);
        
        List<Integer> ids = new ArrayList<>();
        List<float[]> embs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(i);
            embs.add(nearEmbedding(centroid, rng, 0.03f));
        }
        
        List<FaceClusterer.FaceCluster> result = clusterer.cluster(ids, embs);
        
        for (FaceClusterer.FaceCluster c : result) {
            if (c.getClusterId() >= 0) {
                assertNotNull(c.getCentroid(), "Real cluster should have a computed centroid");
                assertEquals(dim, c.getCentroid().length, "Centroid should have correct dimension");
                
                // Centroid should be L2-normalized (approximately)
                float norm = 0;
                for (float v : c.getCentroid()) norm += v * v;
                norm = (float) Math.sqrt(norm);
                assertEquals(1.0f, norm, 0.01f, "Centroid should be L2-normalized");
            }
        }
    }

    @Test
    void testClusterIdsAreContiguous() {
        Random rng = new Random(42);
        int dim = 512;
        float[] cA = randomEmbedding(new Random(1), dim);
        float[] cB = randomEmbedding(new Random(2), dim);
        
        List<Integer> ids = new ArrayList<>();
        List<float[]> embs = new ArrayList<>();
        for (int i = 0; i < 4; i++) { ids.add(i); embs.add(nearEmbedding(cA, rng, 0.04f)); }
        for (int i = 4; i < 8; i++) { ids.add(i); embs.add(nearEmbedding(cB, rng, 0.04f)); }
        
        List<FaceClusterer.FaceCluster> result = clusterer.cluster(ids, embs);
        
        // Real cluster IDs should be 0, 1, 2, ... (sorted by size descending)
        List<Integer> realIds = result.stream()
                .filter(c -> c.getClusterId() >= 0)
                .map(FaceClusterer.FaceCluster::getClusterId)
                .sorted()
                .toList();
        
        for (int i = 0; i < realIds.size(); i++) {
            assertEquals(i, realIds.get(i), "Cluster IDs should be contiguous starting from 0");
        }
    }

    @Test
    void testCosineDistanceUtility() {
        float[] a = {1, 0, 0};
        float[] b = {0, 1, 0};
        float[] c = {1, 0, 0};
        
        float distAB = FaceEmbedder.cosineDistance(a, b);
        float distAC = FaceEmbedder.cosineDistance(a, c);
        float simAC = FaceEmbedder.cosineSimilarity(a, c);
        
        assertEquals(1.0f, distAB, 0.001f, "Orthogonal vectors should have distance ~1.0");
        assertEquals(0.0f, distAC, 0.001f, "Identical vectors should have distance ~0.0");
        assertEquals(1.0f, simAC, 0.001f, "Identical vectors should have similarity ~1.0");
    }
}
