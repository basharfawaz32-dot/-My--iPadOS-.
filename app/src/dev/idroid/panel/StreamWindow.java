// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * An Android app shown as a window of iPadOS: the app runs on a virtual display that scrcpy's
 * server (5.1, started over ADB by tools/idroid-stream.sh) captures and encodes; this reads that
 * stream, decodes it onto a view over iPadOS, and sends the touches back. The protocol is scrcpy's
 * (doc/develop.md, ControlMessageReader.java of 5.1): it is internal to it and must match its version.
 * Where no server is running, open() answers false and the app opens as it always did.
 */
public final class StreamWindow {
    private static final String TAG = "iDroid";
    private static final String SOCKET = "scrcpy_00001d01";   // scid=1d01 of the script
    private static final int H264 = 0x68323634;

    /** The activity that shows iPadOS (MainActivity sets it). */
    public static volatile Activity host;

    private static StreamWindow current;

    private final LocalSocket video, control;
    private final OutputStream out;
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private volatile boolean alive = true;
    private volatile int vw, vh;
    private volatile byte[] config;
    private volatile boolean needKey;

    private final Object codecLock = new Object();
    private MediaCodec codec;

    private FrameLayout root;   // the main thread's
    private SurfaceView surfaceView;

    /** Opens `pkg` in a window over iPadOS; false where there is no server to show it (the caller opens it as an app). */
    public static boolean open(final String pkg) {
        final Activity a = host;
        if (a == null || pkg == null || pkg.length() > 200) return false;
        StreamWindow w;
        synchronized (StreamWindow.class) {
            if (current == null || !current.alive) {
                try {
                    current = new StreamWindow();
                } catch (IOException e) {
                    Log.i(TAG, "no stream server: " + e);
                    current = null;
                    return false;
                }
            }
            w = current;
        }
        final StreamWindow win = w;
        a.runOnUiThread(new Runnable() {
            @Override public void run() { win.show(a); }
        });
        win.startApp(pkg);
        return true;
    }

    private StreamWindow() throws IOException {
        LocalSocket v = null, c = null;
        try {
            v = connect();
            v.setSoTimeout(4000);
            InputStream in = v.getInputStream();
            if (in.read() < 0) throw new IOException("closed");          // the dummy byte
            c = connect();
            DataInputStream d = new DataInputStream(new BufferedInputStream(in, 1 << 16));
            d.readFully(new byte[64]);                                      // the device's name
            if (d.readInt() != H264) throw new IOException("not H.264");   // the codec
            byte[] session = new byte[12];
            d.readFully(session);                                           // the first session packet
            if ((session[0] & 0x80) == 0) throw new IOException("no session packet");
            vw = i32(session, 4);
            vh = i32(session, 8);
            v.setSoTimeout(0);
            video = v;
            control = c;
            out = c.getOutputStream();
            final InputStream cin = c.getInputStream();
            final DataInputStream stream = d;
            new Thread(new Runnable() {
                @Override public void run() { readVideo(stream); }
            }, "idroid-stream").start();
            new Thread(new Runnable() {   // what the server says back is not used, and must be read
                @Override public void run() {
                    try {
                        byte[] junk = new byte[4096];
                        while (cin.read(junk) >= 0) { /* nothing */ }
                    } catch (IOException ignored) { }
                    die();
                }
            }, "idroid-stream-control").start();
        } catch (IOException | RuntimeException e) {
            if (v != null) try { v.close(); } catch (IOException ignored) { }
            if (c != null) try { c.close(); } catch (IOException ignored) { }
            throw e instanceof IOException ? (IOException) e : new IOException(e);
        }
    }

