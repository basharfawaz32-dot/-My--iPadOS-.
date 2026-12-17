// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * Settings that suit a known tablet, put in place once. They are only the starting point:
 * nothing is written if a person has already chosen any of the three settings, and
 * Settings changes them afterwards as for any device.
 *
 * <p>Honor tablets (the MagicPad 2): Turnip's driver without UBWC compression and 60 Hz,
 * which tested smoother and cooler there than 120 Hz with compression.
 */
final class DeviceProfile {
    private static final String APPLIED = "device_profile";
    private static final String[] KEYS = {"gpu_driver_mode", "turnip_mode", "refresh_mode"};

    private DeviceProfile() { }

    /** Before the first boot of the guest on this install; harmless to call every time. */
    static void applyOnce(Context c) {
        SharedPreferences prefs = c.getSharedPreferences("panel", Context.MODE_PRIVATE);
        if (prefs.contains(APPLIED)) return;
        SharedPreferences.Editor edit = prefs.edit().putString(APPLIED, profile());
        if (isHonor() && Device.current(c) == Device.PAD && !chosen(prefs)) {
            edit.putString("gpu_driver_mode", "TURNIP");  // Gpu.DriverMode
            edit.putString("turnip_mode", "SAFE");        // Gpu.TurnipMode: no UBWC
            edit.putString("refresh_mode", "HZ60");       // Gpu.RefreshMode
        }
        edit.apply();
    }

    private static boolean chosen(SharedPreferences prefs) {
        for (String key : KEYS) if (prefs.contains(key)) return true;
        return false;
    }

    private static boolean isHonor() {
        return "HONOR".equalsIgnoreCase(Build.MANUFACTURER) || "HONOR".equalsIgnoreCase(Build.BRAND);
    }

    private static String profile() {
        return isHonor() ? "honor" : "none";
    }
}
