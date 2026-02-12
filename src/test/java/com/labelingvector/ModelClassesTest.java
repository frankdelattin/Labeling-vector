package com.labelingvector;

import com.labelingvector.model.Cluster;
import com.labelingvector.model.ImageMetadata;
import com.labelingvector.model.LabelHit;
import com.labelingvector.model.Photo;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for model classes: Photo, Cluster, LabelHit, ImageMetadata.
 */
class ModelClassesTest {
    
    // ===== LabelHit Tests =====
    
    @Test
    void testLabelHit_creation() {
        LabelHit hit = new LabelHit("nature", "top_tags", 0.85);
        
        assertEquals("nature", hit.getLabel());
        assertEquals("top_tags", hit.getGroup());
        assertEquals(0.85, hit.getScore(), 0.0001);
    }
    
    @Test
    void testLabelHit_evidence() {
        LabelHit hit = new LabelHit("car", "objects", 0.7);
        
        assertTrue(hit.getEvidence().isEmpty());
        
        hit.addEvidence("crop_0");
        hit.addEvidence("crop_3");
        
        assertEquals(2, hit.getEvidence().size());
        assertTrue(hit.getEvidence().contains("crop_0"));
        assertTrue(hit.getEvidence().contains("crop_3"));
    }
    
    @Test
    void testLabelHit_compareTo_higherScoreFirst() {
        LabelHit high = new LabelHit("nature", "top_tags", 0.9);
        LabelHit low = new LabelHit("city", "top_tags", 0.5);
        
        assertTrue(high.compareTo(low) < 0, "Higher score should come first");
        assertTrue(low.compareTo(high) > 0, "Lower score should come after");
    }
    
    @Test
    void testLabelHit_compareTo_equalScores() {
        LabelHit a = new LabelHit("nature", "top_tags", 0.8);
        LabelHit b = new LabelHit("city", "top_tags", 0.8);
        
        assertEquals(0, a.compareTo(b));
    }
    
    @Test
    void testLabelHit_sorting() {
        List<LabelHit> hits = new ArrayList<>();
        hits.add(new LabelHit("low", "top_tags", 0.3));
        hits.add(new LabelHit("high", "top_tags", 0.9));
        hits.add(new LabelHit("mid", "top_tags", 0.6));
        
        hits.sort(null);
        
        assertEquals("high", hits.get(0).getLabel());
        assertEquals("mid", hits.get(1).getLabel());
        assertEquals("low", hits.get(2).getLabel());
    }
    
    @Test
    void testLabelHit_toString() {
        LabelHit hit = new LabelHit("nature", "top_tags", 0.85);
        String str = hit.toString();
        
        assertNotNull(str);
        assertTrue(str.contains("nature"));
    }
    
    // ===== Photo Tests =====
    
    @Test
    void testPhoto_creation() {
        Photo photo = new Photo(Path.of("test.jpg"));
        
        assertEquals("test.jpg", photo.getFileName());
        assertNotNull(photo.getFilePath());
        assertNull(photo.getTimestamp());
        assertNull(photo.getMetadata());
    }
    
    @Test
    void testPhoto_timestamp() {
        Photo photo = new Photo(Path.of("test.jpg"));
        LocalDateTime now = LocalDateTime.now();
        
        photo.setTimestamp(now);
        
        assertEquals(now, photo.getTimestamp());
    }
    
    @Test
    void testPhoto_gps() {
        Photo photo = new Photo(Path.of("test.jpg"));
        
        assertFalse(photo.hasGps());
        
        photo.setLatitude(52.3676);
        photo.setLongitude(4.9041);
        
        assertTrue(photo.hasGps());
        assertEquals(52.3676, photo.getLatitude(), 0.0001);
        assertEquals(4.9041, photo.getLongitude(), 0.0001);
    }
    
    @Test
    void testPhoto_gps_zeroIsStillGps() {
        Photo photo = new Photo(Path.of("test.jpg"));
        photo.setLatitude(0.0);
        photo.setLongitude(0.0);
        
        assertTrue(photo.hasGps(), "Zero coordinates are valid GPS (Gulf of Guinea)");
    }
    
    @Test
    void testPhoto_gps_nullIsNotGps() {
        Photo photo = new Photo(Path.of("test.jpg"));
        
        assertNull(photo.getLatitude());
        assertNull(photo.getLongitude());
        assertFalse(photo.hasGps(), "Null coordinates should not count as having GPS");
    }
    
    @Test
    void testPhoto_cameraInfo() {
        Photo photo = new Photo(Path.of("test.jpg"));
        
        photo.setCameraMake("Canon");
        photo.setCameraModel("EOS R5");
        
        assertEquals("Canon", photo.getCameraMake());
        assertEquals("EOS R5", photo.getCameraModel());
    }
    
    @Test
    void testPhoto_metadata() {
        Photo photo = new Photo(Path.of("test.jpg"));
        ImageMetadata metadata = new ImageMetadata();
        
        photo.setMetadata(metadata);
        
        assertNotNull(photo.getMetadata());
        assertSame(metadata, photo.getMetadata());
    }
    
    // ===== Cluster Tests =====
    
    @Test
    void testCluster_creation() {
        Cluster cluster = new Cluster(0);
        
        assertEquals(0, cluster.getId());
        assertEquals(0, cluster.getPhotoCount());
        assertTrue(cluster.getPhotos().isEmpty());
        assertFalse(cluster.isTagged());
    }
    
