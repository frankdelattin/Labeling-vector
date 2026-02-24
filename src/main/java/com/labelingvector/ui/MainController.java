package com.labelingvector.ui;

import com.labelingvector.clip.ClipModel;
import com.labelingvector.clip.TextEmbeddings;
import com.labelingvector.dropbox.*;
import com.labelingvector.model.Cluster;
import com.labelingvector.model.Photo;
import com.labelingvector.service.*;
import com.labelingvector.service.ClusterDescriptionService;
import com.labelingvector.util.ExifUtils;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.concurrent.Task;
import javafx.fxml.FXML;
import javafx.scene.control.*;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Main controller for the Labeling-vector application.
 */
public class MainController {
    
    private static final Logger logger = LoggerFactory.getLogger(MainController.class);
    
    @FXML private TextField folderPathField;
    @FXML private Button browseButton;
    @FXML private Button loadButton;
    @FXML private ListView<Cluster> clusterListView;
    @FXML private Label statusLabel;
    @FXML private ProgressBar progressBar;
    @FXML private Button runButton;
    @FXML private Slider tagsThresholdSlider;
    @FXML private Slider scenesThresholdSlider;
    @FXML private Slider objectsThresholdSlider;
    @FXML private Slider activitiesThresholdSlider;
    @FXML private Slider propertiesThresholdSlider;
    @FXML private Label tagsThresholdLabel;
    @FXML private Label scenesThresholdLabel;
    @FXML private Label objectsThresholdLabel;
    @FXML private Label activitiesThresholdLabel;
    @FXML private Label propertiesThresholdLabel;
    @FXML private CheckBox useCropsCheckbox;
    @FXML private CheckBox writeXmpCheckbox;
    @FXML private CheckBox writeJsonCheckbox;
    @FXML private Button runSequenceButton;
    @FXML private TitledPane settingsPane;
    @FXML private FlowPane photoFlowPane;
    @FXML private ScrollPane photoScrollPane;
    @FXML private Label photoGridTitle;
    @FXML private Label photoGridCount;
    @FXML private Spinner<Integer> timeGapSpinner;
    @FXML private Spinner<Integer> geoDistanceSpinner;
    @FXML private Spinner<Integer> minPhotosSpinner;
    @FXML private Button dropboxButton;
    @FXML private Label dropboxStatusLabel;
    
    private Stage stage;
    private ClipModel clipModel;
    private TextEmbeddings textEmbeddings;
    private LabelingService labelingService;
    private ClusteringService clusteringService;
    private MetadataWriterService metadataWriter;
    private ClusterDescriptionService clusterDescriber;
    private ClusterCacheService clusterCacheService;
    private ThumbnailCacheService thumbnailCacheService;
    private ObservableList<Cluster> clusters;
    private List<Photo> photos;
    private Path currentPhotoFolder;
    private boolean modelInitialized = false;
    private boolean sequenceRunning = false;
    private boolean loadedFromCache = false;
    private List<PhotoTile> currentTiles = new ArrayList<>();
    
    // Dropbox integration
    private DropboxAuthService dropboxAuth;
    private DropboxApiClient dropboxApi;
    private DropboxDatabase dropboxDb;
    private DropboxSyncService dropboxSync;
    private DropboxPipelineAdapter dropboxPipeline;
    private boolean dropboxConnected = false;
    
    @FXML
    public void initialize() {
        logger.info("Initializing MainController");
        
        clusters = FXCollections.observableArrayList();
        clusterListView.setItems(clusters);
        clusterListView.setCellFactory(lv -> new ClusterListCell());
        
        clusterListView.getSelectionModel().selectedItemProperty().addListener(
            (obs, oldCluster, newCluster) -> onClusterSelected(newCluster));
        
        clusteringService = new ClusteringService();
        metadataWriter = new MetadataWriterService();
        clusterDescriber = new ClusterDescriptionService();
        clusterCacheService = new ClusterCacheService();
        thumbnailCacheService = new ThumbnailCacheService(clusterCacheService);
        
        setupClusterSpinners();
        setupThresholdSliders();
        
        progressBar.setVisible(false);
        runButton.setDisable(true);
        runSequenceButton.setDisable(true);
        
        statusLabel.setText("Select a folder to begin");
    }
    
    private void setupClusterSpinners() {
        timeGapSpinner.setValueFactory(
            new SpinnerValueFactory.IntegerSpinnerValueFactory(1, 48, 2));
        geoDistanceSpinner.setValueFactory(
            new SpinnerValueFactory.IntegerSpinnerValueFactory(1, 100, 5));
        minPhotosSpinner.setValueFactory(
            new SpinnerValueFactory.IntegerSpinnerValueFactory(1, 200, 15));
    }
    
    private void applyClusterSettings() {
        int hours = timeGapSpinner.getValue();
        int km = geoDistanceSpinner.getValue();
        int minPhotos = minPhotosSpinner.getValue();
        
        clusteringService.setMaxGap(Duration.ofHours(hours));
        clusteringService.setMaxGeoDistanceKm(km);
        clusteringService.setMinPhotosPerCluster(minPhotos);
        
        logger.info("Cluster settings: time gap={}h, geo distance={}km, min photos={}", hours, km, minPhotos);
    }
    
    private void setupThresholdSliders() {
        setupSlider(tagsThresholdSlider, tagsThresholdLabel, 0.25);
        setupSlider(scenesThresholdSlider, scenesThresholdLabel, 0.24);
        setupSlider(objectsThresholdSlider, objectsThresholdLabel, 0.27);
        setupSlider(activitiesThresholdSlider, activitiesThresholdLabel, 0.26);
        setupSlider(propertiesThresholdSlider, propertiesThresholdLabel, 0.24);
    }
    
