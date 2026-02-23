package com.labelingvector.service;

import com.labelingvector.model.Cluster;
import com.labelingvector.model.LabelHit;
import com.labelingvector.model.Photo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Scores clusters against predefined event types using category-weighted normalized tag weights.
 * 
 * Category multipliers control how much each tag group contributes:
 *   - activities:  3.0x (primary signal — "what am I doing?")
 *   - top_tags:    2.0x (high-level intent)
 *   - scenes:      1.5x (location context)
 *   - objects:     0.3x normally, 2.0x if tag appears in >=60% of photos (dominant objects)
 *   - properties:  0.0x (excluded from event scoring entirely)
 * 
 * Tags are deduplicated across categories per photo (counted once even if in multiple groups).
 * Meal activities (having dinner/lunch/breakfast) only count if food/restaurant context exists.
 */
public class EventTypeScorer {

    private static final Logger logger = LoggerFactory.getLogger(EventTypeScorer.class);

    // Category multipliers
    private static final double WEIGHT_ACTIVITIES = 3.0;
    private static final double WEIGHT_TOP_TAGS = 2.0;
    private static final double WEIGHT_SCENES = 1.5;
    private static final double WEIGHT_OBJECTS_LOW = 0.3;   // objects appearing in <60% of photos
    private static final double WEIGHT_OBJECTS_HIGH = 2.0;  // objects appearing in >=60% of photos
    private static final double OBJECT_DOMINANCE_THRESHOLD = 0.60; // 60%
    private static final double WEIGHT_PROPERTIES = 0.0;    // excluded

    // Meal activities that need food context
    private static final Set<String> MEAL_ACTIVITIES = Set.of(
        "having dinner", "having lunch", "having breakfast"
    );
    private static final Set<String> FOOD_CONTEXT_TAGS = Set.of(
        "restaurant", "cafe", "bar", "bakery", "kitchen", "dining room",
        "food", "cooking", "eating", "drinking", "dining", "dining out",
        "pizza", "sushi", "burger", "sandwich", "pasta", "salad", "steak"
    );

    // Picnic requires food + outdoor in the SAME photo
    private static final Set<String> PICNIC_TAGS = Set.of("picnic");
    private static final Set<String> PICNIC_FOOD_TAGS = Set.of(
        "food", "eating", "drinking", "pizza", "burger", "sandwich", "salad",
        "fruit", "bread", "cake", "ice cream", "barbecue", "cooking",
        "plate", "bowl", "food tray", "blanket"
    );
    private static final Set<String> OUTDOOR_TAGS = Set.of(
        "outdoor", "park", "garden", "meadow", "countryside", "field", "beach",
        "forest", "nature", "natural setting", "trail"
    );

    // Bridge tags for cross-suppression of Boat Trips
    private static final Set<String> BRIDGE_TAGS = Set.of(
        "bridge"
    );
    private static final double BRIDGE_BOAT_SUPPRESSION_FACTOR = 0.70; // reduce Boat Trips by 70% when bridge present

    // Wedding dress requirement — Wedding capped if wedding dress not prominent (< 10% of photos)
    private static final Set<String> WEDDING_DRESS_TAGS = Set.of(
        "wedding dress"
    );
    private static final double WEDDING_DRESS_PROMINENCE_THRESHOLD = 0.10; // 10% of photos
    private static final double WEDDING_CAP_WITHOUT_DRESS = 5.0;

    // Bicycle tags for cross-suppression of Nature/Hiking
    private static final Set<String> BICYCLE_TAGS = Set.of(
        "bicycle", "cycling", "riding a bike", "bicycle helmet"
    );
    // Camping tags for cross-suppression of Nature/Hiking
    private static final Set<String> CAMPING_TAGS = Set.of(
        "tent", "campsite", "campfire", "camping", "sleeping bag", "caravan", "glamping"
    );
    private static final double CROSS_SUPPRESSION_FACTOR = 0.30; // reduce competing type by 30%
    private static final double CROSS_SUPPRESSION_THRESHOLD = 0.25; // tag must be in >=25% of photos

    // Horse tags for cross-suppression of Motorsports
    private static final Set<String> HORSE_TAGS = Set.of(
        "horse", "pony", "horseback riding", "saddle", "riding helmet", "stable", "paddock", "riding arena"
    );
    private static final double HORSE_MOTORSPORT_SUPPRESSION_FACTOR = 0.70; // reduce Motorsport by 70% when horses present
    private static final double HORSE_SUPPRESSION_THRESHOLD = 0.30; // horse tags must be in >=30% of photos

    // Nature's Beauty subject tags — used for concentration-based dominance check
    // These are the specific nature-subject tags we look for in objects + top_tags categories
    private static final Set<String> NATURE_SUBJECT_TAGS = Set.of(
        "flower", "insect", "butterfly", "bird", "mushroom", "plant", "wildlife",
        "snail", "frog", "lizard", "duck", "swan", "tree", "grass"
    );
    private static final double NATURE_DOMINANCE_CONCENTRATION = 0.50; // >=50% of tag weight in objects+top_tags must be nature subjects
    private static final double NATURE_DOMINANCE_PHOTO_THRESHOLD = 0.40; // >=40% of photos must qualify

    // Document dominance tags (strict: only recognized document OBJECTS, not text/signage properties)
    private static final Set<String> DOCUMENT_TAGS = Set.of(
        "document", "paper", "notebook", "whiteboard", "screenshot"
    );
    private static final double DOCUMENT_DOMINANCE_THRESHOLD = 0.70;

    // Home interior dominance tags (strict: actual home-specific scenes, NOT generic 'indoor')
    private static final Set<String> HOME_INTERIOR_TAGS = Set.of(
        "home interior", "living room", "bedroom", "bathroom", "kitchen", "balcony",
        "home", "house"
    );
    private static final double HOME_DOMINANCE_THRESHOLD = 0.65;


