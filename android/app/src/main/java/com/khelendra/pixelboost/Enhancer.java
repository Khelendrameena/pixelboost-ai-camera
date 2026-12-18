package com.khelendra.pixelboost;

import android.graphics.Bitmap;

/**
 * Real on-device image enhancement. No cloud, no generative model:
 * nothing is invented or redrawn, so the person and scene stay exactly
 * as photographed. Pipeline: edge-preserving denoise -> auto white
 * balance + histogram stretch (+ shadow lift at night) -> local
 * contrast / clarity + vibrance -> gentle skin smoothing in Portrait
 * -> unsharp detail -> high-quality upscale (extra pixels interpolated
 * by the platform scaler) -> final detail pass.
 */
public class Enhancer {

    public interface Progress { void on(int percent, String stage); }

    public static final int AUTO = 0, PORTRAIT = 1, NIGHT = 2, DETAIL = 3;

    static int clamp(float v) {
        int i = Math.round(v);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    public static Bitmap enhance(Bitmap src, int mode, float strength, int scale,
                                 Progress p) {
        // Working size cap: keeps memory safe on a 4-6GB phone.
        Bitmap work = src;
        int longEdge = Math.max(src.getWidth(), src.getHeight());
        if (longEdge > 3200) {
            float f = 3200f / longEdge;
            work = Bitmap.createScaledBitmap(src,
                    Math.round(src.getWidth() * f), Math.round(src.getHeight() * f), true);
        }
        int w = work.getWidth(), h = work.getHeight();
        int[] px = new int[w * h];
        work.getPixels(px, 0, w, 0, 0, w, h);

        p.on(5, "Noise saaf kar raha hai…");
        float denoiseAmt = mode == NIGHT ? 0.9f : mode == DETAIL ? 0.35f : 0.65f;
        px = bilateral(px, w, h, denoiseAmt * (0.5f + strength * 0.5f));

        p.on(25, "Light aur white balance theek kar raha hai…");
        autoTone(px, mode, strength);

        p.on(45, "Clarity aur color badha raha hai…");
        int[] blurBig = blurredPixels(px, w, h, 8);
        float clarity = (mode == DETAIL ? 0.55f : mode == PORTRAIT ? 0.22f : 0.38f) * strength;
        float vib = (mode == DETAIL ? 0.10f : 0.22f) * strength;
        clarityVibrance(px, blurBig, clarity, vib);
        blurBig = null;
        // v2: same local tone mapping + colour science as iPhone Mode,
        // so single/gallery photos also get the flagship look.
        p.on(52, "Local tone mapping + color science…");
        Computational.localToneMap(px, w, h, Computational.detectScene(px), strength * 0.85f);
        Computational.colorScience(px, w, h, strength);

        if (mode == PORTRAIT) {
            p.on(60, "Skin halki si smooth (real hi rahegi)…");
            int[] blurSmall = blurredPixels(px, w, h, 4);
            skinSmooth(px, blurSmall, 0.30f * strength);
            blurSmall = null;
        }

        p.on(70, "Detail sharp kar raha hai…");
        float sharp = (mode == DETAIL ? 0.9f : mode == PORTRAIT ? 0.45f : 0.65f) * strength;
        px = sharpen(px, w, h, sharp);

        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, w, 0, 0, w, h);
        px = null;

        if (scale > 1) {
            p.on(82, "Pixels badha raha hai (" + scale + "x upscale)…");
            long targetW = (long) w * scale, targetH = (long) h * scale;
            // Cap at ~16 megapixels so the phone does not run out of memory.
            double mp = targetW * (double) targetH / 1e6;
            if (mp > 16.0) {
                double f = Math.sqrt(16.0 / mp);
                targetW = Math.round(targetW * f);
                targetH = Math.round(targetH * f);
            }
            if (targetW > w) {
                Bitmap big = Bitmap.createScaledBitmap(out, (int) targetW, (int) targetH, true);
                if (big != out) out.recycle();
                out = big;
                p.on(92, "Final detail pass…");
                int bw = out.getWidth(), bh = out.getHeight();
                int[] bpx = new int[bw * bh];
                out.getPixels(bpx, 0, bw, 0, 0, bw, bh);
                bpx = sharpen(bpx, bw, bh, 0.35f * strength);
                out.setPixels(bpx, 0, bw, 0, 0, bw, bh);
            }
        }
        p.on(100, "Ho gaya ✓");
        return out;
    }

