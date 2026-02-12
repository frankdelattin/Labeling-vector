"""
Trace CLIP ViT-B/32 visual encoder to TorchScript for DJL.
Uses open_clip to load the model on CPU, then traces the visual encoder.
"""
import torch
import open_clip
import sys
import os

output_path = "models/clip/clip-vision.pt"
os.makedirs("models/clip", exist_ok=True)

print("Loading CLIP ViT-B/32 via open_clip (openai pretrained weights)...")
model, _, preprocess = open_clip.create_model_and_transforms(
    "ViT-B-32", pretrained="openai", device="cpu"
)
model.eval()
print("Model loaded on CPU.")

# Extract just the visual encoder
class VisualEncoder(torch.nn.Module):
    def __init__(self, clip_model):
        super().__init__()
        self.visual = clip_model.visual
    
    def forward(self, image):
        return self.visual(image)

visual = VisualEncoder(model)
visual.eval()

# Test
dummy = torch.randn(1, 3, 224, 224)
with torch.no_grad():
    out = visual(dummy)
    print(f"Visual encoder output shape: {out.shape}, dim: {out.shape[-1]}")

# Trace
print("Tracing visual encoder to TorchScript...")
with torch.no_grad():
    traced = torch.jit.trace(visual, dummy)

# Verify traced model
with torch.no_grad():
    test_out = traced(dummy)
    print(f"Traced output shape: {test_out.shape}")
    # Check outputs match
    diff = (out - test_out).abs().max().item()
    print(f"Max diff between original and traced: {diff}")

# Save
traced.save(output_path)
size = os.path.getsize(output_path)
print(f"Saved traced visual encoder to {output_path}")
print(f"File size: {size} bytes ({size / 1024 / 1024:.1f} MB)")