    private final List<EventType> eventTypes;

    public EventTypeScorer() {
        this.eventTypes = buildEventTypes();
        logger.info("EventTypeScorer initialized with {} event types, category weights: " +
            "activities={}x, top_tags={}x, scenes={}x, objects={}x/<{}x@{}%, properties={}x",
            eventTypes.size(), WEIGHT_ACTIVITIES, WEIGHT_TOP_TAGS, WEIGHT_SCENES,
            WEIGHT_OBJECTS_LOW, WEIGHT_OBJECTS_HIGH, (int)(OBJECT_DOMINANCE_THRESHOLD*100),
            WEIGHT_PROPERTIES);
    }

    /**
     * Get the ordered list of all event type names.
     */
    public List<String> getEventTypeNames() {
        return eventTypes.stream().map(e -> e.name).collect(Collectors.toList());
    }

    /**
     * Compute category-weighted normalized tag weights for a cluster.
     * 
     * For each photo, tags are deduplicated across all categories (counted once per photo).
     * The raw normalized weight (count/photoCount) is then multiplied by the category multiplier.
     * Objects below 60% get 0.3x, objects at/above 60% get 2.0x.
     * Properties get 0.0x (excluded from event scoring).
     * 
     * Also returns per-category raw counts for prompt building.
     */
    public WeightResult computeNormalizedWeights(Cluster cluster) {
        // Per-category raw counts (for prompt display)
        Map<String, Integer> tagCounts = new LinkedHashMap<>();
        Map<String, Integer> sceneCounts = new LinkedHashMap<>();
        Map<String, Integer> objectCounts = new LinkedHashMap<>();
        Map<String, Integer> activityCounts = new LinkedHashMap<>();
        Map<String, Integer> propertyCounts = new LinkedHashMap<>();

        // Track which category each tag belongs to (for multiplier assignment)
        Map<String, String> tagCategory = new HashMap<>();

        int photoCount = 0;
        boolean clusterHasFoodContext = false;
        int picnicValidPhotos = 0;  // photos with both food AND outdoor
        int bicyclePhotos = 0;      // photos with bicycle-related tags
        int campingPhotos = 0;      // photos with camping-related tags
        int documentPhotos = 0;     // photos with document-related tags
        int homeInteriorPhotos = 0; // photos with home interior tags
        int selfiePhotos = 0;       // photos with selfie property tag
        int bridgePhotos = 0;       // photos with bridge-related tags
        int weddingDressPhotos = 0;  // photos with wedding dress tag
        int horsePhotos = 0;        // photos with horse-related tags
        int natureDominancePhotos = 0; // photos where nature subjects dominate objects+top_tags

        for (Photo photo : cluster.getPhotos()) {
            if (photo.getMetadata() == null) continue;
            photoCount++;

            // Collect per-category counts (a tag can appear in multiple categories)
            countLabels(photo.getMetadata().getTopTags(), tagCounts, tagCategory, "top_tags");
            countLabels(photo.getMetadata().getScenes(), sceneCounts, tagCategory, "scenes");
            countLabels(photo.getMetadata().getObjects(), objectCounts, tagCategory, "objects");
            countLabels(photo.getMetadata().getActivities(), activityCounts, tagCategory, "activities");
            countLabels(photo.getMetadata().getProperties(), propertyCounts, tagCategory, "properties");

            // Collect all tags from this photo for business rule checks
            Set<String> photoTags = new HashSet<>();
            collectTagNames(photoTags, photo.getMetadata().getTopTags());
            collectTagNames(photoTags, photo.getMetadata().getScenes());
            collectTagNames(photoTags, photo.getMetadata().getObjects());
            collectTagNames(photoTags, photo.getMetadata().getActivities());
            collectTagNames(photoTags, photo.getMetadata().getProperties());

            // Check food context for meal-activity business rule
            for (String ft : FOOD_CONTEXT_TAGS) {
                if (photoTags.contains(ft)) {
                    clusterHasFoodContext = true;
                    break;
                }
            }

            // Picnic business rule: count photos with BOTH food AND outdoor
            boolean hasFood = photoTags.stream().anyMatch(PICNIC_FOOD_TAGS::contains);
            boolean hasOutdoor = photoTags.stream().anyMatch(OUTDOOR_TAGS::contains);
            if (hasFood && hasOutdoor) picnicValidPhotos++;

            // Cross-suppression tracking
            if (photoTags.stream().anyMatch(BICYCLE_TAGS::contains)) bicyclePhotos++;
            if (photoTags.stream().anyMatch(CAMPING_TAGS::contains)) campingPhotos++;
            if (photoTags.stream().anyMatch(DOCUMENT_TAGS::contains)) documentPhotos++;
            if (photoTags.stream().anyMatch(HOME_INTERIOR_TAGS::contains)) homeInteriorPhotos++;
            if (photoTags.contains("selfie")) selfiePhotos++;
            if (photoTags.stream().anyMatch(BRIDGE_TAGS::contains)) bridgePhotos++;
            if (photoTags.stream().anyMatch(WEDDING_DRESS_TAGS::contains)) weddingDressPhotos++;
            if (photoTags.stream().anyMatch(HORSE_TAGS::contains)) horsePhotos++;

            // Nature dominance check: concentration of nature-subject tags in objects + top_tags
            // For this photo, compute what fraction of its objects+top_tags scores are nature subjects
            if (photo.getMetadata() != null) {
                double natureWeight = 0.0;
                double totalWeight = 0.0;
                for (LabelHit h : photo.getMetadata().getObjects()) {
                    double s = h.getScore();
                    totalWeight += s;
                    if (NATURE_SUBJECT_TAGS.contains(h.getLabel().toLowerCase())) {
                        natureWeight += s;
                    }
                }
                for (LabelHit h : photo.getMetadata().getTopTags()) {
                    double s = h.getScore();
                    totalWeight += s;
                    if (NATURE_SUBJECT_TAGS.contains(h.getLabel().toLowerCase())) {
                        natureWeight += s;
                    }
                }
                if (totalWeight > 0 && (natureWeight / totalWeight) >= NATURE_DOMINANCE_CONCENTRATION) {
                    natureDominancePhotos++;
                }
            }
        }

        if (photoCount == 0) {
            return new WeightResult(Collections.emptyMap(), tagCounts, sceneCounts,
                objectCounts, activityCounts, propertyCounts, 0);
        }

        // Build deduplicated weighted map
        // Merge all category counts, applying category multiplier
        Map<String, Double> weights = new LinkedHashMap<>();
        final int total = photoCount;

        // Activities: 3.0x
        applyWeights(weights, activityCounts, total, WEIGHT_ACTIVITIES);
        // Top tags: 2.0x
        applyWeights(weights, tagCounts, total, WEIGHT_TOP_TAGS);
        // Scenes: 1.5x
        applyWeights(weights, sceneCounts, total, WEIGHT_SCENES);
        // Objects: 0.3x or 2.0x depending on dominance
        for (Map.Entry<String, Integer> e : objectCounts.entrySet()) {
            double rawWeight = (double) e.getValue() / total;
            double multiplier = rawWeight >= OBJECT_DOMINANCE_THRESHOLD
                ? WEIGHT_OBJECTS_HIGH : WEIGHT_OBJECTS_LOW;
            double weighted = rawWeight * multiplier;
            // Keep highest weight if tag already exists from another category
            weights.merge(e.getKey().toLowerCase(), weighted, Math::max);
        }
        // Properties: 0.0x (skip entirely)

        // Meal-activity business rule: zero out meal activities if no food context
        if (!clusterHasFoodContext) {
            for (String meal : MEAL_ACTIVITIES) {
                if (weights.containsKey(meal)) {
                    logger.debug("Cluster {}: zeroing meal activity '{}' — no food context tags present",
                        cluster.getId(), meal);
                    weights.put(meal, 0.0);
                }
            }
        }

        // Picnic business rule: zero out picnic if no photos have BOTH food AND outdoor
        if (picnicValidPhotos == 0) {
            for (String pt : PICNIC_TAGS) {
                if (weights.containsKey(pt)) {
                    logger.debug("Cluster {}: zeroing '{}' — no photos with both food+outdoor",
                        cluster.getId(), pt);
                    weights.put(pt, 0.0);
                }
            }
        }

        // Sort by weight descending
        Map<String, Double> sorted = weights.entrySet().stream()
            .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue,
                (a, b) -> a, LinkedHashMap::new));

        // Log dominant tags and business rule stats
        logger.debug("Cluster {}: {} weighted tags across {} photos, " +
            "activities={}, scenes={}, objects={} ({}>=60%), top_tags={}, " +
            "bicycle={}/{}, camping={}/{}, document={}/{}, homeInterior={}/{}, " +
            "picnicValid={}/{}, horse={}/{}, natureDom={}/{}, top weighted: {}",
            cluster.getId(), sorted.size(), photoCount,
            activityCounts.size(), sceneCounts.size(), objectCounts.size(),
            objectCounts.entrySet().stream()
                .filter(e -> (double)e.getValue()/total >= OBJECT_DOMINANCE_THRESHOLD).count(),
            tagCounts.size(),
            bicyclePhotos, photoCount, campingPhotos, photoCount,
            documentPhotos, photoCount, homeInteriorPhotos, photoCount,
            picnicValidPhotos, photoCount,
            horsePhotos, photoCount, natureDominancePhotos, photoCount,
            topN(sorted, 10));

        WeightResult wr = new WeightResult(sorted, tagCounts, sceneCounts,
            objectCounts, activityCounts, propertyCounts, photoCount);
        // Store cross-suppression data for scoreEventTypes
        wr.bicycleRatio = (double) bicyclePhotos / photoCount;
        wr.campingRatio = (double) campingPhotos / photoCount;
        wr.documentRatio = (double) documentPhotos / photoCount;
        wr.homeInteriorRatio = (double) homeInteriorPhotos / photoCount;
        wr.selfieRatio = (double) selfiePhotos / photoCount;
        wr.bridgeRatio = (double) bridgePhotos / photoCount;
        wr.weddingDressRatio = (double) weddingDressPhotos / photoCount;
        wr.horseRatio = (double) horsePhotos / photoCount;
        wr.natureDominanceRatio = (double) natureDominancePhotos / photoCount;
        return wr;
    }

    /**
     * Score all event types using tag weights only (no cross-suppression).
     */
    public Map<String, Double> scoreEventTypes(Map<String, Double> tagWeights) {
        return scoreEventTypes(tagWeights, null);
    }

    /**
     * Score all event types for a cluster based on category-weighted tag weights.
     * When WeightResult is provided, applies cross-suppression and dominance-based overrides:
     *   - Bicycle in >=25% of photos → suppress Nature/Hiking by 30%
     *   - Camping in >=25% of photos → suppress Nature/Hiking by 30%
     *   - Documents in >=70% of photos → force "Documents" to top
     * 
     * @return ordered map of event type name -> score, sorted descending by score
     */
    public Map<String, Double> scoreEventTypes(Map<String, Double> tagWeights, WeightResult wr) {
        Map<String, Double> scores = new LinkedHashMap<>();

        for (EventType et : eventTypes) {
            double score = 0.0;
            for (Map.Entry<String, Double> indicator : et.indicators.entrySet()) {
                String tag = indicator.getKey();
                double importance = indicator.getValue();
                Double weight = tagWeights.get(tag);
                if (weight != null) {
                    score += weight * importance;
                }
            }
            scores.put(et.name, score);
        }

        // Apply cross-suppression and dominance rules when WeightResult is available
        if (wr != null) {
            // Bicycle cross-suppression: reduce Nature/Hiking when bikes are present
            if (wr.bicycleRatio >= CROSS_SUPPRESSION_THRESHOLD) {
                Double natureScore = scores.get("Nature/Hiking");
                if (natureScore != null && natureScore > 0) {
                    double suppressed = natureScore * (1.0 - CROSS_SUPPRESSION_FACTOR);
                    scores.put("Nature/Hiking", suppressed);
                    logger.debug("Cross-suppression: Nature/Hiking {} -> {} (bicycle ratio {}%)",
                        natureScore, suppressed, (int)(wr.bicycleRatio * 100));
                }
            }

            // Camping cross-suppression: reduce Nature/Hiking when camping gear is present
            if (wr.campingRatio >= CROSS_SUPPRESSION_THRESHOLD) {
                Double natureScore = scores.get("Nature/Hiking");
                if (natureScore != null && natureScore > 0) {
                    double suppressed = natureScore * (1.0 - CROSS_SUPPRESSION_FACTOR);
                    scores.put("Nature/Hiking", suppressed);
                    logger.debug("Cross-suppression: Nature/Hiking {} -> {} (camping ratio {}%)",
                        natureScore, suppressed, (int)(wr.campingRatio * 100));
                }
            }

            // Bridge cross-suppression: heavily reduce Boat Trips when bridges are present
            if (wr.bridgeRatio >= CROSS_SUPPRESSION_THRESHOLD) {
                Double boatScore = scores.get("Boat Trips");
                if (boatScore != null && boatScore > 0) {
                    double suppressed = boatScore * (1.0 - BRIDGE_BOAT_SUPPRESSION_FACTOR);
                    scores.put("Boat Trips", suppressed);
                    logger.debug("Cross-suppression: Boat Trips {} -> {} (bridge ratio {}%)",
                        boatScore, suppressed, (int)(wr.bridgeRatio * 100));
                }
            }

            // Wedding dress prominence: cap Wedding at 5.0 if wedding dress in < 10% of photos
            if (wr.weddingDressRatio < WEDDING_DRESS_PROMINENCE_THRESHOLD) {
                Double weddingScore = scores.get("Wedding");
                if (weddingScore != null && weddingScore > WEDDING_CAP_WITHOUT_DRESS) {
                    scores.put("Wedding", WEDDING_CAP_WITHOUT_DRESS);
                    logger.debug("Wedding capped at {} (was {}): wedding dress ratio {}% < {}% threshold",
                        WEDDING_CAP_WITHOUT_DRESS, weddingScore,
                        (int)(wr.weddingDressRatio * 100), (int)(WEDDING_DRESS_PROMINENCE_THRESHOLD * 100));
                }
            }

            // Horse cross-suppression: heavily reduce Motorsport when horses are present
            if (wr.horseRatio >= HORSE_SUPPRESSION_THRESHOLD) {
                Double motorsportScore = scores.get("Motorsport");
                if (motorsportScore != null && motorsportScore > 0) {
                    double suppressed = motorsportScore * (1.0 - HORSE_MOTORSPORT_SUPPRESSION_FACTOR);
                    scores.put("Motorsport", suppressed);
                    logger.debug("Cross-suppression: Motorsport {} -> {} (horse ratio {}%)",
                        motorsportScore, suppressed, (int)(wr.horseRatio * 100));
                }
            }

            // Nature's Beauty dominance: boost when >=40% of photos have nature-subject concentration
            if (wr.natureDominanceRatio >= NATURE_DOMINANCE_PHOTO_THRESHOLD) {
                Double natureBeautyScore = scores.get("Nature's Beauty");
                if (natureBeautyScore != null) {
                    double maxScore = scores.values().stream().mapToDouble(Double::doubleValue).max().orElse(0);
                    double boosted = Math.max(natureBeautyScore, maxScore + 5.0);
                    scores.put("Nature's Beauty", boosted);
                    logger.debug("Nature dominance: boosting Nature's Beauty {} -> {} (dominance ratio {}%)",
                        natureBeautyScore, boosted, (int)(wr.natureDominanceRatio * 100));
                }
            }

            // Document dominance: force Documents to top
            if (wr.documentRatio >= DOCUMENT_DOMINANCE_THRESHOLD) {
                double maxScore = scores.values().stream().mapToDouble(Double::doubleValue).max().orElse(0);
                scores.put("Documents", maxScore + 10.0); // force to top
                logger.debug("Document dominance: forcing 'Documents' (ratio {}%)",
                    (int)(wr.documentRatio * 100));
            }

        }

        // Sort descending by score
        return scores.entrySet().stream()
            .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue,
                (a, b) -> a, LinkedHashMap::new));
    }

    /**
     * Get the top N event types with scores > 0.
     */
    public Map<String, Double> topEventTypes(Map<String, Double> scores, int n) {
        return scores.entrySet().stream()
            .filter(e -> e.getValue() > 0.0)
            .limit(n)
            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue,
                (a, b) -> a, LinkedHashMap::new));
    }

    /**
     * Get dominant tags from a category: those appearing in >= threshold% of photos.
     */
    public Map<String, Double> getDominantTags(Map<String, Integer> categoryCounts,
                                                int photoCount, double threshold) {
        if (photoCount == 0) return Collections.emptyMap();
        Map<String, Double> dominant = new LinkedHashMap<>();
        categoryCounts.entrySet().stream()
            .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
            .forEach(e -> {
                double pct = (double) e.getValue() / photoCount;
                if (pct >= threshold) {
                    dominant.put(e.getKey(), pct);
                }
            });
        return dominant;
    }

    // --- Private helpers ---

    private void countLabels(List<LabelHit> hits, Map<String, Integer> counts,
                              Map<String, String> tagCategory, String category) {
        for (LabelHit hit : hits) {
            String tag = hit.getLabel().toLowerCase();
            counts.merge(tag, 1, Integer::sum);
            tagCategory.putIfAbsent(tag, category);
        }
    }

    private void collectTagNames(Set<String> dest, List<LabelHit> hits) {
        for (LabelHit hit : hits) {
            dest.add(hit.getLabel().toLowerCase());
        }
    }

    private void applyWeights(Map<String, Double> weights, Map<String, Integer> counts,
                               int total, double multiplier) {
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            double rawWeight = (double) e.getValue() / total;
            double weighted = rawWeight * multiplier;
            weights.merge(e.getKey().toLowerCase(), weighted, Math::max);
        }
    }

    private String topN(Map<String, Double> weights, int n) {
        return weights.entrySet().stream()
            .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
            .limit(n)
            .map(e -> String.format("%s=%.2f", e.getKey(), e.getValue()))
            .collect(Collectors.joining(", "));
    }

    // --- Event Type Definitions (33 types) ---

    private static List<EventType> buildEventTypes() {
        List<EventType> types = new ArrayList<>();

        types.add(new EventType("Wedding", Map.ofEntries(
            Map.entry("wedding ceremony", 3.0), Map.entry("wedding reception", 3.0),
            Map.entry("wedding ring", 2.5), Map.entry("wedding dress", 2.5),
            Map.entry("bride", 2.5), Map.entry("groom", 2.5),
            Map.entry("bouquet", 1.5), Map.entry("wedding venue", 2.0),
            Map.entry("banquet hall", 1.5), Map.entry("engagement ring", 2.5),
            Map.entry("celebration", 1.0), Map.entry("toasting", 1.0),
            Map.entry("flowers bouquet", 1.0)
        )));

        types.add(new EventType("Anniversaries", Map.ofEntries(
            Map.entry("birthday party", 3.0), Map.entry("birthday cake", 3.0),
            Map.entry("cake candles", 2.5), Map.entry("candle", 1.5),
            Map.entry("balloon", 2.0), Map.entry("gift", 1.5),
            Map.entry("celebrating", 1.5), Map.entry("cake", 1.5),
            Map.entry("party decorations", 2.0), Map.entry("celebration", 1.0),
            Map.entry("toasting", 1.0)
        )));

        types.add(new EventType("Graduations", Map.ofEntries(
            Map.entry("graduation ceremony", 3.0), Map.entry("graduation cap", 3.0),
            Map.entry("diploma", 2.5), Map.entry("academic gown", 2.5),
            Map.entry("campus", 1.5), Map.entry("school", 1.5),
            Map.entry("celebration", 1.0), Map.entry("group photo", 1.0)
        )));

        types.add(new EventType("Baby", Map.ofEntries(
            Map.entry("baby", 3.0), Map.entry("child", 3.0),
            Map.entry("baby shower", 2.5), Map.entry("gender reveal", 2.5),
            Map.entry("stroller", 2.5), Map.entry("toddler", 3.0),
            Map.entry("infant", 3.0), Map.entry("nursery", 2.0),
            Map.entry("diaper", 2.0), Map.entry("pacifier", 2.0),
            Map.entry("crib", 2.0), Map.entry("playground", 1.5)
        )));

        types.add(new EventType("Celebration", Map.ofEntries(
            Map.entry("celebration", 3.0), Map.entry("decorating", 3.0),
            Map.entry("party decorations", 3.0), Map.entry("balloon", 2.5),
            Map.entry("gift", 2.5), Map.entry("cake", 2.5),
            Map.entry("candle", 2.0), Map.entry("confetti", 2.5),
            Map.entry("festive", 2.5), Map.entry("tree", 1.5),
            Map.entry("wreath", 2.0), Map.entry("garland", 2.0),
            Map.entry("fireworks", 2.5), Map.entry("banner", 2.0),
            Map.entry("ribbon", 1.5)
        )));

        types.add(new EventType("Family time", Map.ofEntries(
            Map.entry("baby", 2.0), Map.entry("child", 2.0),
            Map.entry("family gathering", 2.5), Map.entry("family", 2.0),
            Map.entry("group photo", 1.5), Map.entry("home interior", 1.5),
            Map.entry("living room", 1.5), Map.entry("garden", 1.0),
            Map.entry("park", 1.0), Map.entry("playground", 1.5),
            Map.entry("playing with pets", 1.5), Map.entry("stroller", 1.5),
            Map.entry("people", 1.0)
        )));

        types.add(new EventType("Parties", Map.ofEntries(
            Map.entry("dancing", 2.5), Map.entry("nightclub", 2.5),
            Map.entry("bar", 2.0), Map.entry("party decorations", 2.0),
            Map.entry("balloon", 1.5), Map.entry("celebrating", 1.5),
            Map.entry("toasting", 1.5), Map.entry("cocktail", 1.5),
            Map.entry("beer", 1.0), Map.entry("wine", 1.0),
            Map.entry("night", 1.0), Map.entry("crowd", 1.0),
            Map.entry("music", 1.0), Map.entry("dj", 1.5)
        )));

        types.add(new EventType("Sharing food", Map.ofEntries(
            Map.entry("having dinner", 3.0), Map.entry("having lunch", 2.5),
            Map.entry("having breakfast", 2.0), Map.entry("dining out", 3.0),
            Map.entry("restaurant", 3.0), Map.entry("cafe", 2.5),
            Map.entry("bar", 2.0), Map.entry("eating", 2.5),
            Map.entry("drinking", 2.0), Map.entry("cooking", 2.0),
            Map.entry("barbecue", 2.5), Map.entry("food", 2.0),
            Map.entry("dining", 2.0), Map.entry("dining room", 2.0),
            Map.entry("kitchen", 1.5), Map.entry("bakery", 1.5),
            Map.entry("cocktail", 1.5), Map.entry("wine", 1.5),
            Map.entry("beer", 1.5), Map.entry("menu", 1.5),
            Map.entry("table", 1.0)
        )));


        types.add(new EventType("School Events", Map.ofEntries(
            Map.entry("school", 3.0), Map.entry("classroom", 2.5),
            Map.entry("campus", 2.0), Map.entry("school play", 2.5),
            Map.entry("school sports", 2.0), Map.entry("graduation ceremony", 1.5),
            Map.entry("graduation cap", 1.5), Map.entry("library", 1.0),
            Map.entry("studying", 1.0), Map.entry("child", 1.0)
        )));

        types.add(new EventType("City Tour", Map.ofEntries(
            Map.entry("visiting a city", 3.0), Map.entry("sightseeing", 2.5),
            Map.entry("city street", 2.5), Map.entry("downtown", 2.5),
            Map.entry("city skyline", 2.0), Map.entry("city", 2.0),
            Map.entry("urban", 2.0), Map.entry("street", 1.5),
            Map.entry("bridge", 1.5), Map.entry("plaza", 1.5),
            Map.entry("market", 1.5), Map.entry("skyscraper", 1.5),
            Map.entry("subway station", 1.0), Map.entry("landmark", 2.0)
        )));

        types.add(new EventType("Nature/Hiking", Map.ofEntries(
            Map.entry("hiking", 3.0), Map.entry("trail", 2.5),
            Map.entry("forest", 2.5), Map.entry("woods", 2.0),
            Map.entry("mountain", 2.0), Map.entry("valley", 2.0),
            Map.entry("lake", 1.5), Map.entry("river", 1.5),
            Map.entry("waterfall", 2.0), Map.entry("countryside", 1.5),
            Map.entry("meadow", 1.5), Map.entry("nature", 2.0),
            Map.entry("natural setting", 1.5), Map.entry("mountainous", 1.5),
            Map.entry("forest setting", 1.5)
        )));

        types.add(new EventType("Beach", Map.ofEntries(
            Map.entry("beach", 3.0), Map.entry("ocean", 2.5),
            Map.entry("sea", 2.5), Map.entry("coast", 2.0),
            Map.entry("sand", 2.0), Map.entry("seaside", 2.5),
            Map.entry("swimming", 1.5), Map.entry("going to the beach", 2.5),
            Map.entry("beach setting", 2.0), Map.entry("waterfront", 1.5),
            Map.entry("surfing", 2.0), Map.entry("sunbathing", 1.5),
            Map.entry("swimsuit", 1.5)
        )));

        types.add(new EventType("Mountain/ski", Map.ofEntries(
            Map.entry("ski resort", 3.0), Map.entry("skiing", 3.0),
            Map.entry("snowboarding", 3.0), Map.entry("snowy landscape", 2.5),
            Map.entry("mountain", 2.0), Map.entry("mountain cabin", 2.0),
            Map.entry("skis", 2.5), Map.entry("snowboard", 2.5),
            Map.entry("snow", 2.0), Map.entry("mountainous", 1.5),
            Map.entry("cold weather", 1.5), Map.entry("cable car", 2.0),
            Map.entry("chairlift", 2.0)
        )));

        types.add(new EventType("Adventure", Map.ofEntries(
            Map.entry("exploring", 3.0), Map.entry("adventure", 2.5),
            Map.entry("canyon", 2.5), Map.entry("cliff", 2.5),
            Map.entry("waterfall", 2.0), Map.entry("cave", 2.0),
            Map.entry("rock", 1.5), Map.entry("trail", 2.0),
            Map.entry("hiking", 1.5), Map.entry("mountain", 1.5),
            Map.entry("forest", 1.5), Map.entry("nature", 1.5),
            Map.entry("outdoor", 1.0), Map.entry("backpack", 1.5),
            Map.entry("sightseeing", 1.0)
        )));

        types.add(new EventType("Camping", Map.ofEntries(
            Map.entry("camping", 3.5), Map.entry("campsite", 3.0),
            Map.entry("tent", 3.0), Map.entry("campfire", 3.0),
            Map.entry("sleeping bag", 2.5), Map.entry("caravan", 2.5),
            Map.entry("glamping", 3.0), Map.entry("outdoor", 1.5),
            Map.entry("meadow", 1.5), Map.entry("countryside", 1.5),
            Map.entry("nature", 1.5), Map.entry("forest", 1.5),
            Map.entry("relaxing", 1.0), Map.entry("barbecue", 1.5),
            Map.entry("blanket", 1.0)
        )));

        types.add(new EventType("Cycling", Map.ofEntries(
            Map.entry("cycling", 3.5), Map.entry("riding a bike", 3.5),
            Map.entry("bicycle", 3.5), Map.entry("bicycle helmet", 2.5),
            Map.entry("helmet", 1.5), Map.entry("trail", 2.0),
            Map.entry("road", 2.0), Map.entry("highway", 1.5),
            Map.entry("countryside", 1.5), Map.entry("nature", 1.0),
            Map.entry("outdoor", 1.5), Map.entry("sports", 1.5),
            Map.entry("backpack", 1.0)
        )));

        types.add(new EventType("Shopping Trip", Map.ofEntries(
            Map.entry("shopping", 3.0), Map.entry("shopping mall", 2.5),
            Map.entry("store", 2.5), Map.entry("supermarket", 2.0),
            Map.entry("market", 2.0), Map.entry("bookstore", 1.5),
            Map.entry("bag", 1.5), Map.entry("handbag", 1.5),
            Map.entry("city", 1.0), Map.entry("urban", 1.0)
        )));

        types.add(new EventType("Cultural hike", Map.ofEntries(
            Map.entry("museum", 3.0), Map.entry("art gallery", 2.5),
            Map.entry("museum visit", 2.5), Map.entry("art exhibition", 2.5),
            Map.entry("monument", 2.5), Map.entry("historic site", 2.5),
            Map.entry("cathedral", 2.0), Map.entry("temple", 2.0),
            Map.entry("mosque", 2.0), Map.entry("church", 1.5),
            Map.entry("castle", 2.0), Map.entry("palace", 2.0),
            Map.entry("ruins", 2.0), Map.entry("painting", 1.5),
            Map.entry("sculpture", 1.5), Map.entry("culture", 2.0),
            Map.entry("visiting a monument", 2.0), Map.entry("artistic", 1.0)
        )));

        types.add(new EventType("Boat Trips", Map.ofEntries(
            Map.entry("boat trip", 3.0), Map.entry("boat", 2.5),
            Map.entry("ship", 2.5), Map.entry("cruise ship", 3.0),
            Map.entry("harbor", 2.0), Map.entry("marina", 2.0),
            Map.entry("boat dock", 2.0), Map.entry("ocean", 1.5),
            Map.entry("sea", 1.5), Map.entry("waterfront", 1.5),
            Map.entry("sailing", 2.5), Map.entry("ferry", 2.0),
            Map.entry("port", 1.5), Map.entry("pier", 1.5)
        )));

        types.add(new EventType("Music time", Map.ofEntries(
            Map.entry("concert", 3.0), Map.entry("festival", 2.5),
            Map.entry("concert hall", 2.0), Map.entry("stage", 2.5),
            Map.entry("performing on stage", 2.5), Map.entry("playing music", 2.0),
            Map.entry("singing", 2.0), Map.entry("dancing", 1.5),
            Map.entry("musical instrument", 2.0), Map.entry("guitar", 1.5),
            Map.entry("drum", 1.5), Map.entry("microphone", 2.0),
            Map.entry("crowd", 1.5), Map.entry("band", 2.0),
            Map.entry("dj", 2.0), Map.entry("festival grounds", 2.0),
            Map.entry("music", 2.0)
        )));

        types.add(new EventType("Theater/Shows", Map.ofEntries(
            Map.entry("theater", 3.0), Map.entry("opera house", 2.5),
            Map.entry("performing on stage", 2.5), Map.entry("stage", 2.0),
            Map.entry("cinema", 1.5), Map.entry("costume", 2.0),
            Map.entry("performance", 2.0), Map.entry("drama", 1.5),
            Map.entry("curtain", 1.5), Map.entry("audience", 1.5)
        )));

        types.add(new EventType("Carnival", Map.ofEntries(
            Map.entry("carnival", 3.0), Map.entry("parade", 3.0),
            Map.entry("masquerade", 2.5), Map.entry("costume", 2.5),
            Map.entry("mask", 2.5), Map.entry("float", 2.0),
            Map.entry("festival grounds", 1.5), Map.entry("fair", 2.0),
            Map.entry("amusement park", 2.0), Map.entry("fireworks", 1.5),
            Map.entry("crowd", 1.0), Map.entry("colorful", 1.0),
            Map.entry("celebration", 1.0)
        )));

        types.add(new EventType("Fashion", Map.ofEntries(
            Map.entry("fashion show", 3.0), Map.entry("runway", 3.0),
            Map.entry("exhibition", 2.5), Map.entry("art exhibition", 2.0),
            Map.entry("art gallery", 1.5), Map.entry("modeling", 2.5),
            Map.entry("dress", 1.5), Map.entry("fashion", 2.0),
            Map.entry("spotlight", 1.5), Map.entry("stage", 1.0)
        )));

        types.add(new EventType("Sports", Map.ofEntries(
            Map.entry("sports match", 3.0), Map.entry("race event", 2.5),
            Map.entry("stadium", 2.5), Map.entry("sports field", 2.0),
            Map.entry("playing soccer", 2.5), Map.entry("playing basketball", 2.5),
            Map.entry("playing tennis", 2.5), Map.entry("playing volleyball", 2.0),
            Map.entry("working out", 2.0), Map.entry("running", 2.0),
            Map.entry("jogging", 1.5), Map.entry("swimming", 1.5),
            Map.entry("yoga", 1.5), Map.entry("gym", 2.0),
            Map.entry("soccer ball", 2.0), Map.entry("basketball", 2.0),
            Map.entry("tennis racket", 2.0), Map.entry("sports jersey", 2.0),
            Map.entry("trophy", 1.5), Map.entry("sports", 2.0)
        )));

        types.add(new EventType("Gaming", Map.ofEntries(
            Map.entry("gaming", 3.0), Map.entry("esports", 3.0),
            Map.entry("video game", 2.5), Map.entry("gaming setup", 2.5),
            Map.entry("controller", 2.0), Map.entry("headphones", 1.5),
            Map.entry("monitor", 2.0), Map.entry("laptop", 1.0),
            Map.entry("tv", 1.0)
        )));

        types.add(new EventType("Workshops", Map.ofEntries(
            Map.entry("presenting", 2.5), Map.entry("meeting", 2.0),
            Map.entry("classroom", 2.5), Map.entry("studying", 2.0),
            Map.entry("workshop", 2.5), Map.entry("whiteboard", 2.5),
            Map.entry("lecture hall", 2.5), Map.entry("library", 1.5),
            Map.entry("working on laptop", 1.5), Map.entry("conference room", 2.0),
            Map.entry("work", 1.5), Map.entry("book", 1.0)
        )));

        types.add(new EventType("Motorsport", Map.ofEntries(
            Map.entry("car show", 3.0), Map.entry("motorsport", 3.0),
            Map.entry("race event", 2.5), Map.entry("race track", 2.5),
            Map.entry("racing", 2.5), Map.entry("sports car", 2.5),
            Map.entry("car", 2.0), Map.entry("motorcycle", 2.0),
            Map.entry("driving", 1.5), Map.entry("highway", 1.0)
        )));

        types.add(new EventType("Work Events", Map.ofEntries(
            Map.entry("conference room", 2.5), Map.entry("presenting", 2.5),
            Map.entry("meeting", 2.5), Map.entry("office", 2.0),
            Map.entry("coworking space", 2.0), Map.entry("working on laptop", 1.5),
            Map.entry("whiteboard", 2.0), Map.entry("lecture hall", 1.5),
            Map.entry("badge", 2.0), Map.entry("podium", 2.0),
            Map.entry("name tag", 2.0), Map.entry("work", 1.5)
        )));


        types.add(new EventType("Drinks", Map.ofEntries(
            Map.entry("drinking", 3.0), Map.entry("cocktail", 3.0),
            Map.entry("wine", 2.5), Map.entry("beer", 2.5),
            Map.entry("bar", 3.0), Map.entry("nightclub", 2.0),
            Map.entry("toasting", 2.5), Map.entry("pub", 2.5),
            Map.entry("bottle", 1.5), Map.entry("glass", 1.5),
            Map.entry("night", 1.0)
        )));

        types.add(new EventType("Documents", Map.ofEntries(
            Map.entry("document", 3.5), Map.entry("paper", 3.0),
            Map.entry("notebook", 3.0), Map.entry("whiteboard", 3.0),
            Map.entry("screenshot", 2.5),
            Map.entry("taking notes", 2.0), Map.entry("documenting", 2.0),
            Map.entry("studying", 1.0)
        )));

        types.add(new EventType("Hotel stays", Map.ofEntries(
            Map.entry("hotel", 3.5), Map.entry("hotel room", 3.5),
            Map.entry("hotel lobby", 3.0), Map.entry("resort", 3.0),
            Map.entry("lobby", 2.0), Map.entry("glamping", 2.5),
            Map.entry("bed", 2.0), Map.entry("room key", 2.0),
            Map.entry("towel", 1.5), Map.entry("swimming pool", 1.5),
            Map.entry("balcony", 1.5), Map.entry("spa", 1.5),
            Map.entry("bedroom", 1.5), Map.entry("bathroom", 1.0)
        )));

        types.add(new EventType("Horse Riding", Map.ofEntries(
            Map.entry("horseback riding", 3.5), Map.entry("horse", 3.0),
            Map.entry("pony", 2.5), Map.entry("saddle", 2.5),
            Map.entry("riding helmet", 2.5), Map.entry("stable", 2.5),
            Map.entry("paddock", 2.5), Map.entry("riding arena", 2.5),
            Map.entry("animals", 1.5), Map.entry("nature", 1.0),
            Map.entry("outdoor", 1.0), Map.entry("countryside", 1.0)
        )));

        types.add(new EventType("Nature's Beauty", Map.ofEntries(
            Map.entry("flower", 3.0), Map.entry("insect", 3.0),
            Map.entry("butterfly", 3.0), Map.entry("mushroom", 3.0),
            Map.entry("bird", 2.5), Map.entry("plant", 2.5),
            Map.entry("snail", 2.5), Map.entry("frog", 2.5),
            Map.entry("lizard", 2.5), Map.entry("duck", 2.0),
            Map.entry("swan", 2.0), Map.entry("close-up", 2.0),
            Map.entry("macro", 2.0), Map.entry("nature", 1.5),
            Map.entry("botanical garden", 2.0), Map.entry("garden", 1.5),
            Map.entry("natural setting", 1.5), Map.entry("animals", 1.0)
        )));

        return types;
    }

    // --- Inner classes ---

    private static class EventType {
        final String name;
        final Map<String, Double> indicators;

        EventType(String name, Map<String, Double> indicators) {
            this.name = name;
            this.indicators = indicators;
        }
    }

    /**
     * Result of computing normalized weights, including per-category raw counts
     * for prompt building and the weighted tag map for scoring.
     * Also includes cross-suppression ratios computed during weight analysis.
     */
    public static class WeightResult {
        public final Map<String, Double> weightedTags;
        public final Map<String, Integer> tagCounts;
        public final Map<String, Integer> sceneCounts;
        public final Map<String, Integer> objectCounts;
        public final Map<String, Integer> activityCounts;
        public final Map<String, Integer> propertyCounts;
        public final int photoCount;

        // Cross-suppression ratios (set after construction)
        public double bicycleRatio;
        public double campingRatio;
        public double documentRatio;
        public double homeInteriorRatio;
        public double selfieRatio;
        public double bridgeRatio;
        public double weddingDressRatio;
        public double horseRatio;
        public double natureDominanceRatio;

        WeightResult(Map<String, Double> weightedTags,
                     Map<String, Integer> tagCounts, Map<String, Integer> sceneCounts,
                     Map<String, Integer> objectCounts, Map<String, Integer> activityCounts,
                     Map<String, Integer> propertyCounts, int photoCount) {
            this.weightedTags = weightedTags;
            this.tagCounts = tagCounts;
            this.sceneCounts = sceneCounts;
            this.objectCounts = objectCounts;
            this.activityCounts = activityCounts;
            this.propertyCounts = propertyCounts;
            this.photoCount = photoCount;
        }
    }
}
