# Labeling-vector — Complete Architecture Documentation

> **Purpose**: This document describes every component, file, data flow, and process in the Labeling-vector application. It is written so that any coding agent or developer can fully understand and extend the codebase without prior context.

---

## 1. What This Application Does

Labeling-vector is a **JavaFX desktop application** that:

1. **Scans** a user-selected folder for photos (JPEG, PNG, HEIC, HEIF, TIFF, BMP, WebP).
2. **Reads EXIF metadata** (timestamp, GPS coordinates, camera info) from each photo.
3. **Clusters** photos by time and geolocation proximity using a Union-Find algorithm.
4. **Generates CLIP image embeddings** (512-dimensional vectors) for each photo using a bundled TorchScript model via DJL (Deep Java Library).
5. **Compares** image embeddings against 384 pre-computed text embeddings to assign semantic labels across 5 categories: top_tags, scenes, objects, activities, properties.
6. **Post-processes** labels with synonym normalization, conflict resolution, and rule-based tag derivation.
7. **Displays** results in a GUI with photo thumbnails and tag overlays.
8. **Exports** metadata as XMP sidecar files and/or JSON files.

---

## 2. Project Structure

```
Labeling-vector/
├── pom.xml                          # Maven build config (Java 17, JavaFX 21, DJL 0.27.0)
├── models/
│   ├── clip/
│   │   └── clip-vision.pt           # Bundled TorchScript CLIP ViT-B/32 vision encoder (~335MB, gitignored)
│   └── face/
│       ├── det_10g.onnx             # SCRFD face detector (~16MB, gitignored)
│       └── w600k_r50.onnx           # ArcFace R50 face embedder (~167MB, gitignored)
├── src/
│   ├── main/
│   │   ├── java/
│   │   │   ├── module-info.java     # Java module descriptor
│   │   │   └── com/labelingvector/
│   │   │       ├── App.java         # JavaFX Application entry point
│   │   │       ├── clip/            # CLIP model layer
│   │   │       │   ├── ClipModel.java         # Loads TorchScript model, generates image embeddings
│   │   │       │   ├── TextEmbeddings.java    # Loads pre-computed text embeddings from binary
│   │   │       │   └── SimilarityScorer.java  # Cosine similarity, top-K scoring, hit merging
│   │   │       ├── face/            # Face recognition pipeline
│   │   │       │   ├── FaceDetector.java      # SCRFD face detector (ONNX Runtime)
│   │   │       │   ├── FaceEmbedder.java      # ArcFace R50 embedder (ONNX Runtime)
│   │   │       │   ├── DetectedFace.java      # Face data class (bbox, landmarks, crops)
│   │   │       │   ├── FaceClusterer.java     # Agglomerative clustering + two-pass merge
│   │   │       │   ├── FacePipeline.java      # Pipeline orchestrator, DB, sidecar export
│   │   │       │   └── ClusterAnalyzer.java   # Diagnostic tool (dev-only)
│   │   │       ├── model/           # Data model POJOs
│   │   │       │   ├── Photo.java             # Photo with path, timestamp, GPS, metadata
│   │   │       │   ├── Cluster.java           # Group of photos with time range
│   │   │       │   ├── LabelHit.java          # Label match with score and evidence
│   │   │       │   └── ImageMetadata.java     # Full metadata: tags, quality, colors, debug
│   │   │       ├── service/         # Business logic
│   │   │       │   ├── ClusteringService.java     # Union-Find time+geo clustering
│   │   │       │   ├── LabelingService.java       # Full labeling pipeline orchestrator
│   │   │       │   ├── PostProcessor.java         # Synonym, conflict, tag-rule processing
│   │   │       │   └── MetadataWriterService.java # XMP sidecar and JSON export
│   │   │       ├── ui/              # JavaFX UI controllers
│   │   │       │   ├── MainController.java    # Main window controller (FXML-bound)
│   │   │       │   ├── ClusterListCell.java   # Custom ListView cell for clusters
│   │   │       │   └── PhotoTile.java         # Photo thumbnail tile with tag display
│   │   │       └── util/            # Utilities
│   │   │           ├── ImageUtils.java        # Image loading (incl. HEIC conversion), crops, quality
│   │   │           └── ExifUtils.java         # EXIF reading via metadata-extractor
│   │   └── resources/
│   │       ├── fxml/main.fxml       # JavaFX layout
│   │       ├── css/styles.css       # UI styling
│   │       ├── logback.xml          # Logging config (DEBUG level)
│   │       ├── embeddings/
│   │       │   ├── index_v1.json    # Label index: 384 entries with group, threshold, top_k
│   │       │   └── embeddings_v1.bin # Binary float16 vectors (384 × 512 = 393KB, gitignored)
│   │       └── ontology/
│   │           ├── labels_v1.json   # 384 labels across 5 groups with thresholds
│   │           ├── prompts_v1.json  # Prompt templates per group for text encoding
│   │           └── tag_rules.json   # Synonyms, tag mapping rules, conflict groups
│   └── test/java/com/labelingvector/  # JUnit 5 tests for each component
├── generate_text_embeddings.py      # Python script to regenerate text embeddings
├── trace_clip_vision.py             # Python script to trace CLIP model to TorchScript
└── offline/
    ├── build_text_embeddings.py     # Alternative offline embedding builder
    └── requirements.txt             # Python dependencies (open_clip, torch, numpy)
```

