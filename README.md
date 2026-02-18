# Labeling-vector

A desktop application for AI-powered photo labeling, clustering, and album generation using CLIP vector embeddings and local LLM description generation.

## Features

- **Folder Selection**: Browse and select folders containing photos (JPEG, PNG, HEIC/HEIF)
- **Timestamp-based Clustering**: Groups photos using 2N neighbor algorithm based on timestamps and optional GPS proximity
- **CLIP Vectorization**: Uses pre-trained CLIP ViT-B/32 model for semantic image understanding
- **Multi-category Labeling**: Assigns tags across 5 categories (top tags, scenes, objects, activities, properties)
- **Event Type Scoring**: Scores each cluster against 27 predefined event types using category-weighted tag analysis
- **LLM Description Generation**: Generates concise album descriptions using a local Ollama LLM (phi3:latest)
- **Cluster Persistence**: Saves all cluster data (tags, scores, descriptions) to `.labeling-cache/clusters.json` for instant reload
- **Thumbnail Caching**: Pre-generates JPEG thumbnails for instant cluster browsing (no HEIC conversion on-the-fly)
- **Configurable Thresholds**: Fine-tune label assignment thresholds per category in the GUI
- **Metadata Writing**: Stores labels in XMP sidecar files and/or JSON metadata files
- **Offline Processing**: All processing happens locally — no cloud required

---

## Architecture

```
labeling-vector/
├── ontology/                          # Label definitions and prompt templates
│   ├── labels_v1.json                 # 480 labels across 5 groups
│   └── prompts_v1.json                # Prompt templates for CLIP text encoding
├── src/main/java/com/labelingvector/
│   ├── clip/                          # CLIP model and similarity scoring
│   │   ├── ClipModel.java             # DJL-based CLIP image encoder
│   │   ├── SimilarityScorer.java      # Cosine similarity + top-K selection
│   │   └── TextEmbeddings.java        # Pre-computed text embedding loader
│   ├── model/                         # Data models
│   │   ├── Cluster.java               # Photo cluster with scores/description
│   │   ├── Photo.java                 # Single photo with metadata
│   │   ├── ImageMetadata.java         # Per-photo tags, quality, color stats
│   │   └── LabelHit.java             # Single label match (label + score)
│   ├── service/                       # Core processing services
│   │   ├── LabelingService.java       # CLIP-based photo tagging pipeline
│   │   ├── ClusteringService.java     # Timestamp/GPS clustering
│   │   ├── EventTypeScorer.java       # Category-weighted event type scoring
│   │   ├── ClusterDescriptionService.java  # LLM description generation
│   │   ├── ClusterCacheService.java   # Cluster data persistence (JSON)
│   │   ├── ThumbnailCacheService.java # Thumbnail generation and caching
│   │   ├── MetadataWriterService.java # XMP/JSON metadata export
│   │   └── PostProcessor.java         # Tag rules, synonyms, conflict resolution
│   ├── ui/                            # JavaFX UI components
│   │   ├── MainController.java        # Main application controller
│   │   ├── ClusterListCell.java       # Cluster list item renderer
│   │   └── PhotoTile.java            # Photo thumbnail tile with tags
│   └── util/                          # Utilities
│       ├── ImageUtils.java            # Image loading, HEIC conversion, crops
│       └── ExifUtils.java             # EXIF/GPS metadata extraction
├── src/main/resources/
│   ├── embeddings/                    # Pre-computed text embeddings
│   │   ├── embeddings_v1.bin          # Binary float16 embeddings (480 × 512)
│   │   └── index_v1.json             # Label-to-embedding index
│   └── ontology/                      # Runtime ontology files
│       ├── labels_v1.json             # Label definitions
│       └── tag_rules.json             # Tag derivation rules + synonyms
├── generate_text_embeddings.py        # Offline: generate text embeddings
├── models/                            # CLIP model files (downloaded once)
└── pom.xml                            # Maven build (Java 17, JavaFX 21, DJL 0.27.0)
```

---

## Processing Pipeline

### 1. Photo Loading & Clustering

1. Scan folder for supported images (JPEG, PNG, HEIC/HEIF)
2. Extract EXIF metadata (timestamp, GPS, camera info)
3. Cluster photos by timestamp proximity (configurable gap: default 2 hours)
4. Optional GPS-based splitting (configurable distance: default 5 km)
5. Filter out clusters below minimum size (default 15 photos)

