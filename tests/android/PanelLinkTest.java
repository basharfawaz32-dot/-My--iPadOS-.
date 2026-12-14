// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.lang.reflect.Field;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Queue;

/** Inspect queued writes before starting the socket threads. */
public final class PanelLinkTest {
    private static Field field(String name) throws Exception {
        Field f = PanelLink.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        PanelLink link = new PanelLink(null, null);
        Queue<byte[]> queue = (Queue<byte[]>) field("outgoing").get(link);
        try (Socket socket = new Socket()) {
            field("socket").set(link, socket);
            link.touch(123, 1, PanelLink.DOWN, .25f, .5f);
            link.touch(123, 2, PanelLink.DOWN, .5f, .75f);
            link.sensor(124, 3, 1, 2, 3);
            link.deviceMotion(125, new float[10]);
            link.pointer(0, 0, 0, 0, 0);
            if (queue.size() != 5) throw new AssertionError("one write per event");
            ByteBuffer b = ByteBuffer.wrap(queue.remove()).order(ByteOrder.LITTLE_ENDIAN);
            if (b.remaining() != 40 || b.getInt() != 0x4D544449 || b.getLong() != 123 ||
                    b.getLong() != 0 || b.getInt() != 0x43544449 || b.getInt() != 1 ||
                    b.getInt() != PanelLink.DOWN || b.getFloat() != .25f || b.getFloat() != .5f)
                throw new AssertionError("timestamp and first touch");
            if (queue.remove().length != 20 || queue.remove().length != 40 ||
                    queue.remove().length != 68 || queue.remove().length != 40)
                throw new AssertionError("shared time, motion or time reset");
        }
    }
}
