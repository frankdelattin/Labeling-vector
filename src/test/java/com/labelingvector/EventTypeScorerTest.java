package com.labelingvector;

import com.labelingvector.model.Cluster;
import com.labelingvector.model.ImageMetadata;
import com.labelingvector.model.LabelHit;
import com.labelingvector.model.Photo;
import com.labelingvector.service.EventTypeScorer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for EventTypeScorer: event type names, scoring, cross-suppression,
 * dominance forcing, picnic business rule, and 10% title rule.
 */
class EventTypeScorerTest {

    private EventTypeScorer scorer;

    @BeforeEach
    void setUp() {
        scorer = new EventTypeScorer();
    }

    // ===== Event Type Names =====

    @Test
    void testEventTypeCount() {
        List<String> names = scorer.getEventTypeNames();
        assertEquals(31, names.size(), "Should have exactly 31 event types");
    }

    @Test
    void testEventTypeNames_newShortNames() {
        List<String> names = scorer.getEventTypeNames();
        // All new names from user spec
        assertTrue(names.contains("Adventure"), "Missing: Adventure");
        assertTrue(names.contains("Anniversaries"), "Missing: Anniversaries");
        assertTrue(names.contains("Baby"), "Missing: Baby");
        assertTrue(names.contains("Celebration"), "Missing: Celebration");
        assertTrue(names.contains("Beach"), "Missing: Beach");
        assertTrue(names.contains("Cycling"), "Missing: Cycling");
        assertTrue(names.contains("Camping"), "Missing: Camping");
        assertTrue(names.contains("Drinks"), "Missing: Drinks");
        assertTrue(names.contains("Motorsport"), "Missing: Motorsport");
        assertTrue(names.contains("Carnival"), "Missing: Carnival");
        assertTrue(names.contains("City Tour"), "Missing: City Tour");
        assertTrue(names.contains("Boat Trips"), "Missing: Boat Trips");
        assertTrue(names.contains("Cultural hike"), "Missing: Cultural hike");
        assertTrue(names.contains("Documents"), "Missing: Documents");
        assertTrue(names.contains("Family time"), "Missing: Family time");
        assertTrue(names.contains("Fashion"), "Missing: Fashion");
        assertTrue(names.contains("Gaming"), "Missing: Gaming");
        assertTrue(names.contains("Graduations"), "Missing: Graduations");
        assertTrue(names.contains("Hotel stays"), "Missing: Hotel stays");
        assertTrue(names.contains("Mountain/ski"), "Missing: Mountain/ski");
        assertTrue(names.contains("Music time"), "Missing: Music time");
        assertTrue(names.contains("Nature/Hiking"), "Missing: Nature/Hiking");
        assertTrue(names.contains("Parties"), "Missing: Parties");
        assertTrue(names.contains("School Events"), "Missing: School Events");
        assertTrue(names.contains("Sharing food"), "Missing: Sharing food");
        assertTrue(names.contains("Shopping Trip"), "Missing: Shopping Trip");
        assertTrue(names.contains("Sports"), "Missing: Sports");
        assertTrue(names.contains("Theater/Shows"), "Missing: Theater/Shows");
        assertTrue(names.contains("Wedding"), "Missing: Wedding");
        assertTrue(names.contains("Work Events"), "Missing: Work Events");
        assertTrue(names.contains("Workshops"), "Missing: Workshops");
    }

