# Labeling-vector

A desktop application for AI-powered photo labeling, clustering, and album generation using CLIP vector embeddings and local LLM description generation. All processing runs locally — no cloud required.

---

## Features

- **Folder Selection**: Browse and select folders containing photos (JPEG, PNG, HEIC/HEIF)
- **Timestamp + GPS Clustering**: Groups photos using Union-Find algorithm based on timestamps and optional GPS proximity
- **CLIP Vectorization**: Uses pre-trained CLIP ViT-B/32 model (512-dim) for semantic image understanding
- **Multi-category Labeling**: Assigns tags across 5 categories (top tags, scenes, objects, activities, properties)
- **Event Type Scoring**: Scores each cluster against 31 predefined event types using category-weighted tag analysis
- **Multi-name Album Titles**: Combines multiple event types in the title using a 10% threshold rule, a >9.9 score rule, and a selfie detection rule
- **LLM Description Generation**: Generates concise album descriptions using a local Ollama LLM (phi3:latest)
- **Partial Cache Reload**: On cache load, per-photo tags are preserved but cluster titles/descriptions/scores are cleared and fully recomputed on "Run Sequence"
- **Cluster Persistence**: Saves all cluster data to `.labeling-cache/clusters.json` for instant reload
- **Thumbnail Caching**: Pre-generates JPEG thumbnails for instant cluster browsing
- **Configurable Thresholds**: Fine-tune label assignment thresholds per category in the GUI
- **Metadata Writing**: Stores labels in XMP sidecar files and/or JSON metadata files

---

## Architecture

### Project Structure

```
labeling-vector/
├── ontology/                              # Label definitions and prompt templates
│   ├── labels_v1.json                     # Labels across 5 groups
│   ├── prompts_v1.json                    # Prompt templates for CLIP text encoding
│   └── tag_rules.json                     # Tag derivation, synonyms, conflict resolution
├── offline/
│   └── build_text_embeddings.py           # Offline: generate text embeddings from ontology
├── schemas/
│   └── metadata.schema.json               # JSON Schema for per-photo metadata
├── src/main/java/com/labelingvector/
│   ├── App.java                           # JavaFX application entry point
│   ├── clip/                              # CLIP model and similarity scoring
│   │   ├── ClipModel.java                 # DJL-based CLIP ViT-B/32 image encoder
│   │   ├── SimilarityScorer.java          # Cosine similarity scoring + top-K selection
│   │   └── TextEmbeddings.java            # Pre-computed text embedding loader (binary)
│   ├── model/                             # Data models (POJOs)
│   │   ├── Cluster.java                   # Photo cluster with scores, description, time range
│   │   ├── Photo.java                     # Single photo with EXIF data and metadata
│   │   ├── ImageMetadata.java             # Per-photo tags, quality stats, color stats
│   │   └── LabelHit.java                  # Single label match (label + group + score + evidence)
│   ├── service/                           # Core processing services
│   │   ├── LabelingService.java           # CLIP-based photo tagging pipeline (orchestrator)
│   │   ├── ClusteringService.java         # Timestamp/GPS clustering (Union-Find)
│   │   ├── EventTypeScorer.java           # Category-weighted event type scoring (31 types)
│   │   ├── ClusterDescriptionService.java # LLM description + title generation
│   │   ├── ClusterCacheService.java       # Cluster data persistence (JSON serialization)
│   │   ├── ThumbnailCacheService.java     # Thumbnail generation and caching
│   │   ├── MetadataWriterService.java     # XMP/JSON metadata export
│   │   └── PostProcessor.java             # Tag rules, synonyms, conflict resolution
│   ├── scoring/                           # Photo quality scoring engine
│   │   ├── PhotoScoringService.java       # 4-school ensemble scorer + best-picks selection
│   │   ├── PhotoScore.java                # Score data model (per-school + raw metrics)
│   │   ├── ScoringWeights.java            # Configurable school weights (persisted JSON)
│   │   └── ScoringCacheService.java       # Per-cluster score cache (JSON)
│   ├── ui/                                # JavaFX UI components
│   │   ├── MainController.java            # Main application controller (orchestrates everything)
│   │   ├── ClusterListCell.java           # Cluster list item renderer with tooltip
│   │   ├── PhotoTile.java                 # Photo thumbnail tile with tags overlay
│   │   └── PhotoViewerOverlay.java        # Full-screen photo viewer with EXIF orientation
│   └── util/                              # Utilities
│       ├── ImageUtils.java                # Image loading, HEIC conversion, crop generation
│       └── ExifUtils.java                 # EXIF/GPS metadata extraction
├── src/main/resources/
│   ├── embeddings/                        # Pre-computed text embeddings
│   │   ├── embeddings_v1.bin              # Binary float16 embeddings (N × 512)
│   │   └── index_v1.json                  # Label-to-embedding index
│   └── ontology/                          # Runtime ontology files (copied from ontology/)
├── src/test/java/com/labelingvector/      # Unit tests
│   ├── PhotoScoringServiceTest.java       # Tests for scoring engine + best-picks (23 tests)
│   ├── EventTypeScorerTest.java           # Tests for scoring, cross-suppression, dominance
│   ├── ClusteringServiceTest.java         # Tests for clustering algorithm
│   └── service/
│       └── ClusterDescriptionServiceTest.java  # Tests for title rules, prompt building
├── models/                                # CLIP model files (downloaded on first run)
└── pom.xml                                # Maven build (Java 17, JavaFX 21, DJL 0.27.0)
```

### How the Files Interact

```
User clicks "Load Folder"
    │
    ▼
MainController.java ──► ExifUtils.java (read EXIF timestamps, GPS)
    │
    ▼
ClusteringService.java (group photos by time + GPS using Union-Find)
    │
    ▼
User clicks "Run Sequence"
    │
    ├──► LabelingService.java (per-photo CLIP tagging)
    │       ├── ClipModel.java (embed image → 512-dim vector)
    │       ├── SimilarityScorer.java (cosine similarity vs text embeddings)
    │       ├── TextEmbeddings.java (load pre-computed text vectors)
    │       └── PostProcessor.java (tag rules, synonyms, conflicts)
    │
    ├──► EventTypeScorer.java (aggregate tags → score 31 event types)
    │       └── computeNormalizedWeights() → scoreEventTypes()
    │
    ├──► ClusterDescriptionService.java (title + LLM description)
    │       ├── Title: scored from EventTypeScorer (NOT LLM)
    │       ├── Description: Ollama LLM (phi3:latest)
    │       └── buildPrompt() → callOllama() → parseDescription()
    │
    └──► ClusterCacheService.java (save to .labeling-cache/clusters.json)
            └── ThumbnailCacheService.java (generate JPEG thumbnails)

User clicks "Score Photos" (per cluster)
    │
    ▼
PhotoScoringService.java (4-school ensemble scoring)
    ├── School 1: Technical Quality (pixel-level metrics)
    ├── School 2: Visual Appeal (color, composition)
    ├── School 3: Semantic Interest (CLIP aesthetic, tags, faces)
    ├── School 4: Context (golden hour, resolution)
    ├── selectBestPicks() → mini-cluster grouping + dedup
    └── ScoringCacheService.java (save to .labeling-cache/scoring/)

User clicks a photo thumbnail
    │
    ▼
PhotoViewerOverlay.java (full-screen viewer)
    ├── EXIF orientation correction (auto-rotate)
    ├── Left/right arrow navigation
    └── Escape to close
```

