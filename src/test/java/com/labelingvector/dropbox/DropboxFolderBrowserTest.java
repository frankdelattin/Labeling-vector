package com.labelingvector.dropbox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for DropboxFolderBrowser data model (FolderEntry).
 * UI tests are not included since they require a JavaFX runtime.
 * These tests verify the FolderEntry data class behavior.
 */
class DropboxFolderBrowserTest {

    @Test
    void testFolderEntryNormal() {
        DropboxFolderBrowser.FolderEntry entry = new DropboxFolderBrowser.FolderEntry("Photos", "/Photos");
        assertEquals("Photos", entry.displayName);
        assertEquals("/Photos", entry.path);
        assertFalse(entry.isPlaceholder(), "Normal entry should not be a placeholder");
        assertFalse(entry.isLoading(), "Normal entry should not be loading");
        assertEquals("Photos", entry.toString());
    }

    @Test
    void testFolderEntryPlaceholder() {
        DropboxFolderBrowser.FolderEntry placeholder = DropboxFolderBrowser.FolderEntry.placeholder();
        assertTrue(placeholder.isPlaceholder(), "Placeholder should be identified as such");
        assertFalse(placeholder.isLoading(), "Placeholder should not be loading");
        assertEquals("", placeholder.path, "Placeholder should have empty path");
    }

    @Test
    void testFolderEntryLoading() {
        DropboxFolderBrowser.FolderEntry loading = DropboxFolderBrowser.FolderEntry.loading();
        assertFalse(loading.isPlaceholder(), "Loading should not be a placeholder");
        assertTrue(loading.isLoading(), "Loading should be identified as such");
        assertEquals("Loading...", loading.displayName);
        assertEquals("", loading.path, "Loading should have empty path");
    }

    @Test
    void testFolderEntryWithNestedPath() {
        DropboxFolderBrowser.FolderEntry entry = new DropboxFolderBrowser.FolderEntry(
                "Camera Uploads", "/Private/Photos/Camera Uploads");
        assertEquals("Camera Uploads", entry.displayName);
        assertEquals("/Private/Photos/Camera Uploads", entry.path);
    }

    @Test
    void testFolderEntryRootPath() {
        DropboxFolderBrowser.FolderEntry entry = new DropboxFolderBrowser.FolderEntry("Dropbox", "");
        assertEquals("Dropbox", entry.displayName);
        assertEquals("", entry.path, "Root entry should have empty path");
        assertFalse(entry.isPlaceholder());
        assertFalse(entry.isLoading());
    }

    @Test
    void testFolderEntryToString() {
        DropboxFolderBrowser.FolderEntry entry = new DropboxFolderBrowser.FolderEntry("My Folder", "/My Folder");
        assertEquals("My Folder", entry.toString(), "toString should return displayName");

        DropboxFolderBrowser.FolderEntry loading = DropboxFolderBrowser.FolderEntry.loading();
        assertEquals("Loading...", loading.toString());
    }
}