    @Test
    void testCluster_addPhoto() {
        Cluster cluster = new Cluster(1);
        Photo photo = new Photo(Path.of("test.jpg"));
        
        cluster.addPhoto(photo);
        
        assertEquals(1, cluster.getPhotoCount());
        assertTrue(cluster.getPhotos().contains(photo));
    }
    
    @Test
    void testCluster_multiplePhotos() {
        Cluster cluster = new Cluster(0);
        
        for (int i = 0; i < 10; i++) {
            cluster.addPhoto(new Photo(Path.of("photo" + i + ".jpg")));
        }
        
        assertEquals(10, cluster.getPhotoCount());
    }
    
    @Test
    void testCluster_timeRange() {
        Cluster cluster = new Cluster(0);
        
        Photo p1 = new Photo(Path.of("p1.jpg"));
        p1.setTimestamp(LocalDateTime.of(2024, 1, 15, 10, 0));
        
        Photo p2 = new Photo(Path.of("p2.jpg"));
        p2.setTimestamp(LocalDateTime.of(2024, 1, 15, 11, 30));
        
        Photo p3 = new Photo(Path.of("p3.jpg"));
        p3.setTimestamp(LocalDateTime.of(2024, 1, 15, 10, 45));
        
        cluster.addPhoto(p1);
        cluster.addPhoto(p2);
        cluster.addPhoto(p3);
        
        assertEquals(LocalDateTime.of(2024, 1, 15, 10, 0), cluster.getStartTime());
        assertEquals(LocalDateTime.of(2024, 1, 15, 11, 30), cluster.getEndTime());
    }
    
    @Test
    void testCluster_timeRange_nullTimestamps() {
        Cluster cluster = new Cluster(0);
        cluster.addPhoto(new Photo(Path.of("no_time.jpg")));
        
        assertNull(cluster.getStartTime());
        assertNull(cluster.getEndTime());
    }
    
    @Test
    void testCluster_tagged() {
        Cluster cluster = new Cluster(0);
        
        assertFalse(cluster.isTagged());
        
        cluster.setTagged(true);
        
        assertTrue(cluster.isTagged());
    }
    
    @Test
    void testCluster_processedCount() {
        Cluster cluster = new Cluster(0);
        
        Photo p1 = new Photo(Path.of("p1.jpg"));
        p1.setMetadata(new ImageMetadata());
        
        Photo p2 = new Photo(Path.of("p2.jpg"));
        
        cluster.addPhoto(p1);
        cluster.addPhoto(p2);
        
        assertEquals(1, cluster.getProcessedCount());
    }
    
    // ===== ImageMetadata Tests =====
    
    @Test
    void testImageMetadata_creation() {
        ImageMetadata metadata = new ImageMetadata();
        
        assertNotNull(metadata.getTopTags());
        assertNotNull(metadata.getScenes());
        assertNotNull(metadata.getObjects());
        assertNotNull(metadata.getActivities());
        assertNotNull(metadata.getProperties());
    }
    
    @Test
    void testImageMetadata_setLabels() {
        ImageMetadata metadata = new ImageMetadata();
        
        List<LabelHit> tags = new ArrayList<>();
        tags.add(new LabelHit("nature", "top_tags", 0.9));
        metadata.setTopTags(tags);
        
        assertEquals(1, metadata.getTopTags().size());
        assertEquals("nature", metadata.getTopTags().get(0).getLabel());
    }
    
    @Test
    void testImageMetadata_qualityStats() {
        ImageMetadata.QualityStats stats = new ImageMetadata.QualityStats();
        
        stats.setBrightness(0.65);
        stats.setContrast(0.45);
        stats.setBlurScore(0.2);
        stats.setSharpness(0.8);
        
        assertEquals(0.65, stats.getBrightness(), 0.0001);
        assertEquals(0.45, stats.getContrast(), 0.0001);
        assertEquals(0.2, stats.getBlurScore(), 0.0001);
        assertEquals(0.8, stats.getSharpness(), 0.0001);
    }
    
    @Test
    void testImageMetadata_colorStats() {
        ImageMetadata.ColorStats colors = new ImageMetadata.ColorStats();
        
        colors.setColorful(true);
        colors.setMonochrome(false);
        
        assertTrue(colors.isColorful());
        assertFalse(colors.isMonochrome());
    }
    
    @Test
    void testImageMetadata_dominantColor() {
        ImageMetadata.DominantColor color = new ImageMetadata.DominantColor("#FF0000", 0.45);
        
        assertEquals("#FF0000", color.getHex());
        assertEquals(0.45, color.getPercentage(), 0.0001);
    }
    
    @Test
    void testImageMetadata_debugInfo() {
        ImageMetadata.DebugInfo debug = new ImageMetadata.DebugInfo();
        
        debug.setModel("clip-vit-base-patch32");
        debug.setCropsUsed(13);
        debug.setProcessingTimeMs(1500);
        
        assertEquals("clip-vit-base-patch32", debug.getModel());
        assertEquals(13, debug.getCropsUsed());
        assertEquals(1500, debug.getProcessingTimeMs());
    }
    
    @Test
    void testImageMetadata_sourceFile() {
        ImageMetadata metadata = new ImageMetadata();
        
        metadata.setSourceFile("/path/to/photo.jpg");
        
        assertEquals("/path/to/photo.jpg", metadata.getSourceFile());
    }
}
