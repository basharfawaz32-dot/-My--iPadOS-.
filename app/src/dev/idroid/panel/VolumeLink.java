// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * The speaker's volume, from the driver in the guest: 8-byte records, u32 'IDVL' and f32,
 * 0..1, one when iOS's volume changes (ikernel's volume link, a socket in this app's files
 * directory). The app sets the phone's media volume to it, so the sound heard is the volume
 * iOS shows — the keys go to iOS, so its HUD is the one that appears.
 */
final class VolumeLink {
    private static final int MAGIC = 0x4C564449;  // 'IDVL'

    interface Listener {
        /** iOS's volume, 0..1. */
        void onVolume(float volume);
    }

    private final String path;  // ikernel's socket, in this app's files directory
    private final Listener listener;
    private final LinkedBlockingQueue<Float> outgoing = new LinkedBlockingQueue<>();
    private volatile boolean running = true;
    private volatile LocalSocket socket;
    private Thread thread;
    private volatile Thread writer;

    VolumeLink(String socketPath, Listener listener) {
        this.path = socketPath;
        this.listener = listener;
    }

    /** The phone's media volume, 0..1: iOS's own follows it. */
    void set(float volume) {
        outgoing.offer(volume);
    }

    void start() {
        thread = new Thread(this::run, "volume-link");
        thread.start();
    }

    void stop() {
        running = false;
        LocalSocket s = socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        Thread w = writer;
        if (w != null) w.interrupt();
        if (thread != null) thread.interrupt();
    }

    private void run() {
        byte[] record = new byte[8];
        ByteBuffer inBuf = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN);
        while (running) {
            LocalSocket s = new LocalSocket();
            Thread w = null;
            try {
                s.connect(new LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM));
                socket = s;
                outgoing.clear();  // a step of a link that went is not this link's
                w = new Thread(() -> write(s), "volume-link-out");
                writer = w;
                w.start();
                DataInputStream in = new DataInputStream(s.getInputStream());
                while (running) {
                    in.readFully(record);
                    inBuf.clear();
                    if (inBuf.getInt() == MAGIC) listener.onVolume(inBuf.getFloat());
                }
            } catch (IOException e) {
                // Not up yet, or gone: try again.
            } finally {
                socket = null;
                if (w != null) {
                    w.interrupt();
                    if (writer == w) writer = null;
                }
                try { s.close(); } catch (IOException ignored) { }
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void write(LocalSocket s) {
        byte[] packet = new byte[8];
        ByteBuffer outBuf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        try {
            OutputStream out = s.getOutputStream();
            while (running && socket == s) {
                Float v = outgoing.take();
                if (!running || socket != s) break;
                outBuf.clear();
                outBuf.putInt(MAGIC).putFloat(v);
                out.write(packet);
                out.flush();
            }
        } catch (IOException | InterruptedException e) {
            // The reader notices and reconnects.
        }
    }
}
