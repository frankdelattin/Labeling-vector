# Face Recognition Pipeline — Complete Handover Documentation

> **Date**: February 25, 2026  
> **Status**: Stable, well-functioning  
> **Project**: Labeling-vector (Timelapse branch)  
> **Path**: `C:\Users\frank\CascadeProjects\Timelapse`

---

## 1. Overview

The face recognition pipeline is a complete subsystem added to the Labeling-vector application. It detects faces in photos, generates face embeddings, clusters them by identity, and allows the user to name each person. Results are persisted in a SQLite database and exported as JSON sidecar files.

### What It Does

1. **Detects faces** in all photos using SCRFD (ONNX) — a lightweight, high-accuracy face detector.
2. **Aligns faces** to 112x112 using 5-point landmarks and an affine transform (ArcFace standard).
3. **Embeds faces** into 512-dimensional L2-normalized vectors using ArcFace R50 (ONNX).
4. **Clusters faces** by identity using agglomerative clustering with cosine distance + two-pass post-merge.
5. **Persists everything** in a per-folder SQLite database under `~/.labeling-vector/face-data/`.
6. **Displays results** in a dedicated "Faces" tab in the JavaFX UI.
7. **Exports metadata** as `.persons.json` sidecar files alongside each photo.

---

## 2. Architecture Diagram

```
┌──────────────────────────────────────────────────────────────────────┐
│                         MainController.java                          │
│  (UI orchestration, threading, face tab, rename dialog, sidecars)    │
│                                                                      │
│  onDetectFaces() ──┬── Load Cache (instant, DB-only)                │
│                    ├── Recluster (re-cluster from cached embeddings) │
│                    └── Reprocess (full pipeline from scratch)        │
└──────────┬───────────────────────────────────────────────────────────┘
           │
           ▼
┌──────────────────────────────────────────────────────────────────────┐
│                          FacePipeline.java                           │
│  (Pipeline orchestrator — phases, DB persistence, sidecar export)    │
│                                                                      │
│  processImages(paths)  → Phase 1: detect + Phase 2: embed/crop/save │
│  clusterAllFaces()     → Phase 3: load embeddings → cluster → save  │
│  reclusterFromCache()  → clear clusters → re-cluster from DB        │
│  loadClusters()        → SQL query with junk filter + min size      │
│  writeSidecarMetadata()→ .persons.json per image                    │
└──────────┬───────────────────────────────────────────────────────────┘
           │
     ┌─────┼──────────────┐
     ▼     ▼              ▼
┌─────────┐ ┌──────────┐ ┌────────────┐
│FaceDet. │ │FaceEmbed.│ │FaceCluster.│
│(SCRFD)  │ │(ArcFace) │ │(Agglom.)   │
│ONNX RT  │ │ONNX RT   │ │Pure Java   │
└─────────┘ └──────────┘ └────────────┘
     │           │              │
     ▼           ▼              ▼
  det_10g.onnx  w600k_r50.onnx  (no model)
  models/face/  models/face/
```

---

## 3. Source Files — Detailed Description

### 3.1 `com.labelingvector.face.FaceDetector` (452 lines)

**Purpose**: SCRFD face detector using ONNX Runtime.

- **Model**: `models/face/det_10g.onnx` (SCRFD-10G, ~16MB)
- **Input**: Any-size image, resized+padded to 640x640, normalized to `[0,1]` with mean subtraction
- **Output**: Bounding boxes, confidence scores, 5-point facial landmarks
- **Key constants**:
  - `INPUT_SIZE = 640` — SCRFD fixed input size
  - `FEAT_STRIDES = {8, 16, 32}` — feature pyramid strides
  - `NUM_ANCHORS = 2` — anchors per stride position
  - `DEFAULT_THRESHOLD = 0.5f` — detection confidence threshold
  - `NMS_IOU_THRESHOLD = 0.4f` — non-maximum suppression IoU
- **ONNX threading**: 2 intra-op threads (to avoid CPU contention with CLIP/PyTorch)
- **3D tensor handling**: Squeezes `[1,N,C]` output to `[N,C]` for models that output batch dimension
- **Face alignment**: Uses 5 ArcFace reference landmarks to compute a similarity transform, warps the detected face into a 112x112 aligned crop suitable for embedding

