package com.labelingvector;

import com.labelingvector.model.ImageMetadata;
import com.labelingvector.model.Photo;
import com.labelingvector.scoring.PhotoScore;
import com.labelingvector.scoring.PhotoScoringService;
import com.labelingvector.scoring.ScoringWeights;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for the multi-school ensemble photo scoring engine.
 */
class PhotoScoringServiceTest {

    // ===== PhotoScore Tests =====

    @Test
    void testPhotoScore_defaults() {
        PhotoScore s = new PhotoScore();
        assertEquals(0f, s.finalScore);
        assertEquals(0f, s.schoolTechnical);
        assertEquals(0f, s.schoolVisualAppeal);
        assertEquals(0f, s.schoolSemantic);
        assertEquals(0f, s.schoolContext);
        assertFalse(s.isBestPick);
        assertEquals(-1, s.similarityGroup);
    }

    @Test
    void testPhotoScore_toString() {
        PhotoScore s = new PhotoScore();
        s.photoIndex = 3;
        s.imagePath = "/photos/test.jpg";
        s.finalScore = 7.5f;
        s.schoolTechnical = 0.8f;
        s.schoolVisualAppeal = 0.6f;
        s.schoolSemantic = 0.7f;
        s.schoolContext = 0.5f;

        String str = s.toString();
        assertNotNull(str);
        assertTrue(str.contains("idx=3"), "toString should contain idx=3, got: " + str);
        assertTrue(str.contains("test.jpg"), "toString should contain test.jpg, got: " + str);
        assertTrue(str.contains("final="), "toString should contain 'final=', got: " + str);
    }

    // ===== ScoringWeights Tests =====

    @Test
    void testScoringWeights_defaults() {
        ScoringWeights w = new ScoringWeights();
        assertEquals(0.20f, w.wTechnical);
        assertEquals(0.40f, w.wVisualAppeal);
        assertEquals(0.40f, w.wSemantic);
        assertEquals(0.00f, w.wContext);
        assertEquals(0.80f, w.similarityThreshold);
    }

    @Test
    void testScoringWeights_computeWeightedScore() {
        ScoringWeights w = new ScoringWeights();
        PhotoScore s = new PhotoScore();
        s.schoolTechnical = 1.0f;
        s.schoolVisualAppeal = 1.0f;
        s.schoolSemantic = 1.0f;
        s.schoolContext = 1.0f;

        float result = w.computeWeightedScore(s);
        assertEquals(1.0f, result, 0.001f, "All schools at 1.0 should give weighted score of 1.0");
    }

    @Test
    void testScoringWeights_computeWeightedScore_zeros() {
        ScoringWeights w = new ScoringWeights();
        PhotoScore s = new PhotoScore();
        // All schools default to 0.0

        float result = w.computeWeightedScore(s);
        assertEquals(0.0f, result, 0.001f, "All schools at 0.0 should give weighted score of 0.0");
    }

    @Test
    void testScoringWeights_computeWeightedScore_mixed() {
        ScoringWeights w = new ScoringWeights();
        w.wTechnical = 0.5f;
        w.wVisualAppeal = 0.5f;
        w.wSemantic = 0.0f;
        w.wContext = 0.0f;

        PhotoScore s = new PhotoScore();
        s.schoolTechnical = 0.8f;
        s.schoolVisualAppeal = 0.4f;

        float result = w.computeWeightedScore(s);
        // (0.5*0.8 + 0.5*0.4) / (0.5+0.5) = 0.6
        assertEquals(0.6f, result, 0.001f);
    }

    @Test
    void testScoringWeights_toDisplayScore() {
        assertEquals(1.0f, ScoringWeights.toDisplayScore(0.0f), 0.001f);
        assertEquals(10.0f, ScoringWeights.toDisplayScore(1.0f), 0.001f);
        assertEquals(5.5f, ScoringWeights.toDisplayScore(0.5f), 0.001f);
    }

    @Test
    void testScoringWeights_toString() {
        ScoringWeights w = new ScoringWeights();
        String str = w.toString();
        assertNotNull(str);
        assertTrue(str.contains("tech="));
        assertTrue(str.contains("visual="));
        assertTrue(str.contains("semantic="));
        assertTrue(str.contains("ctx="));
    }

    // ===== Cosine Similarity Tests =====

