// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Just enough of property lists to add one key to an app's Info.plist (which the firmware keeps
 * as a binary plist): reads a binary or an XML one, and writes an XML one, which iOS reads as
 * well. Used to tag the built-in App Store as hidden (StoreGuest).
 */
final class PlistTools {
    private PlistTools() { }

    /** `plist` with SBAppTags = ["hidden"], as XML; null if it cannot be read, or already has the key. */
    static byte[] hidden(byte[] plist) {
        try {
            String xml;
            if (plist.length > 8 && new String(plist, 0, 6, StandardCharsets.ISO_8859_1).equals("bplist")) {
                Object root = new Binary(plist).read();
                if (!(root instanceof Map)) return null;
                @SuppressWarnings("unchecked") Map<String, Object> dict = (Map<String, Object>) root;
                if (dict.containsKey("SBAppTags")) return null;
                List<Object> tags = new ArrayList<>();
                tags.add("hidden");
                dict.put("SBAppTags", tags);
                StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                        + "<plist version=\"1.0\">\n");
                write(sb, dict);
                sb.append("</plist>\n");
                xml = sb.toString();
            } else {
                xml = new String(plist, StandardCharsets.UTF_8);
                if (xml.contains("SBAppTags")) return null;
                int end = xml.lastIndexOf("</dict>");
                if (end < 0 || !xml.contains("<plist")) return null;
                xml = xml.substring(0, end) + "<key>SBAppTags</key><array><string>hidden</string></array>\n"
                        + xml.substring(end);
            }
            return xml.getBytes(StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * `plist` with every string equal to `from` replaced by `to`, as XML; null if there is none
     * to replace or it cannot be read. For SpringBoard's icon layout (StoreGuest).
     */
    static byte[] replaceString(byte[] plist, String from, String to) {
        try {
            String xml;
            if (plist.length > 8 && new String(plist, 0, 6, StandardCharsets.ISO_8859_1).equals("bplist")) {
                Object root = new Binary(plist).read();
                int[] n = new int[1];
                root = swap(root, from, to, n);
                if (n[0] == 0) return null;
                StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                        + "<plist version=\"1.0\">\n");
                write(sb, root);
                sb.append("</plist>\n");
                xml = sb.toString();
            } else {
                xml = new String(plist, StandardCharsets.UTF_8);
                String a = "<string>" + esc(from) + "</string>";
                if (!xml.contains(a)) return null;
                xml = xml.replace(a, "<string>" + esc(to) + "</string>");
            }
            return xml.getBytes(StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Object swap(Object o, String from, String to, int[] n) {
        if (o instanceof Map) {
            for (Map.Entry<Object, Object> e : ((Map<Object, Object>) o).entrySet())
                e.setValue(swap(e.getValue(), from, to, n));
            return o;
        }
        if (o instanceof List) {
            List<Object> l = (List<Object>) o;
            for (int i = 0; i < l.size(); i++) l.set(i, swap(l.get(i), from, to, n));
            return o;
        }
        if (o instanceof String && o.equals(from)) { n[0]++; return to; }
        return o;
    }

    // ---- XML out ----

    private static void write(StringBuilder sb, Object o) {
        if (o instanceof Map) {
            sb.append("<dict>");
            for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                sb.append("<key>").append(esc(String.valueOf(e.getKey()))).append("</key>");
                write(sb, e.getValue());
            }
            sb.append("</dict>\n");
        } else if (o instanceof List) {
            sb.append("<array>");
            for (Object x : (List<?>) o) write(sb, x);
            sb.append("</array>");
        } else if (o instanceof Boolean) {
            sb.append(((Boolean) o) ? "<true/>" : "<false/>");
        } else if (o instanceof Long) {
            sb.append("<integer>").append(o).append("</integer>");
        } else if (o instanceof Double) {
            sb.append("<real>").append(o).append("</real>");
        } else if (o instanceof byte[]) {
            sb.append("<data>").append(java.util.Base64.getEncoder().encodeToString((byte[]) o)).append("</data>");
        } else if (o instanceof java.util.Date) {
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.ROOT);
            f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            sb.append("<date>").append(f.format((java.util.Date) o)).append("</date>");
        } else {
            sb.append("<string>").append(esc(String.valueOf(o))).append("</string>");
        }
    }

    private static String esc(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '<') sb.append("&lt;");
            else if (c == '>') sb.append("&gt;");
            else if (c == '&') sb.append("&amp;");
            else if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') continue;
            else sb.append(c);
        }
        return sb.toString();
    }

