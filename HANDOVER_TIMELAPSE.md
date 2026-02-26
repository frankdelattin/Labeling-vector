# HANDOVER: Timelapse Feature — Complete Technical Documentation

**Date**: February 26, 2026  
**Branch**: `face-recognition` → tagged `timelapse-v1`  
**Status**: Stable, fully functional, tested end-to-end  
**Project**: `C:\Users\frank\CascadeProjects\Timelapse`

---

## 1. Overview

The timelapse feature generates a smooth face-aging video from all photos of a single person across their entire photo library. It takes the output of the face recognition pipeline (face clusters with bounding boxes, landmarks, and timestamps) and produces an MP4 video where the person's face is centered, aligned, color-normalized, and transitioned smoothly between photos in chronological order.

### What it does
1. Loads all face detections for a chosen person cluster from the SQLite database
2. Filters out low-quality detections (too small, low confidence)
3. Deduplicates per source image (keeps largest face per photo)
4. Limits burst sequences (max 3 photos per 1-hour window)
5. Aligns each face to a fixed reference position (eyes centered, rotation corrected)
6. Corrects EXIF orientation (handles rotated camera photos)
7. Normalizes color and lighting across all frames (white balance, histogram EQ, Reinhard transfer)
8. Renders cross-dissolve transitions between photos
9. Encodes to H.264 MP4 via FFmpeg (with frame-only fallback if FFmpeg unavailable)

### Key user-facing features
- Configurable output size, FPS, hold duration, transition duration
- Optional color normalization (checkbox in UI)
- Progress bar with stage-by-stage status messages
- Save dialog for the final video file
- Automatic folder opening after save

---

## 2. Architecture — Pipeline Stages

```
┌─────────────────────────────────────────────────────────────────────┐
│                    TimelapseGenerator (orchestrator)                 │
│                                                                     │
│  Stage 1: TimelapseDataService.loadFramesForPerson()               │
│     └─ SQL query → filter → dedup → sort → time-window filter      │
│                                                                     │
│  Stage 2: TimelapseFaceAligner.alignFrames()                       │
│     └─ EXIF fix → landmark similarity transform → aligned PNGs     │
│                                                                     │
│  Stage 3: TimelapseColorNormalizer.normalizeSequence()             │
│     └─ White balance → histogram EQ → Reinhard Lab transfer        │
│                                                                     │
│  Stage 4: TimelapseRenderer.renderSequence()                       │
│     └─ Hold frames + cross-dissolve transitions → output PNGs      │
│                                                                     │
│  Stage 5: TimelapseEncoder.encode()                                │
│     └─ FFmpeg H.264 encoding → MP4 file                            │
└─────────────────────────────────────────────────────────────────────┘
```

All intermediate frames are written as PNG files to disk. Each stage reads from and/or overwrites files in the `aligned/` directory, except Stage 4 which writes to `rendered/`.

### Directory structure (at runtime)
```
~/.labeling-vector/face-data/timelapse/
  └── timelapse_cluster_{ID}/
        ├── aligned/
        │     ├── frame_00000.png   ← aligned, color-normalized face
        │     ├── frame_00001.png
        │     └── ...
        ├── rendered/
        │     ├── out_000000.png    ← final frames with transitions
        │     ├── out_000001.png
        │     └── ...
        └── timelapse_{PersonName}.mp4
```

---

## 3. Source Files — Detailed Descriptions

All timelapse source files live in:  
`src/main/java/com/labelingvector/timelapse/`

### 3.1 TimelapseGenerator.java (216 lines)
**Role**: Main orchestrator. Coordinates all 5 stages, manages work directories, reports progress.

**Key constants**:
| Constant | Value | Purpose |
|---|---|---|
| `DEFAULT_OUTPUT_SIZE` | 768 | Square output frame size in pixels |
| `DEFAULT_FPS` | 30 | Video frame rate |
| `DEFAULT_HOLD_DURATION` | 0.6s | How long each photo is shown at full opacity |
| `DEFAULT_TRANSITION_DURATION` | 0.7s | Duration of cross-dissolve between photos |

**Configuration** (fluent setter API):
- `setOutputSize(int)` — frame dimensions (square)
- `setFps(int)` — output video FPS
- `setHoldDuration(float)` — seconds each photo is held
- `setTransitionDuration(float)` — seconds for cross-dissolve
- `setColorNormalization(boolean)` — enable/disable color normalization
- `setProgressCallback(Consumer<TimelapseProgress>)` — UI progress reporting

