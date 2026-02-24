package com.labelingvector.dropbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Orchestrates the full Dropbox sync pipeline:
 *   1. List folder → discover items
 *   2. Download thumbnails (bounded concurrency)
 *   3. Feed thumbnails to embedding pipeline (single-threaded)
 *   4. Batch-save to SQLite with resume support
 *
 * Designed for 100k+ libraries: resumable, bounded resources, incremental.
 */
public class DropboxSyncService {

    private static final Logger logger = LoggerFactory.getLogger(DropboxSyncService.class);

    private static final int THUMB_DOWNLOAD_THREADS = 4;
    private static final int BATCH_COMMIT_SIZE = 50;
    private static final long BATCH_COMMIT_INTERVAL_MS = 30_000; // 30 seconds

    private final DropboxApiClient apiClient;
    private final DropboxDatabase db;
    private final Path cacheDir;

    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicInteger discoveredCount = new AtomicInteger(0);
    private final AtomicInteger thumbCount = new AtomicInteger(0);
    private final AtomicInteger embedCount = new AtomicInteger(0);
    private final AtomicInteger failedCount = new AtomicInteger(0);

    private Consumer<SyncProgress> progressCallback;

    public DropboxSyncService(DropboxApiClient apiClient, DropboxDatabase db, Path cacheDir) {
        this.apiClient = apiClient;
        this.db = db;
        this.cacheDir = cacheDir;
    }

    public void setProgressCallback(Consumer<SyncProgress> callback) {
        this.progressCallback = callback;
    }

