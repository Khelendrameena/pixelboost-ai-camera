package com.khelendra.pixelboost;

import android.graphics.Bitmap;

import java.util.Arrays;

/**
 * v3.0 "HD Mode" — strong, clean, flagship-style finishing.
 *
 * HONESTY FIRST: this is NOT a neural / generative AI model. We checked
 * the real options before building this:
 *  - The official TensorFlow Lite ESRGAN super-resolution model has a
 *    fixed 50x50 -> 200x200 input and was measured at ~587 ms per tile
 *    on a Pixel 3 CPU. A single phone photo needs well over a thousand
 *    overlapped tiles: many minutes on a budget phone, plus tile seams.
 *  - Real-ESRGAN x4v3 LiteRT conversions need the LiteRT CompiledModel
 *    GPU runtime, which cannot be verified in this manual no-Gradle
 *    build without the actual device in hand. Shipping it blind would
 *    risk crashes or silently broken photos.
 *  - A pure-Java ESPCN/FSRCNN is ~10-20k multiply-adds per pixel:
 *    minutes per photo in Java, for a small gain over good classical
 *    processing of an already-large JPEG.
 * So instead of a fake "AI" label, HD Mode uses the strongest classical
 * pipeline that really runs on this phone:
 *
 *  1. Noise estimation (Immerkaer 1996 Laplacian MAD) -> auto strength.
 *  2. Non-Local Means denoise (Buades, Coll & Morel 2005), fast
 *     shift/integral-box variant (Darbon et al. 2008): every pixel is
 *     averaged with similar patches around it, so flat areas become
 *     clean while edges and texture survive. This is the step that
 *     removes the grain v2.1 left behind.
 *  3. Chroma noise removal in YCbCr with a guided filter
 *     (He, Sun & Tang 2013), luma as guide: colour blotches go,
 *     colour edges stay where the luma edges are.
 *  4. Multi-scale Wiener-style detail recovery: fine / micro / medium
 *     Laplacian-pyramid-style bands boosted with noise coring, soft
 *     clipping and a local min/max halo clamp, so detail is crisp
 *     without white outlines. Skin is masked and protected (no
 *     plastic face, no crunchy skin).
 *  5. Lanczos-3 upscale (chosen over NEDI, which makes zipper
 *     artifacts on JPEGs) + a final gentle detail pass.
 *
 * Limit, stated in the app too: the sensor and lens are still the
 * phone's. This gives a noise-free, sharp HD look; it cannot invent
 * detail the camera never captured, and the face/scene stay real.
 */
public class HdEngine {

    static class Result {
        int[] px; int w, h; float sigma;
    }

    private static void prog(Enhancer.Progress p, int start, int end, float f, String s) {
        if (p != null) p.on(Math.round(start + (end - start) * Math.max(0, Math.min(1, f))), s);
    }

    /** Full HD finish from a fused or single base bitmap. */
    public static Bitmap enhance(Bitmap base, String scene, int mode, float strength,
                                 int scale, boolean fused, Enhancer.Progress p,
                                 int startPct) {
        return enhance(base, scene, mode, strength, scale, fused, p, startPct,
                GradeEngine.NATURAL, 0.9f);
    }

