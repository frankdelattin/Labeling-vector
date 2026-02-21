package com.labelingvector.ui;

import com.labelingvector.model.Cluster;
import javafx.geometry.Insets;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;

import java.time.format.DateTimeFormatter;
import java.util.Map;
import javafx.util.Duration;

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
    private final Label eventScoresLabel;
    private final Label timingLabel;
    
    public ClusterListCell() {
        container = new HBox(10);
        container.setPadding(new Insets(8));
        
        statusIndicator = new Circle(8);
        
        textContainer = new VBox(4);
        HBox.setHgrow(textContainer, Priority.ALWAYS);
        
        titleLabel = new Label();
        titleLabel.setStyle("-fx-font-weight: bold; -fx-font-size: 14px;");
        titleLabel.setWrapText(true);
        titleLabel.setMaxWidth(Double.MAX_VALUE);
        
        detailsLabel = new Label();
        detailsLabel.setStyle("-fx-text-fill: #666666; -fx-font-size: 12px;");
        
        descriptionLabel = new Label();
        descriptionLabel.setStyle("-fx-text-fill: #336699; -fx-font-size: 11px; -fx-font-style: italic;");
        descriptionLabel.setWrapText(true);
        descriptionLabel.setMaxWidth(Double.MAX_VALUE);
        
        eventScoresLabel = new Label();
        eventScoresLabel.setStyle("-fx-text-fill: #444444; -fx-font-size: 11px; -fx-font-family: monospace;");
        eventScoresLabel.setWrapText(true);
        eventScoresLabel.setMaxWidth(Double.MAX_VALUE);
        
        timingLabel = new Label();
        timingLabel.setStyle("-fx-text-fill: #999999; -fx-font-size: 10px; -fx-font-family: monospace;");
        timingLabel.setWrapText(true);
        timingLabel.setMaxWidth(Double.MAX_VALUE);
        
        countLabel = new Label();
        countLabel.setStyle("-fx-font-size: 12px;");
        
        textContainer.getChildren().addAll(titleLabel, detailsLabel, eventScoresLabel, descriptionLabel, timingLabel);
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
        
        Map<String, Double> scores = cluster.getEventTypeScores();
        if (scores != null && !scores.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            int count = 0;
            for (Map.Entry<String, Double> entry : scores.entrySet()) {
                if (entry.getValue() <= 0.0) break;
                if (count >= 5) break;
                sb.append(String.format("%s %.1f", entry.getKey(), entry.getValue()));
                count++;
                if (count < 5) sb.append("\n");
            }
            if (count > 0) {
                eventScoresLabel.setText(sb.toString());
                eventScoresLabel.setVisible(true);
                eventScoresLabel.setManaged(true);
            } else {
                eventScoresLabel.setVisible(false);
                eventScoresLabel.setManaged(false);
            }
        } else {
            eventScoresLabel.setVisible(false);
            eventScoresLabel.setManaged(false);
        }
        
        if (cluster.getProcessingReport() != null) {
            timingLabel.setVisible(true);
            timingLabel.setManaged(true);
            // Show compact one-line summary
            String report = cluster.getProcessingReport();
            String compact = extractTimingSummary(report);
            timingLabel.setText(compact);
            // Full report on hover
            Tooltip tip = new Tooltip(report);
            tip.setStyle("-fx-font-family: monospace; -fx-font-size: 11px;");
            tip.setWrapText(true);
            tip.setMaxWidth(400);
            tip.setShowDelay(Duration.millis(200));
            tip.setShowDuration(Duration.seconds(15));
            tip.setHideDelay(Duration.millis(200));
            Tooltip.install(container, tip);
        } else {
            timingLabel.setVisible(false);
            timingLabel.setManaged(false);
            Tooltip.uninstall(container, null);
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
    
    private String extractTimingSummary(String report) {
        // Extract key timing numbers and top event score for a compact display
        try {
            String tagLine = "", llmLine = "", totalLine = "", topScore = "";
            for (String line : report.split("\n")) {
                if (line.startsWith("Tag extraction:")) tagLine = line.trim();
                else if (line.startsWith("LLM")) llmLine = line.trim();
                else if (line.startsWith("Total:")) totalLine = line.trim();
                else if (line.trim().startsWith("1.") && topScore.isEmpty()) topScore = line.trim();
            }
            StringBuilder sb = new StringBuilder();
            if (!tagLine.isEmpty()) {
                sb.append("Tags: ").append(tagLine.replaceAll(".*?(\\d[\\d,]*ms).*\\|\\s*(\\d[\\d,]*ms).*", "$1 ($2/ph)"));
            }
            if (!totalLine.isEmpty()) {
                sb.append(" | ").append(totalLine.replaceAll(".*?(\\d+\\.\\d+s).*", "Total: $1"));
            }
            return sb.toString();
        } catch (Exception e) {
            return "Report available (hover)";
        }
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
