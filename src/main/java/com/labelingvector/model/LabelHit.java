package com.labelingvector.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Represents a label match with its similarity score.
 */
public class LabelHit implements Comparable<LabelHit> {
    
    private final String label;
    private final String group;
    private double score;
    private final List<String> evidence;
    
    public LabelHit(String label, String group, double score) {
        this.label = label;
        this.group = group;
        this.score = score;
        this.evidence = new ArrayList<>();
    }
    
    public String getLabel() {
        return label;
    }
    
    public String getGroup() {
        return group;
    }
    
    public double getScore() {
        return score;
    }
    
    public void setScore(double score) {
        this.score = score;
    }
    
    public List<String> getEvidence() {
        return evidence;
    }
    
    public void addEvidence(String evidenceItem) {
        this.evidence.add(evidenceItem);
    }
    
    @Override
    public int compareTo(LabelHit other) {
        return Double.compare(other.score, this.score);
    }
    
    @Override
    public String toString() {
        return String.format("LabelHit{label='%s', group='%s', score=%.4f}", label, group, score);
    }
}
