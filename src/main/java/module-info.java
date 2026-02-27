module com.labelingvector {
    requires javafx.controls;
    requires javafx.fxml;
    requires javafx.swing;
    requires com.google.gson;
    requires org.slf4j;
    requires ai.djl.api;
    requires ai.djl.pytorch_engine;
    requires ai.djl.tokenizers;
    requires metadata.extractor;
    requires com.microsoft.onnxruntime;
    requires java.desktop;
    requires java.net.http;
    requires java.sql;
    requires jdk.httpserver;
    
    uses ai.djl.repository.zoo.ZooProvider;
    uses ai.djl.engine.EngineProvider;
    
    opens com.labelingvector to javafx.fxml;
    opens com.labelingvector.ui to javafx.fxml;
    opens com.labelingvector.model to com.google.gson;
    opens com.labelingvector.service to com.google.gson;
    opens com.labelingvector.clip to com.google.gson;
    opens com.labelingvector.dropbox to com.google.gson;
    opens com.labelingvector.face to com.google.gson;
    opens com.labelingvector.scoring to com.google.gson;
    
    exports com.labelingvector;
    exports com.labelingvector.ui;
    exports com.labelingvector.model;
    exports com.labelingvector.service;
    exports com.labelingvector.clip;
    exports com.labelingvector.util;
    exports com.labelingvector.dropbox;
    exports com.labelingvector.face;
    exports com.labelingvector.scoring;
}
