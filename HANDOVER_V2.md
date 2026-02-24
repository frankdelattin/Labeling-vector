# Labeling-vector v2 — Full Developer Handover

**Branch**: `v2` (based on `stable-v1` / tag `v1-working`)
**Date**: February 21, 2026
**Status**: **Working** — all business rules implemented and tested

---

## 1. Project Overview

Labeling-vector is a **JavaFX desktop application** that automatically labels personal photo albums using **CLIP** (Contrastive Language-Image Pre-training). It groups photos into time/location clusters, analyzes each photo with AI, scores clusters against 33 predefined event types, and generates descriptive album titles.

### Tech Stack

| Component | Version | Purpose |
|---|---|---|
| Java | 17 (JDK 17.0.15) | Runtime |
| JavaFX | 21 | Desktop UI framework |
| Maven | 3.9.6 | Build system |
| DJL (Deep Java Library) | 0.27.0 | CLIP model inference (PyTorch backend) |
| PyTorch Native (CUDA) | via DJL | GPU-accelerated image vectorization |
| Gson | 2.10.1 | JSON serialization |
| metadata-extractor | 2.19.0 | EXIF reading |
| SLF4J + Logback | 1.7.x | Logging |

### Build & Run

```bash
# Compile
mvn compile

# Run the application
mvn javafx:run

# The CLIP model file must be at: models/clip/clip-vision.pt
```

---

## 2. Architecture & File Map

### Package Structure

```
src/main/java/com/labelingvector/
├── App.java                          # JavaFX Application entry point
├── clip/
│   ├── ClipModel.java                # Loads clip-vision.pt, generates 512-dim image embeddings
│   ├── SimilarityScorer.java         # Cosine similarity between image and text embeddings
│   └── TextEmbeddings.java           # Loads pre-computed text embeddings from resources
├── dropbox/
│   ├── DropboxAuthService.java       # OAuth2 PKCE auth, token persistence
│   ├── DropboxApiClient.java         # Dropbox API v2 HTTP client
│   ├── DropboxDatabase.java          # SQLite DB for item tracking
│   ├── DropboxSyncService.java       # Discovery → thumbnails → embeddings
│   └── DropboxPipelineAdapter.java   # Bridges Dropbox items to ClusteringService
├── model/
│   ├── Cluster.java                  # Group of photos with scores, title, time range
│   ├── ImageMetadata.java            # Per-photo tag results (5 categories + quality/color/debug)
│   ├── LabelHit.java                 # Single tag: label + group + score + evidence
│   └── Photo.java                    # File path, timestamp, GPS, camera info, metadata
├── service/
│   ├── ClusterCacheService.java      # JSON cache persistence (.labeling-cache/clusters.json)
│   ├── ClusterDescriptionService.java # ★ TITLE GENERATION — scoring + business rules + geocoding
│   ├── ClusteringService.java        # Groups photos by timestamp (2h gap) and GPS (5km)
│   ├── EventTypeScorer.java          # ★ 31 event types with indicator tags, weights, cross-suppression
│   ├── LabelingService.java          # CLIP inference pipeline: vectorize → score → tag each photo
│   ├── MetadataWriterService.java    # Writes XMP sidecar and JSON metadata files
│   ├── PostProcessor.java            # Tag cleanup: synonyms, conflicts, derivation rules
│   ├── ReverseGeocodingService.java  # ★ NEW in v2: Nominatim reverse geocoding for city names
│   └── ThumbnailCacheService.java    # Generates and caches photo thumbnails
├── ui/
│   ├── ClusterListCell.java          # ListView cell renderer for clusters
│   ├── MainController.java           # Main UI controller — sequence orchestration
│   └── PhotoTile.java                # Individual photo tile in the detail view
└── util/
    ├── ExifUtils.java                # EXIF reader (timestamp, GPS, camera info)
    └── ImageUtils.java               # Image resizing, cropping, preprocessing
```