---

## 3. Technology Stack

| Technology | Version | Purpose |
|---|---|---|
| **Java** | 17 | Core language |
| **JavaFX** | 21.0.2 | Desktop GUI framework |
| **DJL (Deep Java Library)** | 0.27.0 | PyTorch model loading and inference in Java |
| **PyTorch Engine (DJL)** | 0.27.0 | DJL backend for TorchScript models |
| **PyTorch Native** | 2.1.1 | Native PyTorch libs (CPU; CUDA 12.1 optional) |
| **ONNX Runtime** | 1.16.3 | SCRFD face detection + ArcFace face embedding |
| **SQLite JDBC** | 3.44.1 | Face data persistence (per-folder databases) |
| **metadata-extractor** | 2.19.0 | EXIF/GPS metadata reading |
| **Gson** | 2.10.1 | JSON parsing |
| **SLF4J + Logback** | 2.0.9 / 1.4.11 | Logging |
| **JUnit 5** | 5.10.1 | Unit testing |
| **OpenCLIP (Python)** | latest | Offline text embedding generation |

---

## 4. Detailed File Descriptions

### 4.1 Entry Point: `App.java`

- Extends `javafx.application.Application`.
- Loads `main.fxml`, creates the scene (1200×800), applies `styles.css`.
- Passes the `Stage` to `MainController`.

### 4.2 Module Descriptor: `module-info.java`

Declares module `com.labelingvector` with requires:
- `javafx.controls`, `javafx.fxml`, `javafx.swing` (for `SwingFXUtils`)
- `com.google.gson`, `org.slf4j`
- `ai.djl.api`, `ai.djl.pytorch_engine`, `ai.djl.tokenizers`
- `metadata.extractor`, `java.desktop`

Opens packages to `javafx.fxml` and `com.google.gson` for reflection.

### 4.3 CLIP Layer

#### `ClipModel.java`
- **Constructor**: No-arg, sets constants (`IMAGE_SIZE=224`, `MEAN`, `STD` for CLIP normalization).
- **`initialize()`**: Loads `models/clip/clip-vision.pt` as a TorchScript model via DJL `Criteria.builder()`. Selects device (GPU if available via `Engine.getInstance().getGpuCount()`, else CPU). Logs load time (~300ms on SSD).
- **`embedImage(BufferedImage)`**: Converts `BufferedImage` → DJL `Image` → runs through `ClipImageTranslator` → returns `float[512]`.
- **`ClipImageTranslator` (inner class)**: `processInput()` resizes to 224×224, applies `ToTensor()` + `Normalize(MEAN, STD)`. `processOutput()` squeezes, L2-normalizes, returns `float[]`.
- **CRITICAL**: The translator does NOT call `expandDims(0)` — DJL's `Predictor` adds the batch dimension automatically.

