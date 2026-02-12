package com.labelingvector;

import com.labelingvector.model.Photo;
import com.labelingvector.util.ExifUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for ExifUtils: supported image detection, file timestamps, EXIF reading.
 */
class ExifUtilsTest {
    
    @TempDir
    Path tempDir;
    
    @Test
    void testIsSupportedImage_jpg() {
        assertTrue(ExifUtils.isSupportedImage(Path.of("photo.jpg")));
    }
    
    @Test
    void testIsSupportedImage_jpeg() {
        assertTrue(ExifUtils.isSupportedImage(Path.of("photo.jpeg")));
    }
    
    @Test
    void testIsSupportedImage_png() {
        assertTrue(ExifUtils.isSupportedImage(Path.of("photo.png")));
    }
    
    @Test
    void testIsSupportedImage_gif() {
        assertTrue(ExifUtils.isSupportedImage(Path.of("photo.gif")));
    }
    
    @Test
    void testIsSupportedImage_bmp() {
        assertTrue(ExifUtils.isSupportedImage(Path.of("photo.bmp")));
    }
    
    @Test
    void testIsSupportedImage_webp() {
        assertTrue(ExifUtils.isSupportedImage(Path.of("photo.webp")));
    }
    
    @Test
    void testIsSupportedImage_tiff() {
        assertTrue(ExifUtils.isSupportedImage(Path.of("photo.tiff")));
    }
    
    @Test
    void testIsSupportedImage_tif() {
        assertTrue(ExifUtils.isSupportedImage(Path.of("photo.tif")));
    }
    
    @Test
    void testIsSupportedImage_unsupported_txt() {
        assertFalse(ExifUtils.isSupportedImage(Path.of("file.txt")));
    }
    
    @Test
    void testIsSupportedImage_unsupported_pdf() {
        assertFalse(ExifUtils.isSupportedImage(Path.of("file.pdf")));
    }
    
    @Test
    void testIsSupportedImage_unsupported_mp4() {
        assertFalse(ExifUtils.isSupportedImage(Path.of("video.mp4")));
    }
    
    @Test
    void testIsSupportedImage_caseInsensitive() {
        assertTrue(ExifUtils.isSupportedImage(Path.of("PHOTO.JPG")));
        assertTrue(ExifUtils.isSupportedImage(Path.of("Photo.Png")));
        assertTrue(ExifUtils.isSupportedImage(Path.of("IMAGE.TIFF")));
    }
    
    @Test
    void testIsSupportedImage_noExtension() {
        assertFalse(ExifUtils.isSupportedImage(Path.of("noextension")));
    }
    
    @Test
    void testGetFileTimestamp_existingFile() throws IOException {
        Path testFile = tempDir.resolve("test.jpg");
        Files.writeString(testFile, "dummy");
        
        LocalDateTime timestamp = ExifUtils.getFileTimestamp(testFile);
        
        assertNotNull(timestamp);
        assertTrue(timestamp.getYear() >= 2024);
    }
    
    @Test
    void testReadExif_nonExistentFile() {
        Photo photo = new Photo(Path.of("nonexistent_photo.jpg"));
        
        ExifUtils.readExif(photo);
        
        assertNull(photo.getTimestamp());
        assertNull(photo.getCameraMake());
        assertNull(photo.getCameraModel());
        assertNull(photo.getLatitude());
        assertNull(photo.getLongitude());
    }
    
    @Test
    void testReadExif_nonImageFile() throws IOException {
        Path testFile = tempDir.resolve("test.txt");
        Files.writeString(testFile, "not an image");
        
        Photo photo = new Photo(testFile);
        ExifUtils.readExif(photo);
        
        assertNull(photo.getTimestamp());
    }
    
    @Test
    void testReadExif_emptyFile() throws IOException {
        Path testFile = tempDir.resolve("empty.jpg");
        Files.createFile(testFile);
        
        Photo photo = new Photo(testFile);
        ExifUtils.readExif(photo);
        
        assertNull(photo.getTimestamp());
    }
}
