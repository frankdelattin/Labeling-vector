package com.labelingvector.service;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.labelingvector.model.Cluster;
import com.labelingvector.model.LabelHit;
import com.labelingvector.model.Photo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Generates cluster descriptions using a local Ollama LLM.
 * 
 * The cluster TITLE is always the #1 scored event type (no LLM choice).
 * The LLM only generates a 20-word description based on:
 *   - The top 3 event type scores
 *   - Dominant activities (any frequency)
 *   - Dominant top-level tags (any frequency)
 *   - Dominant objects (only those in >=60% of photos)
 *   - Scene context
 *   - Properties are EXCLUDED from the prompt entirely
 */
public class ClusterDescriptionService {

    private static final Logger logger = LoggerFactory.getLogger(ClusterDescriptionService.class);

    private static final String OLLAMA_URL = "http://localhost:11434/api/generate";
    private static final String DEFAULT_MODEL = "phi3:latest";
    private static final int TIMEOUT_MS = 60_000;
    private static final double OBJECT_PROMPT_THRESHOLD = 0.60; // only show objects in >=60% of photos

    // Event types where city/location is NOT relevant in the title
    private static final Set<String> SKIP_CITY_EVENTS = Set.of(
        "Selfies", "Documents", "Gaming"
    );

    private String model = DEFAULT_MODEL;
    private final EventTypeScorer eventTypeScorer;
    private final ReverseGeocodingService geocodingService = new ReverseGeocodingService();

    public ClusterDescriptionService() {
        this.eventTypeScorer = new EventTypeScorer();
    }

    public ClusterDescriptionService(String model) {
        this.model = model;
        this.eventTypeScorer = new EventTypeScorer();
    }

    public void setModel(String model) {
        this.model = model;
    }

    public EventTypeScorer getEventTypeScorer() {
        return eventTypeScorer;
    }

    /**
     * Generate a description for a cluster. Title = always #1 scored event type.
     * Returns the LLM processing time in milliseconds for the timing report.
     */
    public long describeCluster(Cluster cluster) {
        logger.info("Generating LLM description for cluster {} ({} photos)", cluster.getId(), cluster.getPhotoCount());
        long start = System.currentTimeMillis();

        // Compute category-weighted normalized tag weights
        EventTypeScorer.WeightResult wr = eventTypeScorer.computeNormalizedWeights(cluster);
        Map<String, Double> eventScores = eventTypeScorer.scoreEventTypes(wr.weightedTags, wr);
        Map<String, Double> topScores = eventTypeScorer.topEventTypes(eventScores, 5);

        cluster.setNormalizedTagWeights(wr.weightedTags);
        cluster.setEventTypeScores(eventScores);

        // Title rule: include all event types within 10% of top score
        // AND all event types scoring above 9.9 (strong signal)
        // AND "Selfies" if 60%+ photos have selfie property tag
        String title = "Unknown";
        if (!topScores.isEmpty()) {
            double topScore = topScores.values().iterator().next();
            double threshold = topScore * 0.90; // 10% below top
            LinkedHashSet<String> titleSet = new LinkedHashSet<>();
            // First: add all within 10% of top (from top-5)
            for (Map.Entry<String, Double> entry : topScores.entrySet()) {
                if (entry.getValue() >= threshold && entry.getValue() > 0) {
                    titleSet.add(entry.getKey());
                }
            }
            // Second: add ALL event types scoring above 9.9 (from full scores)
            for (Map.Entry<String, Double> entry : eventScores.entrySet()) {
                if (entry.getValue() >= 9.9) {
                    titleSet.add(entry.getKey());
                }
            }
            // Third: selfie business rule — 60%+ selfie property tag → add "Selfies"
            if (wr.selfieRatio >= 0.60) {
                titleSet.add("Selfies");
                logger.debug("Cluster {}: selfie ratio {}% → adding 'Selfies' to title",
                    cluster.getId(), (int)(wr.selfieRatio * 100));
            }
            // Business rule 1: replace 2-3 title combinations with joined album title
            title = resolveJoinedTitle(titleSet);

            // Business rule 2: replace "Food"/"food" → capitalized meal word (Breakfast/Lunch/Dinner)
            if (title.toLowerCase().contains("food")) {
                String mealWord = resolveMealWord(cluster);
                title = title.replace("Food", mealWord)
                             .replace("food", mealWord);
                logger.debug("Cluster {}: replaced 'food' → '{}' in title '{}'",
                    cluster.getId(), mealWord, title);
            }
            // Business rule 3: append city name for location-relevant event types
            boolean skipCity = isSkipCityTitle(titleSet);
            logger.info("Cluster {}: skipCity={}, titleSet={}", cluster.getId(), skipCity, titleSet);
            if (!skipCity) {
                // Check if any photo has GPS
                long gpsCount = cluster.getPhotos().stream()
                    .filter(p -> p.hasGps()).count();
                logger.info("Cluster {}: {} of {} photos have GPS data",
                    cluster.getId(), gpsCount, cluster.getPhotoCount());
                if (gpsCount > 0) {
                    String city = geocodingService.getCityForCluster(cluster);
                    logger.info("Cluster {}: geocoding returned city='{}'", cluster.getId(), city);
                    if (city != null && !city.isBlank()) {
                        title = title + " in " + city;
                    }
                }
            }
        }
        cluster.setLabel(title);

        logger.info("Cluster {} title='{}', top scores: {}", cluster.getId(), title, topScores);

        // LLM description generation is disabled for now (kept for future use).
        // The title is purely score-based and does not need the LLM.
        cluster.setDescription(null);

        long elapsed = System.currentTimeMillis() - start;
        logger.info("Cluster {} scored in {}ms: title='{}'", cluster.getId(), elapsed, cluster.getLabel());
        return elapsed;
    }

