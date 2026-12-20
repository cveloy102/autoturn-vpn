package app.autoturn.vpn;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ImageDecoder;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia;
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageProxy;
import androidx.camera.view.CameraController;
import androidx.camera.view.LifecycleCameraController;
import androidx.camera.view.PreviewView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class QrScannerActivity extends ComponentActivity {
    static final String RESULT_TEXT = "qr";
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final QrDecoder decoder = new QrDecoder();
    private final ActivityResultLauncher<String> permission = registerForActivityResult(
            new RequestPermission(), granted -> updateCamera());
    private final ActivityResultLauncher<PickVisualMediaRequest> picker =
            registerForActivityResult(new PickVisualMedia(), this::selected);
    private LifecycleCameraController camera;
    private PreviewView preview;
    private TextView status;
    private Button gallery, retry;
    private boolean resumed, picking, reading;
    private int session;

    @Override public void onCreate(Bundle state) {
        String theme = getIntent().getStringExtra("theme");
        ThemePalette.applyActivityTheme(this, theme);
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        ThemePalette palette = ThemePalette.of(theme, getResources().getConfiguration());
        palette.applySystemBars(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(palette.bg);
        int margin = TerminalUi.dp(this, 20);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(margin + bars.left, margin + bars.top, margin + bars.right, margin + bars.bottom);
            return insets;
        });
        TerminalUi.title(root, palette, "Сканировать QR-код", 26);
        TerminalUi.space(root, 16);
        FrameLayout finder = new FrameLayout(this);
        finder.setBackground(TerminalUi.surface(this, palette.card, palette.border));
        finder.setClipToOutline(true);
        preview = new PreviewView(this);
        preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        finder.addView(preview);
        finder.addView(new View(this) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas canvas) {
                float side = Math.min(getWidth(), getHeight()) * .8f;
                paint.setColor(palette.accent);
                paint.setStrokeWidth(TerminalUi.dp(getContext(), 4));
                paint.setStrokeCap(Paint.Cap.ROUND);
                canvas.translate(getWidth() / 2f, getHeight() / 2f);
                for (int i = 0; i < 4; i++) {
                    float edge = -side / 2;
                    canvas.drawLine(edge, edge, edge + side / 8, edge, paint);
                    canvas.drawLine(edge, edge, edge, edge + side / 8, paint);
                    canvas.rotate(90);
                }
            }
        });
        retry = TerminalUi.button(this, palette, "Включить камеру", false, v -> requestCamera());
        retry.setVisibility(View.GONE);
        finder.addView(retry, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        root.addView(finder, new LinearLayout.LayoutParams(-1, 0, 1));
        TerminalUi.space(root, 12);
        status = TerminalUi.text(this, "", 13, palette.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setGravity(Gravity.CENTER);
        status.setMinLines(2);
        root.addView(status);
        TerminalUi.space(root, 12);
        gallery = TerminalUi.button(this, palette, "Выбрать из галереи", true, v -> pickImage());
        root.addView(gallery);
        TerminalUi.space(root, 10);
        root.addView(TerminalUi.button(this, palette, "Отмена", false, v -> finish()));
        setContentView(root);

        picking = state != null && state.getBoolean("picking");
        if (state == null && !allowed() && hasCamera() && !getPreferences(MODE_PRIVATE).getBoolean("asked", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("asked", true).apply();
            permission.launch(Manifest.permission.CAMERA);
        }
    }

    private boolean allowed() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasCamera() {
        return getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY);
    }

    private void requestCamera() {
        if (allowed()) updateCamera();
        else if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA))
            permission.launch(Manifest.permission.CAMERA);
        else startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())));
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("picking", picking);
        super.onSaveInstanceState(out);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        updateCamera();
    }

    @Override protected void onPause() {
        resumed = false;
        stopCamera();
        super.onPause();
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }

    private void stopCamera() {
        session++;
        if (camera != null) {
            camera.clearImageAnalysisAnalyzer();
            camera.unbind();
            preview.setController(null);
            camera = null;
        }
    }

    private void updateCamera() {
        if (!resumed || picking || reading || isFinishing() || camera != null) return;
        if (!hasCamera() || !allowed()) {
            retry.setVisibility(hasCamera() ? View.VISIBLE : View.GONE);
            status.setText(hasCamera() ? "Разрешите доступ к камере или выберите изображение." :
                    "Выберите изображение с QR-кодом.");
            return;
        }
        retry.setVisibility(View.GONE);
        status.setText("Наведите камеру на QR-код профиля");
        int token = ++session;
        try {
            camera = new LifecycleCameraController(this);
            camera.setEnabledUseCases(CameraController.IMAGE_ANALYSIS);
            if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA))
                camera.setCameraSelector(CameraSelector.DEFAULT_FRONT_CAMERA);
            camera.setImageAnalysisAnalyzer(worker, frame -> analyze(frame, token));
            preview.setController(camera);
            camera.bindToLifecycle(this);
            var ready = camera.getInitializationFuture();
            ready.addListener(() -> {
                if (token != session) return;
                try { ready.get(); }
                catch (Exception e) { unavailable(); }
            }, getMainExecutor());
        } catch (RuntimeException e) { unavailable(); }
    }

    private void unavailable() {
        stopCamera();
        status.setText("Камера недоступна. Попробуйте снова или выберите изображение.");
        retry.setVisibility(View.VISIBLE);
    }

    private void analyze(ImageProxy frame, int token) {
        try {
            ImageProxy.PlaneProxy y = frame.getPlanes()[0];
            String result = decoder.frame(y.getBuffer().duplicate(), frame.getWidth(), frame.getHeight(),
                    y.getRowStride(), y.getPixelStride());
            if (result != null) runOnUiThread(() -> {
                if (session == token) complete(result);
            });
        } finally { frame.close(); }
    }

    private void pickImage() {
        picking = true;
        stopCamera();
        try {
            picker.launch(new PickVisualMediaRequest.Builder().setMediaType(PickVisualMedia.ImageOnly.INSTANCE).build());
        } catch (android.content.ActivityNotFoundException e) {
            picking = false;
            updateCamera();
            status.setText("Не удалось открыть галерею.");
        }
    }

    private void selected(Uri uri) {
        picking = false;
        if (uri == null) {
            updateCamera();
            return;
        }
        reading = true;
        gallery.setEnabled(false);
        retry.setVisibility(View.GONE);
        status.setText("Распознаём QR-код…");
        worker.execute(() -> {
            String result = readImage(uri);
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                reading = false;
                if (result != null) complete(result);
                else {
                    gallery.setEnabled(true);
                    updateCamera();
                    status.setText("QR-код не найден. Выберите более чёткое изображение.");
                }
            });
        });
    }

    private String readImage(Uri uri) {
        try {
            ImageDecoder.Source source = ImageDecoder.createSource(getContentResolver(), uri);
            Bitmap bitmap = ImageDecoder.decodeBitmap(source, (d, info, src) -> {
                d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                int max = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                if (max > 2048) d.setTargetSampleSize((int) Math.ceil(max / 2048.0));
            });
            int w = bitmap.getWidth(), h = bitmap.getHeight();
            int[] pixels = new int[w * h];
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
            bitmap.recycle();
            return decoder.image(pixels, w, h);
        } catch (Exception e) { return null; }
    }

    private void complete(String result) {
        if (isFinishing() || isDestroyed()) return;
        stopCamera();
        setResult(RESULT_OK, new Intent().putExtra(RESULT_TEXT, result));
        finish();
    }
}
