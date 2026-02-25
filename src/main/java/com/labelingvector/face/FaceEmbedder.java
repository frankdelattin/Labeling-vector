package com.labelingvector.face;

import ai.onnxruntime.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.image.BufferedImage;
import java.nio.FloatBuffer;
import java.nio.file.Path;
import java.util.*;

/**
 * ArcFace R50 face embedding extractor using ONNX Runtime.
 * Takes aligned 112x112 face images and produces 512-dim L2-normalized vectors.
 *
 * Ported from FaceCluster Python EmbeddingModel.
 */
public class FaceEmbedder implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(FaceEmbedder.class);

    private static final int FACE_SIZE = 112;
    private static final int EMBEDDING_DIM = 512;

    private final Path modelPath;
    private OrtEnvironment env;
    private OrtSession session;
    private String inputName;
    private String outputName;
    private boolean initialized = false;

    public FaceEmbedder(Path modelPath) {
        this.modelPath = modelPath;
    }

    public synchronized boolean initialize() {
        if (initialized) return true;

        if (!modelPath.toFile().exists()) {
            logger.error("[FACE-EMB] Model not found: {}", modelPath);
            return false;
        }

        try {
            logger.info("[FACE-EMB] Loading ArcFace model from {}", modelPath);
            env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
            // Use 2 threads to avoid CPU contention with CLIP/PyTorch (14 intra-op threads)
            int threads = 2;
            opts.setIntraOpNumThreads(threads);
            session = env.createSession(modelPath.toString(), opts);

            inputName = session.getInputNames().iterator().next();
            outputName = session.getOutputNames().iterator().next();
            initialized = true;
            logger.info("[FACE-EMB] ArcFace initialized (input={}, output={})", inputName, outputName);
            return true;
        } catch (OrtException e) {
            logger.error("[FACE-EMB] Failed to load ArcFace model: {}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * Extract a 512-dim L2-normalized embedding from an aligned face image.
     *
     * @param alignedFace 112x112 aligned face image
     * @return 512-dim float array, or null on failure
     */
    public float[] embed(BufferedImage alignedFace) {
        if (!initialized && !initialize()) return null;
        if (alignedFace == null) return null;

        try {
            float[] inputData = preprocess(alignedFace);
            long[] shape = {1, 3, FACE_SIZE, FACE_SIZE};
            OnnxTensor tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(inputData), shape);

            OrtSession.Result result = session.run(Collections.singletonMap(inputName, tensor));
            float[][] output = (float[][]) ((OnnxTensor) result.get(0)).getValue();
            float[] embedding = output[0];

            // L2 normalize
            float norm = 0;
            for (float v : embedding) norm += v * v;
            norm = (float) Math.sqrt(norm);
            if (norm > 0) {
                for (int i = 0; i < embedding.length; i++) embedding[i] /= norm;
            }

            tensor.close();
            result.close();
            return embedding;

        } catch (OrtException e) {
            logger.error("[FACE-EMB] Embedding extraction failed: {}", e.getMessage(), e);
            return null;
        }
    }

    /**
     * Batch embed multiple aligned faces.
     */
    public List<float[]> embedBatch(List<BufferedImage> alignedFaces) {
        List<float[]> results = new ArrayList<>(alignedFaces.size());
        for (BufferedImage face : alignedFaces) {
            results.add(embed(face));
        }
        return results;
    }

    /**
     * Preprocess aligned face for ArcFace:
     * - Ensure 112x112
     * - RGB channel order
     * - Normalize to [-1, 1]: (pixel - 127.5) / 127.5
     * - NCHW layout
     */
    private float[] preprocess(BufferedImage face) {
        BufferedImage input = face;
        if (face.getWidth() != FACE_SIZE || face.getHeight() != FACE_SIZE) {
            input = new BufferedImage(FACE_SIZE, FACE_SIZE, BufferedImage.TYPE_3BYTE_BGR);
            input.getGraphics().drawImage(
                    face.getScaledInstance(FACE_SIZE, FACE_SIZE, java.awt.Image.SCALE_SMOOTH),
                    0, 0, null);
        }

        float[] data = new float[3 * FACE_SIZE * FACE_SIZE];
        for (int y = 0; y < FACE_SIZE; y++) {
            for (int x = 0; x < FACE_SIZE; x++) {
                int rgb = input.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;

                // RGB channel order, normalize to [-1, 1]
                data[0 * FACE_SIZE * FACE_SIZE + y * FACE_SIZE + x] = (r - 127.5f) / 127.5f;
                data[1 * FACE_SIZE * FACE_SIZE + y * FACE_SIZE + x] = (g - 127.5f) / 127.5f;
                data[2 * FACE_SIZE * FACE_SIZE + y * FACE_SIZE + x] = (b - 127.5f) / 127.5f;
            }
        }
        return data;
    }

    public int getEmbeddingDim() { return EMBEDDING_DIM; }
    public boolean isInitialized() { return initialized; }

    /**
     * Compute cosine similarity between two face embeddings.
     */
    public static float cosineSimilarity(float[] a, float[] b) {
        float dot = 0;
        for (int i = 0; i < a.length; i++) dot += a[i] * b[i];
        return dot; // Embeddings are already L2-normalized, so dot = cosine sim
    }

    /**
     * Compute cosine distance (1 - similarity).
     */
    public static float cosineDistance(float[] a, float[] b) {
        return 1.0f - cosineSimilarity(a, b);
    }

    @Override
    public void close() {
        try {
            if (session != null) session.close();
        } catch (OrtException e) {
            logger.warn("[FACE-EMB] Error closing session: {}", e.getMessage());
        }
        session = null;
        initialized = false;
        logger.info("[FACE-EMB] Face embedder released");
    }
}
