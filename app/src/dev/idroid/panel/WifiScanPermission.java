// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

/** Only show this from an explicit tap on the Wi-Fi scan permission action. */
public final class WifiScanPermission {
    private WifiScanPermission() {}
    public static final int REQUEST = 875;

    public static void show(Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            new AlertDialog.Builder(activity).setTitle("在 iOS 中显示附近的 Wi-Fi")
                    .setMessage("Android 需要精确位置权限才能读取当前 Wi-Fi 名称和附近网络。iDroid 会按需刷新扫描结果，在应用私有目录短期缓存，供 iOS 读取。")
                    .setNegativeButton("取消", null)
                    .setNeutralButton("应用设置", (d, w) -> open(activity, new Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", activity.getPackageName(), null))))
                    .setPositiveButton("申请权限", (d, w) -> activity.requestPermissions(new String[]{
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                            Manifest.permission.ACCESS_FINE_LOCATION}, REQUEST))
                    .show();
            return;
        }
        LocationManager manager = activity.getSystemService(LocationManager.class);
        if (Build.VERSION.SDK_INT >= 28 && manager != null && !manager.isLocationEnabled()) {
            new AlertDialog.Builder(activity).setTitle("系统定位已关闭")
                    .setMessage("需要开启 Android 定位服务才能读取附近的 Wi-Fi。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("定位设置", (d, w) -> open(activity, new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)))
                    .show();
            return;
        }
        Toast.makeText(activity, "已授权读取附近的 Wi-Fi", Toast.LENGTH_SHORT).show();
    }

    static void result(Activity activity) {
        if (activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED) show(activity);
        else Toast.makeText(activity, "未获得精确位置权限，无法读取附近网络", Toast.LENGTH_LONG).show();
    }

    private static void open(Activity activity, Intent intent) {
        try {
            activity.startActivity(intent);
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            Toast.makeText(activity, "请在 Android 设置中手动开启权限", Toast.LENGTH_LONG).show();
        }
    }
}
