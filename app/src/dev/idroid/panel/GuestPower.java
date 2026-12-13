// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Host power requests run on the worker; the UI observes the per-device power state. */
final class GuestPower {
    static String key(Context c) {
        return key(Device.current(c));
    }

    private static String key(Device device) {
        // Keep existing phone and watch preferences when switching systems.
        return device == Device.PHONE ? "guest-power" : device.name().toLowerCase(java.util.Locale.ROOT) + "-power";
    }
    static final int ON = 0, STOPPING = 1, OFF = 2, STOP_FAILED = 3;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static boolean stopping;  // main thread

    static int state(Context c) { return PanelSettings.prefs(c).getInt(key(c), ON); }

    interface BootListener { void finished(Kernel.State state, boolean first); }
    static void boot(Context c, BootListener listener) {
        worker.execute(() -> {
            if (state(c) != ON) return;
            boolean first = Setup.firstBoot(c);
            Kernel.State result = Kernel.boot(c);
            main.post(() -> listener.finished(result, first));
        });
    }

    // Persist the request before stopping: even if Android kills the Activity or app
    // during shutdown, reopening it finishes that request instead of booting the guest.
    static synchronized void stop(Context c) {
        if (stopping) return;
        stopping = true;
        SharedPreferences prefs = PanelSettings.prefs(c);
        String key = key(c);
        prefs.edit().putInt(key, STOPPING).apply();
        worker.execute(() -> {
            boolean stopped = Kernel.shutdown();
            main.post(() -> {
                stopping = false;
                prefs.edit().putInt(key, stopped ? OFF : STOP_FAILED).apply();
            });
        });
    }

    static synchronized void start(Context c) {
        if (state(c) == OFF) PanelSettings.prefs(c).edit().putInt(key(c), ON).apply();
    }

    /** Entry from the kernel watcher, serialized with boot and device switches. */
    static synchronized boolean guestEnded(Context c, Device device, boolean restart, boolean stopped) {
        SharedPreferences prefs = PanelSettings.prefs(c);
        String key = key(device);
        if (prefs.getInt(key, ON) != ON) return false;  // let an explicit host power request win
        if (!stopped || !restart) prefs.edit().putInt(key, stopped ? OFF : STOP_FAILED).apply();
        return stopped;
    }

    private GuestPower() { }
}