### Resource Files

```
src/main/resources/
├── css/                              # JavaFX stylesheets
├── embeddings/                       # Pre-computed text embeddings for all label groups
├── fxml/                             # JavaFX FXML layout files
├── ontology/                         # Tag ontology definitions
├── logback.xml                       # Logging configuration
└── title_combinations.tsv            # ★ NEW in v2: 4,960 combined title lookup entries
```

### External Model

```
models/clip/clip-vision.pt            # TorchScript CLIP ViT model (~350MB, not in repo)
```

---

## 3. Processing Pipeline (End-to-End)

```
1. User selects photo folder
         ↓
2. EXIF metadata read (timestamp, GPS, camera)
         ↓
3. Photos clustered by time (2h gap) + GPS (5km)
         ↓
4. Each photo → CLIP → 512-dim vector
         ↓
5. Vector scored against text embeddings (5 categories)
         ↓
6. Tags extracted per photo (top_tags, scenes, objects, activities, properties)
         ↓
7. Post-processing: synonyms merged, conflicts resolved
         ↓
8. Tag counts aggregated across cluster
         ↓
9. Counts normalized (÷ total photos) × category multiplier
         ↓
10. 33 event types scored (tag weights × indicator importance)
         ↓
11. Cross-suppression, horse, nature dominance rules applied
         ↓
12. Title set built: top scorer + within-10% + above-9.9 + selfie rule
         ↓
13. ★ v2: Joined title lookup (2-3 title combos → single descriptive name)
         ↓
14. ★ v2: "food"/"Food" replaced with Breakfast/Lunch/Dinner (based on photo timestamp)
         ↓
15. ★ v2: City name appended from GPS reverse geocoding (for relevant event types)
         ↓
16. Final title set on cluster → cached to disk
```

---

## 4. v2 Changes (This Branch)

All changes are **uncommitted** on the `v2` branch. Modified/new files:

### 4.1 Combined Title Lookup (Business Rule 1)

**File**: `ClusterDescriptionService.java` (lines 184–262)
**Resource**: `src/main/resources/title_combinations.tsv`

When the scoring produces 2 or 3 event types in the title set, the system looks up a predefined combined title from a TSV lookup table. The lookup is **order-independent** (sorted alphabetically, joined with `|` as key).

- **465 two-title combinations** (e.g., "Beach" + "Selfies" → "Beach Selfies")
- **4,495 three-title combinations** (e.g., "Beach" + "Family time" + "Selfies" → "Family Beach Selfies")
- If no match found, titles are joined with " / " as before
- For 4+ titles, no lookup is attempted (joined with " / ")

**Source Excel files** (in project root, not tracked in git):
- `album_title_combinations_2_and_3.xlsx` — original
- `album_title_combinations_v2.xlsx` — second version
- `album_title_combinations_short_style.xlsx` — **current/active** (shorter, punchier names)

