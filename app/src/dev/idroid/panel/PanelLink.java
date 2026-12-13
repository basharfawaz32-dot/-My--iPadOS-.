// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * The client end of ikernel's panel link (kernel/hostlink.h): frames, the panel's power
 * state and the motion sensors iOS wants come in, touches, button changes and the sensors'
 * samples (MotionSensors) go out. Reconnects for as long as it runs.
 */
final class PanelLink {
    /** The port a system serves the link on unless another program has it (Kernel.panelPort). */
    static final int PORT = 27042;
    private static final int FRAME = 0x42464449;  // 'IDFB'
    static final int POWER = 0x57504449;  // 'IDPW': also the first thing a server sends
    private static final int BRIGHTNESS = 0x52424449;  // 'IDBR'
    private static final int TOUCH = 0x43544449;  // 'IDTC'
    private static final int POINTER = 0x54504449;  // 'IDPT'
    private static final int KEY = 0x594B4449;    // 'IDKY'
    private static final int WHEEL = 0x52434449;  // 'IDCR'
    private static final int TIME = 0x4D544449;   // 'IDTM'
    private static final int NO_PICTURES = 0x504E4449;  // 'IDNP'
    private static final int SENSOR_RATE = 0x52534449;  // 'IDSR'
    private static final int SENSOR = 0x4E534449;       // 'IDSN'
    private static final int DEVICE_MOTION = 0x4D444449;  // 'IDDM'

    static final int DOWN = 0, MOVE = 1, UP = 2, CANCEL = 3;
    static final int POINTER_ABSOLUTE = 1;
    /** HID usage pages. */
    static final int PAGE_KEYBOARD = 0x07, PAGE_CONSUMER = 0x0C;
    /** HID consumer page usages of the phone's buttons. */
    static final int USAGE_POWER = 0x30, USAGE_VOLUME_UP = 0xE9, USAGE_VOLUME_DOWN = 0xEA;
    /** A watch's Digital Crown, pressed (a phone's Home button). */
    static final int USAGE_HOME = 0x40;
    // Media keys of the consumer page (HID Usage Tables, 15).
    static final int USAGE_PLAY = 0xB0, USAGE_PAUSE = 0xB1, USAGE_NEXT = 0xB5, USAGE_PREVIOUS = 0xB6,
            USAGE_PLAY_PAUSE = 0xCD, USAGE_MUTE = 0xE2;

    interface Listener {
        /** A frame: width * height RGBA pixels in `pixels` (valid until the call returns). */
        void onFrame(int width, int height, ByteBuffer pixels);
        void onPower(boolean on);
        /** How often iOS draws at most, a second: what this screen should refresh at. */
        void onRefreshRate(int hz);
        /** iOS display brightness changed (0..1). */
        default void onBrightness(float level) { }
        void onConnection(PanelLink source, boolean connected);
    }

    private final Listener listener;
    private final android.content.Context context;
    private MotionSensors sensors;

    // Lock-free SPSC ring buffer for touch events (UI thread -> writeLoop):
    // zero allocations, zero locks, non-blocking on the Android UI thread.
    private static final int TOUCH_RING_CAP = 512;
    private static final int TOUCH_RING_MASK = TOUCH_RING_CAP - 1;
    private final long[] tNanos = new long[TOUCH_RING_CAP];
    private final int[] tFinger = new int[TOUCH_RING_CAP];
    private final int[] tPhase = new int[TOUCH_RING_CAP];
    private final float[] tX = new float[TOUCH_RING_CAP];
    private final float[] tY = new float[TOUCH_RING_CAP];
    private final AtomicInteger tHead = new AtomicInteger();
    private final AtomicInteger tTail = new AtomicInteger();

    // Lock-free MPSC queue for non-touch packets (sensors, keys, wheel, control).
    // Encoded with a 1-byte tag at index 0:
    //   0: raw 20-byte packet at [1..21) (no IDTM needed)
    //   1: sensor (long nanos at [1..9), 16-byte payload at [9..25)) -> emits IDTM + IDSN
    //   2: deviceMotion (long nanos at [1..9), 44-byte payload at [9..53)) -> emits IDTM + IDDM
    private static final byte TAG_RAW20 = 0;
    private static final byte TAG_SENSOR = 1;
    private static final byte TAG_DM = 2;
    private static final byte TAG_POINTER = 3;
    private final ConcurrentLinkedQueue<byte[]> otherQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger otherCount = new AtomicInteger();
    private final ConcurrentLinkedQueue<byte[]> pool21 = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pool21Size = new AtomicInteger();
    private final ConcurrentLinkedQueue<byte[]> pool25 = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pool25Size = new AtomicInteger();
    private final ConcurrentLinkedQueue<byte[]> pool53 = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pool53Size = new AtomicInteger();
    private final AtomicBoolean writerParked = new AtomicBoolean();
    private final AtomicInteger resetGen = new AtomicInteger();

