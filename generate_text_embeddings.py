"""
Generate text embeddings for all labels using CLIP ViT-B/32 text encoder.
Reads labels_v1.json + prompts_v1.json, averages prompt embeddings per label,
and writes index_v1.json + embeddings_v1.bin in the format expected by TextEmbeddings.java.

Binary format: [count:int32_le] [dim:int32_le] [count * dim float16_le values]
"""

import json
import struct
import numpy as np
import open_clip
import torch

# Paths
LABELS_PATH = "src/main/resources/ontology/labels_v1.json"
PROMPTS_PATH = "src/main/resources/ontology/prompts_v1.json"
OUTPUT_DIR = "src/main/resources/embeddings"
INDEX_OUT = f"{OUTPUT_DIR}/index_v1.json"
BIN_OUT = f"{OUTPUT_DIR}/embeddings_v1.bin"

def main():
    # Load label definitions
    with open(LABELS_PATH, "r") as f:
        labels_data = json.load(f)
    with open(PROMPTS_PATH, "r") as f:
        prompts_data = json.load(f)

    groups = labels_data["groups"]
    templates_map = prompts_data["prompt_templates"]
    group_to_prompt_type = prompts_data["group_to_prompt_type"]

    # Load CLIP model
    print("Loading CLIP ViT-B/32...")
    model, _, preprocess = open_clip.create_model_and_transforms("ViT-B-32", pretrained="openai")
    tokenizer = open_clip.get_tokenizer("ViT-B-32")
    model.eval()
    print("Model loaded.")

    all_entries = []
    all_embeddings = []

    for group_name, group_data in groups.items():
        labels = group_data["labels"]
        threshold = group_data["threshold"]
        top_k = group_data["top_k"]
        prompt_type = group_to_prompt_type.get(group_name, "tag_prompts")
        templates = templates_map.get(prompt_type, ["{label}"])

        print(f"\nGroup '{group_name}': {len(labels)} labels, {len(templates)} templates")

        for label in labels:
            # Generate all prompts for this label
            prompts = [t.replace("{label}", label) for t in templates]
            
            # Encode all prompts
            tokens = tokenizer(prompts)
            with torch.no_grad():
                text_features = model.encode_text(tokens)
                text_features = text_features / text_features.norm(dim=-1, keepdim=True)
            
            # Average the prompt embeddings
            avg_embedding = text_features.mean(dim=0)
            avg_embedding = avg_embedding / avg_embedding.norm()
            
            emb_np = avg_embedding.cpu().numpy().astype(np.float32)
            
            all_entries.append({
                "label": label,
                "group": group_name,
                "offset": len(all_embeddings),
                "threshold": threshold,
                "top_k": top_k
            })
            all_embeddings.append(emb_np)

    # Convert to numpy array
    embeddings_array = np.stack(all_embeddings)  # [N, 512]
    count, dim = embeddings_array.shape
    print(f"\nTotal: {count} embeddings, dim={dim}")

    # Write index JSON
    index_data = {
        "version": "v1",
        "model": "ViT-B-32-openai",
        "embedding_dim": dim,
        "total_embeddings": count,
        "entries": all_entries
    }
    with open(INDEX_OUT, "w") as f:
        json.dump(index_data, f, indent=2)
    print(f"Wrote {INDEX_OUT}")

    # Write binary: [count_le32] [dim_le32] [float16 data]
    embeddings_f16 = embeddings_array.astype(np.float16)
    with open(BIN_OUT, "wb") as f:
        f.write(struct.pack("<i", count))
        f.write(struct.pack("<i", dim))
        for row in embeddings_f16:
            f.write(row.tobytes())
    
    file_size = 8 + count * dim * 2
    print(f"Wrote {BIN_OUT} ({file_size} bytes)")
    print("Done!")

if __name__ == "__main__":
    main()
