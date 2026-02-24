package com.labelingvector.dropbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * SQLite database for Dropbox sync state, thumbnails, embeddings, and clustering results.
 * Supports resumable processing: each item tracks its pipeline status.
 */
public class DropboxDatabase implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(DropboxDatabase.class);
    private static final int SCHEMA_VERSION = 1;

    private Connection connection;
    private final Path dbPath;

    public DropboxDatabase(Path dbPath) {
        this.dbPath = dbPath;
    }

    public void open() throws SQLException {
        String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
        logger.info("[DB] Opening database: {}", dbPath);
        connection = DriverManager.getConnection(url);
        // Enable WAL mode BEFORE disabling autocommit (PRAGMAs can't run inside transactions)
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("PRAGMA journal_mode=WAL");
            stmt.execute("PRAGMA synchronous=NORMAL");
        }
        logger.debug("[DB] WAL mode enabled");
        connection.setAutoCommit(false);
        createSchema();
        logger.info("[DB] Database opened successfully: {}", dbPath);
    }

    private void createSchema() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            // Sync state
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS sync_state (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                )
            """);

            // Dropbox items (files discovered during folder listing)
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS items (
                    dropbox_id TEXT PRIMARY KEY,
                    path TEXT NOT NULL,
                    name TEXT NOT NULL,
                    rev TEXT,
                    content_hash TEXT,
                    modified TEXT,
                    size INTEGER,
                    media_info_json TEXT,
                    status TEXT NOT NULL DEFAULT 'DISCOVERED',
                    last_error TEXT,
                    updated_at TEXT NOT NULL DEFAULT (datetime('now'))
                )
            """);

            // Thumbnail cache tracking
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS thumbs (
                    dropbox_id TEXT PRIMARY KEY,
                    thumb_path TEXT NOT NULL,
                    thumb_size INTEGER,
                    thumb_rev TEXT,
                    created_at TEXT NOT NULL DEFAULT (datetime('now')),
                    FOREIGN KEY (dropbox_id) REFERENCES items(dropbox_id)
                )
            """);

            // Embedding vectors
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS embeddings (
                    dropbox_id TEXT PRIMARY KEY,
                    model_version TEXT NOT NULL,
                    vector BLOB NOT NULL,
                    created_at TEXT NOT NULL DEFAULT (datetime('now')),
                    FOREIGN KEY (dropbox_id) REFERENCES items(dropbox_id)
                )
            """);

            // Clusters
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS clusters (
                    cluster_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    label TEXT,
                    title TEXT,
                    photo_count INTEGER DEFAULT 0,
                    created_at TEXT NOT NULL DEFAULT (datetime('now'))
                )
            """);

            // Item-to-cluster mapping with tags
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS item_clusters (
                    dropbox_id TEXT PRIMARY KEY,
                    cluster_id INTEGER,
                    tags_json TEXT,
                    confidence REAL,
                    FOREIGN KEY (dropbox_id) REFERENCES items(dropbox_id),
                    FOREIGN KEY (cluster_id) REFERENCES clusters(cluster_id)
                )
            """);

            // Indexes for common queries
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_items_status ON items(status)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_items_path ON items(path)");
        }
        connection.commit();
        logger.debug("Schema created/verified");
    }

    // --- Sync state ---

    public void setSyncState(String key, String value) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT OR REPLACE INTO sync_state (key, value) VALUES (?, ?)")) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    public String getSyncState(String key) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT value FROM sync_state WHERE key = ?")) {
            ps.setString(1, key);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getString(1) : null;
        }
    }

    // --- Items ---

    public void upsertItem(DropboxItem item) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO items (dropbox_id, path, name, rev, content_hash, modified, size, media_info_json, status, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, datetime('now'))
                ON CONFLICT(dropbox_id) DO UPDATE SET
                    path=excluded.path, name=excluded.name, rev=excluded.rev,
                    content_hash=excluded.content_hash, modified=excluded.modified,
                    size=excluded.size, media_info_json=excluded.media_info_json,
                    updated_at=datetime('now')
            """)) {
            ps.setString(1, item.dropboxId);
            ps.setString(2, item.path);
            ps.setString(3, item.name);
            ps.setString(4, item.rev);
            ps.setString(5, item.contentHash);
            ps.setString(6, item.modified);
            ps.setLong(7, item.size);
            ps.setString(8, item.mediaInfoJson);
            ps.setString(9, item.status);
            ps.executeUpdate();
        }
    }

    public void upsertItems(List<DropboxItem> items) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO items (dropbox_id, path, name, rev, content_hash, modified, size, media_info_json, status, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, datetime('now'))
                ON CONFLICT(dropbox_id) DO UPDATE SET
                    path=excluded.path, name=excluded.name, rev=excluded.rev,
                    content_hash=excluded.content_hash, modified=excluded.modified,
                    size=excluded.size, media_info_json=excluded.media_info_json,
                    updated_at=datetime('now')
            """)) {
            for (DropboxItem item : items) {
                ps.setString(1, item.dropboxId);
                ps.setString(2, item.path);
                ps.setString(3, item.name);
                ps.setString(4, item.rev);
                ps.setString(5, item.contentHash);
                ps.setString(6, item.modified);
                ps.setLong(7, item.size);
                ps.setString(8, item.mediaInfoJson);
                ps.setString(9, item.status);
                ps.executeUpdate();
            }
        }
    }

    public void updateItemStatus(String dropboxId, String status) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE items SET status = ?, updated_at = datetime('now') WHERE dropbox_id = ?")) {
            ps.setString(1, status);
            ps.setString(2, dropboxId);
            ps.executeUpdate();
        }
    }

    public void updateItemError(String dropboxId, String error) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE items SET status = 'FAILED', last_error = ?, updated_at = datetime('now') WHERE dropbox_id = ?")) {
            ps.setString(1, error);
            ps.setString(2, dropboxId);
            ps.executeUpdate();
        }
    }

    public List<DropboxItem> getItemsByStatus(String status) throws SQLException {
        List<DropboxItem> items = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT * FROM items WHERE status = ? ORDER BY path")) {
            ps.setString(1, status);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                items.add(itemFromResultSet(rs));
            }
        }
        return items;
    }

    public List<DropboxItem> getItemsByStatus(String status, int limit) throws SQLException {
        List<DropboxItem> items = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT * FROM items WHERE status = ? ORDER BY path LIMIT ?")) {
            ps.setString(1, status);
            ps.setInt(2, limit);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                items.add(itemFromResultSet(rs));
            }
        }
        return items;
    }

    public int countByStatus(String status) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT COUNT(*) FROM items WHERE status = ?")) {
            ps.setString(1, status);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    public int countTotal() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM items");
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    public List<DropboxItem> getAllItems() throws SQLException {
        List<DropboxItem> items = new ArrayList<>();
        try (Statement stmt = connection.createStatement()) {
            ResultSet rs = stmt.executeQuery("SELECT * FROM items ORDER BY path");
            while (rs.next()) {
                items.add(itemFromResultSet(rs));
            }
        }
        return items;
    }

    // --- Thumbnails ---

    public void upsertThumb(String dropboxId, String thumbPath, long thumbSize, String thumbRev) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO thumbs (dropbox_id, thumb_path, thumb_size, thumb_rev, created_at)
                VALUES (?, ?, ?, ?, datetime('now'))
                ON CONFLICT(dropbox_id) DO UPDATE SET
                    thumb_path=excluded.thumb_path, thumb_size=excluded.thumb_size,
                    thumb_rev=excluded.thumb_rev, created_at=datetime('now')
            """)) {
            ps.setString(1, dropboxId);
            ps.setString(2, thumbPath);
            ps.setLong(3, thumbSize);
            ps.setString(4, thumbRev);
            ps.executeUpdate();
        }
    }

    public String getThumbPath(String dropboxId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT thumb_path FROM thumbs WHERE dropbox_id = ?")) {
            ps.setString(1, dropboxId);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getString(1) : null;
        }
    }

    public String getThumbRev(String dropboxId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT thumb_rev FROM thumbs WHERE dropbox_id = ?")) {
            ps.setString(1, dropboxId);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getString(1) : null;
        }
    }

    // --- Embeddings ---

    public void upsertEmbedding(String dropboxId, String modelVersion, byte[] vector) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO embeddings (dropbox_id, model_version, vector, created_at)
                VALUES (?, ?, ?, datetime('now'))
                ON CONFLICT(dropbox_id) DO UPDATE SET
                    model_version=excluded.model_version, vector=excluded.vector,
                    created_at=datetime('now')
            """)) {
            ps.setString(1, dropboxId);
            ps.setString(2, modelVersion);
            ps.setBytes(3, vector);
            ps.executeUpdate();
        }
    }

    public byte[] getEmbedding(String dropboxId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT vector FROM embeddings WHERE dropbox_id = ?")) {
            ps.setString(1, dropboxId);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getBytes(1) : null;
        }
    }

    // --- Transactions ---

    public void commit() throws SQLException {
        connection.commit();
    }

    public void rollback() {
        try {
            connection.rollback();
        } catch (SQLException e) {
            logger.error("Rollback failed", e);
        }
    }

    // --- Helpers ---

    private DropboxItem itemFromResultSet(ResultSet rs) throws SQLException {
        DropboxItem item = new DropboxItem();
        item.dropboxId = rs.getString("dropbox_id");
        item.path = rs.getString("path");
        item.name = rs.getString("name");
        item.rev = rs.getString("rev");
        item.contentHash = rs.getString("content_hash");
        item.modified = rs.getString("modified");
        item.size = rs.getLong("size");
        item.mediaInfoJson = rs.getString("media_info_json");
        item.status = rs.getString("status");
        item.lastError = rs.getString("last_error");
        return item;
    }

    @Override
    public void close() {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException e) {
                logger.error("Error closing database", e);
            }
        }
        logger.info("Database closed");
    }

    // --- Data class ---

    public static class DropboxItem {
        public String dropboxId;
        public String path;
        public String name;
        public String rev;
        public String contentHash;
        public String modified;
        public long size;
        public String mediaInfoJson;
        public String status = "DISCOVERED";
        public String lastError;

        @Override
        public String toString() {
            return String.format("DropboxItem{id=%s, path=%s, status=%s}", dropboxId, path, status);
        }
    }
}