### Data Flow Per Cluster

1. **Tag extraction** (LabelingService): Each photo → CLIP embedding → cosine similarity → top-K labels per category
2. **Tag aggregation** (EventTypeScorer): Count tag occurrences across all photos → normalize by photo count → apply category multipliers
3. **Event scoring** (EventTypeScorer): For each of 31 event types, sum `weighted_tag × indicator_importance`
4. **Title generation** (ClusterDescriptionService): Apply title business rules (10% rule + >9.9 rule + selfie rule)
5. **Description generation** (ClusterDescriptionService): Feed top 15 tags to LLM → parse 20-word description
6. **Persistence** (ClusterCacheService): Serialize everything to JSON
7. **Photo scoring** (PhotoScoringService): Each photo → 4-school ensemble → final 1-10 score → best-picks selection
8. **Photo viewing** (PhotoViewerOverlay): Click any thumbnail → full-screen EXIF-corrected display with arrow navigation

---

## Processing Pipeline

### Step 1: Photo Loading & Clustering

1. Scan folder recursively for supported images (JPEG, PNG, GIF, BMP, WebP, TIFF, HEIC/HEIF)
2. Extract EXIF metadata: `DateTimeOriginal` → `DateTimeDigitized` → `DateTime` → file modification time (fallback)
3. Extract GPS coordinates (latitude, longitude) if available
4. Sort photos by timestamp
5. Cluster using Union-Find with time + GPS proximity:
   - Two photos merge if time gap ≤ `maxGap` (default 2 hours)
   - If both have GPS: also require distance ≤ `maxGeoDistanceKm` (default 5 km)
   - If either lacks GPS: merge by time only
6. Filter out clusters with fewer than `minPhotosPerCluster` (default 15) photos
7. Sort clusters by start time, renumber sequentially (0, 1, 2, ...)

### Step 2: Per-Photo Tagging (CLIP)

For each photo in a cluster:

1. **Load image** — HEIC files converted via ImageMagick/ffmpeg/PowerShell BitmapDecoder
2. **Generate global views** — center crop (80%) + fit-resize (224px)
3. **Compute CLIP embedding** — average and normalize the two view embeddings → 512-dim vector
4. **Score against all labels** — cosine similarity between image embedding and pre-computed text embeddings
5. **Select top-K per category** with configurable thresholds (see Configuration section)
6. **Crop-based object detection** — 12 overlapping crops, each scored independently, merged with global objects
7. **Post-processing** — tag derivation rules, synonym normalization, conflict resolution
8. **Quality & color analysis** — brightness, contrast, blur, sharpness, dominant colors

### Step 3: Tag Post-Processing

Defined in `ontology/tag_rules.json`:

**Tag derivation rules** (if any tag in `whenAny` is detected, add `addTags`):
- Forest/mountain/lake/beach/... → add `nature`, `travel`
- Museum/art gallery/theater/... → add `culture`, `travel`
- City street/downtown/skyline/... → add `city`, `travel`
- Pizza/restaurant/cooking/eating/... → add `food`
- Birthday party/wedding/fireworks/... → add `celebration`
- Stadium/sports match/playing soccer/... → add `sports`
- Dog/cat/horse/zoo/... → add `animals`
- Office/meeting/presenting/... → add `work`
- Person/group of people/selfie/... → add `people`
- Airport/train station/hotel/... → add `travel`

**Synonym normalization**: `automobile` → `car`, `cell phone` → `phone`, `canine` → `dog`, `feline` → `cat`, `beverage` → `drink`

**Conflict resolution** (mutually exclusive — keep highest score):
- `indoor` vs `outdoor`
- `daytime` vs `night`
- `close-up` vs `wide shot`
- `sunny` vs `rainy` vs `snowy` vs `foggy` vs `cloudy`

### Step 4: Event Type Scoring

`EventTypeScorer.java` scores each cluster against **31 event types** using category-weighted normalized tag analysis.

#### 4a. Tag Weight Normalization

For each tag detected across all photos in the cluster:

```
raw_weight = (number of photos containing the tag) / (total photos in cluster)
```

This gives a value between 0.0 and 1.0 representing the tag's prevalence, **normalized by cluster size** so scores are comparable across clusters of different sizes.

#### 4b. Category Multipliers

Each tag category has a different multiplier reflecting its importance for event classification:

| Category | Multiplier | Rationale |
|---|---|---|
| **Activities** | 3.0× | Primary signal — "what am I doing?" |
| **Top Tags** | 2.0× | High-level intent (nature, culture, food, etc.) |
| **Scenes** | 1.5× | Location context |
| **Objects** (< 60% prevalence) | 0.3× | Low-prevalence objects are noise |
| **Objects** (≥ 60% prevalence) | 2.0× | Dominant objects are strong signals |
| **Properties** | 0.0× | Excluded entirely (indoor/outdoor, day/night add no event signal) |

#### 4c. Weighted Tag Calculation

```
weighted_value = raw_weight × category_multiplier
```

If a tag appears in multiple categories (e.g., "mountain" as both a scene and an object), only the **highest weighted value** is kept (deduplication via `Math::max`).

#### 4d. Event Type Scoring Formula

Each event type has a set of **indicator tags** with **importance weights** (1.0–3.5):

```
event_score = Σ (weighted_tag_value × indicator_importance)
```

Typical score range: **0–30** (depends on how many indicator tags match and their prevalence).

#### 4e. Business Rules Applied During Scoring

**Meal-Context Rule**: Meal activities (`having dinner`, `having lunch`, `having breakfast`) are zeroed out unless at least one food-context tag exists in the cluster. Food-context tags: `restaurant`, `cafe`, `bar`, `bakery`, `kitchen`, `dining room`, `food`, `cooking`, `eating`, `drinking`, `dining`, `dining out`, `pizza`, `sushi`, `burger`, `sandwich`, `pasta`, `salad`, `steak`.

**Picnic Rule**: The `picnic` tag weight is zeroed out unless at least one photo has BOTH a food tag AND an outdoor tag simultaneously.

**Cross-Suppression Rules** (reduce Nature/Hiking score when competing types are present):
- If **bicycle** tags appear in ≥25% of photos → reduce Nature/Hiking score by 30%
- If **camping** tags appear in ≥25% of photos → reduce Nature/Hiking score by 30%
- Both can stack (cumulative suppression)

**Document Dominance Rule**: If document-related tags appear in ≥70% of photos → force "Documents" to the top score (max score + 10).

#### 4f. Cross-Suppression Tag Sets

