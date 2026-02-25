package com.labelingvector.face;

import ai.onnxruntime.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.geom.AffineTransform;
import java.awt.image.AffineTransformOp;
import java.awt.image.BufferedImage;
import java.nio.FloatBuffer;
import java.nio.file.Path;
import java.util.*;

/**
 * SCRFD face detector using ONNX Runtime.
 * Ported from FaceCluster Python implementation.
 *
 * Pipeline: resize to 640x640 → normalize → ONNX inference → decode boxes/landmarks → NMS → align faces
 */
public class FaceDetector implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(FaceDetector.class);

    private static final int INPUT_SIZE = 640;
    private static final int[] FEAT_STRIDES = {8, 16, 32};
    private static final int NUM_ANCHORS = 2;
    private static final float DEFAULT_THRESHOLD = 0.5f;
    private static final float NMS_IOU_THRESHOLD = 0.4f;

    // ArcFace standard alignment reference points for 112x112
    private static final float[][] REFERENCE_LANDMARKS = {
        {38.2946f, 51.6963f},
        {73.5318f, 51.5014f},
        {56.0252f, 71.7366f},
        {41.5493f, 92.3655f},
        {70.7299f, 92.2041f}
    };

    private final Path modelPath;
    private OrtEnvironment env;
    private OrtSession session;
    private String inputName;
    private boolean initialized = false;

    public FaceDetector(Path modelPath) {
        this.modelPath = modelPath;
    }

    public synchronized boolean initialize() {
        if (initialized) return true;

        if (!modelPath.toFile().exists()) {
            logger.error("[FACE-DET] Model not found: {}", modelPath);
            return false;
        }

        try {
            logger.info("[FACE-DET] Loading SCRFD model from {}", modelPath);
            env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
            // Use 2 threads to avoid CPU contention with CLIP/PyTorch (14 intra-op threads)
            int threads = 2;
            opts.setIntraOpNumThreads(threads);
            session = env.createSession(modelPath.toString(), opts);
            logger.info("[FACE-DET] ONNX session created with {} intra-op threads", threads);

            inputName = session.getInputNames().iterator().next();
            initialized = true;
            logger.info("[FACE-DET] SCRFD initialized (input={})", inputName);
            return true;
        } catch (OrtException e) {
            logger.error("[FACE-DET] Failed to load SCRFD model: {}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * Detect faces in an image.
     *
     * @param image source image (any size, RGB or BGR — we normalize internally)
     * @param threshold confidence threshold
     * @return list of detected faces with aligned crops
     */
    public List<DetectedFace> detect(BufferedImage image, float threshold) {
        if (!initialized && !initialize()) return Collections.emptyList();

        int imgW = image.getWidth();
        int imgH = image.getHeight();

        // Preprocess: resize + pad to 640x640, normalize to [-1,1]
        float scale = Math.min((float) INPUT_SIZE / imgW, (float) INPUT_SIZE / imgH);
        int newW = (int) (imgW * scale);
        int newH = (int) (imgH * scale);
        int padW = (INPUT_SIZE - newW) / 2;
        int padH = (INPUT_SIZE - newH) / 2;

        float[] inputData = preprocess(image, newW, newH, padW, padH);

        // Run ONNX inference
        List<DetectedFace> faces;
        try {
            long[] shape = {1, 3, INPUT_SIZE, INPUT_SIZE};
            OnnxTensor tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(inputData), shape);
            OrtSession.Result result = session.run(Collections.singletonMap(inputName, tensor));

            faces = postprocess(result, scale, padW, padH, imgW, imgH, threshold);
            tensor.close();
            result.close();
        } catch (OrtException e) {
            logger.error("[FACE-DET] Inference failed: {}", e.getMessage(), e);
            return Collections.emptyList();
        }

        // Align faces and create display crops
        for (DetectedFace face : faces) {
            if (face.getLandmarks() != null) {
                face.setAlignedFace(alignFace(image, face.getLandmarks()));
            } else {
                face.setAlignedFace(simpleCrop(image, face, 112, 112));
            }
            face.setCropFace(cropFaceForDisplay(image, face));
        }

        logger.debug("[FACE-DET] Detected {} faces in {}x{} image", faces.size(), imgW, imgH);
        return faces;
    }

    public List<DetectedFace> detect(BufferedImage image) {
        return detect(image, DEFAULT_THRESHOLD);
    }

    /**
     * Preprocess image: resize, pad, normalize to CHW float array.
     */
    private float[] preprocess(BufferedImage image, int newW, int newH, int padW, int padH) {
        // Resize image using Graphics2D (fast bilinear, no SCALE_SMOOTH which is very slow)
        BufferedImage resized = new BufferedImage(newW, newH, BufferedImage.TYPE_3BYTE_BGR);
        java.awt.Graphics2D g2 = resized.createGraphics();
        g2.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.drawImage(image, 0, 0, newW, newH, null);
        g2.dispose();

        // Build CHW float array with padding (fill 127)
        float[] data = new float[3 * INPUT_SIZE * INPUT_SIZE];
        // Fill with 127.5 normalized = (127-127.5)/128 ≈ 0
        // Actually: (127-127.5)/128 = -0.00390625 ≈ 0, close enough for padding
        // Leave as 0 (implicit), the model handles it

        for (int y = 0; y < newH; y++) {
            for (int x = 0; x < newW; x++) {
                int rgb = resized.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;

                int py = y + padH;
                int px = x + padW;

                // Normalize: (val - 127.5) / 128.0, CHW layout
                data[0 * INPUT_SIZE * INPUT_SIZE + py * INPUT_SIZE + px] = (r - 127.5f) / 128.0f;
                data[1 * INPUT_SIZE * INPUT_SIZE + py * INPUT_SIZE + px] = (g - 127.5f) / 128.0f;
                data[2 * INPUT_SIZE * INPUT_SIZE + py * INPUT_SIZE + px] = (b - 127.5f) / 128.0f;
            }
        }

        return data;
    }

    /**
     * Decode SCRFD outputs into DetectedFace objects.
     * Output order: [score_8, score_16, score_32, bbox_8, bbox_16, bbox_32, kps_8, kps_16, kps_32]
     */
    private List<DetectedFace> postprocess(OrtSession.Result result, float scale,
                                            int padW, int padH, int imgW, int imgH,
                                            float threshold) throws OrtException {
        List<DetectedFace> faces = new ArrayList<>();
        int numStrides = FEAT_STRIDES.length;

        // Collect output tensors
        List<float[][]> outputs = new ArrayList<>();
        for (int i = 0; i < result.size(); i++) {
            OnnxValue val = result.get(i);
            if (val instanceof OnnxTensor) {
                OnnxTensor t = (OnnxTensor) val;
                long[] tShape = t.getInfo().getShape();
                // If 3D tensor [1,N,C], squeeze to 2D [N,C]
                Object raw = t.getValue();
                float[][] arr;
                if (raw instanceof float[][][]) {
                    float[][][] raw3d = (float[][][]) raw;
                    arr = raw3d[0]; // squeeze batch dim
                } else {
                    arr = (float[][]) raw;
                }
                if (i == 0 && faces.isEmpty()) {
                    logger.debug("[FACE-DET] Output {}: shape={}, rows={}, cols={}", i,
                            java.util.Arrays.toString(tShape), arr.length, arr[0].length);
                }
                outputs.add(arr);
            }
        }

        for (int idx = 0; idx < numStrides; idx++) {
            int stride = FEAT_STRIDES[idx];
            float[][] scores = outputs.get(idx);
            float[][] bboxPreds = outputs.get(idx + numStrides);
            float[][] kpsPreds = (outputs.size() > numStrides * 2) ? outputs.get(idx + numStrides * 2) : null;

            int fmH = INPUT_SIZE / stride;
            int fmW = INPUT_SIZE / stride;
            float[][] anchorCenters = getAnchorCenters(fmH, fmW, stride);

            // Flatten scores
            int totalAnchors = scores.length * scores[0].length;
            float[] flatScores = new float[totalAnchors];
            for (int r = 0; r < scores.length; r++) {
                System.arraycopy(scores[r], 0, flatScores, r * scores[0].length, scores[0].length);
            }

            // Flatten bbox preds
            float[] flatBbox = flatten2D(bboxPreds);

            // Flatten kps preds
            float[] flatKps = (kpsPreds != null) ? flatten2D(kpsPreds) : null;

            for (int i = 0; i < totalAnchors; i++) {
                if (flatScores[i] < threshold) continue;

                int anchorIdx = i / NUM_ANCHORS;
                if (anchorIdx >= anchorCenters.length) continue;

                float cx = anchorCenters[anchorIdx][0];
                float cy = anchorCenters[anchorIdx][1];

                // Decode bbox
                float dx = flatBbox[i * 4];
                float dy = flatBbox[i * 4 + 1];
                float dw = flatBbox[i * 4 + 2];
                float dh = flatBbox[i * 4 + 3];

                float fx1 = (cx - dx * stride - padW) / scale;
                float fy1 = (cy - dy * stride - padH) / scale;
                float fx2 = (cx + dw * stride - padW) / scale;
                float fy2 = (cy + dh * stride - padH) / scale;

                int bx1 = Math.max(0, Math.min(imgW, (int) fx1));
                int by1 = Math.max(0, Math.min(imgH, (int) fy1));
                int bx2 = Math.max(0, Math.min(imgW, (int) fx2));
                int by2 = Math.max(0, Math.min(imgH, (int) fy2));

                if (bx2 <= bx1 || by2 <= by1) continue;

                // Decode landmarks
                float[][] landmarks = null;
                if (flatKps != null) {
                    landmarks = new float[5][2];
                    int kpsOffset = i * 10;
                    for (int j = 0; j < 5; j++) {
                        landmarks[j][0] = (cx + flatKps[kpsOffset + j * 2] * stride - padW) / scale;
                        landmarks[j][1] = (cy + flatKps[kpsOffset + j * 2 + 1] * stride - padH) / scale;
                    }
                }

                faces.add(new DetectedFace(bx1, by1, bx2, by2, flatScores[i], landmarks));
            }
        }

        // NMS
        faces = nms(faces, NMS_IOU_THRESHOLD);
        return faces;
    }

    private float[][] getAnchorCenters(int height, int width, int stride) {
        float[][] centers = new float[height * width][2];
        int idx = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                centers[idx][0] = (x + 0.5f) * stride;
                centers[idx][1] = (y + 0.5f) * stride;
                idx++;
            }
        }
        return centers;
    }

    private List<DetectedFace> nms(List<DetectedFace> faces, float iouThreshold) {
        if (faces.size() <= 1) return faces;

        faces.sort((a, b) -> Float.compare(b.getConfidence(), a.getConfidence()));
        List<DetectedFace> keep = new ArrayList<>();
        boolean[] suppressed = new boolean[faces.size()];

        for (int i = 0; i < faces.size(); i++) {
            if (suppressed[i]) continue;
            keep.add(faces.get(i));
            for (int j = i + 1; j < faces.size(); j++) {
                if (!suppressed[j] && iou(faces.get(i), faces.get(j)) >= iouThreshold) {
                    suppressed[j] = true;
                }
            }
        }
        return keep;
    }

    private float iou(DetectedFace a, DetectedFace b) {
        int x1 = Math.max(a.getX1(), b.getX1());
        int y1 = Math.max(a.getY1(), b.getY1());
        int x2 = Math.min(a.getX2(), b.getX2());
        int y2 = Math.min(a.getY2(), b.getY2());

        int inter = Math.max(0, x2 - x1) * Math.max(0, y2 - y1);
        int area1 = a.getWidth() * a.getHeight();
        int area2 = b.getWidth() * b.getHeight();
        int union = area1 + area2 - inter;
        return union > 0 ? (float) inter / union : 0;
    }

    /**
     * Align face using 5 facial landmarks to canonical 112x112 position.
     * Uses a similarity transform (affine) matching source landmarks to reference landmarks.
     */
    private BufferedImage alignFace(BufferedImage image, float[][] landmarks) {
        try {
            // Compute similarity transform from landmarks to reference
            // Using least-squares approach for 2D similarity transform: [R*s | t]
            double[] srcX = new double[5], srcY = new double[5];
            double[] dstX = new double[5], dstY = new double[5];

            for (int i = 0; i < 5; i++) {
                srcX[i] = landmarks[i][0];
                srcY[i] = landmarks[i][1];
                dstX[i] = REFERENCE_LANDMARKS[i][0];
                dstY[i] = REFERENCE_LANDMARKS[i][1];
            }

            // Compute similarity transform parameters using Umeyama algorithm (simplified)
            double srcMeanX = mean(srcX), srcMeanY = mean(srcY);
            double dstMeanX = mean(dstX), dstMeanY = mean(dstY);

            double[] srcCX = sub(srcX, srcMeanX), srcCY = sub(srcY, srcMeanY);
            double[] dstCX = sub(dstX, dstMeanX), dstCY = sub(dstY, dstMeanY);

            double srcVar = dot(srcCX, srcCX) + dot(srcCY, srcCY);
            // Covariance matrix elements
            double s00 = dot(dstCX, srcCX) + dot(dstCY, srcCY);
            double s01 = dot(dstCX, srcCY) - dot(dstCY, srcCX);

            double denom = srcVar;
            if (denom < 1e-10) {
                return simpleCrop(image, null, 112, 112);
            }

            double a = s00 / denom;
            double b = s01 / denom;
            double tx = dstMeanX - a * srcMeanX - b * srcMeanY;
            double ty = dstMeanY + b * srcMeanX - a * srcMeanY;

            // Apply affine transform
            AffineTransform at = new AffineTransform(a, -b, b, a, tx, ty);
            AffineTransformOp op = new AffineTransformOp(at, AffineTransformOp.TYPE_BILINEAR);

            BufferedImage aligned = new BufferedImage(112, 112, BufferedImage.TYPE_3BYTE_BGR);
            op.filter(image, aligned);
            return aligned;

        } catch (Exception e) {
            logger.warn("[FACE-DET] Face alignment failed: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Crop face region for display purposes (with some padding).
     */
    private BufferedImage cropFaceForDisplay(BufferedImage image, DetectedFace face) {
        int padX = face.getWidth() / 4;
        int padY = face.getHeight() / 4;

        int cx1 = Math.max(0, face.getX1() - padX);
        int cy1 = Math.max(0, face.getY1() - padY);
        int cx2 = Math.min(image.getWidth(), face.getX2() + padX);
        int cy2 = Math.min(image.getHeight(), face.getY2() + padY);

        int cw = cx2 - cx1;
        int ch = cy2 - cy1;
        if (cw <= 0 || ch <= 0) return null;

        return image.getSubimage(cx1, cy1, cw, ch);
    }

    private BufferedImage simpleCrop(BufferedImage image, DetectedFace face, int w, int h) {
        if (face == null) return new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        int cx1 = Math.max(0, face.getX1());
        int cy1 = Math.max(0, face.getY1());
        int cw = Math.min(face.getWidth(), image.getWidth() - cx1);
        int ch = Math.min(face.getHeight(), image.getHeight() - cy1);
        if (cw <= 0 || ch <= 0) return new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);

        BufferedImage crop = image.getSubimage(cx1, cy1, cw, ch);
        BufferedImage resized = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        java.awt.Graphics2D g2 = resized.createGraphics();
        g2.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.drawImage(crop, 0, 0, w, h, null);
        g2.dispose();
        return resized;
    }

    // --- Math helpers ---

    private static double mean(double[] arr) {
        double s = 0;
        for (double v : arr) s += v;
        return s / arr.length;
    }

    private static double[] sub(double[] arr, double val) {
        double[] r = new double[arr.length];
        for (int i = 0; i < arr.length; i++) r[i] = arr[i] - val;
        return r;
    }

    private static double dot(double[] a, double[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) s += a[i] * b[i];
        return s;
    }

    private static float[] flatten2D(float[][] arr) {
        int rows = arr.length;
        int cols = arr[0].length;
        float[] flat = new float[rows * cols];
        for (int r = 0; r < rows; r++) {
            System.arraycopy(arr[r], 0, flat, r * cols, cols);
        }
        return flat;
    }

    public boolean isInitialized() { return initialized; }

    @Override
    public void close() {
        try {
            if (session != null) session.close();
        } catch (OrtException e) {
            logger.warn("[FACE-DET] Error closing session: {}", e.getMessage());
        }
        session = null;
        initialized = false;
        logger.info("[FACE-DET] Face detector released");
    }
}
