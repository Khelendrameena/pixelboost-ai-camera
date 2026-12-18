# PixelBoost AI Camera v2.0 — Computational Photography

Native Android camera that implements the actual published computational
photography techniques behind flagship phone cameras, simplified to run
on-device in plain Java. Offline, no APIs, no ML model, no generative AI —
the person and scene stay exactly real.

## iPhone Mode (default)

One click captures **8 frames**: 6 same-exposure burst frames + a dark
(-2 EV) and bright (+2 EV) bracket frame. Then:

1. **Burst fusion — Hasinoff et al., "Burst Photography for High Dynamic
   Range and Low-Light Imaging on Mobile Cameras" (Google HDR+, SIGGRAPH
   Asia 2016).** Frames are aligned to a reference (coarse-to-fine pyramid
   translation search, SAD) and merged with robust per-pixel weights:
   moving/misaligned pixels are rejected, agreeing pixels are averaged.
   Averaging cuts random noise substantially — this is the biggest
   quality jump, and is basically what HDR+ / Apple Deep Fusion do.
   *Simplifications:* global translation instead of tile alignment, JPEG
   instead of RAW, per-pixel robust weights instead of tile DFT weights.
2. **Exposure fusion — Mertens, Kautz & Van Reeth, "Exposure Fusion"
   (Pacific Graphics 2007).** Contrast / saturation / well-exposedness
   weight maps blend the bracket frames into the merged base, surgically
   masked so the dark frame only rescues clipped highlights and the
   bright frame only lifts crushed shadows. *Simplification:* blurred
   low-resolution weight maps instead of a full Laplacian pyramid.
3. **Local tone mapping — Durand & Dorsey, "Fast Bilateral Filtering for
   the Display of High-Dynamic-Range Images" (SIGGRAPH 2002).**
   Log-luminance split into bilateral base + detail; base contrast
   compressed (shadows up, highlights protected), detail kept.
4. **Colour science ("iPhone look"):** mild S-curve, highlight soft-knee
   rolloff, warm bias, vibrance with skin-tone protection, subtle
   teal-shadow/warm-highlight split tone. Taste, not a paper — Apple does
   not publish its colour pipeline.
5. **Detail recovery:** multi-scale unsharp with noise coring, safe
   because the merged frame is clean. True handheld multi-frame
   super-resolution (Wronski et al. 2019, sub-pixel drizzle) is *not*
   done: at these resolutions it needs hundreds of MB and minutes in
   Java, and with JPEG input the gain over merge+detail is small.
6. **Scene detection** (Day / Night / Backlit from the histogram) tunes
   merge sigma and tone compression automatically.

Synthetic tests (Linux): alignment recovered a known shift exactly;
6-frame robust merge cut noise RMSE 14.1 → 9.1; exposure fusion lifted
shadows 30 → 48 and pulled highlights 195 → 188 while keeping midtones
at noise level. These are synthetic numbers, not phone benchmarks.

**Honest limit:** the sensor and lens are still the phone's. A small
sensor with a cheap lens cannot literally become an iPhone — but noise,
dynamic range and colour get much closer than any single-frame filter.
Steady hands matter; fast-moving scenes fuse less. Processing takes
several seconds (progress shown). No fake portrait bokeh: without real
segmentation it looks bad, so quality won over feature count.

## Also included (v1)

- Camera2 preview, front/back, flash, tap refocus, 3s/10s timer, gallery
- Pose guides, rule-of-thirds grid, level indicator
- Single/gallery enhance (denoise, tone, colour science, 1x/2x/3x upscale)
- Modes Auto / Portrait / Night / Detail, strength slider
- Before/after slider, save to Pictures/PixelBoost, share
- 🔬 Engineering screen in-app explaining the papers

Fallbacks: if burst/bracket capture fails on a device, partial frames
still fuse; worst case it falls back to a single photo.