### 2. Per-Photo Tagging (CLIP)

For each photo in a cluster:

1. **Load image** — HEIC files are converted via ImageMagick/ffmpeg/PowerShell BitmapDecoder
2. **Generate global views** — center crop (80%) + fit-resize (224px) for CLIP input
3. **Compute CLIP embedding** — 512-dimensional vector from ViT-B/32
4. **Score against all labels** — cosine similarity between image embedding and 480 pre-computed text embeddings
5. **Select top-K per category** — with configurable thresholds:
   - `top_tags`: top 5, threshold 0.25
   - `scenes`: top 5, threshold 0.24
   - `objects`: top 12 (global) + crop-based detection, threshold 0.27
   - `activities`: top 5, threshold 0.26
   - `properties`: top 8, threshold 0.24
6. **Crop-based object detection** — 12 overlapping crops for fine-grained object localization
7. **Post-processing** — tag rules (derivation), synonym normalization, conflict resolution
8. **Quality & color analysis** — brightness, contrast, blur, sharpness, dominant colors

### 3. Tag Post-Processing

Defined in `tag_rules.json`:

- **Tag derivation rules**: e.g., if scene contains "forest" → add tag "nature"
- **Synonym normalization**: e.g., "sailboat" → "boat", "automobile" → "car"
- **Conflict resolution**: e.g., "indoor" vs "outdoor" — keep the higher-scoring one

### 4. Event Type Scoring

`EventTypeScorer.java` scores each cluster against 27 event types using **category-weighted normalized tag analysis**.

#### Tag Weight Normalization

For each tag detected across the cluster:

```
raw_weight = (number of photos containing the tag) / (total photos in cluster)
```

This gives a value between 0.0 and 1.0 representing the tag's prevalence.

#### Category Multipliers

Each tag category has a different multiplier reflecting its importance for event classification:

| Category | Multiplier | Rationale |
|---|---|---|
| **Activities** | 3.0× | Primary signal — "what am I doing?" |
| **Top Tags** | 2.0× | High-level intent (nature, culture, food, etc.) |
| **Scenes** | 1.5× | Location context |
| **Objects** (< 60% prevalence) | 0.3× | Low-prevalence objects are noise |
| **Objects** (≥ 60% prevalence) | 2.0× | Dominant objects are strong signals |
| **Properties** | 0.0× | Excluded entirely (indoor/outdoor, day/night add no event signal) |

#### Weighted Tag Calculation

```
weighted_value = raw_weight × category_multiplier
```

If a tag appears in multiple categories (e.g., "food" as both a top_tag and an object), only the **highest weighted value** is kept (deduplication via `Math::max`).

#### Object Dominance Threshold

Objects are treated differently based on prevalence:
- **Below 60%**: multiplied by 0.3× (mostly noise — random objects in background)
- **At or above 60%**: multiplied by 2.0× (dominant objects that define the cluster)

#### Meal-Context Business Rule

Meal activities (`having dinner`, `having lunch`, `having breakfast`) are **zeroed out** unless at least one food-context tag is present in the cluster. Food-context tags include: `restaurant`, `cafe`, `bar`, `food`, `cooking`, `eating`, `drinking`, `dining`, `pizza`, `sushi`, etc.

This prevents clusters of, e.g., sunset photos from being labeled "Dinner & Dining Out" just because CLIP detected a vague "having dinner" activity.

#### Event Type Scoring Formula

Each event type has a set of **indicator tags** with **importance weights** (1.0–3.0):

```
event_score = Σ (weighted_tag_value × indicator_importance)
```

The cluster title is **always** the #1 scored event type — no LLM override.

#### 27 Event Types

