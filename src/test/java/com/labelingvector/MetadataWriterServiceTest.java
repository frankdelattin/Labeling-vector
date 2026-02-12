package com.labelingvector;

import com.labelingvector.model.ImageMetadata;
import com.labelingvector.model.LabelHit;
import com.labelingvector.model.Photo;
import com.labelingvector.service.MetadataWriterService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for MetadataWriterService: XMP sidecar, JSON metadata, batch export.
 */
class MetadataWriterServiceTest {
    
    @TempDir
    Path tempDir;
    
    private MetadataWriterService writerService;
    
    @BeforeEach
    void setUp() {
        writerService = new MetadataWriterService();
    }
    
    private Photo createPhotoWithMetadata(String fileName) {
        Path filePath = tempDir.resolve(fileName);
        Photo photo = new Photo(filePath);
        photo.setTimestamp(LocalDateTime.of(2024, 6, 15, 14, 30));
        photo.setLatitude(52.3676);
        photo.setLongitude(4.9041);
        
        ImageMetadata metadata = new ImageMetadata();
        metadata.setTimestamp(LocalDateTime.now());
        metadata.setSourceFile(filePath.toString());
        
        List<LabelHit> tags = new ArrayList<>();
        tags.add(new LabelHit("nature", "top_tags", 0.85));
        tags.add(new LabelHit("travel", "top_tags", 0.72));
        metadata.setTopTags(tags);
        
        List<LabelHit> scenes = new ArrayList<>();
        scenes.add(new LabelHit("park", "scenes", 0.78));
        metadata.setScenes(scenes);
        
        List<LabelHit> objects = new ArrayList<>();
        objects.add(new LabelHit("tree", "objects", 0.9));
        objects.add(new LabelHit("bench", "objects", 0.65));
        metadata.setObjects(objects);
        
        List<LabelHit> activities = new ArrayList<>();
        activities.add(new LabelHit("walking", "activities", 0.6));
        metadata.setActivities(activities);
        
        List<LabelHit> properties = new ArrayList<>();
        properties.add(new LabelHit("outdoor", "properties", 0.95));
        properties.add(new LabelHit("daytime", "properties", 0.88));
        metadata.setProperties(properties);
        
        photo.setMetadata(metadata);
        return photo;
    }
    
    @Test
    void testWriteXmpSidecar_createsFile() throws IOException {
        Photo photo = createPhotoWithMetadata("test_photo.jpg");
        
        writerService.writeXmpSidecar(photo);
        
        Path xmpPath = tempDir.resolve("test_photo.xmp");
        assertTrue(Files.exists(xmpPath), "XMP sidecar file should be created");
    }
    
    @Test
    void testWriteXmpSidecar_containsXmpHeader() throws IOException {
        Photo photo = createPhotoWithMetadata("test_photo.jpg");
        
        writerService.writeXmpSidecar(photo);
        
        String content = Files.readString(tempDir.resolve("test_photo.xmp"));
        assertTrue(content.contains("<?xpacket begin"), "Should contain XMP packet header");
        assertTrue(content.contains("x:xmpmeta"), "Should contain xmpmeta element");
        assertTrue(content.contains("rdf:RDF"), "Should contain RDF element");
    }
    
    @Test
    void testWriteXmpSidecar_containsKeywords() throws IOException {
        Photo photo = createPhotoWithMetadata("test_photo.jpg");
        
        writerService.writeXmpSidecar(photo);
        
        String content = Files.readString(tempDir.resolve("test_photo.xmp"));
        assertTrue(content.contains("nature"), "Should contain 'nature' keyword");
        assertTrue(content.contains("travel"), "Should contain 'travel' keyword");
        assertTrue(content.contains("tree"), "Should contain 'tree' keyword");
        assertTrue(content.contains("outdoor"), "Should contain 'outdoor' keyword");
        assertTrue(content.contains("dc:subject"), "Should contain dc:subject element");
    }
    
    @Test
    void testWriteXmpSidecar_containsTitle() throws IOException {
        Photo photo = createPhotoWithMetadata("test_photo.jpg");
        
        writerService.writeXmpSidecar(photo);
        
        String content = Files.readString(tempDir.resolve("test_photo.xmp"));
        assertTrue(content.contains("dc:title"), "Should contain dc:title element");
        assertTrue(content.contains("nature"), "Title should contain top tag");
    }
    
    @Test
    void testWriteXmpSidecar_containsTimestamp() throws IOException {
        Photo photo = createPhotoWithMetadata("test_photo.jpg");
        
        writerService.writeXmpSidecar(photo);
        
        String content = Files.readString(tempDir.resolve("test_photo.xmp"));
        assertTrue(content.contains("xmp:CreateDate"), "Should contain CreateDate");
        assertTrue(content.contains("2024-06-15"), "Should contain the date");
    }
    
