package com.labelingvector.scoring;

import com.labelingvector.clip.ClipModel;
import com.labelingvector.clip.TextEmbeddings;
import com.labelingvector.model.ImageMetadata;
import com.labelingvector.model.LabelHit;
import com.labelingvector.model.Photo;
import com.labelingvector.util.ImageUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiConsumer;

/**
 * Multi-school ensemble photo scoring engine for event clusters.
 *
 * Four scoring schools, each producing a [0,1] sub-score:
 *   School 1 — Technical Quality  (sharpness, center sharpness, noise, exposure, contrast, histogram quality)
 *   School 2 — Visual Appeal      (color richness, saturation, warmth, sky presence, composition)
 *   School 3 — Semantic Interest  (CLIP aesthetic, tag boost, face bonus)
 *   School 4 — Context            (golden hour, resolution bonus)
 *
 * Final score = weighted ensemble of the 4 schools, mapped to 1-10 scale.
 */
public class PhotoScoringService {

    private static final Logger logger = LoggerFactory.getLogger(PhotoScoringService.class);
    private static final int SCORING_SIZE = 600;

    private ScoringCacheService cacheService;
    private ClipModel clipModel;
    private TextEmbeddings textEmbeddings;
    private Path thumbnailDir;
    private BiConsumer<Integer, Integer> progressCallback;

    // Photogenic tags that boost semantic score
    private static final Set<String> PHOTOGENIC_TAGS = Set.of(
            "sunset", "sunrise", "golden hour", "ocean", "beach", "mountain", "waterfall",
            "flowers", "autumn", "snow", "night sky", "stars", "rainbow", "lake", "river",
            "forest", "garden", "architecture", "skyline", "bridge", "castle", "palace",
            "temple", "cathedral", "reflection", "silhouette", "panorama", "landscape",
            "aerial", "underwater", "fireworks", "northern lights", "aurora"
    );

    // Photogenic scene types
    private static final Set<String> PHOTOGENIC_SCENES = Set.of(
            "sunset", "sunrise", "beach", "mountain", "nature", "garden", "cityscape",
            "night", "underwater", "aerial", "landscape"
    );

    public PhotoScoringService() {}

    public void setClipModel(ClipModel clipModel) { this.clipModel = clipModel; }
    public void setTextEmbeddings(TextEmbeddings textEmbeddings) { this.textEmbeddings = textEmbeddings; }
    public void setThumbnailDir(Path thumbnailDir) { this.thumbnailDir = thumbnailDir; }
    public void setProgressCallback(BiConsumer<Integer, Integer> callback) { this.progressCallback = callback; }

    // ══════════════════════════════════════════════════════════════
    //  Main orchestration
    // ══════════════════════════════════════════════════════════════

    public List<PhotoScore> scoreCluster(int clusterId, List<Photo> photos,
                                          Path photoFolder, ScoringWeights weights) {
        long startTime = System.currentTimeMillis();
        logger.info("[SCORING] ========== Scoring cluster {} ({} photos) ==========", clusterId, photos.size());
        logger.info("[SCORING] Weights: {}", weights);

        try {
            cacheService = new ScoringCacheService(photoFolder);
            cacheService.initialize();
        } catch (IOException e) {
            logger.error("[SCORING] Failed to initialize cache: {}", e.getMessage());
        }
        if (cacheService != null) cacheService.clearCluster(clusterId);

        // Build PhotoScore entries
        List<PhotoScore> scores = new ArrayList<>();
        for (int i = 0; i < photos.size(); i++) {
            PhotoScore s = new PhotoScore();
            s.clusterId = clusterId;
            s.photoIndex = i;
            s.imagePath = photos.get(i).getFilePath().toString();
            s.photo = photos.get(i);
            scores.add(s);
        }
        if (scores.isEmpty()) {
            logger.warn("[SCORING] No photos to score for cluster {}", clusterId);
            return scores;
        }

        // ── Phase 1: Pixel-based metrics (Schools 1 & 2) ──
        reportProgress(0, scores.size());
        for (int i = 0; i < scores.size(); i++) {
            computePixelMetrics(scores.get(i));
            reportProgress(i + 1, scores.size());
        }
        logger.info("[SCORING] Phase 1 (pixel metrics) complete: {}/{}", scores.size(), scores.size());

        // ── Phase 2: Semantic metrics (School 3) ──
        int clipCount = 0, tagCount = 0, faceCount = 0;
        for (PhotoScore s : scores) {
            if (computeClipAesthetic(s)) clipCount++;
            if (computeTagBoost(s)) tagCount++;
            if (computeFaceBonus(s)) faceCount++;
        }
        logger.info("[SCORING] Phase 2 (semantic) complete: clipAesthetic={}, tagBoost={}, faceBonus={}",
                clipCount, tagCount, faceCount);

        // ── Phase 3: Context metrics (School 4) ──
        double[] goldenHourWindow = computeGoldenHourWindow(photos);
        for (PhotoScore s : scores) {
            computeContextMetrics(s, goldenHourWindow);
        }
        logger.info("[SCORING] Phase 3 (context) complete. GoldenHour={}", goldenHourWindow != null ? "active" : "none");

        // ── Phase 4: Normalize all raw scores [0,1] within cluster ──
        normalizeAllScores(scores);
        logger.info("[SCORING] Phase 4 (normalization) complete");

        // ── Phase 5: Compute per-school sub-scores + ensemble final ──
        for (PhotoScore s : scores) {
            computeSchoolScores(s);
            float weighted = weights.computeWeightedScore(s);
            s.finalScore = ScoringWeights.toDisplayScore(weighted);
        }
        scores.sort((a, b) -> Float.compare(b.finalScore, a.finalScore));
        if (!scores.isEmpty()) {
            logger.info("[SCORING] Phase 5 (ensemble) complete. Top={}, Bottom={}",
                    String.format("%.1f", scores.get(0).finalScore),
                    String.format("%.1f", scores.get(scores.size() - 1).finalScore));
            // Log top-3 breakdown
            for (int i = 0; i < Math.min(3, scores.size()); i++) {
                PhotoScore s = scores.get(i);
                String name = s.imagePath != null ? Path.of(s.imagePath).getFileName().toString() : "?";
                logger.info("[SCORING]   #{} {} score={} tech={} visual={} semantic={} ctx={}",
                        i + 1, name, String.format("%.1f", s.finalScore),
                        String.format("%.2f", s.schoolTechnical),
                        String.format("%.2f", s.schoolVisualAppeal),
                        String.format("%.2f", s.schoolSemantic),
                        String.format("%.2f", s.schoolContext));
            }
        }

        // Cache results
        if (cacheService != null) cacheService.saveScores(clusterId, scores);

        long elapsed = System.currentTimeMillis() - startTime;
        logger.info("[SCORING] ========== Cluster {} scored in {}ms: {} photos ==========",
                clusterId, elapsed, scores.size());
        return scores;
    }

