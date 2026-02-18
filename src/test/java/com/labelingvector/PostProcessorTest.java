package com.labelingvector;

import com.labelingvector.model.LabelHit;
import com.labelingvector.service.PostProcessor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for PostProcessor: synonym normalization, conflict resolution, tag rules.
 */
class PostProcessorTest {
    
    private PostProcessor postProcessor;
    
    @BeforeEach
    void setUp() {
        postProcessor = new PostProcessor();
    }
    
    @Test
    void testNormalizeSynonyms_automobile() {
        List<LabelHit> hits = new ArrayList<>();
        hits.add(new LabelHit("automobile", "objects", 0.8));
        hits.add(new LabelHit("tree", "objects", 0.7));
        
        List<LabelHit> result = postProcessor.normalizeSynonyms(hits);
        
        assertTrue(result.stream().anyMatch(h -> h.getLabel().equals("car")));
        assertFalse(result.stream().anyMatch(h -> h.getLabel().equals("automobile")));
        assertTrue(result.stream().anyMatch(h -> h.getLabel().equals("tree")));
    }
    
    @Test
    void testNormalizeSynonyms_cellPhone() {
        List<LabelHit> hits = new ArrayList<>();
        hits.add(new LabelHit("cell phone", "objects", 0.6));
        
        List<LabelHit> result = postProcessor.normalizeSynonyms(hits);
        
        assertEquals(1, result.size());
        assertEquals("phone", result.get(0).getLabel());
        assertEquals(0.6, result.get(0).getScore(), 0.0001);
    }
    
    @Test
    void testNormalizeSynonyms_duplicateSynonyms_keepsHigherScore() {
        List<LabelHit> hits = new ArrayList<>();
        hits.add(new LabelHit("cell phone", "objects", 0.6));
        hits.add(new LabelHit("mobile phone", "objects", 0.8));
        
        List<LabelHit> result = postProcessor.normalizeSynonyms(hits);
        
        assertEquals(1, result.size());
        assertEquals("phone", result.get(0).getLabel());
        assertEquals(0.8, result.get(0).getScore(), 0.0001);
    }
    
    @Test
    void testNormalizeSynonyms_noSynonyms() {
        List<LabelHit> hits = new ArrayList<>();
        hits.add(new LabelHit("dog", "objects", 0.9));
        hits.add(new LabelHit("cat", "objects", 0.8));
        
        List<LabelHit> result = postProcessor.normalizeSynonyms(hits);
        
        assertEquals(2, result.size());
    }
    
    @Test
    void testNormalizeSynonyms_emptyList() {
        List<LabelHit> result = postProcessor.normalizeSynonyms(new ArrayList<>());
        assertTrue(result.isEmpty());
    }
    
    @Test
    void testResolveConflicts_indoorOutdoor() {
        List<LabelHit> hits = new ArrayList<>();
        hits.add(new LabelHit("indoor", "properties", 0.7));
        hits.add(new LabelHit("outdoor", "properties", 0.9));
        hits.add(new LabelHit("sunny", "properties", 0.6));
        
        List<LabelHit> result = postProcessor.resolveConflicts(hits);
        
        assertTrue(result.stream().anyMatch(h -> h.getLabel().equals("outdoor")));
        assertFalse(result.stream().anyMatch(h -> h.getLabel().equals("indoor")));
        assertTrue(result.stream().anyMatch(h -> h.getLabel().equals("sunny")));
    }
    
    @Test
    void testResolveConflicts_dayNight() {
        List<LabelHit> hits = new ArrayList<>();
        hits.add(new LabelHit("daytime", "properties", 0.85));
        hits.add(new LabelHit("night", "properties", 0.3));
        
        List<LabelHit> result = postProcessor.resolveConflicts(hits);
        
        assertEquals(1, result.size());
        assertEquals("daytime", result.get(0).getLabel());
    }
    
    @Test
    void testResolveConflicts_noConflicts() {
        List<LabelHit> hits = new ArrayList<>();
        hits.add(new LabelHit("sunny", "properties", 0.8));
        hits.add(new LabelHit("colorful", "properties", 0.7));
        
        List<LabelHit> result = postProcessor.resolveConflicts(hits);
        
        assertEquals(2, result.size());
    }
    
    @Test
    void testResolveConflicts_singleFromGroup() {
        List<LabelHit> hits = new ArrayList<>();
        hits.add(new LabelHit("indoor", "properties", 0.7));
        hits.add(new LabelHit("sunny", "properties", 0.6));
        
        List<LabelHit> result = postProcessor.resolveConflicts(hits);
        
        assertEquals(2, result.size());
    }
    
