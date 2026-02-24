# Labeling-vector — Dropbox Integration Handover

**Branch**: `dropbox-linked-organizer` (based on `v2-working`)
**Date**: February 24, 2026
**Status**: **Working** — Dropbox sync, thumbnail download, CLIP embedding, clustering, and labeling all functional

---

## 1. What This Branch Adds

This branch adds **cloud photo processing via Dropbox**. Instead of requiring photos on local disk, users can connect their Dropbox account, select a folder, and the app will:

1. Discover all image files in the Dropbox folder (recursively)
2. Download 640×480 JPEG thumbnails (not full-resolution originals)
3. Compute CLIP embeddings from the thumbnails
4. Cluster photos by timestamp (converted from UTC to local timezone)
5. Label and title clusters using the existing v2 pipeline

**Key benefit**: Processing ~52 GB of photos required only **~275 MB of Dropbox traffic** and **~303 MB of local storage** (thumbnails + SQLite DB + embeddings + metadata cache).

---

## 2. New Files

### 2.1 Dropbox Package (`src/main/java/com/labelingvector/dropbox/`)

| File | Lines | Purpose |
|---|---|---|
| `DropboxAuthService.java` | 249 | OAuth2 PKCE authentication flow, token persistence to disk |
| `DropboxApiClient.java` | 343 | Dropbox API v2 HTTP client: folder listing, thumbnail download, account info |
| `DropboxDatabase.java` | 389 | SQLite database for tracking item status, thumbnails, embeddings |
| `DropboxSyncService.java` | 371 | Orchestrates discovery → thumbnail download → embedding computation |
| `DropboxPipelineAdapter.java` | 345 | Bridges Dropbox items to existing ClusteringService + LabelingService |

### 2.2 Modified Files

| File | Changes |
|---|---|
| `pom.xml` | Added `sqlite-jdbc:3.45.1.0` dependency |
| `module-info.java` | Added `requires java.sql`, `requires org.xerial.sqlitejdbc`, opens dropbox package |
| `MainController.java` | +317 lines: Dropbox button, OAuth flow, sync task, folder prompt |
| `main.fxml` | Added Dropbox Connect button + status label in toolbar |
| `styles.css` | +18 lines: Dropbox button styling (connected/disconnected states) |

---

## 3. Architecture

### Data Flow

```
User clicks "Connect Dropbox"
         ↓
OAuth2 PKCE → browser opens → user authorizes → paste code → token saved
         ↓
User enters folder path (e.g., "/Private/Photos/Camera Uploads")
         ↓
Phase 1: DropboxSyncService.discoverItems()
  → Lists all files recursively via Dropbox /files/list_folder
  → Stores each file in SQLite with status=DISCOVERED
         ↓
Phase 2: DropboxSyncService.downloadThumbnails()
  → Downloads 640×480 JPEG thumbnails (4 parallel threads)
  → Stores thumbnail path in SQLite, status=THUMB_OK
         ↓
Phase 3: DropboxSyncService.computeEmbeddings()
  → CLIP model generates 512-dim embedding per thumbnail
  → Stores embedding in SQLite (BLOB), status=EMBED_OK
         ↓
Phase 4: DropboxPipelineAdapter.clusterAndLabel()
  → Builds Photo objects from DB items
  → Converts client_modified UTC → local timezone (Europe/Brussels)
  → Skips photos without valid timestamp
  → Calls ClusteringService.clusterByTimestamp() (existing logic)
  → Loads cached metadata (tags/scenes/objects) from JSON files
  → Returns List<Cluster> to UI
```

### Database Schema (SQLite)

**Location**: `~/.labeling-vector/dropbox-cache/<folder_name>.db`