    /** scale: 1/2/3 = multiplier, 4 = 4K (3840 long edge, memory capped). */
    public static Bitmap enhance(Bitmap base, String scene, int mode, float strength,
                                 int scale, boolean fused, Enhancer.Progress p,
                                 int startPct, int look, float lookStrength) {
        // Working cap: NLM is the expensive step. 2048 long edge keeps a
        // Redmi in the ~10-30 s range and memory safe; the upscale step
        // brings the pixel count back up.
        Bitmap work = base;
        int le = Math.max(base.getWidth(), base.getHeight());
        int cap = 2048;
        if (le > cap) {
            float f = (float) cap / le;
            work = Bitmap.createScaledBitmap(base, Math.round(base.getWidth() * f),
                    Math.round(base.getHeight() * f), true);
        }
        int w = work.getWidth(), h = work.getHeight();
        int[] px = Computational.pixels(work);
        if (work != base) work.recycle();

        prog(p, startPct, 100, 0.02f, "HD Mode: light + color theek kar raha hai…");
        if (!fused) Enhancer.autoTone(px, mode, strength);
        Computational.localToneMap(px, w, h, mode == Enhancer.NIGHT ? "Night" : scene, strength);
        // graded looks bring their own colour; stacking iPhone colour
        // science under a teal-orange grade just muddies both
        if (look == GradeEngine.NATURAL || look == GradeEngine.AUTO)
            Computational.colorScience(px, w, h, strength);
        if (mode == Enhancer.PORTRAIT) {
            int[] bs = Enhancer.blurredPixels(px, w, h, 4);
            Enhancer.skinSmooth(px, bs, 0.22f * strength);
        }

        float factor = 1f;
        if (scale == 4) {
            // 4K: 3840 long edge. 4:3 = 3840x2880 = 11.1 MP, capped at
            // 11.5 MP so the float planes stay survivable with largeHeap.
            factor = 3840f / Math.max(w, h);
            double mp = (w * (double) factor) * (h * (double) factor) / 1e6;
            if (mp > 11.5) factor *= (float) Math.sqrt(11.5 / mp);
            if (factor < 1.05f) factor = 1f;
        } else if (scale > 1) {
            factor = Math.min(2f, 3400f / Math.max(w, h));
            double mp = (w * (double) factor) * (h * (double) factor) / 1e6;
            if (mp > 10.0) factor *= (float) Math.sqrt(10.0 / mp);
            if (factor < 1.05f) factor = 1f;
        }
        final int s0 = startPct + (100 - startPct) / 10;
        final boolean graded = look != GradeEngine.NATURAL && look != GradeEngine.AUTO;
        final int hdEnd = graded ? s0 + (100 - s0) * 82 / 100 : 100;
        Result r = process(px, w, h, strength, factor,
                (pct, stage) -> prog(p, s0, hdEnd, pct / 100f, stage));
        if (graded) GradeEngine.apply(r.px, r.w, r.h, look, lookStrength, p, hdEnd, 99);
        Bitmap out = Bitmap.createBitmap(r.w, r.h, Bitmap.Config.ARGB_8888);
        out.setPixels(r.px, 0, r.w, 0, 0, r.w, r.h);
        if (p != null) p.on(100, "HD ho gaya ✓ (noise σ≈" + Math.round(r.sigma) + " saaf kiya)");
        return out;
    }