    // ---- binary in ----

    private static final class Binary {
        private final byte[] b;
        private final int offsetSize, refSize, count;
        private final long top, table;

        Binary(byte[] b) throws IOException {
            this.b = b;
            if (b.length < 40) throw new IOException("short");
            int t = b.length - 32;
            offsetSize = b[t + 6] & 0xFF;
            refSize = b[t + 7] & 0xFF;
            long n = uint(t + 8, 8), root = uint(t + 16, 8);
            table = uint(t + 24, 8);
            if (n > 1_000_000 || offsetSize < 1 || offsetSize > 8 || refSize < 1 || refSize > 8
                    || table + n * offsetSize > t) throw new IOException("bad trailer");
            count = (int) n;
            top = root;
        }

        Object read() throws IOException { return object(top, 0); }

        private long uint(long pos, int size) {
            long v = 0;
            for (int i = 0; i < size; i++) v = v << 8 | (b[(int) pos + i] & 0xFF);
            return v;
        }

        private Object object(long ref, int depth) throws IOException {
            if (depth > 64 || ref < 0 || ref >= count) throw new IOException("bad reference");
            int pos = (int) uint(table + ref * offsetSize, offsetSize);
            int marker = b[pos] & 0xFF, type = marker >> 4, low = marker & 0xF;
            switch (type) {
                case 0x0:
                    if (low == 8) return Boolean.FALSE;
                    if (low == 9) return Boolean.TRUE;
                    return "";
                case 0x1: return Long.valueOf(uint(pos + 1, 1 << low));
                case 0x2: {
                    int size = 1 << low;
                    return Double.valueOf(size == 4 ? Float.intBitsToFloat((int) uint(pos + 1, 4))
                            : Double.longBitsToDouble(uint(pos + 1, 8)));
                }
                case 0x3: return new java.util.Date(978307200000L + (long) (Double.longBitsToDouble(uint(pos + 1, 8)) * 1000));
                default: break;
            }
            int[] at = {pos + 1};
            long len = low;
            if (low == 0xF) {
                int m = b[at[0]] & 0xFF;
                int size = 1 << (m & 0xF);
                len = uint(at[0] + 1, size);
                at[0] += 1 + size;
            }
            if (len < 0 || len > b.length) throw new IOException("bad length");
            int n = (int) len;
            switch (type) {
                case 0x4: {
                    byte[] data = new byte[n];
                    System.arraycopy(b, at[0], data, 0, n);
                    return data;
                }
                case 0x5: return new String(b, at[0], n, StandardCharsets.US_ASCII);
                case 0x6: return new String(b, at[0], n * 2, StandardCharsets.UTF_16BE);
                case 0x8: return Long.valueOf(uint(at[0], n + 1));
                case 0xA: {
                    List<Object> list = new ArrayList<>();
                    for (int i = 0; i < n; i++) list.add(object(uint(at[0] + (long) i * refSize, refSize), depth + 1));
                    return list;
                }
                case 0xD: {
                    Map<String, Object> map = new LinkedHashMap<>();
                    for (int i = 0; i < n; i++) {
                        Object k = object(uint(at[0] + (long) i * refSize, refSize), depth + 1);
                        Object v = object(uint(at[0] + (long) (n + i) * refSize, refSize), depth + 1);
                        map.put(String.valueOf(k), v);
                    }
                    return map;
                }
                default: throw new IOException("unsupported type " + type);
            }
        }
    }
}