    private static LocalSocket connect() throws IOException {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
        } catch (IOException e) {
            s.close();
            throw e;
        }
        return s;
    }

    private static int i32(byte[] b, int o) {
        return ((b[o] & 0xff) << 24) | ((b[o + 1] & 0xff) << 16) | ((b[o + 2] & 0xff) << 8) | (b[o + 3] & 0xff);
    }

    // ---- the video ----

    private void readVideo(DataInputStream d) {
        byte[] h = new byte[12];
        try {
            while (alive) {
                d.readFully(h);
                if ((h[0] & 0x80) != 0) {          // a session packet: the size of what follows
                    vw = i32(h, 4);
                    vh = i32(h, 8);
                    continue;
                }
                boolean cfg = (h[0] & 0x40) != 0, key = (h[0] & 0x20) != 0;
                long pts = ((h[0] & 0x1fL) << 56) | ((h[1] & 0xffL) << 48) | ((h[2] & 0xffL) << 40) | ((h[3] & 0xffL) << 32)
                        | ((h[4] & 0xffL) << 24) | ((h[5] & 0xffL) << 16) | ((h[6] & 0xffL) << 8) | (h[7] & 0xffL);
                int size = i32(h, 8);
                if (size < 0 || size > (16 << 20)) throw new IOException("bad packet size " + size);
                byte[] p = new byte[size];
                d.readFully(p);
                if (cfg) config = p;
                feed(p, pts, cfg, key);
            }
        } catch (IOException e) {
            Log.i(TAG, "stream ended: " + e);
        }
        die();
    }

    private void feed(byte[] p, long pts, boolean cfg, boolean key) {
        synchronized (codecLock) {
            if (codec == null) return;
            if (!cfg && needKey) {
                if (!key) return;
                needKey = false;
            }
            try {
                int i = codec.dequeueInputBuffer(5000);
                if (i < 0) return;
                ByteBuffer b = codec.getInputBuffer(i);
                if (b == null || b.capacity() < p.length) return;
                b.clear();
                b.put(p);
                codec.queueInputBuffer(i, 0, p.length, pts, (cfg ? MediaCodec.BUFFER_FLAG_CODEC_CONFIG : 0) | (key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0));
            } catch (IllegalStateException e) {
                Log.w(TAG, "decoder refused a packet", e);
            }
        }
    }

    private void startDecoder(Surface s) {
        synchronized (codecLock) {
            stopDecoderLocked();
            if (!alive || vw <= 0 || vh <= 0) return;
            try {
                MediaCodec c = MediaCodec.createDecoderByType("video/avc");
                c.configure(MediaFormat.createVideoFormat("video/avc", vw, vh), s, null, 0);
                c.start();
                codec = c;
                needKey = true;
                final MediaCodec mine = c;
                new Thread(new Runnable() {
                    @Override public void run() { drain(mine); }
                }, "idroid-stream-out").start();
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "no decoder", e);
                codec = null;
                return;
            }
        }
        byte[] cfg = config;
        if (cfg != null) feed(cfg, 0, true, false);
        send(new byte[]{17});   // RESET_VIDEO: a new session, whose first picture is a key frame
    }

    private void drain(MediaCodec c) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (true) {
                int i = c.dequeueOutputBuffer(info, 20000);
                if (i >= 0) c.releaseOutputBuffer(i, true);
                synchronized (codecLock) { if (codec != c) return; }
            }
        } catch (IllegalStateException e) {
            Log.i(TAG, "decoder output ended: " + e);
        }
    }

    private void stopDecoderLocked() {
        MediaCodec c = codec;
        codec = null;
        if (c != null) {
            try { c.stop(); } catch (RuntimeException ignored) { }
            try { c.release(); } catch (RuntimeException ignored) { }
        }
    }

    private void die() {
        if (!alive) return;
        alive = false;
        synchronized (codecLock) { stopDecoderLocked(); }
        try { video.close(); } catch (IOException ignored) { }
        try { control.close(); } catch (IOException ignored) { }
        sender.shutdown();
        final Activity a = host;
        if (a != null) a.runOnUiThread(new Runnable() {
            @Override public void run() { removeNow(); }
        });
    }

    // ---- what goes back ----

    private void send(final byte[] msg) {
        if (!alive) return;
        try {
            sender.execute(new Runnable() {
                @Override public void run() {
                    try {
                        synchronized (out) { out.write(msg); out.flush(); }
                    } catch (IOException e) {
                        die();
                    }
                }
            });
        } catch (RuntimeException ignored) { }
    }

    private void startApp(String pkg) {
        byte[] name = pkg.getBytes(StandardCharsets.UTF_8);
        ByteBuffer b = ByteBuffer.allocate(2 + name.length);
        b.put((byte) 16).put((byte) name.length).put(name);
        send(b.array());
    }

    private void touch(int action, int id, float x, float y, boolean down) {
        ByteBuffer b = ByteBuffer.allocate(32);
        b.put((byte) 2).put((byte) action).putLong(id)
         .putInt(Math.max(0, Math.min(vw - 1, Math.round(x)))).putInt(Math.max(0, Math.min(vh - 1, Math.round(y))))
         .putShort((short) vw).putShort((short) vh).putShort((short) (down ? 0xffff : 0))
         .putInt(0).putInt(0);
        send(b.array());
    }

    // ---- the window (main thread) ----

    private void show(Activity a) {
        if (!alive || vw <= 0 || vh <= 0) return;
        if (root != null) return;   // already up: START_APP has brought its app forward
        final float dp = a.getResources().getDisplayMetrics().density;
        final FrameLayout r = new FrameLayout(a);
        r.setBackgroundColor(Color.BLACK);
        final SurfaceView sv = new SurfaceView(a);
        sv.setZOrderOnTop(true);   // over iPadOS's own surface
        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) { startDecoder(h.getSurface()); }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }
            @Override public void surfaceDestroyed(SurfaceHolder h) { synchronized (codecLock) { stopDecoderLocked(); } }
        });
        r.addView(sv, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));
        r.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int rr, int b, int ol, int ot, int or, int ob) {
                int w = rr - l, h = b - t;
                if (w <= 0 || h <= 0 || vw <= 0 || vh <= 0) return;
                float s = Math.min((float) w / vw, (float) h / vh);
                int nw = Math.round(vw * s), nh = Math.round(vh * s);
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) sv.getLayoutParams();
                if (lp.width != nw || lp.height != nh) {
                    lp.width = nw;
                    lp.height = nh;
                    sv.setLayoutParams(lp);
                }
            }
        });
        final float[] downY = {-1};
        final boolean[] edge = {false};
        r.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                int act = e.getActionMasked();
                if (act == MotionEvent.ACTION_DOWN) {
                    edge[0] = e.getY() > v.getHeight() - 28 * dp;   // a swipe up from the bottom edge goes Home
                    downY[0] = e.getY();
                }
                if (edge[0]) {
                    if (act == MotionEvent.ACTION_UP) {
                        if (downY[0] - e.getY() > 70 * dp) close();
                        edge[0] = false;
                    } else if (act == MotionEvent.ACTION_CANCEL) edge[0] = false;
                    return true;
                }
                float sx = (float) vw / Math.max(1, sv.getWidth()), sy = (float) vh / Math.max(1, sv.getHeight());
                switch (act) {
                    case MotionEvent.ACTION_DOWN:
                    case MotionEvent.ACTION_POINTER_DOWN: {
                        int i = e.getActionIndex();
                        touch(0, e.getPointerId(i), (e.getX(i) - sv.getLeft()) * sx, (e.getY(i) - sv.getTop()) * sy, true);
                        break;
                    }
                    case MotionEvent.ACTION_MOVE:
                        for (int i = 0; i < e.getPointerCount(); i++)
                            touch(2, e.getPointerId(i), (e.getX(i) - sv.getLeft()) * sx, (e.getY(i) - sv.getTop()) * sy, true);
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_POINTER_UP: {
                        int i = e.getActionIndex();
                        touch(1, e.getPointerId(i), (e.getX(i) - sv.getLeft()) * sx, (e.getY(i) - sv.getTop()) * sy, false);
                        break;
                    }
                    case MotionEvent.ACTION_CANCEL:
                        for (int i = 0; i < e.getPointerCount(); i++)
                            touch(1, e.getPointerId(i), (e.getX(i) - sv.getLeft()) * sx, (e.getY(i) - sv.getTop()) * sy, false);
                        break;
                    default:
                        break;
                }
                return true;
            }
        });
        root = r;
        surfaceView = sv;
        a.addContentView(r, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // Opens as an iPadOS app does: growing from where its icon was.
        r.setAlpha(0f);
        r.post(new Runnable() {
            @Override public void run() {
                r.setPivotX(r.getWidth() / 2f);
                r.setPivotY(r.getHeight() * 0.45f);
                r.setScaleX(0.22f);
                r.setScaleY(0.22f);
                r.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(new DecelerateInterpolator(2f)).start();
            }
        });
    }

    /** Back to iPadOS, as the Home gesture does: the window shrinks away. The app goes on running behind. */
    private void close() {
        final FrameLayout r = root;
        if (r == null) return;
        r.animate().alpha(0f).scaleX(0.22f).scaleY(0.22f).setDuration(260).setInterpolator(new DecelerateInterpolator(1.5f))
                .withEndAction(new Runnable() {
                    @Override public void run() { removeNow(); }
                }).start();
    }

    private void removeNow() {
        FrameLayout r = root;
        root = null;
        surfaceView = null;
        if (r != null && r.getParent() instanceof ViewGroup) ((ViewGroup) r.getParent()).removeView(r);
        synchronized (codecLock) { stopDecoderLocked(); }
    }
}
