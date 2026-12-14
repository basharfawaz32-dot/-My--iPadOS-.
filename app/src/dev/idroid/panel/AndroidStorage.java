// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;

import java.io.File;
import java.util.Collections;
import java.util.List;

/**
 * Opt-in access to Android shared storage (/storage/emulated/0) from inside iOS (Files /
 * reading apps) and macOS (Finder), powered by ikernel host bind mounts (--mount-ro / --mount).
 */
final class AndroidStorage {
    private static final String TAG = "iDroid";
    private static final String PREF_MODE = "android_storage_mode";

    private AndroidStorage() { }

    static boolean supported(Device d) {
        return d != null && (d.ios() || d == Device.MAC);
    }

    static AndroidMount.Mode mode(Context c) {
        String raw = c.getSharedPreferences("panel", Context.MODE_PRIVATE).getString(PREF_MODE, "off");
        return AndroidMount.Mode.fromPref(raw);
    }

    static void setMode(Context c, AndroidMount.Mode m) {
        AndroidMount.Mode next = m == null ? AndroidMount.Mode.OFF : m;
        c.getSharedPreferences("panel", Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_MODE, next.prefValue)
                .apply();
    }

    static boolean hasPermission(Context c) {
        return hasPermission(c, mode(c));
    }

    static boolean hasPermission(Context c, AndroidMount.Mode m) {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        boolean canRead = c.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
        if (m == AndroidMount.Mode.READ_WRITE) {
            return canRead && c.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return canRead;
    }

    static void requestPermission(Activity activity, AndroidMount.Mode m, int requestCode) {
        if (Build.VERSION.SDK_INT >= 30) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + activity.getPackageName()));
            try {
                activity.startActivity(intent);
            } catch (ActivityNotFoundException e) {
                try {
                    activity.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (ActivityNotFoundException ignored) {
                    Log.w(TAG, "no activity for all-files access permission");
                }
            }
            return;
        }
        String[] perms = m == AndroidMount.Mode.READ_WRITE
                ? new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}
                : new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
        activity.requestPermissions(perms, requestCode);
    }

    @SuppressWarnings("deprecation")
    static File storageDir() {
        String state = Environment.getExternalStorageState();
        if (!Environment.MEDIA_MOUNTED.equals(state) && !Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)) {
            return null;
        }
        return Environment.getExternalStorageDirectory();
    }

    static boolean isFilesAppReady(Context c, Device device) {
        if (!supported(device)) return false;
        File root = new File(device.home(c), "root");
        AndroidMount.Target target = AndroidMount.resolveTarget(root, device.ios(), device == Device.MAC);
        return target != null && target.inFilesApp;
    }

    static List<String> kernelArgs(Context c, File root, Device device, List<String> extraArgs) {
        if (!supported(device)) return Collections.emptyList();
        AndroidMount.Mode m = mode(c);
        boolean ios = device.ios();
        boolean mac = device == Device.MAC;
        if (m == AndroidMount.Mode.OFF || !hasPermission(c, m)) {
            return AndroidMount.prepareKernelArgs(root, null, ios, mac, AndroidMount.Mode.OFF, extraArgs);
        }
        File host = storageDir();
        List<String> args = AndroidMount.prepareKernelArgs(root, host, ios, mac, m, extraArgs);
        if (!args.isEmpty()) Log.i(TAG, "Android storage mount: " + args.get(0) + " " + args.get(1));
        return args;
    }
}
