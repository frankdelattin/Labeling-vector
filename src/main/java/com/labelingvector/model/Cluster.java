package com.labelingvector.model;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Represents a cluster of photos grouped by timestamp proximity.
 */
public class Cluster {
    
    private final int id;
    private final List<Photo> photos;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
    private boolean tagged;
    private String description;
    private String label;
    private String processingReport;
    private Map<String, Double> eventTypeScores = new LinkedHashMap<>();
    private Map<String, Double> normalizedTagWeights = new LinkedHashMap<>();
    
    public Cluster(int id) {
        this.id = id;
        this.photos = new ArrayList<>();
        this.tagged = false;
    }
    
    public int getId() {
        return id;
    }
    
    public List<Photo> getPhotos() {
        return photos;
    }
    
    public void addPhoto(Photo photo) {
        photos.add(photo);
        updateTimeRange(photo);
    }
    
    private void updateTimeRange(Photo photo) {
        if (photo.getTimestamp() == null) {
            return;
        }
        if (startTime == null || photo.getTimestamp().isBefore(startTime)) {
            startTime = photo.getTimestamp();
        }
        if (endTime == null || photo.getTimestamp().isAfter(endTime)) {
            endTime = photo.getTimestamp();
        }
    }
    
    public LocalDateTime getStartTime() {
        return startTime;
    }
    
    public LocalDateTime getEndTime() {
        return endTime;
    }
    
    public int getPhotoCount() {
        return photos.size();
    }
    
    public boolean isTagged() {
        return tagged;
    }
    
    public void setTagged(boolean tagged) {
        this.tagged = tagged;
    }
    
    public String getDescription() {
        return description;
    }
    
    public void setDescription(String description) {
        this.description = description;
    }
    
    public String getLabel() {
        return label;
    }
    
    public void setLabel(String label) {
        this.label = label;
    }
    
    public String getProcessingReport() {
        return processingReport;
    }
    
    public void setProcessingReport(String processingReport) {
        this.processingReport = processingReport;
    }
    
    public Map<String, Double> getEventTypeScores() {
        return eventTypeScores;
    }
    
    public void setEventTypeScores(Map<String, Double> eventTypeScores) {
        this.eventTypeScores = eventTypeScores;
    }
    
    public Map<String, Double> getNormalizedTagWeights() {
        return normalizedTagWeights;
    }
    
    public void setNormalizedTagWeights(Map<String, Double> normalizedTagWeights) {
        this.normalizedTagWeights = normalizedTagWeights;
    }
    
    public int getProcessedCount() {
        return (int) photos.stream().filter(Photo::isProcessed).count();
    }
    
    public Photo getRepresentativePhoto() {
        if (photos.isEmpty()) {
            return null;
        }
        return photos.get(photos.size() / 2);
    }
    
    @Override
    public String toString() {
        return String.format("Cluster{id=%d, photos=%d, start=%s, end=%s}", 
            id, photos.size(), startTime, endTime);
    }
}