### 3.2 `com.labelingvector.face.FaceEmbedder` (176 lines)

**Purpose**: ArcFace R50 face embedding extractor using ONNX Runtime.

- **Model**: `models/face/w600k_r50.onnx` (ArcFace R50 trained on WebFace600K, ~167MB)
- **Input**: 112x112 aligned face image, BGR channel order, `[0,1]` normalized
- **Output**: 512-dim L2-normalized float vector
- **ONNX threading**: 2 intra-op threads
- **Static utility**: `cosineDistance(a, b)` — computes `1.0 - dot(a,b)` for pre-normalized vectors

### 3.3 `com.labelingvector.face.DetectedFace` (47 lines)

**Purpose**: Data class for a single detected face.

- **Fields**: `x1, y1, x2, y2` (bbox), `confidence`, `landmarks` (5 x [x,y]), `alignedFace` (112x112 BufferedImage for embedding), `cropFace` (original bbox crop for display)

### 3.4 `com.labelingvector.face.FaceClusterer` (445 lines)

**Purpose**: Agglomerative face clustering with cosine distance. Pure Java, no external dependencies.

**Algorithm**:
1. **Distance matrix**: Compute NxN pairwise cosine distance matrix
2. **Adaptive threshold**: 25th percentile of pairwise distances, clamped to `[0.20, 0.35]`
3. **Agglomerative clustering**: Average linkage — iteratively merge the two closest clusters until distance > threshold. Singletons become noise (label -1).
4. **Post-merge Pass 1** (sample-based agreement): For each cluster pair, sample 8 faces from each, compute pairwise distance. If ≥50% of pairs have distance < 0.40, merge.
5. **Post-merge Pass 2** (centroid + best-face): For each cluster pair, check:
   - Centroid cosine similarity ≥ 0.75
   - Best face-to-face cosine similarity ≥ 0.65 (sampling up to 20 per cluster)
   - If both conditions met → merge
6. **Sort & relabel**: Real clusters sorted by size (largest first), reassigned IDs 0..N-1. Noise cluster preserved at ID -1.

**Key constants**:

| Constant | Value | Purpose |
|----------|-------|---------|
| `DEFAULT_DISTANCE_THRESHOLD` | 0.35 | Max agglomerative threshold (adaptive, clamped) |
| `MERGE_THRESHOLD` | 0.40 | Pass 1: cosine distance for "similar" face pair |
| `MERGE_SAMPLE_SIZE` | 8 | Pass 1: faces sampled per cluster |
| `MERGE_MIN_AGREEMENT` | 0.50 | Pass 1: min fraction of similar pairs |
| `CENTROID_MERGE_MIN_SIM` | 0.75 | Pass 2: min centroid cosine similarity |
| `FACE_MERGE_MIN_SIM` | 0.65 | Pass 2: min best face-to-face cosine similarity |

**Why two merge passes?**
- Pass 1 catches clusters with high overall similarity (many face pairs are close)
- Pass 2 catches same-person splits where the centroids are close and at least one face pair matches well — this handles cases like different lighting/angle conditions producing separate initial clusters

### 3.5 `com.labelingvector.face.FacePipeline` (778 lines)

**Purpose**: Pipeline orchestrator — connects detector, embedder, clusterer, and the SQLite database.

**Database schema** (SQLite, per-folder file):

```sql
face_images (
    face_id       INTEGER PRIMARY KEY AUTOINCREMENT,
    image_path    TEXT NOT NULL,
    bbox_x1       INTEGER NOT NULL,
    bbox_y1       INTEGER NOT NULL,
    bbox_x2       INTEGER NOT NULL,
    bbox_y2       INTEGER NOT NULL,
    confidence    REAL NOT NULL,
    crop_path     TEXT,
    embedding     BLOB,          -- 512 floats, little-endian
    cluster_id    INTEGER,
    created_at    TEXT DEFAULT datetime('now')
)

face_clusters (
    cluster_id    INTEGER PRIMARY KEY,
    person_name   TEXT,
    face_count    INTEGER DEFAULT 0,
    centroid      BLOB,          -- 512 floats, little-endian
    created_at    TEXT DEFAULT datetime('now'),
    updated_at    TEXT DEFAULT datetime('now')
)
```

