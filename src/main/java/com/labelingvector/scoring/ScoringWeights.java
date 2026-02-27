package com.labelingvector.scoring;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Configurable weights for photo quality scoring dimensions.
 * Weights are normalized so they sum to 1.0 before use.
 * Persisted to JSON for cross-session persistence.
 */
public class ScoringWeights {

    private static final Logger logger = LoggerFactory.getLogger(ScoringWeights.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    // School weights (default values, tunable via GUI)
    public float wTechnical = 0.20f;
    public float wVisualAppeal = 0.40f;
    public float wSemantic = 0.40f;
    public float wContext = 0.00f;

    /** Similarity threshold for dedup in best-pick selection (0-1, higher = more permissive). */
    public float similarityThreshold = 0.80f;

    /**
     * Compute the weighted ensemble score from school sub-scores.
     * Returns a value in [0, 1] before the 1-10 normalization.
     */
    public float computeWeightedScore(PhotoScore score) {
        float sum = wTechnical + wVisualAppeal + wSemantic + wContext;
        if (sum < 1e-6f) return 0f;

        float weighted = (wTechnical * score.schoolTechnical
                + wVisualAppeal * score.schoolVisualAppeal
                + wSemantic * score.schoolSemantic
                + wContext * score.schoolContext) / sum;

        return Math.max(0f, Math.min(1f, weighted));
    }

    /**
     * Convert weighted [0,1] score to the 1-10 display scale.
     */
    public static float toDisplayScore(float weighted01) {
        return 1f + 9f * weighted01;
    }

    /**
     * Save weights to a JSON file.
     */
    public void save(Path path) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, GSON.toJson(this));
            logger.info("[SCORING-WEIGHTS] Saved weights to {}", path);
        } catch (IOException e) {
            logger.error("[SCORING-WEIGHTS] Failed to save weights: {}", e.getMessage());
        }
    }

    /**
     * Load weights from a JSON file. Returns defaults if file doesn't exist.
     */
    public static ScoringWeights load(Path path) {
        if (Files.exists(path)) {
            try {
                String json = Files.readString(path);
                ScoringWeights loaded = GSON.fromJson(json, ScoringWeights.class);
                logger.info("[SCORING-WEIGHTS] Loaded weights from {}", path);
                return loaded;
            } catch (Exception e) {
                logger.warn("[SCORING-WEIGHTS] Failed to load weights, using defaults: {}", e.getMessage());
            }
        }
        return new ScoringWeights();
    }

    @Override
    public String toString() {
        return String.format("Weights[tech=%.2f visual=%.2f semantic=%.2f ctx=%.2f simThresh=%.2f]",
                wTechnical, wVisualAppeal, wSemantic, wContext, similarityThreshold);
    }
}
