// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashSet;

/** Per-connection IAV1 framing. All integers are big-endian unsigned 32-bit words. */
final class AvcProtocol {
    private static final int MAX_SAMPLE = 4 * 1024 * 1024;
    private static final int MAX_PENDING = 64;
    private static final byte[] VIDEO_Y = videoLevels(235);
    private static final byte[] VIDEO_UV = videoLevels(240);
    final int width, height;
    final ByteBuffer sps, pps;
    private final DataInputStream in;
    private final HashSet<Long> pending = new HashSet<>();
    private byte[] data = new byte[0];
    private int size = -1; // -1 between samples, 0 after the drain request
    private long submitted;

    private static byte[] videoLevels(int peak) {
        byte[] table = new byte[256];
        for (int i = 0; i < table.length; i++) table[i] = (byte) (16 + (i * (peak - 16) + 127) / 255);
        return table;
    }

    // The guest always publishes 420v. Only rescale explicitly full-range decoder output.
    void toVideoRange(byte[] nv12, boolean fullRange) {
        if (!fullRange) return;
        int chroma = width * height;
        for (int i = 0; i < chroma; i++) nv12[i] = VIDEO_Y[nv12[i] & 255];
        for (int i = chroma; i < nv12.length; i++) nv12[i] = VIDEO_UV[nv12[i] & 255];
    }

    AvcProtocol(DataInputStream in) throws IOException {
        this.in = in;
        if (in.readInt() != 0x49415631) throw new IOException("Bad IAV1 header");
        width = in.readInt();
        height = in.readInt();
        if (width <= 0 || height <= 0 || ((width | height) & 1) != 0 ||
                width > 4096 || height > 4096 || width * height > 4096 * 2304)
            throw new IOException("Bad dimensions");
        sps = parameter(7);
        pps = parameter(8);
    }

    // Only the parameter sets arrive without Annex B start codes.
    private ByteBuffer parameter(int type) throws IOException {
        int length = in.readInt();
        if (length < 2 || length > 65535) throw new IOException("Bad parameter size");
        byte[] bytes = new byte[4 + length];
        bytes[3] = 1;
        in.readFully(bytes, 4, length);
        if ((bytes[4] & 0x9f) != type) throw new IOException("Bad parameter type");
        return ByteBuffer.wrap(bytes);
    }

    int readSample() throws IOException {
        if (size != -1) throw new IOException("Unexpected AVC request");
        size = in.readInt();
        if (size == 0) return 0; // no tag or payload
        if (size < 4 || size > MAX_SAMPLE) throw new IOException("Bad access unit size");
        if (Integer.toUnsignedLong(in.readInt()) != submitted + 1) throw new IOException("Bad input tag");
        if (size > data.length) data = new byte[Math.min(MAX_SAMPLE, size * 2)];
        in.readFully(data, 0, size);
        if (data[0] != 0 || data[1] != 0 ||
                !(data[2] == 1 || (size >= 5 && data[2] == 0 && data[3] == 1)))
            throw new IOException("Expected Annex B access unit");
        return size;
    }

    // The decoder can return older frames while we wait for an input buffer. Register
    // the new tag only once the buffer is available.
    long putSample(ByteBuffer buffer) throws IOException {
        if (size <= 0 || buffer == null || size > buffer.remaining() || pending.size() >= MAX_PENDING)
            throw new IOException("Decoder capacity exceeded");
        buffer.put(data, 0, size);
        size = -1;
        long pts = ++submitted * 1000;
        pending.add(pts);
        return pts;
    }

    long submitted() { return submitted; }

    // 旧帧迟到时仍要等当前请求的帧，播放器可能在回调前不再送包。
    boolean awaitingLatest() { return pending.contains(submitted * 1000); }

    int takeTag(long pts) throws IOException {
        // B 帧可能改变输出顺序，按原时间戳找回 tag，禁止重复回传。
        if (!pending.remove(pts)) throw new IOException("Unmatched output timestamp");
        return (int) (pts / 1000);
    }

    void checkReply(boolean outputEos, boolean decodeOrder) throws IOException {
        // 按解码顺序出帧时，空回复会让等待回调的播放器和等下一包的线程相互等待。
        if (decodeOrder && size != 0 && awaitingLatest())
            throw new IOException("Timed out waiting for the current AVC picture");
        if (outputEos != (size == 0) || (outputEos && !pending.isEmpty()))
            throw new IOException("Incomplete AVC drain");
    }
}
