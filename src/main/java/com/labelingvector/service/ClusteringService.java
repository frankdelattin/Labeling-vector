package com.labelingvector.service;

import com.labelingvector.model.Cluster;
import com.labelingvector.model.Photo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Service for clustering photos based on location and time proximity.
 * Uses an efficient O(N log N) algorithm with Union-Find data structure.
 * Ported from the proven agenda-diary clustering implementation.
 */
public class ClusteringService {
    
    private static final Logger logger = LoggerFactory.getLogger(ClusteringService.class);
    
    private Duration maxGap = Duration.ofHours(2);
    private double maxGeoDistanceKm = 5.0;
    private int minPhotosPerCluster = 15;
    
    public ClusteringService() {
    }
    
    /**
     * Set the maximum time gap between photos in the same cluster.
     */
    public void setMaxGap(Duration maxGap) {
        logger.info("Setting max gap to: {}", maxGap);
        this.maxGap = maxGap;
    }
    
    public Duration getMaxGap() {
        return maxGap;
    }
    
    /**
     * Set the maximum geo distance (km) between photos in the same cluster.
     */
    public void setMaxGeoDistanceKm(double km) {
        logger.info("Setting max geo distance to: {} km", km);
        this.maxGeoDistanceKm = km;
    }
    
    public double getMaxGeoDistanceKm() {
        return maxGeoDistanceKm;
    }
    
    /**
     * Set the minimum number of photos for a cluster to be considered relevant.
     */
    public void setMinPhotosPerCluster(int minPhotos) {
        logger.info("Setting min photos per cluster to: {}", minPhotos);
        this.minPhotosPerCluster = minPhotos;
    }
    
    public int getMinPhotosPerCluster() {
        return minPhotosPerCluster;
    }
    
