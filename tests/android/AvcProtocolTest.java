// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** IAV1 framing and decoder bookkeeping only. No Android runtime or hardware required. */
public final class AvcProtocolTest {
    private static final byte[] IDR = {0, 0, 0, 1, 0x65, 9};
    private static final byte[] SLICE = {0, 0, 1, 0x41, 8};

    private static ByteBuffer header() {
        return ByteBuffer.allocate(1024).putInt(0x49415631).putInt(320).putInt(192)
                .putInt(2).putShort((short) 0x6742).putInt(2).putShort((short) 0x6801);
    }

    private static AvcProtocol open(ByteBuffer data) throws IOException {
        return new AvcProtocol(new DataInputStream(new ByteArrayInputStream(data.array(), 0, data.position())));
    }

    private static void sample(ByteBuffer data, int tag, byte[] unit) {
        data.putInt(unit.length).putInt(tag).put(unit);
    }

    private static void submit(AvcProtocol stream, int tag, byte[] expected) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(expected.length);
        if (stream.readSample() != expected.length || stream.putSample(bytes) != tag * 1000L ||
                !Arrays.equals(bytes.array(), expected)) throw new AssertionError("sample " + tag);
    }

    private interface Operation { void run() throws IOException; }

    // Distinguish a rejected length from reading past the end of a short test packet.
    private static void reject(String name, Class<? extends IOException> type, Operation operation) {
        try {
            operation.run();
            throw new AssertionError("accepted " + name);
        } catch (IOException e) {
            if (e.getClass() != type) throw new AssertionError(name, e);
        }
    }

    private static void videoRange() throws IOException {
        AvcProtocol stream = open(header().putInt(4, 32).putInt(8, 32));
        int chroma = stream.width * stream.height;
        byte[] pixels = new byte[chroma * 3 / 2];
        // Exercise every input level in Y, Cb and Cr, including neutral chroma.
        for (int i = 0; i < chroma; i++) pixels[i] = (byte) i;
        for (int i = 0; i < 256; i++) {
            pixels[chroma + 2 * i] = (byte) i;
            pixels[chroma + 2 * i + 1] = (byte) (255 - i);
        }
        byte[] original = pixels.clone();
        stream.toVideoRange(pixels, false);
        if (!Arrays.equals(pixels, original)) throw new AssertionError("rescaled video range");
        stream.toVideoRange(pixels, true);
        for (int i = 0; i < pixels.length; i++) {
            int span = i < chroma ? 219 : 224;
            long expected = 16 + Math.round((original[i] & 255) * span / 255.0);
            if ((pixels[i] & 255) != expected) throw new AssertionError("420v level at " + i);
        }
    }

    public static void main(String[] args) throws IOException {
        videoRange();
        ByteBuffer data = header();
        sample(data, 1, IDR);
        sample(data, 2, SLICE);
        sample(data, 3, SLICE);
        AvcProtocol stream = open(data.putInt(0));
        if (stream.width != 320 || stream.height != 192 ||
                !stream.sps.equals(ByteBuffer.wrap(new byte[]{0, 0, 0, 1, 0x67, 0x42})) ||
                !stream.pps.equals(ByteBuffer.wrap(new byte[]{0, 0, 0, 1, 0x68, 1})))
            throw new AssertionError("AVC configuration");
        submit(stream, 1, IDR);
        stream.checkReply(false, false); // presentation order may wait for more input
        reject("decode order timeout", IOException.class, () -> stream.checkReply(false, true));
        submit(stream, 2, SLICE);
        submit(stream, 3, SLICE);
        reject("early EOS", IOException.class, () -> stream.checkReply(true, false));
        reject("fractional tag", IOException.class, () -> stream.takeTag(1001));
        reject("unknown tag", IOException.class, () -> stream.takeTag(4000));
        if (stream.takeTag(1000) != 1 || !stream.awaitingLatest()) throw new AssertionError("late picture");
        reject("late output is not current", IOException.class, () -> stream.checkReply(false, true));
        if (stream.takeTag(3000) != 3 || stream.awaitingLatest()) throw new AssertionError("latest picture");
        stream.checkReply(false, true);
        reject("duplicate output", IOException.class, () -> stream.takeTag(3000));
        if (stream.readSample() != 0) throw new AssertionError("drain request");
        reject("missing EOS", IOException.class, () -> stream.checkReply(false, false));
        reject("missing frame", IOException.class, () -> stream.checkReply(true, true));
        if (stream.takeTag(2000) != 2) throw new AssertionError("delayed frame");
        stream.checkReply(true, true);
        reject("sample after drain", IOException.class, stream::readSample);

        reject("magic", IOException.class, () -> open(header().putInt(0, 0)));
        reject("odd width", IOException.class, () -> open(header().putInt(4, 319)));
        reject("odd height", IOException.class, () -> open(header().putInt(8, 193)));
        reject("huge width", IOException.class, () -> open(header().putInt(4, 1 << 30)));
        reject("long SPS", IOException.class, () -> open(header().putInt(12, 65536)));
        reject("wrong PPS", IOException.class, () -> open(header().put(22, (byte) 0x67)));
        reject("truncated PPS", EOFException.class, () -> open(header().putInt(18, 3)));
        reject("long sample", IOException.class, () -> open(header().putInt(4 * 1024 * 1024 + 1)).readSample());
        reject("unsigned size", IOException.class, () -> open(header().putInt(-1)).readSample());
        reject("truncated sample", EOFException.class, () -> open(header().putInt(5).putInt(1)).readSample());
        reject("wrong tag", IOException.class, () -> open(header().putInt(5).putInt(2)).readSample());
        reject("missing start code", IOException.class, () -> open(header().putInt(4).putInt(1).putInt(2)).readSample());
        ByteBuffer replay = header();
        sample(replay, 1, IDR);
        sample(replay, 1, SLICE);
        AvcProtocol repeated = open(replay);
        submit(repeated, 1, IDR);
        repeated.takeTag(1000);
        reject("reused input tag", IOException.class, repeated::readSample);

        ByteBuffer full = header();
        for (int i = 1; i <= 65; i++) sample(full, i, SLICE);
        AvcProtocol blocked = open(full);
        for (int i = 1; i <= 64; i++) submit(blocked, i, SLICE);
        reject("pending limit", IOException.class, () -> submit(blocked, 65, SLICE));
        System.out.println("AvcProtocol OK");
    }
}
