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
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Generates cluster descriptions and labels using a local Ollama LLM.
 * Collects all tags from individual photos in a cluster, builds a structured prompt,
 * and asks the LLM to produce:
 *   1. A 20-word-max description answering "What am I doing here? What event is captured?"
 *   2. A 3-word-max label for the photo album.
 */
public class ClusterDescriptionService {

    private static final Logger logger = LoggerFactory.getLogger(ClusterDescriptionService.class);

    private static final String OLLAMA_URL = "http://localhost:11434/api/generate";
    private static final String DEFAULT_MODEL = "phi3:latest";
    private static final int TIMEOUT_MS = 60_000;

    private String model = DEFAULT_MODEL;

    public ClusterDescriptionService() {
    }

    public ClusterDescriptionService(String model) {
        this.model = model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    /**
     * Generate a description and label for a cluster by collecting all photo tags
     * and sending them to the Ollama LLM.
     */
    public void describeCluster(Cluster cluster) {
        logger.info("Generating LLM description for cluster {} ({} photos)", cluster.getId(), cluster.getPhotoCount());
        long start = System.currentTimeMillis();

        String prompt = buildPrompt(cluster);
        logger.debug("Prompt length: {} chars", prompt.length());

        try {
            String response = callOllama(prompt);
            logger.debug("Raw LLM response: {}", response);

            parseResponse(response, cluster);

            logger.info("Cluster {} described in {}ms: label='{}', description='{}'",
                cluster.getId(), System.currentTimeMillis() - start,
                cluster.getLabel(), cluster.getDescription());
        } catch (Exception e) {
            logger.error("Failed to generate cluster description: {}", e.getMessage(), e);
            cluster.setDescription("Description unavailable");
            cluster.setLabel("Unknown");
        }
    }

    /**
     * Build a structured prompt from all photo tags in the cluster.
     */
    String buildPrompt(Cluster cluster) {
        StringBuilder sb = new StringBuilder();

        // Collect aggregated tag data across all photos
        Map<String, Integer> tagCounts = new LinkedHashMap<>();
        Map<String, Integer> sceneCounts = new LinkedHashMap<>();
        Map<String, Integer> objectCounts = new LinkedHashMap<>();
        Map<String, Integer> activityCounts = new LinkedHashMap<>();
        Map<String, Integer> propertyCounts = new LinkedHashMap<>();

        int processedCount = 0;
        for (Photo photo : cluster.getPhotos()) {
            if (photo.getMetadata() == null) continue;
            processedCount++;
            countLabels(photo.getMetadata().getTopTags(), tagCounts);
            countLabels(photo.getMetadata().getScenes(), sceneCounts);
            countLabels(photo.getMetadata().getObjects(), objectCounts);
            countLabels(photo.getMetadata().getActivities(), activityCounts);
            countLabels(photo.getMetadata().getProperties(), propertyCounts);
        }

        // Build the prompt
        sb.append("I have a cluster of ").append(processedCount).append(" personal photos taken ");

        // Add time context
        if (cluster.getStartTime() != null && cluster.getEndTime() != null) {
            DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
            sb.append("from ").append(cluster.getStartTime().format(fmt));
            sb.append(" to ").append(cluster.getEndTime().format(fmt));
        }
        sb.append(".\n\n");

        sb.append("Here are the AI-detected tags across all photos in this cluster:\n\n");

        appendGroup(sb, "Top-level categories", tagCounts);
        appendGroup(sb, "Scenes/locations", sceneCounts);
        appendGroup(sb, "Objects detected", objectCounts);
        appendGroup(sb, "Activities", activityCounts);
        appendGroup(sb, "Photo properties", propertyCounts);

        sb.append("\nThese are MY personal photos. Based on all these tags, answer TWO questions:\n\n");
        sb.append("1. DESCRIPTION: What am I doing here? What is this group of photos documenting? ");
        sb.append("What kind of event or moment is captured? Answer in 20 words or less.\n\n");
        sb.append("2. LABEL: Create a short label of 3 words maximum that best describes this 'photo album'.\n\n");

        sb.append("IMPORTANT RULES:\n");
        sb.append("- Only use words like 'wedding', 'celebration', 'party', or 'feast' if the tags STRONGLY support it. ");
        sb.append("For 'wedding', you need multiple occurrences of tags like bride, groom, wedding dress, ceremony, veil, bouquet. ");
        sb.append("For 'party' or 'celebration', you need multiple tags like party, feast, cake, balloons, dancing, cheering. ");
        sb.append("If the evidence is weak or ambiguous, use a more neutral description like 'gathering', 'social event', or 'outing'.\n");
        sb.append("- Be specific and grounded: only describe what the tags actually show.\n\n");

        sb.append("Respond EXACTLY in this format (no extra text):\n");
        sb.append("DESCRIPTION: <your 20-word-max description>\n");
        sb.append("LABEL: <your 3-word-max label>\n");

        return sb.toString();
    }

    private void countLabels(List<LabelHit> hits, Map<String, Integer> counts) {
        for (LabelHit hit : hits) {
            counts.merge(hit.getLabel(), 1, Integer::sum);
        }
    }

    private void appendGroup(StringBuilder sb, String groupName, Map<String, Integer> counts) {
        if (counts.isEmpty()) return;

        // Sort by frequency descending, take top 20
        List<Map.Entry<String, Integer>> sorted = counts.entrySet().stream()
            .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
            .limit(20)
            .collect(Collectors.toList());

        sb.append("- ").append(groupName).append(": ");
        sb.append(sorted.stream()
            .map(e -> e.getKey() + " (" + e.getValue() + "x)")
            .collect(Collectors.joining(", ")));
        sb.append("\n");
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
     * Parse the LLM response to extract DESCRIPTION and LABEL.
     */
    void parseResponse(String response, Cluster cluster) {
        String description = null;
        String label = null;

        for (String line : response.split("\n")) {
            line = line.trim();
            if (line.toUpperCase().startsWith("DESCRIPTION:")) {
                description = line.substring("DESCRIPTION:".length()).trim();
            } else if (line.toUpperCase().startsWith("LABEL:")) {
                label = line.substring("LABEL:".length()).trim();
            }
        }

        // Fallback: if format wasn't followed, use the whole response
        if (description == null && !response.isEmpty()) {
            // Try to split on newlines and use first meaningful line
            String[] lines = response.split("\n");
            for (String line : lines) {
                line = line.trim();
                if (!line.isEmpty() && line.length() > 3) {
                    description = line;
                    break;
                }
            }
        }

        if (label == null) {
            // Generate a simple label from the description
            if (description != null) {
                String[] words = description.split("\\s+");
                label = Arrays.stream(words).limit(3).collect(Collectors.joining(" "));
            } else {
                label = "Unknown";
            }
        }

        // Enforce limits
        if (description != null && description.split("\\s+").length > 25) {
            String[] words = description.split("\\s+");
            description = Arrays.stream(words).limit(20).collect(Collectors.joining(" ")) + "...";
        }
        if (label.split("\\s+").length > 3) {
            String[] words = label.split("\\s+");
            label = Arrays.stream(words).limit(3).collect(Collectors.joining(" "));
        }

        cluster.setDescription(description != null ? description : "No description available");
        cluster.setLabel(label);
    }
}