**Flow**:
1. Creates `aligned/` and `rendered/` subdirectories
2. Calls `TimelapseDataService.loadFramesForPerson()` for frame list
3. Calls `TimelapseFaceAligner.alignFrames()` → writes to `aligned/`
4. If color normalization enabled: reads `aligned/` PNGs, normalizes, overwrites
5. Calls `TimelapseRenderer.renderSequence()` → writes to `rendered/`
6. Calls `TimelapseEncoder.encodeWithFallback()` → writes MP4
7. Returns path to MP4 (or `rendered/` dir if FFmpeg unavailable)

---

### 3.2 TimelapseDataService.java (228 lines)
**Role**: Stage 1 — loads face data from SQLite, filters, deduplicates, time-window limits.

**Database query**: Reads from `face_images` table (created by face recognition pipeline):
```sql
SELECT face_id, image_path, bbox_x1, bbox_y1, bbox_x2, bbox_y2,
       confidence, crop_path, landmarks, photo_timestamp
FROM face_images WHERE cluster_id = ? AND embedding IS NOT NULL
```

**Filter pipeline** (applied in order):
1. **Quality filter**: Skip faces where `bbox width < 60px` or `confidence < 0.65`
2. **Per-image dedup**: If same source image has multiple faces of this person, keep the largest
3. **Chronological sort**: By `photo_timestamp` (nulls pushed to end)
4. **Time-window filter**: Max 3 images per 1-hour sliding window

**Time-window algorithm**:
```
windowStart = null, windowCount = 0
for each frame (chronological):
    if no timestamp → always keep
    if timestamp > windowStart + 1 hour → new window, reset count to 1
    else if count < MAX_PER_HOUR (3) → keep, increment count
    else → skip (burst photo)
```
This prevents events with 50 photos from dominating the timelapse. Only the first 3 per hour are kept.

**Key constants**:
| Constant | Value | Purpose |
|---|---|---|
| `MIN_FACE_WIDTH` | 60 px | Skip tiny face detections |
| `MIN_CONFIDENCE` | 0.65 | Skip low-confidence detections |
| `MAX_PER_HOUR` | 3 | Max frames per 1-hour time window |

**TimelapseFrame** data class:
- `faceId`, `imagePath`, `bboxX1/Y1/X2/Y2`, `confidence`, `cropPath`
- `landmarks`: `float[5][2]` — 5-point face landmarks (left eye, right eye, nose, left mouth, right mouth). Parsed from 40-byte BLOB (10 little-endian floats).
- `timestamp`: `LocalDateTime`, parsed from ISO format or `yyyy:MM:dd HH:mm:ss` EXIF format

**Timestamp parsing**: Tries ISO 8601 first, then EXIF colon-separated format. Returns null on failure (frame still included but timestamp-less).

---

### 3.3 TimelapseFaceAligner.java (390 lines)
**Role**: Stage 2 — transforms each source photo so the face is centered, upright, and at a consistent scale.

**Two alignment paths**:

#### Path A: Landmark-based alignment (preferred)
When 5-point landmarks are available, computes a **similarity transform** (rotation + uniform scale + translation) that maps the detected eye positions to fixed reference positions in the output frame.

**Reference eye positions** (fractions of output size):
- Left eye: (0.38, 0.42)
- Right eye: (0.62, 0.42)

Eyes at 42% down from top → face center (nose/mouth area) lands near vertical center of output.

**Math**: Given source eye positions `(slx, sly)` and `(srx, sry)`:
```
srcAngle = atan2(sry - sly, srx - slx)
dstAngle = atan2(dry - dly, drx - dlx)  // typically 0 (horizontal)
rotation = dstAngle - srcAngle
scale = dstEyeDist / srcEyeDist
a = scale * cos(rotation),  b = scale * sin(rotation)
tx = dstLeftEyeX - a * srcLeftEyeX + b * srcLeftEyeY
ty = dstLeftEyeY - b * srcLeftEyeX - a * srcLeftEyeY
AffineTransform = [a, b, -b, a, tx, ty]
```

