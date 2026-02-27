package com.labelingvector.scoring;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * JSON-file-backed cache for photo scoring results.
 * Stores per-photo scores, best-pick flags, and similarity groups.
 * Cache is scoped per cluster and stored alongside the photo folder.
 */
public class ScoringCacheService {

    private static final Logger logger = LoggerFactory.getLogger(ScoringCacheService.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type SCORE_LIST_TYPE = new TypeToken<List<PhotoScore>>(){}.getType();

    private final Path cacheDir;

    public ScoringCacheService(Path photoFolder) {
        this.cacheDir = photoFolder.resolve(".labeling-vector").resolve("scoring");
    }

    /**
     * Ensure cache directory exists.
     */
    public void initialize() throws IOException {
        Files.createDirectories(cacheDir);
        logger.info("[SCORING-CACHE] Cache dir: {}", cacheDir);
    }

    private Path cacheFile(int clusterId) {
        return cacheDir.resolve("cluster_" + clusterId + "_scores.json");
    }

    /**
     * Clear cached scores for a specific cluster.
     */
    public void clearCluster(int clusterId) {
        Path file = cacheFile(clusterId);
        try {
            if (Files.deleteIfExists(file)) {
                logger.info("[SCORING-CACHE] Cleared cache for cluster {}", clusterId);
            }
        } catch (IOException e) {
            logger.warn("[SCORING-CACHE] Failed to clear cache for cluster {}: {}", clusterId, e.getMessage());
        }
    }

    /**
     * Save scored photos to the cache.
     */
    public void saveScores(int clusterId, List<PhotoScore> scores) {
        if (scores.isEmpty()) return;
        try {
            Files.writeString(cacheFile(clusterId), GSON.toJson(scores));
            logger.info("[SCORING-CACHE] Saved {} scores for cluster {}", scores.size(), clusterId);
        } catch (IOException e) {
            logger.error("[SCORING-CACHE] Failed to save scores for cluster {}: {}", clusterId, e.getMessage());
        }
    }

    /**
     * Load cached scores for a cluster. Returns empty list if no cache exists.
     */
    public List<PhotoScore> loadScores(int clusterId) {
        Path file = cacheFile(clusterId);
        if (!Files.exists(file)) return new ArrayList<>();
        try {
            String json = Files.readString(file);
            List<PhotoScore> scores = GSON.fromJson(json, SCORE_LIST_TYPE);
            return scores != null ? scores : new ArrayList<>();
        } catch (Exception e) {
            logger.warn("[SCORING-CACHE] Failed to load cache for cluster {}: {}", clusterId, e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * Load only best-pick scores for a cluster.
     */
    public List<PhotoScore> loadBestPicks(int clusterId) {
        List<PhotoScore> all = loadScores(clusterId);
        return all.stream().filter(s -> s.isBestPick).toList();
    }

    /**
     * Check if scoring cache exists for a cluster.
     */
    public boolean hasCache(int clusterId) {
        return Files.exists(cacheFile(clusterId));
    }
}
