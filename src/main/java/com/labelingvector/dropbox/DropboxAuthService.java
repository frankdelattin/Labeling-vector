package com.labelingvector.dropbox;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Properties;

/**
 * Dropbox OAuth2 PKCE authentication for desktop apps.
 * No client secret needed — uses code_verifier/code_challenge.
 * Token is persisted to a local file for reuse across sessions.
 */
public class DropboxAuthService {

    private static final Logger logger = LoggerFactory.getLogger(DropboxAuthService.class);

    // Dropbox app credentials — register at https://www.dropbox.com/developers/apps
    // Scopes: files.metadata.read, files.content.read
    private static final String APP_KEY = "qg5zn1oh3ustdny";
    private static final String REDIRECT_URI = "http://localhost:17462/callback";
    private static final String AUTH_URL = "https://www.dropbox.com/oauth2/authorize";
    private static final String TOKEN_URL = "https://api.dropboxapi.com/oauth2/token";

    private static final Path TOKEN_DIR = Path.of(System.getProperty("user.home"),
            ".labeling-vector");
    private static final String TOKEN_PREFIX = "dropbox_token_";
    private static final String TOKEN_SUFFIX = ".properties";

    private final HttpClient httpClient;
    private final Gson gson = new Gson();

    private String accessToken;
    private String refreshToken;
    private Instant tokenExpiry;
    private String codeVerifier;
    private final String accountId;
    private final Path tokenFile;

    /**
     * Create an auth service for a specific Dropbox account.
     * @param accountId user-provided identifier (e.g. email). Used to key the token file.
     */
    public DropboxAuthService(String accountId) {
        this.httpClient = HttpClient.newBuilder().build();
        this.accountId = accountId;
        String safeId = accountId.replaceAll("[^a-zA-Z0-9@._-]", "_");
        this.tokenFile = TOKEN_DIR.resolve(TOKEN_PREFIX + safeId + TOKEN_SUFFIX);
        logger.info("[AUTH] Created auth service for account '{}' (token file: {})", accountId, tokenFile.getFileName());
    }

    /**
     * @deprecated Use DropboxAuthService(String accountId) for multi-account support.
     */
    @Deprecated
    public DropboxAuthService() {
        this("default");
    }

    /**
     * Get the account identifier this auth service was created for.
     */
    public String getAccountId() {
        return accountId;
    }

    /**
     * List all saved Dropbox account identifiers on this machine.
     * Returns the account IDs (extracted from token filenames).
     */
    public static java.util.List<String> listSavedAccounts() {
        java.util.List<String> accounts = new java.util.ArrayList<>();
        try {
            if (Files.exists(TOKEN_DIR)) {
                Files.list(TOKEN_DIR)
                        .filter(p -> p.getFileName().toString().startsWith(TOKEN_PREFIX)
                                && p.getFileName().toString().endsWith(TOKEN_SUFFIX))
                        .forEach(p -> {
                            String name = p.getFileName().toString();
                            String id = name.substring(TOKEN_PREFIX.length(),
                                    name.length() - TOKEN_SUFFIX.length());
                            if (!id.isEmpty()) accounts.add(id);
                        });
            }
        } catch (IOException e) {
            logger.warn("[AUTH] Failed to list saved accounts: {}", e.getMessage());
        }
        logger.debug("[AUTH] Found {} saved accounts: {}", accounts.size(), accounts);
        return accounts;
    }

    /**
     * Check if we have a valid (or refreshable) token.
     */
    public boolean isAuthenticated() {
        logger.debug("[AUTH] Checking authentication status...");
        if (accessToken != null && tokenExpiry != null && Instant.now().isBefore(tokenExpiry)) {
            logger.debug("[AUTH] Valid token found (expires: {})", tokenExpiry);
            return true;
        }
        // Try loading from disk
        if (accessToken == null) {
            logger.debug("[AUTH] No token in memory, trying disk...");
            loadToken();
        }
        // Try refreshing if we have a refresh token
        if (refreshToken != null && (accessToken == null || Instant.now().isAfter(tokenExpiry))) {
            try {
                refreshAccessToken();
                return true;
            } catch (Exception e) {
                logger.warn("Token refresh failed: {}", e.getMessage());
            }
        }
        return accessToken != null && tokenExpiry != null && Instant.now().isBefore(tokenExpiry);
    }

    /**
     * Get the current access token, refreshing if needed.
     */
    public String getAccessToken() throws IOException, InterruptedException {
        if (accessToken != null && tokenExpiry != null && Instant.now().isBefore(tokenExpiry.minusSeconds(60))) {
            return accessToken;
        }
        if (refreshToken != null) {
            refreshAccessToken();
            return accessToken;
        }
        throw new IllegalStateException("Not authenticated. Call startAuth() first.");
    }

    /**
     * Generate the authorization URL for the user to visit (manual code paste fallback).
     * Returns the URL to open in a browser.
     */
    public String getAuthorizationUrl() {
        logger.info("[AUTH] Generating authorization URL (PKCE, no redirect)...");
        codeVerifier = generateCodeVerifier();
        String codeChallenge = generateCodeChallenge(codeVerifier);
        logger.debug("[AUTH] Code verifier length={}, challenge={}", codeVerifier.length(), codeChallenge.substring(0, 8) + "...");

        return AUTH_URL
                + "?client_id=" + APP_KEY
                + "&response_type=code"
                + "&code_challenge=" + codeChallenge
                + "&code_challenge_method=S256"
                + "&token_access_type=offline";
    }

