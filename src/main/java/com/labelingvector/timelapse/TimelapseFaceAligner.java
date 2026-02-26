package com.labelingvector.timelapse;

import com.drew.imaging.ImageMetadataReader;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;
import com.labelingvector.timelapse.TimelapseDataService.TimelapseFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Stage 2: Face-centered alignment for timelapse frames.
 *
 * For each frame, loads the full source image, computes a similarity transform
 * that maps the detected eye positions to fixed reference positions in the output,
 * then applies the transform to produce a face-centered, rotation-corrected crop.
 *
 * Output: square images of configurable size (e.g., 512x512 or 768x768) with the
 * face centered and filling roughly 50-60% of the frame.
 */
public class TimelapseFaceAligner {

    private static final Logger logger = LoggerFactory.getLogger(TimelapseFaceAligner.class);

    /** Output frame size in pixels (square). */
    private final int outputSize;

    /** Burst group IDs for each successfully aligned frame (populated by alignFrames). */
    private int[] alignedBurstGroupIds = new int[0];

    /**
     * Maximum dimension used during face detection (subsampling threshold).
     * Bbox/landmark coordinates in the DB are relative to images subsampled to fit within this limit.
     * Must match FacePipeline.MAX_DETECT_DIM.
     */
    private static final int DETECT_MAX_DIM = 1280;

    /**
     * Reference eye positions in the output frame, as fractions of outputSize.
     * Left eye at (0.38, 0.42), right eye at (0.62, 0.42).
     * Eyes at 42% down places the overall face (eyes-to-chin) centered vertically,
     * with balanced space above (forehead/hair) and below (chin/shoulders).
     */
    private static final float REF_LEFT_EYE_X = 0.38f;
    private static final float REF_LEFT_EYE_Y = 0.42f;
    private static final float REF_RIGHT_EYE_X = 0.62f;
    private static final float REF_RIGHT_EYE_Y = 0.42f;

    public TimelapseFaceAligner(int outputSize) {
        this.outputSize = outputSize;
    }

    /**
     * Align all frames: load source images, compute transforms, produce aligned crops.
     *
     * @param frames chronologically ordered frames with landmarks
     * @param outputDir directory to write aligned frame PNGs
     * @param progressCallback optional callback (current, total)
     * @return list of paths to aligned frame images, in order
     */
    public List<Path> alignFrames(List<TimelapseFrame> frames, Path outputDir,
                                   ProgressCallback progressCallback) throws IOException {
        java.nio.file.Files.createDirectories(outputDir);
        List<Path> alignedPaths = new ArrayList<>();
        List<Integer> burstIds = new ArrayList<>();

        int total = frames.size();
        int succeeded = 0;
        int fallback = 0;

        for (int i = 0; i < total; i++) {
            TimelapseFrame frame = frames.get(i);

            try {
                File imageFile = Path.of(frame.imagePath).toFile();
                BufferedImage sourceImage = ImageIO.read(imageFile);
                if (sourceImage == null) {
                    logger.warn("[TIMELAPSE-ALIGN] Could not read image: {}", frame.imagePath);
                    continue;
                }

                // Apply EXIF orientation so the image is always upright
                sourceImage = applyExifOrientation(sourceImage, imageFile);

                // Compute scale factor: DB coords are relative to the subsampled image
                // that was used during face detection
                int origW = sourceImage.getWidth();
                int origH = sourceImage.getHeight();
                float scaleFactor = computeScaleFactor(origW, origH);

                BufferedImage aligned;
                if (frame.landmarks != null) {
                    float[][] scaledLandmarks = scaleLandmarks(frame.landmarks, scaleFactor);
                    aligned = alignWithLandmarks(sourceImage, scaledLandmarks);
                    succeeded++;
                } else {
                    // Fallback: center-crop around scaled bbox
                    aligned = alignWithBbox(sourceImage, frame, scaleFactor);
                    fallback++;
                }

                // Write aligned frame
                String frameName = String.format("frame_%05d.png", alignedPaths.size());
                Path framePath = outputDir.resolve(frameName);
                ImageIO.write(aligned, "png", framePath.toFile());
                alignedPaths.add(framePath);
                burstIds.add(frame.burstGroupId);

            } catch (Exception e) {
                logger.warn("[TIMELAPSE-ALIGN] Failed to align frame {} ({}): {}",
                        i, Path.of(frame.imagePath).getFileName(), e.getMessage());
            }

            if (progressCallback != null) {
                progressCallback.onProgress(i + 1, total);
            }
        }

        // Store burst group IDs for successfully aligned frames
        alignedBurstGroupIds = burstIds.stream().mapToInt(Integer::intValue).toArray();

        logger.info("[TIMELAPSE-ALIGN] Aligned {} frames ({} landmark-based, {} bbox-fallback, {} failed)",
                alignedPaths.size(), succeeded, fallback, total - succeeded - fallback);

        return alignedPaths;
    }

