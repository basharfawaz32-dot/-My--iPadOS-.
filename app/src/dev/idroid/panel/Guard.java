// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.text.TextUtils;

/**
 * The settings of the desktop guard: the choice the settings page makes, kept across boots,
 * and the two system grants it needs looked up (drawn over other apps, and the guard service
 * bound as an accessibility service). What the guard does with them is in DesktopGuard and
 * GuardOverlay.
 */
final class Guard {
    private static final String PREFS = "guard", ENABLED = "enabled", PAUSED = "paused";

    private Guard() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) {
        return prefs(c).getBoolean(ENABLED, false);
    }

    /**
     * Whether the guard should act: what the settings switch says, unless the panel was left on
     * purpose. A leave pauses the guard so the Android desktop it hands the screen back to stays
     * reachable; opening the panel again asks for it again.
     */
    static boolean active(Context c) {
        return enabled(c) && !paused(c);
    }

    private static boolean paused(Context c) {
        return prefs(c).getBoolean(PAUSED, false);
    }

    /** Pauses or resumes the guard without touching the switch in the settings. */
    static void setPaused(Context c, boolean paused) {
        prefs(c).edit().putBoolean(PAUSED, paused).apply();
    }

    /** Stores the choice and starts or stops what it needs; the grants are asked for by the settings. */
    static void set(Context c, boolean on) {
        prefs(c).edit().putBoolean(ENABLED, on).apply();
        if (on) {
            HomeRole.offer(c, true);
            GuardOverlay.start(c);
        }
        else GuardOverlay.stop(c);
    }

    /** Whether the guard's accessibility service is one of the system's enabled ones. */
    static boolean bound(Context c) {
        String list = Settings.Secure.getString(c.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        ComponentName me = new ComponentName(c, DesktopGuard.class);
        if (list == null) return false;
        for (String part : TextUtils.split(list, ":"))
            if (ComponentName.unflattenFromString(part) != null
                    && me.equals(ComponentName.unflattenFromString(part))) return true;
        return false;
    }

    static Intent accessibilityPage() {
        return new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    static Intent overlayPage(Context c) {
        return new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:" + c.getPackageName()))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    static boolean mayDrawOver(Context c) {
        return Settings.canDrawOverlays(c);
    }
}
