package com.labelingvector.timelapse;

import com.drew.imaging.ImageMetadataReader;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;
import com.labelingvector.timelapse.TimelapseDataService.TimelapseFrame;
import com.labelingvector.util.ImageUtils;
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

    /** Timestamps for each successfully aligned frame (populated by alignFrames). */
    private List<java.time.LocalDateTime> alignedTimestamps = new ArrayList<>();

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
        List<java.time.LocalDateTime> timestamps = new ArrayList<>();

        int total = frames.size();
        int succeeded = 0;
        int fallback = 0;

        for (int i = 0; i < total; i++) {
            TimelapseFrame frame = frames.get(i);

            try {
                // Load the best available image (original high-res if resolved, else DB path)
                String bestPath = frame.getBestImagePath();
                File imageFile = Path.of(bestPath).toFile();
                BufferedImage sourceImage;
                try {
                    sourceImage = ImageUtils.loadImage(imageFile.toPath());
                } catch (IOException ex) {
                    logger.warn("[TIMELAPSE-ALIGN] Could not read image: {} ({})", bestPath, ex.getMessage());
                    continue;
                }

                // Read EXIF orientation BEFORE rotation — we need it for coordinate transforms
                int exifOrientation = readExifOrientation(imageFile);

                // Raw (pre-rotation) dimensions — detection coords are in this space
                int rawW = sourceImage.getWidth();
                int rawH = sourceImage.getHeight();

                // Apply EXIF orientation so the image is always upright
                sourceImage = applyExifOrientation(sourceImage, exifOrientation);

                // Compute scale factor using RAW (pre-rotation) dimensions, because
                // face detection ran on the raw image (ImageIO ignores EXIF orientation).
                float scaleFactor;

                if (frame.originalImagePath != null) {
                    // Detection ran on a thumbnail, but we loaded the original.
                    File thumbFile = Path.of(frame.imagePath).toFile();
                    try {
                        BufferedImage thumbImg = ImageIO.read(thumbFile);
                        if (thumbImg != null) {
                            int thumbW = thumbImg.getWidth();
                            int thumbH = thumbImg.getHeight();
                            thumbImg.flush();
                            scaleFactor = Math.max((float) rawW / thumbW, (float) rawH / thumbH);
                            logger.debug("[TIMELAPSE-ALIGN] Thumbnail→original scale: {}x{} → {}x{}, factor={}",
                                    thumbW, thumbH, rawW, rawH, String.format("%.1f", scaleFactor));
                        } else {
                            scaleFactor = computeScaleFactor(rawW, rawH);
                        }
                    } catch (IOException ex) {
                        logger.debug("[TIMELAPSE-ALIGN] Could not read thumbnail for scale: {}", ex.getMessage());
                        scaleFactor = computeScaleFactor(rawW, rawH);
                    }
                } else {
                    // Normal case: detection ran on a subsampled version of the same image
                    scaleFactor = computeScaleFactor(rawW, rawH);
                }

                BufferedImage aligned;
                if (frame.landmarks != null) {
                    float[][] scaledLandmarks = scaleLandmarks(frame.landmarks, scaleFactor);
                    // Transform landmarks from raw image coords to EXIF-rotated coords
                    scaledLandmarks = transformLandmarksForExif(scaledLandmarks, exifOrientation, rawW, rawH, scaleFactor);
                    aligned = alignWithLandmarks(sourceImage, scaledLandmarks);
                    succeeded++;
                } else {
                    // Fallback: transform bbox coords for EXIF, then center-crop
                    TimelapseFrame rotatedFrame = transformBboxForExif(frame, scaleFactor, exifOrientation, rawW, rawH);
                    aligned = alignWithBbox(sourceImage, rotatedFrame, 1.0f); // coords already in final space
                    fallback++;
                }

                // Write aligned frame
                String frameName = String.format("frame_%05d.png", alignedPaths.size());
                Path framePath = outputDir.resolve(frameName);
                ImageIO.write(aligned, "png", framePath.toFile());
                alignedPaths.add(framePath);
                timestamps.add(frame.timestamp);

            } catch (Exception e) {
                logger.warn("[TIMELAPSE-ALIGN] Failed to align frame {} ({}): {}",
                        i, Path.of(frame.getBestImagePath()).getFileName(), e.getMessage());
            }

            if (progressCallback != null) {
                progressCallback.onProgress(i + 1, total);
            }
        }

        // Store timestamps for successfully aligned frames
        alignedTimestamps = timestamps;

        logger.info("[TIMELAPSE-ALIGN] Aligned {} frames ({} landmark-based, {} bbox-fallback, {} failed)",
                alignedPaths.size(), succeeded, fallback, total - succeeded - fallback);

        return alignedPaths;
    }

    /**
     * Get the timestamps corresponding to the aligned frames returned by the last
     * call to {@link #alignFrames}. The list length matches the number of aligned paths.
     */
    public List<java.time.LocalDateTime> getAlignedTimestamps() {
        return alignedTimestamps;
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
     * Read the EXIF orientation tag from an image file.
     * Returns 1 (upright) if no tag found or on error.
     */
    private int readExifOrientation(File imageFile) {
        try {
            Metadata metadata = ImageMetadataReader.readMetadata(imageFile);
            ExifIFD0Directory exifDir = metadata.getFirstDirectoryOfType(ExifIFD0Directory.class);
            if (exifDir != null && exifDir.containsTag(ExifIFD0Directory.TAG_ORIENTATION)) {
                return exifDir.getInt(ExifIFD0Directory.TAG_ORIENTATION);
            }
        } catch (Exception e) {
            logger.debug("[TIMELAPSE-ALIGN] Could not read EXIF orientation: {}", e.getMessage());
        }
        return 1;
    }

    /**
     * Apply EXIF orientation to make the image upright.
     * Java's ImageIO.read() ignores EXIF orientation, so photos from cameras
     * that store orientation in EXIF (e.g., Nikon, smartphones) may appear rotated.
     */
    private BufferedImage applyExifOrientation(BufferedImage image, int orientation) {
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
    }

    /**
     * Transform landmark coordinates from raw (unrotated) image space to EXIF-rotated space.
     * The landmarks have already been scaled by scaleFactor, so rawW/rawH are the full-res
     * raw dimensions (before rotation). The scaled full-res dimensions are rawW*scaleFactor, rawH*scaleFactor
     * but since landmarks are already scaled, we use rawW and rawH scaled.
     *
     * @param landmarks  already-scaled landmark coords in raw image space
     * @param orientation EXIF orientation tag
     * @param rawW       raw image width (before rotation, before scaling)
     * @param rawH       raw image height (before rotation, before scaling)
     * @param scaleFactor scale applied to landmarks (detection→full-res)
     */
    private float[][] transformLandmarksForExif(float[][] landmarks, int orientation,
                                                  int rawW, int rawH, float scaleFactor) {
        if (orientation <= 1) return landmarks;

        // The full-res raw dimensions (landmarks are already in this space after scaling)
        float fullW = rawW;  // NOT * scaleFactor — landmarks already scaled
        float fullH = rawH;
        // Actually: landmarks were scaled FROM detection coords TO full-res coords.
        // So they're now in the coordinate system of size (rawW x rawH).
        // We need to transform them to the rotated coordinate system.

        float[][] result = new float[landmarks.length][2];
        for (int i = 0; i < landmarks.length; i++) {
            float x = landmarks[i][0];
            float y = landmarks[i][1];
            result[i] = transformPointForExif(x, y, orientation, fullW, fullH);
        }
        return result;
    }

    /**
     * Transform a single point from raw image space to EXIF-rotated space.
     * Must exactly match the pixel transformation in applyExifOrientation().
     */
    private float[] transformPointForExif(float x, float y, int orientation, float imgW, float imgH) {
        switch (orientation) {
            case 2: // Flip horizontal
                return new float[]{imgW - x, y};
            case 3: // Rotate 180
                return new float[]{imgW - x, imgH - y};
            case 4: // Flip vertical
                return new float[]{x, imgH - y};
            case 5: // Transpose (rotate 90 CW + flip horizontal)
                return new float[]{y, x};
            case 6: // Rotate 90 CW: (x,y) -> (imgH - y, x)
                return new float[]{imgH - y, x};
            case 7: // Transverse (rotate 90 CCW + flip horizontal)
                return new float[]{imgH - y, imgW - x};
            case 8: // Rotate 90 CCW: (x,y) -> (y, imgW - x)
                return new float[]{y, imgW - x};
            default:
                return new float[]{x, y};
        }
    }

    /**
     * Transform a TimelapseFrame's bbox from raw (unrotated) coords to EXIF-rotated coords.
     * Returns a new frame with transformed bbox coords (already in final pixel space).
     */
    private TimelapseFrame transformBboxForExif(TimelapseFrame frame, float scaleFactor,
                                                  int orientation, int rawW, int rawH) {
        if (orientation <= 1) {
            // No rotation, just scale the bbox
            TimelapseFrame tf = new TimelapseFrame();
            tf.bboxX1 = (int) (frame.bboxX1 * scaleFactor);
            tf.bboxY1 = (int) (frame.bboxY1 * scaleFactor);
            tf.bboxX2 = (int) (frame.bboxX2 * scaleFactor);
            tf.bboxY2 = (int) (frame.bboxY2 * scaleFactor);
            return tf;
        }

        // Scale bbox to full-res raw coords first
        float x1 = frame.bboxX1 * scaleFactor;
        float y1 = frame.bboxY1 * scaleFactor;
        float x2 = frame.bboxX2 * scaleFactor;
        float y2 = frame.bboxY2 * scaleFactor;

        // Transform all four corners and find the bounding box
        float[] tl = transformPointForExif(x1, y1, orientation, rawW, rawH);
        float[] tr = transformPointForExif(x2, y1, orientation, rawW, rawH);
        float[] bl = transformPointForExif(x1, y2, orientation, rawW, rawH);
        float[] br = transformPointForExif(x2, y2, orientation, rawW, rawH);

        float minX = Math.min(Math.min(tl[0], tr[0]), Math.min(bl[0], br[0]));
        float minY = Math.min(Math.min(tl[1], tr[1]), Math.min(bl[1], br[1]));
        float maxX = Math.max(Math.max(tl[0], tr[0]), Math.max(bl[0], br[0]));
        float maxY = Math.max(Math.max(tl[1], tr[1]), Math.max(bl[1], br[1]));

        TimelapseFrame tf = new TimelapseFrame();
        tf.bboxX1 = (int) minX;
        tf.bboxY1 = (int) minY;
        tf.bboxX2 = (int) maxX;
        tf.bboxY2 = (int) maxY;
        return tf;
    }

    public int getOutputSize() {
        return outputSize;
    }

    @FunctionalInterface
    public interface ProgressCallback {
        void onProgress(int current, int total);
    }
}
