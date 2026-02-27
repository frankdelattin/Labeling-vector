package com.labelingvector.ui;

import com.labelingvector.model.ImageMetadata;
import com.labelingvector.model.LabelHit;
import com.labelingvector.model.Photo;
import com.labelingvector.scoring.PhotoScore;
import com.labelingvector.util.ImageUtils;
import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.drew.imaging.ImageMetadataReader;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;

import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;

/**
 * Fullscreen photo viewer overlay with left/right navigation.
 * Supports two modes:
 *   - Photo mode: shows tags underneath the image
 *   - Best picks mode: shows score breakdown underneath the image
 */
public class PhotoViewerOverlay extends StackPane {

    private static final Logger logger = LoggerFactory.getLogger(PhotoViewerOverlay.class);

    private final ImageView mainImageView;
    private final VBox infoPanel;
    private final Label counterLabel;
    private final Label fileNameLabel;
    private final StackPane imageContainer;

    // Photo mode data
    private List<Photo> photos;
    private Path photoFolder;

    // Best picks mode data
    private List<PhotoScore> bestPicks;

    private int currentIndex = 0;
    private boolean isBestPicksMode = false;

    public PhotoViewerOverlay() {
        setStyle("-fx-background-color: rgba(0, 0, 0, 0.95);");
        setVisible(false);
        setManaged(false);

        // Main image — takes up most of the screen
        mainImageView = new ImageView();
        mainImageView.setPreserveRatio(true);
        mainImageView.setSmooth(true);

        // Image container fills available space
        imageContainer = new StackPane(mainImageView);
        imageContainer.setAlignment(Pos.CENTER);
        VBox.setVgrow(imageContainer, Priority.ALWAYS);

        // Filename + counter on one line
        fileNameLabel = new Label();
        fileNameLabel.setFont(Font.font("System", FontWeight.BOLD, 13));
        fileNameLabel.setTextFill(Color.WHITE);

        counterLabel = new Label();
        counterLabel.setFont(Font.font("System", 12));
        counterLabel.setTextFill(Color.web("#999"));

        HBox headerRow = new HBox(12, fileNameLabel, counterLabel);
        headerRow.setAlignment(Pos.CENTER);

        // Info panel — compact, at bottom
        infoPanel = new VBox(4);
        infoPanel.setAlignment(Pos.CENTER);
        infoPanel.setPadding(new Insets(8, 16, 8, 16));
        infoPanel.setMaxHeight(200);

        ScrollPane infoScroll = new ScrollPane(infoPanel);
        infoScroll.setFitToWidth(true);
        infoScroll.setMaxHeight(200);
        infoScroll.setPrefHeight(Region.USE_COMPUTED_SIZE);
        infoScroll.setStyle("-fx-background: transparent; -fx-background-color: transparent;");
        infoScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        infoScroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);

        VBox bottomBar = new VBox(4, headerRow, infoScroll);
        bottomBar.setAlignment(Pos.CENTER);
        bottomBar.setPadding(new Insets(6, 40, 10, 40));
        bottomBar.setStyle("-fx-background-color: rgba(0, 0, 0, 0.75);");
        bottomBar.setMaxHeight(Region.USE_PREF_SIZE);

        // Main vertical layout: image on top (grows), info bar at bottom (fixed)
        VBox mainLayout = new VBox(0, imageContainer, bottomBar);
        mainLayout.setAlignment(Pos.CENTER);
        mainLayout.setPadding(new Insets(10, 60, 0, 60));

        // Close button
        Label closeBtn = new Label("\u2715");
        closeBtn.setFont(Font.font("System", FontWeight.BOLD, 22));
        closeBtn.setTextFill(Color.WHITE);
        closeBtn.setStyle("-fx-cursor: hand; -fx-padding: 6 12; -fx-background-color: rgba(255,255,255,0.1); -fx-background-radius: 16;");
        closeBtn.setOnMouseClicked(e -> { e.consume(); hide(); });
        StackPane.setAlignment(closeBtn, Pos.TOP_RIGHT);
        StackPane.setMargin(closeBtn, new Insets(12, 18, 0, 0));

        // Left/right nav zones — tall, on edges
        Region navLeft = new Region();
        navLeft.setPrefWidth(60);
        navLeft.setMaxWidth(60);
        navLeft.setStyle("-fx-cursor: hand;");
        navLeft.setOnMouseClicked(e -> { e.consume(); navigate(-1); });
        StackPane.setAlignment(navLeft, Pos.CENTER_LEFT);