```sql
-- Main items table
CREATE TABLE items (
    dropbox_id TEXT PRIMARY KEY,     -- e.g., "id:O28LwmY70jAAAAAAAADZ-g"
    name TEXT,                        -- Original filename
    path TEXT,                        -- Full Dropbox path
    modified TEXT,                    -- client_modified (UTC ISO-8601)
    size INTEGER,
    media_info_json TEXT,            -- Dropbox media_info (optional GPS)
    status TEXT,                      -- DISCOVERED → THUMB_OK → EMBED_OK → CLUSTERED
    error TEXT
);

-- Thumbnail paths
CREATE TABLE thumbs (
    dropbox_id TEXT PRIMARY KEY,
    thumb_path TEXT                   -- Local path to downloaded JPEG thumbnail
);

-- CLIP embeddings
CREATE TABLE embeddings (
    dropbox_id TEXT PRIMARY KEY,
    embedding BLOB                   -- 512 × 4 bytes = 2048 bytes per image
);

-- Sync state (key-value)
CREATE TABLE sync_state (
    key TEXT PRIMARY KEY,
    value TEXT
);
```

### Item Status Lifecycle

```
DISCOVERED → THUMB_OK → EMBED_OK → CLUSTERED
     ↑           ↑          ↑
  (re-sync)  (re-download) (re-embed)
```

Each phase is **incremental**: items already at a later status are skipped. This means re-syncing only processes new or failed items.

### Thumbnail Naming

Thumbnail filenames are derived from the Dropbox ID by replacing only `:` with `_`, preserving all other characters (including `-`). This was a critical fix — see Section 5.

```
Dropbox ID: id:O28LwmY70jAAAAAAAADZ-g
Thumb file: id_O28LwmY70jAAAAAAAADZ-g.jpg
```

**Location**: `~/.labeling-vector/dropbox-cache/<folder_name>_thumbs/thumbnails/`

---

## 4. Data Traffic and Local Storage

### Dropbox API Traffic (~275 MB for 9,774 photos)

| Operation | Requests | Data |
|---|---|---|
| Folder listing (`/files/list_folder`) | ~10 pages | ~2 MB JSON |
| Thumbnail download (`/files/get_thumbnail_v2`) | 9,774 | ~270 MB |
| Account info | 1 | <1 KB |
| **Total** | **~9,785** | **~275 MB** |

### Local Storage (~303 MB)

| Component | Size |
|---|---|
| Thumbnails (9,774 × 640×480 JPEG) | ~270 MB |
| SQLite database (items + thumbs + embeddings) | ~25 MB |
| Metadata JSON cache (.labeling-cache/) | ~5 MB |
| Cluster cache (clusters.json) | ~3 MB |
| **Total** | **~303 MB** |

### Comparison to Original

| | Original Folder | Dropbox Processing |
|---|---|---|
| Size | ~52 GB | ~303 MB local + ~275 MB traffic |
| **Reduction** | | **~99.4% less local storage** |

---

## 5. Issues Encountered and Resolved

### 5.1 Thumbnail Filename Collision (Critical)

**Problem**: The initial `safeId` generation used `replaceAll("[^a-zA-Z0-9]", "_")`, which replaced both `:` and `-` with `_`. Dropbox IDs that differ only by `-` vs `_` (e.g., `DZ-A` vs `DZ_A`) collided to the same filename, causing one thumbnail to overwrite another.

**Impact**: ~365 collision pairs (730 items) had corrupted thumbnail content on disk. The wrong image was displayed in the UI even though the clustering timestamps were correct.

**Fix**: Changed `safeId` to `item.dropboxId.replace(":", "_")` — only colons are replaced, dashes are preserved. Re-downloaded all 730 affected thumbnails.

**File**: `DropboxSyncService.java`, `downloadThumbnails()` method.

### 5.2 UTC vs Local Timezone

**Problem**: Dropbox's `client_modified` field is always UTC. Photos were being clustered using UTC timestamps, causing 1-2 hour offsets in Brussels (UTC+1/+2). This led to photos being grouped across midnight boundaries incorrectly.

**Fix**: All timestamps are converted from UTC to `Europe/Brussels` (ZoneId) before clustering. The timezone is hardcoded as `HOME_TIMEZONE` in `DropboxPipelineAdapter.java`.

**File**: `DropboxPipelineAdapter.java`, lines 150-157.

### 5.3 Photos Without Timestamps

**Problem**: Some Dropbox items had null or unparseable `client_modified` values. Including them in clustering corrupted the output by creating spurious merges.

**Fix**: Photos without a valid timestamp are skipped entirely — they are not added to any cluster.

