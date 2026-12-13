// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.AlertDialog;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.widget.Toast;

/** iPhone quick actions behind the shared panel menu. */
final class GuestQuickActions {
    static final String ACTION = "dev.idroid.panel.GUEST_QUICK_ACTIONS";
    private final MainActivity activity;
    private AlertDialog confirmation;
    private boolean restarting;

    GuestQuickActions(MainActivity activity) {
        this.activity = activity;
    }

    void close() {
        if (confirmation != null) confirmation.dismiss();
        confirmation = null;
    }

    void run(int id) {
        if (restarting) return;
        if (id == R.id.quick_restart) {
            if (confirmation != null && confirmation.isShowing()) return;
            confirmation = new AlertDialog.Builder(activity)
                    .setMessage(R.string.nav_confirm_restart)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.nav_restart, (d, which) -> restart())
                    .show();
            return;
        }
        int command;
        if (id == R.id.quick_assist) command = 'E';
        else if (id == R.id.quick_control) command = 'C';
        else if (id == R.id.quick_notifications) command = 'N';
        else if (id == R.id.quick_wifi) command = 'W';
        else if (id == R.id.quick_location) command = 'L';
        else return;
        if (!Installer.quickAction(activity, (byte) command))
            Toast.makeText(activity, R.string.nav_unavailable, Toast.LENGTH_SHORT).show();
    }

    String network() {
        ConnectivityManager cm = activity.getSystemService(ConnectivityManager.class);
        NetworkCapabilities n = cm == null ? null : cm.getNetworkCapabilities(cm.getActiveNetwork());
        String status;
        if (n == null) status = activity.getString(R.string.nav_offline);
        else {
            String transport = n.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi"
                    : n.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? activity.getString(R.string.nav_mobile)
                    : n.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? activity.getString(R.string.nav_ethernet)
                    : activity.getString(R.string.nav_network);
            if (n.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transport += " · VPN";
            status = transport + " · " + activity.getString(n.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    ? R.string.nav_online : R.string.nav_limited);
        }
        return "Android · " + status;
    }

    private void restart() {
        if (restarting) return;
        restarting = true;
        close();
        Context app = activity.getApplicationContext();
        new Thread(() -> {
            Kernel.restartPhone(app);
            activity.runOnUiThread(() -> {
                if (!activity.isFinishing() && !activity.isDestroyed()) activity.recreate();
            });
        }, "restart guest").start();
    }
}
