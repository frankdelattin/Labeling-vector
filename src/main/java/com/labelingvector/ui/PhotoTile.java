package com.labelingvector.ui;

import com.labelingvector.model.ImageMetadata;
import com.labelingvector.model.LabelHit;
import com.labelingvector.model.Photo;
import com.labelingvector.util.ImageUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.VBox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javafx.embed.swing.SwingFXUtils;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.List;

/**
 * A tile component that displays a photo thumbnail with its assigned tags underneath.
 */
public class PhotoTile extends VBox {

    private static final Logger logger = LoggerFactory.getLogger(PhotoTile.class);

    private static final double THUMBNAIL_SIZE = 160;
    private static final double TILE_WIDTH = 180;

    private final Photo photo;
    private final ImageView imageView;
    private final Label fileNameLabel;
    private final VBox tagContainer;
    private Path cachedThumbnailPath;

    public PhotoTile(Photo photo) {
        this(photo, null);
    }

    public PhotoTile(Photo photo, Path cachedThumbnailPath) {
        this.photo = photo;
        this.cachedThumbnailPath = cachedThumbnailPath;

        setAlignment(Pos.TOP_CENTER);
        setSpacing(4);
        setPadding(new Insets(6));
        setPrefWidth(TILE_WIDTH);
        setMaxWidth(TILE_WIDTH);
        getStyleClass().add("photo-tile");

        imageView = new ImageView();
        imageView.setFitWidth(THUMBNAIL_SIZE);
        imageView.setFitHeight(THUMBNAIL_SIZE);
        imageView.setPreserveRatio(true);
        imageView.setSmooth(true);
        imageView.getStyleClass().add("photo-thumbnail");
        loadThumbnail();

        fileNameLabel = new Label(photo.getFileName());
        fileNameLabel.setStyle("-fx-font-size: 10px; -fx-text-fill: #666;");
        fileNameLabel.setMaxWidth(TILE_WIDTH - 12);
        fileNameLabel.setWrapText(false);
        fileNameLabel.setEllipsisString("...");
        Tooltip.install(fileNameLabel, new Tooltip(photo.getFileName()));

        tagContainer = new VBox(2);
        tagContainer.setAlignment(Pos.TOP_CENTER);
        tagContainer.getStyleClass().add("tag-container");

        getChildren().addAll(imageView, fileNameLabel, tagContainer);

        refreshTags();
    }

    private void loadThumbnail() {
        try {
            // Try cached thumbnail first (instant JPEG load, no HEIC conversion)
            if (cachedThumbnailPath != null && cachedThumbnailPath.toFile().exists()) {
                String uri = cachedThumbnailPath.toUri().toString();
                Image image = new Image(uri, THUMBNAIL_SIZE, THUMBNAIL_SIZE, true, true, true);
                imageView.setImage(image);
                return;
            }

            String name = photo.getFileName().toLowerCase();
            if (name.endsWith(".heic") || name.endsWith(".heif")) {
                loadHeicThumbnail();
            } else {
                String uri = photo.getFilePath().toUri().toString();
                Image image = new Image(uri, THUMBNAIL_SIZE, THUMBNAIL_SIZE, true, true, true);
                imageView.setImage(image);
            }
        } catch (Exception e) {
            logger.warn("Failed to load thumbnail for '{}': {}", photo.getFileName(), e.getMessage());
            imageView.setImage(null);
        }
    }
    
    private void loadHeicThumbnail() {
        try {
            BufferedImage awtImage = ImageUtils.loadThumbnail(photo.getFilePath(), (int) THUMBNAIL_SIZE);
            Image fxImage = SwingFXUtils.toFXImage(awtImage, null);
            awtImage.flush();
            imageView.setImage(fxImage);
        } catch (Exception e) {
            logger.warn("Failed to load HEIC thumbnail for '{}': {}", photo.getFileName(), e.getMessage());
        }
    }

    /**
     * Refresh the tag display from the photo's current metadata.
     */
    public void refreshTags() {
        tagContainer.getChildren().clear();

        ImageMetadata metadata = photo.getMetadata();
        if (metadata == null) {
            Label noTags = new Label("Not tagged");
            noTags.setStyle("-fx-font-size: 10px; -fx-text-fill: #aaa; -fx-font-style: italic;");
            tagContainer.getChildren().add(noTags);
            return;
        }

        addTagRow("Tags", metadata.getTopTags(), "#2196F3");
        addTagRow("Scenes", metadata.getScenes(), "#4CAF50");
        addTagRow("Objects", metadata.getObjects(), "#FF9800");
        addTagRow("Activities", metadata.getActivities(), "#9C27B0");
        addTagRow("Props", metadata.getProperties(), "#607D8B");
    }

    private void addTagRow(String groupName, List<LabelHit> hits, String color) {
        if (hits == null || hits.isEmpty()) {
            return;
        }

        FlowPane chipPane = new FlowPane(3, 2);
        chipPane.setAlignment(Pos.CENTER_LEFT);
        chipPane.setMaxWidth(TILE_WIDTH - 12);

        for (LabelHit hit : hits) {
            Label chip = new Label(hit.getLabel());
            chip.getStyleClass().add("tag-chip");
            chip.setStyle(String.format(
                "-fx-background-color: %s; -fx-text-fill: white; -fx-padding: 1 5; " +
                "-fx-background-radius: 8; -fx-font-size: 9px;", color));
            Tooltip.install(chip, new Tooltip(
                String.format("%s: %s (%.3f)", groupName, hit.getLabel(), hit.getScore())));
            chipPane.getChildren().add(chip);
        }

        tagContainer.getChildren().add(chipPane);
    }

    private VBox scoreContainer;

    /**
     * Display scoring information under the tags, matching the best-picks badge style.
     */
    public void setScore(com.labelingvector.scoring.PhotoScore score) {
        if (scoreContainer == null) {
            scoreContainer = new VBox(1);
            scoreContainer.setAlignment(Pos.TOP_CENTER);
            getChildren().add(scoreContainer);
        }
        scoreContainer.getChildren().clear();
        if (score == null) return;

        Label scoreBadge = new Label(String.format("%.1f", score.finalScore));
        String badgeColor = score.finalScore >= 7 ? "#F57F17" : score.finalScore >= 5 ? "#FF9800" : "#9E9E9E";
        scoreBadge.setStyle(String.format(
                "-fx-background-color: %s; -fx-text-fill: white; -fx-font-weight: bold; " +
                "-fx-font-size: 14; -fx-padding: 1 6; -fx-background-radius: 3;", badgeColor));

        Label breakdown = new Label(String.format("T:%.0f V:%.0f S:%.0f",
                score.schoolTechnical * 100, score.schoolVisualAppeal * 100, score.schoolSemantic * 100));
        breakdown.setStyle("-fx-font-size: 11px; -fx-text-fill: #888;");

        FlowPane row = new FlowPane(4, 0);
        row.setAlignment(Pos.CENTER);
        row.getChildren().addAll(scoreBadge, breakdown);
        scoreContainer.getChildren().add(row);
    }

    /**
     * Show or hide the tag labels section.
     */
    public void setTagsVisible(boolean visible) {
        tagContainer.setVisible(visible);
        tagContainer.setManaged(visible);
    }

    /**
     * Show or hide the score section.
     */
    public void setScoreVisible(boolean visible) {
        if (scoreContainer != null) {
            scoreContainer.setVisible(visible);
            scoreContainer.setManaged(visible);
        }
    }

    /**
     * Release the image held by this tile to free memory.
     */
    public void releaseImage() {
        imageView.setImage(null);
    }

    public Photo getPhoto() {
        return photo;
    }
}