    /**
     * Get the burst group IDs corresponding to the aligned frames returned by the last
     * call to {@link #alignFrames}. The array length matches the number of aligned paths.
     */
    public int[] getAlignedBurstGroupIds() {
        return alignedBurstGroupIds;
    }

    /**
     * Align using 5-point landmarks (preferred).
     * Computes a similarity transform that maps the detected left-eye and right-eye
     * positions to fixed reference positions in the output frame.
     */
    private BufferedImage alignWithLandmarks(BufferedImage source, float[][] landmarks) {
        // Landmarks: [0]=left_eye, [1]=right_eye, [2]=nose, [3]=left_mouth, [4]=right_mouth
        float srcLeftEyeX = landmarks[0][0];
        float srcLeftEyeY = landmarks[0][1];
        float srcRightEyeX = landmarks[1][0];
        float srcRightEyeY = landmarks[1][1];

        // Target positions in output coordinates
        float dstLeftEyeX = REF_LEFT_EYE_X * outputSize;
        float dstLeftEyeY = REF_LEFT_EYE_Y * outputSize;
        float dstRightEyeX = REF_RIGHT_EYE_X * outputSize;
        float dstRightEyeY = REF_RIGHT_EYE_Y * outputSize;

        // Compute similarity transform parameters
        // Transform: dst = scale * R * src + t
        // where R is rotation matrix, scale is uniform scale
        float srcDx = srcRightEyeX - srcLeftEyeX;
        float srcDy = srcRightEyeY - srcLeftEyeY;
        float dstDx = dstRightEyeX - dstLeftEyeX;
        float dstDy = dstRightEyeY - dstLeftEyeY;

        float srcDist = (float) Math.sqrt(srcDx * srcDx + srcDy * srcDy);
        float dstDist = (float) Math.sqrt(dstDx * dstDx + dstDy * dstDy);

        if (srcDist < 1.0f) {
            // Eyes too close — degenerate, fall back
            logger.debug("[TIMELAPSE-ALIGN] Degenerate landmarks (eyes too close), using bbox fallback");
            return alignWithBboxFromLandmarks(source, landmarks);
        }

        // Angle of the eye line in source and destination
        float srcAngle = (float) Math.atan2(srcDy, srcDx);
        float dstAngle = (float) Math.atan2(dstDy, dstDx);
        float rotation = dstAngle - srcAngle;
        float scale = dstDist / srcDist;

        // Compute affine matrix: maps source coords to destination coords
        // dst = M * src, where M = [[a, -b, tx], [b, a, ty]]
        float a = scale * (float) Math.cos(rotation);
        float b = scale * (float) Math.sin(rotation);

        // Translation: map source left eye to destination left eye
        float tx = dstLeftEyeX - a * srcLeftEyeX + b * srcLeftEyeY;
        float ty = dstLeftEyeY - b * srcLeftEyeX - a * srcLeftEyeY;

        // Apply affine transform
        AffineTransform at = new AffineTransform(a, b, -b, a, tx, ty);
        BufferedImage result = new BufferedImage(outputSize, outputSize, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = result.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setColor(Color.BLACK);
        g2.fillRect(0, 0, outputSize, outputSize);
        g2.drawImage(source, at, null);
        g2.dispose();

        return result;
    }

    /**
     * Fallback alignment using bounding box only (for faces without stored landmarks).
     * Centers the face bbox in the output and scales so the face fills ~55% of the frame.
     */
    private BufferedImage alignWithBbox(BufferedImage source, TimelapseFrame frame, float scaleFactor) {
        float faceCenterX = frame.getFaceCenterX() * scaleFactor;
        float faceCenterY = frame.getFaceCenterY() * scaleFactor;
        int faceWidth = (int) (frame.getFaceWidth() * scaleFactor);
        int faceHeight = (int) (frame.getFaceHeight() * scaleFactor);
        int faceSize = Math.max(faceWidth, faceHeight);

        return cropAndScale(source, faceCenterX, faceCenterY, faceSize);
    }

    /**
     * Compute the scale factor to map DB coordinates (from subsampled detection image)
     * back to the original full-resolution image coordinates.
     */
    private float computeScaleFactor(int origW, int origH) {
        int subsample = 1;
        while (origW / subsample > DETECT_MAX_DIM || origH / subsample > DETECT_MAX_DIM) {
            subsample++;
        }
        return (float) subsample;
    }

    /**
     * Scale landmark coordinates from subsampled image coords to full-res coords.
     */
    private float[][] scaleLandmarks(float[][] landmarks, float scaleFactor) {
        float[][] scaled = new float[landmarks.length][2];
        for (int i = 0; i < landmarks.length; i++) {
            scaled[i][0] = landmarks[i][0] * scaleFactor;
            scaled[i][1] = landmarks[i][1] * scaleFactor;
        }
        return scaled;
    }

    /**
     * Fallback when landmarks exist but are degenerate (eyes too close).
     */
    private BufferedImage alignWithBboxFromLandmarks(BufferedImage source, float[][] landmarks) {
        // Use average of all landmarks as center
        float cx = 0, cy = 0;
        for (float[] lm : landmarks) {
            cx += lm[0];
            cy += lm[1];
        }
        cx /= landmarks.length;
        cy /= landmarks.length;

        // Estimate face size from landmark spread
        float minX = Float.MAX_VALUE, maxX = Float.MIN_VALUE;
        float minY = Float.MAX_VALUE, maxY = Float.MIN_VALUE;
        for (float[] lm : landmarks) {
            minX = Math.min(minX, lm[0]);
            maxX = Math.max(maxX, lm[0]);
            minY = Math.min(minY, lm[1]);
            maxY = Math.max(maxY, lm[1]);
        }
        int faceSize = (int) (Math.max(maxX - minX, maxY - minY) * 2.0f);
        faceSize = Math.max(faceSize, 50);

        return cropAndScale(source, cx, cy, faceSize);
    }

    /**
     * Crop a region centered on (cx, cy) from source and scale to outputSize.
     * The crop region is sized so the face fills ~55% of the output.
     */
    private BufferedImage cropAndScale(BufferedImage source, float cx, float cy, int faceSize) {
        // We want the face to fill ~55% of the output, so the crop region
        // should be faceSize / 0.55 in the source
        float cropSize = faceSize / 0.55f;
        int cropSizeInt = Math.max((int) cropSize, outputSize / 4);

        // Slight upward nudge (bbox center tends to be mouth-level, we want face-center)
        float adjustedCy = cy - faceSize * 0.05f;

        int x1 = (int) (cx - cropSizeInt / 2.0f);
        int y1 = (int) (adjustedCy - cropSizeInt / 2.0f);

        // Clamp to image bounds
        x1 = Math.max(0, Math.min(x1, source.getWidth() - cropSizeInt));
        y1 = Math.max(0, Math.min(y1, source.getHeight() - cropSizeInt));
        int cw = Math.min(cropSizeInt, source.getWidth() - x1);
        int ch = Math.min(cropSizeInt, source.getHeight() - y1);

        if (cw <= 0 || ch <= 0) {
            // Source too small, just resize the whole thing
            BufferedImage result = new BufferedImage(outputSize, outputSize, BufferedImage.TYPE_INT_RGB);
            Graphics2D g2 = result.createGraphics();
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g2.drawImage(source, 0, 0, outputSize, outputSize, null);
            g2.dispose();
            return result;
        }

        BufferedImage crop = source.getSubimage(x1, y1, cw, ch);

        // Scale to output size
        BufferedImage result = new BufferedImage(outputSize, outputSize, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = result.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setColor(Color.BLACK);
        g2.fillRect(0, 0, outputSize, outputSize);
        g2.drawImage(crop, 0, 0, outputSize, outputSize, null);
        g2.dispose();

        return result;
    }

    /**
     * Read EXIF orientation tag and rotate/flip the image to be upright.
     * Java's ImageIO.read() ignores EXIF orientation, so photos from cameras
     * that store orientation in EXIF (e.g., Nikon, smartphones) may appear rotated.
     */
    private BufferedImage applyExifOrientation(BufferedImage image, File imageFile) {
        try {
            Metadata metadata = ImageMetadataReader.readMetadata(imageFile);
            ExifIFD0Directory exifDir = metadata.getFirstDirectoryOfType(ExifIFD0Directory.class);
            if (exifDir == null || !exifDir.containsTag(ExifIFD0Directory.TAG_ORIENTATION)) {
                return image;
            }

            int orientation = exifDir.getInt(ExifIFD0Directory.TAG_ORIENTATION);
            if (orientation == 1) return image; // Already upright

            int w = image.getWidth();
            int h = image.getHeight();
            AffineTransform transform = new AffineTransform();
            int newW = w, newH = h;

            switch (orientation) {
                case 2: // Flip horizontal
                    transform.scale(-1, 1);
                    transform.translate(-w, 0);
                    break;
                case 3: // Rotate 180
                    transform.translate(w, h);
                    transform.rotate(Math.PI);
                    break;
                case 4: // Flip vertical
                    transform.scale(1, -1);
                    transform.translate(0, -h);
                    break;
                case 5: // Transpose (rotate 90 CW + flip horizontal)
                    newW = h; newH = w;
                    transform.rotate(Math.PI / 2);
                    transform.scale(1, -1);
                    break;
                case 6: // Rotate 90 CW
                    newW = h; newH = w;
                    transform.translate(h, 0);
                    transform.rotate(Math.PI / 2);
                    break;
                case 7: // Transverse (rotate 90 CCW + flip horizontal)
                    newW = h; newH = w;
                    transform.scale(-1, 1);
                    transform.rotate(Math.PI / 2);
                    transform.translate(-h, -w);
                    break;
                case 8: // Rotate 90 CCW
                    newW = h; newH = w;
                    transform.translate(0, w);
                    transform.rotate(-Math.PI / 2);
                    break;
                default:
                    return image;
            }

            BufferedImage rotated = new BufferedImage(newW, newH, BufferedImage.TYPE_INT_RGB);
            Graphics2D g2 = rotated.createGraphics();
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g2.drawImage(image, transform, null);
            g2.dispose();

            logger.debug("[TIMELAPSE-ALIGN] Applied EXIF orientation {} ({}x{} → {}x{})",
                    orientation, w, h, newW, newH);
            return rotated;

        } catch (Exception e) {
            logger.debug("[TIMELAPSE-ALIGN] Could not read EXIF orientation: {}", e.getMessage());
            return image;
        }
    }

    public int getOutputSize() {
        return outputSize;
    }

    @FunctionalInterface
    public interface ProgressCallback {
        void onProgress(int current, int total);
    }
}
