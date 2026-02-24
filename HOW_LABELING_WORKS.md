# How Labeling-vector Works
### From photos to album titles — the complete pipeline

---

## Step 1: Grouping Photos into Clusters

Before any AI analysis happens, photos are grouped into **clusters** (albums). Two photos end up in the same cluster if they were taken **within 2 hours** of each other **and within 5 km**. Photos without GPS data are grouped by time only. A cluster needs at least **15 photos** to be processed.

---

## Step 2: Analyzing Each Photo with AI (CLIP)

Every photo in a cluster is analyzed individually using **CLIP** (Contrastive Language-Image Pre-training), an AI model that understands both images and text.

### How CLIP works (simplified)
CLIP converts images and text descriptions into **vectors** — lists of 512 numbers that represent meaning. If a photo of a beach and the text "beach" are both converted to vectors, those vectors will point in a similar direction. The closer they point, the stronger the match.

### What happens per photo

1. **Two views are created**: an 80% center crop and a fit-to-224px resize. Both are converted to vectors and averaged into one **global embedding**.

2. **13 detail crops** are also generated (quadrants, strips, center patches) to catch smaller objects that might be missed in the full image.

3. The global embedding is compared against **pre-computed text embeddings** for hundreds of possible labels, organized in 5 categories:

| Category | Examples | How many kept | Min. match score |
|---|---|---|---|
| **Top tags** | beach, wedding, hiking, selfie | Best 5 | 0.25 |
| **Scenes** | restaurant, forest, city street | Best 5 | 0.24 |
| **Objects** | bicycle, cake, tent, guitar | Best 12 | 0.27 |
| **Activities** | dancing, cooking, cycling | Best 5 | 0.26 |
| **Properties** | outdoor, night, crowded, colorful | Best 8 | 0.24 |

4. For each label, the AI computes a **cosine similarity score** (0 to 1). Only labels scoring above the threshold are kept, and only the top-K per category survive.

5. **Crop results are merged** with global results for objects — if a crop detects something the global view missed, it gets added. If both detect the same object, the highest score wins.

6. **Post-processing rules** clean up the results: synonyms are merged (e.g., "car" and "automobile" become one), conflicting properties are resolved, and derivation rules add implied tags.

**Result**: each photo now has a set of labeled tags across all 5 categories, each with a confidence score.

---

## Step 3: Counting Tags Across the Cluster

Once every photo is tagged, the system counts how often each tag appears across all photos in the cluster.

**Example** (cluster of 30 photos):
- "beach" found in 25 photos → count = 25
- "swimming" found in 12 photos → count = 12
- "food" found in 4 photos → count = 4

---

## Step 4: Normalizing and Weighting the Counts

Raw counts are turned into **normalized weights** so that clusters of different sizes can be compared fairly.

### The formula
For each tag:
> **weight = (count ÷ total photos) × category multiplier**

### Category multipliers
Not all tag types are equally important for determining what an album is about:

| Category | Multiplier | Why |
|---|---|---|
| **Activities** | **3.0×** | Strongest signal — "what am I doing?" |
| **Top tags** | **2.0×** | High-level intent (wedding, hiking, etc.) |
| **Scenes** | **1.5×** | Where it's happening |
| **Objects** | **0.3×** normally | Objects alone don't define an event |
| **Objects** | **2.0×** if in ≥60% of photos | Dominant objects matter a lot |
| **Properties** | **0.0×** | Excluded entirely from scoring |

### Example
"beach" appears in 25 of 30 photos. It's a **top tag**:
> weight = (25 ÷ 30) × 2.0 = **1.67**

"swimming" appears in 12 of 30 photos. It's an **activity**:
> weight = (12 ÷ 30) × 3.0 = **1.20**

"sunglasses" appears in 20 of 30 photos. It's an **object** (in 67% of photos, so dominant):
> weight = (20 ÷ 30) × 2.0 = **1.33**

If a tag appears in multiple categories, only the highest weight is kept (no double-counting).

### Business rules applied during weighting
- **Meal activities** (having dinner/lunch/breakfast) are zeroed out unless food-related tags (restaurant, food, eating, etc.) are also present somewhere in the cluster.
- **Picnic** is zeroed out unless at least one photo has both food AND outdoor tags together.

---

## Step 5: Scoring Event Types

The system has **33 predefined event types** (like "Beach", "Wedding", "City Tour", "Sharing food", etc.). Each event type has a list of **indicator tags** with **importance values** (hit points).

### How scoring works

For each event type, the system multiplies each indicator's importance by the tag's weight from Step 4, then adds them all up.

