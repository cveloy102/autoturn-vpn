package app.autoturn.vpn;

import android.os.ParcelFileDescriptor;
import android.test.InstrumentationTestCase;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Runs the independent traffic probe under the instrumentation APK's own UID. */
abstract class RoutingProbeTestCase extends InstrumentationTestCase {
    private long lastVisibleClick;

    final void reopenQuickSettings() throws Exception {
        shell("cmd statusbar collapse");
        Thread.sleep(650);
        shell("cmd statusbar expand-settings");
        Thread.sleep(750);
    }

    // Some SystemUI versions expose click-tile but do not deliver it to the service.
    // Opt in to pressing the visible tile instead. Keep all original state assertions.
    final void clickVpnTile() throws Exception {
        android.os.Bundle args = ((android.test.InstrumentationTestRunner)getInstrumentation()).getArguments();
        if (!"true".equals(args.getString("visibleTile"))) {
            shell("cmd statusbar click-tile app.autoturn.vpn/.VpnTileService");
            return;
        }
        // HyperOS acknowledges ACTION_CLICK even when it coalesces close presses.
        // Space out physical UI actions and verify the actual command, never replay a click.
        long remaining = lastVisibleClick + 350 - android.os.SystemClock.elapsedRealtime();
        if (remaining > 0) Thread.sleep(remaining);
        var context = getInstrumentation().getTargetContext();
        String old = new SecureStore(context).manualMode;
        String expected = VpnTileService.nextManualMode(old, StatusStore.state(context));
        long deadline = android.os.SystemClock.elapsedRealtime() + 5000;
        boolean reopened = false;
        do {
            var root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if (root != null) for (var item : root.findAccessibilityNodeInfosByText("AutoTurn")) {
                if (!item.isVisibleToUser() || !"com.android.systemui".contentEquals(item.getPackageName())) continue;
                String label = (item.getText() + " " + item.getContentDescription()).replaceAll("\\s+", " ");
                if (label.contains("AutoTurn Test") || !label.matches(".*AutoTurn (VPN|AmneziaWG|Hysteria 2|VLESS|qWDTT).*")) continue;
                var button = item;
                for (int i = 0; i < 3 && button != null; i++, button = button.getParent()) {
                    if (button.isClickable() && button.performAction(
                            android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
                        lastVisibleClick = android.os.SystemClock.elapsedRealtime();
                        while (android.os.SystemClock.elapsedRealtime() < lastVisibleClick + 2000) {
                            if (expected.equals(new SecureStore(context).manualMode)) return;
                            Thread.sleep(30);
                        }
                        fail("SystemUI accepted a click but the saved mode did not switch from " + old);
                    }
                }
            }
            if (!reopened && android.os.SystemClock.elapsedRealtime() > deadline - 3500) {
                reopenQuickSettings();
                reopened = true;
            }
            Thread.sleep(100);
        } while (android.os.SystemClock.elapsedRealtime() < deadline);
        fail("No visible AutoTurn tile in Android Quick Settings");
    }

    // Exercise the same command path as VpnTileService.onClick without SystemUI filtering.
    final void rapidToggleCommands(int count, int delayMs) throws Exception {
        var context = getInstrumentation().getTargetContext();
        assertEquals(SecureStore.MANUAL_OFF, new SecureStore(context).manualMode);
        for (int i = 0; i < count; i++) {
            var task = new java.util.concurrent.FutureTask<>(() -> VpnTileService.applyToggle(context));
            getInstrumentation().runOnMainSync(task);
            String expected = i % 2 == 0 ? SecureStore.MANUAL_ON : SecureStore.MANUAL_OFF;
            assertEquals("Command " + (i + 1), expected, task.get());
            assertEquals("Saved command " + (i + 1), expected, new SecureStore(context).manualMode);
            Thread.sleep(delayMs);
        }
    }

    final String probePackage() {
        return getInstrumentation().getContext().getPackageName();
    }

    final String shell(String command) throws Exception {
        ParcelFileDescriptor fd = getInstrumentation().getUiAutomation().executeShellCommand(command);
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
            return new String(TestIo.bytes(in), StandardCharsets.UTF_8);
        }
    }
}