**How to update the TSV**: Open the Excel in Excel, then run the PowerShell conversion script (uses COM automation):
```powershell
$excel = New-Object -ComObject Excel.Application
$excel.Visible = $false
$wb = $excel.Workbooks.Open('C:\...\new_file.xlsx')
$ws = $wb.Sheets.Item(1)
$rows = $ws.UsedRange.Rows.Count
$sb = New-Object System.Text.StringBuilder
for($r=2; $r -le $rows; $r++) {
    $c1 = $ws.Cells.Item($r,1).Text.Trim()
    $c2 = $ws.Cells.Item($r,2).Text.Trim()
    $c3 = $ws.Cells.Item($r,3).Text.Trim()
    $c4 = $ws.Cells.Item($r,4).Text.Trim()
    [void]$sb.AppendLine("$c1`t$c2`t$c3`t$c4")
}
[System.IO.File]::WriteAllText('src\main\resources\title_combinations.tsv', $sb.ToString())
$wb.Close($false); $excel.Quit()
```

### 4.2 Meal-Time Food Replacement (Business Rule 2)

**File**: `ClusterDescriptionService.java` (lines 114–121, 153–182)

After the joined title is resolved, the system checks if the resulting title contains the word "food" or "Food". If so, it finds the first photo in the cluster that has food-related tags and checks its timestamp:

| Time Window | Replacement |
|---|---|
| 05:00 – 10:59 | Breakfast |
| 11:00 – 14:59 | Lunch |
| 15:00 – 04:59 | Dinner |

**Both cases replaced with capitalized word**: "Food" → "Dinner", "food" → "Dinner" (always capitalized). Fallback is "Dinner" if no food-tagged photo is found.

**Food detection tags** (line 154): food, eating, cooking, dining, dining out, restaurant, cafe, bar, bakery, kitchen, dining room, having dinner, having lunch, having breakfast, barbecue, pizza, sushi, burger, sandwich, pasta, salad, steak, plate, bowl, menu.

### 4.3 City Name from Geolocation (Business Rule 3)

**File**: `ReverseGeocodingService.java` (NEW file)
**Integration**: `ClusterDescriptionService.java` (lines 122–138)

After the title is finalized (joined + food replaced), the system looks up the city from the cluster's GPS coordinates using **OpenStreetMap Nominatim** reverse geocoding API and appends " in [City]" to the title.

**Key design decisions**:
- **English-only city names**: Both `accept-language=en` URL parameter AND `Accept-Language: en` HTTP header are set on every Nominatim request. This ensures city names are always returned in English (e.g., "Hanoi" not "Hà Nội", "Brussels" not "Bruxelles", "Chisinau" not "Chișinău").
- **Only city/town level**: `extractCityName()` only accepts Nominatim's `city` or `town` address fields. Villages, municipalities, and counties are skipped to avoid overly specific location names.
- **Only first GPS photo**: `getCityForCluster()` uses the first photo with GPS data, not all of them.
- **Caching**: Results are cached per ~1km grid (coordinates rounded to 2 decimal places). Negative results (no city found) are also cached with a sentinel value.
- **Rate limiting**: 1.1-second delay between Nominatim API calls (their policy is max 1 req/sec).
- **Locale fix**: All `String.format()` calls use `Locale.US` to ensure decimal dots (not commas) in URL parameters. This was a critical bug on European locale systems.
- **Skip list**: City is NOT appended for event types where location is irrelevant:
  - `Selfies`, `Documents`, `Gaming`
  - The check is: if ALL titles in the set are in the skip list, skip city. If any title is location-relevant, append city.

**Example output**: "Beach and Adventure in Barcelona", "Dinner and Culture in Hanoi", "Concert and Theater in Brussels"

### 4.4 Bridge Cross-Suppression (Scoring Rule)

**File**: `EventTypeScorer.java`

Bridges were being misclassified as boat trips because bridge photos often contain water, waterfront, and pier-like visual elements. A new cross-suppression rule was added:

- **Bridge tags** tracked per photo: `"bridge"`
- **Threshold**: ≥25% of photos in the cluster contain bridge tags
- **Effect**: Boat Trips score is reduced by **70%** (much heavier than the standard 30% cross-suppression)
- **Rationale**: A bridge is definitively NOT a boat. The heavy suppression factor (0.70) ensures that bridge-dominant clusters will almost never be titled "Boat Trips"

**Constants**:
- `BRIDGE_TAGS = Set.of("bridge")`
- `BRIDGE_BOAT_SUPPRESSION_FACTOR = 0.70`

### 4.5 Horse Riding Event Type and Cross-Suppression (Scoring Rule)

**File**: `EventTypeScorer.java`

A new event type "Horse Riding" (#32) was added with indicator tags: horseback riding, horse, pony, saddle, riding helmet, stable, paddock, riding arena, animals, nature, outdoor, countryside.

A cross-suppression rule prevents horse riding clusters from being misclassified as Motorsport (both share tags like "helmet", "race event"):

- **Horse tags** tracked per photo: `horse, pony, horseback riding, saddle, riding helmet, stable, paddock, riding arena`
- **Threshold**: ≥30% of photos in the cluster contain horse tags
- **Effect**: Motorsport score is reduced by **70%**

**Constants**:
- `HORSE_TAGS = Set.of("horse", "pony", "horseback riding", "saddle", "riding helmet", "stable", "paddock", "riding arena")`
- `HORSE_MOTORSPORT_SUPPRESSION_FACTOR = 0.70`
- `HORSE_SUPPRESSION_THRESHOLD = 0.30`

### 4.5b Nature's Beauty Event Type and Dominance Rule (Scoring Rule)

**File**: `EventTypeScorer.java`

A new event type "Nature's Beauty" (#33) was added with indicator tags: flower, insect, butterfly, mushroom, bird, plant, snail, frog, lizard, duck, swan, close-up, macro, nature, botanical garden, garden, natural setting, animals.

A **tag dominance rule** detects macro/close-up nature photography albums that wouldn't score high on generic Nature/Hiking indicators:

- For each photo, the system computes the **concentration** of nature-subject tags in the `objects` + `top_tags` categories
- Nature subject tags: `flower, insect, butterfly, bird, mushroom, plant, snail, frog, lizard, duck, swan, tree, grass`
- If ≥50% of the combined objects+top_tags similarity score weight comes from nature subjects, that photo is "nature-dominated"
- If ≥40% of all photos in the cluster are nature-dominated → Nature's Beauty score is boosted above the current top score

**Constants**:
- `NATURE_SUBJECT_TAGS = Set.of("flower", "insect", "butterfly", "bird", "mushroom", "plant", "wildlife", "snail", "frog", "lizard", "duck", "swan", "tree", "grass")`
- `NATURE_DOMINANCE_CONCENTRATION = 0.50`
- `NATURE_DOMINANCE_PHOTO_THRESHOLD = 0.40`

### 4.5c Wedding Dress Prominence Rule (Scoring Rule)

**File**: `EventTypeScorer.java`

Wedding events were being falsely detected in clusters with formal events, banquet halls, or reception-like settings where no actual wedding dress was visible. A new prominence-based cap was added:

- **Wedding dress tags** tracked per photo: `"wedding dress"`
- **Prominence threshold**: ≥10% of photos must contain wedding dress tags
- **Effect**: If wedding dress ratio is below 10%, Wedding score is **capped at 5.0** (regardless of how high it would otherwise score)
- **Rationale**: A single spurious wedding dress detection in a large cluster (e.g., 1 out of 50 photos = 2%) should not cause the entire cluster to be titled "Wedding". Real weddings will have wedding dresses visible in many photos.

**Constants**:
- `WEDDING_DRESS_TAGS = Set.of("wedding dress")`
- `WEDDING_DRESS_PROMINENCE_THRESHOLD = 0.10` (10%)
- `WEDDING_CAP_WITHOUT_DRESS = 5.0`

### 4.6 Meal Word Capitalization Fix

**File**: `ClusterDescriptionService.java`

Previously, the food→meal replacement preserved case: "Food" → "Dinner" but "food" → "dinner". This was changed so that **both** "Food" and "food" are replaced with the **capitalized** meal word ("Breakfast", "Lunch", or "Dinner"). This ensures consistent capitalization in album titles.

### 4.7 Title Combination TSV Fixes

**File**: `src/main/resources/title_combinations.tsv`

Two title combinations were corrected:
- **"Adventure and Boat"** → **"Adventure on Boat"** ("on" is more natural than "and" for boat trips)
- **"Hike and Adventure"** → **"Hike Adventure"** (shorter, punchier)

All 3-title combinations containing "Adventure Boat" in the output were also updated to "Adventure on Boat" (25 entries affected).

### 4.8 Resizable Left Pane (UI)

**File**: `src/main/resources/fxml/main.fxml`

The left cluster list pane was previously fixed at 300px width. It is now inside a `SplitPane` that allows the user to drag and resize the left pane. Labels inside the cluster list cell adapt to the pane width.

### 4.9 Event Scores in Cluster List (UI)

**File**: `src/main/java/com/labelingvector/ui/ClusterListCell.java`

The cluster list cell now displays the **top 5 event type scores** below the title and timing information. This provides immediate visibility into why a cluster was titled the way it was.

### 4.10 LLM Description Disabled

The Ollama LLM description generation (`phi3:latest`) is **disabled** in v2 (was already disabled in late v1). The code is kept intact for future use. The `callOllama()`, `buildPrompt()`, and `parseDescription()` methods still exist but are not called. `cluster.setDescription(null)` is set explicitly.

### 4.11 LLM Description Hidden from UI

The `ClusterListCell.java` and `MainController.java` were modified to not display the LLM-generated description in the cluster list or detail view.

---

## 5. Key Constants and Thresholds

### Event Type Scoring (`EventTypeScorer.java`)

| Parameter | Value |
|---|---|
| Number of event types | 33 |
| Category multiplier: activities | 3.0× |
| Category multiplier: top_tags | 2.0× |
| Category multiplier: scenes | 1.5× |
| Category multiplier: objects (normal) | 0.3× |
| Category multiplier: objects (≥60% dominant) | 2.0× |
| Category multiplier: properties | 0.0× (excluded) |
| Object dominance threshold | 60% |
| Cross-suppression factor (bicycle/camping) | 0.30 (30% reduction) |
| Bridge→Boat suppression factor | 0.70 (70% reduction) |
| Horse→Motorsport suppression factor | 0.70 (70% reduction) |
| Horse suppression threshold | 0.30 (30% of photos) |
| Cross-suppression threshold | 0.25 (25% of photos) |
| Wedding dress prominence threshold | 0.10 (10% of photos) |
| Wedding cap without dress | 5.0 |
| Nature dominance concentration | 0.50 (50% of objects+top_tags weight) |
| Nature dominance photo threshold | 0.40 (40% of photos) |
| Document dominance threshold | 70% |
| Home interior dominance threshold | 65% |

### Title Selection (`ClusterDescriptionService.java`)

| Parameter | Value |
|---|---|
| Within-top threshold | 90% of top score (10% margin) |
| Absolute inclusion threshold | 9.9 |
| Selfie ratio threshold | 60% |

### Clustering (`ClusteringService.java`)

| Parameter | Value |
|---|---|
| Time gap for new cluster | 2 hours |
| GPS distance for new cluster | 5 km |
| Minimum cluster size | 15 photos |

### CLIP Thresholds (`LabelingService.java`)

| Category | Top-K | Min Score |
|---|---|---|
| Top tags | 5 | 0.25 |
| Scenes | 5 | 0.24 |
| Objects | 12 | 0.27 |
| Activities | 5 | 0.26 |
| Properties | 8 | 0.24 |

### Meal Time Windows

| Meal | Hours |
|---|---|
| Breakfast | 05:00 – 10:59 |
| Lunch | 11:00 – 14:59 |
| Dinner | 15:00 – 04:59 |

---

## 6. Caching System

### Location: `<photo_folder>/.labeling-cache/`

| File | Purpose |
|---|---|
| `clusters.json` | Full cluster data: photos, tags, scores, titles, GPS, timestamps |
| `thumbnails/` | JPEG thumbnails for UI display |

### Cache Behavior
- Cache version: `v2` (hardcoded in `ClusterCacheService.java`)
- On sequence run: clusters are saved incrementally (after each cluster) and fully at the end
- On folder load: if cache exists, clusters are loaded from cache with labels cleared for rescoring
- GPS coordinates ARE stored in cache (latitude/longitude per photo)
- All tag metadata (topTags, scenes, objects, activities, properties) is cached per photo
- To force full re-processing: delete the `.labeling-cache` directory

---

## 7. Known Issues and Gotchas

### 7.1 Nominatim Rate Limiting
The free Nominatim API allows max 1 request per second. The current implementation adds a 1.1s delay per unique geocode call. For 50 clusters with unique locations, this adds ~55 seconds to the sequence. Consider:
- Batch geocoding at the end instead of per-cluster
- Using a local Nominatim instance for production
- Caching geocode results to a persistent file (currently in-memory only, lost on restart)

### 7.2 Locale-Sensitive Formatting
European locales use commas as decimal separators. All `String.format()` calls that produce URL parameters or numeric strings for APIs **must** use `Locale.US`. This was a critical bug that caused all Nominatim calls to return HTTP 400.

### 7.3 Cache Invalidation
When business rules change (new title combinations, new event types), old cached titles become stale. The current approach clears labels on cache load and re-runs scoring, but the CLIP tags are reused from cache. If tag extraction logic changes, the cache must be manually deleted.

### 7.4 LLM Code Still Present
The Ollama integration code (`callOllama`, `buildPrompt`, `parseDescription`) is still in `ClusterDescriptionService.java`. It's disabled but not removed. The LLM (phi3:latest) was found to "dream" — inventing narratives not supported by tags. If re-enabled, the prompt and model choice need improvement.

### 7.5 Diagnostic Logging
`ClusterDescriptionService.java` currently has INFO-level diagnostic logging for geocoding (GPS count, skipCity flag, geocoding results). These should be reduced to DEBUG level before production release.

---

## 8. Pending / Next Steps

### 8.1 Completed (This Session)
- [x] **Test geocoding** with Aure dataset — working, city names now in English
- [x] **Bridge cross-suppression** — prevents boat misclassification for bridge clusters
- [x] **Wedding dress prominence** — prevents false wedding detection
- [x] **Meal word capitalization** — Breakfast/Lunch/Dinner always capitalized
- [x] **TSV title fixes** — "Adventure on Boat", "Hike Adventure"
- [x] **English city names** — accept-language=en on all Nominatim requests
- [x] **Resizable left pane** — SplitPane UI improvement
- [x] **Event scores in cluster list** — top 5 scores visible per cluster
- [x] **Commit all v2 changes** to the `v2-working` branch

### 8.2 Short-Term Improvements
- [ ] **Persist geocode cache** to disk (e.g., a simple JSON file in `.labeling-cache/`) so city lookups survive app restarts
- [ ] **Handle 4+ title combinations** — currently joined with " / ", could benefit from a lookup or summarization strategy
- [ ] **Improve city granularity control** — some users may want district/neighborhood level, others only country. Make configurable.
- [ ] **Add "in [Country]" fallback** when no city/town is found but GPS exists
- [ ] **Re-enable and improve LLM descriptions** with a better model and stricter prompt engineering
- [ ] **Reduce diagnostic logging** from INFO to DEBUG for production release

### 8.3 Medium-Term
- [ ] **Offline geocoding** — bundle a lightweight city database (e.g., GeoNames cities15000.txt, ~24MB) to avoid API dependency
- [ ] **User-editable titles** — allow manual override of generated titles in the UI
- [ ] **Export functionality** — export album structure with titles to a folder hierarchy or metadata format
- [ ] **Batch processing** — process multiple photo folders in sequence
- [ ] **New event types** — the 31 event types can be extended; each needs indicator tags with importance values in `EventTypeScorer.java`

### 8.4 Packaging / Distribution
A separate project copy exists at `C:\Users\frank\CascadeProjects\Labeling-vector-installer\` with `jpackage` configuration for creating a portable Windows app-image (bundled JRE + CPU-only PyTorch). Key differences from the dev project:
- Uses `maven-shade-plugin` for fat JAR
- CPU-only PyTorch native (~200MB vs 2.2GB CUDA)
- `ClipModel.java` resolves model path relative to JAR location
- Non-modular (no `module-info.java`)
- Has a `Launcher.java` entry point for `jpackage`

---

## 9. Git State

```
Branch: v2-working
Base: v2 (from stable-v1 / tag: v1-working)
Previous commit: 9e574f1 "v3: 31 event types, multi-name titles, selfie rule, comprehensive documentation"