#### `TextEmbeddings.java`
- **`loadFromResources()`**: Reads `/embeddings/index_v1.json` and `/embeddings/embeddings_v1.bin` from classpath.
- **Binary format**: `[count:int32_LE] [dim:int32_LE] [count × dim × float16_LE]`. Each embedding is 512 half-floats (1024 bytes).
- **`halfFloatToFloat(short)`**: Manual IEEE 754 half-precision to float conversion.
- **`getGroupEmbeddings(group)`**: Returns `float[][]` for a label group.
- **`getGroupLabels(group)`**: Returns `List<String>` of label names.
- **`IndexData` (inner class)**: JSON structure with `version`, `model`, `embedding_dim`, `total_embeddings`, `List<LabelEntry>`.
- **`LabelEntry`**: `label`, `group`, `offset`, `threshold`, `top_k`.

#### `SimilarityScorer.java`
- **`scoreGroup(imageEmb, group, topK, threshold)`**: Computes dot product (cosine similarity, vectors are pre-normalized) between image embedding and all text embeddings in a group. Returns top-K `LabelHit` objects above threshold, sorted by score descending.
- **`mergeObjectHits(globalHits, cropHits)`**: Merges object detections from global view and 13 crops, keeping highest score per label and combining evidence.
- **`averageAndNormalize(float[]...)`**: Averages multiple embeddings and L2-normalizes. Used to combine center-crop and fit-resize embeddings into one global embedding.

### 4.4 Model Layer

#### `Photo.java`
- Fields: `filePath` (Path), `timestamp` (LocalDateTime), `latitude`/`longitude` (Double), `cameraMake`/`cameraModel` (String), `width`/`height` (int), `processed` (boolean), `metadata` (ImageMetadata).
- `setMetadata()` also sets `processed = true`.

#### `Cluster.java`
- Fields: `id` (int), `photos` (List<Photo>), `startTime`/`endTime` (LocalDateTime), `tagged` (boolean).
- `addPhoto()` updates the time range.
- `getRepresentativePhoto()` returns the middle photo.

#### `LabelHit.java`
- Fields: `label` (String), `group` (String), `score` (double), `evidence` (List<String>).
- Implements `Comparable<LabelHit>` — sorts by score descending.

#### `ImageMetadata.java`
- Contains: `topTags`, `scenes`, `objects`, `activities`, `properties` (all `List<LabelHit>`).
- Contains: `QualityStats` (brightness, contrast, blurScore, sharpness), `ColorStats` (dominantColors, colorful, monochrome), `DebugInfo` (model, cropsUsed, processingTimeMs).

### 4.5 Service Layer

#### `ClusteringService.java`
- **Algorithm**: Union-Find (Disjoint Set Union) with path compression and union by rank.
- **`clusterByTimestamp(photos)`**:
  1. Filters photos with valid timestamps, sorts by time.
  2. For each photo, scans forward neighbors within `maxGap` (default 2 hours).
  3. If both have GPS: merge only if haversine distance ≤ `maxGeoDistanceKm` (default 5km).
  4. If no GPS: merge by time only.
  5. Groups by Union-Find root, filters clusters with < `minPhotosPerCluster` (default 15).
  6. Sorts clusters by start time, re-numbers sequentially.
- **Configurable**: `maxGap`, `maxGeoDistanceKm`, `minPhotosPerCluster` — set via GUI spinners.