    private void setupSlider(Slider slider, Label label, double defaultValue) {
        if (slider != null && label != null) {
            slider.setValue(defaultValue);
            label.setText(String.format("%.2f", defaultValue));
            slider.valueProperty().addListener((obs, old, val) -> 
                label.setText(String.format("%.2f", val.doubleValue())));
        }
    }
    
    public void setStage(Stage stage) {
        this.stage = stage;
    }
    
    @FXML
    private void onBrowse() {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle("Select Photo Folder");
        File dir = chooser.showDialog(stage);
        
        if (dir != null) {
            folderPathField.setText(dir.getAbsolutePath());
            logger.info("Selected folder: {}", dir.getAbsolutePath());
        }
    }
    
    @FXML
    private void onDropboxConnect() {
        logger.info("[DROPBOX-UI] ========== onDropboxConnect clicked ==========");
        if (dropboxConnected) {
            logger.info("[DROPBOX-UI] Already connected, showing options dialog");
            // Already connected — offer to sync or disconnect
            Alert choice = new Alert(Alert.AlertType.CONFIRMATION);
            choice.setTitle("Dropbox Connected");
            choice.setHeaderText("Dropbox is connected.");
            choice.setContentText("Choose an action:");
            ButtonType syncBtn = new ButtonType("Sync & Process");
            ButtonType disconnectBtn = new ButtonType("Disconnect");
            ButtonType cancelBtn = new ButtonType("Cancel", ButtonBar.ButtonData.CANCEL_CLOSE);
            choice.getButtonTypes().setAll(syncBtn, disconnectBtn, cancelBtn);
            choice.showAndWait().ifPresent(response -> {
                if (response == syncBtn) {
                    runDropboxSync();
                } else if (response == disconnectBtn) {
                    disconnectDropbox();
                }
            });
            return;
        }

        // Prompt user for Dropbox account (supports multiple accounts on same machine)
        String accountId = promptDropboxAccount();
        if (accountId == null || accountId.isBlank()) {
            logger.info("[DROPBOX-UI] Account selection cancelled");
            return;
        }

        dropboxAuth = new DropboxAuthService(accountId);
        logger.info("[DROPBOX-UI] Created DropboxAuthService for account: {}", accountId);

        // Check if we already have a valid token for this account
        if (dropboxAuth.isAuthenticated()) {
            logger.info("[DROPBOX-UI] Already have valid token for '{}', skipping OAuth flow", accountId);
            onDropboxAuthenticated();
            return;
        }

        // Start OAuth flow with localhost callback server (seamless — no code paste needed)
        logger.info("[DROPBOX-UI] Starting OAuth PKCE flow with localhost redirect for '{}'...", accountId);
        statusLabel.setText("Waiting for Dropbox authorization in browser...");

        Task<Void> authTask = new Task<>() {
            @Override
            protected Void call() throws Exception {
                DropboxCallbackServer callbackServer = new DropboxCallbackServer();
                try {
                    callbackServer.start();
                    String authUrl = dropboxAuth.getAuthorizationUrlWithRedirect();
                    logger.info("[DROPBOX-UI] Auth URL generated, opening browser...");

                    java.awt.Desktop.getDesktop().browse(java.net.URI.create(authUrl));

                    updateMessage("Waiting for Dropbox authorization in browser...");

                    // Wait for the redirect callback (blocks up to 2 minutes)
                    String code = callbackServer.waitForCode();

                    updateMessage("Exchanging authorization code...");
                    dropboxAuth.exchangeCode(code);
                } catch (Exception e) {
                    callbackServer.stop();
                    throw e;
                }
                return null;
            }
        };
        authTask.setOnSucceeded(e -> onDropboxAuthenticated());
        authTask.setOnFailed(e -> {
            Throwable ex = authTask.getException();
            logger.error("[DROPBOX-UI] Auth failed for '{}'", accountId, ex);
            String msg = ex.getMessage();
            if (msg != null && msg.contains("timed out")) {
                showAlert("Authorization timed out. Please try again.");
            } else {
                showAlert("Dropbox authentication failed: " + msg);
            }
            Platform.runLater(() -> statusLabel.setText("Dropbox auth failed"));
        });
        authTask.messageProperty().addListener((obs, o, n) -> Platform.runLater(() -> statusLabel.setText(n)));
        new Thread(authTask, "dropbox-auth").start();
    }

    /**
     * Prompt user to select an existing Dropbox account or add a new one.
     * Returns the account identifier (email/name), or null if cancelled.
     */
    private String promptDropboxAccount() {
        logger.info("[DROPBOX-UI] Prompting for Dropbox account...");
        List<String> savedAccounts = DropboxAuthService.listSavedAccounts();
        logger.info("[DROPBOX-UI] Found {} saved accounts: {}", savedAccounts.size(), savedAccounts);

        if (savedAccounts.isEmpty()) {
            // No saved accounts — ask for new account email
            TextInputDialog dialog = new TextInputDialog();
            dialog.setTitle("Dropbox Account");
            dialog.setHeaderText("Enter your Dropbox account email");
            dialog.setContentText("Email:");
            dialog.getEditor().setPromptText("user@example.com");
            return dialog.showAndWait().orElse(null);
        }

        // Show saved accounts + option to add new
        ChoiceDialog<String> dialog = new ChoiceDialog<>(savedAccounts.get(0));
        List<String> options = new ArrayList<>(savedAccounts);
        options.add("+ Add new account...");
        dialog.getItems().setAll(options);
        dialog.setTitle("Dropbox Account");
        dialog.setHeaderText("Select a Dropbox account");
        dialog.setContentText("Account:");

        Optional<String> choice = dialog.showAndWait();
        if (choice.isEmpty()) return null;

        String selected = choice.get();
        if (selected.equals("+ Add new account...")) {
            logger.info("[DROPBOX-UI] User chose to add new account");
            TextInputDialog newDialog = new TextInputDialog();
            newDialog.setTitle("New Dropbox Account");
            newDialog.setHeaderText("Enter your Dropbox account email");
            newDialog.setContentText("Email:");
            newDialog.getEditor().setPromptText("user@example.com");
            return newDialog.showAndWait().orElse(null);
        }

        logger.info("[DROPBOX-UI] User selected existing account: '{}'", selected);
        return selected;
    }