| # | Event Type | Key Indicators |
|---|---|---|
| 1 | Wedding/Engagement | wedding ceremony, bride, groom, bouquet |
| 2 | Anniversary/Birthdays | birthday cake, balloon, gift, celebrating |
| 3 | Graduations | graduation cap, diploma, campus |
| 4 | Baby Showers/Gender Reveal | baby shower, gender reveal, balloon |
| 5 | Family Moments | baby, child, family gathering, playground |
| 6 | Parties | dancing, nightclub, bar, cocktail |
| 7 | Dinner & Dining Out | restaurant, eating, dining out, barbecue |
| 8 | Baby Album | baby, nursery, stroller |
| 9 | School Events | school, classroom, campus |
| 10 | City Tours | sightseeing, city street, downtown, landmark |
| 11 | Nature/Hiking | hiking, trail, forest, mountain |
| 12 | Beach & Seaside Trip | beach, ocean, sand, swimming |
| 13 | Mountain & Ski Trips | skiing, snowboarding, ski resort |
| 14 | Adventure & Exploration | exploring, canyon, cliff, waterfall |
| 15 | Camping & Picnic | camping, picnic, tent, campfire |
| 16 | Bicycle Tour | cycling, bicycle, riding a bike |
| 17 | Shopping Trip | shopping, mall, store, market |
| 18 | Cultural Exploration | museum, monument, cathedral, art gallery |
| 19 | Cruise & Boat Trips | boat, ship, cruise ship, harbor |
| 20 | Music Concerts/Festivals | concert, stage, musical instrument |
| 21 | Theater/Shows | theater, opera house, performance |
| 22 | Carnival | carnival, parade, masquerade, costume |
| 23 | Fashion Shows & Exhibitions | fashion show, runway, exhibition |
| 24 | Sports | stadium, playing soccer, gym, running |
| 25 | Gaming/Esports | gaming, video game, controller |
| 26 | Workshops/Classes | workshop, classroom, whiteboard |
| 27 | Car Events/Motorsport | car show, motorsport, race track |
| 28 | Work Events/Conferences | conference room, presenting, meeting |
| 29 | Home/Renovations | home interior, renovating, tools, furniture |

### 5. LLM Description Generation

`ClusterDescriptionService.java` generates a concise album description using a local Ollama LLM.

#### Title Selection

The cluster title is **always** the #1 scored event type. The LLM does **not** choose or override the title.

#### Prompt Construction

The LLM receives a structured prompt containing:
- **Cluster context**: photo count, date range
- **Event type**: the assigned title + top 2 runner-up event types with scores
- **Dominant activities**: all activities above 15% prevalence
- **Dominant top-level tags**: all tags above 20% prevalence
- **Dominant objects**: only objects appearing in ≥60% of photos
- **Scene context**: top scenes above 20% prevalence
- **Properties are excluded** — not shown to the LLM at all

#### LLM Configuration

| Parameter | Value |
|---|---|
| Model | `phi3:latest` (local Ollama) |
| API URL | `http://localhost:11434/api/generate` |
| Temperature | 0.3 (low creativity, factual) |
| `num_predict` | 100 tokens max |
| Timeout | 60 seconds |
| Output format | `DESCRIPTION: <20-word-max description>` |

### 6. Cluster Persistence & Thumbnail Caching

After processing, all data is saved to `.labeling-cache/` inside the photo folder:

```
<photo-folder>/
├── .labeling-cache/
│   ├── clusters.json          # All cluster data (structure, scores, descriptions, per-photo metadata)
│   └── thumbnails/            # Pre-generated 200px JPEG thumbnails
│       ├── 20240409_122927.jpg
│       ├── 20240409_122933.jpg
│       └── ...
```

#### clusters.json Structure

```json
{
  "version": "v2",
  "folderPath": "/path/to/photos",
  "createdAt": "2026-02-18T21:00:00",
  "clusterCount": 50,
  "totalPhotos": 1200,
  "clusterSettings": { "timeGapHours": 2, "geoDistanceKm": 5, "minPhotos": 15 },
  "clusters": [
    {
      "id": 1,
      "label": "City Tours",
      "description": "Walking through historic streets and visiting landmarks in the old town.",
      "startTime": "2024-04-09T12:29:27",
      "endTime": "2024-04-09T13:51:43",
      "eventTypeScores": { "City Tours": 4.52, "Cultural Exploration": 3.1 },
      "normalizedTagWeights": { "city": 0.85, "sightseeing": 0.6 },
      "photos": [
        {
          "fileName": "20240409_122927.heic",
          "relativePath": "20240409_122927.heic",
          "timestamp": "2024-04-09T12:29:27",
          "latitude": 52.37, "longitude": 4.89,
          "thumbnailFile": "20240409_122927.jpg",
          "metadata": {
            "topTags": [{"label": "city", "group": "top_tags", "score": 0.35}],
            "scenes": [...], "objects": [...], "activities": [...], "properties": [...]
          }
        }
      ]
    }
  ]
}
```

#### Reload Flow

