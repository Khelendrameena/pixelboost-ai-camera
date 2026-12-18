package com.khelendra.pixelboost;

/**
 * v3.1 look presets — professional colour grading, not AI.
 *
 * The "4K HD wallpaper" reference (teal lake, orange foliage, deep
 * mountains) is mostly a GRADE, and any pro will tell you so: teal-orange
 * split toning, targeted HSL shifts (blues pushed to teal and deepened,
 * oranges enriched, greens pulled toward teal, yellows toward orange),
 * a deep S-curve with slightly crushed blacks and rolled-off highlights,
 * dehaze, strong clarity/texture and a vignette. No neural model makes
 * that look; Lightroom sliders do. (Neural super-resolution was checked
 * in v3.0: official TFLite ESRGAN is 50x50 tiles at ~0.6 s each — over a
 * thousand tiles, minutes per photo, plus seams. See HdEngine.)
 *
 * Implementation: the per-colour part (HSL + curve + split tone) is baked
 * into a real 33^3 3D LUT per look and applied with trilinear
 * interpolation, multi-threaded — the same way pro grading tools do it,
 * so it is fast even at 4K. Spatial parts run around it:
 *  - Dehaze: dark-channel prior, simplified and gentled
 *    (He, Sun & Tang, CVPR 2009): dark channel -> transmission ->
 *    haze removed, transmission clamped so skies never blow out.
 *  - Clarity/texture: medium + fine luma bands, soft-clipped,
 *    skin-masked down so faces never go crunchy.
 *  - Vignette (cinematic/vivid only).
 *
 * Skin protection is the important bit: skin hue lives inside the orange
 * band, so a naive teal-orange grade turns people orange/teal. A smooth
 * skin score locks hue shifts, most saturation push and most split
 * toning off skin-coloured pixels. The grade changes the colour MOOD;
 * the person and scene stay exactly real.
 */
public class GradeEngine {

    public static final int AUTO = 0, CINEMATIC = 1, VIVID = 2,
            PORTRAIT = 3, NATURAL = 4;

    public static String name(int look) {
        switch (look) {
            case CINEMATIC: return "🎬 Cinematic 4K";
            case VIVID: return "🌅 Vivid Travel";
            case PORTRAIT: return "🤳 Clean Portrait";
            case NATURAL: return "Natural";
            default: return "Auto look";
        }
    }

    /** Front camera -> portrait (teal-orange skin kabhi nahi), back -> cinematic. */
    public static int resolve(int look, boolean frontCamera) {
        if (look != AUTO) return look;
        return frontCamera ? PORTRAIT : CINEMATIC;
    }

    // Per-look parameters:
    // dehaze, curveK, blackPoint, shadowLift, highlightRolloff, vibrance,
    // tealShadows, warmHighlights, clarity, texture, vignette
    private static float[] params(int look) {
        switch (look) {
            case VIVID:
                return new float[]{0.24f, 0.034f, 0.010f, 0.00f, 0.86f, 0.38f,
                        0.35f, 0.30f, 0.34f, 0.24f, 0.08f};
            case PORTRAIT:
                return new float[]{0.10f, 0.022f, 0.000f, 0.035f, 0.88f, 0.14f,
                        0.10f, 0.22f, 0.07f, 0.10f, 0.00f};
            case CINEMATIC:
            default:
                return new float[]{0.34f, 0.048f, 0.020f, 0.00f, 0.82f, 0.30f,
                        1.00f, 0.75f, 0.55f, 0.34f, 0.18f};
        }
    }

    // HSL band tables: centre hue, width, hueShift(deg), satDelta, valueDelta
    // Bands: red, orange, yellow, green, cyan, blue, purple
    private static float[][] bands(int look) {
        if (look == VIVID) return new float[][]{
                {0, 38, 0, 0.12f, 0f}, {32, 40, -2, 0.14f, 0f},
                {60, 42, -6, 0.10f, 0.02f}, {125, 60, 8, 0.14f, -0.02f},
                {185, 45, 0, 0.16f, -0.02f}, {225, 50, -8, 0.16f, -0.04f},
                {285, 55, 0, 0.06f, 0f}};
        if (look == PORTRAIT) return new float[][]{
                {0, 38, 0, 0.04f, 0f}, {32, 40, 0, 0.02f, 0.01f},
                {60, 42, 0, 0.02f, 0f}, {125, 60, 4, -0.06f, 0f},
                {185, 45, 0, 0.06f, 0f}, {225, 50, -4, 0.08f, 0f},
                {285, 55, 0, 0f, 0f}};
        // CINEMATIC teal-orange, reference match
        return new float[][]{
                {0, 38, 4, 0.08f, -0.02f},       // reds toward orange
                {32, 42, 0, 0.18f, 0.01f},       // oranges richer, hue stays
                {60, 44, -12, 0.10f, 0f},        // yellows toward orange
                {125, 62, 20, -0.02f, -0.06f},   // greens toward teal, deeper
                {185, 46, 2, 0.20f, -0.05f},     // cyan = teal, strong
                {225, 52, -20, 0.18f, -0.10f},   // blues -> teal, deep
                {285, 58, -10, 0.03f, -0.04f}};
    }