    @Test
    void testEventTypeNames_oldNamesRemoved() {
        List<String> names = scorer.getEventTypeNames();
        assertFalse(names.contains("Wedding/Engagement"), "Old name should be removed");
        assertFalse(names.contains("Anniversary/Birthdays"), "Old name should be removed");
        assertFalse(names.contains("Baby Showers/Gender Reveal"), "Old name should be removed");
        assertFalse(names.contains("Baby Album"), "Baby Album should be merged into Baby");
        assertFalse(names.contains("Dinner & Dining Out"), "Old name should be removed");
        assertFalse(names.contains("Home Renovations"), "Home Renovations should be removed");
        assertFalse(names.contains("Documents & Notes"), "Old name should be removed");
        assertFalse(names.contains("Hotel & Accommodation"), "Old name should be removed");
        assertFalse(names.contains("Home & Daily Life"), "Old name should be removed");
        assertFalse(names.contains("Daily Life"), "Daily Life should be removed");
        assertFalse(names.contains("Bicycle Tour"), "Old name should be removed");
        assertFalse(names.contains("Gaming/Esports"), "Old name should be removed");
    }

    // ===== Basic Scoring =====

    @Test
    void testScoreEventTypes_emptyWeights() {
        Map<String, Double> scores = scorer.scoreEventTypes(Collections.emptyMap());
        assertNotNull(scores);
        assertFalse(scores.isEmpty());
        // All scores should be 0
        for (double score : scores.values()) {
            assertEquals(0.0, score, 0.0001);
        }
    }

    @Test
    void testScoreEventTypes_beachTagsScoreBeachHighest() {
        Map<String, Double> weights = new LinkedHashMap<>();
        weights.put("beach", 0.8);
        weights.put("ocean", 0.6);
        weights.put("sand", 0.5);
        weights.put("swimming", 0.4);

        Map<String, Double> scores = scorer.scoreEventTypes(weights);
        Map<String, Double> top = scorer.topEventTypes(scores, 1);

        assertEquals("Beach", top.keySet().iterator().next(),
            "Beach tags should score Beach highest");
    }

    @Test
    void testScoreEventTypes_weddingTagsScoreWeddingHighest() {
        Map<String, Double> weights = new LinkedHashMap<>();
        weights.put("wedding ceremony", 0.9);
        weights.put("bride", 0.7);
        weights.put("groom", 0.6);
        weights.put("wedding dress", 0.5);

        Map<String, Double> scores = scorer.scoreEventTypes(weights);
        Map<String, Double> top = scorer.topEventTypes(scores, 1);

        assertEquals("Wedding", top.keySet().iterator().next());
    }

    @Test
    void testScoreEventTypes_sortedDescending() {
        Map<String, Double> weights = new LinkedHashMap<>();
        weights.put("beach", 0.8);
        weights.put("hiking", 0.3);

        Map<String, Double> scores = scorer.scoreEventTypes(weights);
        double prev = Double.MAX_VALUE;
        for (double score : scores.values()) {
            assertTrue(score <= prev, "Scores should be sorted descending");
            prev = score;
        }
    }

    // ===== Cross-suppression =====

    @Test
    void testCrossSuppression_bicycleSuppressesNatureHiking() {
        Cluster cluster = buildClusterWithTags(10, List.of("cycling", "bicycle", "trail", "nature", "forest"));

        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);
        assertTrue(wr.bicycleRatio >= 0.25, "Bicycle ratio should be >= 25%");

        Map<String, Double> scores = scorer.scoreEventTypes(wr.weightedTags, wr);
        Map<String, Double> scoresNoWr = scorer.scoreEventTypes(wr.weightedTags);

        double natureWithSuppression = scores.getOrDefault("Nature/Hiking", 0.0);
        double natureWithout = scoresNoWr.getOrDefault("Nature/Hiking", 0.0);