    public List<PhotoScore> getCachedBestPicks(int clusterId, Path photoFolder) {
        try {
            ScoringCacheService cache = new ScoringCacheService(photoFolder);
            return cache.loadBestPicks(clusterId);
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    // ══════════════════════════════════════════════════════════════
    //  School 1 & 2: Pixel-based metrics (computed from thumbnail)
    // ══════════════════════════════════════════════════════════════

    private void computePixelMetrics(PhotoScore score) {
        BufferedImage img = loadImageForScoring(score.imagePath);
        if (img == null) return;

        int w = img.getWidth(), h = img.getHeight();
        int[] gray = toGrayscale(img, w, h);

        // ── School 1: Technical ──
        score.sharpnessRaw = laplacianVariance(gray, w, h);
        score.centerSharpnessRaw = centerLaplacianVariance(gray, w, h);
        score.noiseRaw = estimateNoise(img, w, h);
        score.exposureRaw = computeExposure(img, w, h);
        score.contrastRaw = computeContrast(img, w, h);
        score.exposureHistQuality = computeHistogramQuality(img, w, h);

        // ── School 2: Visual Appeal ──
        float[] colorMetrics = computeColorMetrics(img, w, h);
        score.colorRichnessRaw = colorMetrics[0];
        score.saturationRaw = colorMetrics[1];
        score.warmthRaw = colorMetrics[2];
        score.skyPresenceRaw = computeSkyPresence(img, w, h);
        score.compositionRaw = computeComposition(gray, w, h);

        // Fingerprint for dedup
        score.fingerprint = computeColorFingerprint(img, w, h);

        img.flush();
    }

    private static int[] toGrayscale(BufferedImage img, int w, int h) {
        int[] gray = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = img.getRGB(x, y);
                gray[y * w + x] = (((rgb >> 16) & 0xFF) * 299 + ((rgb >> 8) & 0xFF) * 587 + (rgb & 0xFF) * 114) / 1000;
            }
        }
        return gray;
    }