#### Path B: Bounding box fallback
When landmarks are missing (old DB entries), center-crops around the face bbox center. Face fills ~55% of the output. Slight upward nudge (5% of face size) to account for bbox center being mouth-level.

#### EXIF orientation handling
`applyExifOrientation(BufferedImage, File)`:
- Reads EXIF orientation tag using `metadata-extractor` library
- Handles all 8 EXIF orientation values (rotations, flips, transpositions)
- Applied **before** alignment so landmark/bbox coordinates match the upright image

**Key constants**:
| Constant | Value | Purpose |
|---|---|---|
| `DETECT_MAX_DIM` | 1280 | Must match FacePipeline subsampling threshold |
| `REF_LEFT_EYE_X/Y` | 0.38, 0.42 | Left eye target position (fraction of output) |
| `REF_RIGHT_EYE_X/Y` | 0.62, 0.42 | Right eye target position |

**Scale factor computation**: Face detection runs on subsampled images (max 1280px on longest side). The `computeScaleFactor()` method computes the integer subsample factor to map DB coordinates back to original full-resolution coordinates.

---

### 3.4 TimelapseColorNormalizer.java (420 lines)
**Role**: Stage 3 — makes all frames look like they were shot under the same lighting conditions.

**Three-step normalization pipeline**:

#### Step 1: Gray-world white balance
- Computes average R, G, B in the **face region** (center 50% of frame)
- Scales each channel so the average converges to neutral gray
- Corrects warm/cool color casts from different lighting
- Scale factors clamped to [0.7, 1.4] to prevent extreme correction

#### Step 2: Adaptive histogram equalization (CLAHE-lite)
- Builds luminance histogram from the face region
- Computes CDF (cumulative distribution function)
- Applies equalized lookup table **blended 40/60** with original (mild correction)
- Brings underexposed and overexposed frames to consistent brightness

#### Step 3: Reinhard color transfer (Lab space)
- Converts pixels to CIE Lab color space
- Computes mean and std-dev of L, a, b channels in the face region
- Target statistics = **median** across all frames (no single frame dominates)
- For each pixel: `newChannel = (channel - srcMean) * (tgtStd / srcStd) + tgtMean`
- Scale factors clamped to [0.5, 2.0]
- Feathered: full correction in face region, 30% correction at edges

**Face region**: `x: [W/4, 3W/4], y: [0.2H, 0.7H]` — center 50% width, top-center 50% height.

**Color space conversions**: Full sRGB ↔ linear RGB ↔ XYZ (D65) ↔ CIE Lab pipeline implemented from scratch (no external library).

---

### 3.5 TimelapseRenderer.java (173 lines)
**Role**: Stage 4 — produces the final frame sequence with smooth transitions.

**Output structure** for N photos:
```
[Photo 1 held] [Transition 1→2] [Photo 2 held] [Transition 2→3] ... [Photo N held]
```

**Frame counts** (at 30fps, 0.6s hold, 0.7s transition):
- Hold: 18 frames per photo
- Transition: 21 frames per pair
- Total for 100 photos: 18 + 99 × (21 + 18) = 3879 frames = ~129 seconds

**Cross-dissolve**: Per-pixel linear blend:
```
result = (1 - alpha) * frameA + alpha * frameB
alpha = (t + 1) / (transFrames + 1)  // range (0, 1) exclusive
```

Output frames written as `out_000000.png`, `out_000001.png`, etc.

---

### 3.6 TimelapseEncoder.java (226 lines)
**Role**: Stage 5 — encodes PNG frames to H.264 MP4 using external FFmpeg process.

**FFmpeg detection**: Searches in order:
1. `ffmpeg` on PATH
2. WinGet links directory
3. Chocolatey bin
4. `C:\ffmpeg\bin\`, `C:\tools\ffmpeg\bin\`
5. WinGet package directories (recursive scan)

Caches the resolved path in a `volatile` static field.

**Encoding command**:
```
ffmpeg -y -framerate 30 -i {renderDir}/out_%06d.png
       -c:v libx264 -pix_fmt yuv420p -crf 18 -preset medium
       -movflags +faststart {output}.mp4