1. User selects a folder
2. If `.labeling-cache/clusters.json` exists → prompt: "Load Cache" or "Reprocess"
3. **Load Cache**: instantly reconstructs all clusters with tags, scores, descriptions — no CLIP model needed
4. **Reprocess**: normal pipeline (CLIP + LLM)
5. Thumbnails load from `.labeling-cache/thumbnails/` (instant JPEG read vs slow HEIC conversion)

---

## Ontology

### labels_v1.json

Defines 480 labels across 5 groups:

| Group | Count | Examples |
|---|---|---|
| `top_tags` | ~17 | nature, culture, city, sports, food, celebration, people, adventure, dining |
| `scenes` | ~128 | street, park, beach, restaurant, museum, forest, mountain, stadium |
| `objects` | ~195 | person, car, dog, building, bicycle, camera, food items |
| `activities` | ~84 | walking, eating, celebrating, hiking, cycling, dining out, exploring |
| `properties` | ~56 | indoor, outdoor, daytime, nighttime, portrait, landscape, colorful |

### tag_rules.json

Defines post-processing rules:

- **Derivation rules**: scene/object evidence → derived top tags
  - e.g., `forest` scene → add `nature` tag
  - e.g., `restaurant` scene + `eating` activity → add `food` tag
- **Synonym normalization**: canonical form mapping
  - e.g., `sailboat` → `boat`, `automobile` → `car`
- **Conflict resolution**: mutually exclusive tag groups
  - e.g., `indoor` vs `outdoor` — keep higher score

### prompts_v1.json

Prompt templates for CLIP text encoding (prompt ensembling):
- Multiple phrasings per label for robust similarity scoring
- e.g., for "beach": `["a photo of a beach", "a picture taken at the beach", "a beach scene"]`

---

## Usage

### First Run (Full Processing)

1. Launch the application: `mvn javafx:run`
2. Select a folder containing photos
3. Photos are automatically clustered by timestamp
4. Adjust thresholds and cluster settings (optional)
5. Click **"Run Sequence"** to process all clusters
6. Each cluster gets: per-photo tags → event type scoring → LLM description
7. After completion, all data is saved to `.labeling-cache/`

### Subsequent Runs (Instant Reload)

1. Select the same folder
2. Click **"Load Cache"** when prompted
3. All clusters load instantly with tags, scores, and descriptions
4. Thumbnails load from cache (no HEIC conversion)
5. Click on any cluster to browse photos with their tags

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

After modifying `labels_v1.json` or `prompts_v1.json`:

```bash
python generate_text_embeddings.py
```

This generates `embeddings_v1.bin` (float16) and `index_v1.json` in `src/main/resources/embeddings/`.

---

## Configuration

### Cluster Settings (GUI)

| Setting | Default | Description |
|---|---|---|
| Time gap | 2 hours | Max time between photos in same cluster |
| Geo distance | 5 km | Max GPS distance for cluster splitting |
| Min photos | 15 | Minimum photos per cluster |

### Label Thresholds (GUI)

| Category | Default | Description |
|---|---|---|
| Top tags | 0.25 | Minimum cosine similarity for top-level tags |
| Scenes | 0.24 | Minimum cosine similarity for scene labels |
| Objects | 0.27 | Minimum cosine similarity for object labels |
| Activities | 0.26 | Minimum cosine similarity for activity labels |
| Properties | 0.24 | Minimum cosine similarity for property labels |

---

## Version History

### v2 (current) — `stable-v2-cluster-labeling`

- Rewritten `EventTypeScorer` with category multipliers and object dominance
- 27 event types (added Dinner & Dining Out, Bicycle Tour, Camping & Picnic, Shopping Trip, Adventure & Exploration; removed International Travel, Weekend Getaways)
- Cluster title always = #1 scored event type (no LLM override)
- LLM generates description only, using top-3 scores + dominant tags
- Properties excluded from scoring and LLM prompt
- Meal-context business rule
- Tag deduplication across categories
- Cluster persistence (`.labeling-cache/clusters.json`)
- Thumbnail caching (`.labeling-cache/thumbnails/`)
- Cache-first loading with instant reload
- Updated ontology: removed `travel` from nature/culture/city rules, added `sailboat→boat` synonym
- 129 tests passing

### v1

- Initial CLIP-based labeling pipeline
- Basic event type scoring
- LLM-based title + description selection