    private void onDropboxAuthenticated() {
        logger.info("[DROPBOX-UI] ========== onDropboxAuthenticated ==========");
        dropboxConnected = true;
        dropboxApi = new DropboxApiClient(dropboxAuth);

        Platform.runLater(() -> {
            dropboxButton.setText("Dropbox ✓");
            dropboxButton.getStyleClass().add("dropbox-connected");
        });

        // Try to get account name
        Task<String> nameTask = new Task<>() {
            @Override
            protected String call() throws Exception {
                return dropboxApi.getAccountName();
            }
        };
        nameTask.setOnSucceeded(e -> Platform.runLater(() -> {
            dropboxStatusLabel.setText("Connected: " + nameTask.getValue());
            statusLabel.setText("Dropbox connected as " + nameTask.getValue());
            logger.info("[DROPBOX-UI] Connected as: {}", nameTask.getValue());
        }));
        nameTask.setOnFailed(e -> Platform.runLater(() -> {
            dropboxStatusLabel.setText("Connected");
            statusLabel.setText("Dropbox connected");
            logger.info("[DROPBOX-UI] Connected (name lookup failed)");
        }));
        new Thread(nameTask, "dropbox-name").start();

        // Ask user to pick a folder
        promptDropboxFolder();
    }

    private void promptDropboxFolder() {
        logger.info("[DROPBOX-UI] Opening Dropbox folder browser...");
        Platform.runLater(() -> {
            DropboxFolderBrowser browser = new DropboxFolderBrowser(dropboxApi);
            browser.showAndWait(stage).ifPresent(folderPath -> {
                if (folderPath.isBlank()) return;
                logger.info("[DROPBOX-UI] User selected folder: {}", folderPath);
                folderPathField.setText("[Dropbox] " + folderPath);
                initDropboxDatabase(folderPath);
                runDropboxSyncWithPath(folderPath);
            });
        });
    }

    private void initDropboxDatabase(String dropboxFolderPath) {
        logger.info("[DROPBOX-UI] Initializing database for folder: {}", dropboxFolderPath);
        try {
            Path dbDir = Path.of(System.getProperty("user.home"), ".labeling-vector", "dropbox-cache");
            java.nio.file.Files.createDirectories(dbDir);

            // Use folder name as DB name
            String safeName = dropboxFolderPath.replaceAll("[^a-zA-Z0-9]", "_");
            if (safeName.startsWith("_")) safeName = safeName.substring(1);
            if (safeName.isEmpty()) safeName = "root";

            Path dbPath = dbDir.resolve(safeName + ".db");
            Path thumbDir = dbDir.resolve(safeName + "_thumbs");

            if (dropboxDb != null) dropboxDb.close();
            dropboxDb = new DropboxDatabase(dbPath);
            dropboxDb.open();

            dropboxSync = new DropboxSyncService(dropboxApi, dropboxDb, thumbDir);
            dropboxSync.setProgressCallback(progress -> Platform.runLater(() -> {
                statusLabel.setText(progress.message);
                logger.debug("[DROPBOX-UI] Progress: {}", progress);
                if (progress.total > 0) {
                    double pct = (double)(progress.thumbOk + progress.embedOk + progress.clustered) / (progress.total * 3);
                    progressBar.setProgress(pct);
                }
            }));

            logger.info("[DROPBOX-UI] Database initialized: {}", dbPath);
            logger.info("[DROPBOX-UI] Thumbnail cache dir: {}", thumbDir);
        } catch (Exception e) {
            logger.error("Failed to init Dropbox database", e);
            showAlert("Failed to initialize Dropbox database: " + e.getMessage());
        }
    }

    private void runDropboxSync() {
        logger.info("[DROPBOX-UI] ========== runDropboxSync (re-sync) ==========");
        if (dropboxSync == null || dropboxDb == null) {
            showAlert("Dropbox not initialized. Connect first.");
            return;
        }

        String folderPath;
        try {
            folderPath = dropboxDb.getSyncState("folder_path");
        } catch (Exception e) {
            folderPath = null;
        }

        if (folderPath == null) {
            logger.warn("[DROPBOX-UI] No folder_path in DB, prompting user...");
            promptDropboxFolder();
            return;
        }

        logger.info("[DROPBOX-UI] Re-syncing folder: {}", folderPath);
        startDropboxSyncTask(folderPath);
    }

    private void runDropboxSyncWithPath(String folderPath) {
        logger.info("[DROPBOX-UI] ========== runDropboxSyncWithPath: {} ==========", folderPath);
        if (dropboxSync == null || dropboxDb == null) {
            showAlert("Dropbox not initialized. Connect first.");
            return;
        }
        startDropboxSyncTask(folderPath);
    }