    /**
     * Cluster photos based on time and geo proximity using Union-Find.
     * Algorithm: Sort by time, scan neighbors within time window, merge if geo distance is also within threshold.
     * If no GPS data, cluster by time only.
     */
    public List<Cluster> clusterByTimestamp(List<Photo> photos) {
        long maxTimeMinutes = maxGap.toMinutes();
        logger.info("Clustering {} photos: maxTime={}min, maxDist={}km, minPhotos={}", 
            photos.size(), maxTimeMinutes, maxGeoDistanceKm, minPhotosPerCluster);
        
        long startTime = System.currentTimeMillis();
        
        // Filter photos with valid timestamps, sort by time
        List<Photo> validPhotos = new ArrayList<>();
        List<Photo> noTimestampPhotos = new ArrayList<>();
        for (Photo p : photos) {
            if (p.getTimestamp() != null) {
                validPhotos.add(p);
            } else {
                noTimestampPhotos.add(p);
            }
        }
        validPhotos.sort(Comparator.comparing(Photo::getTimestamp));
        
        logger.info("Valid photos for clustering: {} (filtered {} without timestamps)", 
            validPhotos.size(), noTimestampPhotos.size());
        
        if (validPhotos.isEmpty()) {
            logger.warn("No valid photos to cluster");
            return Collections.emptyList();
        }
        
        // Initialize Union-Find
        UnionFind uf = new UnionFind(validPhotos.size());
        
        // Scan neighbors and merge clusters
        int mergeCount = 0;
        for (int i = 0; i < validPhotos.size() - 1; i++) {
            Photo current = validPhotos.get(i);
            
            // Look ahead at neighbors within time window
            for (int j = i + 1; j < validPhotos.size(); j++) {
                Photo next = validPhotos.get(j);
                
                // Check time distance first (cheaper operation)
                long timeDiffMinutes = Duration.between(current.getTimestamp(), next.getTimestamp()).toMinutes();
                
                if (timeDiffMinutes > maxTimeMinutes) {
                    // Beyond time window, no need to check further neighbors
                    break;
                }
                
                // Check spatial distance if both have GPS
                boolean shouldMerge;
                if (current.hasGps() && next.hasGps()) {
                    double distanceKm = haversineKm(
                        current.getLatitude(), current.getLongitude(),
                        next.getLatitude(), next.getLongitude()
                    );
                    shouldMerge = distanceKm <= maxGeoDistanceKm;
                } else {
                    // If no GPS, cluster by time only
                    shouldMerge = true;
                }
                
                if (shouldMerge) {
                    uf.union(i, j);
                    mergeCount++;
                }
            }
            
            // Progress logging every 1000 photos
            if (i > 0 && i % 1000 == 0) {
                logger.debug("Processed {}/{} photos", i, validPhotos.size());
            }
        }
        
        logger.debug("Performed {} merges", mergeCount);
        
        // Group photos by cluster root
        Map<Integer, List<Photo>> clusterMap = new HashMap<>();
        for (int i = 0; i < validPhotos.size(); i++) {
            int root = uf.find(i);
            clusterMap.computeIfAbsent(root, k -> new ArrayList<>()).add(validPhotos.get(i));
        }
        
        logger.debug("Found {} raw clusters before filtering", clusterMap.size());
        
        // Create Cluster objects for groups meeting minimum size
        List<Cluster> clusters = new ArrayList<>();
        int clusterId = 0;
        int filteredCount = 0;
        for (List<Photo> clusterPhotos : clusterMap.values()) {
            if (clusterPhotos.size() >= minPhotosPerCluster) {
                Cluster cluster = new Cluster(clusterId++);
                for (Photo p : clusterPhotos) {
                    cluster.addPhoto(p);
                }
                clusters.add(cluster);
            } else {
                filteredCount += clusterPhotos.size();
            }
        }
        
        // Sort clusters by start time
        clusters.sort(Comparator.comparing(Cluster::getStartTime, Comparator.nullsLast(Comparator.naturalOrder())));
        // Re-number after sort
        for (int i = 0; i < clusters.size(); i++) {
            if (clusters.get(i).getId() != i) {
                Cluster old = clusters.get(i);
                Cluster renumbered = new Cluster(i);
                for (Photo p : old.getPhotos()) {
                    renumbered.addPhoto(p);
                }
                clusters.set(i, renumbered);
            }
        }
        
        long duration = System.currentTimeMillis() - startTime;
        logger.info("Clustering completed in {}ms: {} clusters ({} photos filtered as too-small, {} without timestamps)", 
            duration, clusters.size(), filteredCount, noTimestampPhotos.size());
        
        return clusters;
    }
    
    /**
     * Filter out clusters with fewer photos than the minimum threshold.
     * (Already done in clusterByTimestamp, but kept for API compatibility)
     */
    public List<Cluster> filterSmallClusters(List<Cluster> clusters) {
        // Filtering is now integrated into clusterByTimestamp
        return clusters;
    }
    
    /**
     * Haversine formula to compute distance in km between two GPS coordinates.
     */
    static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double R = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                 + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                 * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return R * c;
    }
    
    /**
     * Union-Find (Disjoint Set Union) data structure for efficient clustering.
     * Supports path compression and union by rank for O(α(n)) operations.
     */
    private static class UnionFind {
        private final int[] parent;
        private final int[] rank;
        
        public UnionFind(int size) {
            parent = new int[size];
            rank = new int[size];
            for (int i = 0; i < size; i++) {
                parent[i] = i;
                rank[i] = 0;
            }
        }
        
        /**
         * Finds the root of the set containing element x.
         * Uses path compression for efficiency.
         */
        public int find(int x) {
            if (parent[x] != x) {
                parent[x] = find(parent[x]); // Path compression
            }
            return parent[x];
        }
        
        /**
         * Merges the sets containing elements x and y.
         * Uses union by rank for efficiency.
         */
        public void union(int x, int y) {
            int rootX = find(x);
            int rootY = find(y);
            
            if (rootX == rootY) {
                return;
            }
            
            // Union by rank
            if (rank[rootX] < rank[rootY]) {
                parent[rootX] = rootY;
            } else if (rank[rootX] > rank[rootY]) {
                parent[rootY] = rootX;
            } else {
                parent[rootY] = rootX;
                rank[rootX]++;
            }
        }
    }
}