    /** Full grade in place. strength 0..1 (slider). */
    public static void apply(int[] px, int w, int h, int look, float strength,
                             Enhancer.Progress p, int startPct, int endPct) {
        if (look == NATURAL || look == AUTO || strength <= 0.01f) return;
        float s = Math.max(0f, Math.min(1f, strength));
        float[] q = params(look);
        if (p != null) p.on(startPct, name(look) + ": dehaze (dhundh saaf)…");
        dehaze(px, w, h, q[0] * s);
        if (p != null) p.on(startPct + (endPct - startPct) / 3,
                name(look) + ": 3D LUT color grade…");
        applyLut(px, w, h, look, s);
        if (p != null) p.on(startPct + (endPct - startPct) * 2 / 3,
                name(look) + ": clarity + texture…");
        clarity(px, w, h, q[8] * s, q[9] * s);
        if (q[10] > 0) vignette(px, w, h, q[10] * s);
        if (p != null) p.on(endPct, name(look) + " lag gaya ✓");
    }

    // ---------- dehaze (dark channel prior, He et al. 2009, gentled) ----------
    static void dehaze(int[] px, int w, int h, float omega) {
        if (omega <= 0.01f) return;
        float[] dc = new float[w * h];
        Computational.parallel(h, (y0, y1) -> {
            for (int i = y0 * w; i < y1 * w; i++) {
                int c = px[i];
                dc[i] = Math.min((c >> 16) & 255, Math.min((c >> 8) & 255, c & 255)) / 255f;
            }
        });
        int r = Math.max(6, Math.min(40, Math.min(w, h) / 50));
        final float[] dark = HdEngine.blur(dc, w, h, r);
        final float A = 0.90f; // atmospheric light; clamped t keeps sky safe
        Computational.parallel(h, (y0, y1) -> {
            for (int i = y0 * w; i < y1 * w; i++) {
                int c = px[i];
                float t = Math.max(0.78f, 1f - omega * dark[i] / A);
                // dehaze amplifies colour; on skin that means orange
                // faces, so skin keeps almost none of it
                float sk = skinScore(((c >> 16) & 255) / 255f,
                        ((c >> 8) & 255) / 255f, (c & 255) / 255f);
                t = 1f - (1f - t) * (1f - 0.88f * sk);
                float rr = (((c >> 16) & 255) / 255f - A) / t + A;
                float gg = (((c >> 8) & 255) / 255f - A) / t + A;
                float bb = ((c & 255) / 255f - A) / t + A;
                px[i] = 0xFF000000 | (Enhancer.clamp(rr * 255f) << 16)
                        | (Enhancer.clamp(gg * 255f) << 8) | Enhancer.clamp(bb * 255f);
            }
        });
    }

    // ---------- clarity + texture, skin protected ----------
    static void clarity(int[] px, int w, int h, float clarityAmt, float textureAmt) {
        if (clarityAmt <= 0.01f && textureAmt <= 0.01f) return;
        float[] Y = new float[w * h], skin = new float[w * h];
        Computational.parallel(h, (y0, y1) -> {
            for (int i = y0 * w; i < y1 * w; i++) {
                int c = px[i];
                float r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                Y[i] = 0.299f * r + 0.587f * g + 0.114f * b;
                skin[i] = skinScore(r / 255f, g / 255f, b / 255f);
            }
        });
        int rm = Math.max(4, Math.min(16, Math.min(w, h) / 140));
        final float[] bMed = HdEngine.blur(Y, w, h, rm);
        final float[] bFine = HdEngine.blur(Y, w, h, 2);
        final float[] sk = HdEngine.blur(skin, w, h, 3);
        Computational.parallel(h, (y0, y1) -> {
            for (int i = y0 * w; i < y1 * w; i++) {
                float s = HdEngine.clamp01(sk[i]);
                // midtone-weighted clarity (pro clarity doesn't touch
                // pure black/white), fine texture everywhere but skin
                float mid = 1f - Math.abs(Y[i] / 127.5f - 1f);
                float add = (Y[i] - bMed[i]) * clarityAmt * (0.35f + 0.65f * mid) * (1f - 0.75f * s)
                        + (Y[i] - bFine[i]) * textureAmt * (1f - 0.70f * s);
                add = HdEngine.softClip(add, 34f);
                int c = px[i];
                px[i] = 0xFF000000
                        | (Enhancer.clamp(((c >> 16) & 255) + add) << 16)
                        | (Enhancer.clamp(((c >> 8) & 255) + add) << 8)
                        | Enhancer.clamp((c & 255) + add);
            }
        });
    }