#### `LabelingService.java`
- **`processPhoto(photo)`** — the core pipeline:
  1. `ImageUtils.loadImage(path)` — loads image (handles HEIC conversion).
  2. Creates two global views: `centerCrop(image, 0.8)` and `fitResize(image, 224)`.
  3. Embeds both views via `clipModel.embedImage()`, averages+normalizes into `globalEmb`.
  4. Scores `globalEmb` against all 5 label groups via `scorer.scoreGroup()`.
  5. If `useCrops=true`: generates 13 crops (center, 4 quadrants, 3 vertical thirds, 3 horizontal thirds), embeds each, scores against "objects" group with threshold+0.005, merges with global object hits.
  6. Post-processes: `applyTagRules()`, `normalizeSynonyms()`, `resolveConflicts()`.
  7. Computes `QualityStats` and `ColorStats`.
  8. Returns `ImageMetadata`.
- **`processCluster(cluster, progressCallback)`**: Iterates all photos, calls `processPhoto()`, updates progress.

#### `PostProcessor.java`
- Loads rules from `/ontology/tag_rules.json`.
- **`normalizeSynonyms(hits)`**: Maps synonyms (e.g., "automobile" → "car"), keeps highest score.
- **`resolveConflicts(hits)`**: For mutually exclusive groups (e.g., ["indoor","outdoor"]), keeps only the highest-scoring label.
- **`applyTagRules(tags, scenes, objects, activities, properties)`**: Scans all detected labels as evidence, applies mapping rules (e.g., if "dog" detected → add "animals" tag). Merges derived tags with existing top_tags.

#### `MetadataWriterService.java`
- **`writeXmpSidecar(photo)`**: Generates XMP/RDF XML with `dc:subject` (all labels as keywords), `dc:title` (top 3 tags), `xmp:CreateDate`.
- **`writeJsonMetadata(photo)`**: Writes full `ImageMetadata` as pretty-printed JSON.
- **`exportBatchMetadata(photos, path)`**: Exports all metadata to a single JSON array.

### 4.6 UI Layer

#### `MainController.java`
- FXML-bound controller for the main window.
- **GUI elements**: folder picker, cluster list (ListView), photo grid (FlowPane in ScrollPane), threshold sliders (5 groups), cluster parameter spinners (time gap, geo distance, min photos), checkboxes (use crops, write XMP, write JSON), progress bar, status label.
- **Flow**:
  1. User clicks Browse → selects folder.
  2. User clicks Load → `loadPhotosAsync()` scans folder, reads EXIF, clusters photos.
  3. Model initializes in background (`ClipModel` + `TextEmbeddings` + `LabelingService`).
  4. User selects cluster → `onClusterSelected()` populates photo grid with `PhotoTile` instances.
  5. User clicks Tag → `processClusterAsync()` runs labeling pipeline, updates progress, refreshes tiles.

#### `PhotoTile.java`
- Extends `VBox`. Shows an `ImageView` (160×160 thumbnail) and a `FlowPane` of tag labels.
- **`loadThumbnail()`**: For JPEG/PNG, loads via JavaFX `Image` with background loading. For HEIC/HEIF, calls `loadHeicThumbnail()`.
- **`loadHeicThumbnail()`**: Uses `ImageUtils.loadImage()` (which handles HEIC→JPEG conversion via external tools), then converts `BufferedImage` → JavaFX `Image` via `SwingFXUtils.toFXImage()`.
- **`refreshTags()`**: Reads `photo.getMetadata()` and displays top_tags + scenes as colored labels.

#### `ClusterListCell.java`
- Custom `ListCell<Cluster>` showing cluster ID, photo count, date range, and tagged status.

### 4.7 Utilities

#### `ImageUtils.java`
- **`loadImage(path)`**: Dispatches to `loadHeicImage()` for .heic/.heif, else uses `ImageIO.read()`.
- **`loadHeicImage(path)`** — 3-tier HEIC conversion (ported from agenda-diary):
  1. **ImageMagick**: `magick convert input.heic output.jpg` (15s timeout)
  2. **ffmpeg**: `ffmpeg -y -i input.heic -vframes 1 output.jpg` (15s timeout)
  3. **Windows PowerShell BitmapDecoder**: Uses `System.Windows.Media.Imaging.BitmapDecoder` to decode HEIC and `JpegBitmapEncoder` to save as JPEG (30s timeout)
  - Creates a temp file, converts, loads via `ImageIO.read()`, deletes temp file.
