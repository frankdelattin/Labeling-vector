# Labeling-vector

A desktop application for AI-powered photo labeling using CLIP vector embeddings.

## Features

- **Folder Selection**: Browse and select folders containing photos
- **Timestamp-based Clustering**: Groups photos using 2N neighbor algorithm based on timestamps
- **CLIP Vectorization**: Uses pre-trained CLIP model for semantic image understanding
- **Configurable Thresholds**: Fine-tune label assignment thresholds per category in the GUI
- **Metadata Writing**: Stores labels, timestamps, and geolocation in image metadata (EXIF/XMP)
- **Offline Processing**: All processing happens locally, no cloud required

## Label Categories

1. **Top Tags**: nature, culture, city, sports, food, celebration, travel, people, work, animals
2. **Scenes/Backgrounds**: street, park, beach, restaurant, museum, etc.
3. **Objects/Items**: person, car, dog, building, food items, etc.
4. **Activities/Events**: walking, eating, celebrating, traveling, etc.
5. **Properties**: indoor/outdoor, day/night, portrait/landscape, etc.

## Architecture

```
labeling-vector/
├── ontology/           # Label definitions and prompt templates
├── offline/            # Text embedding generation (build-time)
├── src/                # Desktop application source
│   ├── main/java/      # Java source files
│   └── main/resources/ # FXML, CSS, embeddings
├── schemas/            # JSON schemas for metadata
└── models/             # CLIP model files (downloaded once)
```

## Usage

1. Launch the application
2. Select a folder containing photos
3. Photos are automatically clustered by timestamp
4. Adjust thresholds for each label category (optional)
5. Click "Tag" on a cluster to run labeling
6. Labels are written to image metadata

## Technical Details

- **CLIP Model**: OpenCLIP ViT-B/32 (512-dimensional embeddings)
- **Text Embeddings**: Pre-computed with prompt ensembling
- **Similarity**: Cosine similarity between image and text embeddings
- **Clustering**: 2N algorithm looking at neighboring photos by timestamp

## Requirements

- Java 17+
- JavaFX
- ~500MB disk space for CLIP model

## Building

```bash
mvn clean package
```

## Running

```bash
mvn javafx:run
```
