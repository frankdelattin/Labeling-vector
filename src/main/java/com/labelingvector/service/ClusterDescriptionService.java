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

    private String model = DEFAULT_MODEL;
    private final EventTypeScorer eventTypeScorer;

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

        // Title = ALWAYS the #1 scored event type
        String title = "Unknown";
        if (!topScores.isEmpty()) {
            title = topScores.keySet().iterator().next();
        }
        cluster.setLabel(title);

        logger.info("Cluster {} title='{}', top scores: {}", cluster.getId(), title, topScores);

        // Build prompt for description only (LLM does NOT pick the title)
        Map<String, Double> top3Scores = eventTypeScorer.topEventTypes(eventScores, 3);
        String prompt = buildPrompt(cluster, wr, top3Scores);
        logger.debug("Prompt length: {} chars", prompt.length());

        try {
            String response = callOllama(prompt);
            logger.debug("Raw LLM response: {}", response);

            String description = parseDescription(response);
            cluster.setDescription(description);

            long elapsed = System.currentTimeMillis() - start;
            logger.info("Cluster {} described in {}ms: title='{}', description='{}'",
                cluster.getId(), elapsed, cluster.getLabel(), cluster.getDescription());
            return elapsed;
        } catch (Exception e) {
            logger.error("Failed to generate cluster description: {}", e.getMessage(), e);
            cluster.setDescription("Description unavailable");
            return System.currentTimeMillis() - start;
        }
    }

    /**
     * Build a focused prompt for description generation.
     * Shows top-3 event scores, dominant activities, dominant tags, dominant objects (>=60%),
     * and scene context. Properties are excluded entirely.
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

            // Add midpoint time with time-of-day label for LLM context
            LocalDateTime midpoint = cluster.getStartTime().plus(
                ChronoUnit.MINUTES.between(cluster.getStartTime(), cluster.getEndTime()) / 2,
                ChronoUnit.MINUTES);
            String timeOfDay = getTimeOfDayLabel(midpoint.getHour());
            sb.append(String.format("\nThe midpoint time is %s (%s)",
                midpoint.format(DateTimeFormatter.ofPattern("HH:mm")), timeOfDay));
        }
        sb.append(".\n\n");

        // Event type (already decided)
        sb.append("This cluster is categorized as: \"").append(cluster.getLabel()).append("\"\n");
        if (top3EventScores.size() > 1) {
            sb.append("Also relevant:");
            int i = 0;
            for (Map.Entry<String, Double> entry : top3EventScores.entrySet()) {
                if (i == 0) { i++; continue; } // skip #1, already shown
                sb.append(String.format(" \"%s\" (%.1f)", entry.getKey(), entry.getValue()));
                if (i < top3EventScores.size() - 1) sb.append(",");
                i++;
            }
            sb.append("\n");
        }
        sb.append("\n");

        // Dominant activities (all, sorted by frequency)
        Map<String, Double> domActivities = eventTypeScorer.getDominantTags(wr.activityCounts, pc, 0.15);
        if (!domActivities.isEmpty()) {
            sb.append("Activities detected: ");
            sb.append(domActivities.entrySet().stream()
                .map(e -> String.format("%s (%.0f%%)", e.getKey(), e.getValue() * 100))
                .collect(Collectors.joining(", ")));
            sb.append("\n");
        }

        // Dominant top-level tags
        Map<String, Double> domTags = eventTypeScorer.getDominantTags(wr.tagCounts, pc, 0.20);
        if (!domTags.isEmpty()) {
            sb.append("Main themes: ");
            sb.append(domTags.entrySet().stream()
                .map(e -> String.format("%s (%.0f%%)", e.getKey(), e.getValue() * 100))
                .collect(Collectors.joining(", ")));
            sb.append("\n");
        }

        // Dominant objects (>=60% only)
        Map<String, Double> domObjects = eventTypeScorer.getDominantTags(wr.objectCounts, pc, OBJECT_PROMPT_THRESHOLD);
        if (!domObjects.isEmpty()) {
            sb.append("Key objects (in 60%+ of photos): ");
            sb.append(domObjects.entrySet().stream()
                .map(e -> String.format("%s (%.0f%%)", e.getKey(), e.getValue() * 100))
                .collect(Collectors.joining(", ")));
            sb.append("\n");
        }

        // Scene context (top scenes)
        Map<String, Double> domScenes = eventTypeScorer.getDominantTags(wr.sceneCounts, pc, 0.20);
        if (!domScenes.isEmpty()) {
            sb.append("Locations/scenes: ");
            sb.append(domScenes.entrySet().stream()
                .limit(10)
                .map(e -> String.format("%s (%.0f%%)", e.getKey(), e.getValue() * 100))
                .collect(Collectors.joining(", ")));
            sb.append("\n");
        }

        // Properties are EXCLUDED — not shown to LLM

        sb.append("\nThese are MY personal photos. Write a description of 20 words or less.\n");
        sb.append("Answer: What am I doing here? What event or activity is captured?\n");
        sb.append("Use the dominant activities and objects to make the description specific.\n");
        sb.append("Do NOT repeat the event type name. Be concrete and personal.\n\n");

        // Forbidden words and conditional mentions
        sb.append("STRICT RULES:\n");
        sb.append("- NEVER use the word 'friends' (you cannot determine relationships from photos)\n");
        sb.append("- NEVER mention 'picnic' unless food AND outdoor are both dominant tags\n");
        sb.append("- NEVER mention 'renovation' or 'remodeling' unless renovation/construction tags appear in 30%+ of photos\n");
        sb.append("- NEVER mention 'sea' or 'ocean' unless they appear in the dominant objects or scenes above\n");
        sb.append("- NEVER mention 'tower' unless it appears in the dominant objects above\n");
        sb.append("- NEVER mention 'fashion' unless fashion-related tags are dominant\n");
        sb.append("- Only mention specific objects/scenes that appear in the lists above\n");
        sb.append("- Use the time of day to inform your description (e.g., morning, lunch, evening)\n\n");

        sb.append("Respond EXACTLY in this format (nothing else):\n");
        sb.append("DESCRIPTION: <your 20-word-max description>\n");

        return sb.toString();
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