    // Tags that indicate food presence in a photo (for meal-time resolution)
    private static final Set<String> FOOD_PHOTO_TAGS = Set.of(
        "food", "eating", "cooking", "dining", "dining out", "restaurant", "cafe",
        "bar", "bakery", "kitchen", "dining room", "having dinner", "having lunch",
        "having breakfast", "barbecue", "pizza", "sushi", "burger", "sandwich",
        "pasta", "salad", "steak", "plate", "bowl", "menu"
    );

    /**
     * Resolve the word "Food" to Breakfast, Lunch, or Dinner based on the timestamp
     * of a representative photo that has food-related tags.
     * Breakfast: 05:00–10:59, Lunch: 11:00–14:59, Dinner: 15:00–04:59
     */
    private String resolveMealWord(Cluster cluster) {
        for (Photo photo : cluster.getPhotos()) {
            if (photo.getMetadata() == null || photo.getTimestamp() == null) continue;
            Set<String> tags = new HashSet<>();
            for (LabelHit h : photo.getMetadata().getTopTags()) tags.add(h.getLabel().toLowerCase());
            for (LabelHit h : photo.getMetadata().getScenes()) tags.add(h.getLabel().toLowerCase());
            for (LabelHit h : photo.getMetadata().getObjects()) tags.add(h.getLabel().toLowerCase());
            for (LabelHit h : photo.getMetadata().getActivities()) tags.add(h.getLabel().toLowerCase());
            if (tags.stream().anyMatch(FOOD_PHOTO_TAGS::contains)) {
                int hour = photo.getTimestamp().getHour();
                if (hour >= 5 && hour < 11) return "Breakfast";
                if (hour >= 11 && hour < 15) return "Lunch";
                return "Dinner";
            }
        }
        return "Dinner"; // fallback
    }

    // --- Joined title lookup (order-independent, loaded from TSV resource) ---

    private static final Map<String, String> JOINED_TITLES_2 = new HashMap<>();
    private static final Map<String, String> JOINED_TITLES_3 = new HashMap<>();

    static {
        loadTitleCombinations();
    }

    /**
     * Make an order-independent key from a set of title strings.
     * Sorts alphabetically and joins with |.
     */
    private static String makeKey(String... titles) {
        List<String> sorted = new ArrayList<>(Arrays.asList(titles));
        Collections.sort(sorted);
        return String.join("|", sorted);
    }