    /** Pure pixel core (testable on a desktop JVM). Progress is 0..100. */
    static Result process(int[] px, int w, int h, float strength, float factor,
                          Enhancer.Progress p) {
        int n = w * h;
        float[] Y = new float[n], cb = new float[n], cr = new float[n], skin = new float[n];
        final float[] Y0 = Y, cb0 = cb, cr0 = cr, skin0 = skin;
        final int iw = w;
        Computational.parallel(h, (y0, y1) -> {
            for (int i = y0 * iw; i < y1 * iw; i++) {
                int c = px[i];
                float r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                float y = 0.299f * r + 0.587f * g + 0.114f * b;
                Y0[i] = y; cb0[i] = b - y; cr0[i] = r - y;
                skin0[i] = (r > 80 && g > 30 && b > 15 && r > g && r > b
                        && (r - g) > 10 && (r - b) < 140) ? 1f : 0f;
            }
        });
        skin = blur(skin, w, h, 3); // feathered mask

        float sigma = estimateNoise(Y, w, h);
        float s = Math.max(0.35f, Math.min(1.25f, strength));

        if (p != null) p.on(4, "HD: Non-Local Means denoise (grain khatm, detail safe)…");
        Y = nlm(Y, w, h, sigma * (0.65f + 0.35f * s), p);

        if (p != null) p.on(58, "HD: color noise saaf kar raha hai…");
        float[] cbC = guided(Y, cb, w, h, 6, 350f);
        float[] crC = guided(Y, cr, w, h, 6, 350f);
        final float[] fcb = cb, fcr = cr, fSkinM = skin;
        Computational.parallel(h, (y0, y1) -> {
            for (int i = y0 * iw; i < y1 * iw; i++) {
                // mostly the clean chroma, a little original so small
                // saturated details (lips, lights) keep their colour
                fcb[i] = cbC[i] * 0.88f + fcb[i] * 0.12f;
                fcr[i] = crC[i] * 0.88f + fcr[i] * 0.12f;
                float vib = 1f + 0.07f * s * (1f - 0.7f * fSkinM[i]);
                fcb[i] *= vib; fcr[i] *= vib;
            }
        });

        if (p != null) p.on(68, "HD: detail sharp kar raha hai (halo bina)…");
        Y = detail(Y, skin, w, h, sigma, s);

        if (factor > 1.05f) {
            if (p != null) p.on(82, "HD: Lanczos upscale (" + String.format(java.util.Locale.US, "%.1f", factor) + "x pixels)…");
            int ow = Math.round(w * factor), oh = Math.round(h * factor);
            Y = lanczos(Y, w, h, ow, oh);
            cb = lanczos(cb, w, h, ow, oh);
            cr = lanczos(cr, w, h, ow, oh);
            skin = lanczos(skin, w, h, ow, oh);
            w = ow; h = oh;
            if (p != null) p.on(94, "HD: final crispness…");
            float[] b1 = blur(Y, w, h, 1);
            final float[] fY = Y, fSkin = skin;
            final int fw = w;
            Computational.parallel(h, (y0, y1) -> {
                for (int i = y0 * fw; i < y1 * fw; i++) {
                    float d = fY[i] - b1[i];
                    fY[i] += softClip(d * 0.42f * s * (1f - 0.6f * clamp01(fSkin[i])), 22f);
                }
            });
        }

        int[] out = new int[w * h];
        final float[] fY = Y, fCb = cb, fCr = cr;
        final int fw = w;
        Computational.parallel(h, (y0, y1) -> {
            for (int i = y0 * fw; i < y1 * fw; i++) {
                float y = fY[i], r = y + fCr[i], b = y + fCb[i];
                float g = (y - 0.299f * r - 0.114f * b) / 0.587f;
                out[i] = 0xFF000000 | (Enhancer.clamp(r) << 16)
                        | (Enhancer.clamp(g) << 8) | Enhancer.clamp(b);
            }
        });
        Result r = new Result();
        r.px = out; r.w = w; r.h = h; r.sigma = sigma;
        return r;
    }

    static float clamp01(float v) { return v < 0 ? 0 : v > 1 ? 1 : v; }

    static float softClip(float a, float knee) {
        float m = Math.abs(a);
        if (m <= knee) return a;
        return Math.signum(a) * (knee + (m - knee) * 0.35f);
    }

    // ---------- noise estimation (Immerkaer) ----------
    static float estimateNoise(float[] Y, int w, int h) {
        int stride = Math.max(1, Math.min(w, h) / 400);
        float[] vals = new float[Math.max(16, (w / stride) * (h / stride))];
        int n = 0;
        for (int y = 1; y < h - 1; y += stride)
            for (int x = 1; x < w - 1; x += stride) {
                int i = y * w + x;
                float v = Y[i - w - 1] - 2 * Y[i - w] + Y[i - w + 1]
                        - 2 * Y[i - 1] + 4 * Y[i] - 2 * Y[i + 1]
                        + Y[i + w - 1] - 2 * Y[i + w] + Y[i + w + 1];
                if (n < vals.length) vals[n++] = Math.abs(v);
            }
        Arrays.sort(vals, 0, n);
        float med = n > 0 ? vals[n / 2] : 12f;
        float sigma = med / 0.6745f / 6f;
        return Math.max(1.2f, Math.min(14f, sigma));
    }

