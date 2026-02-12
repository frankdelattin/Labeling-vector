package com.labelingvector;

import com.labelingvector.clip.SimilarityScorer;
import com.labelingvector.model.LabelHit;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for the SimilarityScorer utility methods.
 */
class SimilarityScorerTest {
    
    @Test
    void testCosineSimilarityIdentical() {
        float[] a = {1.0f, 0.0f, 0.0f};
        float[] b = {1.0f, 0.0f, 0.0f};
        
        double similarity = SimilarityScorer.cosineSimilarity(a, b);
        assertEquals(1.0, similarity, 0.0001);
    }
    
    @Test
    void testCosineSimilarityOrthogonal() {
        float[] a = {1.0f, 0.0f, 0.0f};
        float[] b = {0.0f, 1.0f, 0.0f};
        
        double similarity = SimilarityScorer.cosineSimilarity(a, b);
        assertEquals(0.0, similarity, 0.0001);
    }
    
    @Test
    void testCosineSimilarityOpposite() {
        float[] a = {1.0f, 0.0f, 0.0f};
        float[] b = {-1.0f, 0.0f, 0.0f};
        
        double similarity = SimilarityScorer.cosineSimilarity(a, b);
        assertEquals(-1.0, similarity, 0.0001);
    }
    
    @Test
    void testNormalize() {
        float[] vector = {3.0f, 4.0f, 0.0f};
        float[] normalized = SimilarityScorer.normalize(vector);
        
        assertEquals(0.6f, normalized[0], 0.0001);
        assertEquals(0.8f, normalized[1], 0.0001);
        assertEquals(0.0f, normalized[2], 0.0001);
        
        double norm = Math.sqrt(normalized[0] * normalized[0] + 
                                normalized[1] * normalized[1] + 
                                normalized[2] * normalized[2]);
        assertEquals(1.0, norm, 0.0001);
    }
    
    @Test
    void testAverageAndNormalize() {
        float[] a = {1.0f, 0.0f, 0.0f};
        float[] b = {0.0f, 1.0f, 0.0f};
        
        float[] avg = SimilarityScorer.averageAndNormalize(a, b);
        
        double norm = Math.sqrt(avg[0] * avg[0] + avg[1] * avg[1] + avg[2] * avg[2]);
        assertEquals(1.0, norm, 0.0001);
        
        assertEquals(avg[0], avg[1], 0.0001);
    }
    
    @Test
    void testMergeObjectHits() {
        SimilarityScorer scorer = new SimilarityScorer(null);
        
        List<LabelHit> global = new ArrayList<>();
        global.add(new LabelHit("car", "objects", 0.8));
        global.add(new LabelHit("tree", "objects", 0.7));
        
        List<LabelHit> crops = new ArrayList<>();
        crops.add(new LabelHit("car", "objects", 0.9));
        crops.add(new LabelHit("person", "objects", 0.75));
        
        List<LabelHit> merged = scorer.mergeObjectHits(global, crops);
        
        assertEquals(3, merged.size());
        
        LabelHit car = merged.stream().filter(h -> h.getLabel().equals("car")).findFirst().orElse(null);
        assertNotNull(car);
        assertEquals(0.9, car.getScore(), 0.0001);
    }
}
