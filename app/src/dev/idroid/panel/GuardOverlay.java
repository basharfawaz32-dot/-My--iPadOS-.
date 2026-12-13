// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.os.IBinder;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

/**
 * The desktop guard's window half: a full-screen mask raised while a foreign window is being sent
 * back, because a window of this app is what lets the guard start the panel again without the
 * system refusing it as a background start.
 *
 * It used to hold a strip over the status bar as well, taking the touches a shade pull would have
 * started. The strip is gone: the top edge belongs to iOS, whose notification centre is pulled
 * from there, and no app can tell its pull from the system's. What is left is the mask, and the
 * panel hides the system bars itself when a pull has shown them.
 */
public final class GuardOverlay extends Service {
    private static final String CHANNEL = "guard";
    private static final int NOTIFICATION = 2;

    /** Asks this service to raise or drop the full-screen mask. */
    static final String ACTION_MASK = "dev.idroid.panel.MASK";

    private WindowManager wm;
    private View mask;

    static void start(Context c) {
        if (!Guard.mayDrawOver(c)) return;
        c.startForegroundService(new Intent(c, GuardOverlay.class));
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, GuardOverlay.class));
    }

    /** Shows or drops the mask that keeps a foreign window from being touched. */
    static void mask(Context c, boolean show) {
        if (!Guard.mayDrawOver(c)) return;
        Intent i = new Intent(c, GuardOverlay.class).setAction(ACTION_MASK).putExtra("show", show);
        if (show) c.startForegroundService(i);
        else c.startService(i);
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                getString(R.string.notification_channel_guard), NotificationManager.IMPORTANCE_MIN));
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(getString(R.string.guard_notification))
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        startForeground(NOTIFICATION, n);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_MASK.equals(intent.getAction())) {
            showMask(intent.getBooleanExtra("show", true));
            return START_STICKY;
        }
        if (!Guard.active(this)) stopSelf();
        return START_STICKY;
    }

    @Override public void onDestroy() {
        dropMask();
        super.onDestroy();
    }

    /**
     * The mask itself: a window over the whole screen that swallows touches. It is invisible, so
     * the foreign window below stays readable, and it is a window of this app, which is what the
     * system looks for before it lets a background app start an activity.
     */
    private void showMask(boolean show) {
        if (wm == null) wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm == null) return;
        if (!show) {
            dropMask();
            return;
        }
        if (mask != null) return;
        View v = new View(this);
        v.setBackgroundColor(0x01000000);
        // A tap on the mask is a tap on this app: the system lets the panel come back for it,
        // which an app in the background is not allowed to do on its own.
        v.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_UP) bring();
            return true;
        });
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.START;
        try {
            wm.addView(v, p);
            mask = v;
        } catch (RuntimeException e) {
            // A ROM that refuses the window leaves the guard without its mask.
        }
    }

    /** Brings the panel back by way of a touch that landed on this app's own window. */
    private void bring() {
        dropMask();
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private void dropMask() {
        if (wm == null || mask == null) return;
        try {
            wm.removeView(mask);
        } catch (RuntimeException e) {
            // Already gone.
        }
        mask = null;
    }
}
