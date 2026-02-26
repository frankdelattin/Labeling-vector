# Handover: Burst Animation Fix — Detailed Status & Next Steps

**Date**: 2026-02-26
**Status**: IN PROGRESS — two critical issues remain before burst animation works end-to-end.

---

## 1. What We're Building

A timelapse video generator for face photos. When a person has multiple photos taken within 5 seconds of each other (a "burst"), we generate smooth optical-flow-interpolated micro-animations between those frames instead of static hold + cross-dissolve transitions.

## 2. What Works Already

The complete timelapse pipeline is functional:
- **Data loading** → face alignment → color normalization → frame rendering → FFmpeg encoding → MP4 output
- The burst animation code (`TimelapseBurstAnimator`) is written and integrated into `TimelapseRenderer` and `TimelapseGenerator`
- Burst detection logic in `TimelapseDataService` correctly groups consecutive frames ≤5s apart
- All code compiles cleanly

**Git state**: Branch `face-recognition`, latest commits pushed to origin. Tag `timelapse-v1` marks the pre-burst state.

---

## 3. The Two Critical Issues (WHY burst animation didn't appear)

### Issue A: No Timestamps in Database → No Burst Detection

**Root cause**: The face database (`Testset_Frank_faces.db`) was created before the `photo_timestamp` and `landmarks` columns were added to the schema. The face detection pipeline (`FacePipeline.java`) has a migration that adds these columns, but it only runs when `FacePipeline.initialize()` is called — which happens at face detection time, NOT at timelapse generation time.

**Database location**: `C:\Users\frank\.labeling-vector\face-data\Testset_Frank_faces.db`

**Current DB schema** (BEFORE fix):
```sql
CREATE TABLE face_images (
    face_id INTEGER PRIMARY KEY AUTOINCREMENT,
    image_path TEXT NOT NULL,
    bbox_x1 INTEGER NOT NULL, bbox_y1 INTEGER NOT NULL,
    bbox_x2 INTEGER NOT NULL, bbox_y2 INTEGER NOT NULL,
    confidence REAL NOT NULL,
    crop_path TEXT,
    embedding BLOB,
    cluster_id INTEGER,
    created_at TEXT NOT NULL DEFAULT (datetime('now'))
);
-- MISSING: landmarks BLOB
-- MISSING: photo_timestamp TEXT
```

**What was fixed already** (in `TimelapseDataService.java`):
1. Constructor now calls `ensureSchemaColumns()` which runs `ALTER TABLE ADD COLUMN` for both missing columns (safe if they already exist)
2. `loadFramesForPerson()` now dynamically checks which columns exist with `PRAGMA table_info` and builds the SELECT query accordingly — won't crash on old DBs
3. New `backfillTimestamps()` method reads EXIF timestamps from the original images when `photo_timestamp` is NULL in the DB
4. Timestamps are resolved via: EXIF → filename pattern (`20240405_201343`) → file modification time

**Status**: ✅ Schema migration code written. ✅ Timestamp backfill code written. ⚠️ NOT YET TESTED.

### Issue B: Face Detection Ran on Low-Res Thumbnails, Not Original Photos

**Root cause**: The user's photo folder `C:\Users\frank\Downloads\Testset Frank\` contains original `.heic` files (high-res, e.g., 4032×3024). A previous processing step created `.agenda-diary/thumbnails/` with low-res JPEG thumbnails (~200px, ~6-12KB each) named with MD5 hashes (e.g., `1031448c3b8716e0ea572b662ca18079.jpg`).

Face detection was run on these **thumbnails**, so `face_images.image_path` in the DB points to:
```
C:\Users\frank\Downloads\Testset Frank\.agenda-diary\thumbnails\1031448c3b8716e0ea572b662ca18079.jpg
```

The timelapse aligner (`TimelapseFaceAligner`) then loads these tiny thumbnails as the source image — producing a terrible quality timelapse.