    private static void loadTitleCombinations() {
        Logger log = LoggerFactory.getLogger(ClusterDescriptionService.class);
        try (InputStream is = ClusterDescriptionService.class.getResourceAsStream("/title_combinations.tsv");
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            int count2 = 0, count3 = 0;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                String[] parts = line.split("\t", -1);
                if (parts.length < 4) continue;
                String t1 = parts[0].trim();
                String t2 = parts[1].trim();
                String t3 = parts[2].trim();
                String joined = parts[3].trim();
                if (t1.isEmpty() || t2.isEmpty() || joined.isEmpty()) continue;
                if (t3.isEmpty()) {
                    JOINED_TITLES_2.put(makeKey(t1, t2), joined);
                    count2++;
                } else {
                    JOINED_TITLES_3.put(makeKey(t1, t2, t3), joined);
                    count3++;
                }
            }
            log.info("Loaded title combinations: {} two-title, {} three-title", count2, count3);
        } catch (Exception e) {
            log.warn("Could not load title_combinations.tsv: {}", e.getMessage());
        }
    }

    /**
     * Resolve a set of scored titles into a single joined album title.
     * Uses the TSV lookup table (order-independent).
     * For 2 titles: direct lookup.
     * For 3 titles: direct 3-way lookup.
     * For 4+ titles or no match: joins with " / ".
     */
    private String resolveJoinedTitle(LinkedHashSet<String> titleSet) {
        if (titleSet.isEmpty()) return "Unknown";
        List<String> titles = new ArrayList<>(titleSet);

        if (titles.size() == 2) {
            String key = makeKey(titles.get(0), titles.get(1));
            String joined = JOINED_TITLES_2.get(key);
            if (joined != null) {
                logger.debug("Joined title (2): {} → '{}'", titles, joined);
                return joined;
            }
        }

        if (titles.size() == 3) {
            String key = makeKey(titles.get(0), titles.get(1), titles.get(2));
            String joined = JOINED_TITLES_3.get(key);
            if (joined != null) {
                logger.debug("Joined title (3): {} → '{}'", titles, joined);
                return joined;
            }
        }

        return String.join(" / ", titles);
    }

    /**
     * Check if the title should skip city appending.
     * Returns true if ALL titles in the set are in the skip list.
     */
    private boolean isSkipCityTitle(LinkedHashSet<String> titleSet) {
        for (String t : titleSet) {
            if (!SKIP_CITY_EVENTS.contains(t)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Build a focused prompt for description generation.
     * Feeds the LLM the top 15 dominant tags (merged from all categories except properties)
     * with their occurrence counts. No album names are passed.
     */
    String buildPrompt(Cluster cluster, EventTypeScorer.WeightResult wr,
                       Map<String, Double> top3EventScores) {
        StringBuilder sb = new StringBuilder();
        int pc = wr.photoCount;

        // Context
        sb.append("I have a cluster of ").append(pc).append(" personal photos");
        if (cluster.getStartTime() != null && cluster.getEndTime() != null) {
            DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
            sb.append(" taken from ").append(cluster.getStartTime().format(fmt));
            sb.append(" to ").append(cluster.getEndTime().format(fmt));

            // Add midpoint time with time-of-day label
            LocalDateTime midpoint = cluster.getStartTime().plus(
                ChronoUnit.MINUTES.between(cluster.getStartTime(), cluster.getEndTime()) / 2,
                ChronoUnit.MINUTES);
            String timeOfDay = getTimeOfDayLabel(midpoint.getHour());
            sb.append(String.format("\nThe midpoint time is %s (%s)",
                midpoint.format(DateTimeFormatter.ofPattern("HH:mm")), timeOfDay));
        }
        sb.append(".\n\n");

        // Merge all tag counts EXCEPT properties, sorted by count descending, top 15
        Map<String, Integer> mergedCounts = new LinkedHashMap<>();
        mergeCounts(mergedCounts, wr.tagCounts);
        mergeCounts(mergedCounts, wr.sceneCounts);
        mergeCounts(mergedCounts, wr.objectCounts);
        mergeCounts(mergedCounts, wr.activityCounts);
        // Properties are EXCLUDED

        List<Map.Entry<String, Integer>> top15 = mergedCounts.entrySet().stream()
            .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
            .limit(15)
            .collect(Collectors.toList());

        sb.append("The top tags detected across all photos (tag: count out of ").append(pc).append(" photos):\n");
        for (Map.Entry<String, Integer> entry : top15) {
            sb.append(String.format("  - %s: %d/%d (%.0f%%)\n",
                entry.getKey(), entry.getValue(), pc,
                (double) entry.getValue() / pc * 100));
        }
        sb.append("\n");

        sb.append("These are MY personal photos. Write a factual description of 20 words or less.\n");
        sb.append("Describe ONLY what the tags indicate. What am I doing? What is the setting?\n");
        sb.append("Be descriptive and factual, NOT poetic or creative.\n");
        sb.append("Do NOT invent or imagine anything not supported by the tags above.\n");
        sb.append("Do NOT hallucinate situations, people, or objects not in the tag list.\n");
        sb.append("ONLY reference things that appear in the tag list above.\n\n");

        sb.append("Respond EXACTLY in this format (nothing else):\n");
        sb.append("DESCRIPTION: <your 20-word-max factual description>\n");

        return sb.toString();
    }

    /**
     * Merge tag counts into a target map, summing values for duplicate keys.
     */
    private void mergeCounts(Map<String, Integer> target, Map<String, Integer> source) {
        if (source == null) return;
        for (Map.Entry<String, Integer> e : source.entrySet()) {
            target.merge(e.getKey(), e.getValue(), Integer::sum);
        }
    }

    /**
     * Map hour of day to a human-readable time-of-day label for LLM context.
     */
    private String getTimeOfDayLabel(int hour) {
        if (hour >= 5 && hour < 8) return "early morning";
        if (hour >= 8 && hour < 11) return "morning";
        if (hour >= 11 && hour < 14) return "midday/lunchtime";
        if (hour >= 14 && hour < 17) return "afternoon";
        if (hour >= 17 && hour < 20) return "evening";
        if (hour >= 20 && hour < 23) return "night";
        return "late night";
    }

    /**
     * Call Ollama's /api/generate endpoint.
     */
    String callOllama(String prompt) throws IOException {
        URL url = new URL(OLLAMA_URL);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);

        // Build request JSON
        JsonObject request = new JsonObject();
        request.addProperty("model", model);
        request.addProperty("prompt", prompt);
        request.addProperty("stream", false);

        // Set options for concise output
        JsonObject options = new JsonObject();
        options.addProperty("temperature", 0.3);
        options.addProperty("num_predict", 100);
        request.add("options", options);

        String requestBody = new Gson().toJson(request);
        logger.debug("Ollama request: model={}, prompt_length={}", model, prompt.length());

        try (OutputStream os = conn.getOutputStream()) {
            os.write(requestBody.getBytes(StandardCharsets.UTF_8));
        }

        int responseCode = conn.getResponseCode();
        if (responseCode != 200) {
            String error = readStream(conn.getErrorStream());
            throw new IOException("Ollama returned HTTP " + responseCode + ": " + error);
        }

        String responseBody = readStream(conn.getInputStream());
        JsonObject responseJson = JsonParser.parseString(responseBody).getAsJsonObject();
        return responseJson.get("response").getAsString().trim();
    }

    private String readStream(InputStream is) throws IOException {
        if (is == null) return "";
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            return reader.lines().collect(Collectors.joining("\n"));
        }
    }

    /**
     * Parse the LLM response to extract the DESCRIPTION only.
     * Title is already set from the #1 event type score.
     */
    String parseDescription(String response) {
        String description = null;

        for (String line : response.split("\n")) {
            line = line.trim();
            if (line.toUpperCase().startsWith("DESCRIPTION:")) {
                description = line.substring("DESCRIPTION:".length()).trim();
                break;
            }
        }

        // Fallback: if format wasn't followed, use the first non-empty line
        if (description == null && !response.isEmpty()) {
            for (String line : response.split("\n")) {
                line = line.trim();
                if (!line.isEmpty() && line.length() > 3
                    && !line.toUpperCase().startsWith("TITLE:")
                    && !line.toUpperCase().startsWith("LABEL:")) {
                    description = line;
                    break;
                }
            }
        }

        // Enforce description length
        if (description != null && description.split("\\s+").length > 25) {
            String[] words = description.split("\\s+");
            description = Arrays.stream(words).limit(20).collect(Collectors.joining(" ")) + "...";
        }

        if (description == null || description.isEmpty()) {
            description = "No description available";
            logger.warn("LLM did not return a valid description");
        }

        return description;
    }
}
