package com.labelingvector.ui;

import com.labelingvector.model.Cluster;
import javafx.geometry.Insets;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;

import java.time.format.DateTimeFormatter;

/**
 * Custom list cell for displaying cluster information.
 */
public class ClusterListCell extends ListCell<Cluster> {
    
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    
    private final HBox container;
    private final Circle statusIndicator;
    private final VBox textContainer;
    private final Label titleLabel;
    private final Label detailsLabel;
    private final Label countLabel;
    private final Label descriptionLabel;
    
    public ClusterListCell() {
        container = new HBox(10);
        container.setPadding(new Insets(8));
        
        statusIndicator = new Circle(8);
        
        textContainer = new VBox(4);
        HBox.setHgrow(textContainer, Priority.ALWAYS);
        
        titleLabel = new Label();
        titleLabel.setStyle("-fx-font-weight: bold; -fx-font-size: 14px;");
        
        detailsLabel = new Label();
        detailsLabel.setStyle("-fx-text-fill: #666666; -fx-font-size: 12px;");
        
        descriptionLabel = new Label();
        descriptionLabel.setStyle("-fx-text-fill: #336699; -fx-font-size: 11px; -fx-font-style: italic;");
        descriptionLabel.setWrapText(true);
        descriptionLabel.setMaxWidth(250);
        
        countLabel = new Label();
        countLabel.setStyle("-fx-font-size: 12px;");
        
        textContainer.getChildren().addAll(titleLabel, detailsLabel, descriptionLabel);
        container.getChildren().addAll(statusIndicator, textContainer, countLabel);
    }
    
    @Override
    protected void updateItem(Cluster cluster, boolean empty) {
        super.updateItem(cluster, empty);
        
        if (empty || cluster == null) {
            setGraphic(null);
            setText(null);
            return;
        }
        
        if (cluster.getLabel() != null && !cluster.getLabel().isEmpty()) {
            titleLabel.setText(cluster.getLabel());
        } else {
            titleLabel.setText("Cluster " + cluster.getId());
        }
        
        String timeRange = formatTimeRange(cluster);
        detailsLabel.setText(timeRange);
        
        if (cluster.getDescription() != null && !cluster.getDescription().isEmpty()) {
            descriptionLabel.setText(cluster.getDescription());
            descriptionLabel.setVisible(true);
            descriptionLabel.setManaged(true);
        } else {
            descriptionLabel.setVisible(false);
            descriptionLabel.setManaged(false);
        }
        
        int total = cluster.getPhotoCount();
        int processed = cluster.getProcessedCount();
        countLabel.setText(String.format("%d photos", total));
        
        if (cluster.isTagged()) {
            statusIndicator.setFill(Color.GREEN);
            countLabel.setText(String.format("%d/%d tagged", processed, total));
        } else if (processed > 0) {
            statusIndicator.setFill(Color.ORANGE);
            countLabel.setText(String.format("%d/%d processed", processed, total));
        } else {
            statusIndicator.setFill(Color.LIGHTGRAY);
        }
        
        setGraphic(container);
    }
    
    private String formatTimeRange(Cluster cluster) {
        if (cluster.getStartTime() == null) {
            return "No timestamp";
        }
        
        String start = cluster.getStartTime().format(DATE_FORMAT);
        
        if (cluster.getEndTime() == null || cluster.getStartTime().equals(cluster.getEndTime())) {
            return start;
        }
        
        if (cluster.getStartTime().toLocalDate().equals(cluster.getEndTime().toLocalDate())) {
            return start + " - " + cluster.getEndTime().format(DateTimeFormatter.ofPattern("HH:mm"));
        }
        
        return start + " - " + cluster.getEndTime().format(DATE_FORMAT);
    }
}