```

**Fallback**: If FFmpeg is not found, logs the manual command and returns `false`. The generator then returns the `rendered/` directory path so the user can access the frames.

**Constants**:
| Constant | Value | Purpose |
|---|---|---|
| `DEFAULT_CRF` | 18 | Quality (lower = better, 18 is visually lossless) |
| `TIMEOUT_SECONDS` | 300 | Max wait for FFmpeg process |

---

## 4. UI Integration

### MainController.java — `onGenerateTimelapse()` method (~200 lines)

**Entry point**: Button click handler on the face recognition tab.

**Dialog** (JavaFX `Dialog<ButtonType>` with `GridPane`):
| Control | Type | Default | Range |
|---|---|---|---|
| Output size (px) | Spinner<Integer> | 768 | 256–1920 (step 128) |
| FPS | Spinner<Integer> | 30 | 10–60 (step 5) |
| Hold duration (s) | Spinner<Double> | 0.6 | 0.05–2.0 (step 0.05) |
| Transition duration (s) | Spinner<Double> | 0.7 | 0.1–2.0 (step 0.05) |
| Color normalization | CheckBox | ✓ checked | — |

**Threading**: Generation runs on a background `Thread` via JavaFX `Task<Path>`. Progress updates are marshalled to the FX thread via `Platform.runLater()`.

**Post-generation**:
- If MP4: shows a `FileChooser` save dialog, copies video, opens containing folder
- If frames only (no FFmpeg): shows an info alert with "Open Folder" button
- If failed: shows error alert

**Work directory**: `~/.labeling-vector/face-data/timelapse/`

---

## 5. Dependencies

| Library | Version | Purpose |
|---|---|---|
| `metadata-extractor` | 2.19.0 | EXIF orientation reading |
| `commons-imaging` | 1.0-alpha3 | Additional image metadata |
| `slf4j` + `logback` | 2.0.9 / 1.4.14 | Logging |
| FFmpeg (external) | any | Video encoding (optional) |

No additional Maven dependencies were added for the timelapse feature. All image processing (color space conversion, affine transforms, histogram equalization, optical flow) is implemented from scratch using `java.awt` and `java.awt.image`.

---

## 6. Key Design Decisions

### Why overwrite aligned frames in place?
Stages 2, 3 all write to the same `aligned/` directory. This saves disk space (no copies of large PNGs) and simplifies the pipeline — each stage reads, processes, and overwrites. The renderer (Stage 4) reads the final state.

### Why median for target color statistics?
Using the **median** across all frames (not mean) prevents a single outlier frame (e.g., very dark or very warm) from skewing the target. The median is robust to outliers.

### Why 42% eye position (not 35% or 50%)?
- **35%** (original): Too high — leaves too much empty space above the head, face appears in the upper third
- **50%**: Too low — eyes at center means forehead is above center, chin/neck below, looks bottom-heavy
- **42%**: Eyes slightly above center → the full face (forehead to chin) spans the vertical center of the frame. Visually balanced.

### Why max 3 per hour?
Events like birthday parties or weddings can generate 20-50 photos in one hour. Without the time-window filter, these dominate the timelapse (50 frames from one party vs. 1 frame from each other month). The 3-per-hour limit preserves event representation while preventing domination.

### Why 5-point similarity transform (not affine or projective)?
The similarity transform (4 DOF: rotation, scale, tx, ty) is the right choice because:
- It preserves face proportions (no shearing or perspective distortion)
- Two eye positions give exactly 4 constraints → unique solution
- Small head tilts are corrected without distorting the face shape

---

## 7. Data Flow — From Database to Video

```
face_images table (SQLite)
    │
    ▼
TimelapseDataService.loadFramesForPerson()
    │  → quality filter (min size, min confidence)
    │  → per-image dedup (keep largest face)
    │  → chronological sort
    │  → time-window filter (max 3 per hour)
    │
    ▼
List<TimelapseFrame> (chronological, deduplicated)
    │
    ▼
TimelapseFaceAligner.alignFrames()
    │  → for each frame:
    │      1. Read source image from disk
    │      2. Apply EXIF orientation fix
    │      3. Compute scale factor (DB coords → full-res coords)
    │      4. Similarity transform (eyes → reference positions)
    │         OR bbox center-crop fallback
    │      5. Write aligned PNG to aligned/frame_NNNNN.png
    │
    ▼
aligned/frame_00000.png ... frame_NNNNN.png
    │
    ▼
