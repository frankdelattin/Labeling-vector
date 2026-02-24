package com.labelingvector.dropbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for DropboxCallbackServer — the localhost OAuth redirect handler.
 * Each test uses a unique port to avoid bind conflicts between tests.
 */
class DropboxCallbackServerTest {

    private static final AtomicInteger portCounter = new AtomicInteger(18100);
    private final HttpClient httpClient = HttpClient.newBuilder().build();

    private int nextPort() {
        return portCounter.getAndIncrement();
    }

    private String callbackUrl(int port) {
        return "http://127.0.0.1:" + port + "/callback";
    }

    @Test
    @Timeout(10)
    void testSuccessfulCodeCapture() throws Exception {
        int port = nextPort();
        DropboxCallbackServer server = new DropboxCallbackServer(port);
        server.start();
        assertEquals(port, server.getPort());

        String testCode = "test_auth_code_abc123";

        CompletableFuture<String> codeFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return server.waitForCode();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });

        Thread.sleep(200);
        HttpResponse<String> response = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(callbackUrl(port) + "?code=" + testCode))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), "Callback should return 200");
        assertTrue(response.body().contains("Connected"), "Response should show success page");

        String capturedCode = codeFuture.get(5, TimeUnit.SECONDS);
        assertEquals(testCode, capturedCode, "Captured code should match the one sent");
    }

    @Test
    @Timeout(10)
    void testErrorCallback() throws Exception {
        int port = nextPort();
        DropboxCallbackServer server = new DropboxCallbackServer(port);
        server.start();

        CompletableFuture<String> codeFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return server.waitForCode();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });

        Thread.sleep(200);
        HttpResponse<String> response = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(callbackUrl(port) + "?error=access_denied"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), "Error callback should still return 200 (with error page)");
        assertTrue(response.body().contains("Authorization Failed"), "Response should show error page");

        ExecutionException ex = assertThrows(ExecutionException.class,
                () -> codeFuture.get(5, TimeUnit.SECONDS),
                "Error callback should cause an exception");
        assertTrue(ex.getCause().getMessage().contains("denied"),
                "Exception should mention the error reason");
    }

    @Test
    @Timeout(10)
    void testNoCodeInCallback() throws Exception {
        int port = nextPort();
        DropboxCallbackServer server = new DropboxCallbackServer(port);
        server.start();

        CompletableFuture<String> codeFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return server.waitForCode();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });

        Thread.sleep(200);
        HttpResponse<String> response = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(callbackUrl(port)))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());

        assertThrows(ExecutionException.class,
                () -> codeFuture.get(5, TimeUnit.SECONDS),
                "Missing code should cause an exception");
    }

    @Test
    @Timeout(15)
    void testServerStopsAfterCallback() throws Exception {
        int port = nextPort();
        DropboxCallbackServer server = new DropboxCallbackServer(port);
        server.start();

        CompletableFuture<String> codeFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return server.waitForCode();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });

        Thread.sleep(200);
        httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(callbackUrl(port) + "?code=test123"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        String code = codeFuture.get(5, TimeUnit.SECONDS);
        assertEquals("test123", code);

        // Wait for the server.stop(1) delay to complete
        Thread.sleep(2000);

        // Server should be stopped now — a second request should fail
        assertThrows(Exception.class, () -> httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(callbackUrl(port) + "?code=test456"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString()),
                "Server should be stopped after callback is processed");
    }

    @Test
    @Timeout(10)
    void testManualStop() throws Exception {
        int port = nextPort();
        DropboxCallbackServer server = new DropboxCallbackServer(port);
        server.start();

        // Stop manually
        server.stop();

        // Wait for shutdown
        Thread.sleep(500);

        // Should no longer be reachable
        assertThrows(Exception.class, () -> httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(callbackUrl(port) + "?code=test"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString()),
                "Server should not be reachable after stop()");
    }

    @Test
    @Timeout(10)
    void testCodeWithSpecialCharacters() throws Exception {
        int port = nextPort();
        DropboxCallbackServer server = new DropboxCallbackServer(port);
        server.start();

        // URL-encoded special chars: %2F → /, %3D → =
        String testCode = "abc%2F123%3Dxyz";

        CompletableFuture<String> codeFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return server.waitForCode();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });

        Thread.sleep(200);
        httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(callbackUrl(port) + "?code=" + testCode))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        String capturedCode = codeFuture.get(5, TimeUnit.SECONDS);
        assertEquals("abc/123=xyz", capturedCode, "URL-encoded characters should be decoded");
    }

    @Test
    void testDefaultPortIs17462() {
        DropboxCallbackServer server = new DropboxCallbackServer();
        assertEquals(17462, server.getPort(), "Default port should be 17462");
    }
}
