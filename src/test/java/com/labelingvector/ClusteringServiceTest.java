package com.labelingvector;

import com.labelingvector.model.Cluster;
import com.labelingvector.model.Photo;
import com.labelingvector.service.ClusteringService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for the ClusteringService.
 */
class ClusteringServiceTest {
    
    private ClusteringService clusteringService;
    
    @BeforeEach
    void setUp() {
        clusteringService = new ClusteringService();
        clusteringService.setMaxGap(Duration.ofHours(2));
        clusteringService.setMinPhotosPerCluster(1); // allow small clusters in tests
    }
    
    @Test
    void testEmptyList() {
        List<Cluster> clusters = clusteringService.clusterByTimestamp(new ArrayList<>());
        assertTrue(clusters.isEmpty());
    }
    
    @Test
    void testSinglePhoto() {
        List<Photo> photos = new ArrayList<>();
        Photo photo = new Photo(Path.of("test.jpg"));
        photo.setTimestamp(LocalDateTime.now());
        photos.add(photo);
        
        List<Cluster> clusters = clusteringService.clusterByTimestamp(photos);
        
        assertEquals(1, clusters.size());
        assertEquals(1, clusters.get(0).getPhotoCount());
    }
    
    @Test
    void testPhotosWithinGap() {
        List<Photo> photos = new ArrayList<>();
        LocalDateTime baseTime = LocalDateTime.of(2024, 1, 15, 10, 0);
        
        for (int i = 0; i < 5; i++) {
            Photo photo = new Photo(Path.of("photo" + i + ".jpg"));
            photo.setTimestamp(baseTime.plusMinutes(i * 30));
            photos.add(photo);
        }
        
        List<Cluster> clusters = clusteringService.clusterByTimestamp(photos);
        
        assertEquals(1, clusters.size());
        assertEquals(5, clusters.get(0).getPhotoCount());
    }
    
    @Test
    void testPhotosExceedingGap() {
        List<Photo> photos = new ArrayList<>();
        LocalDateTime baseTime = LocalDateTime.of(2024, 1, 15, 10, 0);
        
        Photo photo1 = new Photo(Path.of("photo1.jpg"));
        photo1.setTimestamp(baseTime);
        photos.add(photo1);
        
        Photo photo2 = new Photo(Path.of("photo2.jpg"));
        photo2.setTimestamp(baseTime.plusMinutes(30));
        photos.add(photo2);
        
        Photo photo3 = new Photo(Path.of("photo3.jpg"));
        photo3.setTimestamp(baseTime.plusHours(3));
        photos.add(photo3);
        
        Photo photo4 = new Photo(Path.of("photo4.jpg"));
        photo4.setTimestamp(baseTime.plusHours(3).plusMinutes(15));
        photos.add(photo4);
        
        List<Cluster> clusters = clusteringService.clusterByTimestamp(photos);
        
        assertEquals(2, clusters.size());
        assertEquals(2, clusters.get(0).getPhotoCount());
        assertEquals(2, clusters.get(1).getPhotoCount());
    }
    
    @Test
    void testPhotosWithNullTimestamp() {
        List<Photo> photos = new ArrayList<>();
        
        Photo photo1 = new Photo(Path.of("photo1.jpg"));
        photo1.setTimestamp(LocalDateTime.now());
        photos.add(photo1);
        
        Photo photo2 = new Photo(Path.of("photo2.jpg"));
        // no timestamp — will be filtered out
        photos.add(photo2);
        
        List<Cluster> clusters = clusteringService.clusterByTimestamp(photos);
        
        assertEquals(1, clusters.size());
        assertEquals(1, clusters.get(0).getPhotoCount());
    }
    
    @Test
    void testGeoDistanceSplitsClusters() {
        clusteringService.setMaxGeoDistanceKm(5.0);
        
        List<Photo> photos = new ArrayList<>();
        LocalDateTime baseTime = LocalDateTime.of(2024, 1, 15, 10, 0);
        
        // Two photos in Barcelona (close together)
        Photo p1 = new Photo(Path.of("bcn1.jpg"));
        p1.setTimestamp(baseTime);
        p1.setLatitude(41.39); p1.setLongitude(2.17);
        photos.add(p1);
        
        Photo p2 = new Photo(Path.of("bcn2.jpg"));
        p2.setTimestamp(baseTime.plusMinutes(10));
        p2.setLatitude(41.39); p2.setLongitude(2.17);
        photos.add(p2);
        
        // Two photos in Madrid (far away, but within time window)
        Photo p3 = new Photo(Path.of("mad1.jpg"));
        p3.setTimestamp(baseTime.plusMinutes(30));
        p3.setLatitude(40.42); p3.setLongitude(-3.70);
        photos.add(p3);
        
        Photo p4 = new Photo(Path.of("mad2.jpg"));
        p4.setTimestamp(baseTime.plusMinutes(40));
        p4.setLatitude(40.42); p4.setLongitude(-3.70);
        photos.add(p4);
        
        List<Cluster> clusters = clusteringService.clusterByTimestamp(photos);
        
        // Should be 2 clusters: Barcelona and Madrid are >500km apart
        assertEquals(2, clusters.size());
        assertEquals(2, clusters.get(0).getPhotoCount());
        assertEquals(2, clusters.get(1).getPhotoCount());
    }
}
