package com.labelingvector.dropbox;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Dropbox HTTP API client for folder listing and thumbnail downloading.
 * Uses the v2 REST API directly (no SDK needed).
 */
public class DropboxApiClient {

    private static final Logger logger = LoggerFactory.getLogger(DropboxApiClient.class);

    private static final String API_BASE = "https://api.dropboxapi.com/2";
    private static final String CONTENT_BASE = "https://content.dropboxapi.com/2";

    // Supported image extensions for filtering
    private static final Set<String> IMAGE_EXTENSIONS = Set.of(
            ".jpg", ".jpeg", ".png", ".bmp", ".tiff", ".tif",
            ".heic", ".heif", ".webp", ".gif"
    );

    private final DropboxAuthService authService;
    private final HttpClient httpClient;
    private final Gson gson = new Gson();

    public DropboxApiClient(DropboxAuthService authService) {
        this.authService = authService;
        this.httpClient = HttpClient.newBuilder().build();
    }

    // --- Folder listing ---

    /**
     * List all image files in a Dropbox folder (recursive).
     * Returns items and the cursor for incremental sync.
     */
    public ListFolderResult listFolder(String path) throws IOException, InterruptedException {
        logger.info("[API] Listing Dropbox folder: {} (recursive, include_media_info)", path);

        JsonObject body = new JsonObject();
        body.addProperty("path", path.isEmpty() ? "" : path);
        body.addProperty("recursive", true);
        body.addProperty("include_media_info", true);
        body.addProperty("limit", 2000);

        HttpResponse<String> response = apiPost("/files/list_folder", body);
        return parseListResult(response.body());
    }

    /**
     * Continue listing from a cursor (incremental sync).
     */
    public ListFolderResult listFolderContinue(String cursor) throws IOException, InterruptedException {
        logger.debug("[API] Continuing folder listing (cursor length={})", cursor.length());

        JsonObject body = new JsonObject();
        body.addProperty("cursor", cursor);

        HttpResponse<String> response = apiPost("/files/list_folder/continue", body);
        return parseListResult(response.body());
    }

    /**
     * Full incremental listing: fetches all pages and returns all items + final cursor.
     */
    public ListFolderResult listFolderComplete(String path) throws IOException, InterruptedException {
        logger.info("[API] Starting complete folder listing for: {}", path);
        ListFolderResult result = listFolder(path);
        List<DropboxDatabase.DropboxItem> allItems = new ArrayList<>(result.items);
        int pageCount = 1;

        while (result.hasMore) {
            pageCount++;
            logger.info("[API] Fetching page {} ({} image files so far)...", pageCount, allItems.size());
            result = listFolderContinue(result.cursor);
            allItems.addAll(result.items);
        }

        logger.info("[API] Folder listing complete: {} image files found in {} pages", allItems.size(), pageCount);
        return new ListFolderResult(allItems, result.cursor, false);
    }

    /**
     * Incremental sync: get only changes since last cursor.
     */
    public ListFolderResult listFolderChanges(String cursor) throws IOException, InterruptedException {
        logger.info("[API] Checking for changes since last sync (cursor length={})...", cursor.length());
        ListFolderResult result = listFolderContinue(cursor);
        List<DropboxDatabase.DropboxItem> allItems = new ArrayList<>(result.items);

        while (result.hasMore) {
            logger.debug("[API] Fetching more changes ({} so far)...", allItems.size());
            result = listFolderContinue(result.cursor);
            allItems.addAll(result.items);
        }

        logger.info("[API] Incremental sync complete: {} changed items", allItems.size());
        return new ListFolderResult(allItems, result.cursor, false);
    }

    // --- Thumbnails ---