    private void startDropboxSyncTask(String folderPath) {
        progressBar.setVisible(true);
        progressBar.setProgress(-1); // indeterminate
        loadButton.setDisable(true);
        dropboxButton.setDisable(true);

        Task<List<Cluster>> syncTask = new Task<>() {
            @Override
            protected List<Cluster> call() throws Exception {
                // Phase 1: Discover items
                updateMessage("Phase 1/4: Discovering files in Dropbox folder '" + folderPath + "'...");
                int discovered = dropboxSync.discoverItems(folderPath);
                updateMessage("Phase 2/4: Found " + discovered + " images. Downloading thumbnails...");

                // Phase 2: Download thumbnails
                int thumbs = dropboxSync.downloadThumbnails();
                updateMessage("Phase 3/4: Downloaded " + thumbs + " thumbnails. Initializing CLIP model...");

                // Ensure CLIP model is ready
                if (!modelInitialized) {
                    initializeModel();
                }

                // Phase 3: Compute embeddings via pipeline adapter
                updateMessage("Phase 3/4: Computing embeddings (this may take a while)...");
                EventTypeScorer scorer = new EventTypeScorer();
                dropboxPipeline = new DropboxPipelineAdapter(
                        dropboxDb, clipModel, textEmbeddings,
                        labelingService, scorer, clusterDescriber,
                        clusteringService,
                        Path.of(System.getProperty("user.home"), ".labeling-vector", "dropbox-cache"));

                int embeds = dropboxSync.computeEmbeddings(dropboxPipeline.createEmbedder());
                updateMessage("Phase 4/4: Computed " + embeds + " embeddings. Clustering & labeling...");

                // Phase 4: Cluster and label
                List<Cluster> result = dropboxPipeline.clusterAndLabel();
                updateMessage("Done: " + result.size() + " clusters from " + embeds + " photos");
                return result;
            }
        };

        syncTask.messageProperty().addListener((obs, o, n) -> Platform.runLater(() -> {
            statusLabel.setText(n);
            logger.info("[DROPBOX-UI] Sync status: {}", n);
        }));

        syncTask.setOnSucceeded(e -> Platform.runLater(() -> {
            List<Cluster> result = syncTask.getValue();
            clusters.clear();
            clusters.addAll(result);
            progressBar.setVisible(false);
            loadButton.setDisable(false);
            dropboxButton.setDisable(false);
            runButton.setDisable(false);
            runSequenceButton.setDisable(false);
            loadedFromCache = true;
            // Set currentPhotoFolder to the thumbnail cache dir so cache saving works
            currentPhotoFolder = Path.of(System.getProperty("user.home"),
                    ".labeling-vector", "dropbox-cache");
            statusLabel.setText("Dropbox sync complete: " + result.size() + " clusters");
            logger.info("[DROPBOX-UI] Dropbox sync complete: {} clusters, loadedFromCache=true, currentPhotoFolder={}",
                    result.size(), currentPhotoFolder);
        }));

        syncTask.setOnFailed(e -> Platform.runLater(() -> {
            progressBar.setVisible(false);
            loadButton.setDisable(false);
            dropboxButton.setDisable(false);
            Throwable ex = syncTask.getException();
            logger.error("[DROPBOX-UI] Dropbox sync failed", ex);
            statusLabel.setText("Dropbox sync failed: " + ex.getMessage());
            showAlert("Dropbox sync failed:\n" + ex.getMessage());
        }));

        new Thread(syncTask, "dropbox-sync").start();
    }

    private void initializeModel() throws Exception {
        if (modelInitialized) return;
        logger.info("[DROPBOX-UI] Initializing CLIP model for Dropbox pipeline...");
        long start = System.currentTimeMillis();
        clipModel = new ClipModel();
        clipModel.initialize();
        textEmbeddings = new TextEmbeddings();
        textEmbeddings.loadFromResources();
        labelingService = new LabelingService(clipModel, textEmbeddings);
        modelInitialized = true;
        logger.info("[DROPBOX-UI] CLIP model initialized in {}ms", System.currentTimeMillis() - start);
    }

    private void disconnectDropbox() {
        logger.info("[DROPBOX-UI] ========== disconnectDropbox ==========");
        if (dropboxAuth != null) dropboxAuth.disconnect();
        if (dropboxDb != null) dropboxDb.close();
        dropboxConnected = false;
        dropboxAuth = null;
        dropboxApi = null;
        dropboxDb = null;
        dropboxSync = null;
        dropboxPipeline = null;
        Platform.runLater(() -> {
            dropboxButton.setText("Connect Dropbox");
            dropboxButton.getStyleClass().remove("dropbox-connected");
            dropboxStatusLabel.setText("");
            statusLabel.setText("Dropbox disconnected");
            logger.info("[DROPBOX-UI] Disconnected");
        });
    }

    @FXML
    private void onLoad() {
        String folderPath = folderPathField.getText();
        if (folderPath == null || folderPath.isEmpty()) {
            showAlert("Please select a folder first");
            return;
        }
        
        Path path = Path.of(folderPath);
        if (!Files.isDirectory(path)) {
            showAlert("Selected path is not a valid directory");
            return;
        }
        
        currentPhotoFolder = path;
        
        // Check for cached cluster data
        if (clusterCacheService.hasCachedClusters(path)) {
            logger.info("Found cached cluster data for: {}", path);
            Alert choice = new Alert(Alert.AlertType.CONFIRMATION);
            choice.setTitle("Cached Data Found");
            choice.setHeaderText("Previously processed cluster data found.");
            choice.setContentText("Load from cache (instant) or reprocess all photos?");
            
            ButtonType loadCache = new ButtonType("Load Cache");
            ButtonType reprocess = new ButtonType("Reprocess");
            ButtonType cancel = new ButtonType("Cancel", ButtonBar.ButtonData.CANCEL_CLOSE);
            choice.getButtonTypes().setAll(loadCache, reprocess, cancel);
            
            choice.showAndWait().ifPresent(response -> {
                if (response == loadCache) {
                    loadFromCacheAsync(path);
                } else if (response == reprocess) {
                    loadPhotosAsync(path);
                }
            });
        } else {
            loadPhotosAsync(path);
        }
    }
    
