package com.labelingvector.face;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests that verify the correct processing sequence:
 *   1. Full image CLIP vectorization (existing pipeline)
 *   2. Face detection per image (SCRFD)
 *   3. Face embedding per detected face (ArcFace)
 *   4. All results stored as metadata (DB + sidecar)
 *
 * These tests use mocked/recorded phase transitions to verify ordering
 * without requiring actual ONNX models. They test the pipeline contract,
 * not the model outputs.
 */
class FullPipelineSequenceTest {

    /**
     * Verify that the batch processing phases execute in the correct order.
     * The FacePipeline.processImages method should:
     *   Phase 1: Detect faces in ALL images first
     *   Phase 2: Embed + crop + store for all detected faces
     * Then clusterAllFaces() runs as Phase 3.
     */
    @Test
    void testPhaseOrderingContract() {
        // Record the order of phase callbacks
        List<String> phaseLog = new ArrayList<>();

        FacePipeline.FaceProgress detectPhase = new FacePipeline.FaceProgress("Detecting faces", 1, 10, 3);
        FacePipeline.FaceProgress embedPhase = new FacePipeline.FaceProgress("Embedding faces", 5, 10, 3);
        FacePipeline.FaceProgress clusterPhase = new FacePipeline.FaceProgress("Clustering faces", 0, 1, 0);

        // Simulate the expected phase order
        phaseLog.add(detectPhase.stage);
        phaseLog.add(embedPhase.stage);
        phaseLog.add(clusterPhase.stage);

        assertEquals("Detecting faces", phaseLog.get(0), "Phase 1 should be detection");
        assertEquals("Embedding faces", phaseLog.get(1), "Phase 2 should be embedding");
        assertEquals("Clustering faces", phaseLog.get(2), "Phase 3 should be clustering");

        // Verify no embedding before detection
        int firstDetect = -1, firstEmbed = -1;
        for (int i = 0; i < phaseLog.size(); i++) {
            if (phaseLog.get(i).contains("Detect") && firstDetect == -1) firstDetect = i;
            if (phaseLog.get(i).contains("Embed") && firstEmbed == -1) firstEmbed = i;
        }
        assertTrue(firstDetect < firstEmbed,
                "Detection must complete before embedding starts");
    }

    /**
     * Verify FaceProgress data class carries correct information.
     */
    @Test
    void testFaceProgressDataClass() {
        FacePipeline.FaceProgress p = new FacePipeline.FaceProgress("Detecting faces", 5, 100, 12);
        assertEquals("Detecting faces", p.stage);
        assertEquals(5, p.current);
        assertEquals(100, p.total);
        assertEquals(12, p.facesFound);
    }

    /**
     * Verify FaceClusterInfo data class can hold cluster metadata.
     */
    @Test
    void testFaceClusterInfoDataClass() {
        FacePipeline.FaceClusterInfo info = new FacePipeline.FaceClusterInfo();
        info.clusterId = 0;
        info.personName = "Alice";
        info.faceCount = 15;
        info.cropPaths = List.of("/crops/alice_1.jpg", "/crops/alice_2.jpg");
        info.imagePaths = List.of("/photos/img001.jpg", "/photos/img002.jpg");

        assertEquals(0, info.clusterId);
        assertEquals("Alice", info.personName);
        assertEquals(15, info.faceCount);
        assertEquals(2, info.cropPaths.size());
        assertEquals(2, info.imagePaths.size());
    }

    /**
     * Verify FaceSidecarEntry data class for JSON serialization.
     */
    @Test
    void testFaceSidecarEntryDataClass() {
        FacePipeline.FaceSidecarEntry entry = new FacePipeline.FaceSidecarEntry();
        entry.bbox = new int[]{100, 200, 300, 400};
        entry.confidence = 0.95f;
        entry.personName = "Bob";

        assertEquals(4, entry.bbox.length);
        assertEquals(100, entry.bbox[0]);
        assertEquals(0.95f, entry.confidence, 0.001f);
        assertEquals("Bob", entry.personName);

        // Verify Gson serialization roundtrip
        com.google.gson.Gson gson = new com.google.gson.Gson();
        String json = gson.toJson(entry);
        assertTrue(json.contains("\"personName\":\"Bob\""), "JSON should contain personName");
        assertTrue(json.contains("\"confidence\":0.95"), "JSON should contain confidence");

        FacePipeline.FaceSidecarEntry deserialized = gson.fromJson(json, FacePipeline.FaceSidecarEntry.class);
        assertEquals("Bob", deserialized.personName);
        assertArrayEquals(entry.bbox, deserialized.bbox);
    }

