// SPDX-License-Identifier: GPL-3.0-or-later
// Step 1 test piece: a loopback server inside the Android app.
// A stub iPadOS app connects, sends one line with an Android package name,
// and this server launches that Android app.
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
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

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
            sock.setSoTimeout(3000);
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            String line = in.readLine();
            String reply = launch(line == null ? "" : line.trim()) ? "OK\n" : "ERR\n";
            OutputStream out = sock.getOutputStream();
            out.write(reply.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            Log.w(TAG, "client error", e);
        }
    }

    private boolean launch(String pkg) {
        // Any app on the phone can reach loopback, so only accept a plausible
        // package name that is installed and has a launcher activity.
        if (!PKG.matcher(pkg).matches()) {
            Log.w(TAG, "rejected: " + pkg);
            return false;
        }
        Intent i = app.getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) {
            Log.w(TAG, "no launch intent for " + pkg);
            return false;
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            app.startActivity(i);
            Log.i(TAG, "launched " + pkg);
            return true;
        } catch (RuntimeException e) {
            Log.e(TAG, "launch failed for " + pkg, e);
            return false;
        }
    }
}