| Rule | Tags | Threshold |
|---|---|---|
| **Bicycle** | bicycle, cycling, riding a bike, bicycle helmet | ≥25% of photos |
| **Camping** | tent, campsite, campfire, camping, sleeping bag, caravan, glamping | ≥25% of photos |
| **Document** | document, paper, notebook, whiteboard, screenshot | ≥70% of photos |
| **Home Interior** | home interior, living room, bedroom, bathroom, kitchen, balcony, home, house | ≥65% of photos |

### Step 5: Album Title Generation

The cluster title is generated by `ClusterDescriptionService.java` using **three layered rules** (no LLM involvement):

#### Rule 1: 10% Threshold Rule
From the top 5 event type scores, include all event types whose score is within 10% of the highest score.

```
threshold = top_score × 0.90
Include all from top-5 where score >= threshold AND score > 0
```

#### Rule 2: High Score Rule (>9.9)
From ALL 31 event type scores, include any event type scoring **≥ 9.9**, regardless of whether it's in the top 5 or within 10% of the top.

#### Rule 3: Selfie Rule
If ≥60% of photos in the cluster have the `selfie` property tag → append "Selfies" to the title.

**Title format**: Multiple names are joined with ` / ` separator.
Example: `"Sharing food / Wedding"`, `"Adventure / Nature/Hiking / Selfies"`

### Step 6: LLM Description Generation

`ClusterDescriptionService.java` generates a concise description using a local Ollama LLM. The LLM does **NOT** choose or override the title.

#### Prompt Construction

The LLM receives:
- **Cluster context**: photo count, date range, midpoint time with time-of-day label
- **Top 15 dominant tags**: merged from all categories EXCEPT properties, sorted by occurrence count, with percentages
- **Strict instructions**: factual only, no hallucination, no poetry, 20 words max, only reference tags in the list

#### LLM Configuration

| Parameter | Value |
|---|---|
| Model | `phi3:latest` (local Ollama) |
| API URL | `http://localhost:11434/api/generate` |
| Temperature | 0.3 (low creativity, factual) |
| `num_predict` | 100 tokens max |
| Timeout | 60 seconds |
| Output format | `DESCRIPTION: <20-word-max factual description>` |

#### Known Limitation

The LLM description tends to "dream" — it creates narratives and imagines situations not fully supported by the tags. For example, it may describe "friends celebrating at a restaurant" when the tags only show food and people. This is a known limitation for future improvement. The album **title** (scored, not LLM-generated) is accurate.

### Step 7: Cluster Persistence & Thumbnail Caching

After processing, all data is saved to `.labeling-cache/` inside the photo folder:

```
<photo-folder>/
├── .labeling-cache/
│   ├── clusters.json          # All cluster data (scores, descriptions, per-photo metadata)
│   └── thumbnails/            # Pre-generated 200px JPEG thumbnails
│       ├── 20240409_122927.jpg
│       └── ...
```

#### Partial Cache Reload

When loading from cache:
1. Per-photo tags/metadata are **preserved** (no re-extraction needed)
2. Cluster `label`, `description`, `eventTypeScores`, `normalizedTagWeights`, and `processingReport` are **cleared**
3. "Run Sequence" button is enabled immediately (no CLIP model initialization needed)
4. On "Run Sequence": tag extraction is **skipped** for photos that already have metadata; only scoring + title + LLM description are recomputed
5. This allows rapid iteration on scoring rules without re-running the expensive CLIP pipeline

---

## Photo Quality Scoring Engine

The photo scoring system evaluates every photo in a cluster using a **4-school ensemble architecture**. Each school produces an independent sub-score in the range [0, 1], which are then combined via configurable weights into a final score on the **1–10 display scale**.

Scoring is triggered per-cluster via the **"Score Photos"** button in the Events tab. Results are cached to `.labeling-cache/scoring/` as JSON and reloaded instantly on subsequent visits.

### Scoring Schools

#### School 1 — Technical Quality (default weight: 0.20)

Measures objective image quality using pixel-level analysis. Computed from the **thumbnail JPEG** (200px) for speed.

| Metric | How it's computed | What it measures |
|---|---|---|
| **Sharpness** | Laplacian variance of grayscale image | Overall focus quality |
| **Center sharpness** | Laplacian variance of center 50% crop | Subject focus (center-weighted) |
| **Noise estimate** | Median absolute deviation of Laplacian | Sensor noise / grain |
| **Exposure** | Mean brightness of grayscale; penalizes deviation from 0.45 target | Over/under-exposure |
| **Contrast** | Standard deviation of grayscale pixel values | Tonal range |
| **Histogram quality** | Counts empty bins in 64-bin brightness histogram; penalizes gaps | Clipping and posterization |

**Sub-score formula**: Each metric is normalized to [0, 1] within the cluster (min-max), then averaged with equal weight into `schoolTechnical`.

#### School 2 — Visual Appeal (default weight: 0.40)

Measures aesthetic qualities that make a photo visually pleasing. Designed to favor **nature and landscape beauty**.

| Metric | How it's computed | What it measures |
|---|---|---|
| **Color richness** | Number of distinct hue bins (out of 36) with ≥0.5% pixel coverage | Color diversity and vibrancy |
| **Saturation** | Mean saturation across all pixels in HSB color space | Color intensity |
| **Warmth** | Fraction of pixels in warm hue range (reds, oranges, yellows: 0°–60° and 300°–360°) | Golden/warm color tone |
| **Sky presence** | Fraction of pixels in the top 1/3 of the image that are blue-ish (hue 180°–250°, saturation > 0.15, brightness > 0.3) | Open sky, landscapes |
| **Composition** | Rule-of-thirds variance: measures how much visual energy concentrates at the 4 power points vs. uniform distribution | Compositional interest |

**Sub-score formula**: Each metric is normalized to [0, 1] within the cluster (min-max), then averaged with equal weight into `schoolVisualAppeal`.

**Design note**: The sky presence metric and color richness are specifically designed to boost photos with natural scenery — blue skies, colorful landscapes, sunsets. This is intentional: visual appeal is tuned toward nature photography.

#### School 3 — Semantic Interest (default weight: 0.40)

Measures how interesting the photo's content is, using CLIP embeddings and labeling metadata.

| Metric | How it's computed | What it measures |
|---|---|---|
| **CLIP aesthetic** | Cosine similarity between the photo's CLIP embedding and a pre-computed "outstanding photograph" text embedding, minus similarity to "horrible photograph" | Neural aesthetic judgment |
| **Tag boost** | Counts high-value tags from the photo's labeling metadata: nature, culture, celebration, adventure, travel, etc. Normalized by max possible (10 tags) | Semantic richness of content |
| **Face bonus** | 0.3 bonus if the photo has ≥1 detected face (from labeling metadata: person, group of people, selfie, baby, child) | People presence boost |

**Sub-score formula**: CLIP aesthetic is normalized [0, 1] within cluster. Tag boost and face bonus are added as raw values. Combined into `schoolSemantic`, clamped to [0, 1].