All changes committed and pushed to v2-working branch.

Modified files:
  - src/main/java/com/labelingvector/service/ClusterDescriptionService.java
  - src/main/java/com/labelingvector/service/EventTypeScorer.java
  - src/main/java/com/labelingvector/ui/ClusterListCell.java
  - src/main/java/com/labelingvector/ui/MainController.java
  - src/main/resources/fxml/main.fxml

New files:
  - src/main/java/com/labelingvector/service/ReverseGeocodingService.java
  - src/main/resources/title_combinations.tsv
  - HOW_LABELING_WORKS.md
  - HANDOVER_V2.md

Excel source files (not tracked in git):
  - album_title_combinations_2_and_3.xlsx
  - album_title_combinations_v2.xlsx
  - album_title_combinations_short_style.xlsx
```

---

## 10. Order of Operations in Title Generation

This is the critical sequence in `ClusterDescriptionService.describeCluster()`:

```
1. Compute normalized tag weights (EventTypeScorer.computeNormalizedWeights)
2. Score all 31 event types (EventTypeScorer.scoreEventTypes)
3. Get top 5 event scores (EventTypeScorer.topEventTypes)
4. Build titleSet:
   a. Add all event types within 10% of top score
   b. Add all event types scoring above 9.9
   c. Add "Selfies" if selfie ratio ≥ 60%
