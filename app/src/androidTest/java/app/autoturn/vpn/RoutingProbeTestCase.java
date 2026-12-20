package app.autoturn.vpn;

import android.os.ParcelFileDescriptor;
import android.test.InstrumentationTestCase;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Runs the independent traffic probe under the instrumentation APK's own UID. */
abstract class RoutingProbeTestCase extends InstrumentationTestCase {
    // Some SystemUI versions expose click-tile but do not deliver it to the service.
    // Opt in to pressing the visible tile instead. Keep all original state assertions.
    final void clickVpnTile() throws Exception {
        android.os.Bundle args = ((android.test.InstrumentationTestRunner)getInstrumentation()).getArguments();
        if (!"true".equals(args.getString("visibleTile"))) {
            shell("cmd statusbar click-tile app.autoturn.vpn/.VpnTileService");
            return;
        }
        long deadline = android.os.SystemClock.elapsedRealtime() + 3000;
        do {
            var root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if (root != null) for (var item : root.findAccessibilityNodeInfosByText("AutoTurn")) {
                if (!item.isVisibleToUser() || !"com.android.systemui".contentEquals(item.getPackageName())) continue;
                String label = (item.getText() + " " + item.getContentDescription()).replaceAll("\\s+", " ");
                if (label.contains("AutoTurn Test") || !label.matches(".*AutoTurn (VPN|AmneziaWG|Hysteria 2|VLESS|qWDTT).*")) continue;
                var button = item;
                for (int i = 0; i < 3 && button != null; i++, button = button.getParent()) {
                    if (button.isClickable() && button.performAction(
                            android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) return;
                }
            }
            Thread.sleep(100);
        } while (android.os.SystemClock.elapsedRealtime() < deadline);
        fail("No visible AutoTurn tile in Android Quick Settings");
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