**CLIP aesthetic detail**: Uses stored CLIP embeddings from the labeling pipeline (512-dim ViT-B/32). If no CLIP embedding is available for a photo, the aesthetic score defaults to 0.5 (neutral).

#### School 4 — Context (default weight: 0.00)

Measures contextual quality signals that don't come from pixel analysis. **Currently disabled by default** (weight = 0.00) because it was found to not contribute meaningfully to photo quality ranking.

| Metric | How it's computed | What it measures |
|---|---|---|
| **Golden hour** | Uses GPS coordinates + timestamp to compute solar position via astronomical formula; checks if sun altitude is within golden hour range (0°–15° above horizon) | Magic light conditions |
| **Resolution bonus** | `min(1.0, totalPixels / 12_000_000)` — scales linearly up to 12MP | Image resolution quality |

**Sub-score formula**: Golden hour (0 or 1) weighted at 60%, resolution bonus weighted at 40%, combined into `schoolContext`.

**Why disabled**: Golden hour requires GPS data (often missing), and resolution is uniform within most camera rolls. The signal-to-noise ratio was too low to justify its weight.

### Ensemble Score Computation

The final score is a weighted average of the 4 school sub-scores:

```
weighted_score = (wTechnical × schoolTechnical + wVisualAppeal × schoolVisualAppeal
                + wSemantic × schoolSemantic + wContext × schoolContext)
                / (wTechnical + wVisualAppeal + wSemantic + wContext)

final_score = 1.0 + 9.0 × weighted_score    // maps [0,1] → [1,10]
```

**Default weights** (tunable via GUI sliders in the Scoring Weights tab):

| School | Weight | Rationale |
|---|---|---|
| Technical | 0.20 | Baseline quality — sharp and properly exposed |
| Visual Appeal | 0.40 | Dominant signal — favors colorful, well-composed nature shots |
| Semantic | 0.40 | Content richness — interesting subjects, aesthetic CLIP judgment |
| Context | 0.00 | Disabled — golden hour/resolution too noisy |

Weights are persisted to `~/.labeling-vector/scoring-weights.json` across sessions.

### Normalization

All raw metrics are normalized **within each cluster** using min-max scaling:

```
normalized = (raw - min_in_cluster) / (max_in_cluster - min_in_cluster)
```

This means scores are **relative within a cluster**, not absolute. A score of 8.5 in a cluster of excellent photos means something different than 8.5 in a cluster of poor photos. This is by design: we want to find the **best photos within each event**, not compare across events.

### Best Picks Selection Algorithm

After scoring, the system selects the **best representative photos** from each cluster. The algorithm has 6 steps:

#### Step 1 — Timestamp Sorting

All photos with EXIF timestamps are sorted chronologically. Photos without timestamps go to a separate "no-time" pool.

#### Step 2 — Mini-Cluster Grouping

Photos are grouped into **mini-clusters** based on timestamp proximity: consecutive photos within **5 minutes** of each other belong to the same mini-cluster. This identifies "moments" — bursts of photos taken at the same scene.

```
MINI_CLUSTER_GAP_SECONDS = 300 (5 minutes)
```

#### Step 3 — Winner Selection

- **Multi-photo mini-clusters** (2+ photos): The highest-scoring photo is selected as the **cluster winner**, representing that moment.
- **Singletons** (1 photo, no close neighbor): Added to the singletons pool.
- Photos without timestamps also go to the singletons pool.

#### Step 4 — Guaranteed Cluster Winners

All mini-cluster winners are **guaranteed picks** — they represent different moments in time and are never deduplicated against each other. Each winner is added directly to the final selection.

#### Step 5 — Singleton Selection with Deduplication

The top **5 singletons** (by score) are considered for addition. Each singleton is checked for visual similarity against all already-selected photos using:

```
similarity = max(CLIP_cosine_similarity, color_fingerprint_cosine_similarity)
```

If `similarity > threshold` (default 0.80), the singleton is **skipped** as a duplicate. Otherwise it's added. This prevents near-identical standalone photos from both appearing.

**Similarity uses two signals**:
- **CLIP embedding similarity**: 512-dim cosine similarity captures semantic/visual similarity (e.g., same scene from slightly different angle)
- **Color fingerprint similarity**: 48-dim HSB histogram cosine similarity catches color-identical frames even when CLIP sees them as different

The **maximum** of both is used, so either signal alone can trigger deduplication.

#### Step 6 — Fillup Rule (Minimum 5 Picks)

If after steps 4 and 5 the total number of picks is **fewer than 5**, the algorithm goes back into all mini-clusters and pulls additional diverse photos:

1. Collect all photos not yet selected from all mini-clusters
2. Sort by score (highest first)
3. Greedily add photos that pass the similarity dedup check against already-selected picks
4. Stop when 5 picks are reached or all candidates are exhausted

```
MIN_DESIRED_PICKS = 5
```

This ensures that even when all photos fall into a single mini-cluster (e.g., one 45-minute hiking session), the user still gets up to 5 diverse best picks rather than just 1 winner.

#### Selection Parameters

| Parameter | Value | Description |
|---|---|---|
| Mini-cluster gap | 5 minutes (300s) | Max time between photos in same mini-cluster |
| Max singleton picks | 5 | Max standalone photos to consider |
| Min desired picks | 5 | Fillup target if fewer picks after steps 4+5 |
| Similarity threshold | 0.80 | Dedup threshold (0 = identical only, 1 = skip everything) |

### Photo Viewer

Clicking any photo thumbnail opens the **PhotoViewerOverlay**, a full-screen viewer overlaid on the application window.

| Feature | Detail |
|---|---|
| **EXIF orientation** | Reads EXIF orientation tag (1–8) and applies correct rotation/flip so photos display upright regardless of how the camera stored them |
| **Navigation** | Left/right arrow keys to move between photos in the current cluster |
| **Close** | Escape key or click outside the image |
| **Scaling** | Photos are scaled to fit the window while preserving aspect ratio |
| **Background** | Semi-transparent dark overlay behind the photo |

### Scoring Cache

Scores are cached per-cluster in `.labeling-cache/scoring/`:

```
<photo-folder>/
├── .labeling-cache/
│   ├── clusters.json
│   ├── thumbnails/
│   └── scoring/
│       ├── cluster_0_scores.json
│       ├── cluster_1_scores.json
│       └── ...
```

Each file contains the full `PhotoScore` array including all raw metrics, normalized values, school sub-scores, fingerprints, and the final score. Re-scoring overwrites the cache.

### Score Overlay & Display Toggles

After scoring, every photo tile in the grid shows its score information **below the tag chips**:

| Element | Format | Style |
|---|---|---|
| **Score badge** | `7.2` | Colored background: gold (#F57F17) for ≥7, orange (#FF9800) for ≥5, grey (#9E9E9E) for <5 |
| **School breakdown** | `T:65 V:80 S:45` | Grey text showing Technical, Visual, Semantic sub-scores as percentages (0–100) |

Two **toggle checkboxes** in the Events tab settings bar control visibility:

| Checkbox | Default | Effect |
|---|---|---|
| **Show Tags** | ✓ On | Shows/hides the tag label chips (top_tags, scenes, objects, activities, properties) on all tiles |
| **Show Scores** | ✓ On | Shows/hides the score badge and sub-score breakdown on all tiles |

Scores persist across cluster switches — selecting a previously-scored cluster immediately re-applies scores to tiles without re-scoring.

### Best Pick Quality Filter

Best picks with `finalScore < 4.0` are automatically removed after selection. This filters out low-quality images such as screenshots, scanned documents, and uninteresting objects that occasionally pass through the scoring pipeline.

---

## Complete Event Type Definitions (31 Types)

Each event type has indicator tags with importance weights (1.0–3.5). Higher importance = stronger signal.

### 1. Wedding
`wedding ceremony` (3.0), `wedding reception` (3.0), `wedding ring` (2.5), `wedding dress` (2.5), `bride` (2.5), `groom` (2.5), `bouquet` (1.5), `wedding venue` (2.0), `banquet hall` (1.5), `engagement ring` (2.5), `celebration` (1.0), `toasting` (1.0), `flowers bouquet` (1.0)

### 2. Anniversaries
`birthday party` (3.0), `birthday cake` (3.0), `cake candles` (2.5), `candle` (1.5), `balloon` (2.0), `gift` (1.5), `celebrating` (1.5), `cake` (1.5), `party decorations` (2.0), `celebration` (1.0), `toasting` (1.0)

### 3. Graduations
`graduation ceremony` (3.0), `graduation cap` (3.0), `diploma` (2.5), `academic gown` (2.5), `campus` (1.5), `school` (1.5), `celebration` (1.0), `group photo` (1.0)

### 4. Baby
`baby` (3.0), `child` (3.0), `baby shower` (2.5), `gender reveal` (2.5), `stroller` (2.5), `toddler` (3.0), `infant` (3.0), `nursery` (2.0), `diaper` (2.0), `pacifier` (2.0), `crib` (2.0), `playground` (1.5)

### 5. Celebration
`celebration` (3.0), `decorating` (3.0), `party decorations` (3.0), `balloon` (2.5), `gift` (2.5), `cake` (2.5), `candle` (2.0), `confetti` (2.5), `festive` (2.5), `tree` (1.5), `wreath` (2.0), `garland` (2.0), `fireworks` (2.5), `banner` (2.0), `ribbon` (1.5)

### 6. Family time
`baby` (2.0), `child` (2.0), `family gathering` (2.5), `family` (2.0), `group photo` (1.5), `home interior` (1.5), `living room` (1.5), `garden` (1.0), `park` (1.0), `playground` (1.5), `playing with pets` (1.5), `stroller` (1.5), `people` (1.0)

### 7. Parties
`dancing` (2.5), `nightclub` (2.5), `bar` (2.0), `party decorations` (2.0), `balloon` (1.5), `celebrating` (1.5), `toasting` (1.5), `cocktail` (1.5), `beer` (1.0), `wine` (1.0), `night` (1.0), `crowd` (1.0), `music` (1.0), `dj` (1.5)

### 8. Sharing food
`having dinner` (3.0), `having lunch` (2.5), `having breakfast` (2.0), `dining out` (3.0), `restaurant` (3.0), `cafe` (2.5), `bar` (2.0), `eating` (2.5), `drinking` (2.0), `cooking` (2.0), `barbecue` (2.5), `food` (2.0), `dining` (2.0), `dining room` (2.0), `kitchen` (1.5), `bakery` (1.5), `cocktail` (1.5), `wine` (1.5), `beer` (1.5), `menu` (1.5), `table` (1.0)

### 9. School Events
`school` (3.0), `classroom` (2.5), `campus` (2.0), `school play` (2.5), `school sports` (2.0), `graduation ceremony` (1.5), `graduation cap` (1.5), `library` (1.0), `studying` (1.0), `child` (1.0)

### 10. City Tour
`visiting a city` (3.0), `sightseeing` (2.5), `city street` (2.5), `downtown` (2.5), `city skyline` (2.0), `city` (2.0), `urban` (2.0), `street` (1.5), `bridge` (1.5), `plaza` (1.5), `market` (1.5), `skyscraper` (1.5), `subway station` (1.0), `landmark` (2.0)

### 11. Nature/Hiking
`hiking` (3.0), `trail` (2.5), `forest` (2.5), `woods` (2.0), `mountain` (2.0), `valley` (2.0), `lake` (1.5), `river` (1.5), `waterfall` (2.0), `countryside` (1.5), `meadow` (1.5), `nature` (2.0), `natural setting` (1.5), `mountainous` (1.5), `forest setting` (1.5)

### 12. Beach
`beach` (3.0), `ocean` (2.5), `sea` (2.5), `coast` (2.0), `sand` (2.0), `seaside` (2.5), `swimming` (1.5), `going to the beach` (2.5), `beach setting` (2.0), `waterfront` (1.5), `surfing` (2.0), `sunbathing` (1.5), `swimsuit` (1.5)

### 13. Mountain/ski
`ski resort` (3.0), `skiing` (3.0), `snowboarding` (3.0), `snowy landscape` (2.5), `mountain` (2.0), `mountain cabin` (2.0), `skis` (2.5), `snowboard` (2.5), `snow` (2.0), `mountainous` (1.5), `cold weather` (1.5), `cable car` (2.0), `chairlift` (2.0)

### 14. Adventure
`exploring` (3.0), `adventure` (2.5), `canyon` (2.5), `cliff` (2.5), `waterfall` (2.0), `cave` (2.0), `rock` (1.5), `trail` (2.0), `hiking` (1.5), `mountain` (1.5), `forest` (1.5), `nature` (1.5), `outdoor` (1.0), `backpack` (1.5), `sightseeing` (1.0)

### 15. Camping
`camping` (3.5), `campsite` (3.0), `tent` (3.0), `campfire` (3.0), `sleeping bag` (2.5), `caravan` (2.5), `glamping` (3.0), `outdoor` (1.5), `meadow` (1.5), `countryside` (1.5), `nature` (1.5), `forest` (1.5), `relaxing` (1.0), `barbecue` (1.5), `blanket` (1.0)

### 16. Cycling
`cycling` (3.5), `riding a bike` (3.5), `bicycle` (3.5), `bicycle helmet` (2.5), `helmet` (1.5), `trail` (2.0), `road` (2.0), `highway` (1.5), `countryside` (1.5), `nature` (1.0), `outdoor` (1.5), `sports` (1.5), `backpack` (1.0)

### 17. Shopping Trip
`shopping` (3.0), `shopping mall` (2.5), `store` (2.5), `supermarket` (2.0), `market` (2.0), `bookstore` (1.5), `bag` (1.5), `handbag` (1.5), `city` (1.0), `urban` (1.0)

### 18. Cultural hike
`museum` (3.0), `art gallery` (2.5), `museum visit` (2.5), `art exhibition` (2.5), `monument` (2.5), `historic site` (2.5), `cathedral` (2.0), `temple` (2.0), `mosque` (2.0), `church` (1.5), `castle` (2.0), `palace` (2.0), `ruins` (2.0), `painting` (1.5), `sculpture` (1.5), `culture` (2.0), `visiting a monument` (2.0), `artistic` (1.0)

### 19. Boat Trips
`boat trip` (3.0), `boat` (2.5), `ship` (2.5), `cruise ship` (3.0), `harbor` (2.0), `marina` (2.0), `boat dock` (2.0), `ocean` (1.5), `sea` (1.5), `waterfront` (1.5), `sailing` (2.5), `ferry` (2.0), `port` (1.5), `pier` (1.5)

### 20. Music time
`concert` (3.0), `festival` (2.5), `concert hall` (2.0), `stage` (2.5), `performing on stage` (2.5), `playing music` (2.0), `singing` (2.0), `dancing` (1.5), `musical instrument` (2.0), `guitar` (1.5), `drum` (1.5), `microphone` (2.0), `crowd` (1.5), `band` (2.0), `dj` (2.0), `festival grounds` (2.0), `music` (2.0)

### 21. Theater/Shows
`theater` (3.0), `opera house` (2.5), `performing on stage` (2.5), `stage` (2.0), `cinema` (1.5), `costume` (2.0), `performance` (2.0), `drama` (1.5), `curtain` (1.5), `audience` (1.5)

### 22. Carnival
`carnival` (3.0), `parade` (3.0), `masquerade` (2.5), `costume` (2.5), `mask` (2.5), `float` (2.0), `festival grounds` (1.5), `fair` (2.0), `amusement park` (2.0), `fireworks` (1.5), `crowd` (1.0), `colorful` (1.0), `celebration` (1.0)

### 23. Fashion
`fashion show` (3.0), `runway` (3.0), `exhibition` (2.5), `art exhibition` (2.0), `art gallery` (1.5), `modeling` (2.5), `dress` (1.5), `fashion` (2.0), `spotlight` (1.5), `stage` (1.0)

### 24. Sports
`sports match` (3.0), `race event` (2.5), `stadium` (2.5), `sports field` (2.0), `playing soccer` (2.5), `playing basketball` (2.5), `playing tennis` (2.5), `playing volleyball` (2.0), `working out` (2.0), `running` (2.0), `jogging` (1.5), `swimming` (1.5), `yoga` (1.5), `gym` (2.0), `soccer ball` (2.0), `basketball` (2.0), `tennis racket` (2.0), `sports jersey` (2.0), `trophy` (1.5), `sports` (2.0)

### 25. Gaming
`gaming` (3.0), `esports` (3.0), `video game` (2.5), `gaming setup` (2.5), `controller` (2.0), `headphones` (1.5), `monitor` (2.0), `laptop` (1.0), `tv` (1.0)

### 26. Workshops
`presenting` (2.5), `meeting` (2.0), `classroom` (2.5), `studying` (2.0), `workshop` (2.5), `whiteboard` (2.5), `lecture hall` (2.5), `library` (1.5), `working on laptop` (1.5), `conference room` (2.0), `work` (1.5), `book` (1.0)

### 27. Motorsport
`car show` (3.0), `motorsport` (3.0), `race event` (2.5), `race track` (2.5), `racing` (2.5), `sports car` (2.5), `car` (2.0), `motorcycle` (2.0), `driving` (1.5), `highway` (1.0)

### 28. Work Events
`conference room` (2.5), `presenting` (2.5), `meeting` (2.5), `office` (2.0), `coworking space` (2.0), `working on laptop` (1.5), `whiteboard` (2.0), `lecture hall` (1.5), `badge` (2.0), `podium` (2.0), `name tag` (2.0), `work` (1.5)

### 29. Drinks
`drinking` (3.0), `cocktail` (3.0), `wine` (2.5), `beer` (2.5), `bar` (3.0), `nightclub` (2.0), `toasting` (2.5), `pub` (2.5), `bottle` (1.5), `glass` (1.5), `night` (1.0)

### 30. Documents
`document` (3.5), `paper` (3.0), `notebook` (3.0), `whiteboard` (3.0), `screenshot` (2.5), `taking notes` (2.0), `documenting` (2.0), `studying` (1.0)

### 31. Hotel stays
`hotel` (3.5), `hotel room` (3.5), `hotel lobby` (3.0), `resort` (3.0), `lobby` (2.0), `glamping` (2.5), `bed` (2.0), `room key` (2.0), `towel` (1.5), `swimming pool` (1.5), `balcony` (1.5), `spa` (1.5), `bedroom` (1.5), `bathroom` (1.0)

---

## Complete Tag Ontology

### top_tags (10 labels)
`nature`, `culture`, `city`, `sports`, `food`, `celebration`, `travel`, `people`, `work`, `animals`

### scenes (93 labels)
`street`, `city street`, `downtown`, `residential neighborhood`, `suburb`, `old town`, `city skyline`, `bridge`, `square`, `plaza`, `market`, `alley`, `park`, `garden`, `playground`, `zoo`, `botanical garden`, `forest`, `woods`, `jungle`, `rainforest`, `mountain`, `hill`, `valley`, `lake`, `river`, `waterfall`, `ocean`, `sea`, `coast`, `beach`, `cliff`, `countryside`, `farm`, `field`, `meadow`, `desert`, `canyon`, `snowy landscape`, `ski resort`, `trail`, `campsite`, `stadium`, `sports field`, `gym`, `swimming pool`, `tennis court`, `basketball court`, `restaurant`, `cafe`, `bar`, `bakery`, `kitchen`, `dining room`, `museum`, `art gallery`, `theater`, `concert hall`, `opera house`, `cinema`, `church`, `cathedral`, `temple`, `mosque`, `synagogue`, `castle`, `palace`, `monument`, `ruins`, `historic site`, `airport`, `train station`, `subway station`, `bus stop`, `hotel`, `lobby`, `office`, `coworking space`, `classroom`, `library`, `shopping mall`, `store`, `supermarket`, `bookstore`, `home interior`, `living room`, `bedroom`, `bathroom`, `balcony`, `workshop`, `factory`, `construction site`, `warehouse`, `hospital`, `clinic`, `pharmacy`, `conference room`, `wedding venue`, `banquet hall`, `festival grounds`, `fair`, `amusement park`, `road`, `highway`, `parking lot`, `harbor`, `marina`, `boat dock`, `mountain cabin`, `village`, `town square`

### objects (120 labels)
`person`, `baby`, `child`, `man`, `woman`, `group of people`, `crowd`, `dog`, `cat`, `horse`, `bird`, `duck`, `swan`, `cow`, `sheep`, `goat`, `car`, `truck`, `bus`, `train`, `tram`, `subway`, `airplane`, `boat`, `ship`, `bicycle`, `motorcycle`, `scooter`, `skateboard`, `building`, `house`, `apartment building`, `skyscraper`, `tower`, `bridge`, `road`, `street sign`, `traffic light`, `crosswalk`, `tree`, `flower`, `grass`, `mountain`, `rock`, `sand`, `snow`, `water`, `bench`, `fountain`, `statue`, `phone`, `smartphone`, `camera`, `laptop`, `tablet`, `headphones`, `book`, `newspaper`, `bag`, `backpack`, `suitcase`, `handbag`, `wallet`, `hat`, `cap`, `sunglasses`, `scarf`, `jacket`, `coat`, `dress`, `suit`, `shoes`, `sneakers`, `boots`, `watch`, `jewelry`, `bottle`, `cup`, `glass`, `mug`, `plate`, `bowl`, `fork`, `knife`, `spoon`, `coffee`, `tea`, `beer`, `wine`, `cocktail`, `pizza`, `burger`, `sandwich`, `pasta`, `salad`, `steak`, `sushi`, `cake`, `bread`, `croissant`, `ice cream`, `fruit`, `apple`, `banana`, `vegetables`, `flag`, `balloon`, `gift`, `candle`, `fireworks`, `musical instrument`, `guitar`, `piano`, `drum`, `microphone`, `stage`, `speaker`, `spotlight`, `soccer ball`, `basketball`, `tennis racket`, `baseball bat`, `skis`, `snowboard`, `helmet`, `tent`, `campfire`, `map`, `passport`, `menu`, `sign`, `poster`, `painting`, `sculpture`, `flowers bouquet`, `chair`, `table`, `sofa`, `bed`, `window`, `door`, `mirror`, `tv`, `monitor`, `food tray`, `bicycle helmet`, `stroller`, `umbrella`, `camera tripod`, `pet leash`, `cake candles`, `wedding ring`, `bouquet`, `graduation cap`, `sports jersey`, `trophy`

### activities (56 labels)
`walking`, `running`, `jogging`, `hiking`, `cycling`, `skiing`, `snowboarding`, `swimming`, `playing soccer`, `playing basketball`, `playing tennis`, `playing volleyball`, `working out`, `yoga`, `dancing`, `singing`, `playing music`, `performing on stage`, `eating`, `drinking`, `cooking`, `baking`, `having dinner`, `having lunch`, `having breakfast`, `shopping`, `sightseeing`, `taking photos`, `traveling`, `camping`, `picnic`, `studying`, `reading`, `working on laptop`, `meeting`, `presenting`, `driving`, `riding a bike`, `riding a train`, `flying`, `wedding ceremony`, `wedding reception`, `birthday party`, `celebrating`, `toasting`, `graduation ceremony`, `concert`, `festival`, `parade`, `sports match`, `race event`, `museum visit`, `art exhibition`, `going to the beach`, `boat trip`, `visiting a city`, `visiting a monument`, `playing with pets`

### properties (42 labels)
`indoor`, `outdoor`, `daytime`, `night`, `sunset`, `sunrise`, `golden hour`, `rainy`, `snowy`, `foggy`, `cloudy`, `sunny`, `portrait`, `landscape`, `close-up`, `wide shot`, `macro`, `selfie`, `group photo`, `crowd`, `empty scene`, `motion blur`, `sharp`, `blurry`, `low light`, `flash photo`, `formal`, `casual`, `urban`, `rural`, `natural setting`, `waterfront`, `mountainous`, `forest setting`, `beach setting`, `cute`, `romantic`, `dramatic lighting`, `high contrast`, `low contrast`, `colorful`, `monochrome`, `black and white`, `text visible`, `signage`, `artistic`, `documentary`, `front view`, `aerial view`

---

## Configuration

### Cluster Settings (GUI)

| Setting | Default | Description |
|---|---|---|
| Time gap | 2 hours | Max time between consecutive photos in same cluster |
| Geo distance | 5 km | Max GPS distance for cluster splitting (Haversine formula) |
| Min photos | 15 | Minimum photos per cluster (smaller clusters are discarded) |

### Label Thresholds (GUI)

| Category | Default Threshold | Top-K | Description |
|---|---|---|---|
| Top tags | 0.25 | 5 | Minimum cosine similarity for top-level tags |
| Scenes | 0.24 | 5 | Minimum cosine similarity for scene labels |
| Objects | 0.27 | 12 | Minimum cosine similarity for object labels |
| Activities | 0.26 | 5 | Minimum cosine similarity for activity labels |
| Properties | 0.24 | 8 | Minimum cosine similarity for property labels |

### Scoring Parameters (Code)

| Parameter | Value | Location |
|---|---|---|
| Activity multiplier | 3.0× | `EventTypeScorer.WEIGHT_ACTIVITIES` |
| Top-tags multiplier | 2.0× | `EventTypeScorer.WEIGHT_TOP_TAGS` |
| Scene multiplier | 1.5× | `EventTypeScorer.WEIGHT_SCENES` |
| Object multiplier (low) | 0.3× | `EventTypeScorer.WEIGHT_OBJECTS_LOW` |
| Object multiplier (high) | 2.0× | `EventTypeScorer.WEIGHT_OBJECTS_HIGH` |
| Object dominance threshold | 60% | `EventTypeScorer.OBJECT_DOMINANCE_THRESHOLD` |
| Properties multiplier | 0.0× | `EventTypeScorer.WEIGHT_PROPERTIES` |
| Cross-suppression factor | 30% | `EventTypeScorer.CROSS_SUPPRESSION_FACTOR` |
| Cross-suppression threshold | 25% | `EventTypeScorer.CROSS_SUPPRESSION_THRESHOLD` |
| Document dominance threshold | 70% | `EventTypeScorer.DOCUMENT_DOMINANCE_THRESHOLD` |
| Home interior dominance threshold | 65% | `EventTypeScorer.HOME_DOMINANCE_THRESHOLD` |

### Title Rule Parameters (Code)

| Parameter | Value | Location |
|---|---|---|
| 10% threshold | top_score × 0.90 | `ClusterDescriptionService.describeCluster` |
| High score inclusion | ≥ 9.9 | `ClusterDescriptionService.describeCluster` |
| Selfie ratio threshold | ≥ 60% | `ClusterDescriptionService.describeCluster` |

### LLM Parameters (Code)

| Parameter | Value | Location |
|---|---|---|
| Model | `phi3:latest` | `ClusterDescriptionService.DEFAULT_MODEL` |
| API URL | `http://localhost:11434/api/generate` | `ClusterDescriptionService.OLLAMA_URL` |
| Temperature | 0.3 | `ClusterDescriptionService.callOllama` |
| Max tokens | 100 | `ClusterDescriptionService.callOllama` |
| Timeout | 60,000 ms | `ClusterDescriptionService.TIMEOUT_MS` |
| Top tags fed to LLM | 15 | `ClusterDescriptionService.buildPrompt` |
| Max description words | 20 | `ClusterDescriptionService.parseDescription` |

### UI Parameters (Code)

| Parameter | Value | Location |
|---|---|---|
| Tooltip show delay | 200 ms | `ClusterListCell.updateItem` |
| Tooltip show duration | 15 seconds | `ClusterListCell.updateItem` |
| Tooltip hide delay | 200 ms | `ClusterListCell.updateItem` |
| Score display locale | US (dot decimal) | `MainController` report formatting |

---

## Usage

### First Run (Full Processing)

1. Launch: `mvn javafx:run`
2. Select a folder containing photos
3. Photos are automatically clustered by timestamp
4. Adjust thresholds and cluster settings (optional)
5. Click **"Run Sequence"** to process all clusters
6. Each cluster gets: per-photo CLIP tags → event type scoring → LLM description
7. After completion, all data is saved to `.labeling-cache/`

### Subsequent Runs (Instant Reload + Rescore)

1. Select the same folder
2. Click **"Load Cache"** when prompted
3. All clusters load instantly with per-photo tags preserved
4. Titles/descriptions/scores are cleared (ready for rescore)
5. Click **"Run Sequence"** — tag extraction is skipped, only scoring + LLM runs
6. This allows rapid iteration on scoring rules

### Single Cluster Processing

- Select a cluster from the list and click **"Tag"** to process just that cluster
- Cache is updated after processing

---

## Requirements

- **Java 17+** with JavaFX 21
- **~500MB disk space** for CLIP model (downloaded on first run)
- **Ollama** with `phi3:latest` model for LLM descriptions (`ollama pull phi3:latest`)
- **ImageMagick** (recommended) for fast HEIC/HEIF conversion
- Fallback: ffmpeg or Windows BitmapDecoder (PowerShell)

## Building

```bash
mvn clean package
```

## Running

```bash
mvn javafx:run
```

## Generating Text Embeddings (Offline)

After modifying `ontology/labels_v1.json` or `ontology/prompts_v1.json`:

```bash
cd offline
python build_text_embeddings.py
```

This generates `embeddings_v1.bin` (float16) and `index_v1.json` in `src/main/resources/embeddings/`.

---

## Version History

### v5 (current) — `stable-v5-score-overlay`

- **Score overlay on all photo tiles**: Every photo tile displays the final score (colored badge: gold ≥7, orange ≥5, grey <5) plus per-school breakdown (`T:65 V:80 S:45`) directly under the tag chips
- **Show Tags toggle**: Checkbox in the Events tab settings bar to show/hide tag label chips on all photo tiles
- **Show Scores toggle**: Checkbox in the Events tab settings bar to show/hide score badges and sub-score breakdowns on all photo tiles
- **Cached score display**: Scores are applied to tiles on cluster selection if previously scored, surviving cluster switches without re-scoring
- **Best pick quality filter**: Best picks with `finalScore < 4.0` are automatically excluded — filters out documents, screenshots, and mundane objects
- **All-scores storage**: Full `PhotoScore` list per cluster is now stored in memory alongside best picks, enabling per-tile score lookup by image path

### v4 — `stable-v4-photo-scoring`

- **4-school ensemble photo scoring engine**: Technical Quality, Visual Appeal, Semantic Interest, Context — each producing independent [0,1] sub-scores combined into a 1–10 final score
- **Pixel-level quality metrics**: sharpness (Laplacian variance), center sharpness, noise estimation, exposure analysis, contrast, histogram quality, color richness, saturation, warmth, sky presence, rule-of-thirds composition
- **CLIP aesthetic scoring**: uses stored 512-dim CLIP embeddings to compute neural aesthetic judgment (similarity to "outstanding photograph" minus "horrible photograph")
- **Semantic tag boost**: rewards photos containing high-value content tags (nature, culture, celebration, adventure, travel)
- **Context scoring**: golden hour detection via GPS + solar position math, resolution bonus (disabled by default — weight 0.00)
- **Default weight tuning**: Technical=0.20, Visual Appeal=0.40, Semantic=0.40, Context=0.00 — favors visually beautiful nature shots over pure technical quality
- **GUI weight sliders**: 4 school weight sliders + similarity threshold slider in Scoring Weights tab, persisted to `~/.labeling-vector/scoring-weights.json`
- **Best picks selection**: mini-cluster grouping by 5-minute timestamp proximity → winner per moment → top 5 singletons with dedup → fillup to minimum 5 diverse picks
- **Visual similarity deduplication**: max(CLIP cosine similarity, color fingerprint cosine similarity) with configurable threshold (default 0.80)
- **Fillup rule**: if fewer than 5 best picks after initial selection, pulls additional diverse high-scoring photos from mini-clusters
- **Photo viewer overlay**: full-screen EXIF-orientation-corrected viewer with left/right arrow navigation and escape to close
- **Color fingerprint**: 48-dim HSB histogram per photo for fast similarity comparison when CLIP embeddings are unavailable
- **Per-cluster score caching**: scores saved to `.labeling-cache/scoring/cluster_N_scores.json` for instant reload
- **23 unit tests**: covering all scoring schools, normalization, weight computation, best-picks selection, deduplication, and edge cases

### v3 — `stable-v1`

- **31 event types** (added Celebration, Drinks, Hotel stays; removed Daily Life, Home Renovations, Baby Showers; renamed Baby to focus on child-specific tags only)
- **Multi-name album titles**: 10% threshold rule + >9.9 high-score rule + selfie detection rule
- **Selfie business rule**: if ≥60% of photos have `selfie` property tag → "Selfies" added to title
- **Celebration event type**: captures decoration, gift, cake, confetti, fireworks (separated from Baby)
- **Baby event type refined**: only baby/child/toddler/infant-specific tags (no more decoration/celebration overlap)
- **LLM prompt rewrite**: feeds top 15 dominant tags with occurrence counts (excluding properties) instead of event type names
- **Partial cache reload**: on cache load, per-photo tags preserved but scores/titles/descriptions cleared for recomputation
- **Score display fix**: uses Locale.US for dot decimal separator (was showing comma on European locales, making 15.235 look like 15,235)
- **Tooltip duration**: 15 seconds (was fraction of a second)
- **Processing report cleared on cache load**: prevents stale score display
- **Cross-suppression**: bicycle and camping tags suppress Nature/Hiking by 30% each
- **Document dominance**: ≥70% document tags forces "Documents" to top
- **Meal-context rule**: meal activities zeroed without food context
- **Picnic rule**: picnic tag zeroed unless photo has both food AND outdoor tags
- Known limitation: LLM descriptions tend to hallucinate/create narratives beyond what tags support

### v2 — `stable-v2-cluster-labeling`

- Rewritten `EventTypeScorer` with category multipliers and object dominance
- 27 event types
- Cluster title always = #1 scored event type (no LLM override)
- LLM generates description only
- Properties excluded from scoring and LLM prompt
- Cluster persistence and thumbnail caching
- Cache-first loading with instant reload

### v1

- Initial CLIP-based labeling pipeline
- Basic event type scoring
- LLM-based title + description selection