    @Test
    void testResolveConflicts_emptyList() {
        List<LabelHit> result = postProcessor.resolveConflicts(new ArrayList<>());
        assertTrue(result.isEmpty());
    }
    
    @Test
    void testApplyTagRules_natureFromForest() {
        List<LabelHit> existingTags = new ArrayList<>();
        List<LabelHit> scenes = new ArrayList<>();
        scenes.add(new LabelHit("forest", "scenes", 0.8));
        List<LabelHit> objects = new ArrayList<>();
        List<LabelHit> activities = new ArrayList<>();
        List<LabelHit> properties = new ArrayList<>();
        
        List<LabelHit> result = postProcessor.applyTagRules(existingTags, scenes, objects, activities, properties);
        
        assertTrue(result.stream().anyMatch(h -> h.getLabel().equals("nature")));
        // travel is no longer added by the nature rule (removed to reduce pollution)
        assertFalse(result.stream().anyMatch(h -> h.getLabel().equals("travel")));
    }
    
    @Test
    void testApplyTagRules_foodFromRestaurant() {
        List<LabelHit> existingTags = new ArrayList<>();
        List<LabelHit> scenes = new ArrayList<>();
        scenes.add(new LabelHit("restaurant", "scenes", 0.75));
        List<LabelHit> objects = new ArrayList<>();
        List<LabelHit> activities = new ArrayList<>();
        List<LabelHit> properties = new ArrayList<>();
        
        List<LabelHit> result = postProcessor.applyTagRules(existingTags, scenes, objects, activities, properties);
        
        assertTrue(result.stream().anyMatch(h -> h.getLabel().equals("food")));
    }
    
    @Test
    void testApplyTagRules_celebrationFromWedding() {
        List<LabelHit> existingTags = new ArrayList<>();
        List<LabelHit> scenes = new ArrayList<>();
        List<LabelHit> objects = new ArrayList<>();
        objects.add(new LabelHit("wedding ring", "objects", 0.7));
        List<LabelHit> activities = new ArrayList<>();
        List<LabelHit> properties = new ArrayList<>();
        
        List<LabelHit> result = postProcessor.applyTagRules(existingTags, scenes, objects, activities, properties);
        
        assertTrue(result.stream().anyMatch(h -> h.getLabel().equals("celebration")));
    }
    
    @Test
    void testApplyTagRules_preservesExistingTags() {
        List<LabelHit> existingTags = new ArrayList<>();
        existingTags.add(new LabelHit("people", "top_tags", 0.9));
        List<LabelHit> scenes = new ArrayList<>();
        List<LabelHit> objects = new ArrayList<>();
        List<LabelHit> activities = new ArrayList<>();
        List<LabelHit> properties = new ArrayList<>();
        
        List<LabelHit> result = postProcessor.applyTagRules(existingTags, scenes, objects, activities, properties);
        
        assertTrue(result.stream().anyMatch(h -> h.getLabel().equals("people")));
    }
    
    @Test
    void testApplyTagRules_mergesHigherScore() {
        List<LabelHit> existingTags = new ArrayList<>();
        existingTags.add(new LabelHit("nature", "top_tags", 0.3));
        List<LabelHit> scenes = new ArrayList<>();
        scenes.add(new LabelHit("forest", "scenes", 0.9));
        List<LabelHit> objects = new ArrayList<>();
        List<LabelHit> activities = new ArrayList<>();
        List<LabelHit> properties = new ArrayList<>();
        
        List<LabelHit> result = postProcessor.applyTagRules(existingTags, scenes, objects, activities, properties);
        
        LabelHit nature = result.stream().filter(h -> h.getLabel().equals("nature")).findFirst().orElse(null);
        assertNotNull(nature);
        assertEquals(0.9, nature.getScore(), 0.0001);
    }
    
    @Test
    void testApplyTagRules_resultsSorted() {
        List<LabelHit> existingTags = new ArrayList<>();
        existingTags.add(new LabelHit("people", "top_tags", 0.3));
        List<LabelHit> scenes = new ArrayList<>();
        scenes.add(new LabelHit("forest", "scenes", 0.9));
        List<LabelHit> objects = new ArrayList<>();
        List<LabelHit> activities = new ArrayList<>();
        List<LabelHit> properties = new ArrayList<>();
        
        List<LabelHit> result = postProcessor.applyTagRules(existingTags, scenes, objects, activities, properties);
        
        for (int i = 0; i < result.size() - 1; i++) {
            assertTrue(result.get(i).getScore() >= result.get(i + 1).getScore(),
                "Results should be sorted by score descending");
        }
    }
}
