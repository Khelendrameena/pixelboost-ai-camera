package com.khelendra.pixelboost;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Real computational photography, simplified from the published papers,
 * running entirely on-device in plain Java (no ML model, no cloud):
 *
 * 1. BURST FUSION — Hasinoff et al., "Burst Photography for High Dynamic
 *    Range and Low-Light Imaging on Mobile Cameras" (Google HDR+, SIGGRAPH
 *    Asia 2016). ~6 same-exposure frames are aligned to a reference frame
 *    (coarse-to-fine pyramid translation search, SAD metric) and merged
 *    with robust per-pixel weights: pixels that disagree with the
 *    reference (movement, misalignment) are rejected, agreeing pixels are
 *    averaged. Averaging N frames cuts random noise by up to sqrt(N) —
 *    this is the single biggest quality jump, and is basically what
 *    HDR+ / Deep Fusion do. Simplification vs the paper: global
 *    translation alignment instead of tile-based alignment, JPEG input
 *    instead of RAW, per-pixel robust weight instead of tile DFT weights.
 *
 * 2. EXPOSURE FUSION — Mertens, Kautz & Van Reeth, "Exposure Fusion"
 *    (Pacific Graphics 2007). A dark (-2 EV) and bright (+2 EV) frame are
 *    blended with the merged base using their contrast / saturation /
 *    well-exposedness weight maps. Simplification: blurred low-resolution
 *    weight maps with bilinear upsampling instead of a full Laplacian
 *    pyramid (much cheaper, halos are mild because weights are smooth).
 *
 * 3. LOCAL TONE MAPPING — Durand & Dorsey, "Fast Bilateral Filtering for
 *    the Display of High-Dynamic-Range Images" (SIGGRAPH 2002).
 *    Log-luminance is split by a bilateral filter into base + detail;
 *    the base contrast is compressed (shadows lift, highlights are
 *    protected), detail is kept/boosted. Simplification: bilateral runs
 *    on an 8x-downscaled luminance base.
 *
 * 4. COLOR SCIENCE ("iPhone look"): mild S-curve, highlight soft-knee
 *    rolloff, warm white-balance bias, vibrance with skin-tone protection,
 *    subtle teal-shadow / warm-highlight split tone. This is taste, not a
 *    paper — Apple does not publish its colour pipeline.
 *
 * 5. DETAIL RECOVERY: because the merged frame has far less noise, a
 *    stronger multi-scale unsharp (with noise coring) is safe. True
 *    handheld multi-frame super-resolution (Wronski et al. 2019, drizzle
 *    onto a finer grid with sub-pixel shifts) is NOT done: at these
 *    resolutions it needs several hundred MB and minutes in Java, and
 *    with JPEG input the gain over merge+detail is small. Honest limit.
 *
 * The sensor and lens are still the phone's: this gets much closer to a
 * flagship look in noise, dynamic range and colour, but a small sensor
 * with a cheap lens cannot literally become an iPhone.
 */
public class Computational {

    public static class Result {
        public Bitmap fused;      // merged + HDR base, before tone/colour
        public Bitmap reference;  // single best frame (the "before")
        public String scene;      // Day / Night / Backlit
        public int framesUsed;
        public boolean hdrUsed;
        public String report;
    }

    static final int FUSION_LONG_EDGE = 2560;

    // ---------------- parallel rows helper ----------------
    interface RowTask { void run(int y0, int y1); }