    /**
     * Download a thumbnail for a Dropbox file.
     * Uses w640h480 format (closest to our 224px CLIP input after center-crop).
     * Returns the file size written, or -1 on failure.
     */
    public long downloadThumbnail(String dropboxPath, Path outputPath) throws IOException, InterruptedException {
        logger.trace("[API] Requesting thumbnail: {} -> {}", dropboxPath, outputPath.getFileName());
        String token = authService.getAccessToken();

        // Dropbox-API-Arg header for thumbnail request
        JsonObject arg = new JsonObject();
        arg.addProperty("resource", dropboxPath);
        arg.addProperty("format", "jpeg");
        arg.addProperty("size", "w640h480");
        arg.addProperty("mode", "strict");

        // Build the arg JSON — Dropbox requires the "path" inside a "resource" selector
        JsonObject pathObj = new JsonObject();
        pathObj.addProperty(".tag", "path");
        pathObj.addProperty("path", dropboxPath);

        JsonObject apiArg = new JsonObject();
        apiArg.add("resource", pathObj);
        apiArg.addProperty("format", "jpeg");
        apiArg.addProperty("size", "w640h480");
        apiArg.addProperty("mode", "strict");

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(CONTENT_BASE + "/files/get_thumbnail_v2"))
                .header("Authorization", "Bearer " + token)
                .header("Dropbox-API-Arg", gson.toJson(apiArg))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());

        if (response.statusCode() != 200) {
            // Read error body
            String errorBody = new String(response.body().readAllBytes());
            logger.warn("Thumbnail download failed for {}: {} {}", dropboxPath, response.statusCode(), errorBody);
            return -1;
        }

        Files.createDirectories(outputPath.getParent());
        try (InputStream in = response.body()) {
            Files.copy(in, outputPath, StandardCopyOption.REPLACE_EXISTING);
        }

        long size = Files.size(outputPath);
        logger.debug("[API] Thumbnail saved: {} ({} bytes)", outputPath.getFileName(), size);
        return size;
    }

    // --- Folder browsing (non-recursive, for folder picker) ---

    /**
     * List immediate subfolders of a path (for folder picker UI).
     */
    public List<String> listSubfolders(String path) throws IOException, InterruptedException {
        JsonObject body = new JsonObject();
        body.addProperty("path", path.isEmpty() ? "" : path);
        body.addProperty("recursive", false);
        body.addProperty("include_media_info", false);

        HttpResponse<String> response = apiPost("/files/list_folder", body);
        JsonObject json = gson.fromJson(response.body(), JsonObject.class);
        JsonArray entries = json.getAsJsonArray("entries");

        List<String> folders = new ArrayList<>();
        for (JsonElement entry : entries) {
            JsonObject obj = entry.getAsJsonObject();
            if (".tag".equals("folder") || "folder".equals(obj.get(".tag").getAsString())) {
                folders.add(obj.get("path_display").getAsString());
            }
        }

        // Handle pagination
        boolean hasMore = json.get("has_more").getAsBoolean();
        String cursor = json.get("cursor").getAsString();
        while (hasMore) {
            JsonObject contBody = new JsonObject();
            contBody.addProperty("cursor", cursor);
            response = apiPost("/files/list_folder/continue", contBody);
            json = gson.fromJson(response.body(), JsonObject.class);
            entries = json.getAsJsonArray("entries");
            for (JsonElement entry : entries) {
                JsonObject obj = entry.getAsJsonObject();
                if ("folder".equals(obj.get(".tag").getAsString())) {
                    folders.add(obj.get("path_display").getAsString());
                }
            }
            hasMore = json.get("has_more").getAsBoolean();
            cursor = json.get("cursor").getAsString();
        }

        return folders;
    }

    /**
     * Get account display name (for UI).
     */
    public String getAccountName() throws IOException, InterruptedException {
        logger.info("[API] Fetching account info...");
        String token = authService.getAccessToken();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(API_BASE + "/users/get_current_account"))
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Failed to get account info: " + response.statusCode());
        }

        JsonObject json = gson.fromJson(response.body(), JsonObject.class);
        JsonObject name = json.getAsJsonObject("name");
        String displayName = name.get("display_name").getAsString();
        logger.info("[API] Account name: {}", displayName);
        return displayName;
    }

    // --- Internal helpers ---

    private HttpResponse<String> apiPost(String endpoint, JsonObject body) throws IOException, InterruptedException {
        String token = authService.getAccessToken();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(API_BASE + endpoint))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(body)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() == 401) {
            // Token expired, try refresh and retry once
            logger.debug("Got 401, attempting token refresh...");
            authService.getAccessToken(); // forces refresh
            token = authService.getAccessToken();

            request = HttpRequest.newBuilder()
                    .uri(URI.create(API_BASE + endpoint))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(body)))
                    .build();
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        }

        if (response.statusCode() == 429) {
            // Rate limited — extract retry-after and wait
            String retryAfter = response.headers().firstValue("Retry-After").orElse("5");
            int waitSeconds = Integer.parseInt(retryAfter);
            logger.warn("Rate limited, waiting {}s...", waitSeconds);
            Thread.sleep(waitSeconds * 1000L);
            return apiPost(endpoint, body); // retry
        }

        if (response.statusCode() != 200) {
            throw new IOException("Dropbox API error " + response.statusCode()
                    + " on " + endpoint + ": " + response.body());
        }

        return response;
    }

    private ListFolderResult parseListResult(String responseBody) {
        JsonObject json = gson.fromJson(responseBody, JsonObject.class);
        JsonArray entries = json.getAsJsonArray("entries");
        String cursor = json.get("cursor").getAsString();
        boolean hasMore = json.get("has_more").getAsBoolean();

        List<DropboxDatabase.DropboxItem> items = new ArrayList<>();
        for (JsonElement entry : entries) {
            JsonObject obj = entry.getAsJsonObject();
            String tag = obj.get(".tag").getAsString();

            // Only process files (skip folders and deleted entries)
            if (!"file".equals(tag)) continue;

            String name = obj.get("name").getAsString();
            String nameLower = name.toLowerCase();

            // Filter to image files only
            boolean isImage = IMAGE_EXTENSIONS.stream().anyMatch(nameLower::endsWith);
            if (!isImage) continue;

            DropboxDatabase.DropboxItem item = new DropboxDatabase.DropboxItem();
            item.dropboxId = obj.get("id").getAsString();
            item.path = obj.get("path_display").getAsString();
            item.name = name;
            item.rev = obj.has("rev") ? obj.get("rev").getAsString() : null;
            item.contentHash = obj.has("content_hash") ? obj.get("content_hash").getAsString() : null;
            item.modified = obj.has("client_modified") ? obj.get("client_modified").getAsString() : null;
            item.size = obj.has("size") ? obj.get("size").getAsLong() : 0;

            // Extract media_info if present
            if (obj.has("media_info")) {
                item.mediaInfoJson = gson.toJson(obj.get("media_info"));
            }

            items.add(item);
        }

        return new ListFolderResult(items, cursor, hasMore);
    }

    // --- Result types ---

    public static class ListFolderResult {
        public final List<DropboxDatabase.DropboxItem> items;
        public final String cursor;
        public final boolean hasMore;

        public ListFolderResult(List<DropboxDatabase.DropboxItem> items, String cursor, boolean hasMore) {
            this.items = items;
            this.cursor = cursor;
            this.hasMore = hasMore;
        }
    }
}
