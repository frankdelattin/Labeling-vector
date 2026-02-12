package com.labelingvector.clip;

import ai.djl.Device;
import ai.djl.MalformedModelException;
import ai.djl.inference.Predictor;
import ai.djl.modality.cv.Image;
import ai.djl.modality.cv.ImageFactory;
import ai.djl.modality.cv.transform.Normalize;
import ai.djl.modality.cv.transform.Resize;
import ai.djl.modality.cv.transform.ToTensor;
import ai.djl.ndarray.NDArray;
import ai.djl.ndarray.NDList;
import ai.djl.ndarray.NDManager;
import ai.djl.repository.zoo.Criteria;
import ai.djl.repository.zoo.ModelNotFoundException;
import ai.djl.repository.zoo.ZooModel;
import ai.djl.translate.Translator;
import ai.djl.translate.TranslatorContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;

/**
 * CLIP model wrapper for image embedding generation using DJL.
 * Loads a bundled TorchScript visual encoder from models/clip/clip-vision.pt.
 * Uses GPU (CUDA) if available, otherwise falls back to CPU.
 */
public class ClipModel implements AutoCloseable {
    
    private static final Logger logger = LoggerFactory.getLogger(ClipModel.class);
    
    private static final int IMAGE_SIZE = 224;
    private static final float[] MEAN = {0.48145466f, 0.4578275f, 0.40821073f};
    private static final float[] STD = {0.26862954f, 0.26130258f, 0.27577711f};
    
    private static final String MODEL_DIR = "models/clip";
    private static final String MODEL_NAME = "clip-vision";
    
    private ZooModel<Image, float[]> model;
    private Predictor<Image, float[]> predictor;
    private NDManager manager;
    private boolean initialized = false;
    private Device device;
    
    public ClipModel() {
        this.manager = NDManager.newBaseManager();
    }
    
    /**
     * Initialize the CLIP model from the bundled TorchScript file.
     * Tries GPU first, falls back to CPU.
     */
    public void initialize() throws ModelNotFoundException, MalformedModelException, IOException {
        if (initialized) {
            logger.debug("CLIP model already initialized, skipping");
            return;
        }
        
        long startTime = System.currentTimeMillis();
        logger.info("Initializing CLIP model (ViT-B/32, dim={})...", getEmbeddingDimension());
        
        // Select device: try GPU first
        device = selectDevice();
        logger.info("Using device: {}", device);
        
        Path modelDir = Path.of(MODEL_DIR);
        if (!modelDir.resolve(MODEL_NAME + ".pt").toFile().exists()) {
            throw new IOException("Bundled CLIP model not found at: " + modelDir.resolve(MODEL_NAME + ".pt") 
                + ". Run trace_clip_vision.py to generate it.");
        }
        
        logger.info("Loading CLIP model from: {}/{}.pt", MODEL_DIR, MODEL_NAME);
        Criteria<Image, float[]> criteria = Criteria.builder()
            .setTypes(Image.class, float[].class)
            .optModelPath(modelDir)
            .optModelName(MODEL_NAME)
            .optTranslator(new ClipImageTranslator())
            .optEngine("PyTorch")
            .optDevice(device)
            .build();
        
        model = criteria.loadModel();
        predictor = model.newPredictor();
        initialized = true;
        
        logger.info("CLIP model initialized on {} in {}ms", device, System.currentTimeMillis() - startTime);
    }
    
    /**
     * Select the best available device (GPU if CUDA available, else CPU).
     */
    private Device selectDevice() {
        try {
            int gpuCount = ai.djl.engine.Engine.getInstance().getGpuCount();
            if (gpuCount > 0) {
                logger.info("CUDA GPU detected ({} device(s)), using GPU", gpuCount);
                return Device.gpu();
            }
        } catch (Exception e) {
            logger.debug("GPU detection failed: {}", e.getMessage());
        }
        logger.info("No GPU detected, using CPU");
        return Device.cpu();
    }
    
    /**
     * Generate embedding for a BufferedImage.
     */
    public float[] embedImage(BufferedImage image) throws Exception {
        if (!initialized) {
            throw new IllegalStateException("Model not initialized. Call initialize() first.");
        }
        
        logger.trace("Embedding image: {}x{}", image.getWidth(), image.getHeight());
        long start = System.currentTimeMillis();
        Image djlImage = ImageFactory.getInstance().fromImage(image);
        float[] result = predictor.predict(djlImage);
        logger.trace("Image embedded in {}ms (dim={})", System.currentTimeMillis() - start, result.length);
        return result;
    }
    
    /**
     * Generate embedding for an image file.
     */
    public float[] embedImage(Path imagePath) throws Exception {
        if (!initialized) {
            throw new IllegalStateException("Model not initialized. Call initialize() first.");
        }
        
        logger.debug("Embedding image from path: {}", imagePath.getFileName());
        long start = System.currentTimeMillis();
        Image image = ImageFactory.getInstance().fromFile(imagePath);
        float[] result = predictor.predict(image);
        logger.debug("Image '{}' embedded in {}ms", imagePath.getFileName(), System.currentTimeMillis() - start);
        return result;
    }
    
    /**
     * Generate embeddings for multiple images (batch).
     */
    public float[][] embedImages(BufferedImage[] images) throws Exception {
        logger.info("Batch embedding {} images", images.length);
        long start = System.currentTimeMillis();
        float[][] results = new float[images.length][];
        for (int i = 0; i < images.length; i++) {
            results[i] = embedImage(images[i]);
            if ((i + 1) % 10 == 0) {
                logger.debug("Batch progress: {}/{} images embedded", i + 1, images.length);
            }
        }
        logger.info("Batch embedding complete: {} images in {}ms (avg {}ms/image)",
            images.length, System.currentTimeMillis() - start,
            images.length > 0 ? (System.currentTimeMillis() - start) / images.length : 0);
        return results;
    }
    
    public boolean isInitialized() {
        return initialized;
    }
    
    public int getEmbeddingDimension() {
        return 512;
    }
    
    @Override
    public void close() {
        if (predictor != null) {
            predictor.close();
        }
        if (model != null) {
            model.close();
        }
        if (manager != null) {
            manager.close();
        }
        initialized = false;
        logger.info("CLIP model closed");
    }
    
    /**
     * Translator for CLIP image encoding.
     */
    private static class ClipImageTranslator implements Translator<Image, float[]> {
        
        @Override
        public NDList processInput(TranslatorContext ctx, Image input) {
            NDManager manager = ctx.getNDManager();
            
            NDArray array = input.toNDArray(manager);
            
            array = new Resize(IMAGE_SIZE, IMAGE_SIZE).transform(array);
            array = new ToTensor().transform(array);
            array = new Normalize(MEAN, STD).transform(array);
            
            return new NDList(array);
        }
        
        @Override
        public float[] processOutput(TranslatorContext ctx, NDList list) {
            NDArray embedding = list.singletonOrThrow();
            
            embedding = embedding.squeeze();
            
            float norm = embedding.norm().getFloat();
            if (norm > 0) {
                embedding = embedding.div(norm);
            }
            
            return embedding.toFloatArray();
        }
    }
}