    private volatile boolean running = true;
    private boolean started;
    private int port = PORT;
    private volatile Socket socket;
    private volatile boolean ringer = true;  // the ring/silent switch: at ring (ringer())
    private volatile boolean ringerSet;      // true once ringer() has recorded the phone's mode
    private Thread reader, writer;

    PanelLink(Listener listener, android.content.Context context) {
        this.listener = listener;
        this.context = context;
    }

    synchronized void start(int port) {
        if (!running || started || port <= 0) return;
        this.port = port;
        started = true;
        sensors = new MotionSensors(context, this);
        reader = new Thread(this::readLoop, "panel-link-in");
        writer = new Thread(this::writeLoop, "panel-link-out");
        reader.start();
        writer.start();
    }

    void stop() {
        Socket s;
        Thread r, w;
        MotionSensors ms;
        synchronized (this) {
            running = false;
            s = socket;
            r = reader;
            w = writer;
            ms = sensors;
        }
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (r != null) r.interrupt();
        if (w != null) {
            w.interrupt();
            LockSupport.unpark(w);
        }
        if (ms != null) ms.quit();
    }

    /**
     * A touch change that happened at `nanos` of the monotonic clock (a MotionEvent's time);
     * 0: now, as the server gets it.
     */
    void touch(long nanos, int finger, int phase, float x, float y) {
        touch(nanos, finger, phase, x, y, 0f, 0f);
    }

    /**
     * A touch change with optional contact radius (mm) and pressure (0..1) packed into the
     * upper bytes of the finger word (wire-compatible with 0 = defaults).
     * Completely lock-free and allocation-free on the UI thread.
     */
    void touch(long nanos, int finger, int phase, float x, float y, float radiusMm, float pressure) {
        if (socket == null) return;
        int tail = tTail.get();
        int head = tHead.get();
        if (tail - head >= TOUCH_RING_CAP) return;  // never block UI thread
        int radTenths = radiusMm > 0f ? Math.max(1, Math.min(255, Math.round(radiusMm * 10f))) : 0;
        int pressU8 = pressure > 0f ? Math.max(1, Math.min(255, Math.round(pressure * 255f))) : 0;
        int packedFinger = (finger & 0xFF) | (radTenths << 8) | (pressU8 << 16);
        int idx = tail & TOUCH_RING_MASK;
        tNanos[idx] = nanos;
        tFinger[idx] = packedFinger;
        tPhase[idx] = phase;
        tX[idx] = x;
        tY[idx] = y;
        tTail.lazySet(tail + 1);
        wakeWriter();
    }

    /** Pointer movement (relative pixels, or normalized 0..1 with POINTER_ABSOLUTE) and button mask. */
    void pointer(long nanos, int buttons, int flags, float x, float y) {
        if (socket == null) return;
        byte[] raw = borrow25();
        raw[0] = TAG_POINTER;
        putLongLE(raw, 1, nanos);
        putIntLE(raw, 9, buttons);
        putIntLE(raw, 13, flags);
        putFloatLE(raw, 17, x);
        putFloatLE(raw, 21, y);
        enqueueOther(raw);
    }

    /** A motion sensor's sample (MotionSensors), taken at `nanos` of the monotonic clock. */
    void sensor(long nanos, int sensor, float x, float y, float z) {
        if (socket == null) return;
        // A stalled writer must not build a backlog of samples ahead of touches. The
        // orientation is sent only when it changes: never left out.
        if (sensor != MotionSensors.ORIENTATION && otherCount.get() > 8) return;
        byte[] raw = borrow25();
        raw[0] = TAG_SENSOR;
        putLongLE(raw, 1, nanos);
        putIntLE(raw, 9, sensor);
        putFloatLE(raw, 13, x);
        putFloatLE(raw, 17, y);
        putFloatLE(raw, 21, z);
        enqueueOther(raw);
    }

    /** Device motion: attitude x, y, z, w, rotation rate, user acceleration (hostlink.h). */
    void deviceMotion(long nanos, float[] m) {
        if (socket == null || otherCount.get() > 8) return;
        byte[] raw = borrow53();
        raw[0] = TAG_DM;
        putLongLE(raw, 1, nanos);
        int off = 9;
        for (float v : m) {
            putFloatLE(raw, off, v);
            off += 4;
        }
        putIntLE(raw, off, 0);
        enqueueOther(raw);
    }

    void key(int usage, boolean down) {
        hidKey(PAGE_CONSUMER, usage, down);
    }