    // ---------- fast Non-Local Means (Darbon shift variant) ----------
    static float[] nlm(float[] Y, int w, int h, float sigma, Enhancer.Progress p) {
        float[] guide = blur(Y, w, h, 1);
        float[] acc = Y.clone();          // centre weight 1
        float[] wsum = new float[w * h];
        Arrays.fill(wsum, 1f);
        float[] diff = new float[w * h], tmp = new float[w * h], patch = new float[w * h];
        int radius = (long) w * h > 2600000L ? 3 : 4;
        final float h2 = Math.max(4f, (0.75f * sigma) * (0.75f * sigma));
        final float twoS2 = 2f * sigma * sigma * 0.55f; // guide is pre-blurred
        int total = (2 * radius + 1) * (2 * radius + 1) - 1, done = 0;
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                if (dx == 0 && dy == 0) continue;
                final int fdx = dx, fdy = dy;
                Computational.parallel(h, (y0, y1) -> {
                    for (int y = y0; y < y1; y++) {
                        int sy = y + fdy;
                        for (int x = 0; x < w; x++) {
                            int sx = x + fdx, i = y * w + x;
                            if (sx < 0 || sx >= w || sy < 0 || sy >= h) { diff[i] = 99999f; continue; }
                            float d = guide[i] - guide[sy * w + sx];
                            diff[i] = d * d;
                        }
                    }
                });
                boxBlur(diff, tmp, patch, w, h, 2); // 5x5 patch distance
                Computational.parallel(h, (y0, y1) -> {
                    for (int y = y0; y < y1; y++) {
                        int sy = y + fdy;
                        if (sy < 0 || sy >= h) continue;
                        for (int x = 0; x < w; x++) {
                            int sx = x + fdx;
                            if (sx < 0 || sx >= w) continue;
                            int i = y * w + x;
                            float d2 = patch[i] - twoS2;
                            if (d2 > h2 * 6f) continue; // weight ~0
                            float wt = (float) Math.exp(-Math.max(0f, d2) / h2);
                            acc[i] += wt * Y[sy * w + sx];
                            wsum[i] += wt;
                        }
                    }
                });
                done++;
                if (p != null && (done % 8 == 0 || done == total))
                    p.on(4 + Math.round(50f * done / total),
                            "HD: Non-Local Means denoise (" + done + "/" + total + " patch sets)…");
            }
        }
        Computational.parallel(h, (y0, y1) -> {
            for (int i = y0 * w; i < y1 * w; i++) acc[i] /= wsum[i];
        });
        return acc;
    }

    // ---------- multi-scale detail with halo clamp ----------
    static float[] detail(float[] Y, float[] skin, int w, int h, float sigma, float s) {
        float[] b1 = blur(Y, w, h, 1);
        float[] b3 = blur(Y, w, h, 3);
        float[] b10 = blur(Y, w, h, 10);
        float[] out = new float[w * h];
        // Wiener flavour: the noisier the input was, the less we trust
        // the finest band, even after NLM.
        final float gFine = 1.9f / (1f + sigma / 16f) * s;
        final float gMicro = 1.15f * s, gMed = 0.55f * s;
        final float core = sigma * 0.16f;
        Computational.parallel(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++) {
                for (int x = 0; x < w; x++) {
                    int i = y * w + x;
                    float fine = Y[i] - b1[i];
                    if (Math.abs(fine) < core) fine *= 0.25f; // noise coring
                    float sk = clamp01(skin[i]);
                    float add = fine * gFine * (1f - 0.65f * sk)
                            + (b1[i] - b3[i]) * gMicro * (1f - 0.55f * sk)
                            + (b3[i] - b10[i]) * gMed * (1f - 0.30f * sk);
                    add = softClip(add, 38f);
                    float v = Y[i] + add;
                    // halo clamp: never fly far past the local range
                    float mn = Y[i], mx = Y[i];
                    for (int dy = -2; dy <= 2; dy++) {
                        int yy = Math.max(0, Math.min(h - 1, y + dy));
                        for (int dx = -2; dx <= 2; dx++) {
                            int xx = Math.max(0, Math.min(w - 1, x + dx));
                            float q = Y[yy * w + xx];
                            if (q < mn) mn = q;
                            if (q > mx) mx = q;
                        }
                    }
                    float slack = 7f + 0.18f * (mx - mn);
                    out[i] = Math.max(mn - slack, Math.min(mx + slack, v));
                }
            }
        });
        return out;
    }

    // ---------- guided filter (He et al. 2013) ----------
    static float[] guided(float[] I, float[] P, int w, int h, int r, float eps) {
        float[] meanI = blur(I, w, h, r), meanP = blur(P, w, h, r);
        float[] ip = new float[w * h], ii = new float[w * h];
        Computational.parallel(h, (y0, y1) -> {
            for (int i = y0 * w; i < y1 * w; i++) { ip[i] = I[i] * P[i]; ii[i] = I[i] * I[i]; }
        });
        float[] meanIP = blur(ip, w, h, r), meanII = blur(ii, w, h, r);
        float[] a = new float[w * h], b = new float[w * h];
        Computational.parallel(h, (y0, y1) -> {
            for (int i = y0 * w; i < y1 * w; i++) {
                float var = meanII[i] - meanI[i] * meanI[i];
                float cov = meanIP[i] - meanI[i] * meanP[i];
                a[i] = cov / (var + eps);
                b[i] = meanP[i] - a[i] * meanI[i];
            }
        });
        float[] meanA = blur(a, w, h, r), meanB = blur(b, w, h, r);
        float[] out = new float[w * h];
        Computational.parallel(h, (y0, y1) -> {
            for (int i = y0 * w; i < y1 * w; i++) out[i] = meanA[i] * I[i] + meanB[i];
        });
        return out;
    }

    // ---------- box blur, parallel, sliding window ----------
    static float[] blur(float[] in, int w, int h, int r) {
        float[] tmp = new float[w * h], out = new float[w * h];
        boxBlur(in, tmp, out, w, h, r);
        return out;
    }

    static void boxBlur(float[] in, float[] tmp, float[] out, int w, int h, int r) {
        Computational.parallel(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++) {
                float s = 0;
                for (int x = -r; x <= r; x++) s += in[y * w + Math.max(0, Math.min(w - 1, x))];
                for (int x = 0; x < w; x++) {
                    tmp[y * w + x] = s / (2 * r + 1);
                    s += in[y * w + Math.min(w - 1, x + r + 1)] - in[y * w + Math.max(0, x - r)];
                }
            }
        });
        Computational.parallel(w, (x0, x1) -> {
            for (int x = x0; x < x1; x++) {
                float s = 0;
                for (int y = -r; y <= r; y++) s += tmp[Math.max(0, Math.min(h - 1, y)) * w + x];
                for (int y = 0; y < h; y++) {
                    out[y * w + x] = s / (2 * r + 1);
                    s += tmp[Math.min(h - 1, y + r + 1) * w + x] - tmp[Math.max(0, y - r) * w + x];
                }
            }
        });
    }

    // ---------- Lanczos-3 separable upscale ----------
    static float[] lanczos(float[] in, int w, int h, int ow, int oh) {
        float[][] wx = kernels(w, ow);
        float[] tmp = new float[ow * h];
        Computational.parallel(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++)
                for (int x = 0; x < ow; x++) {
                    float[] k = wx[x];
                    int base = (int) k[6];
                    float s = 0;
                    for (int t = 0; t < 6; t++)
                        s += k[t] * in[y * w + Math.max(0, Math.min(w - 1, base + t))];
                    tmp[y * ow + x] = s;
                }
        });
        float[][] wy = kernels(h, oh);
        float[] out = new float[ow * oh];
        Computational.parallel(oh, (y0, y1) -> {
            for (int y = y0; y < y1; y++) {
                float[] k = wy[y];
                int base = (int) k[6];
                for (int x = 0; x < ow; x++) {
                    float s = 0;
                    for (int t = 0; t < 6; t++)
                        s += k[t] * tmp[Math.max(0, Math.min(h - 1, base + t)) * ow + x];
                    out[y * ow + x] = s;
                }
            }
        });
        return out;
    }

    private static float[][] kernels(int inN, int outN) {
        float[][] ks = new float[outN][7];
        float scale = (float) inN / outN;
        for (int i = 0; i < outN; i++) {
            float c = (i + 0.5f) * scale - 0.5f;
            int base = (int) Math.floor(c) - 2;
            float sum = 0;
            for (int t = 0; t < 6; t++) {
                float x = c - (base + t);
                float v;
                if (Math.abs(x) < 1e-6f) v = 1f;
                else if (Math.abs(x) >= 3f) v = 0f;
                else v = (float) (3 * Math.sin(Math.PI * x) * Math.sin(Math.PI * x / 3)
                        / (Math.PI * Math.PI * x * x));
                ks[i][t] = v; sum += v;
            }
            if (sum != 0) for (int t = 0; t < 6; t++) ks[i][t] /= sum;
            ks[i][6] = base;
        }
        return ks;
    }
}
