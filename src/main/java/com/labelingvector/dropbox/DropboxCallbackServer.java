package com.labelingvector.dropbox;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Tiny localhost HTTP server that captures the OAuth2 redirect callback.
 * Starts on port 17462, waits for Dropbox to redirect with ?code=...,
 * extracts the code, shows a success page, and shuts down.
 */
public class DropboxCallbackServer {

    private static final Logger logger = LoggerFactory.getLogger(DropboxCallbackServer.class);

    private static final int DEFAULT_PORT = 17462;
    private static final int TIMEOUT_SECONDS = 120;

    private HttpServer server;
    private final CompletableFuture<String> codeFuture = new CompletableFuture<>();
    private final int port;

    public DropboxCallbackServer() {
        this(DEFAULT_PORT);
    }

    /**
     * Create a callback server on a specific port (useful for testing).
     */
    public DropboxCallbackServer(int port) {
        this.port = port;
    }

    /**
     * Get the port this server listens on.
     */
    public int getPort() {
        return port;
    }

    /**
     * Start the callback server. Call this BEFORE opening the browser.
     */
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/callback", this::handleCallback);
        server.setExecutor(null);
        server.start();
        logger.info("[CALLBACK] Server started on http://127.0.0.1:{}/callback", port);
    }

    /**
     * Wait for the authorization code from the callback.
     * Blocks until the code arrives or timeout (2 minutes).
     *
     * @return the authorization code
     * @throws TimeoutException if the user doesn't authorize within 2 minutes
     */
    public String waitForCode() throws Exception {
        try {
            String code = codeFuture.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            logger.info("[CALLBACK] Authorization code received (length={})", code.length());
            // Delay server shutdown so the browser receives the full success page
            scheduleStop();
            return code;
        } catch (TimeoutException e) {
            logger.warn("[CALLBACK] Timed out waiting for authorization ({}s)", TIMEOUT_SECONDS);
            stop();
            throw new TimeoutException("Authorization timed out. Please try again.");
        }
    }

    /**
     * Schedule server shutdown after a short delay so the HTTP response is fully sent to the browser.
     */
    private void scheduleStop() {
        Thread delayed = new Thread(() -> {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException ignored) {}
            stop();
        }, "callback-server-shutdown");
        delayed.setDaemon(true);
        delayed.start();
    }

    /**
     * Stop the server immediately.
     */
    public void stop() {
        if (server != null) {
            // Delay 1s to allow in-flight HTTP responses to complete
            server.stop(1);
            server = null;
            logger.info("[CALLBACK] Server stopped");
        }
    }

    private void handleCallback(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getQuery();
        logger.debug("[CALLBACK] Received request: {}", exchange.getRequestURI());

        String code = null;
        String error = null;

        if (query != null) {
            for (String param : query.split("&")) {
                String[] kv = param.split("=", 2);
                if (kv.length == 2) {
                    if ("code".equals(kv[0])) {
                        code = java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
                    } else if ("error".equals(kv[0])) {
                        error = java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
                    }
                }
            }
        }

        String html;
        if (code != null) {
            html = SUCCESS_HTML;
            codeFuture.complete(code);
        } else if (error != null) {
            html = ERROR_HTML.replace("{{ERROR}}", escapeHtml(error));
            codeFuture.completeExceptionally(new IOException("Authorization denied: " + error));
        } else {
            html = ERROR_HTML.replace("{{ERROR}}", "No authorization code received");
            codeFuture.completeExceptionally(new IOException("No authorization code in callback"));
        }

        byte[] response = html.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
        exchange.sendResponseHeaders(200, response.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(response);
        }
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static final String SUCCESS_HTML = """
            <!DOCTYPE html>
            <html>
            <head><title>Dropbox Connected</title></head>
            <body style="font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', sans-serif;
                         display: flex; justify-content: center; align-items: center; height: 100vh;
                         margin: 0; background: #f5f5f5;">
              <div style="text-align: center; padding: 40px; background: white; border-radius: 12px;
                          box-shadow: 0 2px 10px rgba(0,0,0,0.1);">
                <div style="font-size: 48px; margin-bottom: 16px;">&#10003;</div>
                <h1 style="color: #0061fe; margin: 0 0 8px 0;">Connected!</h1>
                <p style="color: #666; margin: 0;">You can close this tab and return to the app.</p>
              </div>
            </body>
            </html>
            """;

    private static final String ERROR_HTML = """
            <!DOCTYPE html>
            <html>
            <head><title>Dropbox Error</title></head>
            <body style="font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', sans-serif;
                         display: flex; justify-content: center; align-items: center; height: 100vh;
                         margin: 0; background: #f5f5f5;">
              <div style="text-align: center; padding: 40px; background: white; border-radius: 12px;
                          box-shadow: 0 2px 10px rgba(0,0,0,0.1);">
                <div style="font-size: 48px; margin-bottom: 16px;">&#10007;</div>
                <h1 style="color: #d32f2f; margin: 0 0 8px 0;">Authorization Failed</h1>
                <p style="color: #666; margin: 0;">{{ERROR}}</p>
                <p style="color: #999; margin-top: 12px; font-size: 14px;">Please close this tab and try again in the app.</p>
              </div>
            </body>
            </html>
            """;
}