**What was fixed already** (in `TimelapseDataService.java`):
1. New `resolveOriginalImages()` method detects `.agenda-diary/thumbnails/` paths
2. Navigates up to the parent photo folder (`C:\Users\frank\Downloads\Testset Frank\`)
3. Scans for original image files (`.heic`, `.jpg`, `.png`, etc.)
4. Reads XMP sidecar files (e.g., `1031448c3b8716e0ea572b662ca18079.xmp`) for `<xmp:CreateDate>` timestamps
5. Matches each thumbnail to the closest original by timestamp (within 60 seconds tolerance)
6. Sets `frame.originalImagePath` to the resolved original path
7. New `getBestImagePath()` method on `TimelapseFrame` returns `originalImagePath` if available, else `imagePath`

**XMP sidecar format** (each thumbnail has one):
```xml
<xmp:CreateDate>2026-02-01T17:55:30.649</xmp:CreateDate>
```

**Original filenames** follow the pattern `YYYYMMDD_HHMMSS.heic` (e.g., `20240405_201343.heic`), so timestamps can also be parsed from the filename directly.

**Status**: ✅ Resolution code written. ⚠️ NOT YET TESTED.

---

## 4. THE CRITICAL UNFINISHED WORK — What Must Be Done Next

### Step 1: Fix `TimelapseFaceAligner` to Use Original Images (BLOCKING)

**File**: `c:\Users\frank\CascadeProjects\Timelapse\src\main\java\com\labelingvector\timelapse\TimelapseFaceAligner.java`

**Current code (line 84)**:
```java
File imageFile = Path.of(frame.imagePath).toFile();
```

**Must change to**:
```java
File imageFile = Path.of(frame.getBestImagePath()).toFile();
```

**BUT THIS IS NOT ENOUGH.** There is a critical scale factor problem:

#### The Scale Factor Problem (MOST IMPORTANT)

The `computeScaleFactor()` method in the aligner (line 227-233) works like this:
```java
private float computeScaleFactor(int origW, int origH) {
    int subsample = 1;
    while (origW / subsample > DETECT_MAX_DIM || origH / subsample > DETECT_MAX_DIM) {
        subsample++;
    }
    return (float) subsample;
}
```

This assumes the bbox/landmark coordinates in the DB were computed on a **subsampled version of the same image** that was loaded. The formula: "if original is 4032px wide and DETECT_MAX_DIM is 1280, subsample=4, so multiply bbox coords by 4 to get full-res coords."

**The problem**: Face detection was run on THUMBNAILS (~200px), not on subsampled originals. The bbox/landmark coordinates in the DB are relative to the **thumbnail pixel dimensions**. If we load the original high-res image (4032px), the current `computeScaleFactor()` would compute subsample=4 (to get from 4032 to ≤1280), giving scaleFactor=4. But the bbox coords need to be scaled from ~200px to 4032px, which is a factor of ~20x.

**The fix must**:
1. Load BOTH the thumbnail and the original image
2. Compute `scaleFactor = originalWidth / thumbnailWidth` (not using `DETECT_MAX_DIM`)
3. OR: Load the thumbnail to get its dimensions, compute the ratio to the original, and multiply that by the existing scale factor

**Concrete approach**:
```java
// In alignFrames(), for each frame:
File imageFile;
float extraScale = 1.0f;

if (frame.originalImagePath != null) {
    // We have the original high-res image
    imageFile = Path.of(frame.originalImagePath).toFile();
    
    // But bbox coords are relative to the thumbnail, not the original.
    // We need to know the thumbnail dimensions to compute the correct scale.
    File thumbFile = Path.of(frame.imagePath).toFile();
    BufferedImage thumbImg = ImageIO.read(thumbFile);
    if (thumbImg != null) {
        int thumbW = thumbImg.getWidth();
        thumbImg.flush(); // Don't keep in memory
        
        // After loading the original and applying EXIF orientation:
        // extraScale = originalWidth / thumbnailWidth
        // This replaces the DETECT_MAX_DIM-based scale factor
    }
} else {
    imageFile = Path.of(frame.imagePath).toFile();
}
```

**Alternative simpler approach**: Load the thumbnail dimensions from a quick `ImageIO.read()`, compute ratio to original, and use that as the scale factor directly. The `computeScaleFactor()` based on `DETECT_MAX_DIM` should be **completely bypassed** when `originalImagePath` is set, because the detection coordinates are relative to the thumbnail, not a subsampled original.

**Key formula**:
```
When originalImagePath is set:
    scaleFactor = (original image width after EXIF rotation) / (thumbnail width)
    
When originalImagePath is NOT set (normal case):
    scaleFactor = computeScaleFactor(origW, origH)  // existing logic
```

**IMPORTANT**: HEIC images need special handling. `ImageIO.read()` may not be able to read `.heic` files directly. The existing codebase has `ImageUtils.loadHeicImage()` which converts via ImageMagick or Windows BitmapDecoder. The aligner may need to use this for HEIC originals. Check `c:\Users\frank\CascadeProjects\Timelapse\src\main\java\com\labelingvector\util\ImageUtils.java` for the HEIC loading utility.

### Step 2: Handle HEIC Image Loading in Aligner

The original photos are `.heic` format. Standard `ImageIO.read()` cannot read HEIC. The project has `ImageUtils` with HEIC support:
- `ImageUtils.loadImage(Path)` — loads any image including HEIC
- `ImageUtils.loadHeicImage(Path)` — HEIC-specific loader using ImageMagick or PowerShell BitmapDecoder

The aligner currently uses `ImageIO.read()` directly. When loading originals (which are `.heic`), this must be changed to use the HEIC-aware loader.

### Step 3: Compile and Test

After fixing the aligner:
1. `mvn compile` from `C:\tools\apache-maven-3.9.6\bin\mvn.cmd compile` (cwd: `C:\Users\frank\CascadeProjects\Timelapse`)
2. `mvn javafx:run` to launch the app
3. Go to Faces tab → select Fran (cluster 1) → Generate Timelapse
4. Watch logs for:
   - `[TIMELAPSE-DATA] Resolved N thumbnail paths to original high-res images` — confirms resolution works
   - `[TIMELAPSE-DATA] Backfilled N timestamps from EXIF/file metadata` — confirms timestamps work
   - `[TIMELAPSE-DATA] Detected N burst groups (M photos within 5s threshold)` — confirms bursts detected
   - `[TIMELAPSE-RENDER] Rendering burst group N (M photos) with optical flow interpolation` — confirms burst animation runs
5. Check the output MP4 for:
   - High resolution faces (not blurry/pixelated thumbnails)
   - Visible micro-animations in burst sequences (subtle movement between near-duplicate photos)

### Step 4: Git Commit

Commit with message like: `Fix: resolve original images from thumbnails, backfill timestamps, fix scale factor for high-res alignment`

---

## 5. File Inventory — Current State of Each File

### Modified in this session (uncommitted changes):

| File | Lines | Status | What Changed |
|---|---|---|---|
| `TimelapseDataService.java` | 585 | ✅ Modified, compiles | Added schema migration, thumbnail→original resolution, timestamp backfill, `getBestImagePath()`, `originalImagePath` field |

### Must be modified next:

| File | Lines | Status | What Must Change |
|---|---|---|---|
| `TimelapseFaceAligner.java` | 406 | ⚠️ NEEDS FIX | Line 84: use `getBestImagePath()`, fix scale factor for thumbnail→original mapping, add HEIC loading support |

### Already complete (from previous session):

| File | Lines | Status | Purpose |
|---|---|---|---|
| `TimelapseBurstAnimator.java` | ~380 | ✅ Complete | Optical flow (pyramid Lucas-Kanade) + frame interpolation |
| `TimelapseRenderer.java` | 253 | ✅ Complete | Burst-aware rendering, dispatches to BurstAnimator |
| `TimelapseGenerator.java` | 231 | ✅ Complete | Passes burst group IDs through pipeline |
| `TimelapseColorNormalizer.java` | 420 | ✅ Complete | White balance, histogram EQ, Reinhard transfer |
| `TimelapseEncoder.java` | 226 | ✅ Complete | FFmpeg H.264 encoding |

### Reference files (not modified, but important):

| File | Purpose |
|---|---|
| `FacePipeline.java` (822 lines) | Face detection pipeline. `MAX_DETECT_DIM = 1280`. `loadImageForDetection()` subsamples to ≤1280px. `saveFaceToDb()` saves landmarks + timestamps for NEW detections. |
| `ImageUtils.java` (482 lines) | HEIC loading via ImageMagick/PowerShell. `loadImage()`, `loadHeicImage()`, `loadThumbnail()` |
| `MainController.java` (1851 lines) | UI entry point. `onGenerateTimelapse()` at line 1655. Face cluster list at line 1548. |

---

## 6. Database Details

### Face DB: `C:\Users\frank\.labeling-vector\face-data\Testset_Frank_faces.db`

**Cluster 1** = Fran (the test person). Has 20 faces. Person name was set by user via UI rename.

**DB schema** (after our migration adds the columns):
```sql
face_images:
    face_id, image_path, bbox_x1, bbox_y1, bbox_x2, bbox_y2,
    confidence, crop_path, embedding, cluster_id, created_at,
    landmarks (BLOB, NULL for this old DB),
    photo_timestamp (TEXT, NULL for this old DB)
    
face_clusters:
    cluster_id, person_name, face_count, centroid, created_at, updated_at
```

**Key fact**: For this specific database, `landmarks` and `photo_timestamp` are ALL NULL because the DB was created before those columns existed. The timestamp backfill in `TimelapseDataService` handles this by reading EXIF from the original images.

**image_path values** point to: `C:\Users\frank\Downloads\Testset Frank\.agenda-diary\thumbnails\{md5hash}.jpg`

### Agenda-Diary DB: `C:\Users\frank\Downloads\Testset Frank\.agenda-diary\agenda-diary.db`

This is a separate DB from a different tool. Contains a `photos` table with `file_path`, `file_name`, `timestamp` for the originals. **NOT USED by our code** — we resolve originals via XMP sidecar timestamps + filename timestamp parsing instead.

---

## 7. Photo Folder Structure

```
C:\Users\frank\Downloads\Testset Frank\
├── 20240404_223737.heic          ← Original high-res photos (HEIC format)
├── 20240405_201343.heic
├── 20240405_201623.heic
├── 20240405_224716.heic
├── 20240405_224728.heic          ← 12 seconds after previous = NOT a burst
├── ... (hundreds more)
└── .agenda-diary/
    ├── agenda-diary.db           ← Separate tool's DB (not used by timelapse)
    ├── cluster1_descriptions.md
    ├── reports/
    └── thumbnails/
        ├── 000433dc2b7ef210adcf10b16ee6810f.jpg  ← ~6-12KB low-res thumbnails
        ├── 000433dc2b7ef210adcf10b16ee6810f.xmp  ← XMP sidecar with CreateDate
        ├── 003674a3e63358becbe9449af327c6f6.jpg
        ├── 003674a3e63358becbe9449af327c6f6.xmp
        └── ... (one .jpg + .xmp pair per original photo)
```

**Thumbnail filenames**: MD5 hashes. We cannot reverse them. The XMP sidecars contain `<xmp:CreateDate>` which we match to the closest original by timestamp.

**Original filenames**: `YYYYMMDD_HHMMSS.heic` — timestamps parseable from filename via `DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")`.

**Burst potential**: Look at timestamps — some originals like `20240405_224716.heic` and `20240405_224728.heic` are 12 seconds apart (too far for 5s burst threshold). Whether Fran's specific 20 face photos contain any ≤5s pairs depends on the EXIF timestamps. The filename-based timestamps show second-level precision. If no bursts exist in this dataset, we may need to lower the threshold or test with a different dataset.

---

## 8. Pipeline Flow Diagram (with fixes applied)

```
TimelapseDataService.loadFramesForPerson(clusterId=1)
    │
    ├── ensureSchemaColumns()        ← Adds landmarks + photo_timestamp if missing
    ├── SELECT from face_images      ← Dynamic column list based on what exists
    ├── resolveOriginalImages()      ← Maps .agenda-diary/thumbnails/*.jpg → originals/*.heic
    │     └── Reads XMP sidecars for CreateDate, matches to closest original by timestamp
    ├── backfillTimestamps()         ← EXIF → filename → file mod time fallback chain
    ├── Quality filter (min 60px, min 0.65 confidence)
    ├── Dedup (keep largest face per source image)
    ├── Chronological sort
    ├── Burst detection (consecutive frames ≤5s → same burstGroupId)
    └── Time-window filter (max 3/hour, burst frames exempt)
         │
         ▼
TimelapseFaceAligner.alignFrames(frames)
    │
    ├── For each frame:
    │     ├── Load image from getBestImagePath()     ← TODO: change from imagePath
    │     ├── Handle HEIC loading                     ← TODO: add HEIC support
    │     ├── Apply EXIF orientation
    │     ├── Compute scale factor                    ← TODO: fix for thumbnail→original ratio
    │     ├── Scale landmarks/bbox by factor
    │     └── Similarity transform → aligned PNG
    │
    └── Track burstGroupIds for aligned frames
         │
         ▼
TimelapseColorNormalizer.normalizeSequence()
         │
         ▼
TimelapseRenderer.renderSequence(paths, burstGroupIds, outputDir)
    │
    ├── For burst groups: TimelapseBurstAnimator.interpolateBurst()
    │     └── Pyramid Lucas-Kanade optical flow → 5 interpolated frames per pair
    └── For non-burst: hold frames + cross-dissolve
         │
         ▼
TimelapseEncoder.encode() → FFmpeg → timelapse_Fran.mp4
```

---

## 9. Build & Run Commands

```powershell
# Compile only
C:\tools\apache-maven-3.9.6\bin\mvn.cmd compile
# (cwd: C:\Users\frank\CascadeProjects\Timelapse)

# Build and run
C:\tools\apache-maven-3.9.6\bin\mvn.cmd javafx:run

# Git
cd C:\Users\frank\CascadeProjects\Timelapse
git add -A
git commit -m "message"
git push origin face-recognition
```

**Requirements**: Java 17, JavaFX 21, Maven 3.9.6, FFmpeg (optional), SQLite.

---

## 10. Summary of What to Do

1. **Fix `TimelapseFaceAligner.java`** (the main remaining work):
   - Change line 84 to use `frame.getBestImagePath()` instead of `frame.imagePath`
   - Add HEIC image loading support (use `ImageUtils` or similar)
   - **Fix the scale factor**: when `originalImagePath` is set, compute `scaleFactor = originalDimension / thumbnailDimension` instead of using `DETECT_MAX_DIM`. The bbox/landmark coords in the DB are relative to the thumbnail (~200px), not a subsampled original.
   
2. **Compile and test** — look for the log messages listed in Step 3 above.

3. **If no bursts are found** in Fran's dataset (all photos >5s apart), consider:
   - Temporarily lowering `BURST_THRESHOLD_SECONDS` to e.g. 30 or 60 for testing
   - Or checking the actual timestamp gaps in the logs

4. **Git commit and push** when working.

---

*End of Handover Document*