        Region navRight = new Region();
        navRight.setPrefWidth(60);
        navRight.setMaxWidth(60);
        navRight.setStyle("-fx-cursor: hand;");
        navRight.setOnMouseClicked(e -> { e.consume(); navigate(1); });
        StackPane.setAlignment(navRight, Pos.CENTER_RIGHT);

        navLeft.prefHeightProperty().bind(heightProperty().subtract(100));
        navRight.prefHeightProperty().bind(heightProperty().subtract(100));

        // Arrow indicators
        Label leftArrow = new Label("\u276E");
        leftArrow.setFont(Font.font("System", FontWeight.BOLD, 32));
        leftArrow.setTextFill(Color.web("#ffffff50"));
        leftArrow.setMouseTransparent(true);
        StackPane.setAlignment(leftArrow, Pos.CENTER_LEFT);
        StackPane.setMargin(leftArrow, new Insets(0, 0, 0, 16));

        Label rightArrow = new Label("\u276F");
        rightArrow.setFont(Font.font("System", FontWeight.BOLD, 32));
        rightArrow.setTextFill(Color.web("#ffffff50"));
        rightArrow.setMouseTransparent(true);
        StackPane.setAlignment(rightArrow, Pos.CENTER_RIGHT);
        StackPane.setMargin(rightArrow, new Insets(0, 16, 0, 0));

        getChildren().addAll(mainLayout, navLeft, navRight, leftArrow, rightArrow, closeBtn);

        // Bind image size to the image container, leaving room for nav
        mainImageView.fitWidthProperty().bind(imageContainer.widthProperty().subtract(40));
        mainImageView.fitHeightProperty().bind(imageContainer.heightProperty().subtract(10));