    /**
     * Load clusters from the JSON cache. Skips CLIP model initialization since
     * all tag data is already available. Thumbnails load from cache too.
     */
    private void loadFromCacheAsync(Path folderPath) {
        statusLabel.setText("Loading from cache...");
        progressBar.setVisible(true);
        progressBar.setProgress(-1);
        
        Task<List<Cluster>> task = new Task<>() {
            @Override
            protected List<Cluster> call() throws Exception {
                return clusterCacheService.loadClusters(folderPath);
            }
        };
        
        task.setOnSucceeded(e -> {
            List<Cluster> cachedClusters = task.getValue();
            if (cachedClusters.isEmpty()) {
                progressBar.setVisible(false);
                statusLabel.setText("Cache was empty or invalid. Loading photos normally...");
                loadPhotosAsync(folderPath);
                return;
            }
            
            loadedFromCache = true;
            
            // Collect all photos from cached clusters
            photos = cachedClusters.stream()
                .flatMap(c -> c.getPhotos().stream())
                .collect(Collectors.toList());
            
            // Clear label/description/scores/report so they get fully recomputed on Run Sequence
            for (Cluster c : cachedClusters) {
                c.setLabel(null);
                c.setDescription(null);
                c.setEventTypeScores(null);
                c.setNormalizedTagWeights(null);
                c.setProcessingReport(null);
            }
            
            clusters.clear();
            clusters.addAll(cachedClusters);
            
            progressBar.setVisible(false);
            int totalPhotos = photos.size();
            int taggedPhotos = (int) photos.stream().filter(Photo::isProcessed).count();
            statusLabel.setText(String.format("Loaded %d clusters (%d photos, %d tagged) from cache — Run Sequence to rescore",
                cachedClusters.size(), totalPhotos, taggedPhotos));
            
            runButton.setDisable(false);
            // Enable sequence button immediately — no CLIP model needed for rescoring cached tags
            runSequenceButton.setDisable(false);
            
            logger.info("Loaded {} clusters from cache ({} photos, {} tagged) — labels cleared for rescoring",
                cachedClusters.size(), totalPhotos, taggedPhotos);
        });
        
        task.setOnFailed(e -> {
            progressBar.setVisible(false);
            logger.error("Failed to load from cache", task.getException());
            statusLabel.setText("Cache load failed. Loading photos normally...");
            loadPhotosAsync(folderPath);
        });
        
        new Thread(task).start();
    }
    
    private void loadPhotosAsync(Path folderPath) {
        loadedFromCache = false;
        statusLabel.setText("Loading photos...");
        progressBar.setVisible(true);
        progressBar.setProgress(-1);
        
        Task<List<Photo>> task = new Task<>() {
            @Override
            protected List<Photo> call() throws Exception {
                List<Path> imagePaths = Files.walk(folderPath)
                    .filter(Files::isRegularFile)
                    .filter(ExifUtils::isSupportedImage)
                    .collect(Collectors.toList());
                
                logger.info("Found {} images", imagePaths.size());
                
                List<Photo> loadedPhotos = imagePaths.stream()
                    .map(Photo::new)
                    .collect(Collectors.toList());
                
                for (Photo photo : loadedPhotos) {
                    ExifUtils.readExif(photo);
                    if (photo.getTimestamp() == null) {
                        photo.setTimestamp(ExifUtils.getFileTimestamp(photo.getFilePath()));
                    }
                }
                
                return loadedPhotos;
            }
        };
        
        task.setOnSucceeded(e -> {
            photos = task.getValue();
            applyClusterSettings();
            List<Cluster> clusterList = clusteringService.clusterByTimestamp(photos);
            clusterList = clusteringService.filterSmallClusters(clusterList);
            
            clusters.clear();
            clusters.addAll(clusterList);
            
            progressBar.setVisible(false);
            statusLabel.setText(String.format("Loaded %d photos in %d clusters", 
                photos.size(), clusterList.size()));
            runButton.setDisable(false);
            
            initializeModelIfNeeded();
        });
        
        task.setOnFailed(e -> {
            progressBar.setVisible(false);
            logger.error("Failed to load photos", task.getException());
            showAlert("Failed to load photos: " + task.getException().getMessage());
        });
        
        new Thread(task).start();
    }
    
    private void initializeModelIfNeeded() {
        if (modelInitialized) {
            return;
        }
        
        statusLabel.setText("Initializing CLIP model...");
        progressBar.setVisible(true);
        progressBar.setProgress(-1);
        
        Task<Void> task = new Task<>() {
            @Override
            protected Void call() throws Exception {
                clipModel = new ClipModel();
                clipModel.initialize();
                
                textEmbeddings = new TextEmbeddings();
                try {
                    textEmbeddings.loadFromResources();
                } catch (Exception e) {
                    logger.warn("Text embeddings not found (tagging will be unavailable): {}", e.getMessage());
                    textEmbeddings = null;
                }
                
                labelingService = new LabelingService(clipModel, textEmbeddings);
                
                return null;
            }
        };
        
        task.setOnSucceeded(e -> {
            modelInitialized = true;
            progressBar.setVisible(false);
            runSequenceButton.setDisable(false);
            statusLabel.setText("Model ready. Select a cluster and click 'Tag' to process.");
        });
        
        task.setOnFailed(e -> {
            progressBar.setVisible(false);
            logger.error("Failed to initialize model", task.getException());
            showAlert("Failed to initialize CLIP model: " + task.getException().getMessage());
        });
        
        new Thread(task).start();
    }
    
