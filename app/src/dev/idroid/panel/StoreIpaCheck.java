// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Whether an IPA is encrypted by the App Store, before it is downloaded in full into iOS:
 * the executable's Mach-O header says (LC_ENCRYPTION_INFO's cryptid is not 0). iOS's installer
 * refuses those too; this says so first, so that the store can take the Android app instead.
 * An executable this cannot find reads as not encrypted: iOS decides then.
 */
final class StoreIpaCheck {
    private static final int LC_ENCRYPTION_INFO = 0x21, LC_ENCRYPTION_INFO_64 = 0x2C;
    private static final int WINDOW = 64 * 1024;

    private StoreIpaCheck() { }

    static boolean encrypted(File ipa) throws IOException {
        try (ZipFile zip = new ZipFile(ipa)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String[] parts = e.getName().split("/");
                if (e.isDirectory() || parts.length != 3 || !parts[0].equals("Payload")
                        || !parts[1].endsWith(".app") || parts[2].indexOf('.') >= 0
                        || e.getSize() < 4096) continue;
                try (InputStream in = zip.getInputStream(e)) {
                    if (machOEncrypted(in)) return true;
                }
            }
        }
        return false;
    }

    private static boolean machOEncrypted(InputStream in) throws IOException {
        byte[] head = new byte[WINDOW];
        int n = fill(in, head, 0, head.length);
        if (n < 32) return false;
        int b0 = head[0] & 0xFF, b1 = head[1] & 0xFF;
        if ((b0 == 0xCF || b0 == 0xCE) && b1 == 0xFA) return thin(head, 0, n);
        if (b0 == 0xCA && b1 == 0xFE && (head[2] & 0xFF) == 0xBA && (head[3] & 0xFF) == 0xBE) {
            // A fat file: its slices, in the order of the file.
            int count = Math.min(be32(head, 4), 8);
            List<long[]> slices = new ArrayList<>();
            for (int i = 0; i < count && 8 + 20 * i + 20 <= n; i++)
                slices.add(new long[] {be32(head, 8 + 20 * i + 8) & 0xFFFFFFFFL});
            Collections.sort(slices, (x, y) -> Long.compare(x[0], y[0]));
            long at = n;
            for (long[] s : slices) {
                long off = s[0];
                if (off < at) {  // inside the window already
                    if (off + 32 <= n && thin(head, (int) off, n)) return true;
                    continue;
                }
                long skip = off - at;
                while (skip > 0) {
                    long k = in.skip(skip);
                    if (k <= 0) return false;
                    skip -= k;
                }
                byte[] slice = new byte[WINDOW];
                int m = fill(in, slice, 0, slice.length);
                at = off + m;
                if (m >= 32 && thin(slice, 0, m)) return true;
            }
        }
        return false;
    }

    /** One slice: its load commands, looking for an encryption command with cryptid not 0. */
    private static boolean thin(byte[] b, int base, int len) {
        boolean is64 = (b[base] & 0xFF) == 0xCF;
        int count = le32(b, base + 16);
        int off = base + (is64 ? 32 : 28);
        for (int i = 0; i < count && i < 1000; i++) {
            if (off + 8 > len) return false;
            int cmd = le32(b, off), size = le32(b, off + 4);
            if (size < 8) return false;
            if ((cmd == LC_ENCRYPTION_INFO || cmd == LC_ENCRYPTION_INFO_64) && off + 20 <= len)
                return le32(b, off + 16) != 0;
            off += size;
        }
        return false;
    }

    private static int fill(InputStream in, byte[] b, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int k = in.read(b, off + total, len - total);
            if (k < 0) break;
            total += k;
        }
        return total;
    }

    private static int le32(byte[] b, int o) {
        return (b[o] & 0xFF) | (b[o + 1] & 0xFF) << 8 | (b[o + 2] & 0xFF) << 16 | (b[o + 3] & 0xFF) << 24;
    }

    private static int be32(byte[] b, int o) {
        return (b[o] & 0xFF) << 24 | (b[o + 1] & 0xFF) << 16 | (b[o + 2] & 0xFF) << 8 | (b[o + 3] & 0xFF);
    }
}