    /** Sends a HID key press/release on any usage page (0x07 keyboard, 0x0C consumer). */
    void hidKey(int page, int usage, boolean down) {
        sendRaw20(KEY, page, usage, down ? 1 : 0, 0);
    }

    /** The ring/silent switch's position: at ring, or at silent. Each new server is told it. */
    void ringer(boolean ring) {
        if (ringerSet && ringer == ring) return;
        ringer = ring;
        ringerSet = true;
        sendRinger();
    }

    private void sendRinger() {  // the telephony page's Ringer key, down at ring
        sendRaw20(KEY, 0x0B, 0x2E, ringer ? 1 : 0, 0);
    }

    /** A wheel's turn (a watch's Digital Crown), in a scroll event's units. */
    void wheel(float turn) {
        wheel(turn, 0f);
    }

    void wheel(float dy, float dx) {
        sendRaw20(WHEEL, Float.floatToRawIntBits(dy), Float.floatToRawIntBits(dx), 0, 0);
    }

    private void sendRaw20(int magic, int a, int b, int c, int d) {
        if (socket == null) return;
        byte[] raw = borrow21();
        raw[0] = TAG_RAW20;
        putIntLE(raw, 1, magic);
        putIntLE(raw, 5, a);
        putIntLE(raw, 9, b);
        putIntLE(raw, 13, c);
        putIntLE(raw, 17, d);
        enqueueOther(raw);
    }

    private void enqueueOther(byte[] raw) {
        otherQueue.offer(raw);
        otherCount.incrementAndGet();
        wakeWriter();
    }

    private void wakeWriter() {
        if (writerParked.get() && writerParked.compareAndSet(true, false)) {
            Thread w = writer;
            if (w != null) LockSupport.unpark(w);
        }
    }

    private byte[] borrow21() {
        byte[] b = pool21.poll();
        if (b != null) { pool21Size.decrementAndGet(); return b; }
        return new byte[21];
    }

    private byte[] borrow25() {
        byte[] b = pool25.poll();
        if (b != null) { pool25Size.decrementAndGet(); return b; }
        return new byte[25];
    }

    private byte[] borrow53() {
        byte[] b = pool53.poll();
        if (b != null) { pool53Size.decrementAndGet(); return b; }
        return new byte[53];
    }

    private void recycleOther(byte[] buf) {
        if (buf == null) return;
        if (buf.length == 21 && pool21Size.get() < 32) {
            pool21Size.incrementAndGet();
            pool21.offer(buf);
        } else if (buf.length == 25 && pool25Size.get() < 32) {
            pool25Size.incrementAndGet();
            pool25.offer(buf);
        } else if (buf.length == 53 && pool53Size.get() < 16) {
            pool53Size.incrementAndGet();
            pool53.offer(buf);
        }
    }

    private static void putIntLE(byte[] buf, int off, int v) {
        buf[off]     = (byte) v;
        buf[off + 1] = (byte) (v >>> 8);
        buf[off + 2] = (byte) (v >>> 16);
        buf[off + 3] = (byte) (v >>> 24);
    }

    private static void putLongLE(byte[] buf, int off, long v) {
        putIntLE(buf, off, (int) v);
        putIntLE(buf, off + 4, (int) (v >>> 32));
    }

    private static long getLongLE(byte[] buf, int off) {
        long lo = (buf[off] & 0xFFL)
                | ((buf[off + 1] & 0xFFL) << 8)
                | ((buf[off + 2] & 0xFFL) << 16)
                | ((buf[off + 3] & 0xFFL) << 24);
        long hi = (buf[off + 4] & 0xFFL)
                | ((buf[off + 5] & 0xFFL) << 8)
                | ((buf[off + 6] & 0xFFL) << 16)
                | ((buf[off + 7] & 0xFFL) << 24);
        return lo | (hi << 32);
    }

    private static void putFloatLE(byte[] buf, int off, float v) {
        putIntLE(buf, off, Float.floatToRawIntBits(v));
    }