    /**
     * Generate the authorization URL WITH redirect_uri so the browser auto-redirects
     * to our localhost callback server. This is the preferred flow.
     */
    public String getAuthorizationUrlWithRedirect() {
        logger.info("[AUTH] Generating authorization URL (PKCE + redirect)...");
        codeVerifier = generateCodeVerifier();
        String codeChallenge = generateCodeChallenge(codeVerifier);
        logger.debug("[AUTH] Code verifier length={}, challenge={}", codeVerifier.length(), codeChallenge.substring(0, 8) + "...");

        return AUTH_URL
                + "?client_id=" + APP_KEY
                + "&response_type=code"
                + "&redirect_uri=" + URLEncoder.encode(REDIRECT_URI, StandardCharsets.UTF_8)
                + "&code_challenge=" + codeChallenge
                + "&code_challenge_method=S256"
                + "&token_access_type=offline";
    }

    /**
     * Exchange the authorization code for tokens.
     */
    public void exchangeCode(String authCode) throws IOException, InterruptedException {
        logger.info("[AUTH] Exchanging authorization code (length={})...", authCode.trim().length());
        if (codeVerifier == null) {
            throw new IllegalStateException("Call getAuthorizationUrl() first");
        }

        String body = "code=" + URLEncoder.encode(authCode.trim(), StandardCharsets.UTF_8)
                + "&grant_type=authorization_code"
                + "&client_id=" + APP_KEY
                + "&code_verifier=" + codeVerifier
                + "&redirect_uri=" + URLEncoder.encode(REDIRECT_URI, StandardCharsets.UTF_8);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(TOKEN_URL))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            logger.error("[AUTH] Token exchange failed: HTTP {} — {}", response.statusCode(), response.body());
            throw new IOException("Token exchange failed (" + response.statusCode() + "): " + response.body());
        }

        JsonObject json = gson.fromJson(response.body(), JsonObject.class);
        accessToken = json.get("access_token").getAsString();
        refreshToken = json.has("refresh_token") ? json.get("refresh_token").getAsString() : null;
        int expiresIn = json.has("expires_in") ? json.get("expires_in").getAsInt() : 14400;
        tokenExpiry = Instant.now().plusSeconds(expiresIn);

        saveToken();
        codeVerifier = null;
        logger.info("[AUTH] Authentication successful! Token expires in {}s, refresh_token={}", expiresIn, refreshToken != null ? "present" : "absent");
    }

    /**
     * Refresh the access token using the refresh token.
     */
    private void refreshAccessToken() throws IOException, InterruptedException {
        logger.debug("Refreshing Dropbox access token...");

        String body = "grant_type=refresh_token"
                + "&refresh_token=" + URLEncoder.encode(refreshToken, StandardCharsets.UTF_8)
                + "&client_id=" + APP_KEY;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(TOKEN_URL))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            throw new IOException("Token refresh failed (" + response.statusCode() + "): " + response.body());
        }

        JsonObject json = gson.fromJson(response.body(), JsonObject.class);
        accessToken = json.get("access_token").getAsString();
        int expiresIn = json.has("expires_in") ? json.get("expires_in").getAsInt() : 14400;
        tokenExpiry = Instant.now().plusSeconds(expiresIn);

        saveToken();
        logger.info("Dropbox token refreshed (expires in {}s)", expiresIn);
    }

    /**
     * Disconnect: clear tokens from memory and disk.
     */
    public void disconnect() {
        logger.info("[AUTH] Disconnecting — clearing all tokens");
        accessToken = null;
        refreshToken = null;
        tokenExpiry = null;
        try {
            Files.deleteIfExists(tokenFile);
        } catch (IOException e) {
            logger.warn("Failed to delete token file: {}", e.getMessage());
        }
        logger.info("Dropbox disconnected");
    }

    // --- Token persistence ---

    private void saveToken() {
        try {
            Files.createDirectories(tokenFile.getParent());
            Properties props = new Properties();
            if (accessToken != null) props.setProperty("access_token", accessToken);
            if (refreshToken != null) props.setProperty("refresh_token", refreshToken);
            if (tokenExpiry != null) props.setProperty("token_expiry", tokenExpiry.toString());
            try (OutputStream out = Files.newOutputStream(tokenFile)) {
                props.store(out, "Dropbox OAuth tokens for " + accountId);
            }
            logger.debug("Token saved to {}", tokenFile);
        } catch (IOException e) {
            logger.error("Failed to save token: {}", e.getMessage());
        }
    }

    private void loadToken() {
        if (!Files.exists(tokenFile)) return;
        try {
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(tokenFile)) {
                props.load(in);
            }
            accessToken = props.getProperty("access_token");
            refreshToken = props.getProperty("refresh_token");
            String expiry = props.getProperty("token_expiry");
            if (expiry != null) tokenExpiry = Instant.parse(expiry);
            logger.debug("Token loaded from disk (expires: {})", tokenExpiry);
        } catch (Exception e) {
            logger.warn("Failed to load token: {}", e.getMessage());
        }
    }

    // --- PKCE helpers ---

    private static String generateCodeVerifier() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String generateCodeChallenge(String verifier) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }
}
