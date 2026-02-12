package com.labelingvector;

import com.labelingvector.clip.TextEmbeddings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for TextEmbeddings: loading, group indexing, half-float conversion.
 */
class TextEmbeddingsTest {
    
    @TempDir
    Path tempDir;
    
    private TextEmbeddings textEmbeddings;
    
    @BeforeEach
    void setUp() {
        textEmbeddings = new TextEmbeddings();
    }
    
    private void createTestEmbeddings(int count, int dim) throws IOException {
        String indexJson = String.format("""
            {
                "version": "v1",
                "model": "test-model",
                "embedding_dim": %d,
                "total_embeddings": %d,
                "entries": [
                    {"label": "nature", "group": "top_tags", "offset": 0, "threshold": 0.23, "top_k": 5},
                    {"label": "city", "group": "top_tags", "offset": 1, "threshold": 0.23, "top_k": 5},
                    {"label": "park", "group": "scenes", "offset": 2, "threshold": 0.24, "top_k": 5},
                    {"label": "beach", "group": "scenes", "offset": 3, "threshold": 0.24, "top_k": 5},
                    {"label": "car", "group": "objects", "offset": 4, "threshold": 0.24, "top_k": 12}
                ]
            }
            """, dim, count);
        
        Files.writeString(tempDir.resolve("index_v1.json"), indexJson, StandardCharsets.UTF_8);
        
        try (DataOutputStream dos = new DataOutputStream(
                new BufferedOutputStream(Files.newOutputStream(tempDir.resolve("embeddings_v1.bin"))))) {
            dos.writeInt(Integer.reverseBytes(count));
            dos.writeInt(Integer.reverseBytes(dim));
            
            ByteBuffer bb = ByteBuffer.allocate(dim * 2).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < count; i++) {
                bb.clear();
                for (int j = 0; j < dim; j++) {
                    float val = (float) (i * dim + j) / (count * dim);
                    bb.putShort(floatToHalf(val));
                }
                dos.write(bb.array());
            }
        }
    }
    
    private static short floatToHalf(float value) {
        int fbits = Float.floatToIntBits(value);
        int sign = (fbits >> 16) & 0x8000;
        int val = (fbits & 0x7fffffff) + 0x1000;
        
        if (val >= 0x47800000) {
            if ((fbits & 0x7fffffff) >= 0x47800000) {
                if (val < 0x7f800000) return (short) (sign | 0x7c00);
                return (short) (sign | 0x7c00 | ((fbits & 0x007fffff) >> 13));
            }
            return (short) (sign | 0x7bff);
        }
        if (val >= 0x38800000) return (short) (sign | ((val - 0x38000000) >> 13));
        if (val < 0x33000000) return (short) sign;
        val = (fbits & 0x7fffffff) >> 23;
        return (short) (sign | (((fbits & 0x7fffff) | 0x800000) + (0x800000 >>> (val - 102)) >> (126 - val)));
    }
    
    @Test
    void testLoad_success() throws IOException {
        createTestEmbeddings(5, 4);
        
        textEmbeddings.load(tempDir);
        
        assertEquals(4, textEmbeddings.getEmbeddingDim());
        assertEquals(5, textEmbeddings.getTotalEmbeddings());
    }
    
    @Test
    void testLoad_groups() throws IOException {
        createTestEmbeddings(5, 4);
        
        textEmbeddings.load(tempDir);
        
        Set<String> groups = textEmbeddings.getGroups();
        assertTrue(groups.contains("top_tags"));
        assertTrue(groups.contains("scenes"));
        assertTrue(groups.contains("objects"));
        assertEquals(3, groups.size());
    }
    
    @Test
    void testGetGroupLabels() throws IOException {
        createTestEmbeddings(5, 4);
        textEmbeddings.load(tempDir);
        
        List<String> topTags = textEmbeddings.getGroupLabels("top_tags");
        assertEquals(2, topTags.size());
        assertTrue(topTags.contains("nature"));
        assertTrue(topTags.contains("city"));
        
        List<String> scenes = textEmbeddings.getGroupLabels("scenes");
        assertEquals(2, scenes.size());
        assertTrue(scenes.contains("park"));
        assertTrue(scenes.contains("beach"));
        
        List<String> objects = textEmbeddings.getGroupLabels("objects");
        assertEquals(1, objects.size());
        assertTrue(objects.contains("car"));
    }
    
    @Test
    void testGetGroupLabels_nonExistentGroup() throws IOException {
        createTestEmbeddings(5, 4);
        textEmbeddings.load(tempDir);
        
        List<String> labels = textEmbeddings.getGroupLabels("nonexistent");
        assertTrue(labels.isEmpty());
    }
    
    @Test
    void testGetGroupEmbeddings() throws IOException {
        createTestEmbeddings(5, 4);
        textEmbeddings.load(tempDir);
        
        float[][] topTagEmbs = textEmbeddings.getGroupEmbeddings("top_tags");
        assertEquals(2, topTagEmbs.length);
        assertEquals(4, topTagEmbs[0].length);
        
        float[][] sceneEmbs = textEmbeddings.getGroupEmbeddings("scenes");
        assertEquals(2, sceneEmbs.length);
        
        float[][] objectEmbs = textEmbeddings.getGroupEmbeddings("objects");
        assertEquals(1, objectEmbs.length);
    }
    
    @Test
    void testGetGroupEmbeddings_nonExistentGroup() throws IOException {
        createTestEmbeddings(5, 4);
        textEmbeddings.load(tempDir);
        
        float[][] embs = textEmbeddings.getGroupEmbeddings("nonexistent");
        assertEquals(0, embs.length);
    }
    
    @Test
    void testGetGroupThreshold() throws IOException {
        createTestEmbeddings(5, 4);
        textEmbeddings.load(tempDir);
        
        assertEquals(0.23, textEmbeddings.getGroupThreshold("top_tags"), 0.001);
        assertEquals(0.24, textEmbeddings.getGroupThreshold("scenes"), 0.001);
        assertEquals(0.24, textEmbeddings.getGroupThreshold("objects"), 0.001);
    }
    
    @Test
    void testGetGroupThreshold_default() throws IOException {
        createTestEmbeddings(5, 4);
        textEmbeddings.load(tempDir);
        
        assertEquals(0.23, textEmbeddings.getGroupThreshold("nonexistent"), 0.001);
    }
    
    @Test
    void testGetGroupTopK() throws IOException {
        createTestEmbeddings(5, 4);
        textEmbeddings.load(tempDir);
        
        assertEquals(5, textEmbeddings.getGroupTopK("top_tags"));
        assertEquals(5, textEmbeddings.getGroupTopK("scenes"));
        assertEquals(12, textEmbeddings.getGroupTopK("objects"));
    }
    
    @Test
    void testGetGroupTopK_default() throws IOException {
        createTestEmbeddings(5, 4);
        textEmbeddings.load(tempDir);
        
        assertEquals(5, textEmbeddings.getGroupTopK("nonexistent"));
    }
    
    @Test
    void testLoad_fileNotFound() {
        assertThrows(FileNotFoundException.class, () -> {
            textEmbeddings.load(tempDir.resolve("nonexistent"));
        });
    }
    
    @Test
    void testLoad_missingBinFile() throws IOException {
        Files.writeString(tempDir.resolve("index_v1.json"), "{}", StandardCharsets.UTF_8);
        
        assertThrows(FileNotFoundException.class, () -> {
            textEmbeddings.load(tempDir);
        });
    }
    
    @Test
    void testInitialState() {
        assertEquals(0, textEmbeddings.getTotalEmbeddings());
        assertEquals(0, textEmbeddings.getEmbeddingDim());
        assertTrue(textEmbeddings.getGroups().isEmpty());
    }
}