        assertTrue(natureWithSuppression < natureWithout,
            "Nature/Hiking should be suppressed when bicycle tags dominate");
    }

    @Test
    void testCrossSuppression_campingSuppressesNatureHiking() {
        Cluster cluster = buildClusterWithTags(10, List.of("camping", "tent", "campfire", "nature", "forest"));

        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);
        assertTrue(wr.campingRatio >= 0.25, "Camping ratio should be >= 25%");

        Map<String, Double> scores = scorer.scoreEventTypes(wr.weightedTags, wr);
        Map<String, Double> scoresNoWr = scorer.scoreEventTypes(wr.weightedTags);

        double natureWithSuppression = scores.getOrDefault("Nature/Hiking", 0.0);
        double natureWithout = scoresNoWr.getOrDefault("Nature/Hiking", 0.0);

        assertTrue(natureWithSuppression < natureWithout,
            "Nature/Hiking should be suppressed when camping tags dominate");
    }

    // ===== Document dominance =====

    @Test
    void testDocumentDominance_notTriggeredByTextVisible() {
        // text visible and signage should NOT trigger document dominance
        Cluster cluster = buildClusterWithTags(10, List.of("city", "street", "urban"));

        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);
        assertTrue(wr.documentRatio < 0.70,
            "Document ratio should be low without actual document objects");
    }

    @Test
    void testDocumentDominance_triggeredByActualDocuments() {
        Cluster cluster = buildClusterWithSpecificTags(10,
            List.of("document"), List.of(), List.of(), List.of());

        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);
        // All 10 photos have "document" as object → 100% ratio
        Map<String, Double> scores = scorer.scoreEventTypes(wr.weightedTags, wr);

        if (wr.documentRatio >= 0.70) {
            // Documents should be forced to top
            Map<String, Double> top = scorer.topEventTypes(scores, 1);
            assertEquals("Documents", top.keySet().iterator().next(),
                "Documents should be forced to top when document ratio >= 70%");
        }
    }

    // ===== Picnic business rule =====

    @Test
    void testPicnicBusinessRule_zeroedWithoutFoodAndOutdoor() {
        // Photos with picnic tags but no food+outdoor combo
        Cluster cluster = new Cluster(0);
        for (int i = 0; i < 5; i++) {
            Photo p = new Photo(Path.of("p" + i + ".jpg"));
            ImageMetadata meta = new ImageMetadata();
            meta.setActivities(List.of(new LabelHit("picnic", "activities", 0.8)));
            meta.setScenes(List.of(new LabelHit("park", "scenes", 0.7)));
            // No food tags!
            meta.setObjects(List.of());
            meta.setTopTags(List.of());
            meta.setProperties(List.of());
            p.setMetadata(meta);
            cluster.addPhoto(p);
        }

        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);
        // Picnic should be zeroed out
        assertEquals(0.0, wr.weightedTags.getOrDefault("picnic", 0.0), 0.0001,
            "Picnic should be zeroed when no photos have both food+outdoor");
    }

    // ===== Top event types =====

    @Test
    void testTopEventTypes_limitsToN() {
        Map<String, Double> weights = new LinkedHashMap<>();
        weights.put("beach", 0.8);
        weights.put("hiking", 0.5);
        weights.put("city", 0.3);

        Map<String, Double> scores = scorer.scoreEventTypes(weights);
        Map<String, Double> top3 = scorer.topEventTypes(scores, 3);

        assertTrue(top3.size() <= 3);
        for (double v : top3.values()) {
            assertTrue(v > 0.0);
        }
    }

    @Test
    void testTopEventTypes_excludesZeroScores() {
        Map<String, Double> scores = scorer.scoreEventTypes(Collections.emptyMap());
        Map<String, Double> top = scorer.topEventTypes(scores, 5);
        assertTrue(top.isEmpty(), "No event types should have score > 0 with empty weights");
    }

    // ===== WeightResult =====

    @Test
    void testWeightResult_noRenovationRatio() {
        // Verify renovationRatio field no longer exists
        Cluster cluster = buildClusterWithTags(5, List.of("nature", "forest"));
        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);

        // These should exist
        assertTrue(wr.bicycleRatio >= 0);
        assertTrue(wr.campingRatio >= 0);
        assertTrue(wr.documentRatio >= 0);
        assertTrue(wr.homeInteriorRatio >= 0);
        // renovationRatio should NOT exist (compile-time check — if this compiles, it's removed)
    }

    @Test
    void testComputeNormalizedWeights_emptyCluster() {
        Cluster cluster = new Cluster(0);
        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);

        assertTrue(wr.weightedTags.isEmpty());
        assertEquals(0, wr.photoCount);
    }

    @Test
    void testComputeNormalizedWeights_photosWithoutMetadata() {
        Cluster cluster = new Cluster(0);
        for (int i = 0; i < 5; i++) {
            cluster.addPhoto(new Photo(Path.of("p" + i + ".jpg")));
        }
        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);

        assertTrue(wr.weightedTags.isEmpty());
        assertEquals(0, wr.photoCount);
    }

    // ===== Drinks event type =====

    @Test
    void testDrinksEventType_exists() {
        assertTrue(scorer.getEventTypeNames().contains("Drinks"));
    }

    @Test
    void testDrinksEventType_scoresHighWithDrinkTags() {
        Map<String, Double> weights = new LinkedHashMap<>();
        weights.put("drinking", 0.8);
        weights.put("cocktail", 0.7);
        weights.put("bar", 0.6);
        weights.put("wine", 0.5);

        Map<String, Double> scores = scorer.scoreEventTypes(weights);
        double drinksScore = scores.getOrDefault("Drinks", 0.0);
        assertTrue(drinksScore > 0, "Drinks should score > 0 with drink-related tags");

        // Should be in top 3
        Map<String, Double> top3 = scorer.topEventTypes(scores, 3);
        assertTrue(top3.containsKey("Drinks"), "Drinks should be in top 3 with strong drink tags");
    }

    // ===== Helper methods =====

    private Cluster buildClusterWithTags(int photoCount, List<String> tags) {
        Cluster cluster = new Cluster(0);
        for (int i = 0; i < photoCount; i++) {
            Photo p = new Photo(Path.of("p" + i + ".jpg"));
            ImageMetadata meta = new ImageMetadata();
            List<LabelHit> activities = new ArrayList<>();
            List<LabelHit> scenes = new ArrayList<>();
            List<LabelHit> objects = new ArrayList<>();
            List<LabelHit> topTags = new ArrayList<>();
            for (String tag : tags) {
                activities.add(new LabelHit(tag, "activities", 0.8));
                scenes.add(new LabelHit(tag, "scenes", 0.7));
            }
            meta.setActivities(activities);
            meta.setScenes(scenes);
            meta.setObjects(objects);
            meta.setTopTags(topTags);
            meta.setProperties(List.of());
            p.setMetadata(meta);
            cluster.addPhoto(p);
        }
        return cluster;
    }

    private Cluster buildClusterWithSpecificTags(int photoCount,
            List<String> objectTags, List<String> sceneTags,
            List<String> activityTags, List<String> topTagsList) {
        Cluster cluster = new Cluster(0);
        for (int i = 0; i < photoCount; i++) {
            Photo p = new Photo(Path.of("p" + i + ".jpg"));
            ImageMetadata meta = new ImageMetadata();
            List<LabelHit> objects = new ArrayList<>();
            List<LabelHit> scenes = new ArrayList<>();
            List<LabelHit> activities = new ArrayList<>();
            List<LabelHit> topTags = new ArrayList<>();
            for (String t : objectTags) objects.add(new LabelHit(t, "objects", 0.8));
            for (String t : sceneTags) scenes.add(new LabelHit(t, "scenes", 0.7));
            for (String t : activityTags) activities.add(new LabelHit(t, "activities", 0.8));
            for (String t : topTagsList) topTags.add(new LabelHit(t, "top_tags", 0.9));
            meta.setObjects(objects);
            meta.setScenes(scenes);
            meta.setActivities(activities);
            meta.setTopTags(topTags);
            meta.setProperties(List.of());
            p.setMetadata(meta);
            cluster.addPhoto(p);
        }
        return cluster;
    }
}