- **`generateCrops(image)`**: Returns 13 crops: full image, center 80%, 4 quadrant 60% crops, 3 vertical 40% strips, 3 horizontal 40% strips.
- **`computeQualityStats(image)`**: Brightness (weighted luminance), contrast (std dev), blur score (Laplacian edge detection), sharpness (1 - blur).
- **`computeColorStats(image)`**: Quantizes to 32-level RGB, finds top 5 dominant colors, computes average saturation → colorful/monochrome flags.

#### `ExifUtils.java`
- **`isSupportedImage(path)`**: Checks extension against: jpg, jpeg, png, tif, tiff, bmp, webp, heic, heif.
- **`readExif(photo)`**: Uses `metadata-extractor` to extract timestamp (from `ExifSubIFDDirectory.TAG_DATETIME_ORIGINAL`), GPS coordinates, camera make/model, image dimensions.
- **`getFileTimestamp(path)`**: Fallback: parses timestamp from filename pattern `yyyyMMdd_HHmmss`, or uses file modification time.

---

## 5. Complete Data Flow (Sequential Process)

### Phase 1: Startup
```
App.main() → launch() → start(Stage)
  → Load main.fxml → MainController.initialize()
  → Setup cluster spinners (time=2h, geo=5km, min=15)
  → Setup threshold sliders (tags=0.23, scenes=0.24, objects=0.24, activities=0.23, properties=0.22)
```

### Phase 2: Photo Loading (async, Thread-3)
```
User clicks Browse → selects folder path
User clicks Load → loadPhotosAsync(path)
  → Files.walk(folder) → filter by ExifUtils.isSupportedImage()
  → For each file: new Photo(path)
  → For each photo: ExifUtils.readExif(photo) → sets timestamp, GPS, camera
  → Fallback: ExifUtils.getFileTimestamp() if no EXIF timestamp
  → Return List<Photo>
```

### Phase 3: Clustering (on success callback, JavaFX thread)
```
applyClusterSettings() → reads spinner values
ClusteringService.clusterByTimestamp(photos)
  → Filter photos with timestamps, sort by time
  → Union-Find: scan neighbors within maxGap
    → If both have GPS: merge if haversine ≤ maxGeoDistanceKm
    → If no GPS: merge by time only
  → Group by UF root → filter by minPhotosPerCluster
  → Sort by startTime, renumber
  → Return List<Cluster>
Display in ListView
```

### Phase 4: Model Initialization (async, Thread-4)
```
initializeModelIfNeeded()
  → ClipModel.initialize()
    → Load models/clip/clip-vision.pt via DJL Criteria
    → Select device (GPU if Engine.getGpuCount() > 0, else CPU)
    → Create Predictor with ClipImageTranslator
    → ~300ms on SSD, ~774ms first time
  → TextEmbeddings.loadFromResources()
    → Read /embeddings/index_v1.json → 384 LabelEntry objects
    → Read /embeddings/embeddings_v1.bin → 384 × 512 float16 vectors
    → Build group index map
  → new LabelingService(clipModel, textEmbeddings)
    → new SimilarityScorer(textEmbeddings)
    → new PostProcessor() → loads tag_rules.json (9 synonyms, 10 rules, 4 conflict groups)
```

### Phase 5: Cluster Selection (JavaFX thread)
```
User clicks cluster in ListView → onClusterSelected(cluster)
  → Clear photo grid
  → For each photo in cluster: new PhotoTile(photo)
    → loadThumbnail()
      → JPEG/PNG: JavaFX Image with background=true
      → HEIC: ImageUtils.loadImage() → PowerShell BitmapDecoder → SwingFXUtils.toFXImage()
  → Display all tiles in FlowPane
```