**Key methods**:

| Method | Description |
|--------|-------------|
| `initialize()` | Full init: create schema + load SCRFD + load ArcFace + create crop dir |
| `initializeDbOnly()` | Lightweight init: create schema only (for cache loading, no ONNX models) |
| `processImages(paths)` | Phase 1: detect faces → Phase 2: embed + crop + save to DB |
| `clusterAllFaces()` | Phase 3: load all embeddings from DB → cluster → save clusters |
| `reclusterFromCache()` | Clear old clusters → re-run clustering on existing embeddings |
| `loadClusters(minFaces)` | Load clusters from DB, filtering noise/junk/small clusters |
| `renamePerson(id, name)` | Update person_name in face_clusters |
| `writeSidecarMetadata()` | Write `.persons.json` files alongside photos |
| `clearAllData()` | Delete all rows from face_images and face_clusters |
| `hasClusters()` | Check if DB has any cluster data (for cache detection) |

**Key constants**:

| Constant | Value | Purpose |
|----------|-------|---------|
| `MIN_CLUSTER_FACES` | 10 | Clusters with fewer faces are hidden from UI |
| `MIN_AVG_FACE_PX` | 50 | Clusters with avg face bbox width < 50px are hidden (tiny-face junk) |
| `MAX_DETECT_DIM` | 1280 | Images larger than this are subsampled during loading |

**Image loading**: Uses `ImageIO` with subsampling to keep memory bounded. For images larger than `MAX_DETECT_DIM`, the JPEG decoder applies source subsampling so full-resolution pixels never enter the heap.

**Deduplication note**: Image deduplication (keeping largest file per base filename) is done in `MainController.onDetectFaces()`, not in FacePipeline.

**Name preservation**: When reclustering, existing user-assigned person names are preserved. Auto-generated names like "Unknown" and "Person N" are NOT preserved to avoid stale names propagating.

### 3.6 `com.labelingvector.face.ClusterAnalyzer` (diagnostic tool)

One-shot diagnostic tool for analyzing cluster quality: average face sizes per cluster and cross-cluster cosine similarities. Not part of the main application — used during development to determine merge thresholds.

### 3.7 Face-related code in `MainController.java`

**FXML fields**:
- `mainTabPane` — TabPane with Events and Faces tabs
- `faceClusterListView` — ListView of FaceClusterInfo (person list)
- `detectFacesButton`, `renameFaceButton`, `writeSidecarsButton`
- `faceFlowPane`, `faceScrollPane`, `faceGridTitle`, `faceGridCount`

**State fields**:
- `facePipeline` — active FacePipeline instance
- `faceDbConnection` — SQLite connection
- `faceClusters` — ObservableList<FaceClusterInfo>
- `clipInitDone` (volatile) — true when CLIP model init finishes (success or failure)
- `sequenceRunning` (volatile) — true while CLIP sequence is processing
- `modelInitialized` (volatile) — true when CLIP model is ready

**Key UI methods**:

| Method | Description |
|--------|-------------|
| `onDetectFaces()` | Entry point: checks cache, shows dialog (Load Cache / Recluster / Reprocess / Cancel) |
| `initFacePipeline(loadModels)` | Creates FacePipeline with DB connection + optional ONNX model loading |
| `onFaceClusterSelected(cluster)` | Populates face grid with crop thumbnails |
| `onRenamePerson()` | Shows TextInputDialog, persists name to DB |
| `onWriteFaceSidecars()` | Writes .persons.json sidecar files |

**Threading model**:
- Face detection/embedding runs on a background `Thread("face-detect")` using JavaFX `Task`
- Reclustering runs on `Thread("face-recluster")`
- CLIP model init and sequence have their own threads
- `volatile` flags (`clipInitDone`, `sequenceRunning`) coordinate face detection with CLIP to avoid CPU contention (both use heavy matrix ops)
- Face detection waits for `clipInitDone && !sequenceRunning` before starting

---

## 4. Data Flow — Step by Step

### 4.1 Full Processing Flow (User clicks "Detect Faces" → "Reprocess")

