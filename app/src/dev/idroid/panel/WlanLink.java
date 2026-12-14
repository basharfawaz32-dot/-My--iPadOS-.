// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/** Nearby access points for wifid. WifiLink owns the current association. */
final class WlanLink {
    private static WlanLink current;
    private final Context app;
    private final File state, refresh;

    private WlanLink(Context app, File home) {
        this.app = app;
        state = new File(home, "wlan-scan");
        refresh = new File(home, "wlan-refresh");
    }

    static synchronized void start(Context app, File home) {
        if (current != null && current.state.getParentFile().equals(home)) {
            current.publish();
            return;
        }
        WlanLink link = new WlanLink(app, home);
        current = link;
        link.publish(); // en0 must be visible at wifid's first probe.
        new Thread(link::renew, "panel-wlan").start();
    }

    private void renew() {
        try {
            for (;;) {
                Thread.sleep(5000); // Kernel lease expires after 18 seconds.
                synchronized (WlanLink.class) {
                    if (current != this || Kernel.ended() || Device.current(app) != Device.PHONE) return;
                    publish();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (WlanLink.class) {
                if (current == this) {
                    current = null;
                    state.delete();
                }
            }
        }
    }

    private void publish() {
        File tmp = null;
        try {
            WifiScanSnapshot.Snapshot scan = WifiScanSnapshot.readWithRsn(app);
            int n = scan.records.length;
            byte[] packet = new byte[2 * n];
            System.arraycopy(scan.records, 0, packet, 0, n);
            for (int i = 0; i < scan.rsn.length; i++) {
                byte[] ie = scan.rsn[i];
                if (ie.length <= 64) System.arraycopy(ie, 0, packet, n + i * 64, ie.length);
            }
            tmp = File.createTempFile("wlan-", ".tmp", state.getParentFile());
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                Os.fchmod(out.getFD(), 0600);
                out.write(packet);
            }
            Os.rename(tmp.getPath(), state.getPath());
            tmp = null;
            // Only an explicit scan request from wifid may start a real scan.
            long age = System.currentTimeMillis() - refresh.lastModified();
            if (age >= 0 && age <= 15000 && refresh.delete())
                WifiScanSnapshot.refreshIfStale(app, scan.records);
        } catch (IOException | ErrnoException | RuntimeException e) {
            state.delete();
            Log.w("iDroid", "Cannot update Wi-Fi state", e);
        } finally {
            if (tmp != null) tmp.delete();
        }
    }
}
