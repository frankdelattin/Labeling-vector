package com.labelingvector.ui;

import com.labelingvector.clip.ClipModel;
import com.labelingvector.clip.TextEmbeddings;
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
import java.util.ArrayList;
import java.util.List;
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
    
    private Stage stage;
    private ClipModel clipModel;
    private TextEmbeddings textEmbeddings;
    private LabelingService labelingService;
    private ClusteringService clusteringService;
    private MetadataWriterService metadataWriter;
    private ClusterDescriptionService clusterDescriber;
    private ObservableList<Cluster> clusters;
    private List<Photo> photos;
    private boolean modelInitialized = false;
    private boolean sequenceRunning = false;
    private List<PhotoTile> currentTiles = new ArrayList<>();
    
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
        setupSlider(tagsThresholdSlider, tagsThresholdLabel, 0.23);
        setupSlider(scenesThresholdSlider, scenesThresholdLabel, 0.24);
        setupSlider(objectsThresholdSlider, objectsThresholdLabel, 0.24);
        setupSlider(activitiesThresholdSlider, activitiesThresholdLabel, 0.23);
        setupSlider(propertiesThresholdSlider, propertiesThresholdLabel, 0.22);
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
        
        loadPhotosAsync(path);
    }
    
    private void loadPhotosAsync(Path folderPath) {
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
        if (!modelInitialized) {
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
            statusLabel.setText(String.format("Sequence complete: %d clusters processed", clusters.size()));
            logger.info("Sequence run complete: {} clusters", clusters.size());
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
                labelingService.processCluster(cluster, processed -> {
                    Platform.runLater(() -> {
                        progressBar.setProgress((double) processed / total);
                        statusLabel.setText(String.format("Sequence [%d/%d]: Cluster %d - %d/%d photos...",
                            index + 1, clusters.size(), cluster.getId(), processed, total));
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
                
                Platform.runLater(() -> statusLabel.setText(
                    String.format("Sequence [%d/%d]: Generating description for cluster %d...",
                        index + 1, clusters.size(), cluster.getId())));
                clusterDescriber.describeCluster(cluster);
                
                return null;
            }
        };
        
        task.setOnSucceeded(e -> {
            String descInfo = cluster.getLabel() != null
                ? String.format(" → \"%s\"", cluster.getLabel())
                : "";
            logger.info("Sequence [{}/{}]: Cluster {} done{}",
                index + 1, clusters.size(), cluster.getId(), descInfo);
            statusLabel.setText(String.format("Sequence [%d/%d]: Cluster %d done%s",
                index + 1, clusters.size(), cluster.getId(), descInfo));
            clusterListView.refresh();
            refreshPhotoTiles();
            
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
                
                // Generate LLM description and label for the cluster
                Platform.runLater(() -> statusLabel.setText("Generating cluster description via LLM..."));
                clusterDescriber.describeCluster(cluster);
                
                return null;
            }
        };
        
        task.setOnSucceeded(e -> {
            progressBar.setVisible(false);
            runButton.setDisable(false);
            String descInfo = cluster.getLabel() != null 
                ? String.format(" | \"%s\" - %s", cluster.getLabel(), cluster.getDescription())
                : "";
            statusLabel.setText(String.format("Cluster %d tagged: %d photos processed%s", 
                cluster.getId(), cluster.getProcessedCount(), descInfo));
            clusterListView.refresh();
            refreshPhotoTiles();
            
            int tagged = cluster.getProcessedCount();
            photoGridCount.setText(String.format("%d photos (%d tagged)", 
                cluster.getPhotoCount(), tagged));
            logger.info("Photo grid refreshed with tags for cluster {}", cluster.getId());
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
        
        statusLabel.setText("Loading thumbnails for cluster " + cluster.getId() + "...");
        
        for (Photo photo : cluster.getPhotos()) {
            PhotoTile tile = new PhotoTile(photo);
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
