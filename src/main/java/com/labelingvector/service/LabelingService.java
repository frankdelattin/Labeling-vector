package com.labelingvector.service;

import com.labelingvector.clip.ClipModel;
import com.labelingvector.clip.SimilarityScorer;
import com.labelingvector.clip.TextEmbeddings;
import com.labelingvector.model.*;
import com.labelingvector.util.ImageUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.image.BufferedImage;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Consumer;

/**
 * Main labeling service that orchestrates CLIP-based image labeling.
 * Implements the full pipeline: preprocessing, embedding, scoring, postprocessing.
 */
public class LabelingService {
    
    private static final Logger logger = LoggerFactory.getLogger(LabelingService.class);
    
    private final ClipModel clipModel;
    private final TextEmbeddings textEmbeddings;
    private final SimilarityScorer scorer;
    private final PostProcessor postProcessor;
    
    private Map<String, Double> thresholds = new HashMap<>();
    private Map<String, Integer> topKs = new HashMap<>();
    private boolean useCrops = true;
    
    public LabelingService(ClipModel clipModel, TextEmbeddings textEmbeddings) {
        logger.info("Initializing LabelingService");
        this.clipModel = clipModel;
        this.textEmbeddings = textEmbeddings;
        this.scorer = textEmbeddings != null ? new SimilarityScorer(textEmbeddings) : null;
        this.postProcessor = new PostProcessor();
        initializeDefaults();
        logger.info("LabelingService initialized with {} label groups", 
            textEmbeddings != null ? textEmbeddings.getGroups().size() : 0);
    }
    
    private void initializeDefaults() {
        thresholds.put("top_tags", 0.25);
        thresholds.put("scenes", 0.24);
        thresholds.put("objects", 0.27);
        thresholds.put("activities", 0.26);
        thresholds.put("properties", 0.24);
        
        topKs.put("top_tags", 5);
        topKs.put("scenes", 5);
        topKs.put("objects", 12);
        topKs.put("activities", 5);
        topKs.put("properties", 8);
    }
    
    public void setThreshold(String group, double threshold) {
        logger.debug("Setting threshold for '{}': {}", group, threshold);
        thresholds.put(group, threshold);
    }
    
    public double getThreshold(String group) {
        return thresholds.getOrDefault(group, 0.23);
    }
    
    public void setTopK(String group, int topK) {
        logger.debug("Setting topK for '{}': {}", group, topK);
        topKs.put(group, topK);
    }
    
    public void setUseCrops(boolean useCrops) {
        logger.info("Setting useCrops: {}", useCrops);
        this.useCrops = useCrops;
    }
    