    @FXML
    private void onRunSequence() {
        if (!modelInitialized && !loadedFromCache) {
            showAlert("Model not yet initialized. Please wait.");
            return;
        }
        if (clusters.isEmpty()) {
            showAlert("No clusters loaded. Load photos first.");
            return;
        }
        if (sequenceRunning) {
            showAlert("Sequence already running.");
            return;
        }
        
        sequenceRunning = true;
        runButton.setDisable(true);
        runSequenceButton.setDisable(true);
        applyThresholds();
        
        logger.info("Starting sequence run for {} clusters", clusters.size());
        statusLabel.setText(String.format("Sequence: starting %d clusters...", clusters.size()));
        runNextCluster(0);
    }
    
    private void runNextCluster(int index) {
        if (index >= clusters.size()) {
            sequenceRunning = false;
            runButton.setDisable(false);
            runSequenceButton.setDisable(false);
            statusLabel.setText(String.format("Sequence complete: %d clusters processed. Saving cache...", clusters.size()));
            logger.info("Sequence run complete: {} clusters", clusters.size());
            
            // Save cache + generate thumbnails in background
            saveCacheAndThumbnailsAsync();
            return;
        }
        
        Cluster cluster = clusters.get(index);
        clusterListView.getSelectionModel().select(cluster);
        
        statusLabel.setText(String.format("Sequence [%d/%d]: Processing cluster %d (%d photos)...",
            index + 1, clusters.size(), cluster.getId(), cluster.getPhotoCount()));
        progressBar.setVisible(true);
        progressBar.setProgress(0);
        
        int total = cluster.getPhotoCount();
        
        Task<Void> task = new Task<>() {
            @Override
            protected Void call() throws Exception {
                final long[] timings = {0, 0}; // [tagTimeMs, writeTimeMs]
                
                // Check if cluster already has tagged photos (loaded from cache)
                boolean alreadyTagged = cluster.getPhotos().stream()
                    .anyMatch(p -> p.getMetadata() != null);
                
                if (alreadyTagged) {
                    // Skip tag extraction — reuse cached tags
                    long taggedCount = cluster.getPhotos().stream()
                        .filter(p -> p.getMetadata() != null).count();
                    logger.info("Cluster {}: {}/{} photos already tagged, skipping CLIP extraction",
                        cluster.getId(), taggedCount, total);
                    Platform.runLater(() -> statusLabel.setText(
                        String.format("Sequence [%d/%d]: Cluster %d — using cached tags, rescoring...",
                            index + 1, clusters.size(), cluster.getId())));
                } else {
                    // --- Step 1: Tag extraction ---
                    long tagStart = System.currentTimeMillis();
                    labelingService.processCluster(cluster, processed -> {
                        Platform.runLater(() -> {
                            progressBar.setProgress((double) processed / total);
                            statusLabel.setText(String.format("Sequence [%d/%d]: Cluster %d - %d/%d photos...",
                                index + 1, clusters.size(), cluster.getId(), processed, total));
                        });
                    });
                    timings[0] = System.currentTimeMillis() - tagStart;
                    
                    // --- Step 2: Metadata writing ---
                    long writeStart = System.currentTimeMillis();
                    if (writeXmpCheckbox != null && writeXmpCheckbox.isSelected()) {
                        for (Photo photo : cluster.getPhotos()) {
                            if (photo.getMetadata() != null) {
                                metadataWriter.writeXmpSidecar(photo);
                            }
                        }
                    }
                    if (writeJsonCheckbox != null && writeJsonCheckbox.isSelected()) {
                        for (Photo photo : cluster.getPhotos()) {
                            if (photo.getMetadata() != null) {
                                metadataWriter.writeJsonMetadata(photo);
                            }
                        }
                    }
                    timings[1] = System.currentTimeMillis() - writeStart;
                }
                
                long tagTimeMs = timings[0];
                double avgTagMs = total > 0 ? (double) tagTimeMs / total : 0;
                long writeTimeMs = timings[1];
                
                // --- Step 3: Event type scoring + album title (always runs) ---
                Platform.runLater(() -> statusLabel.setText(
                    String.format("Sequence [%d/%d]: Scoring cluster %d...",
                        index + 1, clusters.size(), cluster.getId())));
                long scoreTimeMs = clusterDescriber.describeCluster(cluster);
                
                long totalTimeMs = tagTimeMs + writeTimeMs + scoreTimeMs;
                
                // Build processing report
                StringBuilder report = new StringBuilder();
                report.append(String.format("=== Cluster %d Processing Report ===\n", cluster.getId()));
                report.append(String.format("Photos: %d\n", total));
                report.append(String.format("Tag extraction:  %,dms total | %,.0fms/photo avg\n", tagTimeMs, avgTagMs));
                report.append(String.format("Metadata write:  %,dms\n", writeTimeMs));
                report.append(String.format("Scoring+title:   %,dms\n", scoreTimeMs));
                report.append(String.format("Total:           %,dms (%.1fs)\n", totalTimeMs, totalTimeMs / 1000.0));
                report.append(String.format("Event type: %s\n", cluster.getLabel()));
                
                // Append event type scores
                java.util.Map<String, Double> scores = cluster.getEventTypeScores();
                if (scores != null && !scores.isEmpty()) {
                    report.append("Event Type Scores:\n");
                    int rank = 0;
                    for (java.util.Map.Entry<String, Double> entry : scores.entrySet()) {
                        if (entry.getValue() <= 0.0) break;
                        rank++;
                        if (rank > 10) break;
                        report.append(String.format("  %2d. %-30s %.3f\n", rank, entry.getKey(), entry.getValue()));
                    }
                }
                
                String reportStr = report.toString();
                cluster.setProcessingReport(reportStr);
                logger.info("\n{}", reportStr);
                
                return null;
            }
        };
        
        task.setOnSucceeded(e -> {
            String descInfo = cluster.getLabel() != null
                ? String.format(" → \"%s\"", cluster.getLabel())
                : "";
            
            // Log memory usage for monitoring
            Runtime rt = Runtime.getRuntime();
            long usedMB = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
            long maxMB = rt.maxMemory() / (1024 * 1024);
            logger.info("Sequence [{}/{}]: Cluster {} done{} [heap: {}MB/{}MB]",
                index + 1, clusters.size(), cluster.getId(), descInfo, usedMB, maxMB);
            statusLabel.setText(String.format("Sequence [%d/%d]: Cluster %d done%s",
                index + 1, clusters.size(), cluster.getId(), descInfo));
            clusterListView.refresh();
            
            // Incremental cache save: persist progress after each cluster
            saveClusterCacheIncremental(index + 1);
            
            // Force GC between clusters to reclaim image memory
            System.gc();
            
            // Move to next cluster
            runNextCluster(index + 1);
        });
        
        task.setOnFailed(e -> {
            logger.error("Sequence: Failed on cluster {}", cluster.getId(), task.getException());
            statusLabel.setText(String.format("Sequence [%d/%d]: Cluster %d FAILED - skipping...",
                index + 1, clusters.size(), cluster.getId()));
            // Continue to next cluster even on failure
            runNextCluster(index + 1);
        });
        
        new Thread(task).start();
    }
    
