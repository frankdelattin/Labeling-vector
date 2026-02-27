package com.labelingvector.service;

import com.google.gson.*;
import com.google.gson.reflect.TypeToken;
import com.labelingvector.model.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Persists and loads cluster data (tags, scores, descriptions, metadata) to/from
 * a JSON cache file inside a .labeling-cache directory within the photo folder.
 *
 * This allows instant reload of previously processed clusters without re-running
 * the CLIP model or LLM pipeline.
 */
public class ClusterCacheService {

    private static final Logger logger = LoggerFactory.getLogger(ClusterCacheService.class);

    private static final String CACHE_DIR = ".labeling-cache";
    private static final String CACHE_FILE = "clusters.json";
    private static final String CACHE_VERSION = "v2";

    private final Gson gson;

    public ClusterCacheService() {
        this.gson = new GsonBuilder()
            .setPrettyPrinting()
            .registerTypeAdapter(LocalDateTime.class, new LocalDateTimeAdapter())
            .create();
    }

    /**
     * Returns the cache directory path for a given photo folder.
     */
    public Path getCacheDir(Path photoFolder) {
        return photoFolder.resolve(CACHE_DIR);
    }

    /**
     * Returns the path to the thumbnails directory inside the cache.
     */
    public Path getThumbnailDir(Path photoFolder) {
        return getCacheDir(photoFolder).resolve("thumbnails");
    }

    /**
     * Check if a valid cache exists for the given photo folder.
     */
    public boolean hasCachedClusters(Path photoFolder) {
        Path cacheFile = getCacheDir(photoFolder).resolve(CACHE_FILE);
        return Files.exists(cacheFile) && Files.isRegularFile(cacheFile);
    }

