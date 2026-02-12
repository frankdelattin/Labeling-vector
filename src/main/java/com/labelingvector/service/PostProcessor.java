package com.labelingvector.service;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.labelingvector.model.LabelHit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Type;
import java.util.*;

/**
 * Post-processes label hits: synonym normalization, conflict resolution, tag mapping.
 */
public class PostProcessor {
    
    private static final Logger logger = LoggerFactory.getLogger(PostProcessor.class);
    
    private Map<String, String> synonyms = new HashMap<>();
    private List<TagRule> tagRules = new ArrayList<>();
    private List<List<String>> conflictGroups = new ArrayList<>();
    
    public PostProcessor() {
        loadRules();
    }
    
    private void loadRules() {
        try (InputStream is = getClass().getResourceAsStream("/ontology/tag_rules.json")) {
            if (is != null) {
                Gson gson = new Gson();
                Type type = new TypeToken<TagRulesData>(){}.getType();
                TagRulesData data = gson.fromJson(new InputStreamReader(is), type);
                
                if (data.synonym_normalization != null) {
                    synonyms.putAll(data.synonym_normalization);
                }
                if (data.tag_mapping_rules != null) {
                    tagRules.addAll(data.tag_mapping_rules);
                }
                if (data.conflict_resolution != null && data.conflict_resolution.mutually_exclusive != null) {
                    conflictGroups.addAll(data.conflict_resolution.mutually_exclusive);
                }
                
                logger.info("Loaded {} synonyms, {} tag rules, {} conflict groups",
                    synonyms.size(), tagRules.size(), conflictGroups.size());
            }
        } catch (Exception e) {
            logger.warn("Could not load tag rules, using defaults", e);
            initializeDefaults();
        }
    }
    
    private void initializeDefaults() {
        synonyms.put("automobile", "car");
        synonyms.put("cell phone", "phone");
        synonyms.put("mobile phone", "phone");
        
        conflictGroups.add(Arrays.asList("indoor", "outdoor"));
        conflictGroups.add(Arrays.asList("daytime", "night"));
        conflictGroups.add(Arrays.asList("close-up", "wide shot"));
    }
    
    /**
     * Normalize synonyms in label hits.
     */
    public List<LabelHit> normalizeSynonyms(List<LabelHit> hits) {
        logger.debug("Normalizing synonyms for {} hits", hits.size());
        Map<String, LabelHit> normalized = new LinkedHashMap<>();
        
        for (LabelHit hit : hits) {
            String label = hit.getLabel();
            String canonical = synonyms.getOrDefault(label, label);
            
            if (normalized.containsKey(canonical)) {
                LabelHit existing = normalized.get(canonical);
                if (hit.getScore() > existing.getScore()) {
                    normalized.put(canonical, new LabelHit(canonical, hit.getGroup(), hit.getScore()));
                }
            } else {
                if (!canonical.equals(label)) {
                    normalized.put(canonical, new LabelHit(canonical, hit.getGroup(), hit.getScore()));
                } else {
                    normalized.put(label, hit);
                }
            }
        }
        
        List<LabelHit> result = new ArrayList<>(normalized.values());
        Collections.sort(result);
        int removed = hits.size() - result.size();
        if (removed > 0) {
            logger.debug("Synonym normalization: {} hits merged into {} (removed {} duplicates)", hits.size(), result.size(), removed);
        }
        return result;
    }
    
    /**
     * Resolve conflicts by keeping highest score in mutually exclusive groups.
     */
    public List<LabelHit> resolveConflicts(List<LabelHit> hits) {
        logger.debug("Resolving conflicts for {} hits across {} conflict groups", hits.size(), conflictGroups.size());
        Set<String> toRemove = new HashSet<>();
        
        for (List<String> group : conflictGroups) {
            LabelHit best = null;
            List<LabelHit> conflicting = new ArrayList<>();
            
            for (LabelHit hit : hits) {
                if (group.contains(hit.getLabel())) {
                    conflicting.add(hit);
                    if (best == null || hit.getScore() > best.getScore()) {
                        best = hit;
                    }
                }
            }
            
            if (conflicting.size() > 1 && best != null) {
                for (LabelHit hit : conflicting) {
                    if (hit != best) {
                        toRemove.add(hit.getLabel());
                    }
                }
            }
        }
        
        List<LabelHit> result = new ArrayList<>();
        for (LabelHit hit : hits) {
            if (!toRemove.contains(hit.getLabel())) {
                result.add(hit);
            }
        }
        if (!toRemove.isEmpty()) {
            logger.debug("Conflict resolution removed {} labels: {}", toRemove.size(), toRemove);
        }
        return result;
    }
    
    /**
     * Apply tag mapping rules based on detected scenes, objects, activities.
     */
    public List<LabelHit> applyTagRules(List<LabelHit> existingTags,
                                         List<LabelHit> scenes,
                                         List<LabelHit> objects,
                                         List<LabelHit> activities,
                                         List<LabelHit> properties) {
        logger.debug("Applying tag rules: {} existing tags, evidence from {} scenes, {} objects, {} activities, {} properties",
            existingTags.size(), scenes.size(), objects.size(), activities.size(), properties.size());
        Set<String> evidence = new HashSet<>();
        Map<String, Double> evidenceScores = new HashMap<>();
        
        addEvidence(evidence, evidenceScores, scenes);
        addEvidence(evidence, evidenceScores, objects);
        addEvidence(evidence, evidenceScores, activities);
        addEvidence(evidence, evidenceScores, properties);
        
        Map<String, Double> derivedTags = new HashMap<>();
        
        for (TagRule rule : tagRules) {
            for (String trigger : rule.whenAny) {
                if (evidence.contains(trigger)) {
                    double score = evidenceScores.getOrDefault(trigger, 0.5);
                    for (String tag : rule.addTags) {
                        derivedTags.merge(tag, score, Math::max);
                    }
                    break;
                }
            }
        }
        
        Map<String, LabelHit> merged = new LinkedHashMap<>();
        for (LabelHit hit : existingTags) {
            merged.put(hit.getLabel(), hit);
        }
        
        for (Map.Entry<String, Double> entry : derivedTags.entrySet()) {
            String tag = entry.getKey();
            double score = entry.getValue();
            if (merged.containsKey(tag)) {
                LabelHit existing = merged.get(tag);
                if (score > existing.getScore()) {
                    merged.put(tag, new LabelHit(tag, "top_tags", score));
                }
            } else {
                merged.put(tag, new LabelHit(tag, "top_tags", score));
            }
        }
        
        List<LabelHit> result = new ArrayList<>(merged.values());
        Collections.sort(result);
        int derived = derivedTags.size();
        if (derived > 0) {
            logger.debug("Tag rules derived {} new tags from evidence: {}", derived, derivedTags.keySet());
        }
        logger.debug("Final tags after rule application: {}", result.size());
        return result;
    }
    
    private void addEvidence(Set<String> evidence, Map<String, Double> scores, List<LabelHit> hits) {
        for (LabelHit hit : hits) {
            evidence.add(hit.getLabel());
            scores.put(hit.getLabel(), hit.getScore());
        }
    }
    
    private static class TagRulesData {
        Map<String, String> synonym_normalization;
        List<TagRule> tag_mapping_rules;
        ConflictResolution conflict_resolution;
    }
    
    private static class TagRule {
        List<String> whenAny;
        List<String> addTags;
    }
    
    private static class ConflictResolution {
        List<List<String>> mutually_exclusive;
        String resolution_strategy;
    }
}