    /**
     * Process a single photo and extract metadata.
     */
    public ImageMetadata processPhoto(Photo photo) throws Exception {
        long startTime = System.currentTimeMillis();
        logger.info("Processing photo: {}", photo.getFileName());
        
        BufferedImage image = ImageUtils.loadImage(photo.getFilePath());
        logger.debug("Image loaded: {}x{} pixels", image.getWidth(), image.getHeight());
        
        try {
            BufferedImage centerCrop = ImageUtils.centerCrop(image, 0.8);
            BufferedImage fitResize = ImageUtils.fitResize(image, 224);
            logger.debug("Generated global views: centerCrop={}x{}, fitResize={}x{}",
                centerCrop.getWidth(), centerCrop.getHeight(), fitResize.getWidth(), fitResize.getHeight());
            
            long embedStart = System.currentTimeMillis();
            float[] e1 = clipModel.embedImage(centerCrop);
            float[] e2 = clipModel.embedImage(fitResize);
            // Release resized copies immediately after embedding
            fitResize.flush();
            // centerCrop is a subimage view, no separate flush needed
            
            float[] globalEmb = SimilarityScorer.averageAndNormalize(e1, e2);
            logger.debug("Global embedding computed in {}ms (dim={})", System.currentTimeMillis() - embedStart, globalEmb.length);
            
            List<LabelHit> tags = new ArrayList<>();
            List<LabelHit> scenes = new ArrayList<>();
            List<LabelHit> props = new ArrayList<>();
            List<LabelHit> acts = new ArrayList<>();
            List<LabelHit> objs = new ArrayList<>();
            
            if (scorer != null) {
                long scoreStart = System.currentTimeMillis();
                tags = scorer.scoreGroup(globalEmb, "top_tags", 
                    topKs.get("top_tags"), thresholds.get("top_tags"));
                scenes = scorer.scoreGroup(globalEmb, "scenes",
                    topKs.get("scenes"), thresholds.get("scenes"));
                props = scorer.scoreGroup(globalEmb, "properties",
                    topKs.get("properties"), thresholds.get("properties"));
                acts = scorer.scoreGroup(globalEmb, "activities",
                    topKs.get("activities"), thresholds.get("activities"));
                objs = scorer.scoreGroup(globalEmb, "objects",
                    topKs.get("objects"), thresholds.get("objects"));
                logger.debug("Global scoring done in {}ms: tags={}, scenes={}, props={}, acts={}, objs={}",
                    System.currentTimeMillis() - scoreStart, tags.size(), scenes.size(), props.size(), acts.size(), objs.size());
                
                if (useCrops) {
                    long cropStart = System.currentTimeMillis();
                    List<LabelHit> cropHits = processCrops(image);
                    objs = scorer.mergeObjectHits(objs, cropHits);
                    logger.debug("Crop processing done in {}ms: {} crop hits, {} merged objects",
                        System.currentTimeMillis() - cropStart, cropHits.size(), objs.size());
                }
                
                tags = postProcessor.applyTagRules(tags, scenes, objs, acts, props);
                objs = postProcessor.normalizeSynonyms(objs);
                props = postProcessor.resolveConflicts(props);
            } else {
                logger.warn("Scorer unavailable (no text embeddings), skipping label scoring for '{}'", photo.getFileName());
            }
            
            ImageMetadata metadata = new ImageMetadata();
            metadata.setTimestamp(LocalDateTime.now());
            metadata.setSourceFile(photo.getFilePath().toString());
            metadata.setTopTags(tags);
            metadata.setScenes(scenes);
            metadata.setObjects(objs);
            metadata.setActivities(acts);
            metadata.setProperties(props);
            
            metadata.setClipEmbedding(globalEmb);
            
            ImageMetadata.QualityStats quality = ImageUtils.computeQualityStats(image);
            metadata.setQuality(quality);
            
            ImageMetadata.ColorStats colors = ImageUtils.computeColorStats(image);
            metadata.setColors(colors);
            
            ImageMetadata.DebugInfo debug = new ImageMetadata.DebugInfo();
            debug.setModel("clip-vit-base-patch32");
            debug.setCropsUsed(useCrops ? 13 : 0);
            debug.setProcessingTimeMs(System.currentTimeMillis() - startTime);
            metadata.setDebug(debug);
            
            logger.info("Processed '{}' in {}ms: tags={}, scenes={}, objects={}, activities={}, properties={}",
                photo.getFileName(), debug.getProcessingTimeMs(),
                tags.size(), scenes.size(), objs.size(), acts.size(), props.size());
            return metadata;
        } finally {
            // Release the full-resolution image to free native memory
            image.flush();
        }
    }
    
    private List<LabelHit> processCrops(BufferedImage image) throws Exception {
        List<BufferedImage> crops = ImageUtils.generateCrops(image);
        logger.debug("Generated {} crops for object detection", crops.size());
        List<LabelHit> allHits = new ArrayList<>();
        
        for (int i = 0; i < crops.size(); i++) {
            float[] cropEmb = clipModel.embedImage(crops.get(i));
            List<LabelHit> hits = scorer.scoreGroupWithEvidence(
                cropEmb, "objects", 3, thresholds.get("objects") + 0.005, "crop_" + i);
            allHits.addAll(hits);
            logger.trace("Crop {} yielded {} hits", i, hits.size());
        }
        
        logger.debug("Total crop hits: {}", allHits.size());
        return allHits;
    }
    
    /**
     * Process all photos in a cluster.
     */
    public void processCluster(Cluster cluster, Consumer<Integer> progressCallback) throws Exception {
        long clusterStart = System.currentTimeMillis();
        int total = cluster.getPhotoCount();
        logger.info("Starting cluster {} processing: {} photos, useCrops={}", cluster.getId(), total, useCrops);
        logger.info("Thresholds: {}", thresholds);
        
        int processed = 0;
        int failed = 0;
        for (Photo photo : cluster.getPhotos()) {
            try {
                ImageMetadata metadata = processPhoto(photo);
                photo.setMetadata(metadata);
                processed++;
                
                if (progressCallback != null) {
                    progressCallback.accept(processed);
                }
            } catch (Exception e) {
                failed++;
                logger.error("Failed to process photo {}/{}: '{}' - {}", 
                    processed + failed, total, photo.getFileName(), e.getMessage(), e);
            }
        }
        
        cluster.setTagged(true);
        long elapsed = System.currentTimeMillis() - clusterStart;
        double avgMs = total > 0 ? (double) elapsed / total : 0;
        logger.info("Cluster {} complete: {}/{} succeeded, {} failed, total {}ms (avg {}ms/photo)", 
            cluster.getId(), processed, total, failed, elapsed, String.format("%.0f", avgMs));
    }
    
    public Map<String, Double> getThresholds() {
        return new HashMap<>(thresholds);
    }
    
    public Map<String, Integer> getTopKs() {
        return new HashMap<>(topKs);
    }
}
