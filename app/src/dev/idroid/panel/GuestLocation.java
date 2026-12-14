// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** The iPhone's global Location Services switch. Never requests a location. */
final class GuestLocation {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean BUSY = new AtomicBoolean();

    /** Replies on the main thread. A missing, busy or old helper gives no answer (null). */
    static void query(Context context, Consumer<Boolean> callback) {
        if (!BUSY.compareAndSet(false, true)) {
            MAIN.post(() -> callback.accept(null));
            return;
        }
        Context app = context.getApplicationContext();
        int boot = Kernel.generation();
        new Thread(() -> {
            Boolean result;
            try {
                result = read(app);
            } catch (IOException | ErrnoException | RuntimeException e) {
                result = null;
            } finally {
                BUSY.set(false);
            }
            Boolean status = result;
            MAIN.post(() -> callback.accept(boot == Kernel.generation() ? status : null));
        }, "guest location status").start();
    }

    private static Boolean read(Context app) throws IOException, ErrnoException {
        if (Device.current(app) != Device.PHONE || !Device.PHONE.installed(app)) return null;
        // 每次请求独占一个空文件。旧进程即使在超时后写回，也只持有旧文件的描述符。
        File file = new File(Device.PHONE.home(app), "location-status.report");
        Files.deleteIfExists(file.toPath());
        FileDescriptor fd = Os.open(file.getPath(), OsConstants.O_CREAT | OsConstants.O_EXCL
                | OsConstants.O_NOFOLLOW | OsConstants.O_RDONLY | OsConstants.O_CLOEXEC, 0600);
        try {
            if (!Installer.quickAction(app, (byte)'S')) return null;
            long deadline = SystemClock.elapsedRealtime() + 1500;
            byte[] reply = new byte[2];
            while (SystemClock.elapsedRealtime() < deadline) {
                int n = Os.read(fd, reply, 0, reply.length);
                if (n > 0) {
                    if (n != 1 || Device.current(app) != Device.PHONE) return null;
                    if (reply[0] == '1') return true;
                    if (reply[0] == '0') return false;
                    return null;
                }
                SystemClock.sleep(50);
            }
            return null;
        } finally {
            try { Os.close(fd); } finally { Files.deleteIfExists(file.toPath()); }
        }
    }
}
