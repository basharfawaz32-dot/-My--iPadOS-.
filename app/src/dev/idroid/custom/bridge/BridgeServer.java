// SPDX-License-Identifier: GPL-3.0-or-later
// A loopback server inside the Android app. Two kinds of client:
// - a stub iPadOS app sends one line with an Android package name; the app is launched;
// - the App Store inside iPadOS (guest/appstore) sends HTTP GETs (StoreBackend answers them).
package dev.idroid.custom.bridge;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

import dev.idroid.panel.StoreBackend;

public final class BridgeServer {
    private static final String TAG = "IDBridge";
    public static final int PORT = 27050;
    private static final Pattern PKG = Pattern.compile("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$");

    private static BridgeServer instance;

    private final Context app;
    private volatile boolean running = true;
    private ServerSocket server;

    /** Call once from the app's startup (Application.onCreate or the main activity). */
    public static synchronized void start(Context ctx) {
        if (instance != null) return;
        instance = new BridgeServer(ctx.getApplicationContext());
        instance.begin();
    }

    private BridgeServer(Context app) {
        this.app = app;
    }

    private void begin() {
        Thread t = new Thread(this::acceptLoop, "idbridge-accept");
        t.setDaemon(true);
        t.start();
    }

    private void acceptLoop() {
        try {
            // Loopback only: nothing outside the device can connect.
            server = new ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"));
            Log.i(TAG, "listening on 127.0.0.1:" + PORT);
            while (running) {
                Socket s = server.accept();
                Thread h = new Thread(() -> handle(s), "idbridge-client");
                h.setDaemon(true);
                h.start();
            }
        } catch (IOException e) {
            Log.e(TAG, "server stopped", e);
        }
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(15000);
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            String line = in.readLine();
            OutputStream out = sock.getOutputStream();
            if (line != null && line.startsWith("GET ")) {
                // The App Store inside iPadOS (guest/appstore): HTTP, one request a connection.
                String h;
                while ((h = in.readLine()) != null && !h.isEmpty()) { /* the headers are not used */ }
                String[] parts = line.split(" ");
                String target = parts.length > 1 ? parts[1] : "/";
                String body = StoreBackend.handle(app, pathOf(target), queryOf(target));
                byte[] data = body.getBytes(StandardCharsets.UTF_8);
                String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n"
                        + "Content-Length: " + data.length + "\r\nConnection: close\r\n\r\n";
                out.write(head.getBytes(StandardCharsets.UTF_8));
                out.write(data);
            } else {
                // The stub apps' line: an Android package name, and the app is launched.
                String reply = launch(line == null ? "" : line.trim()) ? "OK\n" : "ERR\n";
                out.write(reply.getBytes(StandardCharsets.UTF_8));
            }
            out.flush();
        } catch (IOException e) {
            Log.w(TAG, "client error", e);
        }
    }

    private static String pathOf(String target) {
        int q = target.indexOf('?');
        return q < 0 ? target : target.substring(0, q);
    }

    private static Map<String, String> queryOf(String target) {
        Map<String, String> out = new HashMap<>();
        int q = target.indexOf('?');
        if (q < 0) return out;
        for (String pair : target.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            try {
                out.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"), URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
            } catch (IOException | IllegalArgumentException e) {
                // a pair that does not decode is left out
            }
        }
        return out;
    }

    private boolean launch(String pkg) {
        // Any app on the phone can reach loopback, so only accept a plausible
        // package name that is installed and has a launcher activity.
        if (!PKG.matcher(pkg).matches()) {
            Log.w(TAG, "rejected: " + pkg);
            return false;
        }
        // As a window of iPadOS, where the stream server is running (tools/idroid-stream.sh).
        if (dev.idroid.panel.StreamWindow.open(pkg)) {
            Log.i(TAG, "opened " + pkg + " in a stream window");
            return true;
        }
        Intent i = app.getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) {
            // Not installed (yet): its Play Store page, where the person can get it.
            Log.w(TAG, "no launch intent for " + pkg + ": opening its Play Store page");
            try {
                StoreBackend.openPlay(app, pkg);
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            // Opens as an iPadOS app does: growing out of the icon's place over a receding Home Screen.
            android.app.ActivityOptions opts = android.app.ActivityOptions
                    .makeCustomAnimation(app, dev.idroid.panel.R.anim.ios_launch_enter, dev.idroid.panel.R.anim.ios_launch_exit);
            // Where the system has floating windows (enable_freeform_support, set over ADB), the app opens as
            // a window over iPadOS, not instead of it; elsewhere the bounds are ignored and it opens full screen.
            android.util.DisplayMetrics dm = app.getResources().getDisplayMetrics();
            int w = Math.round(dm.widthPixels * 0.62f), h = Math.round(dm.heightPixels * 0.78f);
            int x = (dm.widthPixels - w) / 2, y = (dm.heightPixels - h) / 2;
            opts.setLaunchBounds(new android.graphics.Rect(x, y, x + w, y + h));
            app.startActivity(i, opts.toBundle());
            Log.i(TAG, "launched " + pkg);
            return true;
        } catch (RuntimeException e) {
            Log.e(TAG, "launch failed for " + pkg, e);
            return false;
        }
    }
}