```
1. MainController.onDetectFaces()
   │
   ├── initFacePipeline(false)  → DB-only probe to check for cached data
   │   └── probe.hasClusters() → true/false
   │
   ├── [If cache exists] Show dialog: Load Cache | Recluster | Reprocess | Cancel
   │   ├── Load Cache → load clusters from DB, display in UI, return
   │   ├── Recluster → reclusterFromCache(), load clusters, display, return
   │   └── Reprocess → clearAllData(), continue below
   │
   ├── [Background thread "face-detect"]
   │   │
   │   ├── initFacePipeline(true) → loads SCRFD + ArcFace ONNX models
   │   │
   │   ├── Files.walk(folder) → filter supported images → deduplicate by base name
   │   │
   │   ├── Wait for clipInitDone && !sequenceRunning (avoid CPU contention)
   │   │
   │   ├── facePipeline.processImages(imagePaths)
   │   │   │
   │   │   ├── Phase 1: FACE DETECTION
   │   │   │   For each image:
   │   │   │   ├── isImageProcessed(path) → skip if already in DB
   │   │   │   ├── loadImageForDetection(path, 1280) → subsample large images
   │   │   │   ├── detector.detect(image)
   │   │   │   │   ├── Resize + pad to 640x640
   │   │   │   │   ├── Normalize: (pixel / 128.0) - 1.0  [range -1..1]
   │   │   │   │   ├── ONNX inference → score maps + bbox deltas + landmark deltas
   │   │   │   │   ├── Decode per stride (8, 16, 32): scores > 0.5 → boxes + landmarks
   │   │   │   │   ├── NMS (IoU > 0.4)
   │   │   │   │   ├── Rescale boxes to original image coordinates
   │   │   │   │   ├── For each detection: align face using 5 landmarks → 112x112 crop
   │   │   │   │   └── Return List<DetectedFace>
   │   │   │   └── Store in batchResults list
   │   │   │
   │   │   └── Phase 2: EMBEDDING + CROP + STORE
   │   │       For each image's faces:
   │   │       ├── embedder.embed(alignedFace)
   │   │       │   ├── Preprocess: 112x112 → BGR float tensor [1,3,112,112]
   │   │       │   ├── ONNX inference → float[512]
   │   │       │   └── L2 normalize
   │   │       ├── saveFaceCrop(face, imagePath) → write JPEG to crop dir
   │   │       └── saveFaceToDb(imagePath, face, embedding, cropPath) → INSERT into face_images
   │   │
   │   ├── facePipeline.clusterAllFaces()
   │   │   ├── SELECT face_id, embedding FROM face_images WHERE embedding IS NOT NULL
   │   │   ├── clusterer.cluster(faceIds, embeddings)
   │   │   │   ├── Compute NxN cosine distance matrix
   │   │   │   ├── Adaptive threshold (p25, clamped to [0.20, 0.35])
   │   │   │   ├── Agglomerative clustering (average linkage)
   │   │   │   ├── Post-merge Pass 1: sample-based agreement
   │   │   │   ├── Post-merge Pass 2: centroid + best-face similarity
   │   │   │   └── Sort by size, reassign IDs, preserve noise at -1
   │   │   └── saveClustersToDb(clusters)
   │   │       ├── Preserve user-assigned names (skip "Unknown"/"Person N")
   │   │       ├── DELETE FROM face_clusters + UPDATE face_images SET cluster_id=NULL
   │   │       ├── INSERT cluster rows + UPDATE face_images with cluster_id
   │   │       └── COMMIT
   │   │
   │   └── facePipeline.loadClusters()
   │       ├── SQL: JOIN face_clusters + face_images, GROUP BY cluster_id
   │       ├── Filter: cluster_id >= 0, face_count >= 10, avg(bbox width) >= 50px
   │       └── Return List<FaceClusterInfo>
   │
   └── [JavaFX thread] Display clusters in faceClusterListView
```

### 4.2 Recluster Flow (User clicks "Recluster")

```
1. MainController.onDetectFaces()
   ├── initFacePipeline(false) → DB-only probe
   ├── Show dialog → user picks "Recluster"
   ├── [Background thread "face-recluster"]
   │   ├── facePipeline.reclusterFromCache()
   │   │   ├── DELETE FROM face_clusters
   │   │   ├── UPDATE face_images SET cluster_id = NULL
   │   │   └── clusterAllFaces() → load embeddings from DB, cluster, save
   │   └── facePipeline.loadClusters() → filtered cluster list
   └── [JavaFX thread] Display new clusters
```