    @Test
    void testCosineSimilarity_identical() {
        float[] a = {1f, 2f, 3f};
        float sim = PhotoScoringService.cosineSimilarity(a, a);
        assertEquals(1.0f, sim, 0.001f);
    }

    @Test
    void testCosineSimilarity_orthogonal() {
        float[] a = {1f, 0f};
        float[] b = {0f, 1f};
        float sim = PhotoScoringService.cosineSimilarity(a, b);
        assertEquals(0.0f, sim, 0.001f);
    }

    @Test
    void testCosineSimilarity_opposite() {
        float[] a = {1f, 0f};
        float[] b = {-1f, 0f};
        float sim = PhotoScoringService.cosineSimilarity(a, b);
        assertEquals(-1.0f, sim, 0.001f);
    }

    @Test
    void testCosineSimilarity_null() {
        float[] a = {1f, 2f};
        assertEquals(0f, PhotoScoringService.cosineSimilarity(null, a));
        assertEquals(0f, PhotoScoringService.cosineSimilarity(a, null));
        assertEquals(0f, PhotoScoringService.cosineSimilarity(null, null));
    }

    @Test
    void testCosineSimilarity_differentLengths() {
        float[] a = {1f, 2f};
        float[] b = {1f, 2f, 3f};
        assertEquals(0f, PhotoScoringService.cosineSimilarity(a, b));
    }

    // ===== Best Picks Selection Tests =====

    @Test
    void testSelectBestPicks_basic() {
        List<PhotoScore> scores = new ArrayList<>();
        // Create 10 photos with orthogonal fingerprints so dedup won't filter any
        float[][] fps = {
            {1,0,0,0,0}, {0,1,0,0,0}, {0,0,1,0,0}, {0,0,0,1,0}, {0,0,0,0,1},
            {1,1,0,0,0}, {0,0,1,1,0}, {0,0,0,1,1}, {1,0,0,0,1}, {0,1,0,1,0}
        };
        for (int i = 0; i < 10; i++) {
            PhotoScore s = new PhotoScore();
            s.photoIndex = i;
            s.imagePath = "/photo" + i + ".jpg";
            s.finalScore = 10 - i; // 10, 9, 8, ...
            s.fingerprint = fps[i];
            scores.add(s);
        }

        // No timestamps -> all singletons -> top 5 picked (MAX_SINGLETON_PICKS=5)
        List<PhotoScore> picks = PhotoScoringService.selectBestPicks(scores, 0.99f);
        assertEquals(5, picks.size());
        // Top scorer should be first pick
        assertEquals(10f, picks.get(0).finalScore, 0.001f);
    }

    @Test
    void testSelectBestPicks_skipsSimilar() {
        List<PhotoScore> scores = new ArrayList<>();

        // Two very similar photos (identical fingerprints)
        PhotoScore s1 = new PhotoScore();
        s1.photoIndex = 0;
        s1.imagePath = "/best.jpg";
        s1.finalScore = 10f;
        s1.fingerprint = new float[]{0.5f, 0.5f, 0.5f};
        scores.add(s1);

        PhotoScore s2 = new PhotoScore();
        s2.photoIndex = 1;
        s2.imagePath = "/best_duplicate.jpg";
        s2.finalScore = 9.5f;
        s2.fingerprint = new float[]{0.5f, 0.5f, 0.5f}; // identical
        scores.add(s2);

        PhotoScore s3 = new PhotoScore();
        s3.photoIndex = 2;
        s3.imagePath = "/different.jpg";
        s3.finalScore = 8f;
        s3.fingerprint = new float[]{0.1f, 0.9f, 0.2f}; // different
        scores.add(s3);

        List<PhotoScore> picks = PhotoScoringService.selectBestPicks(scores, 0.80f);
        // All singletons (no timestamps), top 3 candidates, but s2 dedup-skipped
        assertEquals(2, picks.size());
        assertEquals("/best.jpg", picks.get(0).imagePath);
        assertEquals("/different.jpg", picks.get(1).imagePath);
    }

    @Test
    void testSelectBestPicks_emptyList() {
        List<PhotoScore> picks = PhotoScoringService.selectBestPicks(new ArrayList<>(), 0.80f);
        assertTrue(picks.isEmpty());
    }