    public void cancel() {
        cancelled.set(true);
        logger.info("Sync cancelled by user");
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    // --- Phase 1: Discover items ---

    /**
     * List the Dropbox folder and store all image items in the database.
     * Uses cursor-based incremental sync if a previous cursor exists.
     */
    public int discoverItems(String folderPath) throws IOException, InterruptedException, SQLException {
        cancelled.set(false);
        logger.info("========== DROPBOX DISCOVERY START ==========");
        logger.info("Folder: {}", folderPath);
        String savedCursor = db.getSyncState("cursor");

        DropboxApiClient.ListFolderResult result;
        if (savedCursor != null) {
            logger.info("[DISCOVERY] Incremental sync from saved cursor (cursor length={})", savedCursor.length());
            result = apiClient.listFolderChanges(savedCursor);
        } else {
            logger.info("[DISCOVERY] Full folder scan (no previous cursor): {}", folderPath);
            result = apiClient.listFolderComplete(folderPath);
        }

        // Batch insert items
        logger.info("[DISCOVERY] Inserting {} items into database...", result.items.size());
        for (DropboxDatabase.DropboxItem item : result.items) {
            logger.debug("[DISCOVERY]   file: {} (id={}, size={}, rev={})", item.path, item.dropboxId, item.size, item.rev);
        }
        db.upsertItems(result.items);
        db.setSyncState("cursor", result.cursor);
        db.setSyncState("folder_path", folderPath);
        db.commit();

        int count = result.items.size();
        discoveredCount.set(db.countTotal());
        logger.info("========== DROPBOX DISCOVERY COMPLETE ==========");
        logger.info("[DISCOVERY] {} new/changed items, {} total in database", count, discoveredCount.get());

        reportProgress("Discovery complete");
        return count;
    }

    // --- Phase 2: Download thumbnails ---

    /**
     * Download thumbnails for all DISCOVERED items (no thumbnail yet).
     * Bounded concurrency, resumable, batch-commits.
     */
    public int downloadThumbnails() throws SQLException, InterruptedException {
        List<DropboxDatabase.DropboxItem> pending = db.getItemsByStatus("DISCOVERED");
        logger.info("========== THUMBNAIL DOWNLOAD START ==========");
        logger.info("[THUMBS] Items pending thumbnail download: {}", pending.size());
        if (pending.isEmpty()) {
            logger.info("[THUMBS] No thumbnails to download (all done or none discovered)");
            return 0;
        }

        logger.info("[THUMBS] Downloading thumbnails for {} items ({} threads)...", pending.size(), THUMB_DOWNLOAD_THREADS);
        Path thumbDir = cacheDir.resolve("thumbnails");

        ExecutorService executor = Executors.newFixedThreadPool(THUMB_DOWNLOAD_THREADS);
        AtomicInteger batchCounter = new AtomicInteger(0);
        long lastCommitTime = System.currentTimeMillis();

        try {
            List<Future<?>> futures = new ArrayList<>();

            for (DropboxDatabase.DropboxItem item : pending) {
                if (cancelled.get()) break;

                futures.add(executor.submit(() -> {
                    if (cancelled.get()) return;
                    try {
                        // Generate a safe filename from the dropbox ID
                        // Only replace ':' (illegal on Windows) — keep '-' to avoid collisions
                        String safeId = item.dropboxId.replace(":", "_");
                        Path thumbPath = thumbDir.resolve(safeId + ".jpg");
                        logger.debug("[THUMBS] Downloading thumbnail for: {} -> {}", item.path, thumbPath.getFileName());

                        // Skip if already cached with same rev
                        String cachedRev = db.getThumbRev(item.dropboxId);
                        if (cachedRev != null && cachedRev.equals(item.rev) && Files.exists(thumbPath)) {
                            synchronized (db) {
                                db.updateItemStatus(item.dropboxId, "THUMB_OK");
                            }
                            thumbCount.incrementAndGet();
                            return;
                        }

                        long size = apiClient.downloadThumbnail(item.path, thumbPath);
                        if (size > 0) {
                            synchronized (db) {
                                db.upsertThumb(item.dropboxId, thumbPath.toString(), size, item.rev);
                                db.updateItemStatus(item.dropboxId, "THUMB_OK");
                            }
                            int tc = thumbCount.incrementAndGet();
                            if (tc % 25 == 0 || tc == pending.size()) {
                                logger.info("[THUMBS] Progress: {}/{} thumbnails downloaded", tc, pending.size());
                            }
                        } else {
                            synchronized (db) {
                                db.updateItemError(item.dropboxId, "Thumbnail download returned empty");
                            }
                            failedCount.incrementAndGet();
                        }
                    } catch (Exception e) {
                        logger.warn("Thumbnail failed for {}: {}", item.path, e.getMessage());
                        try {
                            synchronized (db) {
                                db.updateItemError(item.dropboxId, e.getMessage());
                            }
                        } catch (SQLException ex) {
                            logger.error("DB error updating failure status", ex);
                        }
                        failedCount.incrementAndGet();
                    }

                    // Batch commit
                    int count = batchCounter.incrementAndGet();
                    if (count % BATCH_COMMIT_SIZE == 0) {
                        try {
                            synchronized (db) {
                                db.commit();
                            }
                            reportProgress("Thumbnails: " + thumbCount.get() + "/" + pending.size());
                        } catch (SQLException e) {
                            logger.error("Batch commit failed", e);
                        }
                    }
                }));
            }

            // Wait for all downloads to complete
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (ExecutionException e) {
                    logger.error("Thumbnail task failed", e.getCause());
                }
            }
        } finally {
            executor.shutdown();
            executor.awaitTermination(30, TimeUnit.SECONDS);
        }

        // Final commit
        db.commit();
        int total = thumbCount.get();
        logger.info("========== THUMBNAIL DOWNLOAD COMPLETE ==========");
        logger.info("[THUMBS] {} OK, {} failed out of {} total", total, failedCount.get(), pending.size());
        reportProgress("Thumbnails complete: " + total);
        return total;
    }

    // --- Phase 3: Compute embeddings ---

