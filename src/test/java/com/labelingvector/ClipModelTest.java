package com.labelingvector;

import com.labelingvector.clip.ClipModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for ClipModel: initialization state, error handling.
 * Note: Full model tests require DJL model download and are marked as integration tests.
 */
class ClipModelTest {
    
    private ClipModel clipModel;
    
    @BeforeEach
    void setUp() {
        clipModel = new ClipModel();
    }
    
    @AfterEach
    void tearDown() {
        if (clipModel != null) {
            clipModel.close();
        }
    }
    
    @Test
    void testInitialState_notInitialized() {
        assertFalse(clipModel.isInitialized());
    }
    
    @Test
    void testEmbeddingDimension() {
        assertEquals(512, clipModel.getEmbeddingDimension());
    }
    
    @Test
    void testEmbedImage_throwsWhenNotInitialized() {
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(
            100, 100, java.awt.image.BufferedImage.TYPE_INT_RGB);
        
        assertThrows(IllegalStateException.class, () -> {
            clipModel.embedImage(image);
        });
    }
    
    @Test
    void testEmbedImagePath_throwsWhenNotInitialized() {
        assertThrows(IllegalStateException.class, () -> {
            clipModel.embedImage(java.nio.file.Path.of("test.jpg"));
        });
    }
    
    @Test
    void testClose_canCloseWithoutInit() {
        assertDoesNotThrow(() -> clipModel.close());
    }
    
    @Test
    void testClose_setsNotInitialized() {
        clipModel.close();
        assertFalse(clipModel.isInitialized());
    }
    
    @Test
    void testClose_canCloseMultipleTimes() {
        assertDoesNotThrow(() -> {
            clipModel.close();
            clipModel.close();
            clipModel.close();
        });
    }
    
    @Test
    void testAutoCloseable() {
        assertTrue(clipModel instanceof AutoCloseable);
    }
}
