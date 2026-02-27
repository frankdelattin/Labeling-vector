package com.labelingvector.scoring;

/**
 * Data class holding all scoring dimensions for a single photo in an event cluster.
 *
 * Scoring is an ensemble of multiple "schools of thought":
 *   School 1 — Technical Quality (sharpness, noise, exposure, contrast)
 *   School 2 — Visual Appeal (color warmth, saturation, sky presence, composition)
 *   School 3 — Semantic Interest (CLIP aesthetic, tag boost, face bonus)
 *   School 4 — Context (golden hour, resolution, temporal uniqueness)
 *
 * Each school produces a [0,1] sub-score. The final score is a weighted ensemble.
 */
public class PhotoScore {

    // Identity
    public int clusterId;
    public int photoIndex;
    public String imagePath;

    // ── School 1: Technical Quality (raw) ──
    public float sharpnessRaw;          // Laplacian variance (global)
    public float centerSharpnessRaw;    // Laplacian variance (center 40% region)
    public float noiseRaw;              // inverted: lower noise = higher score
    public float exposureRaw;           // mean luminance distance from ideal
    public float contrastRaw;           // luminance range p5-p95
    public float exposureHistQuality;   // histogram spread quality (no clipping)

    // ── School 2: Visual Appeal (raw) ──
    public float colorRichnessRaw;      // unique hue count
    public float saturationRaw;         // mean saturation in HSB
    public float warmthRaw;             // warm color ratio (red/orange/yellow)
    public float skyPresenceRaw;        // blue/orange sky in top 30%
    public float compositionRaw;        // edge-weighted rule-of-thirds

    // ── School 3: Semantic Interest (raw) ──
    public float clipAestheticRaw;      // CLIP zero-shot "beautiful vs ugly"
    public float tagBoostRaw;           // boost from photogenic tags (sunset, ocean, etc.)
    public float faceBonusRaw;          // face presence and quality

    // ── School 4: Context (raw) ──
    public float goldenHourBoost;       // 0 or positive boost if golden hour
    public float resolutionBonus;       // megapixel-based bonus

    // ── Normalized [0,1] within cluster ──
    public float sharpnessNorm;
    public float centerSharpnessNorm;
    public float noiseNorm;
    public float exposureNorm;
    public float contrastNorm;
    public float exposureHistNorm;
    public float colorRichnessNorm;
    public float saturationNorm;
    public float warmthNorm;
    public float skyPresenceNorm;
    public float compositionNorm;
    public float clipAestheticNorm;
    public float tagBoostNorm;
    public float faceBonusNorm;

    // ── Per-school sub-scores [0,1] ──
    public float schoolTechnical;
    public float schoolVisualAppeal;
    public float schoolSemantic;
    public float schoolContext;

    // ── Final ──
    public float finalScore;            // 1-10 scale (ensemble)
    public boolean isBestPick;
    public int similarityGroup = -1;

    // Transient: source Photo reference for timestamp/GPS access (not persisted)
    public transient com.labelingvector.model.Photo photo;

    // Transient: CLIP image embedding for similarity (not persisted)
    public transient float[] embedding;

    // Transient: lightweight color histogram fingerprint for dedup (not persisted)
    public transient float[] fingerprint;

    @Override
    public String toString() {
        return String.format("PhotoScore[idx=%d, path=%s, final=%.1f, tech=%.2f, visual=%.2f, semantic=%.2f, ctx=%.2f]",
                photoIndex, imagePath != null ? java.nio.file.Path.of(imagePath).getFileName() : "null",
                finalScore, schoolTechnical, schoolVisualAppeal, schoolSemantic, schoolContext);
    }
}