5. ★ resolveJoinedTitle(titleSet)  — TSV lookup for 2-3 title combos
6. ★ Replace "food"/"Food" with Breakfast/Lunch/Dinner  — always capitalized
7. ★ Append " in [City]" from GPS reverse geocoding  — English only, skip for Selfies/Documents/Gaming
8. Set final title on cluster
```

**Critical**: Steps 5-6-7 MUST execute in this exact order. The joined title lookup uses event type names (which include "Sharing food"), so the food→meal replacement must happen AFTER the lookup. The city append happens last because it's purely additive.

---

## 11. Quick Reference: Key Methods

| Method | File | Purpose |
|---|---|---|
| `describeCluster()` | ClusterDescriptionService | Main title generation orchestrator |
| `resolveJoinedTitle()` | ClusterDescriptionService | TSV-based 2-3 title combination lookup |
| `resolveMealWord()` | ClusterDescriptionService | Find food photo → determine Breakfast/Lunch/Dinner |
| `isSkipCityTitle()` | ClusterDescriptionService | Check if all titles are in the no-city skip list |
| `loadTitleCombinations()` | ClusterDescriptionService | Static initializer: parse TSV into JOINED_TITLES_2/3 maps |
| `makeKey()` | ClusterDescriptionService | Order-independent key: sort + join with "|" |
| `getCityForCluster()` | ReverseGeocodingService | First GPS photo → Nominatim → city name |
| `reverseGeocode()` | ReverseGeocodingService | HTTP call to Nominatim with caching + rate limit |
| `extractCityName()` | ReverseGeocodingService | Parse Nominatim JSON: only accept "city" or "town" |
| `computeNormalizedWeights()` | EventTypeScorer | Tag counting + normalization + category weighting |
| `scoreEventTypes()` | EventTypeScorer | Score 31 event types + cross-suppression + dominance |
| `processCluster()` | LabelingService | CLIP inference for all photos in a cluster |
| `readExif()` | ExifUtils | Extract timestamp, GPS, camera from EXIF |

---

*This document was last updated on February 21, 2026 during the v2-working session.*