    private static float laplacianVariance(int[] gray, int w, int h) {
        if (w < 3 || h < 3) return 0f;
        long sum = 0, sumSq = 0;
        int count = 0;
        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                int lap = -4 * gray[y * w + x]
                        + gray[(y - 1) * w + x] + gray[(y + 1) * w + x]
                        + gray[y * w + (x - 1)] + gray[y * w + (x + 1)];
                sum += lap;
                sumSq += (long) lap * lap;
                count++;
            }
        }
        if (count == 0) return 0f;
        float mean = (float) sum / count;
        return (float) sumSq / count - mean * mean;
    }

    private static float centerLaplacianVariance(int[] gray, int w, int h) {
        if (w < 10 || h < 10) return 0f;
        int cx = w / 2, cy = h / 2;
        int rw = (int)(w * 0.2), rh = (int)(h * 0.2);
        int x0 = Math.max(1, cx - rw), x1 = Math.min(w - 2, cx + rw);
        int y0 = Math.max(1, cy - rh), y1 = Math.min(h - 2, cy + rh);

        long sum = 0, sumSq = 0;
        int count = 0;
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                int lap = -4 * gray[y * w + x]
                        + gray[(y - 1) * w + x] + gray[(y + 1) * w + x]
                        + gray[y * w + (x - 1)] + gray[y * w + (x + 1)];
                sum += lap;
                sumSq += (long) lap * lap;
                count++;
            }
        }
        if (count == 0) return 0f;
        float mean = (float) sum / count;
        return (float) sumSq / count - mean * mean;
    }

    private static float estimateNoise(BufferedImage img, int w, int h) {
        if (w < 5 || h < 5) return 0f;
        List<Float> blockVars = new ArrayList<>();
        int step = Math.max(1, Math.min(w, h) / 20);
        for (int by = 1; by < h - 2; by += step) {
            for (int bx = 1; bx < w - 2; bx += step) {
                float bsum = 0, bsumSq = 0;
                for (int dy = 0; dy < 3; dy++) {
                    for (int dx = 0; dx < 3; dx++) {
                        int rgb = img.getRGB(bx + dx, by + dy);
                        float lum = ((rgb >> 16) & 0xFF) * 0.299f + ((rgb >> 8) & 0xFF) * 0.587f + (rgb & 0xFF) * 0.114f;
                        bsum += lum;
                        bsumSq += lum * lum;
                    }
                }
                float bmean = bsum / 9f;
                blockVars.add(bsumSq / 9f - bmean * bmean);
            }
        }
        if (blockVars.isEmpty()) return 0f;
        Collections.sort(blockVars);
        return blockVars.get(blockVars.size() / 2);
    }

    private static float computeExposure(BufferedImage img, int w, int h) {
        long lumSum = 0;
        int clippedHigh = 0, clippedLow = 0, sampled = 0;
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                int rgb = img.getRGB(x, y);
                int lum = (((rgb >> 16) & 0xFF) * 299 + ((rgb >> 8) & 0xFF) * 587 + (rgb & 0xFF) * 114) / 1000;
                lumSum += lum;
                if (lum >= 250) clippedHigh++;
                if (lum <= 5) clippedLow++;
                sampled++;
            }
        }
        if (sampled == 0) return 0f;
        float meanLum = (float) lumSum / sampled;
        float clipPenalty = Math.min(1f, ((float) clippedHigh / sampled + (float) clippedLow / sampled) * 10f);
        return Math.max(0f, (1f - Math.abs(meanLum - 118f) / 118f) * (1f - clipPenalty));
    }

    private static float computeContrast(BufferedImage img, int w, int h) {
        int[] histogram = new int[256];
        int sampled = 0;
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                int rgb = img.getRGB(x, y);
                int lum = (((rgb >> 16) & 0xFF) * 299 + ((rgb >> 8) & 0xFF) * 587 + (rgb & 0xFF) * 114) / 1000;
                histogram[lum]++;
                sampled++;
            }
        }
        if (sampled == 0) return 0f;
        int p5 = 0, p95 = 255, cumSum = 0;
        for (int i = 0; i < 256; i++) {
            cumSum += histogram[i];
            if (cumSum >= sampled / 20 && p5 == 0) p5 = i;
            if (cumSum >= sampled * 19 / 20) { p95 = i; break; }
        }
        return (p95 - p5) / 255f;
    }

    private static float computeHistogramQuality(BufferedImage img, int w, int h) {
        int[] histogram = new int[256];
        int sampled = 0;
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                int rgb = img.getRGB(x, y);
                int lum = (((rgb >> 16) & 0xFF) * 299 + ((rgb >> 8) & 0xFF) * 587 + (rgb & 0xFF) * 114) / 1000;
                histogram[lum]++;
                sampled++;
            }
        }
        if (sampled == 0) return 0f;
        // Count bins with >0.1% of pixels — more used bins = better distribution
        int usedBins = 0;
        float threshold = sampled * 0.001f;
        for (int count : histogram) {
            if (count > threshold) usedBins++;
        }
        // Penalize clipping: pixels in bottom 5 or top 250-255
        int clipped = 0;
        for (int i = 0; i <= 5; i++) clipped += histogram[i];
        for (int i = 250; i <= 255; i++) clipped += histogram[i];
        float spread = Math.min(1f, usedBins / 200f);
        float clipPenalty = Math.min(1f, (float) clipped / sampled * 5f);
        return Math.max(0f, spread * (1f - clipPenalty));
    }

    /**
     * Returns [colorRichness, meanSaturation, warmth]
     */
    private static float[] computeColorMetrics(BufferedImage img, int w, int h) {
        float satSum = 0, satSumSq = 0;
        int warmPixels = 0, sampled = 0;
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                int rgb = img.getRGB(x, y);
                float r = ((rgb >> 16) & 0xFF) / 255f;
                float g = ((rgb >> 8) & 0xFF) / 255f;
                float b = (rgb & 0xFF) / 255f;
                float max = Math.max(r, Math.max(g, b));
                float min = Math.min(r, Math.min(g, b));
                float sat = (max > 0) ? (max - min) / max : 0f;
                satSum += sat;
                satSumSq += sat * sat;
                // Warm color: red/orange/yellow dominant (r > g > b, with some saturation)
                if (r > g && g > b && sat > 0.15f && r > 0.3f) warmPixels++;
                sampled++;
            }
        }
        if (sampled == 0) return new float[]{0f, 0f, 0f};
        float meanSat = satSum / sampled;
        float varSat = satSumSq / sampled - meanSat * meanSat;
        float colorRichness = meanSat * 0.6f + (float) Math.sqrt(Math.max(0, varSat)) * 0.4f;
        float warmth = (float) warmPixels / sampled;
        return new float[]{colorRichness, meanSat, warmth};
    }

    private static float computeSkyPresence(BufferedImage img, int w, int h) {
        // Check top 30% of image for blue or orange sky
        int skyH = (int)(h * 0.3);
        int bluePixels = 0, orangePixels = 0, sampled = 0;
        for (int y = 0; y < skyH; y += 2) {
            for (int x = 0; x < w; x += 2) {
                int rgb = img.getRGB(x, y);
                float r = ((rgb >> 16) & 0xFF) / 255f;
                float g = ((rgb >> 8) & 0xFF) / 255f;
                float b = (rgb & 0xFF) / 255f;
                // Blue sky: b > r, b > g, b > 0.4
                if (b > r && b > g && b > 0.4f) bluePixels++;
                // Orange/sunset sky: r > g > b, r > 0.5
                if (r > g && g > b && r > 0.5f && (r - b) > 0.2f) orangePixels++;
                sampled++;
            }
        }
        if (sampled == 0) return 0f;
        return Math.min(1f, ((float) bluePixels + orangePixels * 1.5f) / sampled);
    }

    private static float computeComposition(int[] gray, int w, int h) {
        if (w < 3 || h < 3) return 0.5f;
        long wSumX = 0, wSumY = 0, wTotal = 0;
        int step = Math.max(1, Math.min(w, h) / 100);
        for (int y = 1; y < h - 1; y += step) {
            for (int x = 1; x < w - 1; x += step) {
                int gx = gray[y * w + (x + 1)] - gray[y * w + (x - 1)];
                int gy = gray[(y + 1) * w + x] - gray[(y - 1) * w + x];
                int edge = gx * gx + gy * gy;
                wSumX += (long) edge * x;
                wSumY += (long) edge * y;
                wTotal += edge;
            }
        }
        if (wTotal == 0) return 0.5f;
        float subjectX = (float) wSumX / wTotal / w;
        float subjectY = (float) wSumY / wTotal / h;
        float[][] tp = {{1f/3, 1f/3}, {2f/3, 1f/3}, {1f/3, 2f/3}, {2f/3, 2f/3}};
        float minDist = Float.MAX_VALUE;
        for (float[] p : tp) {
            float dx = subjectX - p[0], dy = subjectY - p[1];
            minDist = Math.min(minDist, (float) Math.sqrt(dx * dx + dy * dy));
        }
        return Math.max(0f, 1f - minDist * 2.5f);
    }

    // ══════════════════════════════════════════════════════════════
    //  School 3: Semantic Interest
    // ══════════════════════════════════════════════════════════════

    // Labels considered aesthetically positive when matched via CLIP
    private static final Set<String> AESTHETIC_POSITIVE_LABELS = Set.of(
            "sunset", "sunrise", "ocean", "sea", "beach", "mountain", "lake", "river",
            "waterfall", "forest", "garden", "park", "snowy landscape", "canyon",
            "valley", "coast", "cliff", "countryside", "meadow", "flower",
            "city skyline", "castle", "palace", "cathedral", "monument", "historic site",
            "bridge", "harbor", "marina", "village", "old town", "ruins",
            "nature", "travel", "adventure", "celebration"
    );

    // Labels considered aesthetically negative (mundane/indoor/utilitarian)
    private static final Set<String> AESTHETIC_NEGATIVE_LABELS = Set.of(
            "parking lot", "warehouse", "factory", "construction site", "office",
            "bathroom", "hospital", "clinic", "pharmacy", "bus stop", "subway station",
            "highway", "gym", "supermarket", "store", "conference room",
            "gaming room", "classroom", "workshop"
    );

    /**
     * CLIP aesthetic scoring using zero-shot comparison against all 509 precomputed
     * text embeddings. Scores the image embedding against every label, then derives
     * an aesthetic signal from:
     *   1. Mean of top-5 match scores (how strongly the image matches any concept)
     *   2. Bonus for matching aesthetically positive labels (sunset, mountain, etc.)
     *   3. Penalty for matching aesthetically negative labels (parking lot, warehouse, etc.)
     */
    private boolean computeClipAesthetic(PhotoScore score) {
        if (score.photo == null) return false;
        ImageMetadata meta = score.photo.getMetadata();
        if (meta == null) return false;

        float[] emb = meta.getClipEmbedding();
        if (emb == null || emb.length == 0) return false;

        // Store embedding for similarity dedup
        score.embedding = emb;

        // If we have text embeddings, do proper zero-shot scoring
        if (textEmbeddings != null) {
            float aestheticScore = 0f;
            float bestPositive = 0f;
            float bestNegative = 0f;
            List<float[]> allSims = new ArrayList<>();

            for (String group : textEmbeddings.getGroups()) {
                float[][] groupEmbs = textEmbeddings.getGroupEmbeddings(group);
                List<String> labels = textEmbeddings.getGroupLabels(group);
                for (int i = 0; i < groupEmbs.length; i++) {
                    float sim = cosineSimilarity(emb, groupEmbs[i]);
                    String label = labels.get(i).toLowerCase();
                    allSims.add(new float[]{sim});

                    if (AESTHETIC_POSITIVE_LABELS.contains(label)) {
                        bestPositive = Math.max(bestPositive, sim);
                    }
                    if (AESTHETIC_NEGATIVE_LABELS.contains(label)) {
                        bestNegative = Math.max(bestNegative, sim);
                    }
                }
            }

            // Sort all similarities descending, take mean of top-5
            allSims.sort((a, b) -> Float.compare(b[0], a[0]));
            float topMean = 0f;
            int topN = Math.min(5, allSims.size());
            for (int i = 0; i < topN; i++) topMean += allSims.get(i)[0];
            topMean /= topN;

            // Aesthetic = top-mean + positive bonus - negative penalty
            // Scale to reasonable range: topMean is typically 0.2-0.35
            aestheticScore = topMean * 3f              // base: how well it matches any concept
                    + bestPositive * 2f                 // bonus for scenic/beautiful matches
                    - bestNegative * 1.5f;              // penalty for mundane matches

            score.clipAestheticRaw = Math.max(0f, aestheticScore);
            logger.debug("[SCORING] CLIP aesthetic for {}: score={} topMean={} bestPos={} bestNeg={}",
                    score.imagePath != null ? Path.of(score.imagePath).getFileName() : "?",
                    String.format("%.3f", aestheticScore),
                    String.format("%.3f", topMean),
                    String.format("%.3f", bestPositive),
                    String.format("%.3f", bestNegative));
            return true;
        }

        // Fallback: use embedding norm * variance as a weaker proxy
        float norm = 0f, mean = 0f;
        for (float v : emb) { norm += v * v; mean += v; }
        norm = (float) Math.sqrt(norm);
        mean /= emb.length;
        float variance = 0f;
        for (float v : emb) variance += (v - mean) * (v - mean);
        variance /= emb.length;
        score.clipAestheticRaw = norm * (float) Math.sqrt(variance) * 100f;
        return true;
    }

    /**
     * Tag-based scoring boost from existing labeling metadata.
     * Photos tagged with photogenic subjects (sunset, mountain, etc.) get boosted.
     */
    private boolean computeTagBoost(PhotoScore score) {
        if (score.photo == null) return false;
        ImageMetadata meta = score.photo.getMetadata();
        if (meta == null) return false;

        float boost = 0f;
        int hits = 0;

        // Check tags
        if (meta.getTopTags() != null) {
            for (LabelHit tag : meta.getTopTags()) {
                if (PHOTOGENIC_TAGS.contains(tag.getLabel().toLowerCase())) {
                    boost += (float) tag.getScore();
                    hits++;
                }
            }
        }
        // Check scenes
        if (meta.getScenes() != null) {
            for (LabelHit scene : meta.getScenes()) {
                if (PHOTOGENIC_SCENES.contains(scene.getLabel().toLowerCase())) {
                    boost += (float) scene.getScore() * 0.8f;
                    hits++;
                }
            }
        }
        // Check properties (e.g., "colorful", "dramatic", "peaceful")
        if (meta.getProperties() != null) {
            for (LabelHit prop : meta.getProperties()) {
                String label = prop.getLabel().toLowerCase();
                if (label.contains("colorful") || label.contains("dramatic") ||
                    label.contains("beautiful") || label.contains("peaceful") ||
                    label.contains("scenic") || label.contains("stunning")) {
                    boost += (float) prop.getScore() * 0.6f;
                    hits++;
                }
            }
        }

        score.tagBoostRaw = boost;
        return hits > 0;
    }

    /**
     * Face presence bonus. Photos with detected faces are more likely to be "keepers".
     * Uses the Photo's metadata properties to detect face-related tags.
     */
    private boolean computeFaceBonus(PhotoScore score) {
        if (score.photo == null) return false;
        ImageMetadata meta = score.photo.getMetadata();
        if (meta == null) return false;

        float bonus = 0f;
        // Check for face/people-related tags
        if (meta.getTopTags() != null) {
            for (LabelHit tag : meta.getTopTags()) {
                String label = tag.getLabel().toLowerCase();
                if (label.contains("person") || label.contains("people") ||
                    label.contains("portrait") || label.contains("face") ||
                    label.contains("selfie") || label.contains("group") ||
                    label.contains("family") || label.contains("couple") ||
                    label.contains("smile") || label.contains("child")) {
                    bonus += (float) tag.getScore();
                }
            }
        }
        if (meta.getActivities() != null) {
            for (LabelHit act : meta.getActivities()) {
                String label = act.getLabel().toLowerCase();
                if (label.contains("posing") || label.contains("smiling") ||
                    label.contains("dancing") || label.contains("laughing")) {
                    bonus += (float) act.getScore() * 0.5f;
                }
            }
        }

        score.faceBonusRaw = bonus;
        return bonus > 0f;
    }

    // ══════════════════════════════════════════════════════════════
    //  School 4: Context
    // ══════════════════════════════════════════════════════════════

    private void computeContextMetrics(PhotoScore score, double[] goldenHourWindow) {
        // Golden hour boost
        if (goldenHourWindow != null && score.photo != null && score.photo.getTimestamp() != null) {
            double hour = score.photo.getTimestamp().getHour() + score.photo.getTimestamp().getMinute() / 60.0;
            if (isGoldenHour(hour, goldenHourWindow)) {
                score.goldenHourBoost = 1.0f;
            }
        }

        // Resolution bonus (megapixels)
        if (score.photo != null) {
            int w = score.photo.getWidth();
            int h = score.photo.getHeight();
            if (w > 0 && h > 0) {
                float mp = (float)(w * h) / 1_000_000f;
                score.resolutionBonus = Math.min(1f, mp / 12f); // 12MP = max bonus
            }
        }
    }

    // ══════════════════════════════════════════════════════════════
    //  Normalization
    // ══════════════════════════════════════════════════════════════

    private void normalizeAllScores(List<PhotoScore> scores) {
        if (scores.isEmpty()) return;
        int n = scores.size();

        // Collect raw values
        float[] sharpVals = new float[n], centerSharpVals = new float[n];
        float[] noiseVals = new float[n], expVals = new float[n];
        float[] contrastVals = new float[n], histQualVals = new float[n];
        float[] colorVals = new float[n], satVals = new float[n];
        float[] warmVals = new float[n], skyVals = new float[n];
        float[] compVals = new float[n];
        float[] clipAesVals = new float[n], tagVals = new float[n], faceVals = new float[n];

        for (int i = 0; i < n; i++) {
            PhotoScore s = scores.get(i);
            sharpVals[i] = s.sharpnessRaw;
            centerSharpVals[i] = s.centerSharpnessRaw;
            noiseVals[i] = s.noiseRaw;
            expVals[i] = s.exposureRaw;
            contrastVals[i] = s.contrastRaw;
            histQualVals[i] = s.exposureHistQuality;
            colorVals[i] = s.colorRichnessRaw;
            satVals[i] = s.saturationRaw;
            warmVals[i] = s.warmthRaw;
            skyVals[i] = s.skyPresenceRaw;
            compVals[i] = s.compositionRaw;
            clipAesVals[i] = s.clipAestheticRaw;
            tagVals[i] = s.tagBoostRaw;
            faceVals[i] = s.faceBonusRaw;
        }

        // Normalize
        float[] sharpN = minMaxNormalize(sharpVals);
        float[] centerSharpN = minMaxNormalize(centerSharpVals);
        float[] noiseN = minMaxNormalizeInverted(noiseVals);
        float[] expN = minMaxNormalize(expVals);
        float[] contrastN = minMaxNormalize(contrastVals);
        float[] histN = minMaxNormalize(histQualVals);
        float[] colorN = minMaxNormalize(colorVals);
        float[] satN = minMaxNormalize(satVals);
        float[] warmN = minMaxNormalize(warmVals);
        float[] skyN = minMaxNormalize(skyVals);
        float[] compN = minMaxNormalize(compVals);
        float[] clipN = minMaxNormalize(clipAesVals);
        float[] tagN = minMaxNormalize(tagVals);
        float[] faceN = minMaxNormalize(faceVals);

        for (int i = 0; i < n; i++) {
            PhotoScore s = scores.get(i);
            s.sharpnessNorm = sharpN[i];
            s.centerSharpnessNorm = centerSharpN[i];
            s.noiseNorm = noiseN[i];
            s.exposureNorm = expN[i];
            s.contrastNorm = contrastN[i];
            s.exposureHistNorm = histN[i];
            s.colorRichnessNorm = colorN[i];
            s.saturationNorm = satN[i];
            s.warmthNorm = warmN[i];
            s.skyPresenceNorm = skyN[i];
            s.compositionNorm = compN[i];
            s.clipAestheticNorm = clipN[i];
            s.tagBoostNorm = tagN[i];
            s.faceBonusNorm = faceN[i];
        }
    }

    // ══════════════════════════════════════════════════════════════
    //  Per-school sub-score computation
    // ══════════════════════════════════════════════════════════════

    private static void computeSchoolScores(PhotoScore s) {
        // School 1: Technical Quality
        // Center sharpness matters more than global (bokeh = sharp center, blurry edge)
        s.schoolTechnical = s.centerSharpnessNorm * 0.30f
                + s.sharpnessNorm * 0.15f
                + s.noiseNorm * 0.20f
                + s.exposureNorm * 0.15f
                + s.contrastNorm * 0.10f
                + s.exposureHistNorm * 0.10f;

        // School 2: Visual Appeal
        s.schoolVisualAppeal = s.colorRichnessNorm * 0.20f
                + s.saturationNorm * 0.20f
                + s.warmthNorm * 0.15f
                + s.skyPresenceNorm * 0.20f
                + s.compositionNorm * 0.25f;

        // School 3: Semantic Interest
        float clipWeight = (s.clipAestheticNorm > 0.01f) ? 0.40f : 0f;
        float tagWeight = (s.tagBoostNorm > 0.01f) ? 0.35f : 0f;
        float faceWeight = (s.faceBonusNorm > 0.01f) ? 0.25f : 0f;
        float semTotal = clipWeight + tagWeight + faceWeight;
        if (semTotal > 0.01f) {
            s.schoolSemantic = (clipWeight * s.clipAestheticNorm
                    + tagWeight * s.tagBoostNorm
                    + faceWeight * s.faceBonusNorm) / semTotal;
        } else {
            s.schoolSemantic = 0.5f; // neutral if no semantic data
        }

        // School 4: Context
        s.schoolContext = s.goldenHourBoost * 0.50f + s.resolutionBonus * 0.50f;
    }

    // ══════════════════════════════════════════════════════════════
    //  Normalization helpers
    // ══════════════════════════════════════════════════════════════

    private static float[] minMaxNormalize(float[] values) {
        float min = Float.MAX_VALUE, max = -Float.MAX_VALUE;
        for (float v : values) { min = Math.min(min, v); max = Math.max(max, v); }
        float range = max - min;
        float[] result = new float[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = (range > 1e-8f) ? (values[i] - min) / range : 0.5f;
        }
        return result;
    }

    private static float[] minMaxNormalizeInverted(float[] values) {
        float[] norm = minMaxNormalize(values);
        for (int i = 0; i < norm.length; i++) norm[i] = 1f - norm[i];
        return norm;
    }

    // ══════════════════════════════════════════════════════════════
    //  Golden Hour Detection
    // ══════════════════════════════════════════════════════════════

    private double[] computeGoldenHourWindow(List<Photo> photos) {
        Photo ref = null;
        for (Photo p : photos) {
            if (p.getLatitude() != null && p.getLongitude() != null && p.getTimestamp() != null) {
                ref = p; break;
            }
        }
        if (ref == null) {
            logger.info("[SCORING] No GPS data in cluster, skipping golden hour");
            return null;
        }
        double lat = ref.getLatitude(), lon = ref.getLongitude();
        int dayOfYear = ref.getTimestamp().getDayOfYear();
        double B = 2.0 * Math.PI * (dayOfYear - 1) / 365.0;
        double decl = 0.006918 - 0.399912 * Math.cos(B) + 0.070257 * Math.sin(B)
                - 0.006758 * Math.cos(2 * B) + 0.000907 * Math.sin(2 * B);
        double latRad = Math.toRadians(lat);
        double cosHa = -Math.tan(latRad) * Math.tan(decl);
        if (cosHa < -1 || cosHa > 1) return null;
        double haHours = Math.toDegrees(Math.acos(cosHa)) / 15.0;
        double eot = 229.18 * (0.000075 + 0.001868 * Math.cos(B) - 0.032077 * Math.sin(B)
                - 0.014615 * Math.cos(2 * B) - 0.04089 * Math.sin(2 * B));
        double solarNoonUTC = 12.0 - (lon / 15.0) - (eot / 60.0);
        double tzOffset = Math.round(lon / 15.0);
        double sunrise = solarNoonUTC - haHours + tzOffset;
        double sunset = solarNoonUTC + haHours + tzOffset;
        logger.info("[SCORING] Golden hour: sunrise={}-{}, sunset={}-{} (local, lat={}, day={})",
                String.format("%.1f", sunrise - 0.5), String.format("%.1f", sunrise + 0.75),
                String.format("%.1f", sunset - 0.75), String.format("%.1f", sunset + 0.5),
                String.format("%.1f", lat), dayOfYear);
        return new double[]{sunrise - 0.5, sunrise + 0.75, sunset - 0.75, sunset + 0.5};
    }

    private static boolean isGoldenHour(double hour, double[] w) {
        return (hour >= w[0] && hour <= w[1]) || (hour >= w[2] && hour <= w[3]);
    }

    // ══════════════════════════════════════════════════════════════
    //  Diverse top-N selection with fingerprint dedup
    // ══════════════════════════════════════════════════════════════

    private static final long MINI_CLUSTER_GAP_SECONDS = 5 * 60; // 5 minutes
    private static final int MAX_SINGLETON_PICKS = 5;
    private static final int MIN_DESIRED_PICKS = 5;

    /**
     * New best-picks selection:
     *  1. Group photos into mini-clusters by timestamp proximity (5-minute gap).
     *  2. From each mini-cluster (2+ photos), pick the highest-scoring photo.
     *  3. Collect singletons (no close neighbor) separately; take top 5 by score.
     *  4. Merge both lists, apply similarity dedup so no two visually-similar photos survive.
     *  Result: one representative from each "moment" + the best standalone shots.
     */
    public static List<PhotoScore> selectBestPicks(List<PhotoScore> scores, float simThreshold) {
        Logger log = LoggerFactory.getLogger(PhotoScoringService.class);
        if (scores == null || scores.isEmpty()) return new ArrayList<>();

        // ── Step 1: Sort by timestamp for mini-cluster grouping ──
        List<PhotoScore> withTime = new ArrayList<>();
        List<PhotoScore> noTime = new ArrayList<>();
        for (PhotoScore s : scores) {
            if (s.photo != null && s.photo.getTimestamp() != null) {
                withTime.add(s);
            } else {
                noTime.add(s);
            }
        }
        withTime.sort((a, b) -> a.photo.getTimestamp().compareTo(b.photo.getTimestamp()));

        // ── Step 2: Build mini-clusters using 5-minute gap ──
        List<List<PhotoScore>> miniClusters = new ArrayList<>();
        List<PhotoScore> current = new ArrayList<>();
        for (PhotoScore s : withTime) {
            if (current.isEmpty()) {
                current.add(s);
            } else {
                PhotoScore prev = current.get(current.size() - 1);
                long gap = Math.abs(java.time.Duration.between(
                        prev.photo.getTimestamp(), s.photo.getTimestamp()).getSeconds());
                if (gap <= MINI_CLUSTER_GAP_SECONDS) {
                    current.add(s);
                } else {
                    miniClusters.add(current);
                    current = new ArrayList<>();
                    current.add(s);
                }
            }
        }
        if (!current.isEmpty()) miniClusters.add(current);

        // ── Step 3: Pick best from each mini-cluster; separate singletons ──
        List<PhotoScore> clusterWinners = new ArrayList<>();
        List<PhotoScore> singletons = new ArrayList<>();

        for (List<PhotoScore> mc : miniClusters) {
            if (mc.size() == 1) {
                singletons.add(mc.get(0));
            } else {
                // Best photo from this mini-cluster (highest score)
                mc.sort((a, b) -> Float.compare(b.finalScore, a.finalScore));
                clusterWinners.add(mc.get(0));
                String winnerName = mc.get(0).imagePath != null ? Path.of(mc.get(0).imagePath).getFileName().toString() : "?";
                log.info("[PICKS] Mini-cluster ({} photos): winner {} (score={})",
                        mc.size(), winnerName, String.format("%.1f", mc.get(0).finalScore));
            }
        }

        // Photos without timestamps go into singletons pool
        singletons.addAll(noTime);

        // Sort singletons by score, take top MAX_SINGLETON_PICKS
        singletons.sort((a, b) -> Float.compare(b.finalScore, a.finalScore));
        List<PhotoScore> topSingletons = singletons.subList(0, Math.min(MAX_SINGLETON_PICKS, singletons.size()));

        log.info("[PICKS] {} mini-clusters (winners), {} singletons (top {})",
                clusterWinners.size(), topSingletons.size(), MAX_SINGLETON_PICKS);

        // ── Step 4: Mini-cluster winners are guaranteed (different moments) ──
        List<PhotoScore> selected = new ArrayList<>();
        for (PhotoScore winner : clusterWinners) {
            selected.add(winner);
            String name = winner.imagePath != null ? Path.of(winner.imagePath).getFileName().toString() : "?";
            log.info("[PICKS] SELECTED #{} (cluster winner): {} (score={} tech={} vis={} sem={} ctx={})",
                    selected.size(), name, String.format("%.1f", winner.finalScore),
                    String.format("%.2f", winner.schoolTechnical),
                    String.format("%.2f", winner.schoolVisualAppeal),
                    String.format("%.2f", winner.schoolSemantic),
                    String.format("%.2f", winner.schoolContext));
        }

        // ── Step 5: Add singletons with similarity dedup against existing picks ──
        int skipped = 0;
        for (PhotoScore singleton : topSingletons) {
            if (isTooSimilar(singleton, selected, simThreshold, log)) {
                skipped++;
            } else {
                selected.add(singleton);
                String name = singleton.imagePath != null ? Path.of(singleton.imagePath).getFileName().toString() : "?";
                log.info("[PICKS] SELECTED #{} (singleton): {} (score={} tech={} vis={} sem={} ctx={})",
                        selected.size(), name, String.format("%.1f", singleton.finalScore),
                        String.format("%.2f", singleton.schoolTechnical),
                        String.format("%.2f", singleton.schoolVisualAppeal),
                        String.format("%.2f", singleton.schoolSemantic),
                        String.format("%.2f", singleton.schoolContext));
            }
        }
        // ── Step 6: Fallback — if fewer than MIN_DESIRED_PICKS, pull more diverse photos from mini-clusters ──
        if (selected.size() < MIN_DESIRED_PICKS) {
            log.info("[PICKS] Only {} picks so far, need {}. Pulling additional diverse photos from mini-clusters...",
                    selected.size(), MIN_DESIRED_PICKS);

            // Collect all non-winner photos from mini-clusters, sorted by score descending
            List<PhotoScore> extras = new ArrayList<>();
            java.util.Set<String> alreadySelected = new java.util.HashSet<>();
            for (PhotoScore s : selected) {
                if (s.imagePath != null) alreadySelected.add(s.imagePath);
            }
            for (List<PhotoScore> mc : miniClusters) {
                for (PhotoScore s : mc) {
                    if (s.imagePath != null && !alreadySelected.contains(s.imagePath)) {
                        extras.add(s);
                    }
                }
            }
            extras.sort((a, b) -> Float.compare(b.finalScore, a.finalScore));

            int extraAdded = 0;
            for (PhotoScore extra : extras) {
                if (selected.size() >= MIN_DESIRED_PICKS) break;
                if (isTooSimilar(extra, selected, simThreshold, log)) {
                    continue;
                }
                selected.add(extra);
                extraAdded++;
                String name = extra.imagePath != null ? Path.of(extra.imagePath).getFileName().toString() : "?";
                log.info("[PICKS] SELECTED #{} (fillup): {} (score={} tech={} vis={} sem={} ctx={})",
                        selected.size(), name, String.format("%.1f", extra.finalScore),
                        String.format("%.2f", extra.schoolTechnical),
                        String.format("%.2f", extra.schoolVisualAppeal),
                        String.format("%.2f", extra.schoolSemantic),
                        String.format("%.2f", extra.schoolContext));
            }
            log.info("[PICKS] Fillup added {} extra diverse photos", extraAdded);
        }

        log.info("[PICKS] Final: {} best picks ({} cluster winners, {} singletons added, {} dedup-skipped)",
                selected.size(), clusterWinners.size(), selected.size() - clusterWinners.size() - skipped, skipped);
        return selected;
    }

    private static boolean isTooSimilar(PhotoScore candidate, List<PhotoScore> selected, float threshold, Logger log) {
        for (PhotoScore pick : selected) {
            float clipSim = (candidate.embedding != null && pick.embedding != null)
                    ? cosineSimilarity(candidate.embedding, pick.embedding) : 0f;
            float fpSim = (candidate.fingerprint != null && pick.fingerprint != null)
                    ? cosineSimilarity(candidate.fingerprint, pick.fingerprint) : 0f;
            float sim = Math.max(clipSim, fpSim);

            if (sim > threshold) {
                String candName = candidate.imagePath != null ? Path.of(candidate.imagePath).getFileName().toString() : "?";
                String pickName = pick.imagePath != null ? Path.of(pick.imagePath).getFileName().toString() : "?";
                log.debug("[PICKS] DEDUP-SKIP: {} (score={}) sim={} vs '{}'",
                        candName, String.format("%.1f", candidate.finalScore),
                        String.format("%.3f", sim), pickName);
                return true;
            }
        }
        return false;
    }

    // ══════════════════════════════════════════════════════════════
    //  Utilities
    // ══════════════════════════════════════════════════════════════

    private BufferedImage loadImageForScoring(String path) {
        if (path == null || path.isBlank()) return null;
        try {
            if (thumbnailDir != null) {
                String fileName = Path.of(path).getFileName().toString();
                int dot = fileName.lastIndexOf('.');
                String baseName = dot > 0 ? fileName.substring(0, dot) : fileName;
                Path thumbPath = thumbnailDir.resolve(baseName + ".jpg");
                if (java.nio.file.Files.exists(thumbPath)) {
                    BufferedImage thumb = javax.imageio.ImageIO.read(thumbPath.toFile());
                    if (thumb != null && Math.max(thumb.getWidth(), thumb.getHeight()) >= 150) {
                        return thumb;
                    }
                }
            }
            return ImageUtils.loadThumbnail(Path.of(path), SCORING_SIZE);
        } catch (Exception e) {
            return null;
        }
    }

    private static float[] computeColorFingerprint(BufferedImage img, int w, int h) {
        int bins = 16;
        float[] hist = new float[bins * 3];
        int step = Math.max(1, (w * h) / 10000);
        int count = 0;
        for (int y = 0; y < h; y += step) {
            for (int x = 0; x < w; x += step) {
                int rgb = img.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
                hist[r * bins / 256]++;
                hist[bins + g * bins / 256]++;
                hist[2 * bins + b * bins / 256]++;
                count++;
            }
        }
        if (count > 0) {
            float norm = 0f;
            for (float v : hist) norm += v * v;
            norm = (float) Math.sqrt(norm);
            if (norm > 0) for (int i = 0; i < hist.length; i++) hist[i] /= norm;
        }
        return hist;
    }

    public static float cosineSimilarity(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return 0f;
        float dot = 0f, normA = 0f, normB = 0f;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        float denom = (float)(Math.sqrt(normA) * Math.sqrt(normB));
        return denom > 0 ? dot / denom : 0f;
    }

    private void reportProgress(int current, int total) {
        if (progressCallback != null) progressCallback.accept(current, total);
    }
}