    @Test
    void testSelectBestPicks_singlePhoto() {
        List<PhotoScore> scores = new ArrayList<>();
        PhotoScore s = new PhotoScore();
        s.photoIndex = 0;
        s.imagePath = "/only.jpg";
        s.finalScore = 5f;
        s.fingerprint = new float[]{0.5f};
        scores.add(s);

        List<PhotoScore> picks = PhotoScoringService.selectBestPicks(scores, 0.80f);
        assertEquals(1, picks.size());
    }

    @Test
    void testSelectBestPicks_usesClipEmbeddingForDedup() {
        List<PhotoScore> scores = new ArrayList<>();

        PhotoScore s1 = new PhotoScore();
        s1.photoIndex = 0;
        s1.imagePath = "/a.jpg";
        s1.finalScore = 10f;
        s1.fingerprint = new float[]{0.5f, 0.5f};
        s1.embedding = new float[]{1f, 0f, 0f}; // CLIP embedding available
        scores.add(s1);

        PhotoScore s2 = new PhotoScore();
        s2.photoIndex = 1;
        s2.imagePath = "/b.jpg";
        s2.finalScore = 9f;
        s2.fingerprint = new float[]{0.1f, 0.9f}; // different fingerprint
        s2.embedding = new float[]{0.99f, 0.01f, 0f}; // very similar CLIP embedding
        scores.add(s2);

        // Both singletons (no timestamps), but CLIP embeddings very similar -> s2 dedup-skipped
        List<PhotoScore> picks = PhotoScoringService.selectBestPicks(scores, 0.80f);
        assertEquals(1, picks.size());
        assertEquals("/a.jpg", picks.get(0).imagePath);
    }

    // ===== Integration: Score computation pipeline =====

    @Test
    void testScoringWeights_zeroWeights() {
        ScoringWeights w = new ScoringWeights();
        w.wTechnical = 0f;
        w.wVisualAppeal = 0f;
        w.wSemantic = 0f;
        w.wContext = 0f;

        PhotoScore s = new PhotoScore();
        s.schoolTechnical = 0.9f;
        s.schoolVisualAppeal = 0.8f;

        float result = w.computeWeightedScore(s);
        assertEquals(0.0f, result, 0.001f, "Zero weights should give zero score");
    }

    @Test
    void testScoringWeights_singleSchool() {
        ScoringWeights w = new ScoringWeights();
        w.wTechnical = 1.0f;
        w.wVisualAppeal = 0f;
        w.wSemantic = 0f;
        w.wContext = 0f;

        PhotoScore s = new PhotoScore();
        s.schoolTechnical = 0.7f;

        float result = w.computeWeightedScore(s);
        assertEquals(0.7f, result, 0.001f, "Single school at 0.7 should give 0.7");
    }

    @Test
    void testDisplayScore_range() {
        // Weighted score of 0 -> display 1, weighted score of 1 -> display 10
        for (float w = 0f; w <= 1f; w += 0.1f) {
            float display = ScoringWeights.toDisplayScore(w);
            assertTrue(display >= 1f && display <= 10f,
                    "Display score should be in [1,10] range, got " + display);
        }
    }

    // ===== CLIP Embedding in ImageMetadata =====

    @Test
    void testImageMetadata_clipEmbedding() {
        ImageMetadata meta = new ImageMetadata();
        assertNull(meta.getClipEmbedding());

        float[] emb = new float[]{0.1f, 0.2f, 0.3f};
        meta.setClipEmbedding(emb);

        assertNotNull(meta.getClipEmbedding());
        assertEquals(3, meta.getClipEmbedding().length);
        assertEquals(0.2f, meta.getClipEmbedding()[1], 0.0001f);
    }

    // ===== Photo reference in PhotoScore =====

    @Test
    void testPhotoScore_transientFields() {
        PhotoScore s = new PhotoScore();

        // Transient fields should be null by default
        assertNull(s.photo);
        assertNull(s.embedding);
        assertNull(s.fingerprint);

        // Can be set
        Photo p = new Photo(Path.of("test.jpg"));
        s.photo = p;
        assertSame(p, s.photo);

        s.embedding = new float[]{1f, 2f};
        s.fingerprint = new float[]{0.5f, 0.5f};
        assertNotNull(s.embedding);
        assertNotNull(s.fingerprint);
    }
}
