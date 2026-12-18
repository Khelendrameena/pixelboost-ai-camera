package com.khelendra.pixelboost;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.ExifInterface;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {

    private TextureView preview;
    private OverlayView overlay;
    private TextView status, info, stageText, modeText, scaleText, lookText;
    private LinearLayout cameraScreen, editScreen;
    private CompareView compare;
    private ProgressBar progress;
    private SeekBar strengthBar, lookBar;
    private Button enhanceBtn, hdEditB, lookCamB;

    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader imageReader;
    private HandlerThread camThread;
    private Handler camHandler;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean front = false, flashOn = false, capturingFront = false;
    private int timerSec = 0, sensorOrientation = 90;
    private Size previewSize;

    private Bitmap original, enhanced;
    private Uri savedUri;
    private int mode = Enhancer.AUTO, scale = 4; // 4 = 4K (3840)
    private int look = GradeEngine.AUTO;
    private boolean sourceFront = false;
    private final String[] modeNames = {"Auto", "Portrait", "Night", "Detail"};
    private boolean busy = false;
    // v2 computational photography
    private boolean iphoneMode = true, capturing = false, hdMode = true;
    private final List<byte[]> frameBytes = new ArrayList<>();
    private int expectedFrames = 0, darkComp = -6, brightComp = 6;
    private Surface previewSurface;
    private Bitmap fusedBase;
    private String fusedScene = "Day", fusedReport = "";

    @Override
    protected void onCreate(Bundle s) {
        super.onCreate(s);
        buildUi();
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        }
        SensorManager sm = (SensorManager) getSystemService(SENSOR_SERVICE);
        Sensor acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (acc != null) sm.registerListener(new SensorEventListener() {
            public void onSensorChanged(SensorEvent e) {
                overlay.tilt = (float) Math.toDegrees(
                        Math.atan2(e.values[0], Math.max(0.1f, Math.abs(e.values[1]))));
                overlay.invalidate();
            }
            public void onAccuracyChanged(Sensor s2, int a) {}
        }, acc, SensorManager.SENSOR_DELAY_UI);
    }

    // ---------------- UI ----------------
    private TextView label(String t, int sp, int color) {
        TextView v = new TextView(this);
        v.setText(t); v.setTextSize(sp); v.setTextColor(color);
        v.setPadding(16, 10, 16, 10);
        return v;
    }
    private Button btn(String t) {
        Button b = new Button(this);
        b.setText(t); b.setTextSize(13);
        b.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0A0F1A);
        int screenW = getResources().getDisplayMetrics().widthPixels;

        cameraScreen = new LinearLayout(this);
        cameraScreen.setOrientation(LinearLayout.VERTICAL);
        cameraScreen.addView(label("📸 PixelBoost AI Camera", 20, 0xFF00E5FF));

        FrameLayout frame = new FrameLayout(this);
        frame.setLayoutParams(new LinearLayout.LayoutParams(screenW, screenW * 4 / 3));
        preview = new TextureView(this);
        overlay = new OverlayView(this);
        frame.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        frame.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        cameraScreen.addView(frame);
        preview.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) refocus();
            return true;
        });

        LinearLayout row0 = new LinearLayout(this);
        Button ipB = btn("📱 iPhone Mode: ON (safe merge)");
        Button engB = btn("🔬 Engineering");
        row0.addView(ipB); row0.addView(engB);
        Button hdB = btn("💎 HD Mode: ON — noise-free + sharp (10-30 sec lagega)");
        cameraScreen.addView(hdB);
        hdB.setOnClickListener(v -> {
            hdMode = !hdMode;
            hdB.setText(hdMode ? "💎 HD Mode: ON — noise-free + sharp (10-30 sec lagega)"
                    : "HD Mode: OFF (fast, halka enhance)");
            if (hdEditB != null) hdEditB.setText(hdMode ? "💎 HD: ON" : "HD: OFF");
        });
        lookCamB = btn("🎨 Look: Auto (back = 🎬 Cinematic 4K, selfie = 🤳 Clean Portrait)");
        cameraScreen.addView(lookCamB);
        lookCamB.setOnClickListener(v -> {
            look = (look + 1) % 5;
            updateLookText();
        });
        cameraScreen.addView(row0);
        ipB.setOnClickListener(v -> {
            iphoneMode = !iphoneMode;
            ipB.setText(iphoneMode ? "📱 iPhone Mode: ON (safe merge)" : "📷 Single photo mode");
            status.setText(iphoneMode
                    ? "iPhone Mode: safe frames lekar merge karega, hilte frame reject honge — click ke baad haath steady rakhna, kuch second lagenge"
                    : "Single mode: ek photo, phir enhance");
        });
        engB.setOnClickListener(v -> showEngineering());

        LinearLayout row1 = new LinearLayout(this);
        Button poseB = btn("🧍 Pose");
        Button gridB = btn("▦ Grid");
        Button timerB = btn("⏱ Timer: off");
        Button flashB = btn("⚡ Flash: off");
        row1.addView(poseB); row1.addView(gridB); row1.addView(timerB); row1.addView(flashB);
        cameraScreen.addView(row1);
        poseB.setOnClickListener(v -> {
            overlay.pose = (overlay.pose + 1) % 5;
            overlay.invalidate();
            status.setText("Pose guide: " + OverlayView.POSE_NAMES[overlay.pose]
                    + " — outline me khade ho jao, photo real hi rahegi");
        });
        gridB.setOnClickListener(v -> { overlay.grid = !overlay.grid; overlay.invalidate(); });
        timerB.setOnClickListener(v -> {
            timerSec = timerSec == 0 ? 3 : timerSec == 3 ? 10 : 0;
            timerB.setText("⏱ Timer: " + (timerSec == 0 ? "off" : timerSec + "s"));
        });
        flashB.setOnClickListener(v -> {
            flashOn = !flashOn;
            flashB.setText("⚡ Flash: " + (flashOn ? "on" : "off"));
        });

        LinearLayout row2 = new LinearLayout(this);
        Button galleryB = btn("🖼 Gallery");
        Button shootB = btn("⬤  PHOTO");
        shootB.setTextSize(18);
        Button switchB = btn("🔄 Camera");
        row2.addView(galleryB); row2.addView(shootB); row2.addView(switchB);
        cameraScreen.addView(row2);
        shootB.setOnClickListener(v -> shoot());
        switchB.setOnClickListener(v -> { front = !front; closeCamera(); openCamera(); });
        galleryB.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            startActivityForResult(i, 7);
        });
        status = label("iPhone Mode + HD Mode ON: safe merge, phir noise-free sharp HD. Click ke baad haath steady rakho, HD me 10-30 sec lag sakte hain, progress dikhega. Chehra/scene real hi rahenge.",
                13, 0xFFB0BEC5);
        cameraScreen.addView(status);

        // ---- Edit screen ----
        editScreen = new LinearLayout(this);
        editScreen.setOrientation(LinearLayout.VERTICAL);
        compare = new CompareView(this);
        compare.setLayoutParams(new LinearLayout.LayoutParams(-1, screenW));
        editScreen.addView(compare);
        info = label("", 13, 0xFFB0BEC5);
        editScreen.addView(info);

        LinearLayout modes = new LinearLayout(this);
        for (int i = 0; i < 4; i++) {
            final int m = i;
            Button b = btn(modeNames[i]);
            b.setOnClickListener(v -> { mode = m; updateModeText(); });
            modes.addView(b);
        }
        editScreen.addView(modes);
        modeText = label("", 14, 0xFF2DFF8F);
        editScreen.addView(modeText);
        LinearLayout looks1 = new LinearLayout(this);
        LinearLayout looks2 = new LinearLayout(this);
        String[] lookNames = {"Auto look", "🎬 Cinematic 4K", "🌅 Vivid Travel",
                "🤳 Clean Portrait", "Natural"};
        for (int i = 0; i < 5; i++) {
            final int lk = i;
            Button b = btn(lookNames[i]);
            b.setOnClickListener(v -> { look = lk; updateLookText(); });
            (i < 3 ? looks1 : looks2).addView(b);
        }
        editScreen.addView(looks1);
        editScreen.addView(looks2);
        lookText = label("", 14, 0xFFFFC857);
        editScreen.addView(lookText);
        editScreen.addView(label("Look strength (grade kitna tagda)", 12, 0xFF78909C));
        lookBar = new SeekBar(this);
        lookBar.setMax(100); lookBar.setProgress(90);
        editScreen.addView(lookBar);
        editScreen.addView(label("Enhance strength", 12, 0xFF78909C));
        strengthBar = new SeekBar(this);
        strengthBar.setMax(100); strengthBar.setProgress(70);
        editScreen.addView(strengthBar);

        LinearLayout row3 = new LinearLayout(this);
        Button scaleB = btn("Pixels: 4K");
        hdEditB = btn("💎 HD: ON");
        enhanceBtn = btn("✨ ENHANCE KARO");
        row3.addView(scaleB); row3.addView(hdEditB); row3.addView(enhanceBtn);
        hdEditB.setOnClickListener(v -> {
            hdMode = !hdMode;
            hdEditB.setText(hdMode ? "💎 HD: ON" : "HD: OFF");
        });
        editScreen.addView(row3);
        scaleText = label("4K = 3840 long edge (HD Mode me). File badi hogi, time/memory zyada lagega — memory error aaye to 2x kar lena.",
                12, 0xFF78909C);
        editScreen.addView(scaleText);
        scaleB.setOnClickListener(v -> {
            scale = scale == 4 ? 2 : scale == 2 ? 3 : scale == 3 ? 1 : 4;
            scaleB.setText(scale == 4 ? "Pixels: 4K" : "Pixels: " + scale + "x");
        });
        enhanceBtn.setOnClickListener(v -> runEnhance());

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100); progress.setVisibility(View.GONE);
        editScreen.addView(progress);
        stageText = label("", 14, 0xFF00E5FF);
        editScreen.addView(stageText);

        LinearLayout row4 = new LinearLayout(this);
        Button saveB = btn("💾 Save");
        Button shareB = btn("↗ Share");
        Button backB = btn("📸 Wapas camera");
        row4.addView(saveB); row4.addView(shareB); row4.addView(backB);
        editScreen.addView(row4);
        saveB.setOnClickListener(v -> save(true));
        shareB.setOnClickListener(v -> share());
        backB.setOnClickListener(v -> showCamera());

        editScreen.addView(label("Sach baat: ye app sharpness, light aur color sudhaarta hai aur pixels badhata hai — "
                + "lekin jo detail kamzor camera ne capture hi nahi ki, wo invent nahi kar sakta. "
                + "Isiliye chehra aur scene 100% real rehte hain, koi fake AI chehra nahi banta. "
                + "Look (Cinematic/Vivid) sirf color ka mood badalta hai — wahi grading jo 4K wallpaper wali photo me hoti hai, insaan nahi badalta. Skin ka rang lock rakha hai.",
                12, 0xFF78909C));
        updateModeText();
        updateLookText();

        ScrollView editScroll = new ScrollView(this);
        editScroll.addView(editScreen);
        editScroll.setVisibility(View.GONE);
        editScroll.setTag("edit");
        root.addView(cameraScreen);
        root.addView(editScroll);
        setContentView(root);
        this.editScroll = editScroll;

        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) { openCamera(); }
            public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {}
            public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { closeCamera(); return true; }
            public void onSurfaceTextureUpdated(SurfaceTexture s) {}
        });
    }
    private ScrollView editScroll;

    private void updateModeText() {
        String[] d = {"Auto — har photo ke liye", "Portrait — chehra halka smooth, real hi rahega",
                "Night — andhere wali photo roshan + noise kam",
                "Detail — document/text, zyada sharp"};
        modeText.setText("Mode: " + d[mode]);
    }

    private void updateLookText() {
        String[] d = {"Auto — back camera par 🎬 Cinematic 4K, selfie par 🤳 Clean Portrait",
                "🎬 Cinematic 4K — teal-orange, deep contrast, dehaze (wallpaper wala look)",
                "🌅 Vivid Travel — saaf saturated rang, travel photo jaisa",
                "🤳 Clean Portrait — natural skin, soft light, selfie ke liye",
                "Natural — v3 wala look, koi grade nahi"};
        if (lookText != null) lookText.setText("Look: " + d[look]);
        if (lookCamB != null) lookCamB.setText("🎨 Look: " + d[look]);
    }

    private float lookStrength() {
        return lookBar == null ? 0.9f : lookBar.getProgress() / 100f;
    }

    /** Grade a finished bitmap (non-HD path; HD grades inside HdEngine). */
    private Bitmap gradeBitmap(Bitmap bmp, int resolvedLook, Enhancer.Progress prog) {
        if (resolvedLook == GradeEngine.NATURAL) return bmp;
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] px = Computational.pixels(bmp);
        GradeEngine.apply(px, w, h, resolvedLook, lookStrength(), prog, 92, 99);
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, w, 0, 0, w, h);
        return out;
    }

    private void showCamera() {
        editScroll.setVisibility(View.GONE);
        cameraScreen.setVisibility(View.VISIBLE);
        if (preview.isAvailable() && camera == null) openCamera();
    }

    private void showEdit(Bitmap bmp) {
        original = bmp; enhanced = null; savedUri = null; fusedBase = null; fusedReport = "";
        compare.before = bmp; compare.after = null; compare.split = 0.5f;
        compare.invalidate();
        info.setText(String.format(Locale.US, "Original: %d × %d  (%.1f MP) — Enhance dabao",
                bmp.getWidth(), bmp.getHeight(),
                bmp.getWidth() * (double) bmp.getHeight() / 1e6));
        stageText.setText("");
        cameraScreen.setVisibility(View.GONE);
        editScroll.setVisibility(View.VISIBLE);
    }

    // ---------------- Enhance / save ----------------
    private void runEnhance() {
        if (original == null || busy) return;
        busy = true;
        progress.setVisibility(View.VISIBLE);
        progress.setProgress(0);
        final float strength = 0.3f + strengthBar.getProgress() / 100f * 0.9f;
        final Bitmap src = original;
        new Thread(() -> {
            try {
                Enhancer.Progress prog = (pct, stage) ->
                        ui.post(() -> {
                            progress.setProgress(pct);
                            stageText.setText(pct + "% — " + stage);
                        });
                final int resolved = GradeEngine.resolve(look, sourceFront);
                Bitmap out = hdMode
                        ? HdEngine.enhance(fusedBase != null ? fusedBase : src, fusedScene,
                                mode, strength, scale, fusedBase != null, prog, 0,
                                resolved, lookStrength())
                        : gradeBitmap(fusedBase != null
                                ? Computational.finish(fusedBase, fusedScene, mode, strength,
                                        scale == 4 ? 2 : scale, prog, 60)
                                : Enhancer.enhance(src, mode, strength,
                                        scale == 4 ? 2 : scale, prog), resolved, prog);
                ui.post(() -> {
                    busy = false;
                    enhanced = out; savedUri = null;
                    compare.after = out; compare.invalidate();
                    info.setText(String.format(Locale.US,
                            "Original: %d × %d (%.1f MP)   →   Nayi: %d × %d (%.1f MP)\n"
                            + "Ungli ghumakar before/after dekho. Pasand aaye to Save karo.",
                            src.getWidth(), src.getHeight(),
                            src.getWidth() * (double) src.getHeight() / 1e6,
                            out.getWidth(), out.getHeight(),
                            out.getWidth() * (double) out.getHeight() / 1e6));
                });
            } catch (OutOfMemoryError e) {
                ui.post(() -> {
                    busy = false; progress.setVisibility(View.GONE);
                    stageText.setText("Memory kam pad gayi — Pixels 1x ya 2x karke phir try karo.");
                });
            } catch (Exception e) {
                ui.post(() -> {
                    busy = false; progress.setVisibility(View.GONE);
                    stageText.setText("Error: " + e.getMessage());
                });
            }
        }).start();
    }

    private Uri save(boolean toastIt) {
        Bitmap bmp = enhanced != null ? enhanced : original;
        if (bmp == null) return null;
        if (savedUri != null) { if (toastIt) toast("Pehle se save hai ✓"); return savedUri; }
        try {
            ContentValues v = new ContentValues();
            String name = "PixelBoost_" + System.currentTimeMillis() + ".jpg";
            v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            if (Build.VERSION.SDK_INT >= 29)
                v.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/PixelBoost");
            Uri uri = getContentResolver().insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            OutputStream os = getContentResolver().openOutputStream(uri);
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, os);
            os.close();
            savedUri = uri;
            if (toastIt) toast("Gallery me save ho gayi ✓ (Pictures/PixelBoost)");
            return uri;
        } catch (Exception e) {
            toast("Save nahi hua: " + e.getMessage());
            return null;
        }
    }

    private void share() {
        Uri uri = save(false);
        if (uri == null) return;
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("image/jpeg");
        i.putExtra(Intent.EXTRA_STREAM, uri);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, "Photo bhejo"));
    }

    private void toast(String t) { Toast.makeText(this, t, Toast.LENGTH_LONG).show(); }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == 7 && res == RESULT_OK && data != null && data.getData() != null) {
            try {
                InputStream in = getContentResolver().openInputStream(data.getData());
                byte[] bytes = readAll(in);
                Bitmap bmp = decodeRotated(bytes);
                sourceFront = false; // gallery: landscape default, look badal sakte ho
                if (bmp != null) showEdit(bmp);
            } catch (Exception e) { toast("Photo khuli nahi: " + e.getMessage()); }
        }
    }

    private byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536]; int n;
        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        in.close();
        return o.toByteArray();
    }

    private Bitmap decodeRotated(byte[] bytes) {
        Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        if (bmp == null) return null;
        try {
            ExifInterface ex = new ExifInterface(new ByteArrayInputStream(bytes));
            int o = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL);
            Matrix m = new Matrix();
            if (o == ExifInterface.ORIENTATION_ROTATE_90) m.postRotate(90);
            else if (o == ExifInterface.ORIENTATION_ROTATE_180) m.postRotate(180);
            else if (o == ExifInterface.ORIENTATION_ROTATE_270) m.postRotate(270);
            else return bmp;
            Bitmap r = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (r != bmp) bmp.recycle();
            return r;
        } catch (Exception e) { return bmp; }
    }

    // ---------------- Camera2 ----------------
    private void openCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) return;
        if (camThread == null) {
            camThread = new HandlerThread("cam");
            camThread.start();
            camHandler = new Handler(camThread.getLooper());
        }
        try {
            CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
            String id = null;
            CameraCharacteristics chars = null;
            for (String cid : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(cid);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                int want = front ? CameraCharacteristics.LENS_FACING_FRONT
                        : CameraCharacteristics.LENS_FACING_BACK;
                if (facing != null && facing == want) { id = cid; chars = c; break; }
            }
            if (id == null) { id = cm.getCameraIdList()[0]; chars = cm.getCameraCharacteristics(id); }
            Integer so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = so != null ? so : 90;
            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size jpeg = chooseSize(map.getOutputSizes(ImageFormat.JPEG), 3264);
            try {
                Range<Integer> rng = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
                Rational step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
                if (rng != null && step != null && step.floatValue() > 0) {
                    int twoEv = Math.round(2f / step.floatValue());
                    darkComp = Math.max(rng.getLower(), -twoEv);
                    brightComp = Math.min(rng.getUpper(), twoEv);
                }
            } catch (Exception ignored) {}
            previewSize = chooseSize(map.getOutputSizes(SurfaceTexture.class), 1920);
            imageReader = ImageReader.newInstance(jpeg.getWidth(), jpeg.getHeight(),
                    ImageFormat.JPEG, 10);
            imageReader.setOnImageAvailableListener(r -> {
                Image img = r.acquireLatestImage();
                if (img == null) return;
                ByteBuffer buf = img.getPlanes()[0].getBuffer();
                byte[] bytes = new byte[buf.remaining()];
                buf.get(bytes);
                img.close();
                if (capturing) {
                    synchronized (frameBytes) { frameBytes.add(bytes); }
                    ui.post(() -> status.setText("Frames: " + frameBytes.size() + "/" + expectedFrames
                            + " — haath steady rakho…"));
                    checkFramesComplete(false);
                    return;
                }
                Bitmap bmp = decodeRotated(bytes);
                sourceFront = front;
                if (bmp != null) ui.post(() -> showEdit(bmp));
            }, camHandler);
            cm.openCamera(id, new CameraDevice.StateCallback() {
                public void onOpened(CameraDevice d) { camera = d; startPreview(); }
                public void onDisconnected(CameraDevice d) { d.close(); camera = null; }
                public void onError(CameraDevice d, int e) {
                    d.close(); camera = null;
                    ui.post(() -> status.setText("Camera error " + e + " — Gallery se photo le sakte ho"));
                }
            }, camHandler);
        } catch (Exception e) {
            status.setText("Camera khula nahi: " + e.getMessage() + " — Gallery wala option use karo");
        }
    }

    /** Largest 4:3-ish size not wider than maxW (falls back to largest under cap). */
    private Size chooseSize(Size[] sizes, int maxW) {
        Size best = null;
        for (Size s : sizes) {
            if (s.getWidth() > maxW) continue;
            float ratio = s.getWidth() / (float) s.getHeight();
            if (Math.abs(ratio - 4f / 3f) > 0.08f) continue;
            if (best == null || s.getWidth() > best.getWidth()) best = s;
        }
        if (best == null) for (Size s : sizes)
            if (s.getWidth() <= maxW && (best == null || s.getWidth() > best.getWidth())) best = s;
        return best != null ? best : sizes[0];
    }

    private void startPreview() {
        try {
            SurfaceTexture tex = preview.getSurfaceTexture();
            tex.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface surface = new Surface(tex);
            previewSurface = surface;
            camera.createCaptureSession(Arrays.asList(surface, imageReader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            try {
                                CaptureRequest.Builder b = camera.createCaptureRequest(
                                        CameraDevice.TEMPLATE_PREVIEW);
                                b.addTarget(surface);
                                b.set(CaptureRequest.CONTROL_AF_MODE,
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                s.setRepeatingRequest(b.build(), null, camHandler);
                            } catch (CameraAccessException ignored) {}
                        }
                        public void onConfigureFailed(CameraCaptureSession s) {
                            ui.post(() -> status.setText("Camera preview fail — Gallery se photo lo"));
                        }
                    }, camHandler);
        } catch (Exception ignored) {}
    }

    private void refocus() {
        if (camera == null || session == null) return;
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(new Surface(preview.getSurfaceTexture()));
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            session.capture(b.build(), null, camHandler);
        } catch (Exception ignored) {}
    }

    private void shoot() {
        if (camera == null || session == null) {
            status.setText("Camera taiyaar nahi hai — ek pal ruko, ya Gallery se lo");
            return;
        }
        if (timerSec > 0) {
            final int[] left = {timerSec};
            Runnable tick = new Runnable() {
                public void run() {
                    if (left[0] <= 0) { status.setText("📸"); capture(); return; }
                    status.setText("Pose bana lo… " + left[0]);
                    left[0]--;
                    ui.postDelayed(this, 1000);
                }
            };
            tick.run();
        } else capture();
    }

    private void capture() {
        if (iphoneMode && !flashOn) { captureComputational(); return; }
        captureSingle();
    }

    private CaptureRequest.Builder stillBuilder() throws CameraAccessException {
        CaptureRequest.Builder b = camera.createCaptureRequest(
                CameraDevice.TEMPLATE_STILL_CAPTURE);
        b.addTarget(imageReader.getSurface());
        b.set(CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        b.set(CaptureRequest.JPEG_QUALITY, (byte) 97);
        b.set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation % 360);
        return b;
    }

    private void setPreviewComp(int comp) {
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(
                    CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(previewSurface);
            b.set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            b.set(CaptureRequest.CONTROL_AE_LOCK, false);
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, comp);
            session.setRepeatingRequest(b.build(), null, camHandler);
        } catch (Exception ignored) {}
    }

    /** 6 same-exposure burst frames, then -2EV and +2EV bracket frames. */
    private void captureComputational() {
        try {
            capturing = true;
            capturingFront = front;
            synchronized (frameBytes) { frameBytes.clear(); }
            // v2.1: selfie = 4 fast frames, NO delayed HDR bracket (the
            // bracket delay let the subject move = ghosting/blotches).
            final int burstCount = capturingFront ? 4 : 6;
            expectedFrames = capturingFront ? 4 : 8;
            status.setText(expectedFrames + " frames le raha hai — haath steady rakho! 📸");
            List<CaptureRequest> burst = new ArrayList<>();
            for (int i = 0; i < burstCount; i++) {
                CaptureRequest.Builder b = stillBuilder();
                b.set(CaptureRequest.CONTROL_AE_LOCK, true);
                burst.add(b.build());
            }
            // Safety: proceed with whatever arrived after 15s
            ui.postDelayed(() -> checkFramesComplete(true), 15000);
            session.captureBurst(burst, new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureSequenceCompleted(CameraCaptureSession s, int id, long f) {
                    if (capturingFront) {
                        // JPEGs can land a moment after the sequence ends
                        ui.postDelayed(() -> checkFramesComplete(false), 600);
                        ui.postDelayed(() -> checkFramesComplete(true), 4000);
                        return;
                    }
                    bracketStep(darkComp, () -> bracketStep(brightComp, () -> {
                        setPreviewComp(0);
                        checkFramesComplete(false);
                    }));
                }
                @Override
                public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r,
                        android.hardware.camera2.CaptureFailure fail) {
                    // keep going; timeout / partial frames still fuse
                }
            }, camHandler);
        } catch (Exception e) {
            capturing = false;
            status.setText("Burst nahi hua (" + e.getMessage() + ") — single photo le raha hai");
            captureSingle();
        }
    }

    private void bracketStep(int comp, Runnable next) {
        setPreviewComp(comp);
        // Give auto-exposure a moment to actually apply the compensation
        camHandler.postDelayed(() -> {
            try {
                CaptureRequest.Builder b = stillBuilder();
                b.set(CaptureRequest.CONTROL_AE_LOCK, false);
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, comp);
                session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                    @Override
                    public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r,
                            TotalCaptureResult res) { next.run(); }
                    @Override
                    public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r,
                            android.hardware.camera2.CaptureFailure fail) { next.run(); }
                }, camHandler);
            } catch (Exception e) { next.run(); }
        }, 450);
    }

    private void checkFramesComplete(boolean timeout) {
        if (!capturing) return;
        int n;
        synchronized (frameBytes) { n = frameBytes.size(); }
        if (n >= expectedFrames || (timeout && n >= 2)) {
            capturing = false;
            List<byte[]> frames;
            synchronized (frameBytes) { frames = new ArrayList<>(frameBytes); frameBytes.clear(); }
            ui.post(() -> processFrames(frames));
        } else if (timeout) {
            capturing = false;
            ui.post(() -> {
                status.setText("Frames nahi aaye — single photo try karo");
                if (n == 1) {
                    Bitmap bmp = decodeRotated(frameBytes.get(0));
                    frameBytes.clear();
                    if (bmp != null) showEdit(bmp);
                }
            });
        }
    }

    private void processFrames(List<byte[]> frames) {
        if (busy) return;
        busy = true;
        cameraScreen.setVisibility(View.GONE);
        editScroll.setVisibility(View.VISIBLE);
        progress.setVisibility(View.VISIBLE);
        progress.setProgress(0);
        stageText.setText("Computational photography shuru…");
        info.setText(frames.size() + " frames mile — merge ho rahe hain, kuch second lagenge");
        final float strength = 0.3f + strengthBar.getProgress() / 100f * 0.9f;
        new Thread(() -> {
            try {
                Enhancer.Progress prog = (pct, stage) -> ui.post(() -> {
                    progress.setProgress(pct);
                    stageText.setText(pct + "% — " + stage);
                });
                Computational.Result r = Computational.fuse(frames, prog, capturingFront);
                if (r == null) throw new Exception("frames decode nahi hue");
                ui.post(() -> {
                    original = r.reference;
                    compare.before = r.reference; compare.after = null; compare.invalidate();
                });
                sourceFront = capturingFront;
                final int resolved = GradeEngine.resolve(look, capturingFront);
                Bitmap out = hdMode
                        ? HdEngine.enhance(r.fused, r.scene, mode, strength, scale, true, prog, 62,
                                resolved, lookStrength())
                        : gradeBitmap(Computational.finish(r.fused, r.scene, mode, strength, 1, prog, 62),
                                resolved, prog);
                ui.post(() -> {
                    busy = false;
                    fusedBase = r.fused; fusedScene = r.scene; fusedReport = r.report;
                    enhanced = out; savedUri = null;
                    compare.after = out; compare.invalidate();
                    info.setText(r.report + "\n"
                            + String.format(Locale.US, "Single frame: %d × %d  →  Fused: %d × %d\n",
                                    r.reference.getWidth(), r.reference.getHeight(),
                                    out.getWidth(), out.getHeight())
                            + (hdMode ? "HD Mode lag gaya hai — ungli ghumakar before/after dekho, zoom karke detail check karo." : "Ungli ghumakar before/after dekho. Zyada pixels chahiye to Pixels 2x karke Enhance dabao."));
                });
            } catch (OutOfMemoryError e) {
                ui.post(() -> {
                    busy = false; progress.setVisibility(View.GONE);
                    stageText.setText("Memory kam pad gayi — Single mode me photo lo, ya apps band karke try karo.");
                });
            } catch (Exception e) {
                ui.post(() -> {
                    busy = false; progress.setVisibility(View.GONE);
                    stageText.setText("Fusion error: " + e.getMessage() + " — Single mode try karo");
                });
            }
        }).start();
    }

    private void showEngineering() {
        new AlertDialog.Builder(this)
                .setTitle("🔬 Engineering — asal research papers")
                .setMessage("Ye wahi techniques hain jo iPhone/Pixel use karte hain, tumhare phone par:\n\n"
                        + "1. BURST FUSION (Google HDR+, Hasinoff et al. 2016)\n"
                        + "6 frames align karke robust merge — noise takreeban aadha se kam, detail zyada. Hilti cheezein reject hoti hain.\n\n"
                        + "2. EXPOSURE FUSION (Mertens et al. 2007)\n"
                        + "Dark (-2EV) + bright (+2EV) frame — aasman bhi bachega, andhera hissa bhi dikhega.\n\n"
                        + "3. LOCAL TONE MAPPING (Durand & Dorsey 2002)\n"
                        + "Bilateral filter se shadows upar, highlights safe — iPhone wala balanced look.\n\n"
                        + "4. COLOR SCIENCE\n"
                        + "S-curve, warm tones, skin-safe vibrance, highlight rolloff.\n\n"
                        + "5. HD MODE (v3) — NON-LOCAL MEANS (Buades et al. 2005) + GUIDED FILTER (He et al. 2013)\n"
                        + "Har pixel apne jaise patches se average hota hai: grain khatm, edges safe. Color noise alag saaf, "
                        + "phir multi-scale detail halo-bina sharp, skin protected, Lanczos upscale.\n\n"
                        + "6. LOOKS / COLOR GRADING (v3.1)\n"
                        + "Wo 4K wallpaper wali teal-orange photo AI nahi hai — grading hai: 33^3 3D LUT, "
                        + "HSL me blue->teal, orange rich, deep S-curve, dark-channel dehaze (He et al. 2009), "
                        + "clarity, vignette. Skin ka hue lock hai taaki chehra orange/teal na ho. "
                        + "Selfie par Auto look khud Clean Portrait ho jata hai.\n\n"
                        + "Neural AI (ESRGAN) kyu nahi? Official TFLite ESRGAN 50x50 tile par ~0.6 sec leta hai — ek photo me "
                        + "hazaar se zyada tile, matlab minutes aur seams. Fake AI label lagane se accha hai jo sach me chale wahi dena.\n\n"
                        + "Sach baat: sensor aur lens tumhare phone ke hi hain — chhota sensor literally iPhone nahi ban sakta. "
                        + "Lekin noise, dynamic range aur color me ye single photo se bahut aage hai. "
                        + "Haath steady rakhoge to result sabse best aayega; hilti hui scene me fusion kam kaam karega.")
                .setPositiveButton("Samajh gaya", null)
                .show();
    }

    private void captureSingle() {
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(
                    CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(imageReader.getSurface());
            b.set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            b.set(CaptureRequest.JPEG_QUALITY, (byte) 97);
            int orientation = front
                    ? (sensorOrientation) % 360
                    : (sensorOrientation) % 360;
            b.set(CaptureRequest.JPEG_ORIENTATION, orientation);
            if (flashOn)
                b.set(CaptureRequest.CONTROL_AE_MODE,
                        CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
            session.capture(b.build(), null, camHandler);
        } catch (Exception e) {
            status.setText("Photo nahi hui: " + e.getMessage());
        }
    }

    private void closeCamera() {
        try { if (session != null) session.close(); } catch (Exception ignored) {}
        try { if (camera != null) camera.close(); } catch (Exception ignored) {}
        try { if (imageReader != null) imageReader.close(); } catch (Exception ignored) {}
        session = null; camera = null; imageReader = null;
    }

    @Override
    protected void onPause() { super.onPause(); closeCamera(); }

    @Override
    protected void onResume() {
        super.onResume();
        if (preview != null && preview.isAvailable() && camera == null
                && cameraScreen.getVisibility() == View.VISIBLE) openCamera();
    }

    // ---------------- Pose / grid / level overlay ----------------
    static class OverlayView extends View {
        static final String[] POSE_NAMES = {"band", "Standing", "Casual", "Closeup", "Group"};
        int pose = 1;
        boolean grid = true;
        float tilt = 0;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        OverlayView(Context c) { super(c); }

        @Override
        protected void onDraw(Canvas cv) {
            int w = getWidth(), h = getHeight();
            if (grid) {
                p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(1.5f);
                p.setColor(0x66FFFFFF);
                for (int i = 1; i < 3; i++) {
                    cv.drawLine(w * i / 3f, 0, w * i / 3f, h, p);
                    cv.drawLine(0, h * i / 3f, w, h * i / 3f, p);
                }
            }
            p.setColor(0xCC2DFF8F); p.setStrokeWidth(5f);
            if (pose == 1) person(cv, w * 0.5f, h * 0.08f, h * 0.86f, 0);
            else if (pose == 2) person(cv, w * 0.42f, h * 0.10f, h * 0.82f, 1);
            else if (pose == 3) {
                cv.drawOval(new RectF(w * 0.24f, h * 0.08f, w * 0.76f, h * 0.56f), p);
                Path sh = new Path();
                sh.moveTo(w * 0.08f, h); sh.quadTo(w * 0.5f, h * 0.58f, w * 0.92f, h);
                cv.drawPath(sh, p);
            } else if (pose == 4) {
                person(cv, w * 0.22f, h * 0.14f, h * 0.76f, 0);
                person(cv, w * 0.50f, h * 0.10f, h * 0.82f, 0);
                person(cv, w * 0.78f, h * 0.14f, h * 0.76f, 0);
            }
            // Level indicator
            p.setStrokeWidth(4f);
            p.setColor(Math.abs(tilt) < 2 ? 0xFF2DFF8F : 0xFFFFD740);
            float cx = w / 2f, cy = h - 50;
            float a = (float) Math.toRadians(tilt);
            cv.drawLine(cx - 90 * (float) Math.cos(a), cy + 90 * (float) Math.sin(a),
                    cx + 90 * (float) Math.cos(a), cy - 90 * (float) Math.sin(a), p);
            p.setStyle(Paint.Style.FILL);
            cv.drawCircle(cx, cy, 7, p);
        }

        private void person(Canvas cv, float cx, float top, float height, int casual) {
            float head = height * 0.09f;
            cv.drawCircle(cx, top + head, head, p);
            float neck = top + head * 2.1f, hip = top + height * 0.52f;
            float sh = height * 0.13f;
            Path b = new Path();
            b.moveTo(cx - sh, neck + height * 0.03f);
            b.lineTo(cx + sh, neck + height * 0.03f);
            b.lineTo(cx + sh * 0.72f, hip);
            b.lineTo(cx - sh * 0.72f, hip);
            b.close();
            cv.drawPath(b, p);
            // arms
            if (casual == 1) {
                cv.drawLine(cx - sh, neck + 10, cx - sh * 1.7f, hip - height * 0.05f, p);
                cv.drawLine(cx + sh, neck + 10, cx + sh * 1.2f, hip, p);
                cv.drawLine(cx + sh * 1.2f, hip, cx + sh * 0.5f, hip + height * 0.02f, p);
            } else {
                cv.drawLine(cx - sh, neck + 10, cx - sh * 1.35f, hip + height * 0.06f, p);
                cv.drawLine(cx + sh, neck + 10, cx + sh * 1.35f, hip + height * 0.06f, p);
            }
            // legs
            cv.drawLine(cx - sh * 0.5f, hip, cx - sh * (casual == 1 ? 0.9f : 0.65f), top + height, p);
            cv.drawLine(cx + sh * 0.5f, hip, cx + sh * 0.65f, top + height, p);
        }
    }

    // ---------------- Before / after slider ----------------
    static class CompareView extends View {
        Bitmap before, after;
        float split = 0.5f;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        CompareView(Context c) { super(c); }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (after != null) {
                split = Math.max(0.02f, Math.min(0.98f, e.getX() / getWidth()));
                invalidate();
            }
            return true;
        }

        private RectF fit(Bitmap b) {
            float s = Math.min(getWidth() / (float) b.getWidth(),
                    getHeight() / (float) b.getHeight());
            float w = b.getWidth() * s, h = b.getHeight() * s;
            return new RectF((getWidth() - w) / 2, (getHeight() - h) / 2,
                    (getWidth() + w) / 2, (getHeight() + h) / 2);
        }

        @Override
        protected void onDraw(Canvas cv) {
            cv.drawColor(0xFF05070F);
            if (before == null) return;
            p.setFilterBitmap(true);
            cv.drawBitmap(before, null, fit(before), p);
            if (after != null) {
                cv.save();
                cv.clipRect(getWidth() * split, 0, getWidth(), getHeight());
                cv.drawBitmap(after, null, fit(after), p);
                cv.restore();
                p.setColor(0xFF2DFF8F); p.setStrokeWidth(5);
                cv.drawLine(getWidth() * split, 0, getWidth() * split, getHeight(), p);
                p.setTextSize(38); p.setColor(0xFFFFFFFF);
                cv.drawText("PEHLE", 24, 54, p);
                cv.drawText("BAAD ME", getWidth() - 200, 54, p);
            }
        }
    }
}
