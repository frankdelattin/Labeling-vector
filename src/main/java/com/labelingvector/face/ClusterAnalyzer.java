package com.labelingvector.face;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.sql.*;
import java.util.*;

/**
 * One-shot diagnostic tool to analyze cluster quality:
 *   - Average face bounding-box size per cluster
 *   - Cross-cluster cosine similarity (max pair) to find merge candidates
 */
public class ClusterAnalyzer {

    public static void main(String[] args) throws Exception {
        String dbPath = "C:\\Users\\frank\\.labeling-vector\\face-data\\Testset_Rob_faces.db";
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
            conn.setAutoCommit(false);

            // 1. Load all clusters with face count
            System.out.println("=== CLUSTER SIZE ANALYSIS ===");
            Map<Integer, List<float[]>> clusterEmbeddings = new LinkedHashMap<>();
            Map<Integer, List<int[]>> clusterBboxes = new LinkedHashMap<>();

            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(
                     "SELECT fi.cluster_id, fi.bbox_x1, fi.bbox_y1, fi.bbox_x2, fi.bbox_y2, fi.embedding " +
                     "FROM face_images fi " +
                     "JOIN face_clusters fc ON fi.cluster_id = fc.cluster_id " +
                     "WHERE fi.cluster_id >= 0 AND fc.face_count >= 10 " +
                     "ORDER BY fi.cluster_id")) {
                while (rs.next()) {
                    int cid = rs.getInt("cluster_id");
                    int x1 = rs.getInt("bbox_x1");
                    int y1 = rs.getInt("bbox_y1");
                    int x2 = rs.getInt("bbox_x2");
                    int y2 = rs.getInt("bbox_y2");
                    byte[] embBytes = rs.getBytes("embedding");

                    clusterBboxes.computeIfAbsent(cid, k -> new ArrayList<>()).add(new int[]{x2 - x1, y2 - y1});

                    if (embBytes != null) {
                        float[] emb = bytesToFloats(embBytes);
                        clusterEmbeddings.computeIfAbsent(cid, k -> new ArrayList<>()).add(emb);
                    }
                }
            }

            // Print per-cluster stats
            List<Integer> clusterIds = new ArrayList<>(clusterBboxes.keySet());
            Collections.sort(clusterIds);

            for (int cid : clusterIds) {
                List<int[]> bboxes = clusterBboxes.get(cid);
                double avgW = bboxes.stream().mapToInt(b -> b[0]).average().orElse(0);
                double avgH = bboxes.stream().mapToInt(b -> b[1]).average().orElse(0);
                double minW = bboxes.stream().mapToInt(b -> b[0]).min().orElse(0);
                double maxW = bboxes.stream().mapToInt(b -> b[0]).max().orElse(0);
                int count = bboxes.size();

                // Get person name
                String name = "?";
                try (PreparedStatement ps = conn.prepareStatement("SELECT person_name FROM face_clusters WHERE cluster_id = ?")) {
                    ps.setInt(1, cid);
                    ResultSet rs2 = ps.executeQuery();
                    if (rs2.next() && rs2.getString(1) != null) name = rs2.getString(1);
                }

                System.out.printf("Cluster %2d (%s): %d faces, avg=%.0fx%.0f, min_w=%.0f, max_w=%.0f%n",
                        cid, name, count, avgW, avgH, minW, maxW);
            }

            // 2. Cross-cluster similarity analysis
            System.out.println("\n=== CROSS-CLUSTER MAX COSINE SIMILARITY ===");
            System.out.println("(higher = more similar, potential merge candidates)\n");

            // Compute centroid for each cluster
            Map<Integer, float[]> centroids = new HashMap<>();
            for (int cid : clusterIds) {
                List<float[]> embs = clusterEmbeddings.getOrDefault(cid, Collections.emptyList());
                if (embs.isEmpty()) continue;
                float[] centroid = new float[embs.get(0).length];
                for (float[] e : embs) {
                    for (int i = 0; i < centroid.length; i++) centroid[i] += e[i];
                }
                float norm = 0;
                for (float v : centroid) norm += v * v;
                norm = (float) Math.sqrt(norm);
                if (norm > 0) for (int i = 0; i < centroid.length; i++) centroid[i] /= norm;
                centroids.put(cid, centroid);
            }

