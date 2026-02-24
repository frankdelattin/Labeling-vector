package com.labelingvector.dropbox;

import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.scene.control.*;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Optional;

/**
 * JavaFX TreeView-based folder browser for Dropbox.
 * Shows folders in a tree structure with lazy loading on expand.
 * The user navigates and selects a folder, which is returned as a path string.
 */
public class DropboxFolderBrowser {

    private static final Logger logger = LoggerFactory.getLogger(DropboxFolderBrowser.class);

    private final DropboxApiClient apiClient;

    public DropboxFolderBrowser(DropboxApiClient apiClient) {
        this.apiClient = apiClient;
        logger.debug("[FOLDER-BROWSER] Created DropboxFolderBrowser instance");
    }

    /**
     * Show the folder browser dialog and return the selected folder path, or empty if cancelled.
     * Must be called on the JavaFX Application Thread.
     */
    public Optional<String> showAndWait(Window owner) {
        logger.info("[FOLDER-BROWSER] Opening folder browser dialog");
        long startTime = System.currentTimeMillis();

        // Create the tree root
        TreeItem<FolderEntry> root = new TreeItem<>(new FolderEntry("Dropbox", ""));
        root.setExpanded(true);
        loadChildren(root);

        TreeView<FolderEntry> treeView = new TreeView<>(root);
        treeView.setPrefHeight(400);
        treeView.setPrefWidth(450);
        treeView.setCellFactory(tv -> new FolderTreeCell());

        // Build dialog
        Dialog<String> dialog = new Dialog<>();
        dialog.setTitle("Select Dropbox Folder");
        dialog.setHeaderText("Choose a folder to process");
        dialog.initOwner(owner);
        dialog.setResizable(true);

        ButtonType selectButton = new ButtonType("Select", ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(selectButton, ButtonType.CANCEL);

        // Disable select button until a non-empty-path folder is selected
        dialog.getDialogPane().lookupButton(selectButton).setDisable(true);
        treeView.getSelectionModel().selectedItemProperty().addListener((obs, old, sel) -> {
            boolean valid = sel != null && sel.getValue() != null
                    && !sel.getValue().path.isEmpty()
                    && !sel.getValue().isPlaceholder()
                    && !sel.getValue().isLoading();
            dialog.getDialogPane().lookupButton(selectButton).setDisable(!valid);
            if (valid) {
                logger.debug("[FOLDER-BROWSER] Selected: '{}'", sel.getValue().path);
            }
        });

        // Double-click to select
        treeView.setOnMouseClicked(event -> {
            if (event.getClickCount() == 2) {
                TreeItem<FolderEntry> sel = treeView.getSelectionModel().getSelectedItem();
                if (sel != null && !sel.getValue().path.isEmpty()) {
                    logger.info("[FOLDER-BROWSER] Double-click selected: '{}'", sel.getValue().path);
                    dialog.setResult(sel.getValue().path);
                    dialog.close();
                }
            }
        });

        Label hint = new Label("Double-click a folder or select and click 'Select'");
        hint.setStyle("-fx-font-size: 11px; -fx-text-fill: #888;");

        VBox content = new VBox(8, treeView, hint);
        content.setPadding(new Insets(10));
        dialog.getDialogPane().setContent(content);

        dialog.setResultConverter(button -> {
            if (button == selectButton) {
                TreeItem<FolderEntry> sel = treeView.getSelectionModel().getSelectedItem();
                if (sel != null) {
                    return sel.getValue().path;
                }
            }
            return null;
        });

        logger.debug("[FOLDER-BROWSER] Dialog built in {}ms, showing...", System.currentTimeMillis() - startTime);
        Optional<String> result = dialog.showAndWait();
        long elapsed = System.currentTimeMillis() - startTime;
        logger.info("[FOLDER-BROWSER] Dialog closed after {}ms. User selected: {}",
                elapsed, result.orElse("(cancelled)"));
        return result.filter(s -> s != null && !s.isEmpty());
    }

    /**
     * Load child folders for a tree item (async on background thread, updates UI on FX thread).
     * Attaches an expandedProperty listener to each child for lazy loading on expand.
     */
    private void loadChildren(TreeItem<FolderEntry> parent) {
        String parentPath = parent.getValue().path;
        logger.info("[FOLDER-BROWSER] Loading subfolders for: '{}'", parentPath);
        long startTime = System.currentTimeMillis();

        // Show loading indicator
        parent.getChildren().clear();
        TreeItem<FolderEntry> loadingItem = new TreeItem<>(FolderEntry.loading());
        parent.getChildren().add(loadingItem);

        Thread loader = new Thread(() -> {
            try {
                List<String> subfolders = apiClient.listSubfolders(parentPath);
                long apiTime = System.currentTimeMillis() - startTime;
                logger.info("[FOLDER-BROWSER] API returned {} subfolders for '{}' in {}ms",
                        subfolders.size(), parentPath, apiTime);

                Platform.runLater(() -> {
                    parent.getChildren().clear();
                    if (subfolders.isEmpty()) {
                        logger.debug("[FOLDER-BROWSER] '{}' has no subfolders", parentPath);
                        TreeItem<FolderEntry> empty = new TreeItem<>(new FolderEntry("(no subfolders)", ""));
                        parent.getChildren().add(empty);
                    } else {
                        for (String folderPath : subfolders) {
                            String name = folderPath.substring(folderPath.lastIndexOf('/') + 1);
                            TreeItem<FolderEntry> child = new TreeItem<>(new FolderEntry(name, folderPath));
                            // Add placeholder so the expand arrow shows
                            child.getChildren().add(new TreeItem<>(FolderEntry.placeholder()));
                            // Lazy load: when user expands this node, load its children
                            attachLazyLoader(child);
                            parent.getChildren().add(child);
                        }
                        logger.debug("[FOLDER-BROWSER] Populated {} child nodes for '{}'",
                                subfolders.size(), parentPath);
                    }
                });
            } catch (Exception e) {
                long apiTime = System.currentTimeMillis() - startTime;
                logger.error("[FOLDER-BROWSER] Failed to list subfolders for '{}' after {}ms: {}",
                        parentPath, apiTime, e.getMessage());
                Platform.runLater(() -> {
                    parent.getChildren().clear();
                    TreeItem<FolderEntry> errorItem = new TreeItem<>(
                            new FolderEntry("Error: " + e.getMessage(), ""));
                    parent.getChildren().add(errorItem);
                });
            }
        }, "dropbox-folder-browser");
        loader.setDaemon(true);
        loader.start();
    }

    /**
     * Attach an expandedProperty listener to a tree item for lazy loading.
     * When expanded for the first time (placeholder child present), triggers loadChildren.
     */
    private void attachLazyLoader(TreeItem<FolderEntry> item) {
        item.expandedProperty().addListener((obs, wasExpanded, isExpanded) -> {
            if (isExpanded && item.getChildren().size() == 1
                    && item.getChildren().get(0).getValue() != null
                    && item.getChildren().get(0).getValue().isPlaceholder()) {
                logger.debug("[FOLDER-BROWSER] Lazy-loading triggered for: '{}'", item.getValue().path);
                loadChildren(item);
            }
        });
    }

    // --- Data model ---

    static class FolderEntry {
        final String displayName;
        final String path;
        private final boolean placeholder;
        private final boolean loading;

        FolderEntry(String displayName, String path) {
            this.displayName = displayName;
            this.path = path;
            this.placeholder = false;
            this.loading = false;
        }

        private FolderEntry(String displayName, String path, boolean placeholder, boolean loading) {
            this.displayName = displayName;
            this.path = path;
            this.placeholder = placeholder;
            this.loading = loading;
        }

        static FolderEntry placeholder() {
            return new FolderEntry("", "", true, false);
        }

        static FolderEntry loading() {
            return new FolderEntry("Loading...", "", false, true);
        }

        boolean isPlaceholder() {
            return placeholder;
        }

        boolean isLoading() {
            return loading;
        }

        @Override
        public String toString() {
            return displayName;
        }
    }

    // --- Custom tree cell ---

    private static class FolderTreeCell extends TreeCell<FolderEntry> {
        @Override
        protected void updateItem(FolderEntry item, boolean empty) {
            super.updateItem(item, empty);
            if (empty || item == null) {
                setText(null);
                setGraphic(null);
                setStyle("");
            } else if (item.isLoading()) {
                setText("Loading...");
                setStyle("-fx-font-style: italic; -fx-text-fill: #888;");
            } else if (item.isPlaceholder()) {
                setText(null);
                setStyle("");
            } else if (item.path.isEmpty() && !item.displayName.equals("Dropbox")) {
                setText(item.displayName);
                setStyle("-fx-font-style: italic; -fx-text-fill: #aaa;");
            } else {
                setText("\uD83D\uDCC1 " + item.displayName);
                setStyle("-fx-font-size: 13px;");
            }
        }
    }
}