    /** 3x3 edge-preserving (bilateral-like) denoise. */
    static int[] bilateral(int[] px, int w, int h, float amount) {
        int[] out = new int[px.length];
        float sigma = 28f;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                int c = px[i];
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) { out[i] = c; continue; }
                int cr = (c >> 16) & 255, cg = (c >> 8) & 255, cb = c & 255;
                float sw = 0, sr = 0, sg = 0, sb = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int n = px[i + dy * w + dx];
                        int nr = (n >> 16) & 255, ng = (n >> 8) & 255, nb = n & 255;
                        float d = Math.abs(nr - cr) + Math.abs(ng - cg) + Math.abs(nb - cb);
                        float weight = (dx == 0 && dy == 0) ? 2f
                                : (float) Math.exp(-(d * d) / (2 * sigma * sigma * 9));
                        sw += weight; sr += nr * weight; sg += ng * weight; sb += nb * weight;
                    }
                }
                int r = clamp(cr + (sr / sw - cr) * amount);
                int g = clamp(cg + (sg / sw - cg) * amount);
                int b = clamp(cb + (sb / sw - cb) * amount);
                out[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        return out;
    }

    /** Gray-world white balance + percentile histogram stretch + night shadow lift. */
    static void autoTone(int[] px, int mode, float strength) {
        long sumR = 0, sumG = 0, sumB = 0;
        int[] hist = new int[256];
        int step = Math.max(1, px.length / 400000);
        int count = 0;
        for (int i = 0; i < px.length; i += step) {
            int c = px[i];
            int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
            sumR += r; sumG += g; sumB += b;
            hist[(r * 299 + g * 587 + b * 114) / 1000]++;
            count++;
        }
        double avg = (sumR + sumG + sumB) / 3.0;
        float gr = clampGain(avg / Math.max(1, sumR));
        float gg = clampGain(avg / Math.max(1, sumG));
        float gb = clampGain(avg / Math.max(1, sumB));
        // Blend gains toward 1 so colours never go weird.
        gr = 1 + (gr - 1) * 0.6f * strength;
        gg = 1 + (gg - 1) * 0.6f * strength;
        gb = 1 + (gb - 1) * 0.6f * strength;

        int lo = percentile(hist, count, 0.004);
        int hi = percentile(hist, count, 0.996);
        if (hi - lo < 40) { lo = 0; hi = 255; }
        // Only stretch part of the way — real look stays.
        lo = Math.round(lo * 0.7f * strength);
        hi = 255 - Math.round((255 - hi) * 0.7f * strength);
        float[] lut = new float[256];
        float gamma = mode == NIGHT ? 0.72f : 0.94f;
        for (int i = 0; i < 256; i++) {
            float v = (i - lo) * 255f / Math.max(1, hi - lo);
            v = Math.max(0, Math.min(255, v));
            float g2 = (float) (Math.pow(v / 255.0, gamma) * 255);
            lut[i] = v + (g2 - v) * strength;
        }
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            int r = clamp(lut[(c >> 16) & 255] * gr);
            int g = clamp(lut[(c >> 8) & 255] * gg);
            int b = clamp(lut[c & 255] * gb);
            px[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
    }

    static float clampGain(double g) { return (float) Math.max(0.82, Math.min(1.20, g)); }

    static int percentile(int[] hist, int count, double q) {
        int target = (int) (count * q), acc = 0;
        for (int i = 0; i < 256; i++) { acc += hist[i]; if (acc >= target) return i; }
        return 255;
    }

    /** Cheap large-radius blur: shrink, then scale back up with filtering. */
    static int[] blurredPixels(int[] px, int w, int h, int factor) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        b.setPixels(px, 0, w, 0, 0, w, h);
        Bitmap small = Bitmap.createScaledBitmap(b,
                Math.max(1, w / factor), Math.max(1, h / factor), true);
        Bitmap back = Bitmap.createScaledBitmap(small, w, h, true);
        int[] out = new int[w * h];
        back.getPixels(out, 0, w, 0, 0, w, h);
        b.recycle(); small.recycle(); back.recycle();
        return out;
    }

    static void clarityVibrance(int[] px, int[] blur, float clarity, float vib) {
        for (int i = 0; i < px.length; i++) {
            int c = px[i], bl = blur[i];
            float r = ((c >> 16) & 255) + (((c >> 16) & 255) - ((bl >> 16) & 255)) * clarity;
            float g = ((c >> 8) & 255) + (((c >> 8) & 255) - ((bl >> 8) & 255)) * clarity;
            float b = (c & 255) + ((c & 255) - (bl & 255)) * clarity;
            float avg = (r + g + b) / 3f;
            float mx = Math.max(r, Math.max(g, b));
            // Vibrance: boost dull colours more than already-saturated ones.
            float amt = vib * (1f - Math.min(1f, (mx - avg) / 128f));
            r += (r - avg) * amt; g += (g - avg) * amt; b += (b - avg) * amt;
            px[i] = 0xFF000000 | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
        }
    }

    static void skinSmooth(int[] px, int[] blur, float amount) {
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
            boolean skin = r > 90 && g > 35 && b > 18 && r > g && r > b
                    && (r - g) > 12 && (r - b) < 130;
            if (!skin) continue;
            int bl = blur[i];
            int nr = clamp(r + (((bl >> 16) & 255) - r) * amount);
            int ng = clamp(g + (((bl >> 8) & 255) - g) * amount);
            int nb = clamp(b + ((bl & 255) - b) * amount);
            px[i] = 0xFF000000 | (nr << 16) | (ng << 8) | nb;
        }
    }

    /** Unsharp mask with a 3x3 box blur. */
    static int[] sharpen(int[] px, int w, int h, float amount) {
        int[] out = new int[px.length];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                int c = px[i];
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) { out[i] = c; continue; }
                int sr = 0, sg = 0, sb = 0;
                for (int dy = -1; dy <= 1; dy++)
                    for (int dx = -1; dx <= 1; dx++) {
                        int n = px[i + dy * w + dx];
                        sr += (n >> 16) & 255; sg += (n >> 8) & 255; sb += n & 255;
                    }
                int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                out[i] = 0xFF000000
                        | (clamp(r + (r - sr / 9f) * amount) << 16)
                        | (clamp(g + (g - sg / 9f) * amount) << 8)
                        | clamp(b + (b - sb / 9f) * amount);
            }
        }
        return out;
    }
}