    @Test
    void testWriteXmpSidecar_containsGps() throws IOException {
        Photo photo = createPhotoWithMetadata("test_photo.jpg");
        
        writerService.writeXmpSidecar(photo);
        
        String content = Files.readString(tempDir.resolve("test_photo.xmp"));
        assertTrue(content.contains("52.3676"), "Should contain latitude");
        assertTrue(content.contains("4.9041"), "Should contain longitude");
    }
    
    @Test
    void testWriteXmpSidecar_escapesXml() throws IOException {
        Photo photo = createPhotoWithMetadata("test_photo.jpg");
        photo.getMetadata().getTopTags().add(new LabelHit("rock & roll", "top_tags", 0.5));
        
        writerService.writeXmpSidecar(photo);
        
        String content = Files.readString(tempDir.resolve("test_photo.xmp"));
        assertTrue(content.contains("rock &amp; roll"), "Should escape ampersand");
    }
    
    @Test
    void testWriteXmpSidecar_noMetadata_skips() throws IOException {
        Photo photo = new Photo(tempDir.resolve("no_meta.jpg"));
        
        writerService.writeXmpSidecar(photo);
        
        assertFalse(Files.exists(tempDir.resolve("no_meta.xmp")), "Should not create XMP for photo without metadata");
    }
    
    @Test
    void testWriteJsonMetadata_createsFile() throws IOException {
        Photo photo = createPhotoWithMetadata("test_photo.jpg");
        
        writerService.writeJsonMetadata(photo);
        
        Path jsonPath = tempDir.resolve("test_photo.metadata.json");
        assertTrue(Files.exists(jsonPath), "JSON metadata file should be created");
    }
    
    @Test
    void testWriteJsonMetadata_validJson() throws IOException {
        Photo photo = createPhotoWithMetadata("test_photo.jpg");
        
        writerService.writeJsonMetadata(photo);
        
        String content = Files.readString(tempDir.resolve("test_photo.metadata.json"));
        assertTrue(content.startsWith("{"), "Should be valid JSON object");
        assertTrue(content.contains("\"topTags\"") || content.contains("\"top_tags\""), 
            "Should contain tags field");
    }
    
    @Test
    void testWriteJsonMetadata_containsLabels() throws IOException {
        Photo photo = createPhotoWithMetadata("test_photo.jpg");
        
        writerService.writeJsonMetadata(photo);
        
        String content = Files.readString(tempDir.resolve("test_photo.metadata.json"));
        assertTrue(content.contains("nature"), "Should contain 'nature' label");
        assertTrue(content.contains("tree"), "Should contain 'tree' label");
        assertTrue(content.contains("outdoor"), "Should contain 'outdoor' label");
    }
    
    @Test
    void testWriteJsonMetadata_noMetadata_skips() throws IOException {
        Photo photo = new Photo(tempDir.resolve("no_meta.jpg"));
        
        writerService.writeJsonMetadata(photo);
        
        assertFalse(Files.exists(tempDir.resolve("no_meta.metadata.json")));
    }
    
    @Test
    void testExportBatchMetadata_createsFile() throws IOException {
        List<Photo> photos = new ArrayList<>();
        photos.add(createPhotoWithMetadata("photo1.jpg"));
        photos.add(createPhotoWithMetadata("photo2.jpg"));
        photos.add(new Photo(tempDir.resolve("no_meta.jpg")));
        
        Path outputPath = tempDir.resolve("batch_export.json");
        writerService.exportBatchMetadata(photos, outputPath);
        
        assertTrue(Files.exists(outputPath), "Batch export file should be created");
        String content = Files.readString(outputPath);
        assertTrue(content.startsWith("["), "Should be JSON array");
    }
    
    @Test
    void testExportBatchMetadata_filtersNullMetadata() throws IOException {
        List<Photo> photos = new ArrayList<>();
        photos.add(createPhotoWithMetadata("photo1.jpg"));
        photos.add(new Photo(tempDir.resolve("no_meta.jpg")));
        
        Path outputPath = tempDir.resolve("batch_export.json");
        writerService.exportBatchMetadata(photos, outputPath);
        
        String content = Files.readString(outputPath);
        com.google.gson.JsonArray arr = com.google.gson.JsonParser.parseString(content).getAsJsonArray();
        assertEquals(1, arr.size(), "Should only export 1 metadata entry (skipping null)");
    }
    
    @Test
    void testExportBatchMetadata_emptyList() throws IOException {
        Path outputPath = tempDir.resolve("empty_export.json");
        writerService.exportBatchMetadata(new ArrayList<>(), outputPath);
        
        assertTrue(Files.exists(outputPath));
        String content = Files.readString(outputPath);
        assertEquals("[]", content.trim(), "Empty list should produce empty JSON array");
    }
    
    @Test
    void testWriteXmpSidecar_differentExtensions() throws IOException {
        Photo photo = createPhotoWithMetadata("test_photo.png");
        
        writerService.writeXmpSidecar(photo);
        
        assertTrue(Files.exists(tempDir.resolve("test_photo.xmp")), "Should strip .png and add .xmp");
    }
}
