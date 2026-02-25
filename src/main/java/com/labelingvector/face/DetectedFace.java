package com.labelingvector.face;

import java.awt.image.BufferedImage;

/**
 * Represents a single face detected in an image.
 */
public class DetectedFace {

    private final int x1, y1, x2, y2;
    private final float confidence;
    private final float[][] landmarks; // 5 facial landmarks, each [x, y]
    private BufferedImage alignedFace;  // 112x112 aligned crop for embedding
    private BufferedImage cropFace;     // original bbox crop for display

    public DetectedFace(int x1, int y1, int x2, int y2, float confidence, float[][] landmarks) {
        this.x1 = x1;
        this.y1 = y1;
        this.x2 = x2;
        this.y2 = y2;
        this.confidence = confidence;
        this.landmarks = landmarks;
    }

    public int getX1() { return x1; }
    public int getY1() { return y1; }
    public int getX2() { return x2; }
    public int getY2() { return y2; }
    public int getWidth() { return x2 - x1; }
    public int getHeight() { return y2 - y1; }
    public float getConfidence() { return confidence; }
    public float[][] getLandmarks() { return landmarks; }

    public BufferedImage getAlignedFace() { return alignedFace; }
    public void setAlignedFace(BufferedImage alignedFace) { this.alignedFace = alignedFace; }

    public BufferedImage getCropFace() { return cropFace; }
    public void setCropFace(BufferedImage cropFace) { this.cropFace = cropFace; }

    public int[] getBbox() { return new int[]{x1, y1, x2, y2}; }

    @Override
    public String toString() {
        return String.format("Face[(%d,%d)-(%d,%d) conf=%.2f]", x1, y1, x2, y2, confidence);
    }
}
