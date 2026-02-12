#!/usr/bin/env python3
"""
Offline text embedding generator for Labeling-vector.
Generates pre-computed CLIP text embeddings with prompt ensembling.

Usage:
    python build_text_embeddings.py

Output:
    - embeddings_v1.bin (N x 512 float16)
    - index_v1.json (label metadata and offsets)
"""

import json
import struct
import numpy as np
from pathlib import Path
import logging

logging.basicConfig(level=logging.INFO, format='%(asctime)s - %(levelname)s - %(message)s')
logger = logging.getLogger(__name__)

try:
    import torch
    import open_clip
    CLIP_AVAILABLE = True
except ImportError:
    CLIP_AVAILABLE = False
    logger.warning("open_clip not available. Install with: pip install open-clip-torch")


class TextEmbeddingBuilder:
    """Builds text embeddings for all labels using prompt ensembling."""
    
    def __init__(self, model_name: str = "ViT-B-32", pretrained: str = "openai"):
        self.model_name = model_name
        self.pretrained = pretrained
        self.model = None
        self.tokenizer = None
        self.device = "cuda" if torch.cuda.is_available() else "cpu"
        self.embedding_dim = 512
        
    def load_model(self):
        """Load the CLIP model and tokenizer."""
        if not CLIP_AVAILABLE:
            raise RuntimeError("open_clip is required. Install with: pip install open-clip-torch")
        
        logger.info(f"Loading CLIP model {self.model_name} ({self.pretrained}) on {self.device}")
        self.model, _, _ = open_clip.create_model_and_transforms(
            self.model_name, pretrained=self.pretrained
        )
        self.model = self.model.to(self.device)
        self.model.eval()
        self.tokenizer = open_clip.get_tokenizer(self.model_name)
        logger.info("Model loaded successfully")
        
    def encode_text(self, text: str) -> np.ndarray:
        """Encode a single text string to embedding."""
        with torch.no_grad():
            tokens = self.tokenizer([text]).to(self.device)
            embedding = self.model.encode_text(tokens)
            embedding = embedding / embedding.norm(dim=-1, keepdim=True)
            return embedding.cpu().numpy().flatten()
    
    def encode_with_ensemble(self, label: str, prompts: list) -> np.ndarray:
        """Encode a label using multiple prompt templates and average."""
        embeddings = []
        for prompt_template in prompts:
            text = prompt_template.replace("{label}", label)
            emb = self.encode_text(text)
            embeddings.append(emb)
        
        avg_embedding = np.mean(embeddings, axis=0)
        avg_embedding = avg_embedding / np.linalg.norm(avg_embedding)
        return avg_embedding.astype(np.float16)


def load_ontology(ontology_dir: Path) -> tuple:
    """Load labels and prompts from ontology files."""
    labels_path = ontology_dir / "labels_v1.json"
    prompts_path = ontology_dir / "prompts_v1.json"
    
    with open(labels_path, 'r', encoding='utf-8') as f:
        labels_data = json.load(f)
    
    with open(prompts_path, 'r', encoding='utf-8') as f:
        prompts_data = json.load(f)
    
    return labels_data, prompts_data


def build_embeddings(ontology_dir: Path, output_dir: Path):
    """Build all text embeddings and save to binary format."""
    labels_data, prompts_data = load_ontology(ontology_dir)
    
    builder = TextEmbeddingBuilder()
    builder.load_model()
    
    embeddings = []
    index_entries = []
    current_offset = 0
    
    prompt_templates = prompts_data["prompt_templates"]
    group_to_prompt = prompts_data["group_to_prompt_type"]
    
    for group_name, group_data in labels_data["groups"].items():
        labels = group_data["labels"]
        prompt_type = group_to_prompt.get(group_name, "object_prompts")
        prompts = prompt_templates.get(prompt_type, prompt_templates["object_prompts"])
        
        logger.info(f"Processing group '{group_name}' with {len(labels)} labels")
        
        for label in labels:
            embedding = builder.encode_with_ensemble(label, prompts)
            embeddings.append(embedding)
            
            index_entries.append({
                "label": label,
                "group": group_name,
                "offset": current_offset,
                "threshold": group_data.get("threshold", 0.23),
                "top_k": group_data.get("top_k", 5)
            })
            current_offset += 1
            
        logger.info(f"  Completed {len(labels)} labels")
    
    embeddings_array = np.array(embeddings, dtype=np.float16)
    logger.info(f"Total embeddings: {len(embeddings)} x {builder.embedding_dim}")
    
    output_dir.mkdir(parents=True, exist_ok=True)
    
    bin_path = output_dir / "embeddings_v1.bin"
    with open(bin_path, 'wb') as f:
        f.write(struct.pack('I', len(embeddings)))
        f.write(struct.pack('I', builder.embedding_dim))
        f.write(embeddings_array.tobytes())
    logger.info(f"Saved binary embeddings to {bin_path}")
    
    index_path = output_dir / "index_v1.json"
    index_data = {
        "version": "v1",
        "model": f"{builder.model_name}_{builder.pretrained}",
        "embedding_dim": builder.embedding_dim,
        "total_embeddings": len(embeddings),
        "entries": index_entries
    }
    with open(index_path, 'w', encoding='utf-8') as f:
        json.dump(index_data, f, indent=2)
    logger.info(f"Saved index to {index_path}")
    
    logger.info("Build complete!")
    return bin_path, index_path


def main():
    script_dir = Path(__file__).parent
    project_dir = script_dir.parent
    ontology_dir = project_dir / "ontology"
    output_dir = project_dir / "src" / "main" / "resources" / "embeddings"
    
    if not ontology_dir.exists():
        logger.error(f"Ontology directory not found: {ontology_dir}")
        return
    
    build_embeddings(ontology_dir, output_dir)


if __name__ == "__main__":
    main()
