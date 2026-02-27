package com.labelingvector.ui;

import com.labelingvector.clip.ClipModel;
import com.labelingvector.clip.TextEmbeddings;
import com.labelingvector.dropbox.*;
import com.labelingvector.face.FacePipeline;
import com.labelingvector.scoring.PhotoScore;
import com.labelingvector.scoring.PhotoScoringService;
import com.labelingvector.scoring.ScoringWeights;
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
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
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
    
    // Face tab FXML fields
    @FXML private TabPane mainTabPane;
    @FXML private ListView<FacePipeline.FaceClusterInfo> faceClusterListView;
    @FXML private Button detectFacesButton;
    @FXML private Button renameFaceButton;
    @FXML private Button writeSidecarsButton;
    @FXML private FlowPane faceFlowPane;
    @FXML private ScrollPane faceScrollPane;
    @FXML private Label faceGridTitle;
    @FXML private Label faceGridCount;
    @FXML private Button generateTimelapseButton;
    
    // Scoring UI (Events tab)
    @FXML private Button runScoringButton;
    @FXML private VBox bestPicksSection;
    @FXML private Label bestPicksCount;
    @FXML private HBox bestPicksPane;
    
    // Scoring Weights tab (4-school ensemble)
    @FXML private Slider wTechnicalSlider;
    @FXML private Slider wVisualAppealSlider;
    @FXML private Slider wSemanticSlider;
    @FXML private Slider wContextSlider;
    @FXML private Slider wSimilaritySlider;
    @FXML private Label wTechnicalLabel;
    @FXML private Label wVisualAppealLabel;
    @FXML private Label wSemanticLabel;
    @FXML private Label wContextLabel;
    @FXML private Label wSimilarityLabel;
    @FXML private Button resetWeightsButton;
    @FXML private Label weightsSavedLabel;
    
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
    private volatile boolean modelInitialized = false;
    private volatile boolean sequenceRunning = false;
    private volatile boolean clipInitDone = false; // true when CLIP init finishes (success or failure)
    private boolean loadedFromCache = false;
    private List<PhotoTile> currentTiles = new ArrayList<>();
    
    // Face recognition
    private FacePipeline facePipeline;
    private Connection faceDbConnection;
    private ObservableList<FacePipeline.FaceClusterInfo> faceClusters;
    
    // Photo viewer overlay
    private PhotoViewerOverlay photoViewerOverlay;
    
    // Photo scoring
    private PhotoScoringService scoringService;
    private ScoringWeights scoringWeights;
    private static final Path WEIGHTS_PATH = Path.of(System.getProperty("user.home"),
            ".labeling-vector", "scoring-weights.json");
    private final Map<Integer, List<PhotoScore>> clusterBestPicks = new HashMap<>();
    private final Map<Integer, List<PhotoScore>> clusterAllScores = new HashMap<>();
    @FXML private CheckBox showScoresCheckbox;
    @FXML private CheckBox showTagsCheckbox;
    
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
        initializeFaceTab();
        initializeScoringWeightsTab();
        
        progressBar.setVisible(false);
        runButton.setDisable(true);
        runSequenceButton.setDisable(true);
        if (runScoringButton != null) runScoringButton.setDisable(true);
        
        // Toggle tag labels visibility on all photo tiles
        if (showTagsCheckbox != null) {
            showTagsCheckbox.selectedProperty().addListener((obs, old, selected) -> {
                for (PhotoTile tile : currentTiles) {
                    tile.setTagsVisible(selected);
                }
            });
        }
        
        // Toggle score overlay visibility on all photo tiles
        if (showScoresCheckbox != null) {
            showScoresCheckbox.selectedProperty().addListener((obs, old, selected) -> {
                for (PhotoTile tile : currentTiles) {
                    tile.setScoreVisible(selected);
                }
            });
        }
        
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
    
    public void setPhotoViewerOverlay(PhotoViewerOverlay overlay) {
        this.photoViewerOverlay = overlay;
        logger.info("[VIEWER] Photo viewer overlay installed");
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
            if (runScoringButton != null) runScoringButton.setDisable(false);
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
            clipInitDone = true; // No CLIP running — face detection can proceed immediately
            
            // Note: CLIP init deferred until user clicks Run Sequence, to avoid
            // CPU contention with face detection. initializeModelIfNeeded() will be
            // called from onRunSequence() if needed.
            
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
            if (runScoringButton != null) runScoringButton.setDisable(false);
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
            if (runScoringButton != null) runScoringButton.setDisable(false);
            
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
            clipInitDone = true; // Already done
            return;
        }
        
        clipInitDone = false; // CLIP loading will use CPU — face detection should wait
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
            clipInitDone = true;
            progressBar.setVisible(false);
            runSequenceButton.setDisable(false);
            statusLabel.setText("Model ready. Select a cluster and click 'Tag' to process.");
        });
        
        task.setOnFailed(e -> {
            clipInitDone = true;
            progressBar.setVisible(false);
            logger.error("Failed to initialize model", task.getException());
            showAlert("Failed to initialize CLIP model: " + task.getException().getMessage());
        });
        
        new Thread(task).start();
    }
    
    @FXML
    private void onRunSequence() {
        // Lazy CLIP init when loaded from cache (deferred to avoid face detection contention)
        if (!modelInitialized && loadedFromCache) {
            initializeModelIfNeeded();
            showAlert("CLIP model is initializing. Please wait and try again.");
            return;
        }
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
        
        // Show cached best picks for this cluster, or hide
        List<PhotoScore> cachedPicks = clusterBestPicks.get(cluster.getId());
        if (cachedPicks != null && !cachedPicks.isEmpty()) {
            displayBestPicks(cachedPicks);
        } else {
            hideBestPicks();
        }
        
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
            final int tileIndex = currentTiles.size();
            tile.setOnMouseClicked(e -> {
                if (photoViewerOverlay != null && cluster.getPhotos() != null) {
                    photoViewerOverlay.showPhoto(cluster.getPhotos(), tileIndex, currentPhotoFolder);
                }
            });
            tile.setStyle(tile.getStyle() + "-fx-cursor: hand;");
            currentTiles.add(tile);
        }
        photoFlowPane.getChildren().setAll(currentTiles);
        
        int tagged = (int) cluster.getPhotos().stream()
            .filter(p -> p.getMetadata() != null).count();
        if (tagged > 0) {
            photoGridCount.setText(String.format("%d photos (%d tagged)", 
                cluster.getPhotoCount(), tagged));
        }
        
        // Apply cached scores to tiles if available
        List<PhotoScore> cachedScores = clusterAllScores.get(cluster.getId());
        if (cachedScores != null) {
            applyScoresToTiles(cachedScores);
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
    
    // =====================================================================
    //  FACE RECOGNITION TAB
    // =====================================================================
    
    private void initializeFaceTab() {
        faceClusters = FXCollections.observableArrayList();
        if (faceClusterListView != null) {
            faceClusterListView.setItems(faceClusters);
            faceClusterListView.setCellFactory(lv -> new ListCell<>() {
                @Override
                protected void updateItem(FacePipeline.FaceClusterInfo item, boolean empty) {
                    super.updateItem(item, empty);
                    if (empty || item == null) {
                        setText(null);
                        setGraphic(null);
                    } else {
                        String name = (item.personName != null && !item.personName.isBlank())
                                ? item.personName : "Person " + item.clusterId;
                        setText(name + " (" + item.faceCount + " faces)");
                        
                        // Show first face crop as icon
                        if (item.cropPaths != null && !item.cropPaths.isEmpty()) {
                            try {
                                Path cropPath = Path.of(item.cropPaths.get(0));
                                if (Files.exists(cropPath)) {
                                    Image img = new Image(new FileInputStream(cropPath.toFile()), 40, 40, true, true);
                                    ImageView iv = new ImageView(img);
                                    iv.setFitWidth(40);
                                    iv.setFitHeight(40);
                                    setGraphic(iv);
                                }
                            } catch (Exception e) {
                                setGraphic(null);
                            }
                        }
                    }
                }
            });
            
            faceClusterListView.getSelectionModel().selectedItemProperty().addListener(
                (obs, oldVal, newVal) -> onFaceClusterSelected(newVal));
        }
        
        if (renameFaceButton != null) renameFaceButton.setDisable(true);
        if (writeSidecarsButton != null) writeSidecarsButton.setDisable(true);
        if (generateTimelapseButton != null) generateTimelapseButton.setDisable(true);
        logger.info("[FACE-UI] Face tab initialized");
    }
    
    /**
     * Initialize the face pipeline for the current photo folder (full init with ONNX models).
     */
    private FacePipeline initFacePipeline() throws Exception {
        return initFacePipeline(true);
    }

    /**
     * Initialize the face pipeline for the current photo folder.
     * @param loadModels if true, loads ONNX detector/embedder models; if false, DB-only init (for cache loading).
     */
    private FacePipeline initFacePipeline(boolean loadModels) throws Exception {
        if (currentPhotoFolder == null) {
            throw new IllegalStateException("No photo folder selected");
        }
        
        // Create face database in the app data folder
        Path faceDataDir = Path.of(System.getProperty("user.home"), ".labeling-vector", "face-data");
        Files.createDirectories(faceDataDir);
        
        String safeName = currentPhotoFolder.getFileName().toString().replaceAll("[^a-zA-Z0-9]", "_");
        Path dbPath = faceDataDir.resolve(safeName + "_faces.db");
        Path cropDir = faceDataDir.resolve(safeName + "_crops");
        
        // Close existing connection if any
        if (faceDbConnection != null && !faceDbConnection.isClosed()) {
            faceDbConnection.close();
        }
        
        faceDbConnection = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
        try (Statement pragma = faceDbConnection.createStatement()) {
            pragma.execute("PRAGMA busy_timeout = 5000");
        }
        faceDbConnection.setAutoCommit(false);
        
        Path detectorModel = Path.of("models", "face", "det_10g.onnx");
        Path embedderModel = Path.of("models", "face", "w600k_r50.onnx");
        
        FacePipeline pipeline = new FacePipeline(detectorModel, embedderModel, faceDbConnection, cropDir);
        if (loadModels) {
            if (!pipeline.initialize()) {
                throw new RuntimeException("Face pipeline failed to initialize");
            }
            logger.info("[FACE-UI] Face pipeline initialized (full): db={}, crops={}", dbPath, cropDir);
        } else {
            if (!pipeline.initializeDbOnly()) {
                throw new RuntimeException("Face pipeline DB-only init failed");
            }
            logger.info("[FACE-UI] Face pipeline initialized (DB-only): db={}", dbPath);
        }
        return pipeline;
    }
    
    @FXML
    private void onDetectFaces() {
        if (currentPhotoFolder == null) {
            showAlert("Please load a photo folder first (Events tab → Browse → Load Photos).");
            return;
        }
        
        logger.info("[FACE-UI] ========== onDetectFaces clicked ==========");
        
        // Check if face data already exists for this folder (lightweight DB-only probe)
        try {
            FacePipeline probe = initFacePipeline(false);
            if (probe.hasClusters()) {
                int imgCount = probe.countProcessedImages();
                List<FacePipeline.FaceClusterInfo> cached = probe.loadClusters();
                int totalFaces = cached.stream().mapToInt(c -> c.faceCount).sum();
                
                logger.info("[FACE-UI] Found cached face data: {} clusters, {} faces, {} images",
                        cached.size(), totalFaces, imgCount);
                
                Alert choice = new Alert(Alert.AlertType.CONFIRMATION);
                choice.setTitle("Face Data Found");
                choice.setHeaderText(String.format("Previously processed face data found:\n%d people, %d faces in %d images.",
                        cached.size(), totalFaces, imgCount));
                choice.setContentText("Load from cache, recluster (new merge logic), or reprocess all photos?");
                
                ButtonType loadCache = new ButtonType("Load Cache");
                ButtonType recluster = new ButtonType("Recluster");
                ButtonType reprocess = new ButtonType("Reprocess");
                ButtonType cancel = new ButtonType("Cancel", ButtonBar.ButtonData.CANCEL_CLOSE);
                choice.getButtonTypes().setAll(loadCache, recluster, reprocess, cancel);
                
                var result = choice.showAndWait();
                if (result.isEmpty() || result.get() == cancel) {
                    probe.close();
                    return;
                }
                
                if (result.get() == loadCache) {
                    // Reuse the probe pipeline — DB already open, no models needed
                    facePipeline = probe;
                    faceClusters.clear();
                    faceClusters.addAll(cached);
                    renameFaceButton.setDisable(false);
                    writeSidecarsButton.setDisable(false);
                    if (generateTimelapseButton != null) generateTimelapseButton.setDisable(false);
                    int faces = faceClusters.stream().mapToInt(c -> c.faceCount).sum();
                    statusLabel.setText(String.format("Loaded %d people (%d faces) from cache",
                            faceClusters.size(), faces));
                    logger.info("[FACE-UI] Loaded {} clusters from cache", faceClusters.size());
                    if (mainTabPane != null && mainTabPane.getTabs().size() > 1) {
                        mainTabPane.getSelectionModel().select(1);
                    }
                    return;
                }
                
                if (result.get() == recluster) {
                    // Recluster from cached embeddings — no ONNX models needed
                    facePipeline = probe;
                    statusLabel.setText("Reclustering from cached embeddings...");
                    progressBar.setVisible(true);
                    progressBar.setProgress(-1);
                    detectFacesButton.setDisable(true);
                    
                    Task<List<FacePipeline.FaceClusterInfo>> reclusterTask = new Task<>() {
                        @Override
                        protected List<FacePipeline.FaceClusterInfo> call() throws Exception {
                            facePipeline.reclusterFromCache();
                            return facePipeline.loadClusters();
                        }
                    };
                    reclusterTask.setOnSucceeded(e -> {
                        List<FacePipeline.FaceClusterInfo> newClusters = reclusterTask.getValue();
                        faceClusters.clear();
                        faceClusters.addAll(newClusters);
                        renameFaceButton.setDisable(false);
                        writeSidecarsButton.setDisable(false);
                        if (generateTimelapseButton != null) generateTimelapseButton.setDisable(false);
                        progressBar.setVisible(false);
                        detectFacesButton.setDisable(false);
                        int faces = newClusters.stream().mapToInt(c -> c.faceCount).sum();
                        statusLabel.setText(String.format("Reclustered: %d people (%d faces)",
                                newClusters.size(), faces));
                        logger.info("[FACE-UI] Recluster complete: {} clusters, {} faces",
                                newClusters.size(), faces);
                        if (mainTabPane != null && mainTabPane.getTabs().size() > 1) {
                            mainTabPane.getSelectionModel().select(1);
                        }
                    });
                    reclusterTask.setOnFailed(e -> {
                        progressBar.setVisible(false);
                        detectFacesButton.setDisable(false);
                        logger.error("[FACE-UI] Recluster failed", reclusterTask.getException());
                        showAlert("Recluster failed: " + reclusterTask.getException().getMessage());
                    });
                    new Thread(reclusterTask, "face-recluster").start();
                    return;
                }
                // else: fall through to reprocess — clear old data first
                try { probe.clearAllData(); } catch (Exception ignored) {}
                probe.close();
            } else {
                probe.close();
            }
        } catch (Exception e) {
            logger.debug("[FACE-UI] No cached face data or probe failed: {}", e.getMessage());
            // Ensure the probe connection is fully closed to release DB file lock
            try {
                if (faceDbConnection != null && !faceDbConnection.isClosed()) {
                    faceDbConnection.close();
                    faceDbConnection = null;
                }
            } catch (Exception closeEx) {
                logger.debug("[FACE-UI] Failed to close probe connection: {}", closeEx.getMessage());
            }
        }
        
        statusLabel.setText("Initializing face detection...");
        progressBar.setVisible(true);
        progressBar.setProgress(-1);
        detectFacesButton.setDisable(true);
        
        Task<List<FacePipeline.FaceClusterInfo>> task = new Task<>() {
            @Override
            protected List<FacePipeline.FaceClusterInfo> call() throws Exception {
                // Initialize pipeline
                updateMessage("Initializing face detection models...");
                if (facePipeline != null) facePipeline.close();
                facePipeline = initFacePipeline();
                
                facePipeline.setProgressCallback(progress -> {
                    Platform.runLater(() -> {
                        statusLabel.setText(String.format("Faces: %s (%d/%d, %d faces found)",
                                progress.stage, progress.current, progress.total, progress.facesFound));
                        if (progress.total > 0) {
                            progressBar.setProgress((double) progress.current / progress.total);
                        }
                    });
                });
                
                // Collect image paths from current folder, deduplicating by base filename
                updateMessage("Scanning for images...");
                List<Path> allImages = Files.walk(currentPhotoFolder)
                    .filter(Files::isRegularFile)
                    .filter(ExifUtils::isSupportedImage)
                    .collect(Collectors.toList());
                
                // Deduplicate: group by lowercase base name, keep largest file per group
                Map<String, Path> bestPerName = new LinkedHashMap<>();
                for (Path p : allImages) {
                    String key = p.getFileName().toString().toLowerCase();
                    Path existing = bestPerName.get(key);
                    if (existing == null || p.toFile().length() > existing.toFile().length()) {
                        bestPerName.put(key, p);
                    }
                }
                List<Path> imagePaths = new ArrayList<>(bestPerName.values());
                
                logger.info("[FACE-UI] Found {} images ({} after dedup) for face detection",
                        allImages.size(), imagePaths.size());
                
                // Wait for CLIP model init + sequence to finish to avoid CPU contention
                if (!clipInitDone || sequenceRunning) {
                    updateMessage("Waiting for CLIP processing to finish...");
                    logger.info("[FACE-UI] Waiting for CLIP to finish (clipInitDone={}, seqRunning={}) before face detection",
                            clipInitDone, sequenceRunning);
                    while (!clipInitDone || sequenceRunning) {
                        Thread.sleep(2000);
                    }
                    logger.info("[FACE-UI] CLIP complete, starting face detection");
                }
                
                // Process images (detect + embed)
                updateMessage("Detecting faces in " + imagePaths.size() + " images...");
                int totalFaces = facePipeline.processImages(imagePaths);
                logger.info("[FACE-UI] Detected {} total faces", totalFaces);
                
                // Cluster
                updateMessage("Clustering " + totalFaces + " faces by identity...");
                facePipeline.clusterAllFaces();
                
                // Load cluster info for UI
                return facePipeline.loadClusters();
            }
        };
        
        task.messageProperty().addListener((obs, o, n) -> Platform.runLater(() -> statusLabel.setText(n)));
        
        task.setOnSucceeded(e -> Platform.runLater(() -> {
            List<FacePipeline.FaceClusterInfo> result = task.getValue();
            faceClusters.clear();
            faceClusters.addAll(result);
            
            progressBar.setVisible(false);
            detectFacesButton.setDisable(false);
            renameFaceButton.setDisable(false);
            writeSidecarsButton.setDisable(false);
            if (generateTimelapseButton != null) generateTimelapseButton.setDisable(false);
            
            int totalFaces = result.stream().mapToInt(c -> c.faceCount).sum();
            statusLabel.setText(String.format("Face detection complete: %d people found (%d faces)",
                    result.size(), totalFaces));
            logger.info("[FACE-UI] Face detection complete: {} clusters", result.size());
            
            // Switch to Faces tab
            if (mainTabPane != null && mainTabPane.getTabs().size() > 1) {
                mainTabPane.getSelectionModel().select(1);
            }
        }));
        
        task.setOnFailed(e -> Platform.runLater(() -> {
            progressBar.setVisible(false);
            detectFacesButton.setDisable(false);
            Throwable ex = task.getException();
            logger.error("[FACE-UI] Face detection failed", ex);
            statusLabel.setText("Face detection failed: " + ex.getMessage());
            showAlert("Face detection failed:\n" + ex.getMessage());
        }));
        
        new Thread(task, "face-detect").start();
    }
    
    /**
     * Called when a face cluster (person) is selected in the list.
     * Populates the face grid with face crop thumbnails and source photo thumbnails.
     */
    private void onFaceClusterSelected(FacePipeline.FaceClusterInfo cluster) {
        if (faceFlowPane == null) return;
        faceFlowPane.getChildren().clear();
        
        if (cluster == null) {
            if (faceGridTitle != null) faceGridTitle.setText("Select a person to view faces");
            if (faceGridCount != null) faceGridCount.setText("");
            return;
        }
        
        String name = (cluster.personName != null && !cluster.personName.isBlank())
                ? cluster.personName : "Person " + cluster.clusterId;
        if (faceGridTitle != null) faceGridTitle.setText(name);
        if (faceGridCount != null) faceGridCount.setText(cluster.faceCount + " faces, " +
                cluster.imagePaths.size() + " photos");
        
        logger.info("[FACE-UI] Selected person '{}': {} faces in {} photos",
                name, cluster.faceCount, cluster.imagePaths.size());
        
        // Show face crops
        if (cluster.cropPaths != null) {
            for (String cropPathStr : cluster.cropPaths) {
                if (cropPathStr == null || cropPathStr.isBlank()) continue;
                Path cropPath = Path.of(cropPathStr);
                if (!Files.exists(cropPath)) continue;
                
                try {
                    Image img = new Image(new FileInputStream(cropPath.toFile()), 100, 100, true, true);
                    ImageView iv = new ImageView(img);
                    iv.setFitWidth(100);
                    iv.setFitHeight(100);
                    iv.setPreserveRatio(true);
                    
                    StackPane tile = new StackPane(iv);
                    tile.setStyle("-fx-border-color: #ccc; -fx-border-width: 1; -fx-padding: 2; -fx-background-color: white;");
                    tile.setPrefSize(106, 106);
                    faceFlowPane.getChildren().add(tile);
                } catch (Exception e) {
                    logger.debug("[FACE-UI] Failed to load crop: {}", cropPathStr);
                }
            }
        }
        
        statusLabel.setText(String.format("Showing %s: %d faces in %d photos",
                name, cluster.faceCount, cluster.imagePaths.size()));
    }
    
    @FXML
    private void onRenamePerson() {
        FacePipeline.FaceClusterInfo selected = faceClusterListView.getSelectionModel().getSelectedItem();
        if (selected == null) {
            showAlert("Select a person cluster first.");
            return;
        }
        
        String currentName = (selected.personName != null) ? selected.personName : "";
        TextInputDialog dialog = new TextInputDialog(currentName);
        dialog.setTitle("Rename Person");
        dialog.setHeaderText("Enter name for Person " + selected.clusterId);
        dialog.setContentText("Name:");
        
        dialog.showAndWait().ifPresent(newName -> {
            if (newName.isBlank()) return;
            try {
                if (facePipeline != null) {
                    facePipeline.renamePerson(selected.clusterId, newName.trim());
                    selected.personName = newName.trim();
                    faceClusterListView.refresh();
                    onFaceClusterSelected(selected); // Refresh title
                    logger.info("[FACE-UI] Renamed cluster {} to '{}'", selected.clusterId, newName.trim());
                }
            } catch (Exception e) {
                logger.error("[FACE-UI] Failed to rename person", e);
                showAlert("Failed to rename: " + e.getMessage());
            }
        });
    }
    
    @FXML
    private void onWriteFaceSidecars() {
        if (facePipeline == null) {
            showAlert("Run face detection first.");
            return;
        }
        
        Task<Integer> task = new Task<>() {
            @Override
            protected Integer call() throws Exception {
                return facePipeline.writeSidecarMetadata();
            }
        };
        
        task.setOnSucceeded(e -> Platform.runLater(() -> {
            int count = task.getValue();
            statusLabel.setText("Wrote " + count + " .persons.json sidecar files");
            logger.info("[FACE-UI] Wrote {} sidecar files", count);
        }));
        
        task.setOnFailed(e -> Platform.runLater(() -> {
            logger.error("[FACE-UI] Failed to write sidecars", task.getException());
            showAlert("Failed to write sidecars: " + task.getException().getMessage());
        }));
        
        new Thread(task, "face-sidecars").start();
    }
    
    @FXML
    private void onGenerateTimelapse() {
        FacePipeline.FaceClusterInfo selected = faceClusterListView.getSelectionModel().getSelectedItem();
        if (selected == null) {
            showAlert("Select a person cluster first.");
            return;
        }
        if (faceDbConnection == null) {
            showAlert("No face database available. Run face detection first.");
            return;
        }
        
        String name = (selected.personName != null && !selected.personName.isBlank())
                ? selected.personName : "Person " + selected.clusterId;
        
        // Show settings dialog
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.setTitle("Generate Timelapse");
        dialog.setHeaderText("Create timelapse for " + name + " (" + selected.faceCount + " faces)");
        
        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(10);
        grid.setPadding(new javafx.geometry.Insets(20, 20, 10, 10));
        
        Spinner<Integer> outputSizeSpinner = new Spinner<>(256, 1920, 
                com.labelingvector.timelapse.TimelapseGenerator.DEFAULT_OUTPUT_SIZE, 128);
        outputSizeSpinner.setEditable(true);
        outputSizeSpinner.setPrefWidth(100);
        
        Spinner<Integer> fpsSpinner = new Spinner<>(10, 60,
                com.labelingvector.timelapse.TimelapseGenerator.DEFAULT_FPS, 5);
        fpsSpinner.setEditable(true);
        fpsSpinner.setPrefWidth(80);
        
        Spinner<Double> holdSpinner = new Spinner<>(0.05, 2.0,
                com.labelingvector.timelapse.TimelapseGenerator.DEFAULT_HOLD_DURATION, 0.05);
        holdSpinner.setEditable(true);
        holdSpinner.setPrefWidth(80);
        
        Spinner<Double> transSpinner = new Spinner<>(0.1, 2.0,
                com.labelingvector.timelapse.TimelapseGenerator.DEFAULT_TRANSITION_DURATION, 0.05);
        transSpinner.setEditable(true);
        transSpinner.setPrefWidth(80);
        
        CheckBox colorNormCb = new CheckBox("Enable color normalization");
        colorNormCb.setSelected(true);
        
        grid.add(new Label("Output size (px):"), 0, 0);
        grid.add(outputSizeSpinner, 1, 0);
        grid.add(new Label("FPS:"), 0, 1);
        grid.add(fpsSpinner, 1, 1);
        grid.add(new Label("Hold duration (s):"), 0, 2);
        grid.add(holdSpinner, 1, 2);
        grid.add(new Label("Transition duration (s):"), 0, 3);
        grid.add(transSpinner, 1, 3);
        grid.add(colorNormCb, 0, 4, 2, 1);
        
        dialog.getDialogPane().setContent(grid);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        
        var result = dialog.showAndWait();
        if (result.isEmpty() || result.get() != ButtonType.OK) return;
        
        int outputSize = outputSizeSpinner.getValue();
        int fps = fpsSpinner.getValue();
        float holdDuration = holdSpinner.getValue().floatValue();
        float transitionDuration = transSpinner.getValue().floatValue();
        boolean colorNorm = colorNormCb.isSelected();
        int clusterId = selected.clusterId;
        
        logger.info("[TIMELAPSE-UI] Generating timelapse for '{}' (cluster {}): {}x{} @ {}fps, hold={}s, trans={}s, colorNorm={}",
                name, clusterId, outputSize, outputSize, fps, holdDuration, transitionDuration, colorNorm);
        
        statusLabel.setText("Generating timelapse for " + name + "...");
        progressBar.setVisible(true);
        progressBar.setProgress(0);
        generateTimelapseButton.setDisable(true);
        
        Path workDir;
        try {
            Path faceDataDir = Path.of(System.getProperty("user.home"), ".labeling-vector", "face-data");
            workDir = faceDataDir.resolve("timelapse");
            Files.createDirectories(workDir);
        } catch (IOException ex) {
            showAlert("Failed to create work directory: " + ex.getMessage());
            generateTimelapseButton.setDisable(false);
            progressBar.setVisible(false);
            return;
        }
        
        final Path finalWorkDir = workDir;
        
        Task<Path> task = new Task<>() {
            @Override
            protected Path call() throws Exception {
                com.labelingvector.timelapse.TimelapseGenerator generator = 
                        new com.labelingvector.timelapse.TimelapseGenerator(faceDbConnection, finalWorkDir);
                generator.setOutputSize(outputSize)
                        .setFps(fps)
                        .setHoldDuration(holdDuration)
                        .setTransitionDuration(transitionDuration)
                        .setColorNormalization(colorNorm)
                        .setProgressCallback(progress -> Platform.runLater(() -> {
                            statusLabel.setText(progress.message);
                            if (progress.total > 0) {
                                progressBar.setProgress((double) progress.percent / progress.total);
                            }
                        }));
                return generator.generate(clusterId);
            }
        };
        
        task.setOnSucceeded(e -> Platform.runLater(() -> {
            progressBar.setVisible(false);
            generateTimelapseButton.setDisable(false);
            Path output = task.getValue();
            if (output != null && Files.exists(output)) {
                boolean isVideo = output.toString().endsWith(".mp4");
                String msg = (isVideo ? "Timelapse video" : "Timelapse frames") + " ready: " + output.toAbsolutePath();
                statusLabel.setText(msg);
                logger.info("[TIMELAPSE-UI] {}", msg);
                
                if (isVideo) {
                    // Let the user choose where to save the final video
                    javafx.stage.FileChooser fileChooser = new javafx.stage.FileChooser();
                    fileChooser.setTitle("Save Timelapse Video");
                    fileChooser.setInitialFileName(output.getFileName().toString());
                    fileChooser.getExtensionFilters().add(
                            new javafx.stage.FileChooser.ExtensionFilter("MP4 Video", "*.mp4"));
                    if (currentPhotoFolder != null) {
                        fileChooser.setInitialDirectory(currentPhotoFolder.toFile());
                    }
                    
                    java.io.File saveFile = fileChooser.showSaveDialog(
                            generateTimelapseButton.getScene().getWindow());
                    
                    if (saveFile != null) {
                        try {
                            Files.copy(output, saveFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                            long sizeKB = Files.size(saveFile.toPath()) / 1024;
                            statusLabel.setText("Timelapse saved: " + saveFile.getAbsolutePath() + " (" + sizeKB + " KB)");
                            logger.info("[TIMELAPSE-UI] Timelapse saved to: {} ({}KB)", saveFile.getAbsolutePath(), sizeKB);
                            
                            // Offer to open the folder containing the saved file
                            try {
                                java.awt.Desktop.getDesktop().open(saveFile.getParentFile());
                            } catch (Exception ex) {
                                logger.debug("[TIMELAPSE-UI] Could not auto-open folder: {}", ex.getMessage());
                            }
                        } catch (IOException copyEx) {
                            logger.error("[TIMELAPSE-UI] Failed to copy timelapse to {}: {}", saveFile, copyEx.getMessage());
                            showAlert("Failed to save timelapse: " + copyEx.getMessage());
                        }
                    } else {
                        statusLabel.setText("Timelapse ready (not saved): " + output.toAbsolutePath());
                        logger.info("[TIMELAPSE-UI] User cancelled save dialog. Video at: {}", output);
                    }
                } else {
                    // Frames directory fallback (no FFmpeg)
                    Alert info = new Alert(Alert.AlertType.INFORMATION);
                    info.setTitle("Timelapse Frames Ready");
                    info.setHeaderText("Timelapse frames rendered (FFmpeg not available for video encoding)");
                    info.setContentText("Frames saved in: " + output.toAbsolutePath());
                    
                    ButtonType openFolder = new ButtonType("Open Folder");
                    ButtonType ok = new ButtonType("OK", ButtonBar.ButtonData.OK_DONE);
                    info.getButtonTypes().setAll(openFolder, ok);
                    
                    info.showAndWait().ifPresent(btn -> {
                        if (btn == openFolder) {
                            try {
                                java.awt.Desktop.getDesktop().open(output.toFile());
                            } catch (Exception ex) {
                                logger.warn("[TIMELAPSE-UI] Could not open folder: {}", ex.getMessage());
                            }
                        }
                    });
                }
            } else {
                statusLabel.setText("Timelapse generation failed");
                showAlert("Timelapse generation failed. Check logs for details.");
            }
        }));
        
        task.setOnFailed(e -> Platform.runLater(() -> {
            progressBar.setVisible(false);
            generateTimelapseButton.setDisable(false);
            Throwable ex = task.getException();
            logger.error("[TIMELAPSE-UI] Timelapse generation failed", ex);
            statusLabel.setText("Timelapse failed: " + ex.getMessage());
            showAlert("Timelapse generation failed:\n" + ex.getMessage());
        }));
        
        new Thread(task, "timelapse-gen").start();
    }
    
    // =====================================================================
    //  PHOTO SCORING (Events tab)
    // =====================================================================
    
    private void initializeScoringWeightsTab() {
        scoringWeights = ScoringWeights.load(WEIGHTS_PATH);
        applyWeightsToSliders(scoringWeights);
        
        bindWeightSlider(wTechnicalSlider, wTechnicalLabel);
        bindWeightSlider(wVisualAppealSlider, wVisualAppealLabel);
        bindWeightSlider(wSemanticSlider, wSemanticLabel);
        bindWeightSlider(wContextSlider, wContextLabel);
        bindWeightSlider(wSimilaritySlider, wSimilarityLabel);
        
        logger.info("[SCORING-UI] Scoring weights tab initialized: {}", scoringWeights);
    }
    
    private void bindWeightSlider(Slider slider, Label label) {
        if (slider == null || label == null) return;
        label.setText(String.format("%.2f", slider.getValue()));
        slider.valueProperty().addListener((obs, old, val) -> {
            label.setText(String.format("%.2f", val.doubleValue()));
            readWeightsFromSliders();
            scoringWeights.save(WEIGHTS_PATH);
            if (weightsSavedLabel != null) weightsSavedLabel.setText("Weights saved");
        });
    }
    
    private void readWeightsFromSliders() {
        if (scoringWeights == null) scoringWeights = new ScoringWeights();
        if (wTechnicalSlider != null) scoringWeights.wTechnical = (float) wTechnicalSlider.getValue();
        if (wVisualAppealSlider != null) scoringWeights.wVisualAppeal = (float) wVisualAppealSlider.getValue();
        if (wSemanticSlider != null) scoringWeights.wSemantic = (float) wSemanticSlider.getValue();
        if (wContextSlider != null) scoringWeights.wContext = (float) wContextSlider.getValue();
        if (wSimilaritySlider != null) scoringWeights.similarityThreshold = (float) wSimilaritySlider.getValue();
    }
    
    private void applyWeightsToSliders(ScoringWeights w) {
        if (w == null) return;
        if (wTechnicalSlider != null) wTechnicalSlider.setValue(w.wTechnical);
        if (wVisualAppealSlider != null) wVisualAppealSlider.setValue(w.wVisualAppeal);
        if (wSemanticSlider != null) wSemanticSlider.setValue(w.wSemantic);
        if (wContextSlider != null) wContextSlider.setValue(w.wContext);
        if (wSimilaritySlider != null) wSimilaritySlider.setValue(w.similarityThreshold);
    }
    
    @FXML
    private void onResetWeights() {
        scoringWeights = new ScoringWeights();
        applyWeightsToSliders(scoringWeights);
        scoringWeights.save(WEIGHTS_PATH);
        if (weightsSavedLabel != null) weightsSavedLabel.setText("Reset to defaults");
        logger.info("[SCORING-UI] Weights reset to defaults");
    }
    
    @FXML
    private void onRunScoring() {
        Cluster selected = clusterListView.getSelectionModel().getSelectedItem();
        if (selected == null) {
            showAlert("Select a photo cluster first.");
            return;
        }
        if (currentPhotoFolder == null) {
            showAlert("No photo folder loaded.");
            return;
        }
        
        int clusterId = selected.getId();
        List<Photo> clusterPhotos = selected.getPhotos();
        String clusterLabel = selected.getLabel() != null ? selected.getLabel() : "Cluster " + clusterId;
        
        logger.info("[SCORING-UI] ========== Running scoring for '{}' (cluster {}, {} photos) ==========",
                clusterLabel, clusterId, clusterPhotos.size());
        
        readWeightsFromSliders();
        
        statusLabel.setText("Scoring photos for " + clusterLabel + "...");
        progressBar.setVisible(true);
        progressBar.setProgress(-1);
        if (runScoringButton != null) runScoringButton.setDisable(true);
        
        Task<List<PhotoScore>> task = new Task<>() {
            @Override
            protected List<PhotoScore> call() {
                scoringService = new PhotoScoringService();
                if (clipModel != null && clipModel.isInitialized()) {
                    scoringService.setClipModel(clipModel);
                }
                if (textEmbeddings != null) {
                    scoringService.setTextEmbeddings(textEmbeddings);
                }
                // Use pre-cached thumbnail JPEGs for fast scoring
                Path thumbDir = currentPhotoFolder.resolve(".labeling-cache").resolve("thumbnails");
                if (java.nio.file.Files.isDirectory(thumbDir)) {
                    scoringService.setThumbnailDir(thumbDir);
                }
                scoringService.setProgressCallback((current, total) ->
                    Platform.runLater(() -> {
                        statusLabel.setText(String.format("Scoring %s: %d/%d photos", clusterLabel, current, total));
                        if (total > 0) progressBar.setProgress((double) current / total);
                    }));
                return scoringService.scoreCluster(clusterId, clusterPhotos, currentPhotoFolder, scoringWeights);
            }
        };
        
        task.setOnSucceeded(e -> Platform.runLater(() -> {
            progressBar.setVisible(false);
            if (runScoringButton != null) runScoringButton.setDisable(false);
            
            List<PhotoScore> scores = task.getValue();
            clusterAllScores.put(clusterId, scores);
            
            List<PhotoScore> bestPicks = PhotoScoringService.selectBestPicks(scores, 0.80f);
            // Filter out best picks scoring below 4.0 (documents, useless objects)
            bestPicks.removeIf(p -> p.finalScore < 4.0f);
            
            clusterBestPicks.put(clusterId, bestPicks);
            displayBestPicks(bestPicks);
            applyScoresToTiles(scores);
            
            statusLabel.setText(String.format("Scoring complete for %s: %d photos scored, %d best picks",
                    clusterLabel, scores.size(), bestPicks.size()));
            logger.info("[SCORING-UI] Scoring complete: {} photos, {} best picks (filtered <4.0)",
                    scores.size(), bestPicks.size());
        }));
        
        task.setOnFailed(e -> Platform.runLater(() -> {
            progressBar.setVisible(false);
            if (runScoringButton != null) runScoringButton.setDisable(false);
            Throwable ex = task.getException();
            logger.error("[SCORING-UI] Scoring failed", ex);
            statusLabel.setText("Scoring failed: " + ex.getMessage());
            showAlert("Scoring failed:\n" + ex.getMessage());
        }));
        
        new Thread(task, "photo-scoring").start();
    }
    
    private void displayBestPicks(List<PhotoScore> bestPicks) {
        if (bestPicksSection == null || bestPicksPane == null) return;
        
        bestPicksPane.getChildren().clear();
        
        if (bestPicks.isEmpty()) {
            hideBestPicks();
            return;
        }
        
        for (PhotoScore pick : bestPicks) {
            String imgPath = pick.imagePath;
            if (imgPath == null || imgPath.isBlank()) continue;
            
            try {
                // Use pre-cached thumbnail JPEG when available (fast, no HEIC conversion)
                Image img = null;
                if (currentPhotoFolder != null) {
                    String fileName = Path.of(imgPath).getFileName().toString();
                    int dotIdx = fileName.lastIndexOf('.');
                    String baseName = dotIdx > 0 ? fileName.substring(0, dotIdx) : fileName;
                    Path thumbPath = currentPhotoFolder.resolve(".labeling-cache").resolve("thumbnails").resolve(baseName + ".jpg");
                    if (Files.exists(thumbPath)) {
                        img = new Image(new FileInputStream(thumbPath.toFile()), 110, 110, true, true);
                    }
                }
                if (img == null) {
                    java.awt.image.BufferedImage bimg = com.labelingvector.util.ImageUtils.loadThumbnail(Path.of(imgPath), 110);
                    img = javafx.embed.swing.SwingFXUtils.toFXImage(bimg, null);
                    bimg.flush();
                }
                ImageView iv = new ImageView(img);
                iv.setFitWidth(110);
                iv.setFitHeight(110);
                iv.setPreserveRatio(true);
                
                Label scoreBadge = new Label(String.format("%.1f", pick.finalScore));
                scoreBadge.setStyle("-fx-background-color: #F57F17; -fx-text-fill: white; " +
                        "-fx-font-weight: bold; -fx-font-size: 11; -fx-padding: 1 4; " +
                        "-fx-background-radius: 3;");
                StackPane.setAlignment(scoreBadge, javafx.geometry.Pos.TOP_RIGHT);
                StackPane.setMargin(scoreBadge, new javafx.geometry.Insets(3, 3, 0, 0));
                
                StackPane tile = new StackPane(iv, scoreBadge);
                tile.setStyle("-fx-border-color: #F9A825; -fx-border-width: 2; -fx-padding: 2; " +
                        "-fx-background-color: white;");
                tile.setPrefSize(116, 116);
                
                Tooltip tooltip = new Tooltip(String.format("Score: %.1f / 10\nGroup: %d\n%s",
                        pick.finalScore, pick.similarityGroup, Path.of(imgPath).getFileName()));
                Tooltip.install(tile, tooltip);
                
                final int pickIndex = bestPicksPane.getChildren().size();
                tile.setOnMouseClicked(ev -> {
                    if (photoViewerOverlay != null) {
                        photoViewerOverlay.showBestPick(bestPicks, pickIndex, currentPhotoFolder);
                    }
                });
                tile.setStyle(tile.getStyle() + "-fx-cursor: hand;");
                
                bestPicksPane.getChildren().add(tile);
            } catch (Exception ex) {
                logger.debug("[SCORING-UI] Failed to load best pick thumbnail: {}", imgPath);
            }
        }
        
        if (bestPicksCount != null) {
            bestPicksCount.setText(bestPicks.size() + " selected");
        }
        bestPicksSection.setVisible(true);
        bestPicksSection.setManaged(true);
    }
    
    /**
     * Apply scores to the current photo tiles, showing score badge + breakdown under tags.
     */
    private void applyScoresToTiles(List<PhotoScore> scores) {
        if (scores == null || currentTiles.isEmpty()) return;
        // Build lookup by image path
        Map<String, PhotoScore> scoreByPath = new HashMap<>();
        for (PhotoScore s : scores) {
            if (s.imagePath != null) scoreByPath.put(s.imagePath, s);
        }
        boolean visible = showScoresCheckbox != null && showScoresCheckbox.isSelected();
        for (PhotoTile tile : currentTiles) {
            String path = tile.getPhoto().getFilePath().toString();
            PhotoScore score = scoreByPath.get(path);
            if (score != null) {
                tile.setScore(score);
                tile.setScoreVisible(visible);
            }
        }
    }

    private void hideBestPicks() {
        if (bestPicksSection != null) {
            bestPicksSection.setVisible(false);
            bestPicksSection.setManaged(false);
        }
    }
}