    static void vignette(int[] px, int w, int h, float amt) {
        final float cx = w / 2f, cy = h / 2f;
        final float maxD = (float) Math.sqrt(cx * cx + cy * cy);
        Computational.parallel(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++)
                for (int x = 0; x < w; x++) {
                    float d = (float) Math.sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy)) / maxD;
                    float f = 1f - amt * smooth(0.55f, 1f, d);
                    int i = y * w + x, c = px[i];
                    px[i] = 0xFF000000
                            | (Enhancer.clamp(((c >> 16) & 255) * f) << 16)
                            | (Enhancer.clamp(((c >> 8) & 255) * f) << 8)
                            | Enhancer.clamp((c & 255) * f);
                }
        });
    }

    // ---------- 3D LUT ----------
    private static final int N = 33;
    private static final float[][] LUTS = new float[5][];

    static synchronized float[] lut(int look) {
        if (LUTS[look] != null) return LUTS[look];
        float[] lut = new float[N * N * N * 3];
        int i = 0;
        for (int bi = 0; bi < N; bi++)
            for (int gi = 0; gi < N; gi++)
                for (int ri = 0; ri < N; ri++) {
                    float[] o = gradeColor(ri / (N - 1f), gi / (N - 1f), bi / (N - 1f), look);
                    lut[i++] = o[0]; lut[i++] = o[1]; lut[i++] = o[2];
                }
        LUTS[look] = lut;
        return lut;
    }

    static void applyLut(int[] px, int w, int h, int look, float s) {
        final float[] lut = lut(look);
        final float scale = (N - 1) / 255f;
        Computational.parallel(h, (y0, y1) -> {
            for (int i = y0 * w; i < y1 * w; i++) {
                int c = px[i];
                float r0 = (c >> 16) & 255, g0 = (c >> 8) & 255, b0 = c & 255;
                float x = r0 * scale, y = g0 * scale, z = b0 * scale;
                int xi = Math.min(N - 2, (int) x), yi = Math.min(N - 2, (int) y),
                        zi = Math.min(N - 2, (int) z);
                float fx = x - xi, fy = y - yi, fz = z - zi;
                float orr = 0, og = 0, ob = 0;
                for (int dz = 0; dz <= 1; dz++)
                    for (int dy = 0; dy <= 1; dy++)
                        for (int dx = 0; dx <= 1; dx++) {
                            float wt = (dx == 1 ? fx : 1 - fx) * (dy == 1 ? fy : 1 - fy)
                                    * (dz == 1 ? fz : 1 - fz);
                            if (wt == 0) continue;
                            int base = (((zi + dz) * N + (yi + dy)) * N + (xi + dx)) * 3;
                            orr += wt * lut[base]; og += wt * lut[base + 1]; ob += wt * lut[base + 2];
                        }
                // slider = blend graded over original (pro LUT opacity)
                px[i] = 0xFF000000
                        | (Enhancer.clamp(r0 + (orr * 255f - r0) * s) << 16)
                        | (Enhancer.clamp(g0 + (og * 255f - g0) * s) << 8)
                        | Enhancer.clamp(b0 + (ob * 255f - b0) * s);
            }
        });
    }

    /** One colour through HSL bands + curve + split tone. In/out 0..1. */
    static float[] gradeColor(float r, float g, float b, int look) {
        float[] q = params(look);
        float skin = skinScore(r, g, b);
        float protect = 1f - 0.92f * skin;   // hue basically locked on skin

        float[] hsv = rgbToHsv(r, g, b);
        float hue = hsv[0], sat = hsv[1], val = hsv[2];
        if (sat > 0.015f) {
            float dHue = 0, dSat = 0, dVal = 0, wSum = 0;
            for (float[] band : bands(look)) {
                float wt = bandWeight(hue, band[0], band[1]);
                if (wt <= 0) continue;
                dHue += wt * band[2]; dSat += wt * band[3]; dVal += wt * band[4];
                wSum += wt;
            }
            if (wSum > 0) {
                // overlapping bands: average, don't stack to absurdity
                float k = 1f / Math.max(1f, wSum);
                hue = (hue + dHue * k * protect + 360f) % 360f;
                sat *= 1f + dSat * k * (1f - 0.80f * skin);
                val *= 1f + dVal * k * protect;
            }
            // vibrance: muted colours gain most, saturated ones are left
            // alone, skin mostly left alone
            sat += q[5] * sat * (1f - sat) * (1f - 0.85f * skin);
            sat = HdEngine.clamp01(sat);
            val = HdEngine.clamp01(val);
        }
        float[] rgb = hsvToRgb(hue, sat, val);

        // tone curve per channel (deep contrast also enriches colour,
        // exactly like the reference), gentler on skin
        float k = q[1] * (1f - 0.45f * skin);
        for (int i = 0; i < 3; i++) {
            float x = rgb[i];
            x = Math.max(0f, (x - q[2]) / (1f - q[2]));            // black point
            x = x + q[3] * x * (1f - x) * (1f - x) * 3f;            // shadow lift
            x = x + k * (float) Math.sin(2 * Math.PI * (x - 0.5));  // S-curve
            if (x > 0.78f) x = 0.78f + (x - 0.78f) * q[4];          // highlight rolloff
            rgb[i] = HdEngine.clamp01(x);
        }

        // split toning: teal shadows, warm highlights, skin largely spared
        float l = 0.299f * rgb[0] + 0.587f * rgb[1] + 0.114f * rgb[2];
        float sh = (1f - l) * (1f - l) * 0.058f * q[6] * (1f - 0.80f * skin);
        float hi = l * l * 0.045f * q[7] * (1f - 0.55f * skin);
        rgb[0] = HdEngine.clamp01(rgb[0] - sh * 0.75f + hi);
        rgb[1] = HdEngine.clamp01(rgb[1] + sh * 0.45f + hi * 0.35f);
        rgb[2] = HdEngine.clamp01(rgb[2] + sh - hi * 0.80f);
        return rgb;
    }

    /** Smooth 0..1 skin-colour score (all skin tones, not one shade). */
    static float skinScore(float r, float g, float b) {
        if (r <= g || g < b - 0.02f) return 0f;
        float[] hsv = rgbToHsv(r, g, b);
        float hue = hsv[0], sat = hsv[1], val = hsv[2];
        float hueScore = smooth(2f, 10f, hue) * (1f - smooth(38f, 52f, hue));
        float satScore = smooth(0.07f, 0.14f, sat) * (1f - smooth(0.52f, 0.72f, sat));
        float valScore = smooth(0.12f, 0.22f, val);
        float rg = smooth(0.015f, 0.05f, r - g);
        return hueScore * satScore * valScore * rg;
    }

    private static float bandWeight(float hue, float centre, float width) {
        float d = Math.abs(hue - centre);
        if (d > 180f) d = 360f - d;
        if (d >= width) return 0f;
        return 0.5f + 0.5f * (float) Math.cos(Math.PI * d / width);
    }

    static float smooth(float a, float b, float x) {
        float t = HdEngine.clamp01((x - a) / (b - a));
        return t * t * (3f - 2f * t);
    }

    static float[] rgbToHsv(float r, float g, float b) {
        float mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
        float d = mx - mn, hue = 0;
        if (d > 1e-6f) {
            if (mx == r) hue = 60f * (((g - b) / d) % 6f);
            else if (mx == g) hue = 60f * ((b - r) / d + 2f);
            else hue = 60f * ((r - g) / d + 4f);
            if (hue < 0) hue += 360f;
        }
        return new float[]{hue, mx <= 1e-6f ? 0 : d / mx, mx};
    }

    static float[] hsvToRgb(float hue, float sat, float val) {
        float c = val * sat, x = c * (1f - Math.abs((hue / 60f) % 2f - 1f)), m = val - c;
        float r, g, b;
        if (hue < 60) { r = c; g = x; b = 0; }
        else if (hue < 120) { r = x; g = c; b = 0; }
        else if (hue < 180) { r = 0; g = c; b = x; }
        else if (hue < 240) { r = 0; g = x; b = c; }
        else if (hue < 300) { r = x; g = 0; b = c; }
        else { r = c; g = 0; b = x; }
        return new float[]{r + m, g + m, b + m};
    }
}