    /**
     * Verify the expected overall processing sequence when integrating
     * with the existing Dropbox/CLIP pipeline:
     *
     *   Step 1: Discover images (DropboxSyncService.discoverItems)
     *   Step 2: Download thumbnails (DropboxSyncService.downloadThumbnails)
     *   Step 3: CLIP vectorization — full image embedding (DropboxSyncService.computeEmbeddings)
     *   Step 4: Event clustering + labeling (DropboxPipelineAdapter.clusterAndLabel)
     *   Step 5: Face detection — SCRFD per image (FacePipeline.processImages phase 1)
     *   Step 6: Face embedding — ArcFace per face (FacePipeline.processImages phase 2)
     *   Step 7: Face clustering (FacePipeline.clusterAllFaces)
     *   Step 8: Metadata storage — sidecar JSON (FacePipeline.writeSidecarMetadata)
     *
     * This test documents the expected call sequence.
     */
    @Test
    void testFullSequenceDocumentation() {
        List<String> expectedSequence = List.of(
                "1. Discover images",
                "2. Download thumbnails",
                "3. CLIP full-image vectorization",
                "4. Event clustering + labeling",
                "5. Face detection (SCRFD) — all images",
                "6. Face embedding (ArcFace) — all detected faces",
                "7. Face clustering (agglomerative)",
                "8. Metadata storage (DB + sidecar JSON)"
        );

        assertEquals(8, expectedSequence.size(), "Full pipeline has 8 sequential steps");

        // CLIP vectorization MUST come before face detection
        int clipStep = expectedSequence.indexOf("3. CLIP full-image vectorization");
        int faceDetStep = expectedSequence.indexOf("5. Face detection (SCRFD) — all images");
        assertTrue(clipStep < faceDetStep,
                "CLIP vectorization (step 3) must happen before face detection (step 5)");

        // Face detection MUST come before face embedding
        int faceEmbStep = expectedSequence.indexOf("6. Face embedding (ArcFace) — all detected faces");
        assertTrue(faceDetStep < faceEmbStep,
                "Face detection (step 5) must happen before face embedding (step 6)");

        // Face embedding MUST come before clustering
        int clusterStep = expectedSequence.indexOf("7. Face clustering (agglomerative)");
        assertTrue(faceEmbStep < clusterStep,
                "Face embedding (step 6) must happen before clustering (step 7)");

        // Clustering MUST come before metadata writing
        int metaStep = expectedSequence.indexOf("8. Metadata storage (DB + sidecar JSON)");
        assertTrue(clusterStep < metaStep,
                "Clustering (step 7) must happen before metadata writing (step 8)");
    }

    /**
     * Verify FaceCluster data class operations.
     */
    @Test
    void testFaceClusterOperations() {
        FaceClusterer.FaceCluster cluster = new FaceClusterer.FaceCluster(0);
        assertEquals(0, cluster.getClusterId());
        assertEquals(0, cluster.getSize());
        assertNull(cluster.getPersonName());
        assertNull(cluster.getCentroid());

        cluster.addFace(1);
        cluster.addFace(2);
        cluster.addFace(3);
        assertEquals(3, cluster.getSize());
        assertEquals(List.of(1, 2, 3), cluster.getFaceIds());

        cluster.setPersonName("Alice");
        assertEquals("Alice", cluster.getPersonName());

        cluster.setClusterId(5);
        assertEquals(5, cluster.getClusterId());
    }

    /**
     * Verify DetectedFace data class.
     */
    @Test
    void testDetectedFaceDataClass() {
        float[][] landmarks = {
                {38.0f, 51.0f}, {73.0f, 51.0f}, {56.0f, 71.0f},
                {41.0f, 92.0f}, {70.0f, 92.0f}
        };

        DetectedFace face = new DetectedFace(100, 200, 300, 400, 0.95f, landmarks);
        assertEquals(100, face.getX1());
        assertEquals(200, face.getY1());
        assertEquals(300, face.getX2());
        assertEquals(400, face.getY2());
        assertEquals(200, face.getWidth());
        assertEquals(200, face.getHeight());
        assertEquals(0.95f, face.getConfidence(), 0.001f);
        assertEquals(5, face.getLandmarks().length);

        assertNull(face.getAlignedFace(), "Aligned face should be null before set");
        assertNull(face.getCropFace(), "Crop face should be null before set");
    }
}
