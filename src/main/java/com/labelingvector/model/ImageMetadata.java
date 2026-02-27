package com.labelingvector.model;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Complete metadata extracted from an image using CLIP vectorization.
 */
public class ImageMetadata {
    
    private String version = "v1";
    private LocalDateTime timestamp;
    private String sourceFile;
    
    private List<LabelHit> topTags = new ArrayList<>();
    private List<LabelHit> scenes = new ArrayList<>();
    private List<LabelHit> objects = new ArrayList<>();
    private List<LabelHit> activities = new ArrayList<>();
    private List<LabelHit> properties = new ArrayList<>();
    
    private QualityStats quality;
    private ColorStats colors;
    private DebugInfo debug;
    private float[] clipEmbedding;
    
    public String getVersion() {
        return version;
    }
    
    public void setVersion(String version) {
        this.version = version;
    }
    
    public LocalDateTime getTimestamp() {
        return timestamp;
    }
    
    public void setTimestamp(LocalDateTime timestamp) {
        this.timestamp = timestamp;
    }
    
    public String getSourceFile() {
        return sourceFile;
    }
    
    public void setSourceFile(String sourceFile) {
        this.sourceFile = sourceFile;
    }
    
    public List<LabelHit> getTopTags() {
        return topTags;
    }
    
    public void setTopTags(List<LabelHit> topTags) {
        this.topTags = topTags;
    }
    
    public List<LabelHit> getScenes() {
        return scenes;
    }
    
    public void setScenes(List<LabelHit> scenes) {
        this.scenes = scenes;
    }
    
    public List<LabelHit> getObjects() {
        return objects;
    }
    
    public void setObjects(List<LabelHit> objects) {
        this.objects = objects;
    }
    
    public List<LabelHit> getActivities() {
        return activities;
    }
    
    public void setActivities(List<LabelHit> activities) {
        this.activities = activities;
    }
    
    public List<LabelHit> getProperties() {
        return properties;
    }
    
    public void setProperties(List<LabelHit> properties) {
        this.properties = properties;
    }
    
    public QualityStats getQuality() {
        return quality;
    }
    
    public void setQuality(QualityStats quality) {
        this.quality = quality;
    }
    
    public ColorStats getColors() {
        return colors;
    }
    
    public void setColors(ColorStats colors) {
        this.colors = colors;
    }
    
    public DebugInfo getDebug() {
        return debug;
    }
    
    public void setDebug(DebugInfo debug) {
        this.debug = debug;
    }
    
    public float[] getClipEmbedding() {
        return clipEmbedding;
    }
    
    public void setClipEmbedding(float[] clipEmbedding) {
        this.clipEmbedding = clipEmbedding;
    }
    
    public static class QualityStats {
        private double brightness;
        private double contrast;
        private double blurScore;
        private double sharpness;
        
        public double getBrightness() { return brightness; }
        public void setBrightness(double brightness) { this.brightness = brightness; }
        public double getContrast() { return contrast; }
        public void setContrast(double contrast) { this.contrast = contrast; }
        public double getBlurScore() { return blurScore; }
        public void setBlurScore(double blurScore) { this.blurScore = blurScore; }
        public double getSharpness() { return sharpness; }
        public void setSharpness(double sharpness) { this.sharpness = sharpness; }
    }
    
    public static class ColorStats {
        private List<DominantColor> dominantColors = new ArrayList<>();
        private boolean colorful;
        private boolean monochrome;
        
        public List<DominantColor> getDominantColors() { return dominantColors; }
        public void setDominantColors(List<DominantColor> dominantColors) { this.dominantColors = dominantColors; }
        public boolean isColorful() { return colorful; }
        public void setColorful(boolean colorful) { this.colorful = colorful; }
        public boolean isMonochrome() { return monochrome; }
        public void setMonochrome(boolean monochrome) { this.monochrome = monochrome; }
    }
    
    public static class DominantColor {
        private String hex;
        private double percentage;
        
        public DominantColor(String hex, double percentage) {
            this.hex = hex;
            this.percentage = percentage;
        }
        
        public String getHex() { return hex; }
        public double getPercentage() { return percentage; }
    }
    
    public static class DebugInfo {
        private String model;
        private int cropsUsed;
        private long processingTimeMs;
        
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public int getCropsUsed() { return cropsUsed; }
        public void setCropsUsed(int cropsUsed) { this.cropsUsed = cropsUsed; }
        public long getProcessingTimeMs() { return processingTimeMs; }
        public void setProcessingTimeMs(long processingTimeMs) { this.processingTimeMs = processingTimeMs; }
    }
}