### 4.3 Sidecar Export Flow

```
1. MainController.onWriteFaceSidecars()
   └── [Background thread "face-sidecars"]
       └── facePipeline.writeSidecarMetadata()
           ├── Load cluster names from face_clusters
           ├── Load all faces with image_path, bbox, confidence, cluster_id
           ├── Group by image_path
           └── For each image:
               └── Write {imageName}.persons.json:
                   {
                     "image_path": "DSC_1234.JPG",
                     "people": ["Alice", "Bob"],
                     "faces": [
                       {"bbox": [x1,y1,x2,y2], "confidence": 0.95, "personName": "Alice"},
                       ...
                     ],
                     "analyzed_at": "2026-02-25T21:30:00Z"
                   }
```

---

## 5. File System Layout

```
~/.labeling-vector/face-data/
├── {FolderName}_faces.db          # SQLite database (face_images + face_clusters tables)
└── {FolderName}_crops/            # JPEG face crop files
    ├── DSC_1234_face_120_80.jpg   # Named: {baseName}_face_{x1}_{y1}.jpg
    ├── DSC_1234_face_450_200.jpg
    └── ...

models/face/
├── det_10g.onnx                   # SCRFD face detector (~16MB)
└── w600k_r50.onnx                 # ArcFace R50 embedder (~167MB)
```

---

## 6. Concurrency & CPU Contention Management

The application runs multiple AI models concurrently:

- **CLIP model** (DJL/PyTorch): Uses 14 intra-op threads for image vectorization
- **SCRFD detector** (ONNX Runtime): Uses 2 intra-op threads
- **ArcFace embedder** (ONNX Runtime): Uses 2 intra-op threads

To avoid CPU contention:
1. `volatile boolean clipInitDone` — set true when CLIP model finishes loading (success or failure)
2. `volatile boolean sequenceRunning` — true while CLIP sequence is processing images
3. Face detection thread waits until `clipInitDone && !sequenceRunning` before starting
4. ONNX models use only 2 threads each to leave CPU bandwidth for CLIP

When loading from cache, `clipInitDone` is set to `true` immediately (no CLIP needed for face detection). CLIP model initialization is deferred to when the user clicks "Run Sequence".

---

## 7. Cluster Filtering Logic

Three filters are applied when loading clusters for display:

| Filter | Threshold | Purpose |
|--------|-----------|---------|
| **Noise cluster** | `cluster_id >= 0` | Hide the noise cluster (singleton faces, ID = -1) |
| **Min face count** | `face_count >= 10` | Hide clusters with too few faces (unreliable identity) |
| **Min avg face size** | `avg(bbox_width) >= 50px` | Hide tiny-face junk clusters (blurry embeddings) |

The tiny-face filter was determined empirically: clusters with avg face width < 50px consisted entirely of distant/blurry faces that produced random-seeming embeddings, forming "jumble" clusters that don't represent a real person.

---

## 8. Bugs Fixed During Development

| Bug | Root Cause | Fix |
|-----|-----------|-----|
| **Noise cluster shown as Person 0** | Cluster ID reassignment loop included noise (ID -1), giving it ID 0 | Separate noise clusters before sorting/reassigning; preserve ID -1 |
| **CPU contention causing slow detection** | CLIP PyTorch and ONNX Runtime both saturating CPU | Added volatile flags, face detection waits for CLIP completion |
| **Face detection hung on cache load** | `clipInitDone` never set when loading from cache (no CLIP init) | Set `clipInitDone = true` immediately on cache load path |
| **"Zero faces detected" on rerun** | Stale DB data: `isImageProcessed()` skipped people photos | Added `clearAllData()` on Reprocess; delete stale DB |
| **"Unknown" cluster name persisted** | `saveClustersToDb` preserved all names including auto-generated | Skip "Unknown" and "Person N" patterns in name preservation |
| **3D ONNX output tensor** | Some SCRFD models output `[1,N,C]` instead of `[N,C]` | Added squeeze: detect `float[][][]`, take index `[0]` |
| **Same person split into 2+ clusters** | Agglomerative threshold too tight for varied lighting/angles | Added Pass 2 merge: centroid > 0.75 AND bestFace > 0.65 |
| **Tiny face junk clusters** | Distant/blurry faces produce noisy embeddings that cluster randomly | Added avg bbox width filter (< 50px = junk) |

