// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.LinkedBlockingQueue;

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
    private static final int TOUCH = 0x43544449;  // 'IDTC'
    private static final int KEY = 0x594B4449;    // 'IDKY'
    private static final int WHEEL = 0x52434449;  // 'IDCR'
    private static final int TIME = 0x4D544449;   // 'IDTM'
    private static final int NO_PICTURES = 0x504E4449;  // 'IDNP'
    private static final int SENSOR_RATE = 0x52534449;  // 'IDSR'
    private static final int SENSOR = 0x4E534449;       // 'IDSN'
    private static final int DEVICE_MOTION = 0x4D444449;  // 'IDDM'

    static final int DOWN = 0, MOVE = 1, UP = 2, CANCEL = 3;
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
        void onConnection(PanelLink source, boolean connected);
    }

    private final Listener listener;
    private final android.content.Context context;
    private MotionSensors sensors;
    private final LinkedBlockingQueue<byte[]> outgoing = new LinkedBlockingQueue<>(1024);
    private volatile boolean running = true;
    private boolean started;
    private int port = PORT;
    private volatile Socket socket;
    private long touchTime;  // the time the server has for the touches and samples that follow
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
        if (w != null) w.interrupt();
        if (ms != null) ms.quit();
    }

    /**
     * A touch change that happened at `nanos` of the monotonic clock (a MotionEvent's time);
     * 0: now, as the server gets it.
     */
    synchronized void touch(long nanos, int finger, int phase, float x, float y) {
        time(nanos);
        send(packet20(TOUCH, finger, phase, Float.floatToRawIntBits(x), Float.floatToRawIntBits(y)));
    }

    /** A motion sensor's sample (MotionSensors), taken at `nanos` of the monotonic clock. */
    synchronized void sensor(long nanos, int sensor, float x, float y, float z) {
        // A stalled writer must not build a backlog of samples ahead of touches. The
        // orientation is sent only when it changes: never left out.
        if (sensor != MotionSensors.ORIENTATION && outgoing.size() > 8) return;
        time(nanos);
        send(packet20(SENSOR, sensor, Float.floatToRawIntBits(x), Float.floatToRawIntBits(y),
                Float.floatToRawIntBits(z)));
    }

    /** Device motion: attitude x, y, z, w, rotation rate, user acceleration (hostlink.h). */
    synchronized void deviceMotion(long nanos, float[] m) {
        if (outgoing.size() > 8) return;
        time(nanos);
        byte[] p = new byte[48];
        putIntLE(p, 0, DEVICE_MOTION);
        for (int i = 0; i < m.length; ++i) putIntLE(p, 4 + i * 4, Float.floatToRawIntBits(m[i]));
        send(p);
    }

    private void time(long nanos) {
        if (nanos != touchTime) {
            touchTime = nanos;
            byte[] p = new byte[20];
            putIntLE(p, 0, TIME);
            putLongLE(p, 4, nanos);
            send(p);
        }
    }

    void key(int usage, boolean down) {
        hidKey(PAGE_CONSUMER, usage, down);
    }

    /** Sends a HID key press/release on any usage page (0x07 keyboard, 0x0C consumer). */
    void hidKey(int page, int usage, boolean down) {
        send(packet20(KEY, page, usage, down ? 1 : 0, 0));
    }

    /** The ring/silent switch's position: at ring, or at silent. Each new server is told it. */
    void ringer(boolean ring) {
        if (ringerSet && ringer == ring) return;
        ringer = ring;
        ringerSet = true;
        sendRinger();
    }

    private void sendRinger() {  // the telephony page's Ringer key, down at ring
        send(packet20(KEY, 0x0B, 0x2E, ringer ? 1 : 0, 0));
    }

    /** A wheel's turn (a watch's Digital Crown), in a scroll event's units: positive scrolls down. */
    void wheel(float turn) {
        send(packet20(WHEEL, Float.floatToRawIntBits(turn), 0, 0, 0));
    }

    private static byte[] packet20(int magic, int w0, int w1, int w2, int w3) {
        byte[] p = new byte[20];
        putIntLE(p, 0, magic);
        putIntLE(p, 4, w0);
        putIntLE(p, 8, w1);
        putIntLE(p, 12, w2);
        putIntLE(p, 16, w3);
        return p;
    }

    private static void putIntLE(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }

    private static void putLongLE(byte[] b, int off, long v) {
        putIntLE(b, off, (int) v);
        putIntLE(b, off + 4, (int) (v >>> 32));
    }

    private void send(byte[] packet) {
        if (socket != null) outgoing.offer(packet);
    }

    private void readLoop() {
        ByteBuffer pixels = null;
        byte[] header = new byte[16];
        ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        while (running) {
            boolean notified = false;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1000);
                s.setTcpNoDelay(true);
                synchronized (this) {  // a new server has no time for the touches yet
                    if (!running) break;
                    outgoing.clear();
                    touchTime = 0;
                    socket = s;
                }
                // The pictures the GPU's host shows come as its buffers (DisplayLink), not here.
                if (DisplayLink.LOADED) send(packet20(NO_PICTURES, 1, 0, 0, 0));
                sendRinger();
                listener.onConnection(this, true);
                notified = true;
                DataInputStream in = new DataInputStream(s.getInputStream());
                while (running) {
                    in.readFully(header);
                    h.clear();
                    int magic = h.getInt(), a = h.getInt(), b = h.getInt();
                    if (magic == POWER) {
                        if (b > 0) listener.onRefreshRate(b);
                        listener.onPower(a != 0);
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

    private void writeLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        byte[] batch = new byte[2048];
        while (running) {
            try {
                byte[] packet = outgoing.take();
                Socket s = socket;
                if (s == null) continue;
                OutputStream out = s.getOutputStream();
                int len = 0;
                while (packet != null) {
                    if (packet.length > batch.length - len) {
                        if (len > 0) {
                            out.write(batch, 0, len);
                            len = 0;
                        }
                        if (packet.length > batch.length) {
                            out.write(packet);
                            packet = outgoing.poll();
                            continue;
                        }
                    }
                    System.arraycopy(packet, 0, batch, len, packet.length);
                    len += packet.length;
                    if (socket != s) break;
                    packet = outgoing.poll();
                }
                if (len > 0 && socket == s) out.write(batch, 0, len);
                out.flush();
            } catch (InterruptedException e) {
                return;
            } catch (IOException e) {
                // The reader notices the broken connection and reconnects.
            }
        }
    }
}
