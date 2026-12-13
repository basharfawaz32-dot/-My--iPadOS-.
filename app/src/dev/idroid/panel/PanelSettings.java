// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.IOException;

final class PanelSettings {
    static final String SOUND = "sound", KEEP_ON = "keep-on", BACK_HOME = "back-home";

    static final String SHOW_BUTTON = "show-floating-navigation";
    private static final String UPSTREAM_SHOW_BUTTON = "quick-actions-button";

    static boolean showButton(SharedPreferences prefs) {
        if (prefs.contains(SHOW_BUTTON)) return prefs.getBoolean(SHOW_BUTTON, true);
        return prefs.getBoolean(UPSTREAM_SHOW_BUTTON, true);
    }

    static boolean isButtonVisibility(String key) {
        return SHOW_BUTTON.equals(key) || UPSTREAM_SHOW_BUTTON.equals(key);
    }

    static boolean buttonOnRight(SharedPreferences prefs) {
        if (prefs.contains("button-x")) return prefs.getFloat("button-x", 1f) >= .5f;
        if (prefs.contains("button-right")) return prefs.getBoolean("button-right", true);
        return prefs.getBoolean("quick-actions-right", true);
    }

    static float buttonHeight(SharedPreferences prefs) {
        if (prefs.contains("button-height")) return prefs.getFloat("button-height", .55f);
        return prefs.getFloat("quick-actions-height", .55f);
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    private static String renderKey(File home) { return "render-mode-" + home.getName(); }
    private static File cpuMarker(File home) { return new File(home, "no-gpu"); }

    static synchronized RenderMode renderMode(Context c, File home) {
        RenderMode saved = RenderMode.parse(prefs(c).getString(renderKey(home), null));
        return RenderMode.effective(saved, cpuMarker(home).exists());
    }

    static synchronized void setRenderMode(Context c, File home, RenderMode mode) throws IOException {
        // Keep the command-line override and the UI in agreement. Don't save a GPU choice
        // until its existing no-gpu marker can actually be removed.
        File marker = cpuMarker(home);
        boolean previousMarker = marker.exists();
        SharedPreferences prefs = prefs(c);
        String key = renderKey(home), previous = prefs.getString(key, null);
        boolean cpu = mode == RenderMode.CPU;
        if (previousMarker != cpu) setCpuMarker(marker, cpu);
        if (!prefs.edit().putString(key, mode.name()).commit()) {
            // A failed commit can still have changed SharedPreferences' in-memory value.
            prefs.edit().putString(key, previous).apply();
            if (previousMarker != cpu) setCpuMarker(marker, previousMarker);
            throw new IOException("cannot save renderer preference");
        }
    }

    private static void setCpuMarker(File marker, boolean enabled) throws IOException {
        if (enabled) marker.createNewFile();
        else if (!marker.delete() && marker.exists()) throw new IOException("cannot remove " + marker);
    }

    private PanelSettings() { }
}