    private void readLoop() {
        ByteBuffer pixels = null;
        byte[] header = new byte[16];
        while (running) {
            boolean notified = false;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1000);
                s.setTcpNoDelay(true);
                synchronized (this) {  // a new server has no time for the touches yet
                    if (!running) break;
                    byte[] stale;
                    while ((stale = otherQueue.poll()) != null) {
                        otherCount.decrementAndGet();
                        recycleOther(stale);
                    }
                    resetGen.incrementAndGet();
                    socket = s;
                }
                wakeWriter();
                // The pictures the GPU's host shows come as its buffers (DisplayLink), not here.
                if (DisplayLink.LOADED) sendRaw20(NO_PICTURES, 1, 0, 0, 0);
                sendRinger();
                listener.onConnection(this, true);
                notified = true;
                DataInputStream in = new DataInputStream(s.getInputStream());
                while (running) {
                    in.readFully(header);
                    ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                    int magic = h.getInt(), a = h.getInt(), b = h.getInt();
                    if (magic == POWER) {
                        if (b > 0) listener.onRefreshRate(b);
                        listener.onPower(a != 0);
                    } else if (magic == BRIGHTNESS) {
                        listener.onBrightness(Math.max(0f, Math.min(1f, a / 1000f)));
                    } else if (magic == SENSOR_RATE) {
                        sensors.rate(a, b);
                    } else if (magic == FRAME && a > 0 && b > 0 && a <= 8192 && b <= 8192) {
                        int size = a * b * 4;
                        if (pixels == null || pixels.capacity() != size) pixels = ByteBuffer.allocate(size);
                        in.readFully(pixels.array(), 0, size);
                        pixels.rewind();
                        listener.onFrame(a, b, pixels);
                    } else {
                        throw new IOException("unexpected message " + Integer.toHexString(magic));
                    }
                }
            } catch (IOException e) {
                // Not running yet, or gone: try again.
            } finally {
                sensors.off();
                synchronized (this) {
                    socket = null;
                }
                if (notified) listener.onConnection(this, false);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private boolean hasPending() {
        return tHead.get() != tTail.get() || !otherQueue.isEmpty();
    }

    private static int emitTime(byte[] tx, int pos, long nanos) {
        putIntLE(tx, pos, TIME);
        putLongLE(tx, pos + 4, nanos);
        putLongLE(tx, pos + 12, 0L);
        return pos + 20;
    }

    private void writeLoop() {
        byte[] txBuf = new byte[4096];
        long lastSentTime = 0L;
        int seenGen = 0;
        while (running) {
            int gen = resetGen.get();
            if (gen != seenGen) {
                seenGen = gen;
                lastSentTime = 0L;
                // Drain stale touch samples from previous connection (otherQueue was cleared before reconnect).
                tHead.set(tTail.get());
            }

            int pos = 0;
            // Priority 1: drain all ready touch samples into one batched write.
            int head = tHead.get();
            int tail = tTail.get();
            while (head != tail && pos + 40 <= txBuf.length) {
                int idx = head & TOUCH_RING_MASK;
                long nanos = tNanos[idx];
                if (nanos != lastSentTime) {
                    pos = emitTime(txBuf, pos, nanos);
                    lastSentTime = nanos;
                }
                putIntLE(txBuf, pos, TOUCH);
                putIntLE(txBuf, pos + 4, tFinger[idx]);
                putIntLE(txBuf, pos + 8, tPhase[idx]);
                putFloatLE(txBuf, pos + 12, tX[idx]);
                putFloatLE(txBuf, pos + 16, tY[idx]);
                pos += 20;
                head++;
            }
            if (head != tHead.get()) {
                tHead.lazySet(head);
            }

            // Priority 2: drain non-touch packets (sensors, keys, wheel, control).
            while (pos + 68 <= txBuf.length) {
                byte[] raw = otherQueue.poll();
                if (raw == null) break;
                otherCount.decrementAndGet();
                byte tag = raw[0];
                if (tag == TAG_RAW20) {
                    System.arraycopy(raw, 1, txBuf, pos, 20);
                    pos += 20;
                } else if (tag == TAG_SENSOR || tag == TAG_POINTER) {
                    long nanos = getLongLE(raw, 1);
                    if (nanos != lastSentTime) {
                        pos = emitTime(txBuf, pos, nanos);
                        lastSentTime = nanos;
                    }
                    putIntLE(txBuf, pos, tag == TAG_POINTER ? POINTER : SENSOR);
                    System.arraycopy(raw, 9, txBuf, pos + 4, 16);
                    pos += 20;
                } else if (tag == TAG_DM) {
                    long nanos = getLongLE(raw, 1);
                    if (nanos != lastSentTime) {
                        pos = emitTime(txBuf, pos, nanos);
                        lastSentTime = nanos;
                    }
                    putIntLE(txBuf, pos, DEVICE_MOTION);
                    System.arraycopy(raw, 9, txBuf, pos + 4, 44);
                    pos += 48;
                }
                recycleOther(raw);
            }

            if (pos == 0) {
                writerParked.set(true);
                if (hasPending() || resetGen.get() != seenGen) {
                    writerParked.set(false);
                    continue;
                }
                LockSupport.park();
                writerParked.set(false);
                if (Thread.interrupted() && !running) return;
                continue;
            }

            Socket s = socket;
            if (s != null) {
                try {
                    OutputStream out = s.getOutputStream();
                    out.write(txBuf, 0, pos);
                    out.flush();
                } catch (IOException e) {
                    // The reader notices the broken connection and reconnects.
                }
            }
        }
    }
}