TimelapseColorNormalizer.normalizeSequence()
    │  → Step 1: Gray-world white balance (per frame)
    │  → Step 2: Adaptive histogram equalization (per frame)
    │  → Step 3: Reinhard Lab color transfer (all frames → median target)
    │  → Overwrite aligned PNGs in place
    │
    ▼
aligned/frame_00000.png ... frame_NNNNN.png (color-normalized)
    │
    ▼
TimelapseRenderer.renderSequence()
    │  → Hold frames (18 per photo at 30fps/0.6s)
    │  → Cross-dissolve transitions (21 per pair at 30fps/0.7s)
    │  → Write rendered/out_000000.png ... out_NNNNNN.png
    │
    ▼
rendered/out_000000.png ... out_NNNNNN.png
    │
    ▼
TimelapseEncoder.encode()
    │  → FFmpeg H.264 → timelapse_{name}.mp4
    │  → OR fallback: frames stay on disk, user gets directory path
    │
    ▼
timelapse_{PersonName}.mp4
```

---

## 8. Testing Notes

### How to test
1. Launch the application
2. Load a photo folder with face detection already run
3. Select a person cluster in the face tab
4. Click "Generate Timelapse"
5. Adjust settings in the dialog (or keep defaults)
6. Click OK → watch progress bar
7. Save dialog appears → choose save location

### What to verify
- **EXIF orientation**: Photos from smartphones should appear upright (not rotated 90°)
- **Face centering**: Face should be vertically and horizontally centered in each frame
- **Color consistency**: Frames from different lighting conditions should look similar
- **Time-window filter**: Check logs for "Time-window filter: kept X of Y" — burst events should be capped
- **Smooth transitions**: Cross-dissolves between frames should be smooth, no artifacts

### Log tags
- `[TIMELAPSE]` — Generator orchestrator
- `[TIMELAPSE-DATA]` — Data loading and filtering
- `[TIMELAPSE-ALIGN]` — Face alignment
- `[TIMELAPSE-COLOR]` — Color normalization
- `[TIMELAPSE-RENDER]` — Frame rendering
- `[BURST-ANIM]` — Burst optical flow interpolation
- `[TIMELAPSE-ENC]` — Video encoding

---

## 9. Burst Micro-Animation (NEW)

### Overview
Photos taken within 5 seconds of each other (burst sequences) are automatically detected and animated using **optical flow frame interpolation**. Instead of a static hold + cross-dissolve, burst groups produce smooth micro-animations showing natural motion — blinks, smile changes, slight head turns.

### How it works

#### 1. Burst Detection (`TimelapseDataService`)
After chronological sorting, consecutive frames with timestamps ≤5 seconds apart are assigned the same `burstGroupId`. This runs **before** the time-window filter, and burst frames are always preserved (exempt from the max-3-per-hour cap).

```
BURST_THRESHOLD_SECONDS = 5

For consecutive frames A, B:
  if gap(A.timestamp, B.timestamp) ≤ 5s → same burst group
  else → different groups
```

#### 2. Optical Flow Computation (`TimelapseBurstAnimator`)
For each pair of consecutive burst photos, a **pyramid Lucas-Kanade** dense optical flow is computed:

- **3-level Gaussian pyramid** (full → half → quarter resolution)
- **Lucas-Kanade solver** at each level: 7×7 window, 5 iterations
- Flow is initialized at the coarsest level, then upsampled and refined at each finer level
- The flow field `F[y][x] = (dx, dy)` describes per-pixel motion from frame A to frame B

**Why this works well**: The aligned face frames have eyes at fixed positions, so the flow vectors are small (typically <10 pixels) — ideal for Lucas-Kanade's local assumption.

**Math for Lucas-Kanade at each pixel**:
```
Minimize: Σ_window (Ix·u + Iy·v + It)²
Solution: [u,v] = (AᵀA)⁻¹ Aᵀb
where A = [Ix, Iy] per pixel, b = -It
Ix, Iy = spatial gradients, It = temporal gradient
```

#### 3. Frame Interpolation
For each burst pair (A, B), 5 intermediate frames are generated at times t = 1/6, 2/6, ..., 5/6:

```
For each pixel (x, y) at time t:
  1. Warp A forward:  sample A at (x + t·Fx, y + t·Fy)
  2. Warp B backward: sample B at (x - (1-t)·Fx, y - (1-t)·Fy)
  3. Blend: result = (1-t)·warpedA + t·warpedB