    /**
     * Incrementally save cluster cache after each cluster completes.
     * This ensures progress is preserved if the app crashes mid-sequence.
     * Runs synchronously on the FX thread (fast JSON write, no thumbnails).
     */
    private void saveClusterCacheIncremental(int completedCount) {
        if (currentPhotoFolder == null || clusterCacheService == null) return;
        try {
            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("timeGapHours", timeGapSpinner.getValue());
            settings.put("geoDistanceKm", geoDistanceSpinner.getValue());
            settings.put("minPhotos", minPhotosSpinner.getValue());
            clusterCacheService.saveClusters(currentPhotoFolder, new ArrayList<>(clusters), settings);
            logger.debug("Incremental cache saved after {}/{} clusters", completedCount, clusters.size());
        } catch (Exception e) {
            logger.warn("Incremental cache save failed: {}", e.getMessage());
        }
    }

    /**
     * Save cluster data to cache and generate thumbnails in background.
     * Called after sequence completion or single cluster processing.
     */
    private void saveCacheAndThumbnailsAsync() {
        if (currentPhotoFolder == null) {
            logger.warn("Cannot save cache: no photo folder set");
            return;
        }
        
        final Path folder = currentPhotoFolder;
        final List<Cluster> clusterSnapshot = new ArrayList<>(clusters);
        
        Task<Void> task = new Task<>() {
            @Override
            protected Void call() throws Exception {
                // Step 1: Save cluster data
                Map<String, Object> settings = new LinkedHashMap<>();
                settings.put("timeGapHours", timeGapSpinner.getValue());
                settings.put("geoDistanceKm", geoDistanceSpinner.getValue());
                settings.put("minPhotos", minPhotosSpinner.getValue());
                
                clusterCacheService.saveClusters(folder, clusterSnapshot, settings);
                
                // Step 2: Generate thumbnails for all photos
                Platform.runLater(() -> statusLabel.setText("Generating thumbnail cache..."));
                List<Photo> allPhotos = clusterSnapshot.stream()
                    .flatMap(c -> c.getPhotos().stream())
                    .collect(Collectors.toList());
                thumbnailCacheService.generateThumbnails(allPhotos, folder);
                
                return null;
            }
        };
        
        task.setOnSucceeded(e -> {
            statusLabel.setText(String.format("Sequence complete: %d clusters processed and cached",
                clusterSnapshot.size()));
            logger.info("Cache saved and thumbnails generated for {} clusters", clusterSnapshot.size());
        });
        
        task.setOnFailed(e -> {
            logger.error("Failed to save cache/thumbnails", task.getException());
            statusLabel.setText(String.format("Sequence complete: %d clusters (cache save failed)",
                clusterSnapshot.size()));
        });
        
        new Thread(task).start();
    }
    
    @FXML
    private void onRun() {
        Cluster selected = clusterListView.getSelectionModel().getSelectedItem();
        if (selected == null) {
            showAlert("Please select a cluster to tag");
            return;
        }
        
        if (!modelInitialized) {
            showAlert("Model not yet initialized. Please wait.");
            return;
        }
        
        applyThresholds();
        processClusterAsync(selected);
    }
    
