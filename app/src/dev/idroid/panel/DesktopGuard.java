// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;

import java.util.Arrays;
import java.util.List;

/**
 * The desktop guard, the part that keeps iDroid in front: an accessibility service watches which
 * window comes forward, and any window that is not iDroid's own is sent back by bringing the
 * panel forward again. The system's launcher, its recent tasks and its status bar shade cannot
 * stay on screen while iDroid is the home app and the guard is chosen in the settings.
 *
 * Only the system's own pages that hand out a grant are left alone, because the guard needs two
 * of them and bouncing those would make them impossible to use.
 */
public final class DesktopGuard extends AccessibilityService {
    /** The pages that must be allowed on screen while the guard is on. */
    private static final List<String> GRANT_PAGES = Arrays.asList(
            "com.android.settings", "com.android.permissioncontroller",
            "com.google.android.permissioncontroller", "com.android.packageinstaller",
            "com.google.android.packageinstaller");

    private static final long RETURN_GAP_MS = 400;
    private long returned;

    @Override protected void onServiceConnected() {
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        getSharedPreferences("guard", MODE_PRIVATE).edit()
                .putLong("events", getSharedPreferences("guard", MODE_PRIVATE).getLong("events", 0) + 1)
                .putString("last", String.valueOf(event.getPackageName()))
                .apply();  // DBG
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        if (!Guard.active(this)) return;
        CharSequence name = event.getPackageName();
        if (name == null) return;
        String pkg = name.toString();
        if (pkg.equals(getPackageName())) {
            GuardOverlay.mask(this, false);
            return;
        }
        if (GRANT_PAGES.contains(pkg)) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - returned < RETURN_GAP_MS) return;
        returned = now;
        // The mask goes up first: it keeps the foreign window from being touched, and it gives
        // this app a window on screen so the start below is not refused as a background start.
        GuardOverlay.mask(this, true);
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    @Override public void onInterrupt() {
    }
}