    /**
     * Save all cluster data to the cache file.
     * Creates the .labeling-cache directory if it doesn't exist.
     */
    public void saveClusters(Path photoFolder, List<Cluster> clusters,
                             Map<String, Object> clusterSettings) throws IOException {
        Path cacheDir = getCacheDir(photoFolder);
        Files.createDirectories(cacheDir);

        Path cacheFile = cacheDir.resolve(CACHE_FILE);

        JsonObject root = new JsonObject();
        root.addProperty("version", CACHE_VERSION);
        root.addProperty("folderPath", photoFolder.toAbsolutePath().toString());
        root.addProperty("createdAt", LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        root.addProperty("clusterCount", clusters.size());

        int totalPhotos = clusters.stream().mapToInt(Cluster::getPhotoCount).sum();
        root.addProperty("totalPhotos", totalPhotos);

        // Cluster settings
        if (clusterSettings != null) {
            root.add("clusterSettings", gson.toJsonTree(clusterSettings));
        }

        // Clusters array
        JsonArray clustersArray = new JsonArray();
        for (Cluster cluster : clusters) {
            clustersArray.add(serializeCluster(cluster, photoFolder));
        }
        root.add("clusters", clustersArray);

        String json = gson.toJson(root);
        Files.writeString(cacheFile, json, StandardCharsets.UTF_8);

        logger.info("Saved {} clusters ({} photos) to cache: {} ({} bytes)",
            clusters.size(), totalPhotos, cacheFile, json.length());
    }

    /**
     * Load clusters from the cache file. Reconstructs Cluster and Photo objects
     * with all metadata, scores, and descriptions.
     *
     * @return list of fully populated Cluster objects, or empty list if cache is invalid
     */
    public List<Cluster> loadClusters(Path photoFolder) throws IOException {
        Path cacheFile = getCacheDir(photoFolder).resolve(CACHE_FILE);
        if (!Files.exists(cacheFile)) {
            logger.warn("No cache file found at: {}", cacheFile);
            return Collections.emptyList();
        }

        String json = Files.readString(cacheFile, StandardCharsets.UTF_8);
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();

        String version = root.has("version") ? root.get("version").getAsString() : "unknown";
        if (!CACHE_VERSION.equals(version)) {
            logger.warn("Cache version mismatch: expected={}, found={}. Ignoring cache.", CACHE_VERSION, version);
            return Collections.emptyList();
        }

        JsonArray clustersArray = root.getAsJsonArray("clusters");
        if (clustersArray == null) {
            logger.warn("No clusters array in cache file");
            return Collections.emptyList();
        }

        List<Cluster> clusters = new ArrayList<>();
        for (JsonElement elem : clustersArray) {
            Cluster cluster = deserializeCluster(elem.getAsJsonObject(), photoFolder);
            if (cluster != null) {
                clusters.add(cluster);
            }
        }

        int totalPhotos = clusters.stream().mapToInt(Cluster::getPhotoCount).sum();
        logger.info("Loaded {} clusters ({} photos) from cache: {}", clusters.size(), totalPhotos, cacheFile);
        return clusters;
    }

    /**
     * Serialize a single Cluster to a JsonObject.
     */
    private JsonObject serializeCluster(Cluster cluster, Path photoFolder) {
        JsonObject obj = new JsonObject();
        obj.addProperty("id", cluster.getId());
        obj.addProperty("label", cluster.getLabel());
        obj.addProperty("description", cluster.getDescription());
        obj.addProperty("tagged", cluster.isTagged());
        obj.addProperty("photoCount", cluster.getPhotoCount());

        if (cluster.getStartTime() != null) {
            obj.addProperty("startTime", cluster.getStartTime().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        }
        if (cluster.getEndTime() != null) {
            obj.addProperty("endTime", cluster.getEndTime().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        }

        if (cluster.getProcessingReport() != null) {
            obj.addProperty("processingReport", cluster.getProcessingReport());
        }

        // Event type scores (sorted by value descending)
        if (cluster.getEventTypeScores() != null && !cluster.getEventTypeScores().isEmpty()) {
            obj.add("eventTypeScores", gson.toJsonTree(cluster.getEventTypeScores()));
        }

        // Normalized tag weights
        if (cluster.getNormalizedTagWeights() != null && !cluster.getNormalizedTagWeights().isEmpty()) {
            obj.add("normalizedTagWeights", gson.toJsonTree(cluster.getNormalizedTagWeights()));
        }

        // Photos array
        JsonArray photosArray = new JsonArray();
        for (Photo photo : cluster.getPhotos()) {
            photosArray.add(serializePhoto(photo, photoFolder));
        }
        obj.add("photos", photosArray);

        return obj;
    }

    /**
     * Serialize a single Photo to a JsonObject.
     */
    private JsonObject serializePhoto(Photo photo, Path photoFolder) {
        JsonObject obj = new JsonObject();
        obj.addProperty("fileName", photo.getFileName());

        // Store relative path from photo folder
        Path relativePath = photoFolder.relativize(photo.getFilePath());
        obj.addProperty("relativePath", relativePath.toString());

        if (photo.getTimestamp() != null) {
            obj.addProperty("timestamp", photo.getTimestamp().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        }
        if (photo.getLatitude() != null) {
            obj.addProperty("latitude", photo.getLatitude());
        }
        if (photo.getLongitude() != null) {
            obj.addProperty("longitude", photo.getLongitude());
        }
        if (photo.getCameraMake() != null) {
            obj.addProperty("cameraMake", photo.getCameraMake());
        }
        if (photo.getCameraModel() != null) {
            obj.addProperty("cameraModel", photo.getCameraModel());
        }
        obj.addProperty("width", photo.getWidth());
        obj.addProperty("height", photo.getHeight());
        obj.addProperty("processed", photo.isProcessed());

        // Thumbnail file reference
        String thumbName = getThumbFileName(photo.getFileName());
        Path thumbPath = getThumbnailDir(photoFolder).resolve(thumbName);
        if (Files.exists(thumbPath)) {
            obj.addProperty("thumbnailFile", thumbName);
        }

        // Full metadata
        if (photo.getMetadata() != null) {
            obj.add("metadata", serializeMetadata(photo.getMetadata()));
        }

        return obj;
    }

    /**
     * Serialize ImageMetadata to a JsonObject.
     */
    private JsonObject serializeMetadata(ImageMetadata meta) {
        JsonObject obj = new JsonObject();
        obj.addProperty("version", meta.getVersion());

        if (meta.getSourceFile() != null) {
            obj.addProperty("sourceFile", meta.getSourceFile());
        }

        obj.add("topTags", serializeLabelHits(meta.getTopTags()));
        obj.add("scenes", serializeLabelHits(meta.getScenes()));
        obj.add("objects", serializeLabelHits(meta.getObjects()));
        obj.add("activities", serializeLabelHits(meta.getActivities()));
        obj.add("properties", serializeLabelHits(meta.getProperties()));

        if (meta.getQuality() != null) {
            obj.add("quality", gson.toJsonTree(meta.getQuality()));
        }
        if (meta.getColors() != null) {
            obj.add("colors", gson.toJsonTree(meta.getColors()));
        }
        if (meta.getDebug() != null) {
            obj.add("debug", gson.toJsonTree(meta.getDebug()));
        }

        if (meta.getClipEmbedding() != null) {
            JsonArray embArr = new JsonArray();
            for (float v : meta.getClipEmbedding()) embArr.add(v);
            obj.add("clipEmbedding", embArr);
        }

        return obj;
    }

    /**
     * Serialize a list of LabelHit to a JsonArray.
     */
    private JsonArray serializeLabelHits(List<LabelHit> hits) {
        JsonArray arr = new JsonArray();
        if (hits != null) {
            for (LabelHit hit : hits) {
                JsonObject h = new JsonObject();
                h.addProperty("label", hit.getLabel());
                h.addProperty("group", hit.getGroup());
                h.addProperty("score", hit.getScore());
                if (hit.getEvidence() != null && !hit.getEvidence().isEmpty()) {
                    JsonArray ev = new JsonArray();
                    hit.getEvidence().forEach(ev::add);
                    h.add("evidence", ev);
                }
                arr.add(h);
            }
        }
        return arr;
    }

    /**
     * Deserialize a Cluster from a JsonObject.
     */
    private Cluster deserializeCluster(JsonObject obj, Path photoFolder) {
        try {
            int id = obj.get("id").getAsInt();
            Cluster cluster = new Cluster(id);

            if (obj.has("label") && !obj.get("label").isJsonNull()) {
                cluster.setLabel(obj.get("label").getAsString());
            }
            if (obj.has("description") && !obj.get("description").isJsonNull()) {
                cluster.setDescription(obj.get("description").getAsString());
            }
            if (obj.has("tagged")) {
                cluster.setTagged(obj.get("tagged").getAsBoolean());
            }
            if (obj.has("processingReport") && !obj.get("processingReport").isJsonNull()) {
                cluster.setProcessingReport(obj.get("processingReport").getAsString());
            }

            // Event type scores
            if (obj.has("eventTypeScores")) {
                Type mapType = new TypeToken<LinkedHashMap<String, Double>>() {}.getType();
                LinkedHashMap<String, Double> scores = gson.fromJson(obj.get("eventTypeScores"), mapType);
                cluster.setEventTypeScores(scores);
            }

            // Normalized tag weights
            if (obj.has("normalizedTagWeights")) {
                Type mapType = new TypeToken<LinkedHashMap<String, Double>>() {}.getType();
                LinkedHashMap<String, Double> weights = gson.fromJson(obj.get("normalizedTagWeights"), mapType);
                cluster.setNormalizedTagWeights(weights);
            }

            // Photos
            if (obj.has("photos")) {
                JsonArray photosArray = obj.getAsJsonArray("photos");
                for (JsonElement elem : photosArray) {
                    Photo photo = deserializePhoto(elem.getAsJsonObject(), photoFolder);
                    if (photo != null) {
                        cluster.addPhoto(photo);
                    }
                }
            }

            return cluster;
        } catch (Exception e) {
            logger.error("Failed to deserialize cluster: {}", e.getMessage(), e);
            return null;
        }
    }

    /**
     * Deserialize a Photo from a JsonObject.
     */
    private Photo deserializePhoto(JsonObject obj, Path photoFolder) {
        try {
            String relativePath = obj.get("relativePath").getAsString();
            Path filePath = photoFolder.resolve(relativePath);

            Photo photo = new Photo(filePath);

            if (obj.has("timestamp") && !obj.get("timestamp").isJsonNull()) {
                photo.setTimestamp(LocalDateTime.parse(obj.get("timestamp").getAsString()));
            }
            if (obj.has("latitude") && !obj.get("latitude").isJsonNull()) {
                photo.setLatitude(obj.get("latitude").getAsDouble());
            }
            if (obj.has("longitude") && !obj.get("longitude").isJsonNull()) {
                photo.setLongitude(obj.get("longitude").getAsDouble());
            }
            if (obj.has("cameraMake") && !obj.get("cameraMake").isJsonNull()) {
                photo.setCameraMake(obj.get("cameraMake").getAsString());
            }
            if (obj.has("cameraModel") && !obj.get("cameraModel").isJsonNull()) {
                photo.setCameraModel(obj.get("cameraModel").getAsString());
            }
            if (obj.has("width")) {
                photo.setWidth(obj.get("width").getAsInt());
            }
            if (obj.has("height")) {
                photo.setHeight(obj.get("height").getAsInt());
            }

            // Metadata
            if (obj.has("metadata") && !obj.get("metadata").isJsonNull()) {
                ImageMetadata meta = deserializeMetadata(obj.getAsJsonObject("metadata"));
                photo.setMetadata(meta); // this also sets processed=true
            } else if (obj.has("processed") && obj.get("processed").getAsBoolean()) {
                photo.setProcessed(true);
            }

            return photo;
        } catch (Exception e) {
            logger.error("Failed to deserialize photo: {}", e.getMessage(), e);
            return null;
        }
    }

    /**
     * Deserialize ImageMetadata from a JsonObject.
     */
    private ImageMetadata deserializeMetadata(JsonObject obj) {
        ImageMetadata meta = new ImageMetadata();

        if (obj.has("version")) {
            meta.setVersion(obj.get("version").getAsString());
        }
        if (obj.has("sourceFile") && !obj.get("sourceFile").isJsonNull()) {
            meta.setSourceFile(obj.get("sourceFile").getAsString());
        }

        meta.setTopTags(deserializeLabelHits(obj.getAsJsonArray("topTags")));
        meta.setScenes(deserializeLabelHits(obj.getAsJsonArray("scenes")));
        meta.setObjects(deserializeLabelHits(obj.getAsJsonArray("objects")));
        meta.setActivities(deserializeLabelHits(obj.getAsJsonArray("activities")));
        meta.setProperties(deserializeLabelHits(obj.getAsJsonArray("properties")));

        if (obj.has("quality") && !obj.get("quality").isJsonNull()) {
            meta.setQuality(gson.fromJson(obj.get("quality"), ImageMetadata.QualityStats.class));
        }
        if (obj.has("colors") && !obj.get("colors").isJsonNull()) {
            meta.setColors(gson.fromJson(obj.get("colors"), ImageMetadata.ColorStats.class));
        }
        if (obj.has("debug") && !obj.get("debug").isJsonNull()) {
            meta.setDebug(gson.fromJson(obj.get("debug"), ImageMetadata.DebugInfo.class));
        }

        if (obj.has("clipEmbedding") && !obj.get("clipEmbedding").isJsonNull()) {
            JsonArray embArr = obj.getAsJsonArray("clipEmbedding");
            float[] emb = new float[embArr.size()];
            for (int i = 0; i < embArr.size(); i++) emb[i] = embArr.get(i).getAsFloat();
            meta.setClipEmbedding(emb);
        }

        return meta;
    }

    /**
     * Deserialize a list of LabelHit from a JsonArray.
     */
    private List<LabelHit> deserializeLabelHits(JsonArray arr) {
        List<LabelHit> hits = new ArrayList<>();
        if (arr == null) return hits;

        for (JsonElement elem : arr) {
            JsonObject h = elem.getAsJsonObject();
            String label = h.get("label").getAsString();
            String group = h.has("group") ? h.get("group").getAsString() : "";
            double score = h.get("score").getAsDouble();
            LabelHit hit = new LabelHit(label, group, score);

            if (h.has("evidence") && !h.get("evidence").isJsonNull()) {
                for (JsonElement ev : h.getAsJsonArray("evidence")) {
                    hit.addEvidence(ev.getAsString());
                }
            }
            hits.add(hit);
        }
        return hits;
    }

    /**
     * Get the thumbnail filename for a given photo filename.
     * Replaces the extension with .jpg.
     */
    public static String getThumbFileName(String photoFileName) {
        int dot = photoFileName.lastIndexOf('.');
        String baseName = dot > 0 ? photoFileName.substring(0, dot) : photoFileName;
        return baseName + ".jpg";
    }

    /**
     * Gson adapter for LocalDateTime serialization/deserialization.
     */
    private static class LocalDateTimeAdapter implements JsonSerializer<LocalDateTime>, JsonDeserializer<LocalDateTime> {
        @Override
        public JsonElement serialize(LocalDateTime src, Type typeOfSrc, JsonSerializationContext context) {
            return new JsonPrimitive(src.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        }

        @Override
        public LocalDateTime deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context) throws JsonParseException {
            return LocalDateTime.parse(json.getAsString(), DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        }
    }
}
