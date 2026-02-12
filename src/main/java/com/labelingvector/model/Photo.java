package com.labelingvector.model;

import java.nio.file.Path;
import java.time.LocalDateTime;

/**
 * Represents a photo with its metadata.
 */
public class Photo {
    
    private final Path filePath;
    private LocalDateTime timestamp;
    private Double latitude;
    private Double longitude;
    private String cameraMake;
    private String cameraModel;
    private int width;
    private int height;
    private boolean processed;
    private ImageMetadata metadata;
    
    public Photo(Path filePath) {
        this.filePath = filePath;
        this.processed = false;
    }
    
    public Path getFilePath() {
        return filePath;
    }
    
    public String getFileName() {
        return filePath.getFileName().toString();
    }
    
    public LocalDateTime getTimestamp() {
        return timestamp;
    }
    
    public void setTimestamp(LocalDateTime timestamp) {
        this.timestamp = timestamp;
    }
    
    public Double getLatitude() {
        return latitude;
    }
    
    public void setLatitude(Double latitude) {
        this.latitude = latitude;
    }
    
    public Double getLongitude() {
        return longitude;
    }
    
    public void setLongitude(Double longitude) {
        this.longitude = longitude;
    }
    
    public String getCameraMake() {
        return cameraMake;
    }
    
    public void setCameraMake(String cameraMake) {
        this.cameraMake = cameraMake;
    }
    
    public String getCameraModel() {
        return cameraModel;
    }
    
    public void setCameraModel(String cameraModel) {
        this.cameraModel = cameraModel;
    }
    
    public int getWidth() {
        return width;
    }
    
    public void setWidth(int width) {
        this.width = width;
    }
    
    public int getHeight() {
        return height;
    }
    
    public void setHeight(int height) {
        this.height = height;
    }
    
    public boolean isProcessed() {
        return processed;
    }
    
    public void setProcessed(boolean processed) {
        this.processed = processed;
    }
    
    public ImageMetadata getMetadata() {
        return metadata;
    }
    
    public void setMetadata(ImageMetadata metadata) {
        this.metadata = metadata;
        this.processed = true;
    }
    
    public boolean hasGps() {
        return latitude != null && longitude != null;
    }
    
    @Override
    public String toString() {
        return String.format("Photo{file='%s', timestamp=%s}", getFileName(), timestamp);
    }
}