### Phase 6: Tagging Pipeline (async, Thread-5)
```
User clicks Tag → onRun()
  → applyThresholds() from slider values
  → processClusterAsync(cluster)
    → LabelingService.processCluster(cluster, progressCallback)
      → For each photo:
        → processPhoto(photo):
          1. ImageUtils.loadImage(path)
             → HEIC: magick → ffmpeg → PowerShell BitmapDecoder → temp JPEG → BufferedImage
             → JPEG/PNG: ImageIO.read()
          2. centerCrop(image, 0.8) → e.g., 3200×2400 from 4000×3000
          3. fitResize(image, 224) → e.g., 224×168
          4. clipModel.embedImage(centerCrop) → float[512]
          5. clipModel.embedImage(fitResize) → float[512]
          6. averageAndNormalize(e1, e2) → globalEmb float[512]
          7. scorer.scoreGroup(globalEmb, "top_tags") → List<LabelHit>
          8. scorer.scoreGroup(globalEmb, "scenes") → List<LabelHit>
          9. scorer.scoreGroup(globalEmb, "properties") → List<LabelHit>
          10. scorer.scoreGroup(globalEmb, "activities") → List<LabelHit>
          11. scorer.scoreGroup(globalEmb, "objects") → List<LabelHit>
          12. If useCrops:
              → generateCrops(image) → 13 BufferedImages
              → For each crop: embedImage() → scoreGroup("objects", topK=3, threshold+0.005)
              → mergeObjectHits(globalObjects, cropObjects)
          13. postProcessor.applyTagRules(tags, scenes, objects, activities, properties)
              → Derives new top_tags from evidence (e.g., "dog" → "animals")
          14. postProcessor.normalizeSynonyms(objects)
          15. postProcessor.resolveConflicts(properties)
          16. computeQualityStats(image) → brightness, contrast, blur, sharpness
          17. computeColorStats(image) → dominant colors, colorful/monochrome
          18. Return ImageMetadata
        → photo.setMetadata(metadata) → marks processed=true
        → progressCallback(processed count)
      → cluster.setTagged(true)
    → If writeXmp: MetadataWriterService.writeXmpSidecar(photo) for each
    → If writeJson: MetadataWriterService.writeJsonMetadata(photo) for each
  → Refresh photo tiles to show tags
```

---

## 6. Label Ontology

### 6.1 Label Groups (from `labels_v1.json`)

| Group | Count | Default Threshold | Top-K | Description |
|---|---|---|---|---|
| `top_tags` | 10 | 0.23 | 5 | High-level: nature, culture, city, sports, food, celebration, travel, people, work, animals |
| `scenes` | 111 | 0.24 | 5 | Locations: street, park, beach, restaurant, museum, castle, airport, etc. |
| `objects` | 156 | 0.24 | 12 | Items: person, dog, car, building, tree, phone, food items, clothing, etc. |
| `activities` | 58 | 0.23 | 5 | Actions: walking, eating, shopping, sightseeing, wedding, concert, etc. |
| `properties` | 49 | 0.22 | 8 | Attributes: indoor/outdoor, day/night, portrait/landscape, colorful, etc. |

### 6.2 Prompt Templates (from `prompts_v1.json`)

Each label is encoded with multiple prompt variants, then averaged:
- **Objects**: "a photo of {label}", "a close-up photo of {label}", etc. (8 templates)
- **Scenes**: "a photo taken in a {label}", "a scene of {label}", etc. (5 templates)
- **Activities**: "a photo of people {label}", etc. (4 templates)
- **Properties**: "this photo is {label}", "a {label} photo", etc. (3 templates)
- **Tags**: "this photo is about {label}", etc. (3 templates)

### 6.3 Post-Processing Rules (from `tag_rules.json`)

- **Synonyms**: "automobile" → "car", "cell phone" → "phone", etc.
- **Tag mapping**: If "dog" or "cat" detected → add "animals" tag. If "beach" or "ocean" → add "nature" tag. Etc.
- **Conflict resolution**: Mutually exclusive pairs: [indoor, outdoor], [daytime, night], [close-up, wide shot], [portrait, landscape]. Keeps highest score.

---

## 7. Text Embedding Generation (Offline)

Run `generate_text_embeddings.py` using a Python environment with `open_clip` and `torch`:

```bash
# From project root, using a venv with open_clip installed:
python generate_text_embeddings.py
```

This script:
1. Loads `labels_v1.json` (384 labels) and `prompts_v1.json` (templates).
2. For each label: generates all prompt variants, encodes with CLIP ViT-B/32 text encoder, averages, L2-normalizes.
3. Writes `src/main/resources/embeddings/index_v1.json` (label index) and `embeddings_v1.bin` (float16 binary, 393KB).

**Binary format**: `[count:int32_LE][dim:int32_LE][count × dim × float16_LE]`

---

## 8. CLIP Model Tracing (Offline)

Run `trace_clip_vision.py` to create the TorchScript model:

```bash
python trace_clip_vision.py
```

This traces the OpenCLIP ViT-B/32 vision encoder to `models/clip/clip-vision.pt` (~335MB).

---

## 9. HEIC Image Support

Samsung HEIC files lack embedded EXIF JPEG thumbnails, so the app uses external conversion tools (ported from the agenda-diary project's `ThumbnailService`):

1. **ImageMagick** (`magick convert`): Most reliable, 15s timeout.
2. **ffmpeg** (`ffmpeg -y -i`): Fallback, 15s timeout.
3. **Windows PowerShell BitmapDecoder**: Uses WPF's `System.Windows.Media.Imaging.BitmapDecoder` to decode HEIC natively on Windows 10/11, 30s timeout.

Each conversion creates a temp JPEG, loads it via `ImageIO.read()`, then deletes the temp file. Conversion takes ~1.5s per image.

---

## 10. Building and Running

```bash
# Compile
mvn compile

# Run tests
mvn test

# Launch application
mvn javafx:run

# Package
mvn clean package
```

### Prerequisites
- Java 17+
- Maven 3.6+
- ~335MB disk space for CLIP model in `models/clip/clip-vision.pt`
- For HEIC support: Windows 10/11 (PowerShell BitmapDecoder), or ImageMagick, or ffmpeg installed
- For GPU acceleration: NVIDIA GPU with CUDA 12.1 (optional, falls back to CPU)

---

## 11. Performance Characteristics

| Operation | Time | Notes |
|---|---|---|
| CLIP model load | ~300-774ms | One-time, from local SSD |
| Text embeddings load | ~50ms | 384 × 512 float16 from classpath |
| HEIC conversion | ~1.5s/image | PowerShell BitmapDecoder on Windows |
| CLIP embedding (CPU) | ~500ms/image | Per view (2 views per photo) |
| Full photo processing | ~3.5s/image | Including HEIC + 2 embeddings + 13 crop embeddings + scoring |
| Clustering (3663 photos) | ~50ms | Union-Find with path compression |

---

## 12. Key Design Decisions

1. **Bundled model**: The CLIP TorchScript model is stored locally in `models/clip/` to avoid runtime downloads. It is gitignored due to size.
2. **Pre-computed text embeddings**: Text embeddings are generated offline and stored as a compact float16 binary. This avoids needing the CLIP text encoder at runtime.
3. **Union-Find clustering**: O(N log N) algorithm ported from agenda-diary. Merges photos within time+geo proximity windows.
4. **3-tier HEIC conversion**: Graceful degradation across ImageMagick → ffmpeg → PowerShell. Works on Windows without any extra software installed.
5. **Crop-based object detection**: 13 crops per image improve object detection recall at the cost of ~13× more CLIP inference per photo.
6. **Cosine similarity on normalized vectors**: Both image and text embeddings are L2-normalized, so cosine similarity = dot product (fast).
7. **Non-fatal text embeddings**: If embeddings files are missing, the app still loads and clusters photos — tagging is simply unavailable.
8. **ONNX Runtime for face models**: SCRFD and ArcFace run via ONNX Runtime (not DJL/PyTorch) with 2 intra-op threads each, avoiding CPU contention with the 14-thread CLIP model.
9. **Two-pass post-clustering merge**: Agglomerative clustering produces conservative clusters; two merge passes (sample-based + centroid-based) catch same-person splits without false merges.
10. **Tiny-face junk filter**: Clusters where average face bbox width < 50px are hidden — distant/blurry faces produce noisy embeddings that cluster randomly.

---

## 13. Face Recognition Pipeline

> Full details in `HANDOVER_FACE_RECOGNITION.md`. Summary below.

### 13.1 Project Structure (Face additions)

```
models/face/
├── det_10g.onnx                   # SCRFD face detector (~16MB)
└── w600k_r50.onnx                 # ArcFace R50 embedder (~167MB)

src/main/java/com/labelingvector/face/
├── FaceDetector.java              # SCRFD ONNX inference, NMS, face alignment
├── FaceEmbedder.java              # ArcFace R50 ONNX inference, L2 normalization
├── DetectedFace.java              # Data class: bbox, confidence, landmarks, crops
├── FaceClusterer.java             # Agglomerative clustering + two-pass merge
├── FacePipeline.java              # Pipeline orchestrator, DB persistence, sidecar export
└── ClusterAnalyzer.java           # Diagnostic tool (not part of main app)

~/.labeling-vector/face-data/
├── {FolderName}_faces.db          # SQLite: face_images + face_clusters tables
└── {FolderName}_crops/            # JPEG face crop files
```

### 13.2 Face Data Flow

```
User clicks "Detect Faces"
  │
  ├─ [Cache check] DB-only probe → hasClusters()?
  │   ├── Load Cache: SQL query → display clusters (instant)
  │   ├── Recluster: clear clusters → reload embeddings → cluster → display
  │   └── Reprocess: clearAllData() → full pipeline below
  │
  ├─ Wait for CLIP init + sequence completion (avoid CPU contention)
  │
  ├─ Phase 1: FACE DETECTION (per image)
  │   loadImage(1280 max) → SCRFD 640x640 → decode boxes/landmarks → NMS → align 112x112
  │
  ├─ Phase 2: EMBEDDING + CROP + STORE (per face)
  │   ArcFace embed(112x112) → 512-dim L2-norm → save crop JPEG → INSERT into DB
  │
  ├─ Phase 3: CLUSTERING
  │   Load all embeddings → cosine distance matrix → adaptive threshold
  │   → agglomerative (avg linkage) → Pass 1 merge (sample agreement)
  │   → Pass 2 merge (centroid + best-face) → sort → save to DB
  │
  └─ Display: loadClusters(minFaces=10, minAvgWidth=50px) → UI list + face grid
```

### 13.3 Key Constants

| Component | Constant | Value | Purpose |
|-----------|----------|-------|---------|
| FaceDetector | `INPUT_SIZE` | 640 | SCRFD fixed input |
| FaceDetector | `DEFAULT_THRESHOLD` | 0.5 | Min detection confidence |
| FaceClusterer | Agglom. threshold | [0.20, 0.35] | Adaptive, clamped |
| FaceClusterer | `CENTROID_MERGE_MIN_SIM` | 0.75 | Pass 2 centroid threshold |
| FaceClusterer | `FACE_MERGE_MIN_SIM` | 0.65 | Pass 2 best-face threshold |
| FacePipeline | `MIN_CLUSTER_FACES` | 10 | Min faces to show cluster |
| FacePipeline | `MIN_AVG_FACE_PX` | 50 | Min avg bbox width (junk filter) |

### 13.4 Threading & Concurrency

- CLIP (PyTorch/DJL): 14 intra-op threads
- SCRFD (ONNX): 2 threads
- ArcFace (ONNX): 2 threads
- `volatile` flags: `clipInitDone`, `sequenceRunning`, `modelInitialized`
- Face detection waits for CLIP completion before starting

### 13.5 Performance

| Operation | Time |
|-----------|------|
| Face detection (per image) | ~450-600ms |
| Face embedding (per face) | ~90ms |
| Clustering (800 faces) | ~2-5s |
| Recluster from cache | ~2-5s |
| Load from cache | instant |