    static void parallel(final int h, final RowTask t) {
        int threads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));
        if (threads == 1 || h < 64) { t.run(0, h); return; }
        Thread[] ts = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            final int y0 = h * i / threads, y1 = h * (i + 1) / threads;
            ts[i] = new Thread(() -> t.run(y0, y1));
            ts[i].start();
        }
        for (Thread th : ts) try { th.join(); } catch (InterruptedException ignored) {}
    }

    // ---------------- decode ----------------
    static Bitmap decodeScaled(byte[] bytes, int longEdge) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= longEdge) sample *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = sample;
        Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o2);
        if (bmp == null) return null;
        try {
            ExifInterface ex = new ExifInterface(new ByteArrayInputStream(bytes));
            int ori = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL);
            Matrix m = new Matrix();
            if (ori == ExifInterface.ORIENTATION_ROTATE_90) m.postRotate(90);
            else if (ori == ExifInterface.ORIENTATION_ROTATE_180) m.postRotate(180);
            else if (ori == ExifInterface.ORIENTATION_ROTATE_270) m.postRotate(270);
            else m = null;
            if (m != null) {
                Bitmap r = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
                if (r != bmp) bmp.recycle();
                bmp = r;
            }
        } catch (Exception ignored) {}
        int le = Math.max(bmp.getWidth(), bmp.getHeight());
        if (le > longEdge) {
            float f = (float) longEdge / le;
            Bitmap s = Bitmap.createScaledBitmap(bmp,
                    Math.round(bmp.getWidth() * f), Math.round(bmp.getHeight() * f), true);
            if (s != bmp) bmp.recycle();
            bmp = s;
        }
        return bmp;
    }

    static int[] pixels(Bitmap b) {
        int[] px = new int[b.getWidth() * b.getHeight()];
        b.getPixels(px, 0, b.getWidth(), 0, 0, b.getWidth(), b.getHeight());
        return px;
    }

    static double meanLuma(int[] px) {
        long s = 0; int step = Math.max(1, px.length / 200000), n = 0;
        for (int i = 0; i < px.length; i += step) { s += luma(px[i]); n++; }
        return (double) s / n;
    }

    static int luma(int c) {
        return (((c >> 16) & 255) * 299 + ((c >> 8) & 255) * 587 + (c & 255) * 114) / 1000;
    }

    // ---------------- alignment (HDR+ style, global translation) ----------------
    /** Box-downscaled grayscale. */
    static int[] grayDown(int[] px, int w, int h, int f) {
        if (f == 1) {
            int[] g = new int[w * h];
            parallel(h, (y0, y1) -> {
                for (int y = y0; y < y1; y++)
                    for (int x = 0; x < w; x++) g[y * w + x] = luma(px[y * w + x]);
            });
            return g;
        }
        int dw = w / f, dh = h / f;
        int[] g = new int[dw * dh];
        parallel(dh, (y0, y1) -> {
            for (int y = y0; y < y1; y++)
                for (int x = 0; x < dw; x++) {
                    // sample 2x2 inside the block: fast, enough for SAD
                    int bx = x * f, by = y * f, q = f / 2;
                    g[y * dw + x] = (luma(px[by * w + bx]) + luma(px[by * w + bx + q])
                            + luma(px[(by + q) * w + bx]) + luma(px[(by + q) * w + bx + q])) / 4;
                }
        });
        return g;
    }

    /** SAD of frame shifted by (dx,dy) against reference, sampled. Lower = better. */
    static long sad(int[] ref, int[] fr, int w, int h, int dx, int dy, int stride) {
        int x0 = Math.max(0, -dx), x1 = Math.min(w, w - dx);
        int y0 = Math.max(0, -dy), y1 = Math.min(h, h - dy);
        // fixed central crop so different shifts are compared on the same area
        int m = Math.min(w, h) / 8;
        x0 = Math.max(x0, m); x1 = Math.min(x1, w - m);
        y0 = Math.max(y0, m); y1 = Math.min(y1, h - m);
        long s = 0;
        for (int y = y0; y < y1; y += stride) {
            int rRow = y * w, fRow = (y + dy) * w + dx;
            for (int x = x0; x < x1; x += stride)
                s += Math.abs(ref[rRow + x] - fr[fRow + x]);
        }
        return s;
    }

    /** Returns {dx,dy} such that frame(x+dx, y+dy) matches ref(x,y). */
    static int[] align(int[][] refLevels, int[] factors, int[] framePx, int w, int h) {
        int dx = 0, dy = 0;
        for (int li = 0; li < factors.length; li++) {
            int f = factors[li];
            int lw = w / f, lh = h / f;
            int[] fr = grayDown(framePx, w, h, f);
            int range = li == 0 ? 18 : 3;
            int stride = Math.max(1, lw / 180);
            int cx = (li == 0) ? 0 : dx * 2, cy = (li == 0) ? 0 : dy * 2;
            long best = Long.MAX_VALUE; int bx = cx, by = cy;
            for (int yy = cy - range; yy <= cy + range; yy++)
                for (int xx = cx - range; xx <= cx + range; xx++) {
                    long s = sad(refLevels[li], fr, lw, lh, xx, yy, stride);
                    if (s < best) { best = s; bx = xx; by = yy; }
                }
            dx = bx; dy = by;
        }
        return new int[]{dx, dy}; // last level is full resolution
    }

    // ---------------- main fusion ----------------
    public static Result fuse(List<byte[]> frameBytes, Enhancer.Progress p) {
        Result res = new Result();
        // Decode all at fusion size only long enough to measure brightness,
        // then keep JPEG bytes and re-decode one at a time (memory).
        p.on(3, "Frames dekh raha hai (scene samajh raha hai)…");
        List<Bitmap> bmps = new ArrayList<>();
        List<Double> means = new ArrayList<>();
        for (byte[] b : frameBytes) {
            Bitmap bmp = decodeScaled(b, FUSION_LONG_EDGE);
            if (bmp == null) continue;
            bmps.add(bmp);
        }
        if (bmps.isEmpty()) return null;
        int w = bmps.get(0).getWidth(), h = bmps.get(0).getHeight();
        // Normalise sizes (should already match)
        for (int i = 0; i < bmps.size(); i++) {
            Bitmap b = bmps.get(i);
            if (b.getWidth() != w || b.getHeight() != h) {
                Bitmap s = Bitmap.createScaledBitmap(b, w, h, true);
                if (s != b) b.recycle();
                bmps.set(i, s);
            }
            int[] px = pixels(bmps.get(i));
            means.add(meanLuma(px));
        }
        // Classify: darkest = -EV, brightest = +EV, rest = burst.
        int darkI = 0, brightI = 0;
        for (int i = 0; i < bmps.size(); i++) {
            if (means.get(i) < means.get(darkI)) darkI = i;
            if (means.get(i) > means.get(brightI)) brightI = i;
        }
        double med = 0;
        List<Double> sorted = new ArrayList<>(means);
        java.util.Collections.sort(sorted);
        med = sorted.get(sorted.size() / 2);
        boolean haveBracket = bmps.size() >= 4
                && (med - means.get(darkI) > 10 || means.get(brightI) - med > 10)
                && darkI != brightI;
        List<Integer> burst = new ArrayList<>();
        for (int i = 0; i < bmps.size(); i++)
            if (!haveBracket || (i != darkI && i != brightI)) burst.add(i);
        if (burst.isEmpty()) burst.add(0);

        int refI = burst.get(0);
        Bitmap refBmp = bmps.get(refI);
        int[] refPx = pixels(refBmp);
        res.reference = refBmp.copy(Bitmap.Config.ARGB_8888, false);
        res.scene = detectScene(refPx);
        res.framesUsed = bmps.size();

        int[] factors = {8, 4, 2, 1};
        int[][] refLevels = new int[factors.length][];
        for (int i = 0; i < factors.length; i++) refLevels[i] = grayDown(refPx, w, h, factors[i]);

        // ---- robust temporal merge (HDR+) ----
        int n = w * h;
        final float[] sr = new float[n], sg = new float[n], sb = new float[n], sw = new float[n];
        final float refWeight = 1.4f; // anchor sharpness on the reference
        parallel(h, (y0, y1) -> {
            for (int i = y0 * w; i < y1 * w; i++) {
                int c = refPx[i];
                sr[i] = ((c >> 16) & 255) * refWeight;
                sg[i] = ((c >> 8) & 255) * refWeight;
                sb[i] = (c & 255) * refWeight;
                sw[i] = refWeight;
            }
        });
        float sigma = "Night".equals(res.scene) ? 28f : 20f;
        int merged = 1;
        for (int bi = 1; bi < burst.size(); bi++) {
            p.on(8 + (int) (38.0 * bi / Math.max(1, burst.size())),
                    "Burst fusion: frame " + (bi + 1) + "/" + burst.size()
                            + " align + merge (HDR+ style)…");
            int[] frPx = pixels(bmps.get(burst.get(bi)));
            int[] sh = align(refLevels, factors, frPx, w, h);
            final int dx = sh[0], dy = sh[1];
            if (Math.abs(dx) > w / 6 || Math.abs(dy) > h / 6) continue; // wild frame
            parallel(h, (y0, y1) -> {
                for (int y = y0; y < y1; y++) {
                    int fy = y + dy;
                    if (fy < 0 || fy >= h) continue;
                    for (int x = 0; x < w; x++) {
                        int fx = x + dx;
                        if (fx < 0 || fx >= w) continue;
                        int i = y * w + x;
                        int c = frPx[fy * w + fx], r0 = refPx[i];
                        int dr = ((c >> 16) & 255) - ((r0 >> 16) & 255);
                        int dg = ((c >> 8) & 255) - ((r0 >> 8) & 255);
                        int db = (c & 255) - (r0 & 255);
                        float d = (Math.abs(dr) + Math.abs(dg) + Math.abs(db)) / 3f;
                        if (d > 64) continue; // movement / occlusion: reject
                        float wt = 1f / (1f + (d / sigma) * (d / sigma)); // robust Cauchy weight
                        sr[i] += ((c >> 16) & 255) * wt;
                        sg[i] += ((c >> 8) & 255) * wt;
                        sb[i] += (c & 255) * wt;
                        sw[i] += wt;
                    }
                }
            });
            merged++;
        }
        final int[] mergedPx = new int[n];
        parallel(h, (y0, y1) -> {
            for (int i = y0 * w; i < y1 * w; i++) {
                float inv = 1f / Math.max(0.001f, sw[i]);
                mergedPx[i] = 0xFF000000 | (Enhancer.clamp(sr[i] * inv) << 16)
                        | (Enhancer.clamp(sg[i] * inv) << 8) | Enhancer.clamp(sb[i] * inv);
            }
        });
        int[] basePx = mergedPx;

        // ---- Mertens exposure fusion ----
        res.hdrUsed = false;
        if (haveBracket) {
            p.on(52, "HDR exposure fusion (-2 / 0 / +2 EV, Mertens 2007)…");
            int[] darkPx = alignedPixels(bmps.get(darkI), refLevels, factors, w, h);
            int[] brightPx = alignedPixels(bmps.get(brightI), refLevels, factors, w, h);
            basePx = exposureFusion(new int[][]{basePx, darkPx, brightPx},
                    new float[]{1.7f, 1.0f, 1.0f}, w, h);
            res.hdrUsed = true;
        }
        for (Bitmap b : bmps) if (b != res.reference) b.recycle();

        Bitmap fused = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        fused.setPixels(basePx, 0, w, 0, 0, w, h);
        res.fused = fused;
        res.report = merged + " frames merge hue"
                + (res.hdrUsed ? " + HDR bracket" : " (HDR bracket is phone par nahi mila, burst hi use hua)")
                + " • Scene: " + res.scene;
        return res;
    }

    static int[] alignedPixels(Bitmap bmp, int[][] refLevels, int[] factors, int w, int h) {
        int[] px = pixels(bmp);
        int[] sh = align(refLevels, factors, px, w, h);
        int dx = sh[0], dy = sh[1];
        if (dx == 0 && dy == 0) return px;
        int[] out = new int[w * h];
        parallel(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++) {
                int fy = Math.max(0, Math.min(h - 1, y + dy));
                for (int x = 0; x < w; x++) {
                    int fx = Math.max(0, Math.min(w - 1, x + dx));
                    out[y * w + x] = px[fy * w + fx];
                }
            }
        });
        return out;
    }

    static String detectScene(int[] px) {
        int[] hist = new int[256];
        int step = Math.max(1, px.length / 200000), n = 0;
        long s = 0;
        for (int i = 0; i < px.length; i += step) { int l = luma(px[i]); hist[l]++; s += l; n++; }
        double mean = (double) s / n;
        int dark = 0, bright = 0;
        for (int i = 0; i < 60; i++) dark += hist[i];
        for (int i = 200; i < 256; i++) bright += hist[i];
        if (mean < 72) return "Night";
        if (dark > n * 0.25 && bright > n * 0.15) return "Backlit";
        return "Day";
    }

    // ---- Mertens et al. 2007, blurred-weight simplification ----
    static int[] exposureFusion(int[][] imgs, float[] bias, int w, int h) {
        int f = 4, lw = w / f, lh = h / f, k = imgs.length;
        float[][] weights = new float[k][];
        // imgs[0]=merged base, [1]=dark (-EV), [2]=bright (+EV). Surgical
        // masking on top of Mertens weights: the dark frame only earns
        // weight where the base is near-clipped bright, the bright frame
        // only where the base is crushed dark. Everywhere else the clean
        // merged base wins — this avoids the washed-out look plain
        // exposure fusion can give on already tone-mapped JPEGs.
        int[] baseG = grayDown(imgs[0], w, h, f);
        for (int j = 0; j < k; j++) {
            int[] g = grayDown(imgs[j], w, h, f);
            float[] wt = new float[lw * lh];
            for (int y = 0; y < lh; y++) {
                for (int x = 0; x < lw; x++) {
                    int i = y * lw + x;
                    int c = imgs[j][Math.min(h - 1, y * f + f / 2) * w + Math.min(w - 1, x * f + f / 2)];
                    int r = (c >> 16) & 255, gg = (c >> 8) & 255, b = c & 255;
                    // contrast: |Laplacian|
                    int lap = 0;
                    if (x > 0 && y > 0 && x < lw - 1 && y < lh - 1)
                        lap = Math.abs(4 * g[i] - g[i - 1] - g[i + 1] - g[i - lw] - g[i + lw]);
                    float contrast = lap / 255f + 0.02f;
                    // saturation: std-dev of RGB
                    float mean = (r + gg + b) / 3f;
                    float sat = (float) Math.sqrt(((r - mean) * (r - mean)
                            + (gg - mean) * (gg - mean) + (b - mean) * (b - mean)) / 3f) / 255f + 0.02f;
                    // well-exposedness: Gaussian around mid-grey, per channel
                    float we = 1f;
                    int[] ch = {r, gg, b};
                    for (int v : ch) {
                        float d = v / 255f - 0.5f;
                        we *= (float) Math.exp(-(d * d) / (2 * 0.2f * 0.2f));
                    }
                    float mask = 1f;
                    if (j == 1) mask = Math.max(0f, Math.min(1f, (baseG[i] - 165) / 60f));
                    else if (j == 2) mask = Math.max(0f, Math.min(1f, (95 - baseG[i]) / 60f));
                    wt[i] = (float) (Math.pow(contrast, 1.0) * Math.pow(sat, 1.0)
                            * Math.pow(we + 1e-6, 1.0)) * bias[j] * mask + 1e-7f;
                }
            }
            weights[j] = boxBlur(wt, lw, lh, 7);
        }
        int[] out = new int[w * h];
        parallel(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++) {
                float fy = (float) y / f;
                for (int x = 0; x < w; x++) {
                    float fx = (float) x / f;
                    float sr = 0, sg = 0, sb = 0, swt = 0;
                    int i = y * w + x;
                    for (int j = 0; j < k; j++) {
                        float wt = bilinear(weights[j], lw, lh, fx, fy);
                        int c = imgs[j][i];
                        sr += ((c >> 16) & 255) * wt;
                        sg += ((c >> 8) & 255) * wt;
                        sb += (c & 255) * wt;
                        swt += wt;
                    }
                    float inv = 1f / Math.max(1e-9f, swt);
                    out[i] = 0xFF000000 | (Enhancer.clamp(sr * inv) << 16)
                            | (Enhancer.clamp(sg * inv) << 8) | Enhancer.clamp(sb * inv);
                }
            }
        });
        return out;
    }

    static float bilinear(float[] a, int w, int h, float x, float y) {
        x = Math.max(0, Math.min(w - 1.001f, x));
        y = Math.max(0, Math.min(h - 1.001f, y));
        int x0 = (int) x, y0 = (int) y;
        float tx = x - x0, ty = y - y0;
        int i = y0 * w + x0;
        return (a[i] * (1 - tx) + a[i + 1] * tx) * (1 - ty)
                + (a[i + w] * (1 - tx) + a[i + w + 1] * tx) * ty;
    }

    static float[] boxBlur(float[] a, int w, int h, int r) {
        float[] tmp = new float[w * h], out = new float[w * h];
        for (int y = 0; y < h; y++) {
            float s = 0;
            for (int x = -r; x <= r; x++) s += a[y * w + Math.max(0, Math.min(w - 1, x))];
            for (int x = 0; x < w; x++) {
                tmp[y * w + x] = s / (2 * r + 1);
                s += a[y * w + Math.min(w - 1, x + r + 1)] - a[y * w + Math.max(0, x - r)];
            }
        }
        for (int x = 0; x < w; x++) {
            float s = 0;
            for (int y = -r; y <= r; y++) s += tmp[Math.max(0, Math.min(h - 1, y)) * w + x];
            for (int y = 0; y < h; y++) {
                out[y * w + x] = s / (2 * r + 1);
                s += tmp[Math.min(h - 1, y + r + 1) * w + x] - tmp[Math.max(0, y - r) * w + x];
            }
        }
        return out;
    }

    // ---- Durand & Dorsey 2002 local tone mapping (simplified) ----
    static void localToneMap(int[] px, int w, int h, String scene, float strength) {
        int f = 8, lw = Math.max(2, w / f), lh = Math.max(2, h / f);
        float[] logSmall = new float[lw * lh];
        for (int y = 0; y < lh; y++)
            for (int x = 0; x < lw; x++) {
                long s = 0; int n = 0;
                for (int yy = y * f; yy < Math.min(h, (y + 1) * f); yy += 2)
                    for (int xx = x * f; xx < Math.min(w, (x + 1) * f); xx += 2) {
                        s += luma(px[yy * w + xx]); n++;
                    }
                logSmall[y * lw + x] = (float) (Math.log((double) s / n + 1) / Math.log(2));
            }
        // bilateral filter on the small log-luminance = base layer
        float[] base = new float[lw * lh];
        int r = 5;
        double meanB = 0;
        for (int y = 0; y < lh; y++) {
            for (int x = 0; x < lw; x++) {
                float c = logSmall[y * lw + x], swt = 0, s = 0;
                for (int dy = -r; dy <= r; dy++)
                    for (int dx = -r; dx <= r; dx++) {
                        int xx = Math.max(0, Math.min(lw - 1, x + dx));
                        int yy = Math.max(0, Math.min(lh - 1, y + dy));
                        float v = logSmall[yy * lw + xx];
                        float wt = (float) Math.exp(-(dx * dx + dy * dy) / (2 * 3.0 * 3.0)
                                - ((v - c) * (v - c)) / (2 * 0.35 * 0.35));
                        s += v * wt; swt += wt;
                    }
                base[y * lw + x] = s / swt;
                meanB += base[y * lw + x];
            }
        }
        meanB /= base.length;
        final float compression = "Backlit".equals(scene) ? 0.55f
                : "Night".equals(scene) ? 0.62f : 0.72f;
        final float lift = (float) Math.max(0, Math.min(0.8, (6.3 - meanB) * 0.28));
        final double mB = meanB;
        parallel(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++) {
                for (int x = 0; x < w; x++) {
                    int i = y * w + x;
                    int c = px[i];
                    float l = luma(c);
                    float logL = (float) (Math.log(l + 1) / Math.log(2));
                    float b = bilinear(base, lw, lh, (float) x / f, (float) y / f);
                    float detail = logL - b;
                    float b2 = (float) (mB + (b - mB) * compression + lift);
                    float logOut = b2 + detail * 1.12f;
                    float gain = (float) Math.pow(2, logOut - logL);
                    gain = Math.max(0.62f, Math.min(2.1f, gain));
                    gain = 1 + (gain - 1) * Math.min(1f, strength);
                    px[i] = 0xFF000000
                            | (Enhancer.clamp(((c >> 16) & 255) * gain) << 16)
                            | (Enhancer.clamp(((c >> 8) & 255) * gain) << 8)
                            | Enhancer.clamp((c & 255) * gain);
                }
            }
        });
    }

    // ---- "iPhone look" colour science ----
    static void colorScience(int[] px, int w, int h, float strength) {
        final float s = Math.min(1.2f, strength);
        final int[] lut = new int[256];
        for (int i = 0; i < 256; i++) {
            double x = i / 255.0;
            double y = x + 0.055 * s * Math.sin(2 * Math.PI * (x - 0.5)); // mild S-curve
            if (y > 0.80) y = 0.80 + (y - 0.80) * 0.82;                    // highlight rolloff
            lut[i] = Enhancer.clamp((float) (y * 255));
        }
        parallel(h, (y0, y1) -> {
            for (int i = y0 * w; i < y1 * w; i++) {
                int c = px[i];
                float r = lut[(c >> 16) & 255] * (1 + 0.030f * s);  // warm bias
                float g = lut[(c >> 8) & 255];
                float b = lut[c & 255] * (1 - 0.030f * s);
                float avg = (r + g + b) / 3f;
                float mx = Math.max(r, Math.max(g, b));
                boolean skin = r > 90 && g > 35 && b > 18 && r > g && r > b
                        && (r - g) > 12 && (r - b) < 130;
                float vib = 0.26f * s * (1f - Math.min(1f, (mx - avg) / 128f));
                if (skin) vib *= 0.30f; // protect skin tones
                r += (r - avg) * vib; g += (g - avg) * vib; b += (b - avg) * vib;
                // subtle split tone: teal shadows, warm highlights
                float l = avg / 255f;
                float sh = Math.max(0, 0.45f - l) * 14f * s;
                float hi = Math.max(0, l - 0.60f) * 12f * s;
                g += sh * 0.6f; b += sh; r -= sh * 0.5f;
                r += hi; b -= hi * 0.6f;
                px[i] = 0xFF000000 | (Enhancer.clamp(r) << 16)
                        | (Enhancer.clamp(g) << 8) | Enhancer.clamp(b);
            }
        });
    }

    /** Multi-scale detail with noise coring — safe because merged frame is clean. */
    static int[] detailRecovery(int[] px, int w, int h, float strength) {
        int[] blurBig = Enhancer.blurredPixels(px, w, h, 6);
        parallel(h, (y0, y1) -> {
            for (int i = y0 * w; i < y1 * w; i++) {
                int c = px[i], bl = blurBig[i];
                float r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                float dr = r - ((bl >> 16) & 255), dg = g - ((bl >> 8) & 255), db = b - (bl & 255);
                if (Math.abs(dr) < 3) dr = 0; // coring: don't amplify leftover noise
                if (Math.abs(dg) < 3) dg = 0;
                if (Math.abs(db) < 3) db = 0;
                px[i] = 0xFF000000 | (Enhancer.clamp(r + dr * 0.30f * strength) << 16)
                        | (Enhancer.clamp(g + dg * 0.30f * strength) << 8)
                        | Enhancer.clamp(b + db * 0.30f * strength);
            }
        });
        return Enhancer.sharpen(px, w, h, 0.85f * strength);
    }

    /** Tone + colour + detail + optional upscale, from a fused (or single) base. */
    public static Bitmap finish(Bitmap base, String scene, int mode, float strength,
                                int scale, Enhancer.Progress p, int startPct) {
        int w = base.getWidth(), h = base.getHeight();
        int[] px = pixels(base);
        p.on(startPct, "Local tone mapping (shadows upar, sky bacha kar)…");
        localToneMap(px, w, h, mode == Enhancer.NIGHT ? "Night" : scene, strength);
        p.on(startPct + 12, "iPhone-style color science…");
        colorScience(px, w, h, strength);
        if (mode == Enhancer.PORTRAIT) {
            int[] blurSmall = Enhancer.blurredPixels(px, w, h, 4);
            Enhancer.skinSmooth(px, blurSmall, 0.28f * strength);
        }
        p.on(startPct + 22, "Detail recovery (clean frame par sharpness)…");
        px = detailRecovery(px, w, h, mode == Enhancer.DETAIL ? strength * 1.25f : strength);
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, w, 0, 0, w, h);
        px = null;
        if (scale > 1) {
            p.on(90, "Pixels badha raha hai (" + scale + "x)…");
            long tw = (long) w * scale, th = (long) h * scale;
            double mp = tw * (double) th / 1e6;
            if (mp > 16.0) {
                double f = Math.sqrt(16.0 / mp);
                tw = Math.round(tw * f); th = Math.round(th * f);
            }
            if (tw > w) {
                Bitmap big = Bitmap.createScaledBitmap(out, (int) tw, (int) th, true);
                if (big != out) out.recycle();
                out = big;
                int bw = out.getWidth(), bh = out.getHeight();
                int[] bpx = pixels(out);
                bpx = Enhancer.sharpen(bpx, bw, bh, 0.32f * strength);
                out.setPixels(bpx, 0, bw, 0, 0, bw, bh);
            }
        }
        p.on(100, "Ho gaya ✓");
        return out;
    }
}