**File**: `DropboxPipelineAdapter.java`, lines 163-168.

### 5.4 Transitive Chaining in Union-Find

**Problem**: The existing `ClusteringService` uses Union-Find with a 2-hour time window. Without GPS data (most Dropbox photos lack GPS), photos chain transitively: if A is within 2h of B, and B is within 2h of C, then A-B-C merge even if A and C are 4h apart. This created clusters spanning entire days.

**Impact**: This is a known limitation of the Union-Find approach when only time is available. It was partially mitigated by the timezone fix (which reduced spurious midnight-crossing merges) but remains for dense photo streams.

**Status**: Documented, not fully resolved. A potential future fix is to use a simple sequential gap-based split instead of Union-Find when no GPS data is available.

### 5.5 client_modified vs Photo Capture Date

**Problem**: Dropbox's `client_modified` reflects when the file was last modified on the client device, NOT necessarily when the photo was taken. Screenshots, WhatsApp-received images, and re-saved photos have `client_modified` dates that don't match their visual content. This causes them to cluster with temporally adjacent but visually unrelated photos.

**Status**: Documented, not fully resolved. The Dropbox API does provide `media_info.time_taken` (EXIF date) for some photos, but it's not always available. A future improvement could prefer `time_taken` over `client_modified` when available.

---

## 6. Dropbox App Configuration

| Setting | Value |
|---|---|
| App Key | `qg5zn1oh3ustdny` |
| Permission type | Scoped access (Full Dropbox read) |
| OAuth redirect URI | `http://localhost:17462/callback` (not currently used — manual code paste) |
| Auth flow | OAuth2 PKCE (no client secret needed) |
| Thumbnail size | `w640h480` |
| Token persistence | `~/.labeling-vector/dropbox-cache/dropbox_token.json` |

---

## 7. How to Use

1. **Launch the app**: `mvn javafx:run`
2. **Click "Connect Dropbox"** in the toolbar
3. **Authorize in browser**: A Dropbox OAuth page opens. Click "Allow".
4. **Paste the authorization code** into the dialog (current flow requires manual paste)
5. **Enter the folder path**: e.g., `/Private/Photos/Camera Uploads`
6. **Wait for processing**: The status bar shows progress through 4 phases
7. **Browse clusters**: Click clusters in the left panel to see photos
8. **Run Sequence**: Click "Run Sequence" to process all clusters with CLIP labeling

### Re-syncing

If already connected, clicking "Connect Dropbox" shows options:
- **Sync & Process**: Re-runs the full pipeline (incremental — skips already-processed items)
- **Disconnect**: Clears the token

---

## 8. Dependencies Added

```xml
<!-- pom.xml -->
<dependency>
    <groupId>org.xerial</groupId>
    <artifactId>sqlite-jdbc</artifactId>
    <version>3.45.1.0</version>
</dependency>
```

```java
// module-info.java
requires java.sql;
requires org.xerial.sqlitejdbc;
opens com.labelingvector.dropbox to com.google.gson;
```

---

## 9. Debug Files

The pipeline writes diagnostic files to `~/.labeling-vector/dropbox-cache/`:

| File | Purpose |
|---|---|
| `tz_debug.txt` | Timezone conversion samples (UTC → Brussels) |
| `cluster_dump.txt` | Full cluster contents with timestamps and Dropbox IDs |

These are written on every sync and are useful for verifying clustering correctness.

---

## 10. Future Improvements

### 10.1 Dropbox Auth UX (See Section 11)
Replace manual code paste with embedded browser or localhost redirect.

### 10.2 Folder Selection UX (See Section 11)
Replace text input with a tree-view folder browser.

### 10.3 Prefer EXIF time_taken
Use `media_info.time_taken` from Dropbox metadata when available, falling back to `client_modified` only when EXIF date is missing.

### 10.4 Gap-Based Clustering for No-GPS Photos
When no GPS data is available, use a simple sequential gap split (break when gap > 2h between consecutive photos) instead of Union-Find to avoid transitive chaining.

### 10.5 Persistent Geocode Cache
Save reverse geocoding results to disk so city lookups survive app restarts.

---

*This document was last updated on February 24, 2026 during the dropbox-linked-organizer session.*