            // For each pair: compute max face-to-face cosine similarity (sample up to 20 faces per cluster)
            System.out.println("Pair            | Centroid-Sim | Max-Face-Sim | Avg-Top5-Sim");
            System.out.println("----------------|-------------|-------------|-------------");

            double[][] pairSims = new double[clusterIds.size()][clusterIds.size()];
            double[][] pairMaxFace = new double[clusterIds.size()][clusterIds.size()];
            double[][] pairAvgTop5 = new double[clusterIds.size()][clusterIds.size()];

            for (int i = 0; i < clusterIds.size(); i++) {
                for (int j = i + 1; j < clusterIds.size(); j++) {
                    int cidA = clusterIds.get(i);
                    int cidB = clusterIds.get(j);

                    float[] cA = centroids.get(cidA);
                    float[] cB = centroids.get(cidB);
                    double centroidSim = (cA != null && cB != null) ? cosine(cA, cB) : 0;
                    pairSims[i][j] = centroidSim;

                    // Max face-to-face similarity (sample)
                    List<float[]> embsA = clusterEmbeddings.getOrDefault(cidA, Collections.emptyList());
                    List<float[]> embsB = clusterEmbeddings.getOrDefault(cidB, Collections.emptyList());
                    List<float[]> sampleA = sample(embsA, 20);
                    List<float[]> sampleB = sample(embsB, 20);

                    List<Double> allSims = new ArrayList<>();
                    for (float[] a : sampleA) {
                        for (float[] b : sampleB) {
                            allSims.add(cosine(a, b));
                        }
                    }
                    allSims.sort(Collections.reverseOrder());

                    double maxFace = allSims.isEmpty() ? 0 : allSims.get(0);
                    double avgTop5 = allSims.stream().limit(5).mapToDouble(d -> d).average().orElse(0);
                    pairMaxFace[i][j] = maxFace;
                    pairAvgTop5[i][j] = avgTop5;
                }
            }

            // Print pairs sorted by max face sim (descending) — top 30
            List<int[]> pairs = new ArrayList<>();
            for (int i = 0; i < clusterIds.size(); i++)
                for (int j = i + 1; j < clusterIds.size(); j++)
                    pairs.add(new int[]{i, j});

            pairs.sort((a, b) -> Double.compare(pairMaxFace[b[0]][b[1]], pairMaxFace[a[0]][a[1]]));

            for (int p = 0; p < Math.min(30, pairs.size()); p++) {
                int i = pairs.get(p)[0], j = pairs.get(p)[1];
                int cidA = clusterIds.get(i), cidB = clusterIds.get(j);
                System.out.printf("C%2d vs C%2d      | %11.4f | %11.4f | %11.4f%n",
                        cidA, cidB, pairSims[i][j], pairMaxFace[i][j], pairAvgTop5[i][j]);
            }

            // Highlight the known merge pairs
            System.out.println("\n=== KNOWN SAME-PERSON PAIRS (from user) ===");
            int[][] knownPairs = {{12, 3}, {14, 6}, {15, 8}, {17, 2}};
            for (int[] kp : knownPairs) {
                int idxA = clusterIds.indexOf(kp[0]);
                int idxB = clusterIds.indexOf(kp[1]);
                if (idxA >= 0 && idxB >= 0) {
                    int i = Math.min(idxA, idxB), j = Math.max(idxA, idxB);
                    System.out.printf("C%2d vs C%2d: centroid=%.4f, maxFace=%.4f, avgTop5=%.4f%n",
                            kp[0], kp[1], pairSims[i][j], pairMaxFace[i][j], pairAvgTop5[i][j]);
                } else {
                    System.out.printf("C%2d vs C%2d: cluster not found in filtered set%n", kp[0], kp[1]);
                }
            }
        }
    }

    private static double cosine(float[] a, float[] b) {
        double dot = 0, normA = 0, normB = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB) + 1e-10);
    }

    private static float[] bytesToFloats(byte[] bytes) {
        FloatBuffer fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        float[] result = new float[fb.remaining()];
        fb.get(result);
        return result;
    }

    private static <T> List<T> sample(List<T> list, int n) {
        if (list.size() <= n) return list;
        List<T> copy = new ArrayList<>(list);
        Collections.shuffle(copy, new Random(42));
        return copy.subList(0, n);
    }
}