---

## 9. Tuning Constants Reference

All tunable constants in one place:

### FaceDetector
```java
INPUT_SIZE = 640                // SCRFD input dimensions
DEFAULT_THRESHOLD = 0.5f        // Min detection confidence
NMS_IOU_THRESHOLD = 0.4f        // NMS overlap threshold
```

### FaceClusterer
```java
DEFAULT_DISTANCE_THRESHOLD = 0.35f  // Agglomerative max threshold (adaptive, clamped [0.20, 0.35])
MERGE_THRESHOLD = 0.40f             // Pass 1: cosine distance for "similar" pair
MERGE_SAMPLE_SIZE = 8               // Pass 1: faces sampled per cluster
MERGE_MIN_AGREEMENT = 0.50f         // Pass 1: min similar pair fraction
CENTROID_MERGE_MIN_SIM = 0.75f      // Pass 2: min centroid cosine similarity
FACE_MERGE_MIN_SIM = 0.65f          // Pass 2: min best face-to-face cosine similarity
```

### FacePipeline
```java
MIN_CLUSTER_FACES = 10     // Min faces to display cluster
MIN_AVG_FACE_PX = 50       // Min avg bbox width to display cluster
MAX_DETECT_DIM = 1280      // Max image dimension for detection (subsample larger)
```

---

## 10. Performance Characteristics

| Operation | Time | Notes |
|-----------|------|-------|
| SCRFD + ArcFace model load | ~2-3s | One-time, from local SSD |
| Face detection (per image) | ~450-600ms | 1232x820 JPEG, 2 ONNX threads |
| Face embedding (per face) | ~90ms | 112x112 aligned crop |
| Clustering (800 faces) | ~2-5s | O(n²) distance matrix + agglomerative |
| Full pipeline (5000 images) | ~45-60min | Including ~600 images with faces |
| Recluster from cache | ~2-5s | Embedding reload + clustering only |
| Load from cache | instant | SQL query only |

---

## 11. Known Limitations & Future Work

1. **Same person across ages**: Faces that change significantly over time (aging, weight, hairstyle) may not merge automatically. The centroid similarity for such cases is ~0.65, below the current 0.75 threshold. **Planned fix**: Manual "Merge Clusters" button + co-occurrence anti-merge + temporal chain merge.

2. **No incremental processing**: Currently processes all images in the folder each time (skips already-processed via DB check, but still scans all files). Could be optimized with file-hash-based change detection.

3. **Memory for large datasets**: The NxN distance matrix uses O(n²) memory. For >10,000 faces, consider switching to HDBSCAN or an approximate nearest-neighbor approach.

4. **Single-threaded detection**: Face detection processes images sequentially. Could be parallelized with a thread pool, but must coordinate with CLIP CPU usage.

---

## 12. How to Extend

### Adding a new merge strategy
Edit `FaceClusterer.mergeSimilarClusters()` — add a new pass after Pass 2. Follow the same pattern: iterate cluster pairs, compute your metric, merge best pair, repeat until no more merges.

### Changing detection sensitivity
- Lower `DEFAULT_THRESHOLD` in FaceDetector for more detections (more false positives)
- Lower `MIN_CLUSTER_FACES` in FacePipeline to show smaller clusters
- Lower `MIN_AVG_FACE_PX` to include more distant faces

### Adding face search
Embeddings are stored in the DB as BLOBs. To find photos of a specific person: load their cluster's centroid, compute cosine similarity against all face embeddings, rank by similarity.

---

## 13. Dependencies

| Dependency | Version | Purpose |
|-----------|---------|---------|
| ONNX Runtime | 1.16.3 | SCRFD + ArcFace inference |
| SQLite JDBC | 3.44.1 | Face data persistence |
| Gson | 2.10.1 | JSON sidecar export |
| SLF4J + Logback | 2.0.9 / 1.4.11 | Logging |

ONNX models are not Maven dependencies — they are local files in `models/face/` (gitignored due to size).