    /**
     * Process all THUMB_OK items through the embedding pipeline.
     * Single-threaded (CPU/GPU bound). Batch-saves to SQLite.
     *
     * @param embedder Function that takes a thumbnail path and returns a 512-dim float[] embedding
     */
    public int computeEmbeddings(ThumbEmbedder embedder) throws SQLException {
        List<DropboxDatabase.DropboxItem> pending = db.getItemsByStatus("THUMB_OK");
        logger.info("========== EMBEDDING COMPUTATION START ==========");
        logger.info("[EMBED] Items pending embedding: {}", pending.size());
        if (pending.isEmpty()) {
            logger.info("[EMBED] No embeddings to compute (all done or no thumbnails)");
            return 0;
        }

        logger.info("[EMBED] Computing embeddings for {} items (single-threaded)...", pending.size());
        int batchCount = 0;

        for (DropboxDatabase.DropboxItem item : pending) {
            if (cancelled.get()) break;

            try {
                String thumbPath = db.getThumbPath(item.dropboxId);
                if (thumbPath == null || !Files.exists(Path.of(thumbPath))) {
                    db.updateItemError(item.dropboxId, "Thumbnail file missing");
                    failedCount.incrementAndGet();
                    continue;
                }

                long embedStart = System.currentTimeMillis();
                float[] embedding = embedder.embed(Path.of(thumbPath));
                long embedMs = System.currentTimeMillis() - embedStart;
                if (embedding == null || embedding.length == 0) {
                    logger.warn("[EMBED] Embedding returned null/empty for: {}", item.path);
                    db.updateItemError(item.dropboxId, "Embedding returned null/empty");
                    failedCount.incrementAndGet();
                    continue;
                }

                // Store embedding as raw bytes (float32 little-endian)
                byte[] vectorBytes = floatsToBytes(embedding);
                db.upsertEmbedding(item.dropboxId, "clip-vit-b32", vectorBytes);
                db.updateItemStatus(item.dropboxId, "EMBED_OK");
                int ec = embedCount.incrementAndGet();
                logger.debug("[EMBED] {}/{}: {} embedded in {}ms (dim={})", ec, pending.size(), item.name, embedMs, embedding.length);
                if (ec % 10 == 0 || ec == pending.size()) {
                    logger.info("[EMBED] Progress: {}/{} embeddings computed", ec, pending.size());
                }

                batchCount++;
                if (batchCount % BATCH_COMMIT_SIZE == 0) {
                    db.commit();
                    reportProgress("Embeddings: " + embedCount.get() + "/" + pending.size());
                }

            } catch (Exception e) {
                logger.warn("Embedding failed for {}: {}", item.path, e.getMessage());
                db.updateItemError(item.dropboxId, e.getMessage());
                failedCount.incrementAndGet();
            }
        }

        db.commit();
        int total = embedCount.get();
        logger.info("========== EMBEDDING COMPUTATION COMPLETE ==========");
        logger.info("[EMBED] {} OK, {} failed out of {} total", total, failedCount.get(), pending.size());
        reportProgress("Embeddings complete: " + total);
        return total;
    }

    // --- Status ---

    public SyncProgress getProgress() throws SQLException {
        return new SyncProgress(
                db.countTotal(),
                db.countByStatus("DISCOVERED"),
                db.countByStatus("THUMB_OK"),
                db.countByStatus("EMBED_OK"),
                db.countByStatus("CLUSTERED"),
                db.countByStatus("FAILED"),
                ""
        );
    }

    // --- Helpers ---

    private void reportProgress(String message) {
        if (progressCallback != null) {
            try {
                SyncProgress progress = getProgress();
                progress = new SyncProgress(progress.total, progress.discovered,
                        progress.thumbOk, progress.embedOk, progress.clustered,
                        progress.failed, message);
                progressCallback.accept(progress);
            } catch (SQLException e) {
                logger.error("Error getting progress", e);
            }
        }
    }

    private static byte[] floatsToBytes(float[] floats) {
        ByteBuffer bb = ByteBuffer.allocate(floats.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float f : floats) {
            bb.putFloat(f);
        }
        return bb.array();
    }

    public static float[] bytesToFloats(byte[] bytes) {
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        float[] floats = new float[bytes.length / 4];
        for (int i = 0; i < floats.length; i++) {
            floats[i] = bb.getFloat();
        }
        return floats;
    }

    // --- Interfaces and data classes ---

    @FunctionalInterface
    public interface ThumbEmbedder {
        float[] embed(Path thumbnailPath) throws Exception;
    }

    public static class SyncProgress {
        public final int total;
        public final int discovered;
        public final int thumbOk;
        public final int embedOk;
        public final int clustered;
        public final int failed;
        public final String message;

        public SyncProgress(int total, int discovered, int thumbOk, int embedOk,
                            int clustered, int failed, String message) {
            this.total = total;
            this.discovered = discovered;
            this.thumbOk = thumbOk;
            this.embedOk = embedOk;
            this.clustered = clustered;
            this.failed = failed;
            this.message = message;
        }

        @Override
        public String toString() {
            return String.format("SyncProgress{total=%d, discovered=%d, thumb=%d, embed=%d, clustered=%d, failed=%d, msg='%s'}",
                    total, discovered, thumbOk, embedOk, clustered, failed, message);
        }
    }
}
