package com.labelingvector.util;

import com.drew.imaging.ImageMetadataReader;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;
import com.drew.metadata.exif.ExifSubIFDDirectory;
import com.drew.metadata.exif.GpsDirectory;
import com.labelingvector.model.Photo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;

/**
 * Utilities for reading and writing EXIF metadata.
 */
public class ExifUtils {
    
    private static final Logger logger = LoggerFactory.getLogger(ExifUtils.class);
    
    private ExifUtils() {}
    
    /**
     * Read EXIF metadata from an image file and populate Photo object.
     */
    public static void readExif(Photo photo) {
        Path path = photo.getFilePath();
        File file = path.toFile();
        logger.debug("Reading EXIF from: {}", path.getFileName());
        
        if (!file.exists()) {
            logger.warn("File does not exist: {}", path);
            return;
        }
        
        try {
            Metadata metadata = ImageMetadataReader.readMetadata(file);
            
            readDateTime(photo, metadata);
            readGps(photo, metadata);
            readCameraInfo(photo, metadata);
            
            logger.debug("EXIF read for '{}': timestamp={}, gps={}, camera={} {}",
                photo.getFileName(), photo.getTimestamp(), 
                photo.hasGps() ? photo.getLatitude() + "," + photo.getLongitude() : "none",
                photo.getCameraMake(), photo.getCameraModel());
        } catch (Exception e) {
            logger.warn("Failed to read EXIF from {}: {}", photo.getFileName(), e.getMessage());
        }
    }
    
    private static void readDateTime(Photo photo, Metadata metadata) {
        ExifSubIFDDirectory subIfd = metadata.getFirstDirectoryOfType(ExifSubIFDDirectory.class);
        
        if (subIfd != null) {
            Date dateOriginal = subIfd.getDate(ExifSubIFDDirectory.TAG_DATETIME_ORIGINAL);
            if (dateOriginal != null) {
                photo.setTimestamp(LocalDateTime.ofInstant(
                    dateOriginal.toInstant(), ZoneId.systemDefault()));
                logger.trace("Found DateTimeOriginal for '{}': {}", photo.getFileName(), photo.getTimestamp());
                return;
            }
            
            Date dateDigitized = subIfd.getDate(ExifSubIFDDirectory.TAG_DATETIME_DIGITIZED);
            if (dateDigitized != null) {
                photo.setTimestamp(LocalDateTime.ofInstant(
                    dateDigitized.toInstant(), ZoneId.systemDefault()));
                logger.trace("Found DateTimeDigitized for '{}': {}", photo.getFileName(), photo.getTimestamp());
                return;
            }
        }
        
        ExifIFD0Directory ifd0 = metadata.getFirstDirectoryOfType(ExifIFD0Directory.class);
        if (ifd0 != null) {
            Date dateTime = ifd0.getDate(ExifIFD0Directory.TAG_DATETIME);
            if (dateTime != null) {
                photo.setTimestamp(LocalDateTime.ofInstant(
                    dateTime.toInstant(), ZoneId.systemDefault()));
                logger.trace("Found DateTime (IFD0) for '{}': {}", photo.getFileName(), photo.getTimestamp());
            }
        }
        
        if (photo.getTimestamp() == null) {
            logger.trace("No EXIF date found for '{}'", photo.getFileName());
        }
    }
    
    private static void readGps(Photo photo, Metadata metadata) {
        GpsDirectory gps = metadata.getFirstDirectoryOfType(GpsDirectory.class);
        
        if (gps != null && gps.getGeoLocation() != null) {
            photo.setLatitude(gps.getGeoLocation().getLatitude());
            photo.setLongitude(gps.getGeoLocation().getLongitude());
            logger.trace("Found GPS for '{}': {},{}", photo.getFileName(), photo.getLatitude(), photo.getLongitude());
        }
    }
    
    private static void readCameraInfo(Photo photo, Metadata metadata) {
        ExifIFD0Directory ifd0 = metadata.getFirstDirectoryOfType(ExifIFD0Directory.class);
        
        if (ifd0 != null) {
            String make = ifd0.getString(ExifIFD0Directory.TAG_MAKE);
            if (make != null) {
                photo.setCameraMake(make.trim());
            }
            
            String model = ifd0.getString(ExifIFD0Directory.TAG_MODEL);
            if (model != null) {
                photo.setCameraModel(model.trim());
            }
        }
    }
    
    /**
     * Get timestamp from file if EXIF not available.
     */
    public static LocalDateTime getFileTimestamp(Path path) {
        try {
            File file = path.toFile();
            long lastModified = file.lastModified();
            return LocalDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(lastModified), 
                ZoneId.systemDefault());
        } catch (Exception e) {
            logger.warn("Failed to get file timestamp: {}", path);
            return null;
        }
    }
    
    /**
     * Check if a file is a supported image format.
     */
    public static boolean isSupportedImage(Path path) {
        String name = path.getFileName().toString().toLowerCase();
        boolean supported = name.endsWith(".jpg") || name.endsWith(".jpeg") ||
               name.endsWith(".png") || name.endsWith(".gif") ||
               name.endsWith(".bmp") || name.endsWith(".webp") ||
               name.endsWith(".tiff") || name.endsWith(".tif") ||
               name.endsWith(".heic") || name.endsWith(".heif");
        logger.trace("isSupportedImage('{}') = {}", name, supported);
        return supported;
    }
}
