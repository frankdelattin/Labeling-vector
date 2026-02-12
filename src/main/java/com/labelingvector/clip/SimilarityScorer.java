package com.labelingvector.clip;

import com.labelingvector.model.LabelHit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * Computes cosine similarity between image embeddings and text embeddings.
 * Returns top-K matches above threshold for each label group.
 */
public class SimilarityScorer {
    
    private static final Logger logger = LoggerFactory.getLogger(SimilarityScorer.class);
    
    private final TextEmbeddings textEmbeddings;
    
    public SimilarityScorer(TextEmbeddings textEmbeddings) {
        this.textEmbeddings = textEmbeddings;
    }
    
    /**
     * Score an image embedding against all labels in a group.
     * Returns top-K hits above threshold.
     */
    public List<LabelHit> scoreGroup(float[] imageEmbedding, String group, int topK, double threshold) {
        logger.debug("Scoring group '{}': topK={}, threshold={}", group, topK, threshold);
        float[][] groupEmbeddings = textEmbeddings.getGroupEmbeddings(group);
        List<String> labels = textEmbeddings.getGroupLabels(group);
        
        if (groupEmbeddings.length == 0) {
            logger.warn("No embeddings found for group: {}", group);
            return Collections.emptyList();
        }
        
        List<LabelHit> hits = new ArrayList<>();
        
        for (int i = 0; i < groupEmbeddings.length; i++) {
            double score = cosineSimilarity(imageEmbedding, groupEmbeddings[i]);
            if (score >= threshold) {
                hits.add(new LabelHit(labels.get(i), group, score));
            }
        }
        
        Collections.sort(hits);
        
        int aboveThreshold = hits.size();
        if (hits.size() > topK) {
            hits = new ArrayList<>(hits.subList(0, topK));
        }
        logger.debug("Group '{}': {} labels scored, {} above threshold, {} returned",
            group, groupEmbeddings.length, aboveThreshold, hits.size());
        if (!hits.isEmpty()) {
            logger.trace("Top hit for '{}': {} (score={})", group, hits.get(0).getLabel(), String.format("%.4f", hits.get(0).getScore()));
        }
        return hits;
    }
    
    /**
     * Score with default threshold and top-K from embeddings config.
     */
    public List<LabelHit> scoreGroup(float[] imageEmbedding, String group) {
        int topK = textEmbeddings.getGroupTopK(group);
        double threshold = textEmbeddings.getGroupThreshold(group);
        return scoreGroup(imageEmbedding, group, topK, threshold);
    }
    
    /**
     * Score with custom threshold and top-K, adding evidence tag.
     */
    public List<LabelHit> scoreGroupWithEvidence(float[] imageEmbedding, String group, 
                                                   int topK, double threshold, String evidence) {
        List<LabelHit> hits = scoreGroup(imageEmbedding, group, topK, threshold);
        for (LabelHit hit : hits) {
            hit.addEvidence(evidence);
        }
        return hits;
    }
    
    /**
     * Score all groups and return combined results.
     */
    public Map<String, List<LabelHit>> scoreAllGroups(float[] imageEmbedding, 
                                                       Map<String, Double> thresholds,
                                                       Map<String, Integer> topKs) {
        logger.info("Scoring all {} groups", textEmbeddings.getGroups().size());
        long start = System.currentTimeMillis();
        Map<String, List<LabelHit>> results = new HashMap<>();
        
        for (String group : textEmbeddings.getGroups()) {
            double threshold = thresholds.getOrDefault(group, textEmbeddings.getGroupThreshold(group));
            int topK = topKs.getOrDefault(group, textEmbeddings.getGroupTopK(group));
            
            List<LabelHit> hits = scoreGroup(imageEmbedding, group, topK, threshold);
            results.put(group, hits);
        }
        
        logger.info("All groups scored in {}ms", System.currentTimeMillis() - start);
        return results;
    }
    
    /**
     * Merge object hits from multiple crops, keeping highest score per label.
     */
    public List<LabelHit> mergeObjectHits(List<LabelHit> globalHits, List<LabelHit> cropHits) {
        logger.debug("Merging object hits: {} global + {} crop", globalHits.size(), cropHits.size());
        Map<String, LabelHit> merged = new LinkedHashMap<>();
        
        for (LabelHit hit : globalHits) {
            merged.put(hit.getLabel(), hit);
        }
        
        for (LabelHit hit : cropHits) {
            String label = hit.getLabel();
            if (merged.containsKey(label)) {
                LabelHit existing = merged.get(label);
                if (hit.getScore() > existing.getScore()) {
                    hit.getEvidence().addAll(existing.getEvidence());
                    merged.put(label, hit);
                } else {
                    existing.getEvidence().addAll(hit.getEvidence());
                }
            } else {
                merged.put(label, hit);
            }
        }
        
        List<LabelHit> result = new ArrayList<>(merged.values());
        Collections.sort(result);
        logger.debug("Merged result: {} unique labels", result.size());
        return result;
    }
    
    /**
     * Compute cosine similarity between two vectors.
     * Assumes vectors are already normalized.
     */
    public static double cosineSimilarity(float[] a, float[] b) {
        if (a.length != b.length) {
            throw new IllegalArgumentException("Vector dimensions must match");
        }
        
        double dot = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
        }
        return dot;
    }
    
    /**
     * Normalize a vector to unit length.
     */
    public static float[] normalize(float[] vector) {
        double norm = 0.0;
        for (float v : vector) {
            norm += v * v;
        }
        norm = Math.sqrt(norm);
        
        if (norm == 0) {
            return vector;
        }
        
        float[] result = new float[vector.length];
        for (int i = 0; i < vector.length; i++) {
            result[i] = (float) (vector[i] / norm);
        }
        return result;
    }
    
    /**
     * Average multiple embeddings and normalize.
     */
    public static float[] averageAndNormalize(float[]... embeddings) {
        if (embeddings.length == 0) {
            throw new IllegalArgumentException("At least one embedding required");
        }
        
        int dim = embeddings[0].length;
        float[] avg = new float[dim];
        
        for (float[] emb : embeddings) {
            for (int i = 0; i < dim; i++) {
                avg[i] += emb[i];
            }
        }
        
        for (int i = 0; i < dim; i++) {
            avg[i] /= embeddings.length;
        }
        
        return normalize(avg);
    }
}
