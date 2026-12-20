package app.autoturn.vpn;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.test.InstrumentationTestCase;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import androidx.camera.view.PreviewView;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;

/** The regular package requires the opt-in device runner with a verified settings backup. */
public final class QrScannerTest extends InstrumentationTestCase {
    private static final String LINK = "vless://00000000-0000-4000-8000-000000000001@vpn.example:443?security=reality&type=tcp#Demo";
    private Context context;
    private Instrumentation runner;

    @Override protected void setUp() throws Exception {
        super.setUp();
        runner = getInstrumentation();
        context = runner.getTargetContext();
    }

    private boolean enabled() throws Exception {
        if (context.getPackageName().endsWith(".test")) return true;
        var args = ((android.test.InstrumentationTestRunner) runner).getArguments();
        if (!"true".equals(args.getString("qrAudit"))) {
            android.os.Bundle status = new android.os.Bundle();
            status.putString("stream", "SKIP: QR requires qrAudit and camera permission");
            runner.sendStatus(0, status);
            return false;
        }
        File saved = new File(args.getString("baselinePath"));
        assertTrue("Use the device runner with an up-to-date backup", java.util.Arrays.equals(
                java.nio.file.Files.readAllBytes(saved.toPath()),
                java.nio.file.Files.readAllBytes(new File(context.getFilesDir(), "settings.enc").toPath())));
        return true;
    }

    private <T extends View> T find(View root, Class<T> type, String label) {
        if (type.isInstance(root) && (label == null || label.contentEquals(((Button)root).getText())))
            return type.cast(root);
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            T found = find(group.getChildAt(i), type, label);
            if (found != null) return found;
        }
        return null;
    }

    private void click(Activity screen, String label) {
        Button button = find(screen.getWindow().getDecorView(), Button.class, label);
        assertNotNull(label, button);
        runner.runOnMainSync(button::performClick);
        runner.waitForIdleSync();
    }

    public void testCameraPreview() throws Exception {
        if (!enabled()) return;
        Activity scanner = runner.startActivitySync(new Intent(context, QrScannerActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            PreviewView preview = find(scanner.getWindow().getDecorView(), PreviewView.class, null);
            assertNotNull(preview);
            for (int i = 0; i < 80; i++) {
                if (preview.getPreviewStreamState().getValue() == PreviewView.StreamState.STREAMING) return;
                Thread.sleep(100);
            }
            fail("Camera did not stream");
        } finally { runner.runOnMainSync(scanner::finish); }
    }

    public void testScreenshotImport() throws Exception {
        if (!enabled()) return;
        SecureStore original = new SecureStore(context);
        int before = original.profiles.size();
        for (Profile p : original.profiles) assertFalse("Demo already present", LINK.equals(p.config));
        File png = File.createTempFile("qr-fixture", ".png", context.getCacheDir());
        Bitmap bitmap = Bitmap.createBitmap(1440, 3200, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(0xffffffff);
        BitMatrix code = new QRCodeWriter().encode(LINK, BarcodeFormat.QR_CODE, 900, 900);
        for (int y = 0; y < 900; y++) for (int x = 0; x < 900; x++)
            if (code.get(x, y)) bitmap.setPixel(x + 270, y + 1000, 0xff000000);
        try (FileOutputStream stream = new FileOutputStream(png)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream);
        }
        bitmap.recycle();
        Instrumentation.ActivityMonitor image = new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                if (intent.getComponent() == null && intent.getAction() != null &&
                        (intent.getAction().contains("PICK_IMAGES") || Intent.ACTION_OPEN_DOCUMENT.equals(intent.getAction())))
                    return new Instrumentation.ActivityResult(Activity.RESULT_OK, new Intent().setData(Uri.fromFile(png)));
                return null;
            }
        };
        Instrumentation.ActivityMonitor scan = runner.addMonitor(QrScannerActivity.class.getName(), null, false);
        runner.addMonitor(image);
        MainActivity main = null;
        try {
            SecureStore off = new SecureStore(context);
            off.automation = false;
            off.protectedMode = false;
            off.manualMode = SecureStore.MANUAL_AUTO;
            off.save();
            main = (MainActivity) runner.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            MainActivity screen = main;
            var notes = MainActivity.class.getDeclaredField("releaseNotesDialog");
            notes.setAccessible(true);
            android.app.AlertDialog dialog = (android.app.AlertDialog) notes.get(main);
            if (dialog != null) runner.runOnMainSync(dialog::dismiss);
            Method navigate = MainActivity.class.getDeclaredMethod("navigateTo", int.class);
            navigate.setAccessible(true);
            runner.runOnMainSync(() -> {
                try { navigate.invoke(screen, 1); }
                catch (Exception e) { throw new RuntimeException(e); }
            });
            click(main, "Сканировать QR-код");
            Activity scanner = scan.waitForActivityWithTimeout(5000);
            assertNotNull(scanner);
            click(scanner, "Выбрать из галереи");
            for (int i = 0; i < 60 && new SecureStore(context).profiles.size() == before; i++) Thread.sleep(100);
            SecureStore saved = new SecureStore(context);
            assertEquals(before + 1, saved.profiles.size());
            assertEquals(LINK, saved.profiles.get(before).config);
            assertEquals("Demo", saved.profiles.get(before).name);
            if (before > 0) assertEquals(original.primaryId, saved.primaryId);
            else assertEquals(LINK, saved.primaryProfile().config);
        } finally {
            runner.removeMonitor(scan);
            runner.removeMonitor(image);
            if (main != null) runner.runOnMainSync(main::finish);
            png.delete();
            SecureStore saved = new SecureStore(context);
            saved.profiles.removeIf(p -> LINK.equals(p.config));
            saved.activeId = original.activeId;
            saved.primaryId = original.primaryId;
            saved.protectedMode = original.protectedMode;
            saved.manualMode = original.manualMode;
            saved.automation = original.automation;
            saved.save();
        }
    }
}
