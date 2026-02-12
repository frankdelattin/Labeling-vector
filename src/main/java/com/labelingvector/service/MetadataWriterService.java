package com.labelingvector.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.labelingvector.model.ImageMetadata;
import com.labelingvector.model.LabelHit;
import com.labelingvector.model.Photo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Writes metadata to image files using XMP sidecar files.
 * Also exports metadata as JSON for backup/portability.
 */
public class MetadataWriterService {
    
    private static final Logger logger = LoggerFactory.getLogger(MetadataWriterService.class);
    
    private final Gson gson;
    
    public MetadataWriterService() {
        this.gson = new GsonBuilder()
            .setPrettyPrinting()
            .setDateFormat("yyyy-MM-dd'T'HH:mm:ss")
            .create();
    }
    
    /**
     * Write metadata to XMP sidecar file alongside the image.
     */
    public void writeXmpSidecar(Photo photo) throws IOException {
        if (photo.getMetadata() == null) {
            logger.warn("No metadata to write for: {}", photo.getFileName());
            return;
        }
        
        Path imagePath = photo.getFilePath();
        String baseName = getBaseName(imagePath);
        Path xmpPath = imagePath.getParent().resolve(baseName + ".xmp");
        
        logger.debug("Generating XMP sidecar for '{}' -> '{}'", photo.getFileName(), xmpPath.getFileName());
        String xmpContent = generateXmp(photo);
        Files.writeString(xmpPath, xmpContent, StandardCharsets.UTF_8);
        
        logger.info("Wrote XMP sidecar: {} ({} bytes)", xmpPath.getFileName(), xmpContent.length());
    }
    
    /**
     * Write metadata as JSON file alongside the image.
     */
    public void writeJsonMetadata(Photo photo) throws IOException {
        if (photo.getMetadata() == null) {
            logger.warn("No metadata to write for: {}", photo.getFileName());
            return;
        }
        
        Path imagePath = photo.getFilePath();
        String baseName = getBaseName(imagePath);
        Path jsonPath = imagePath.getParent().resolve(baseName + ".metadata.json");
        
        logger.debug("Generating JSON metadata for '{}' -> '{}'", photo.getFileName(), jsonPath.getFileName());
        String jsonContent = gson.toJson(photo.getMetadata());
        Files.writeString(jsonPath, jsonContent, StandardCharsets.UTF_8);
        
        logger.info("Wrote JSON metadata: {} ({} bytes)", jsonPath.getFileName(), jsonContent.length());
    }
    
    /**
     * Generate XMP content from photo metadata.
     */
    private String generateXmp(Photo photo) {
        ImageMetadata meta = photo.getMetadata();
        logger.debug("Generating XMP: tags={}, scenes={}, objects={}, activities={}, properties={}",
            meta.getTopTags().size(), meta.getScenes().size(), meta.getObjects().size(),
            meta.getActivities().size(), meta.getProperties().size());
        StringBuilder xmp = new StringBuilder();
        
        xmp.append("<?xpacket begin=\"\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n");
        xmp.append("<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n");
        xmp.append("  <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n");
        xmp.append("    <rdf:Description rdf:about=\"\"\n");
        xmp.append("        xmlns:dc=\"http://purl.org/dc/elements/1.1/\"\n");
        xmp.append("        xmlns:lr=\"http://ns.adobe.com/lightroom/1.0/\"\n");
        xmp.append("        xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\">\n");
        
        List<String> allKeywords = meta.getTopTags().stream()
            .map(LabelHit::getLabel)
            .collect(Collectors.toList());
        
        meta.getScenes().stream().map(LabelHit::getLabel).forEach(allKeywords::add);
        meta.getObjects().stream().map(LabelHit::getLabel).forEach(allKeywords::add);
        meta.getActivities().stream().map(LabelHit::getLabel).forEach(allKeywords::add);
        meta.getProperties().stream().map(LabelHit::getLabel).forEach(allKeywords::add);
        
        if (!allKeywords.isEmpty()) {
            xmp.append("      <dc:subject>\n");
            xmp.append("        <rdf:Bag>\n");
            for (String keyword : allKeywords) {
                xmp.append("          <rdf:li>").append(escapeXml(keyword)).append("</rdf:li>\n");
            }
            xmp.append("        </rdf:Bag>\n");
            xmp.append("      </dc:subject>\n");
        }
        
        if (!meta.getTopTags().isEmpty()) {
            String title = meta.getTopTags().stream()
                .limit(3)
                .map(LabelHit::getLabel)
                .collect(Collectors.joining(", "));
            xmp.append("      <dc:title>\n");
            xmp.append("        <rdf:Alt>\n");
            xmp.append("          <rdf:li xml:lang=\"x-default\">").append(escapeXml(title)).append("</rdf:li>\n");
            xmp.append("        </rdf:Alt>\n");
            xmp.append("      </dc:title>\n");
        }
        
        if (photo.getTimestamp() != null) {
            xmp.append("      <xmp:CreateDate>").append(photo.getTimestamp()).append("</xmp:CreateDate>\n");
        }
        
        if (photo.hasGps()) {
            xmp.append("      <!-- GPS: ").append(photo.getLatitude()).append(", ")
               .append(photo.getLongitude()).append(" -->\n");
        }
        
        xmp.append("    </rdf:Description>\n");
        xmp.append("  </rdf:RDF>\n");
        xmp.append("</x:xmpmeta>\n");
        xmp.append("<?xpacket end=\"w\"?>\n");
        
        return xmp.toString();
    }
    
    private String getBaseName(Path path) {
        String fileName = path.getFileName().toString();
        int lastDot = fileName.lastIndexOf('.');
        return lastDot > 0 ? fileName.substring(0, lastDot) : fileName;
    }
    
    private String escapeXml(String text) {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;");
    }
    
    /**
     * Export all metadata from a folder to a single JSON file.
     */
    public void exportBatchMetadata(List<Photo> photos, Path outputPath) throws IOException {
        logger.info("Exporting batch metadata for {} photos to {}", photos.size(), outputPath);
        
        List<ImageMetadata> allMetadata = photos.stream()
            .filter(p -> p.getMetadata() != null)
            .map(Photo::getMetadata)
            .collect(Collectors.toList());
        
        int skipped = photos.size() - allMetadata.size();
        if (skipped > 0) {
            logger.debug("Skipped {} photos without metadata", skipped);
        }
        
        String json = gson.toJson(allMetadata);
        Files.writeString(outputPath, json, StandardCharsets.UTF_8);
        
        logger.info("Exported {} metadata entries to {} ({} bytes, {} skipped)", 
            allMetadata.size(), outputPath.getFileName(), json.length(), skipped);
    }
}