    private void applyThresholds() {
        if (labelingService == null) {
            logger.debug("labelingService not initialized, skipping threshold application");
            return;
        }
        if (tagsThresholdSlider != null) {
            labelingService.setThreshold("top_tags", tagsThresholdSlider.getValue());
        }
        if (scenesThresholdSlider != null) {
            labelingService.setThreshold("scenes", scenesThresholdSlider.getValue());
        }
        if (objectsThresholdSlider != null) {
            labelingService.setThreshold("objects", objectsThresholdSlider.getValue());
        }
        if (activitiesThresholdSlider != null) {
            labelingService.setThreshold("activities", activitiesThresholdSlider.getValue());
        }
        if (propertiesThresholdSlider != null) {
            labelingService.setThreshold("properties", propertiesThresholdSlider.getValue());
        }
        if (useCropsCheckbox != null) {
            labelingService.setUseCrops(useCropsCheckbox.isSelected());
        }
    }
    
    private void processClusterAsync(Cluster cluster) {
        statusLabel.setText("Processing cluster " + cluster.getId() + "...");
        progressBar.setVisible(true);
        progressBar.setProgress(0);
        runButton.setDisable(true);
        
        int total = cluster.getPhotoCount();
        
        Task<Void> task = new Task<>() {
            @Override
            protected Void call() throws Exception {
                labelingService.processCluster(cluster, processed -> {
                    Platform.runLater(() -> {
                        progressBar.setProgress((double) processed / total);
                        statusLabel.setText(String.format("Processing %d/%d...", processed, total));
                    });
                });
                
                if (writeXmpCheckbox != null && writeXmpCheckbox.isSelected()) {
                    for (Photo photo : cluster.getPhotos()) {
                        if (photo.getMetadata() != null) {
                            metadataWriter.writeXmpSidecar(photo);
                        }
                    }
                }
                
                if (writeJsonCheckbox != null && writeJsonCheckbox.isSelected()) {
                    for (Photo photo : cluster.getPhotos()) {
                        if (photo.getMetadata() != null) {
                            metadataWriter.writeJsonMetadata(photo);
                        }
                    }
                }
                
                // Score event types and generate album title
                Platform.runLater(() -> statusLabel.setText("Scoring cluster and generating title..."));
                clusterDescriber.describeCluster(cluster);
                
                return null;
            }
        };
        
        task.setOnSucceeded(e -> {
            progressBar.setVisible(false);
            runButton.setDisable(false);
            String titleInfo = cluster.getLabel() != null 
                ? String.format(" → \"%s\"", cluster.getLabel())
                : "";
            statusLabel.setText(String.format("Cluster %d tagged: %d photos processed%s", 
                cluster.getId(), cluster.getProcessedCount(), titleInfo));
            clusterListView.refresh();
            refreshPhotoTiles();
            
            int tagged = cluster.getProcessedCount();
            photoGridCount.setText(String.format("%d photos (%d tagged)", 
                cluster.getPhotoCount(), tagged));
            logger.info("Photo grid refreshed with tags for cluster {}", cluster.getId());
            
            // Save cache after single cluster processing
            saveCacheAndThumbnailsAsync();
        });
        
        task.setOnFailed(e -> {
            progressBar.setVisible(false);
            runButton.setDisable(false);
            logger.error("Failed to process cluster", task.getException());
            showAlert("Processing failed: " + task.getException().getMessage());
        });
        
        new Thread(task).start();
    }
    
    /**
     * Called when a cluster is selected in the list. Populates the photo grid.
     */
    private void onClusterSelected(Cluster cluster) {
        // Release previous tile images to free memory
        for (PhotoTile tile : currentTiles) {
            tile.releaseImage();
        }
        photoFlowPane.getChildren().clear();
        currentTiles.clear();
        
        if (cluster == null) {
            photoGridTitle.setText("Select a cluster to view photos");
            photoGridCount.setText("");
            return;
        }
        
        logger.info("Cluster {} selected: {} photos", cluster.getId(), cluster.getPhotoCount());
        photoGridTitle.setText("Cluster " + cluster.getId());
        photoGridCount.setText(cluster.getPhotoCount() + " photos");
        
        // During sequence run, skip thumbnail loading to save memory and time
        if (sequenceRunning) {
            statusLabel.setText(String.format("Sequence: cluster %d (%d photos) - thumbnails skipped",
                cluster.getId(), cluster.getPhotoCount()));
            return;
        }
        
        statusLabel.setText("Loading thumbnails for cluster " + cluster.getId() + "...");
        
        for (Photo photo : cluster.getPhotos()) {
            // Check for cached thumbnail (instant JPEG load vs slow HEIC conversion)
            Path cachedThumb = null;
            if (currentPhotoFolder != null) {
                cachedThumb = thumbnailCacheService.getCachedThumbnail(photo, currentPhotoFolder);
            }
            PhotoTile tile = new PhotoTile(photo, cachedThumb);
            currentTiles.add(tile);
        }
        photoFlowPane.getChildren().setAll(currentTiles);
        
        int tagged = (int) cluster.getPhotos().stream()
            .filter(p -> p.getMetadata() != null).count();
        if (tagged > 0) {
            photoGridCount.setText(String.format("%d photos (%d tagged)", 
                cluster.getPhotoCount(), tagged));
        }
        
        statusLabel.setText(String.format("Showing cluster %d: %d photos", 
            cluster.getId(), cluster.getPhotoCount()));
        logger.debug("Displayed {} photo tiles for cluster {}", currentTiles.size(), cluster.getId());
    }
    
    /**
     * Refresh all photo tiles in the grid to show updated tags.
     */
    private void refreshPhotoTiles() {
        logger.debug("Refreshing {} photo tiles", currentTiles.size());
        for (PhotoTile tile : currentTiles) {
            tile.refreshTags();
        }
    }
    
    private void showAlert(String message) {
        Alert alert = new Alert(Alert.AlertType.WARNING);
        alert.setTitle("Warning");
        alert.setHeaderText(null);
        alert.setContentText(message);
        alert.showAndWait();
    }
}
