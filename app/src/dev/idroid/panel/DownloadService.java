// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.net.Uri;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Set;

/**
 * Downloads firmware in the foreground with a notification. Setup installs its download;
 * the Settings queue keeps each download for later installation.
 */
public final class DownloadService extends Service {
    static final String START = "dev.idroid.panel.download.START", PAUSE = "dev.idroid.panel.download.PAUSE";
    private static final String CHANNEL = "download";
    private static final int NOTIFICATION = 1;

    private static final String BATCH = "devices";
    private static volatile FirmwareDownload active;
    private static boolean running;  // main thread; includes time between downloads
    private static boolean batch;    // main thread
    private static final EnumMap<Device, FirmwareDownload.Status> batchStatus = new EnumMap<>(Device.class);
    private volatile Device notificationDevice;
    private static volatile FirmwareInstall installing;
    private static volatile boolean localRun;
    private static volatile boolean cancelled;
    static boolean localRunning() { return localRun; }
    // Started from the guide on screen, so a plain start is allowed; the service then puts itself
    // in the foreground, and a phone that refuses that leaves no foreground owed (see onStartCommand).
    static void startLocal(Context c, Uri uri) {
        c.startService(new Intent(c, DownloadService.class).setAction(START).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }
    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    static void start(Context c) {
        c.startService(new Intent(c, DownloadService.class).setAction(START));
    }

    static void startBatch(Context c, Set<Device> devices) {
        List<String> names = new ArrayList<>();
        for (Device device : Device.listed())
            if (devices.contains(device)) names.add(device.name());
        c.startService(new Intent(c, DownloadService.class).setAction(START)
                .putExtra(BATCH, names.toArray(new String[0])));
    }

    static boolean batchRunning() { return running && batch; }

    static boolean setupRunning() { return running && !batch; }

    static FirmwareDownload.Status batchStatus(Device d) { return batchStatus.get(d); }

    static void pause(Context c) {
        c.startService(new Intent(c, DownloadService.class).setAction(PAUSE));
    }

    static boolean running() {
        return running;
    }

    static boolean installing() {
        return installing != null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (PAUSE.equals(action)) {
            if (localRun) { cancelled = true; if (installing != null) installing.stop(); return START_NOT_STICKY; }
            if (installing != null) return START_NOT_STICKY;  // it would start over: it goes on
            cancelled = true;
            FirmwareDownload download = active;
            if (download != null) download.stop();
            if (!running) stopSelf();
            return START_NOT_STICKY;
        }
        if (running || Device.switching() || !START.equals(action)) {
            if (!running) stopSelf();
            return START_NOT_STICKY;
        }
        final Uri local = intent.getData();
        final String[] names = intent.getStringArrayExtra(BATCH);
        final List<Device> queue = new ArrayList<>();
        final EnumMap<Device, FirmwareDownload.Status> jobs = new EnumMap<>(Device.class);
        batch = names != null;
        if (batch) {
            for (String name : names) {
                Device device = Device.valueOf(name);
                if (jobs.containsKey(device) || device.installed(this) || FirmwareDownload.downloaded(this, device))
                    continue;
                queue.add(device);
                jobs.put(device, new FirmwareDownload.Status());
            }
            if (queue.isEmpty()) {
                stopSelf();
                return START_NOT_STICKY;
            }
            batchStatus.clear();
            batchStatus.putAll(jobs);
        }
        final Device current = Device.current(this);
        notificationDevice = batch ? queue.get(0) : current;
        running = true;
        localRun = local != null;
        cancelled = false;
        try {
            // Name the manifest's type: some Android 17 phones take a foreground service started
            // without one as of type "none" and refuse it (InvalidForegroundServiceTypeException).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else
                startForeground(NOTIFICATION, notification());
        } catch (RuntimeException e) {
            // Refused all the same: rather than the app ending, the work goes on as a plain
            // service, so best with iDroid open.
            Log.w("iDroid", "firmware download: not let into the foreground", e);
        }
        wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iDroid:download");
        wake.acquire();
        wifi = getSystemService(WifiManager.class).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "iDroid:download");
        if (local == null) wifi.acquire();
        new Thread(() -> {
            try {
                if (names != null) {
                    for (Device device : queue) {
                        if (cancelled) break;
                        FirmwareDownload.Status status = jobs.get(device);
                        notificationDevice = device;
                        download(device, status);
                    }
                } else if (local != null) {
                    installing = new FirmwareInstall(this, local);
                    if (!cancelled && !Kernel.hasFirmware(this)) installing.run();
                } else {
                    if (!FirmwareDownload.downloaded(this, current)) download(current, FirmwareDownload.status);
                    else FirmwareDownload.status.phase = FirmwareDownload.Phase.DONE;
                    if (!cancelled && FirmwareDownload.status.phase == FirmwareDownload.Phase.DONE
                            && !Kernel.hasFirmware(this)) {
                        installing = new FirmwareInstall(this);
                        installing.run();
                    }
                }
            } finally {
                main.post(() -> {
                    active = null;
                    running = false;
                    batch = false;
                    main.removeCallbacks(update);
                    installing = null;
                    localRun = false;
                    if (wake.isHeld()) wake.release();
                    if (wifi.isHeld()) wifi.release();
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    // Refused the foreground, the progress was a plain notification: remove it too.
                    getSystemService(NotificationManager.class).cancel(NOTIFICATION);
                    stopSelf();
                });
            }
        }, "firmware download").start();
        main.postDelayed(update, 1000);
        return START_NOT_STICKY;
    }

    private void download(Device device, FirmwareDownload.Status status) {
        FirmwareDownload download = new FirmwareDownload(this, device, status);
        active = download;
        if (cancelled) download.stop();
        download.run();
        active = null;
    }

    private final Runnable update = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            getSystemService(NotificationManager.class).notify(NOTIFICATION, notification());
            main.postDelayed(this, 1000);
        }
    };

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_LOW));
        Device device = notificationDevice;
        FirmwareDownload.Status s = batch ? batchStatus.get(device) : FirmwareDownload.status;
        boolean install = installing != null;
        String text;
        int permille;
        if (install) {
            FirmwareInstall.Status i = FirmwareInstall.status;
            permille = (int) (i.done * 1000 / FirmwareInstall.total());
            text = SetupActivity.installStep(this) + " · " + permille / 10 + " % · " + FirmwareInstall.progressDetail(this);
        } else {
            permille = (int) (s.done * 1000 / device.downloadTotal());
            text = getString(R.string.firmware_progress, Setup.bytes(s.done), Setup.bytes(device.downloadTotal()));
            if (s.phase == FirmwareDownload.Phase.DOWNLOADING && s.speed > 0)
                text += " · " + getString(R.string.firmware_speed, Setup.bytes((long) s.speed),
                        Setup.duration(this, (long) ((device.downloadTotal() - s.done) / s.speed)));
        }
        Intent destination = batch ? SettingsActivity.firmwareIntent(this)
                : new Intent(this, SetupActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open = PendingIntent.getActivity(this, 0, destination, PendingIntent.FLAG_IMMUTABLE);
        PendingIntent pause = PendingIntent.getService(this, 1,
                new Intent(this, DownloadService.class).setAction(PAUSE), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(batch ? getString(R.string.firmware_device_title, device.name)
                        : device.words(getString(install ? R.string.notification_title_install : R.string.notification_title)))
                .setContentText(text)
                .setProgress(1000, permille, false)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open);
        if (!install || localRun)
            b.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_launcher_monochrome),
                    getString(R.string.firmware_pause), pause).build());
        return b.build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
