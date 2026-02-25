package com.labelingvector.face;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * Agglomerative face clustering using cosine distance on face embeddings.
 * Pure Java implementation — no scikit-learn dependency.
 *
 * Ported from FaceCluster Python FaceClusterer.
 */
public class FaceClusterer {

    private static final Logger logger = LoggerFactory.getLogger(FaceClusterer.class);

    private static final float DEFAULT_DISTANCE_THRESHOLD = 0.35f;
    private static final float MERGE_THRESHOLD = 0.40f;
    private static final int MERGE_SAMPLE_SIZE = 8;
    private static final float MERGE_MIN_AGREEMENT = 0.50f;

    // Pass 2: centroid + best-face merge thresholds (cosine similarity, higher = more similar)
    private static final float CENTROID_MERGE_MIN_SIM = 0.75f;
    private static final float FACE_MERGE_MIN_SIM = 0.65f;

    /**
     * A cluster of face IDs representing one person.
     */
    public static class FaceCluster {
        private int clusterId;
        private final List<Integer> faceIds = new ArrayList<>();
        private String personName;
        private float[] centroid;

        public FaceCluster(int clusterId) {
            this.clusterId = clusterId;
        }

        public int getClusterId() { return clusterId; }
        public void setClusterId(int id) { this.clusterId = id; }
        public List<Integer> getFaceIds() { return faceIds; }
        public int getSize() { return faceIds.size(); }
        public String getPersonName() { return personName; }
        public void setPersonName(String name) { this.personName = name; }
        public float[] getCentroid() { return centroid; }
        public void setCentroid(float[] centroid) { this.centroid = centroid; }

        public void addFace(int faceId) { faceIds.add(faceId); }

        public void computeCentroid(Map<Integer, float[]> embeddings) {
            if (faceIds.isEmpty()) return;
            int dim = 0;
            List<float[]> valid = new ArrayList<>();
            for (int fid : faceIds) {
                float[] emb = embeddings.get(fid);
                if (emb != null) {
                    valid.add(emb);
                    dim = emb.length;
                }
            }
            if (valid.isEmpty()) return;

            float[] c = new float[dim];
            for (float[] emb : valid) {
                for (int i = 0; i < dim; i++) c[i] += emb[i];
            }
            float norm = 0;
            for (int i = 0; i < dim; i++) {
                c[i] /= valid.size();
                norm += c[i] * c[i];
            }
            norm = (float) Math.sqrt(norm);
            if (norm > 0) {
                for (int i = 0; i < dim; i++) c[i] /= norm;
            }
            this.centroid = c;
        }
    }

    /**
     * Cluster face embeddings into person groups.
     *
     * @param faceIds     list of face database IDs
     * @param embeddings  corresponding 512-dim embedding vectors
     * @return list of clusters sorted by size (largest first)
     */
    public List<FaceCluster> cluster(List<Integer> faceIds, List<float[]> embeddings) {
        if (faceIds.size() != embeddings.size()) {
            throw new IllegalArgumentException("faceIds and embeddings must have same length");
        }
        if (faceIds.size() < 2) {
            logger.warn("[FACE-CLU] Not enough faces to cluster ({})", faceIds.size());
            if (!faceIds.isEmpty()) {
                FaceCluster single = new FaceCluster(0);
                single.addFace(faceIds.get(0));
                return List.of(single);
            }
            return Collections.emptyList();
        }

        int n = faceIds.size();
        logger.info("[FACE-CLU] Clustering {} faces", n);

        // Compute cosine distance matrix
        float[][] distMatrix = computeDistanceMatrix(embeddings);

        // Compute adaptive threshold
        float threshold = computeThreshold(distMatrix);
        logger.info("[FACE-CLU] Using distance threshold: {}", String.format("%.3f", threshold));

        // Agglomerative clustering (average linkage)
        int[] labels = agglomerativeClustering(distMatrix, threshold);

        // Build cluster objects
        Map<Integer, float[]> embMap = new HashMap<>();
        for (int i = 0; i < faceIds.size(); i++) {
            embMap.put(faceIds.get(i), embeddings.get(i));
        }

        List<FaceCluster> clusters = buildClusters(faceIds, labels, embMap);

        // Post-clustering merge pass
        clusters = mergeSimilarClusters(clusters, embMap);

        // Sort by size (largest first), reassign IDs — but preserve noise cluster at -1
        List<FaceCluster> real = new ArrayList<>();
        List<FaceCluster> noise = new ArrayList<>();
        for (FaceCluster c : clusters) {
            if (c.getClusterId() == -1) noise.add(c);
            else real.add(c);
        }
        real.sort((a, b) -> Integer.compare(b.getSize(), a.getSize()));
        for (int i = 0; i < real.size(); i++) {
            real.get(i).setClusterId(i);
        }
        clusters = new ArrayList<>(real);
        clusters.addAll(noise);

        logger.info("[FACE-CLU] Clustering complete: {} clusters from {} faces", clusters.size(), n);
        return clusters;
    }

