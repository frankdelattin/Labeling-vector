package com.labelingvector;

import com.labelingvector.ui.MainController;
import com.labelingvector.ui.PhotoViewerOverlay;
import javafx.application.Application;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.layout.StackPane;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Main application entry point for Labeling-vector.
 */
public class App extends Application {
    
    private static final Logger logger = LoggerFactory.getLogger(App.class);
    
    @Override
    public void start(Stage primaryStage) throws Exception {
        logger.info("Starting Labeling-vector application");
        
        FXMLLoader loader = new FXMLLoader(getClass().getResource("/fxml/main.fxml"));
        Parent root = loader.load();
        
        MainController controller = loader.getController();
        
        // Wrap in StackPane so the photo viewer overlay can layer on top
        StackPane overlayRoot = new StackPane();
        overlayRoot.getChildren().add(root);
        PhotoViewerOverlay viewerOverlay = new PhotoViewerOverlay();
        overlayRoot.getChildren().add(viewerOverlay);
        
        controller.setStage(primaryStage);
        controller.setPhotoViewerOverlay(viewerOverlay);
        
        Scene scene = new Scene(overlayRoot, 1200, 800);
        scene.getStylesheets().add(getClass().getResource("/css/styles.css").toExternalForm());
        
        primaryStage.setTitle("Labeling-vector - AI Photo Labeling");
        primaryStage.setScene(scene);
        primaryStage.setMinWidth(900);
        primaryStage.setMinHeight(600);
        primaryStage.show();
        
        logger.info("Application started successfully");
    }
    
    @Override
    public void stop() throws Exception {
        logger.info("Shutting down application");
        super.stop();
    }
    
    public static void main(String[] args) {
        launch(args);
    }
}