## v2.1 — safety fix (real-device selfie artifacts)
v2.0 on a real Redmi front-camera selfie produced streaks, ghosting and
black blotches. Root causes: HDR bracket frames were edge-clamped when
shifted, burst accepted huge shifts and pixel diffs up to 64, and delayed
bracket shots let the subject move so misaligned hair was painted onto the
forehead. v2.1: front camera = 4 fast frames, no HDR bracket; strict frame
acceptance (shift, residual, inliers); per-pixel merge weight reaches zero
at diff 28 with the reference dominant; borders are reference-only (never
clamped); HDR only for back-camera backlit scenes, with alignment, exposure
and per-pixel sanity checks and a 45% contribution cap; post-fusion safety
check discards any suspicious fusion in favour of the best single frame;
gentler tone/colour/detail. Synthetic tests: moving subject 0% bad pixels,
borders identical to reference, hair-blob bracket rejected, static noise
RMSE 11.99 -> 9.67 before denoise.

## v3.0 — HD Mode (noise-free + sharp)

User feedback on v2.1: clean, but not the "HD" look. We checked real
neural options first and did not fake them: the official TFLite ESRGAN
model is fixed 50x50 -> 200x200 at ~587 ms/tile on a Pixel 3 CPU
(over a thousand overlapped tiles per phone photo = many minutes +
seams); Real-ESRGAN x4v3 LiteRT conversions need the LiteRT
CompiledModel GPU runtime, unverifiable in this manual no-Gradle build
without the device; pure-Java ESPCN/FSRCNN is ~10-20k MACs/pixel =
minutes per photo for a small gain on a large JPEG.

HD Mode (default ON) is instead the strongest classical pipeline that
really runs on the phone: Immerkaer noise estimation -> fast Non-Local
Means denoise (Buades et al. 2005, Darbon shift variant, patch-based,
multi-thread) -> YCbCr chroma denoise via guided filter (He et al.
2013) -> multi-scale Wiener-style detail recovery (fine/micro/medium
bands, noise coring, soft clipping, local min/max halo clamp, skin
mask protection) -> Lanczos-3 upscale (cap 3400px / 10 MP; NEDI
rejected for JPEG zipper artifacts) -> final crispness. v2.1 fusion
safety is unchanged; HD runs on the fused base or a single/gallery
photo, with honest progress %. Expect ~10-30 s on a budget phone.

Synthetic test (blurred + sigma~10 noise image, desktop JVM): PSNR
27.04 -> 31.75 dB vs clean, flat-area noise std 9.9 -> 3.4, building
edge step 39 (blurred) -> 52 (clean 44), 0% pixels moved >70 luma,
0.003% extreme pixels. Phone-size 1536x2048 -> 2550x3400 took 6.0 s
on the 4-core VM (phone will be slower). Limit unchanged: sensor/lens
are the phone's; this is a noise-free sharp HD look, not invented
detail and not a flagship sensor. Face/scene stay real.

## v3.1 — Look presets (colour grading, the "4K wallpaper" look)

The dramatic teal-lake / orange-foliage reference photo is mostly a
**grade**, not AI: teal-orange split toning, targeted HSL (blues pushed
to teal and deepened, oranges enriched, greens toward teal, yellows
toward orange), deep S-curve with slightly crushed blacks and highlight
rolloff, dark-channel dehaze (He et al. 2009, gentled and skin-aware),
clarity/texture and a vignette. Baked into a real 33^3 3D LUT per look,
trilinear interpolation, multi-threaded.

Looks: **🎬 Cinematic 4K** (reference match), **🌅 Vivid Travel**,
**🤳 Clean Portrait**, **Natural** (v3), plus **Auto** — back camera
defaults to Cinematic, selfie to Clean Portrait. Look-strength slider
blends the grade. Skin hue is locked in every look (skin lives in the
orange band; a naive teal-orange grade turns people orange). 4K output
option: 3840 long edge, 11.5 MP memory cap.

Synthetic tests (hazy landscape, Cinematic at 90%): sky saturation
0.22 → 0.43 and hue 219° → 202° (teal), lake 0.46 → 0.82, foliage
0.48 → 0.61 with hue kept, texture gradient x2.1, **0.000% black or
white clipping**, full-pipeline skin patch hue moved only **+0.7°**.
First tuning pass was far too aggressive (saturation 0.98, orange skin)
and was caught by these tests before shipping.

Neural AI still not used, for the v3.0 reasons: official TFLite ESRGAN
is 50x50 tiles at ~0.6 s each — over a thousand tiles, minutes per
photo, plus seams. Grading is what the reference actually is. The grade
changes colour mood only; person and scene stay real, and a weak sensor
still cannot invent detail it never captured.
