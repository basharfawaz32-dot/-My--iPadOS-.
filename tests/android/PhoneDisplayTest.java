// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

public final class PhoneDisplayTest {
    public static void main(String[] args) throws Exception {
        java.nio.file.Path root = java.nio.file.Files.createTempDirectory("phone-scale");
        java.nio.file.Path cache = root.resolve("private/var/containers/Shared/SystemGroup/"
                + "systemgroup.com.apple.mobilegestaltcache/Library/Caches/com.apple.MobileGestalt.plist");
        try {
            java.nio.file.Files.createDirectories(cache.getParent());
            for (int from : new int[]{0, 2, 3}) for (int to : new int[]{2, 3}) {
                java.nio.file.Files.write(cache, new byte[]{1});
                if (!PhoneDisplay.refreshScale(root.toFile(), from, to)
                        || java.nio.file.Files.exists(cache) != (from == to))
                    throw new AssertionError(from + " -> " + to);
            }
        } finally {
            for (java.nio.file.Path p = cache; p.startsWith(root); p = p.getParent())
                java.nio.file.Files.deleteIfExists(p);
        }
        if (!new PhoneDisplay(-1, 0).standard()) throw new AssertionError();
        if (!new PhoneDisplay(390, 3).mode().equals("1170x2532")) throw new AssertionError();
        if (!new PhoneDisplay(390, 2).mode().equals("780x1688")) throw new AssertionError();
        PhoneDisplay stock = new PhoneDisplay(390, 3);
        if (stock.effective(java.util.Collections.emptyList()) != null) throw new AssertionError();
        if (!stock.effective(java.util.Arrays.asList("--phone-display", stock.spec(),
                "--phone-display", "780x1688@2")).mode().equals("780x1688")) throw new AssertionError();
        try {
            stock.effective(java.util.Arrays.asList("--phone-display", "123x456@2"));
            throw new AssertionError();
        } catch (IllegalArgumentException expected) { }
        // A Pixel 9 Pro (1280 x 2856 at Max, 960 x 2142 at High): iOS as tall as its screen.
        for (int[] screen : new int[][]{{1280, 2856}, {960, 2142}, {2856, 1280}}) {
            PhoneDisplay pixel = new PhoneDisplay(390, 3, screen[0], screen[1]);
            if (!pixel.mode().equals("1170x2610") || pixel.standard()) throw new AssertionError(pixel.mode());
            if (pixel.effective(java.util.Collections.emptyList()) != pixel) throw new AssertionError();
            PhoneDisplay back = PhoneDisplay.parse(pixel.spec());
            if (back == null || !back.mode().equals(pixel.mode()) || back.scale != 3) throw new AssertionError();
            // Off by at most a pixel of the screen's from its shape.
            float scaled = (float) pixel.height * 1280 / pixel.width;
            if (Math.abs(scaled - 2856) > 1) throw new AssertionError(scaled);
        }
        // The iPhone's own shape stays standard; a wider screen keeps it, a far taller one stops at 12:5.
        if (!new PhoneDisplay(390, 3, 1170, 2532).standard()) throw new AssertionError();
        if (!new PhoneDisplay(390, 3, 1080, 1920).standard()) throw new AssertionError();
        if (!new PhoneDisplay(390, 3, 1080, 2340).standard()) throw new AssertionError();  // 19.5:9
        if (!new PhoneDisplay(390, 3, 1080, 2400).mode().equals("1170x2598")) throw new AssertionError();  // 20:9
        if (!new PhoneDisplay(390, 3, 1080, 3000).mode().equals("1170x2808")) throw new AssertionError();
        if (PhoneDisplay.parse("1170x2814@3") != null || PhoneDisplay.parse("1170x2529@3") != null
                || PhoneDisplay.parse("1170x2613@3") != null || PhoneDisplay.parse(" 1170x2610@3") != null)
            throw new AssertionError();
        for (String odd : new String[]{"1170x 2610@3", "1170x2610@+3", "01170x2610@3", "1170x02610@3",
                "+1170x2610@3", "1170x2610@3 ", "1170x-2610@3", "1170X2610@3"})
            if (PhoneDisplay.parse(odd) != null) throw new AssertionError(odd);
        // An explicit --panel in ikernel.args keeps its geometry where the display only follows the screen.
        PhoneDisplay pixel = new PhoneDisplay(390, 3, 1280, 2856);
        if (pixel.effective(java.util.Arrays.asList("--panel", "1080x2400@420")) != null) throw new AssertionError();
        if (new PhoneDisplay(346, 3, 1280, 2856).effective(java.util.Arrays.asList("--panel", "1080x2400")) == null)
            throw new AssertionError();  // a chosen interface size still applies, as before
        if (!pixel.effective(java.util.Arrays.asList("--panel", "1080x2400", "--phone-display", "1170x2610@3"))
                .mode().equals("1170x2610")) throw new AssertionError();
        for (int w : PhoneDisplay.WIDTHS) {
            for (int s = 2; s <= 3; s++) {
                PhoneDisplay tall = new PhoneDisplay(w, s, 1280, 2856);
                PhoneDisplay back = PhoneDisplay.parse(tall.spec());
                if (back == null || !back.spec().equals(tall.spec())) throw new AssertionError(tall.spec());
                System.out.println(tall.spec());
            }
        }
        for (int w : PhoneDisplay.WIDTHS) {

            PhoneDisplay fast = new PhoneDisplay(w, 2), full = new PhoneDisplay(w, 3);
            if (fast.height * 3 != full.height * 2 || fast.width * 3 != full.width * 2
                    || full.height % 2 != 0 || full.width % 2 != 0) throw new AssertionError(w);
            for (boolean saving : new boolean[]{false, true}) {
                PhoneDisplay auto = new PhoneDisplay(w, PhoneDisplay.AUTO, saving);
                if (auto.quality != PhoneDisplay.AUTO || !auto.spec().equals((saving ? fast : full).spec()))
                    throw new AssertionError(auto.spec());
                if (!new PhoneDisplay(w, 3, saving).spec().equals(full.spec())
                        || !new PhoneDisplay(w, 2, saving).spec().equals(fast.spec()))
                    throw new AssertionError("manual");
                if (auto.effective(java.util.Arrays.asList("--panel", "1170x2532@460")) != null)
                    throw new AssertionError("explicit panel");
                PhoneDisplay forced = saving ? full : fast;
                if (!auto.effective(java.util.Arrays.asList("--phone-display", forced.spec()))
                        .spec().equals(forced.spec())) throw new AssertionError("override");
                if ((auto.effective(java.util.Collections.emptyList()) == null) != (w == 390 && !saving))
                    throw new AssertionError("standard");
            }
            for (PhoneDisplay p : new PhoneDisplay[]{fast, full})
                System.out.println(p.mode() + "@" + p.scale);
        }
    }
}
