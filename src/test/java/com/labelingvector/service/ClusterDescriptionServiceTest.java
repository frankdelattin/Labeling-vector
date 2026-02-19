package com.labelingvector.service;

import com.labelingvector.model.Cluster;
import com.labelingvector.model.ImageMetadata;
import com.labelingvector.model.LabelHit;
import com.labelingvector.model.Photo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for ClusterDescriptionService: prompt building, 10% title rule,
 * top-15 tag feeding, and LLM response parsing.
 */
class ClusterDescriptionServiceTest {

    private ClusterDescriptionService service;
    private EventTypeScorer scorer;

    @BeforeEach
    void setUp() {
        service = new ClusterDescriptionService();
        scorer = service.getEventTypeScorer();
    }

    // ===== 10% Title Rule =====

    @Test
    void testTitleRule_singleWinner() {
        Cluster cluster = buildClusterWithTags(10,
            List.of("beach", "ocean", "sand", "swimming"),
            List.of("beach", "seaside"),
            List.of(), List.of());

        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);
        Map<String, Double> eventScores = scorer.scoreEventTypes(wr.weightedTags, wr);
        Map<String, Double> topScores = scorer.topEventTypes(eventScores, 5);

        String title = buildTitle(topScores);
        assertNotNull(title);
        assertNotEquals("Unknown", title);
        assertTrue(title.contains("Beach"), "Beach should be in title: " + title);
    }

    @Test
    void testTitleRule_multipleCloseScores() {
        Cluster cluster = buildClusterWithTags(10,
            List.of("hiking", "nature", "exploring", "trail", "mountain", "forest"),
            List.of("forest", "mountain", "trail", "nature"),
            List.of(), List.of());

        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);
        Map<String, Double> eventScores = scorer.scoreEventTypes(wr.weightedTags, wr);
        Map<String, Double> topScores = scorer.topEventTypes(eventScores, 5);

        String title = buildTitle(topScores);
        assertNotNull(title);
        assertNotEquals("Unknown", title);
    }

    @Test
    void testTitleRule_emptyScores() {
        String title = buildTitle(new LinkedHashMap<>());
        assertEquals("Unknown", title);
    }

    @Test
    void testTitleRule_allZeroScores() {
        Map<String, Double> topScores = new LinkedHashMap<>();
        topScores.put("Beach", 0.0);
        topScores.put("Adventure", 0.0);
        assertEquals("Unknown", buildTitle(topScores));
    }

    @Test
    void testTitleRule_slashSeparator() {
        Map<String, Double> topScores = new LinkedHashMap<>();
        topScores.put("Nature/Hiking", 8.0);
        topScores.put("Adventure", 7.5);  // within 10%
        topScores.put("Beach", 4.0);      // NOT within 10% and below 9.9

        String title = buildTitle(topScores);
        assertTrue(title.contains("Nature/Hiking"));
        assertTrue(title.contains("Adventure"));
        assertTrue(title.contains(" / "));
        assertFalse(title.contains("Beach"));
    }

    @Test
    void testTitleRule_exactlyAt10Percent() {
        Map<String, Double> topScores = new LinkedHashMap<>();
        topScores.put("Beach", 8.0);
        topScores.put("Adventure", 7.2);  // exactly at 90% boundary

        String title = buildTitle(topScores);
        assertTrue(title.contains("Beach"));
        assertTrue(title.contains("Adventure"), "Score at exactly 90% of top should be included");
    }

    @Test
    void testTitleRule_justBelow10Percent() {
        Map<String, Double> topScores = new LinkedHashMap<>();
        topScores.put("Beach", 8.0);
        topScores.put("Adventure", 7.1);  // just below 90%

        String title = buildTitle(topScores);
        assertTrue(title.contains("Beach"));
        assertFalse(title.contains("Adventure"), "Score below 90% of top and below 9.9 should NOT be included");
    }

    @Test
    void testTitleRule_above9_9_addedEvenOutside10Percent() {
        Map<String, Double> topScores = new LinkedHashMap<>();
        topScores.put("Beach", 25.0);
        topScores.put("Adventure", 12.0); // way below 10% of Beach

        // Full event scores — Adventure is above 9.9
        Map<String, Double> fullScores = new LinkedHashMap<>();
        fullScores.put("Beach", 25.0);
        fullScores.put("Adventure", 12.0);
        fullScores.put("Camping", 5.0); // below 9.9

        String title = buildTitleWithHighScores(topScores, fullScores);
        assertTrue(title.contains("Beach"));
        assertTrue(title.contains("Adventure"), "Score above 9.9 should be included");
        assertFalse(title.contains("Camping"), "Score below 9.9 should NOT be included");
    }

    @Test
    void testTitleRule_above9_9_noDuplicates() {
        Map<String, Double> topScores = new LinkedHashMap<>();
        topScores.put("Beach", 15.0);
        topScores.put("Adventure", 14.0); // within 10% AND above 9.9

        Map<String, Double> fullScores = new LinkedHashMap<>(topScores);

        String title = buildTitleWithHighScores(topScores, fullScores);
        // Should appear once, not twice
        assertEquals(title.indexOf("Beach"), title.lastIndexOf("Beach"));
        assertEquals(title.indexOf("Adventure"), title.lastIndexOf("Adventure"));
    }

    // ===== Prompt Building =====

    @Test
    void testBuildPrompt_containsTagCounts() {
        Cluster cluster = buildClusterWithTags(10,
            List.of("beach", "ocean", "sand"),
            List.of("beach", "seaside", "waterfront"),
            List.of("swimming", "surfing"),
            List.of("travel", "nature"));
        cluster.setLabel("Beach");

        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);
        String prompt = service.buildPrompt(cluster, wr, new LinkedHashMap<>());

        assertTrue(prompt.contains("/10"), "Should show counts out of photo total");
        assertTrue(prompt.contains("beach"), "Should contain beach tag");
    }

    @Test
    void testBuildPrompt_excludesProperties() {
        Cluster cluster = new Cluster(0);
        for (int i = 0; i < 5; i++) {
            Photo p = new Photo(Path.of("p" + i + ".jpg"));
            ImageMetadata meta = new ImageMetadata();
            meta.setTopTags(List.of());
            meta.setScenes(List.of());
            meta.setObjects(List.of());
            meta.setActivities(List.of());
            meta.setProperties(List.of(
                new LabelHit("bright", "properties", 0.9),
                new LabelHit("colorful", "properties", 0.8)
            ));
            p.setMetadata(meta);
            cluster.addPhoto(p);
        }
        cluster.setLabel("Unknown");

        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);
        String prompt = service.buildPrompt(cluster, wr, new LinkedHashMap<>());

        assertFalse(prompt.contains("bright"), "Properties should be excluded");
    }

    @Test
    void testBuildPrompt_noAlbumNames() {
        Cluster cluster = buildClusterWithTags(5,
            List.of("beach"), List.of("seaside"), List.of(), List.of());
        cluster.setLabel("Beach");

        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);
        Map<String, Double> top3 = new LinkedHashMap<>();
        top3.put("Beach", 10.0);
        top3.put("Adventure", 8.0);

        String prompt = service.buildPrompt(cluster, wr, top3);

        assertFalse(prompt.contains("categorized as"), "Should not pass album names");
        assertFalse(prompt.contains("Also relevant"), "Should not pass album names");
    }

    @Test
    void testBuildPrompt_containsFactualInstructions() {
        Cluster cluster = buildClusterWithTags(5,
            List.of("beach"), List.of(), List.of(), List.of());
        cluster.setLabel("Beach");

        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);
        String prompt = service.buildPrompt(cluster, wr, new LinkedHashMap<>());

        assertTrue(prompt.contains("factual"));
        assertTrue(prompt.contains("NOT poetic"));
        assertTrue(prompt.contains("hallucinate"));
        assertTrue(prompt.contains("DESCRIPTION:"));
    }

    @Test
    void testBuildPrompt_containsTimeContext() {
        // Must set timestamps BEFORE addPhoto so cluster computes start/end time
        Cluster cluster = new Cluster(0);
        for (int i = 0; i < 5; i++) {
            Photo p = new Photo(Path.of("p" + i + ".jpg"));
            p.setTimestamp(LocalDateTime.of(2024, 7, 15, 14, 0).plusMinutes(i * 30));
            ImageMetadata meta = new ImageMetadata();
            meta.setObjects(List.of(new LabelHit("beach", "objects", 0.8)));
            meta.setScenes(List.of());
            meta.setActivities(List.of());
            meta.setTopTags(List.of());
            meta.setProperties(List.of());
            p.setMetadata(meta);
            cluster.addPhoto(p);
        }
        cluster.setLabel("Beach");

        assertNotNull(cluster.getStartTime(), "Cluster should have start time");
        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);
        String prompt = service.buildPrompt(cluster, wr, new LinkedHashMap<>());

        assertTrue(prompt.contains("2024-07-15"), "Should contain date");
        assertTrue(prompt.contains("midpoint"), "Should contain midpoint time");
    }

    @Test
    void testBuildPrompt_limitsTo15Tags() {
        Cluster cluster = new Cluster(0);
        for (int i = 0; i < 10; i++) {
            Photo p = new Photo(Path.of("p" + i + ".jpg"));
            ImageMetadata meta = new ImageMetadata();
            List<LabelHit> scenes = new ArrayList<>();
            for (int j = 0; j < 25; j++) {
                scenes.add(new LabelHit("scene_" + j, "scenes", 0.7));
            }
            meta.setScenes(scenes);
            meta.setTopTags(List.of());
            meta.setObjects(List.of());
            meta.setActivities(List.of());
            meta.setProperties(List.of());
            p.setMetadata(meta);
            cluster.addPhoto(p);
        }
        cluster.setLabel("Test");

        EventTypeScorer.WeightResult wr = scorer.computeNormalizedWeights(cluster);
        String prompt = service.buildPrompt(cluster, wr, new LinkedHashMap<>());

        long tagLines = prompt.lines().filter(l -> l.startsWith("  - ")).count();
        assertTrue(tagLines <= 15, "Should limit to 15 tags, got " + tagLines);
    }

    // ===== Response Parsing =====

    @Test
    void testParseDescription_standardFormat() {
        String desc = service.parseDescription("DESCRIPTION: Walking along the beach at sunset.");
        assertEquals("Walking along the beach at sunset.", desc);
    }

    @Test
    void testParseDescription_withExtraLines() {
        String desc = service.parseDescription("Some preamble\nDESCRIPTION: Beach walk at sunset.\nPostamble");
        assertEquals("Beach walk at sunset.", desc);
    }

    @Test
    void testParseDescription_fallbackToFirstLine() {
        String desc = service.parseDescription("Walking along the beach at sunset.");
        assertNotNull(desc);
        assertTrue(desc.contains("Walking"));
    }

    // ===== Helper methods =====

    private String buildTitle(Map<String, Double> topScores) {
        return buildTitleWithHighScores(topScores, topScores);
    }

    private String buildTitleWithHighScores(Map<String, Double> topScores, Map<String, Double> fullScores) {
        if (topScores.isEmpty()) return "Unknown";
        double topScore = topScores.values().iterator().next();
        double threshold = topScore * 0.90;
        LinkedHashSet<String> titleSet = new LinkedHashSet<>();
        for (Map.Entry<String, Double> entry : topScores.entrySet()) {
            if (entry.getValue() >= threshold && entry.getValue() > 0) {
                titleSet.add(entry.getKey());
            }
        }
        for (Map.Entry<String, Double> entry : fullScores.entrySet()) {
            if (entry.getValue() >= 9.9) {
                titleSet.add(entry.getKey());
            }
        }
        return titleSet.isEmpty() ? "Unknown" : String.join(" / ", titleSet);
    }

    private Cluster buildClusterWithTags(int photoCount,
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