> **Event score = Σ (tag weight × indicator importance)**

### Example: scoring "Beach"

The Beach event type has indicators like:
- "beach" (importance 3.0), "ocean" (2.5), "sea" (2.5), "swimming" (1.5), "sand" (2.0), etc.

Using our example weights:
- beach: 1.67 × 3.0 = 5.01
- swimming: 1.20 × 1.5 = 1.80
- sand: (say 0.80) × 2.0 = 1.60
- **Beach total ≈ 8.41**

Meanwhile, "City Tour" might score only 0.3 because almost none of its indicators (city street, sightseeing, downtown...) were detected.

### Cross-suppression rules
Some event types can suppress others when specific evidence is strong:
- **Bicycles** in ≥25% of photos → Nature/Hiking score is reduced by 30% (because it's probably Cycling, not hiking)
- **Camping gear** in ≥25% of photos → Nature/Hiking score is reduced by 30% (it's Camping, not just hiking)
- **Bridges** in ≥25% of photos → Boat Trips score is reduced by 70% (a bridge is not a boat — prevents misclassification of bridge photos as boat trips)
- **Horses** in ≥30% of photos → Motorsport score is reduced by 70% (horses and horse riding gear were being misclassified as motorsport due to shared tags like "race event" and "helmet")

### Wedding dress prominence rule
- **Wedding** score is **capped at 5.0** unless "wedding dress" appears in ≥10% of the cluster's photos
- This prevents false wedding detections: wedding receptions, banquet halls, and formal events can trigger wedding-related tags, but without prominent wedding dress sightings, the cluster should not be titled "Wedding"
- Real weddings with visible wedding dresses are unaffected (score remains uncapped)

### Nature's Beauty dominance rule
- For each photo, the system checks what fraction of the **objects + top_tags** similarity scores come from nature-subject tags (flower, insect, butterfly, bird, mushroom, plant, snail, frog, lizard, duck, swan, tree, grass)
- If ≥50% of the combined objects+top_tags score weight is nature subjects, that photo is "nature-dominated"
- If ≥40% of all photos in the cluster are nature-dominated → **Nature's Beauty** is boosted to the top score
- This catches macro/close-up nature photography albums that wouldn't score high on generic Nature/Hiking indicators

### Dominance override
- **Document tags** in ≥70% of photos → "Documents" is forced to the top score regardless of other scores

---

## Step 6: Choosing the Album Title

The highest-scoring event type becomes the album title. But the system also considers close runners-up:

### Title selection rules

1. **Start with the #1 event type** (highest score)

2. **Add any event type within 10% of the top score**
   - If "Beach" scores 8.41 and "Adventure" scores 7.80, that's within 10% → title becomes **"Beach / Adventure"**
   - If "City Tour" scores 2.1, that's far below → not included

3. **Add any event type scoring above 9.9** (absolute threshold)
   - Even if it's not in the top 5, a score above 9.9 is such a strong signal that it gets included in the title
   - This catches cases where two very different but equally strong themes coexist

4. **Selfie rule**: if **60% or more** of the photos have a "selfie" tag → **"Selfies"** is added to the title
   - Example: a beach trip where most photos are selfies → **"Beach / Selfies"**

### Final title format
Multiple event types are joined with " / ":
> **"Beach / Adventure"** or **"Sharing food / Drinks"** or **"City Tour / Selfies"**

If nothing scores above zero, the title defaults to **"Unknown"**.

---

## Step 7: Joined Title Lookup (Business Rule 1)

When the title set contains 2 or 3 event types, the system looks up a **pre-defined combined title** from a TSV lookup table (`title_combinations.tsv`). The lookup is **order-independent** — event types are sorted alphabetically and joined with `|` as the key.

- **465 two-title combinations** (e.g., "Beach" + "Selfies" → "Beach Selfies")
- **4,495 three-title combinations** (e.g., "Beach" + "Family time" + "Selfies" → "Family Beach Selfies")
- If no match is found, titles are joined with " / " as before
- For 4+ titles, no lookup is attempted (joined with " / ")

### Notable combined titles
| Input event types | Combined title |
|---|---|
| Adventure + Boat Trips | Adventure on Boat |
| Nature/Hiking + Adventure | Hike Adventure |
| Sharing food + Cultural hike | Dinner and Culture |
| Beach + Family time | Family Beach |

---

## Step 8: Meal Word Replacement (Business Rule 2)

After the joined title is resolved, the system checks if the title contains the word "food" or "Food". If so, it replaces it with the appropriate **capitalized** meal word based on the timestamp of the first food-tagged photo in the cluster:

| Time Window | Replacement |
|---|---|
| 05:00 – 10:59 | **Breakfast** |
| 11:00 – 14:59 | **Lunch** |
| 15:00 – 04:59 | **Dinner** |

Both "Food" and "food" are replaced with the **capitalized** meal word (e.g., "Breakfast", not "breakfast"). Fallback is "Dinner" if no food-tagged photo is found.

---

## Step 9: City Name from GPS (Business Rule 3)

After the title is finalized (joined + food replaced), the system appends **" in [City]"** using reverse geocoding from the cluster's GPS coordinates.

### How it works
1. The first photo with GPS data is selected
2. GPS coordinates are sent to the **OpenStreetMap Nominatim** reverse geocoding API
3. The API is called with `accept-language=en` (both as URL parameter and HTTP header) to ensure **English-only city names** (e.g., "Hanoi" not "Hà Nội", "Brussels" not "Bruxelles")
4. Only **city** or **town** level names are accepted — villages, municipalities, and counties are skipped
5. Results are cached per ~1km grid to avoid repeated API calls

### Skip list
City is NOT appended for event types where location is irrelevant:
- **Selfies**, **Documents**, **Gaming**
- If ALL titles in the set are in the skip list, city is skipped. If any title is location-relevant, city is appended.

### Example output
> "Beach and Adventure in Barcelona", "Dinner and Culture in Hanoi", "Concert and Theater in Brussels"

---

## Step 10: Dropbox Cloud Processing (Alternative to Local Folder)

Instead of selecting a local photo folder (Step 1), users can connect their **Dropbox** account and process cloud-stored photos without downloading the full-resolution originals.

### How it works

1. **OAuth2 Authentication**: The app opens a browser for Dropbox authorization. The user pastes the auth code back into the app.

2. **Folder Discovery**: The app recursively lists all image files in the selected Dropbox folder using the Dropbox API v2 (`/files/list_folder`).

3. **Thumbnail Download**: Instead of downloading full-resolution photos (~5 MB each), the app downloads **640×480 JPEG thumbnails** (~28 KB each) using Dropbox's thumbnail API. This reduces a ~52 GB folder to ~270 MB of downloads.

4. **CLIP Embedding**: Each thumbnail is processed through the same CLIP pipeline as local photos, generating a 512-dimensional embedding vector.

5. **Timestamp Handling**:
   - Dropbox provides `client_modified` in **UTC**
   - The app converts this to **local timezone** (Europe/Brussels) before clustering
   - Photos without a valid timestamp are **skipped** (not added to any cluster)

6. **Clustering & Labeling**: The same `ClusteringService` and `LabelingService` from Steps 1-9 are used. The only difference is that the input photos are thumbnails from Dropbox instead of local files.

### Incremental Processing

All processing is **incremental** via a local SQLite database. Each photo progresses through statuses:
- `DISCOVERED` → `THUMB_OK` → `EMBED_OK` → `CLUSTERED`

Re-syncing only processes new or failed items. Thumbnails, embeddings, and metadata are cached locally and reused.

### Storage Efficiency

| | Original Folder | Dropbox Processing |
|---|---|---|
| Data needed | ~52 GB (full photos) | ~275 MB traffic + ~303 MB local cache |
| Reduction | — | **~99.4% less storage** |

---

## Summary: The Complete Flow

```
LOCAL FOLDER                    OR     DROPBOX CLOUD
  Photos on disk                        OAuth2 → folder discovery
  EXIF metadata read                    Thumbnail download (640×480)
         ↓                                       ↓
         └──────────── Photos grouped by time + location ────────────┘
                                    ↓
                  Each photo → CLIP AI → 512-number vector
                                    ↓
                  Vector compared to hundreds of text labels
                                    ↓
                  Tags extracted per photo (5 categories, with thresholds)
                                    ↓
                  Tags counted across all photos in the cluster
                                    ↓
                  Counts normalized (÷ total photos) and weighted (× category multiplier)
                                    ↓
                  33 event types scored (tag weights × indicator importance)
                                    ↓
                  Cross-suppression, wedding dress, horse, nature dominance rules applied
                                    ↓
                  Title set built: top scorer + close runners-up + selfie rule
                                    ↓
                  Joined title lookup (2-3 title combos → single descriptive name)
                                    ↓
                  "Food"/"food" replaced with Breakfast/Lunch/Dinner (capitalized)
                                    ↓
                  City name appended from GPS reverse geocoding (English only)
```