```

Bilinear interpolation is used for sub-pixel sampling in both grayscale (flow) and color (warping).

#### 4. Integration into Renderer
The `TimelapseRenderer` receives burst group IDs alongside aligned frame paths. When it encounters a burst group:
- Collects all frames in the group
- Calls `TimelapseBurstAnimator.interpolateBurst()` to produce the animated sequence
- Adds a normal cross-dissolve transition **out** of the burst to the next non-burst frame

For non-burst frames, the normal hold + cross-dissolve pattern is used.

#### Frame output for a 3-photo burst:
```
[photo1] [interp_1→2 × 5] [photo2] [interp_2→3 × 5] [photo3]
= 3 originals + 10 interpolated = 13 frames total
```

### Key Constants
| Constant | Value | Location | Purpose |
|---|---|---|---|
| `BURST_THRESHOLD_SECONDS` | 5 | TimelapseDataService | Max gap to be considered same burst |
| `INTERP_FRAMES` | 5 | TimelapseBurstAnimator | Intermediate frames per pair |
| `PYRAMID_LEVELS` | 3 | TimelapseBurstAnimator | Multi-scale flow levels |
| `LK_WINDOW_RADIUS` | 7 | TimelapseBurstAnimator | Lucas-Kanade window (15×15) |
| `LK_ITERATIONS` | 5 | TimelapseBurstAnimator | Refinement iterations per level |

### Data flow through burst pipeline
```
TimelapseDataService:
  burstGroupId assigned to TimelapseFrame
      ↓
TimelapseFaceAligner:
  burstGroupId preserved in alignedBurstGroupIds[]
      ↓
TimelapseGenerator:
  retrieves burstGroupIds via aligner.getAlignedBurstGroupIds()
      ↓
TimelapseRenderer:
  passes burst groups to TimelapseBurstAnimator.interpolateBurst()
      ↓
TimelapseBurstAnimator:
  optical flow → warp → blend → interpolated PNG frames
```

---

## 10. Known Limitations & Future Work

### Current limitations
1. **Single face per frame**: If the person appears multiple times in one photo (e.g., mirror), only the largest detection is used
2. **No manual ordering**: Frame order is purely chronological — no way to reorder or exclude specific frames in the UI
3. **No audio**: Output is silent video only
4. **Optical flow artifacts**: At occlusion boundaries (hair edges, ears appearing), the Lucas-Kanade flow may produce slight smearing. This is rare for small burst motions but can happen with larger head turns
5. **Symmetric flow assumption**: Backward flow is estimated as -forward flow, which is approximate. A bidirectional flow computation would be more accurate but doubles computation time

---

## 11. File Summary

| File | Lines | Stage | Purpose |
|---|---|---|---|
| `TimelapseGenerator.java` | ~230 | — | Pipeline orchestrator |
| `TimelapseDataService.java` | ~270 | 1 | Data loading, filtering, burst detection, dedup, time-window |
| `TimelapseFaceAligner.java` | ~400 | 2 | EXIF fix, similarity transform alignment, burst ID tracking |
| `TimelapseColorNormalizer.java` | 420 | 3 | White balance, histogram EQ, Reinhard transfer |
| `TimelapseRenderer.java` | ~250 | 4 | Hold + cross-dissolve + burst animation dispatch |
| `TimelapseBurstAnimator.java` | ~380 | 4b | Optical flow computation + frame interpolation |
| `TimelapseEncoder.java` | 226 | 5 | FFmpeg H.264 encoding |
| `MainController.java` | ~200* | UI | Settings dialog, threading, save dialog |

*Only the `onGenerateTimelapse()` method and related code (~200 lines at end of file).

**Total timelapse-specific code**: ~2,376 lines (7 classes) + ~200 lines UI integration.

---

## 12. Build & Run

```powershell
# Build and launch (Maven on Windows)
C:\tools\apache-maven-3.9.6\bin\mvn.cmd javafx:run

# Or build only
C:\tools\apache-maven-3.9.6\bin\mvn.cmd compile
```

**Requirements**: Java 17, JavaFX 21, Maven 3.9.6, FFmpeg (optional, for video encoding).

---

*End of Timelapse Handover Document*