        // Keyboard navigation
        setFocusTraversable(true);
        setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.LEFT || e.getCode() == KeyCode.A) navigate(-1);
            else if (e.getCode() == KeyCode.RIGHT || e.getCode() == KeyCode.D) navigate(1);
            else if (e.getCode() == KeyCode.ESCAPE) hide();
            e.consume();
        });
    }

    /**
     * Show in photo grid mode: displays tags underneath.
     */
    public void showPhoto(List<Photo> photos, int index, Path photoFolder) {
        this.photos = photos;
        this.photoFolder = photoFolder;
        this.bestPicks = null;
        this.isBestPicksMode = false;
        this.currentIndex = Math.max(0, Math.min(index, photos.size() - 1));
        show();
        displayCurrent();
    }

    /**
     * Show in best picks mode: displays score breakdown underneath.
     */
    public void showBestPick(List<PhotoScore> bestPicks, int index, Path photoFolder) {
        this.bestPicks = bestPicks;
        this.photoFolder = photoFolder;
        this.photos = null;
        this.isBestPicksMode = true;
        this.currentIndex = Math.max(0, Math.min(index, bestPicks.size() - 1));
        show();
        displayCurrent();
    }

    private void show() {
        setVisible(true);
        setManaged(true);
        toFront();
        Platform.runLater(this::requestFocus);
    }

    public void hide() {
        setVisible(false);
        setManaged(false);
        mainImageView.setImage(null);
    }

    private void navigate(int direction) {
        int size = isBestPicksMode ? (bestPicks != null ? bestPicks.size() : 0)
                                    : (photos != null ? photos.size() : 0);
        if (size == 0) return;
        currentIndex = (currentIndex + direction + size) % size;
        displayCurrent();
    }

    private void displayCurrent() {
        if (isBestPicksMode) {
            displayBestPickAtIndex();
        } else {
            displayPhotoAtIndex();
        }
    }

    // ══════════════════════════════════════════════════════════════
    //  Photo mode — tags display
    // ══════════════════════════════════════════════════════════════

    private void displayPhotoAtIndex() {
        if (photos == null || currentIndex < 0 || currentIndex >= photos.size()) return;
        Photo photo = photos.get(currentIndex);

        loadFullResImage(photo.getFilePath().toString());
        fileNameLabel.setText(photo.getFileName());
        counterLabel.setText(String.format("%d / %d", currentIndex + 1, photos.size()));

        infoPanel.getChildren().clear();

        ImageMetadata meta = photo.getMetadata();
        if (meta != null) {
            addTagSection("Tags", meta.getTopTags(), "#2196F3");
            addTagSection("Scenes", meta.getScenes(), "#4CAF50");
            addTagSection("Objects", meta.getObjects(), "#FF9800");
            addTagSection("Activities", meta.getActivities(), "#9C27B0");
            addTagSection("Properties", meta.getProperties(), "#607D8B");
        } else {
            Label noTags = new Label("Not tagged");
            noTags.setTextFill(Color.web("#888"));
            noTags.setFont(Font.font("System", 11));
            infoPanel.getChildren().add(noTags);
        }
    }

    private void addTagSection(String groupName, List<LabelHit> hits, String color) {
        if (hits == null || hits.isEmpty()) return;

        FlowPane chipPane = new FlowPane(5, 3);
        chipPane.setAlignment(Pos.CENTER);

        Label groupLabel = new Label(groupName + ":");
        groupLabel.setTextFill(Color.web("#aaa"));
        groupLabel.setFont(Font.font("System", FontWeight.BOLD, 10));
        chipPane.getChildren().add(groupLabel);

        for (LabelHit hit : hits) {
            Label chip = new Label(String.format("%s (%.0f%%)", hit.getLabel(), hit.getScore() * 100));
            chip.setStyle(String.format(
                    "-fx-background-color: %s; -fx-text-fill: white; -fx-padding: 1 6; " +
                    "-fx-background-radius: 8; -fx-font-size: 10px;", color));
            chipPane.getChildren().add(chip);
        }
        infoPanel.getChildren().add(chipPane);
    }

    // ══════════════════════════════════════════════════════════════
    //  Best picks mode — score breakdown
    // ══════════════════════════════════════════════════════════════

    private void displayBestPickAtIndex() {
        if (bestPicks == null || currentIndex < 0 || currentIndex >= bestPicks.size()) return;
        PhotoScore pick = bestPicks.get(currentIndex);

        loadFullResImage(pick.imagePath);
        String fileName = pick.imagePath != null ? Path.of(pick.imagePath).getFileName().toString() : "?";
        fileNameLabel.setText(fileName);
        counterLabel.setText(String.format("Best Pick %d / %d", currentIndex + 1, bestPicks.size()));

        infoPanel.getChildren().clear();

        // Score + school cards in one compact row
        HBox scoreRow = new HBox(10);
        scoreRow.setAlignment(Pos.CENTER);

        // Big score badge
        Label scoreBadge = new Label(String.format("%.1f", pick.finalScore));
        scoreBadge.setFont(Font.font("System", FontWeight.BOLD, 24));
        scoreBadge.setTextFill(Color.web("#F57F17"));
        VBox scoreBadgeBox = new VBox(scoreBadge, smallLabel("/ 10", "#999"));
        scoreBadgeBox.setAlignment(Pos.CENTER);
        scoreBadgeBox.setPadding(new Insets(0, 10, 0, 0));

        scoreRow.getChildren().addAll(
                scoreBadgeBox,
                buildSchoolCard("Technical", pick.schoolTechnical, "#1976D2",
                        String.format("Sharp %.0f%%  Noise %.0f%%  Exp %.0f%%",
                                pick.sharpnessNorm * 100, pick.noiseNorm * 100, pick.exposureNorm * 100)),
                buildSchoolCard("Visual", pick.schoolVisualAppeal, "#388E3C",
                        String.format("Color %.0f%%  Sat %.0f%%  Warmth %.0f%%",
                                pick.colorRichnessNorm * 100, pick.saturationNorm * 100, pick.warmthNorm * 100)),
                buildSchoolCard("Semantic", pick.schoolSemantic, "#7B1FA2",
                        String.format("CLIP %.0f%%  Tags %.0f%%  Face %.0f%%",
                                pick.clipAestheticNorm * 100, pick.tagBoostNorm * 100, pick.faceBonusNorm * 100)),
                buildSchoolCard("Context", pick.schoolContext, "#E65100",
                        String.format("Golden %.2f  Res %.2f",
                                pick.goldenHourBoost, pick.resolutionBonus))
        );
        infoPanel.getChildren().add(scoreRow);
    }

    private Label smallLabel(String text, String color) {
        Label l = new Label(text);
        l.setFont(Font.font("System", 9));
        l.setTextFill(Color.web(color));
        return l;
    }

    private VBox buildSchoolCard(String name, float score, String color, String details) {
        VBox card = new VBox(2);
        card.setAlignment(Pos.CENTER);
        card.setPadding(new Insets(4, 8, 4, 8));
        card.setStyle(String.format(
                "-fx-background-color: rgba(255,255,255,0.06); -fx-background-radius: 5; " +
                "-fx-border-color: %s; -fx-border-width: 0 0 2 0; -fx-border-radius: 5;", color));
        card.setPrefWidth(165);

        Label nameLabel = new Label(name);
        nameLabel.setFont(Font.font("System", FontWeight.BOLD, 10));
        nameLabel.setTextFill(Color.WHITE);

        Label scoreLabel = new Label(String.format("%.0f%%", score * 100));
        scoreLabel.setFont(Font.font("System", FontWeight.BOLD, 15));
        scoreLabel.setTextFill(Color.web(color));

        Label detailLabel = new Label(details);
        detailLabel.setFont(Font.font("System", 8));
        detailLabel.setTextFill(Color.web("#bbb"));
        detailLabel.setWrapText(true);
        detailLabel.setMaxWidth(155);

        card.getChildren().addAll(nameLabel, scoreLabel, detailLabel);
        return card;
    }

    // ══════════════════════════════════════════════════════════════
    //  Image loading — always full resolution original
    // ══════════════════════════════════════════════════════════════

    private void loadFullResImage(String imagePath) {
        if (imagePath == null) return;
        mainImageView.setImage(null);

        try {
            Path path = Path.of(imagePath);
            String name = path.getFileName().toString().toLowerCase();
            BufferedImage bimg = null;

            if (name.endsWith(".heic") || name.endsWith(".heif")) {
                bimg = ImageUtils.loadImage(path);
            } else {
                bimg = ImageIO.read(path.toFile());
            }

            if (bimg != null) {
                bimg = applyExifOrientation(path, bimg);
                mainImageView.setImage(SwingFXUtils.toFXImage(bimg, null));
                bimg.flush();
            }
        } catch (Exception e) {
            logger.warn("[VIEWER] Failed to load full-res image: {}", e.getMessage());
            mainImageView.setImage(null);
        }
    }

    private BufferedImage applyExifOrientation(Path path, BufferedImage img) {
        try {
            Metadata metadata = ImageMetadataReader.readMetadata(path.toFile());
            ExifIFD0Directory exif = metadata.getFirstDirectoryOfType(ExifIFD0Directory.class);
            if (exif == null || !exif.containsTag(ExifIFD0Directory.TAG_ORIENTATION)) return img;

            int orientation = exif.getInt(ExifIFD0Directory.TAG_ORIENTATION);
            AffineTransform transform = new AffineTransform();
            int w = img.getWidth(), h = img.getHeight();

            switch (orientation) {
                case 1: return img; // normal
                case 2: // flip horizontal
                    transform.scale(-1, 1); transform.translate(-w, 0); break;
                case 3: // rotate 180
                    transform.rotate(Math.PI, w / 2.0, h / 2.0); break;
                case 4: // flip vertical
                    transform.scale(1, -1); transform.translate(0, -h); break;
                case 5: // transpose (rotate 90 CW + flip horizontal)
                    transform.rotate(Math.PI / 2); transform.scale(1, -1); break;
                case 6: // rotate 90 CW
                    transform.rotate(Math.PI / 2); transform.translate(0, -h); break;
                case 7: // transverse (rotate 90 CCW + flip horizontal)
                    transform.rotate(-Math.PI / 2); transform.scale(1, -1); transform.translate(-w, 0); break;
                case 8: // rotate 90 CCW
                    transform.rotate(-Math.PI / 2); transform.translate(-w, 0); break;
                default: return img;
            }

            boolean swap = orientation >= 5 && orientation <= 8;
            int newW = swap ? h : w;
            int newH = swap ? w : h;
            BufferedImage rotated = new BufferedImage(newW, newH, img.getType() != 0 ? img.getType() : BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g = rotated.createGraphics();
            g.setTransform(transform);
            g.drawImage(img, 0, 0, null);
            g.dispose();
            return rotated;
        } catch (Exception e) {
            logger.debug("[VIEWER] Could not read EXIF orientation: {}", e.getMessage());
            return img;
        }
    }
}