    /**
     * Compute NxN cosine distance matrix.
     */
    private float[][] computeDistanceMatrix(List<float[]> embeddings) {
        int n = embeddings.size();
        float[][] dist = new float[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                float d = FaceEmbedder.cosineDistance(embeddings.get(i), embeddings.get(j));
                dist[i][j] = d;
                dist[j][i] = d;
            }
        }
        return dist;
    }

    /**
     * Compute adaptive threshold using 25th percentile of pairwise distances.
     */
    private float computeThreshold(float[][] distMatrix) {
        int n = distMatrix.length;
        List<Float> upperTriangle = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                upperTriangle.add(distMatrix[i][j]);
            }
        }
        Collections.sort(upperTriangle);

        float min = upperTriangle.get(0);
        float max = upperTriangle.get(upperTriangle.size() - 1);
        float mean = 0;
        for (float v : upperTriangle) mean += v;
        mean /= upperTriangle.size();

        int p25Idx = (int) (upperTriangle.size() * 0.25);
        float p25 = upperTriangle.get(p25Idx);

        logger.info("[FACE-CLU] Distance stats: min={}, max={}, mean={}, p25={}",
                String.format("%.3f", min), String.format("%.3f", max),
                String.format("%.3f", mean), String.format("%.3f", p25));

        // Clamp to [0.20, 0.35] range — tighter to avoid mixing people
        return Math.max(0.20f, Math.min(0.35f, p25));
    }

    /**
     * Simple agglomerative clustering with average linkage on precomputed distance matrix.
     * Returns an array of cluster labels (0-based). Noise points get label -1.
     */
    private int[] agglomerativeClustering(float[][] distMatrix, float threshold) {
        int n = distMatrix.length;
        // Each point starts in its own cluster
        int[] labels = new int[n];
        for (int i = 0; i < n; i++) labels[i] = i;

        // Track cluster memberships
        Map<Integer, List<Integer>> clusterMembers = new HashMap<>();
        for (int i = 0; i < n; i++) {
            List<Integer> members = new ArrayList<>();
            members.add(i);
            clusterMembers.put(i, members);
        }

        // Iteratively merge closest clusters
        while (true) {
            float bestDist = Float.MAX_VALUE;
            int bestA = -1, bestB = -1;

            List<Integer> activeLabels = new ArrayList<>(clusterMembers.keySet());
            for (int ii = 0; ii < activeLabels.size(); ii++) {
                for (int jj = ii + 1; jj < activeLabels.size(); jj++) {
                    int la = activeLabels.get(ii);
                    int lb = activeLabels.get(jj);

                    // Average linkage distance
                    float avgDist = averageLinkage(clusterMembers.get(la), clusterMembers.get(lb), distMatrix);
                    if (avgDist < bestDist) {
                        bestDist = avgDist;
                        bestA = la;
                        bestB = lb;
                    }
                }
            }

            if (bestDist > threshold || bestA == -1) break;

            // Merge bestB into bestA
            List<Integer> membersA = clusterMembers.get(bestA);
            List<Integer> membersB = clusterMembers.remove(bestB);
            membersA.addAll(membersB);
            for (int idx : membersB) labels[idx] = bestA;
        }

        // Relabel clusters to consecutive integers, singletons become noise (-1)
        Map<Integer, Integer> labelMap = new HashMap<>();
        int nextLabel = 0;
        for (int i = 0; i < n; i++) {
            int cl = labels[i];
            List<Integer> members = clusterMembers.get(cl);
            if (members != null && members.size() < 2) {
                labels[i] = -1; // Noise: singleton
            } else if (!labelMap.containsKey(cl)) {
                labelMap.put(cl, nextLabel++);
            }
        }
        for (int i = 0; i < n; i++) {
            if (labels[i] != -1) {
                labels[i] = labelMap.getOrDefault(labels[i], -1);
            }
        }

        int numClusters = labelMap.size();
        int noiseCount = 0;
        for (int l : labels) if (l == -1) noiseCount++;
        logger.info("[FACE-CLU] Agglomerative: {} clusters, {} noise points", numClusters, noiseCount);

        return labels;
    }

    private float averageLinkage(List<Integer> a, List<Integer> b, float[][] dist) {
        float sum = 0;
        int count = 0;
        for (int i : a) {
            for (int j : b) {
                sum += dist[i][j];
                count++;
            }
        }
        return count > 0 ? sum / count : Float.MAX_VALUE;
    }

    private List<FaceCluster> buildClusters(List<Integer> faceIds, int[] labels, Map<Integer, float[]> embMap) {
        Map<Integer, FaceCluster> clusterMap = new LinkedHashMap<>();
        FaceCluster noiseCluster = new FaceCluster(-1);
        noiseCluster.setPersonName("Unknown");

        for (int i = 0; i < faceIds.size(); i++) {
            int label = labels[i];
            if (label == -1) {
                noiseCluster.addFace(faceIds.get(i));
            } else {
                clusterMap.computeIfAbsent(label, FaceCluster::new).addFace(faceIds.get(i));
            }
        }

        List<FaceCluster> clusters = new ArrayList<>(clusterMap.values());
        for (FaceCluster c : clusters) c.computeCentroid(embMap);

        if (noiseCluster.getSize() > 0) {
            noiseCluster.computeCentroid(embMap);
            clusters.add(noiseCluster);
        }
        return clusters;
    }

    /**
     * Post-clustering merge: two passes.
     *   Pass 1: Sample-based agreement (existing logic).
     *   Pass 2: Centroid + best-face similarity for split clusters of the same person.
     */
    private List<FaceCluster> mergeSimilarClusters(List<FaceCluster> clusters, Map<Integer, float[]> embMap) {
        List<FaceCluster> valid = new ArrayList<>();
        List<FaceCluster> noise = new ArrayList<>();
        for (FaceCluster c : clusters) {
            if (c.getClusterId() == -1 || c.getCentroid() == null) noise.add(c);
            else valid.add(c);
        }

        if (valid.size() < 2) {
            List<FaceCluster> all = new ArrayList<>(valid);
            all.addAll(noise);
            return all;
        }

        // --- Pass 1: sample-based agreement merge ---
        Random rng = new Random(42);
        boolean merged = true;
        int mergeCount = 0;

        while (merged) {
            merged = false;
            float bestScore = 0;
            int bestI = -1, bestJ = -1;

            for (int i = 0; i < valid.size(); i++) {
                for (int j = i + 1; j < valid.size(); j++) {
                    FaceCluster c1 = valid.get(i), c2 = valid.get(j);

                    List<Integer> sample1 = sample(c1.getFaceIds(), MERGE_SAMPLE_SIZE, rng);
                    List<Integer> sample2 = sample(c2.getFaceIds(), MERGE_SAMPLE_SIZE, rng);

                    int similarPairs = 0, totalPairs = 0;
                    for (int fi : sample1) {
                        float[] e1 = embMap.get(fi);
                        if (e1 == null) continue;
                        for (int fj : sample2) {
                            float[] e2 = embMap.get(fj);
                            if (e2 == null) continue;
                            float dist = FaceEmbedder.cosineDistance(e1, e2);
                            if (dist < MERGE_THRESHOLD) similarPairs++;
                            totalPairs++;
                        }
                    }

                    if (totalPairs == 0) continue;
                    float agreement = (float) similarPairs / totalPairs;
                    if (agreement >= MERGE_MIN_AGREEMENT && agreement > bestScore) {
                        bestScore = agreement;
                        bestI = i;
                        bestJ = j;
                    }
                }
            }

            if (bestI >= 0) {
                FaceCluster c1 = valid.get(bestI), c2 = valid.get(bestJ);
                logger.info("[FACE-CLU] Pass1 merge: C{} ({}) + C{} ({}), agreement={}",
                        c1.getClusterId(), c1.getSize(), c2.getClusterId(), c2.getSize(),
                        String.format("%.1f%%", bestScore * 100));

                c1.getFaceIds().addAll(c2.getFaceIds());
                c1.computeCentroid(embMap);
                valid.remove(bestJ);
                merged = true;
                mergeCount++;
            }
        }

        // --- Pass 2: centroid + best-face similarity merge ---
        // Catches same-person splits that pass 1 misses (e.g. different lighting/angles)
        merged = true;
        while (merged) {
            merged = false;
            float bestCentroidSim = 0;
            int bestI = -1, bestJ = -1;

            for (int i = 0; i < valid.size(); i++) {
                for (int j = i + 1; j < valid.size(); j++) {
                    FaceCluster c1 = valid.get(i), c2 = valid.get(j);
                    if (c1.getCentroid() == null || c2.getCentroid() == null) continue;

                    float centroidSim = 1.0f - FaceEmbedder.cosineDistance(c1.getCentroid(), c2.getCentroid());
                    if (centroidSim < CENTROID_MERGE_MIN_SIM) continue;

                    // Check best face-to-face similarity (sample up to 20 per cluster)
                    List<Integer> s1 = sample(c1.getFaceIds(), 20, rng);
                    List<Integer> s2 = sample(c2.getFaceIds(), 20, rng);
                    float bestFaceSim = 0;
                    for (int fi : s1) {
                        float[] e1 = embMap.get(fi);
                        if (e1 == null) continue;
                        for (int fj : s2) {
                            float[] e2 = embMap.get(fj);
                            if (e2 == null) continue;
                            float sim = 1.0f - FaceEmbedder.cosineDistance(e1, e2);
                            if (sim > bestFaceSim) bestFaceSim = sim;
                        }
                    }

                    if (bestFaceSim < FACE_MERGE_MIN_SIM) continue;

                    // Both thresholds met — pick best centroid similarity
                    if (centroidSim > bestCentroidSim) {
                        bestCentroidSim = centroidSim;
                        bestI = i;
                        bestJ = j;
                    }
                }
            }

            if (bestI >= 0) {
                FaceCluster c1 = valid.get(bestI), c2 = valid.get(bestJ);
                logger.info("[FACE-CLU] Pass2 merge: C{} ({}) + C{} ({}), centroidSim={}, bestFaceSim meets threshold",
                        c1.getClusterId(), c1.getSize(), c2.getClusterId(), c2.getSize(),
                        String.format("%.3f", bestCentroidSim));

                c1.getFaceIds().addAll(c2.getFaceIds());
                c1.computeCentroid(embMap);
                valid.remove(bestJ);
                merged = true;
                mergeCount++;
            }
        }

        if (mergeCount > 0) {
            logger.info("[FACE-CLU] Post-merge total: combined {} cluster pairs", mergeCount);
        }

        List<FaceCluster> result = new ArrayList<>(valid);
        result.addAll(noise);
        return result;
    }

    private static <T> List<T> sample(List<T> list, int n, Random rng) {
        if (list.size() <= n) return new ArrayList<>(list);
        List<T> copy = new ArrayList<>(list);
        Collections.shuffle(copy, rng);
        return copy.subList(0, n);
    }
}
