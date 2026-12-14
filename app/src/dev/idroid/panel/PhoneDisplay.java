// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/**
 * The phone's logical size and the pixels drawn per point, fixed for one boot.
 *
 * The width is the interface size chosen in the settings; the height follows this screen's
 * shape, so that iOS fills it edge to edge rather than being boxed into the iPhone's 390 x 844
 * with bars above and below (a Pixel 9 Pro, 1280 x 2856, takes 390 x 870). Never shorter than
 * the iPhone's own shape, whose Face ID layouts the firmware was made for (a wider screen keeps
 * that and bars at its sides), and never taller than 12:5 (ikernel's identity.cpp checks the same).
 */
final class PhoneDisplay {
    static final String PREFS = "phone-display", WIDTH = "points", SCALE = "scale";
    static final int AUTO = -1;
    static final int[] WIDTHS = {320, 346, 390, 460, 520};
    final int points, quality, scale, heightPoints, width, height;

    /** The iPhone's own shape (no screen to follow). */
    PhoneDisplay(int requested, int quality) {
        this(requested, quality, false);
    }

    PhoneDisplay(int requested, int quality, boolean saving) {
        this(requested, quality, saving, 0, 0);
    }

    PhoneDisplay(int requested, int quality, int screenWidth, int screenHeight) {
        this(requested, quality, false, screenWidth, screenHeight);
    }

    /**
     * As tall as a screen of screenWidth x screenHeight pixels takes it (either orientation; 0
     * for the iPhone's own shape). Quality AUTO draws at 2x while saving (Battery Saver), else 3x.
     */
    PhoneDisplay(int requested, int quality, boolean saving, int screenWidth, int screenHeight) {
        int valid = 390;
        for (int w : WIDTHS) if (w == requested) valid = w;
        int shortSide = Math.min(screenWidth, screenHeight), longSide = Math.max(screenWidth, screenHeight);
        int hp = stockHeight(valid);
        if (shortSide > 0) {
            // Even in points, so both backing scales have the same layout and even pixels.
            hp = 2 * Math.round(valid * ((float) longSide / shortSide) / 2f);
            hp = Math.max(stockHeight(valid), Math.min(maxHeight(valid), hp));
            // A screen within a point of the iPhone's shape (19.5:9, most phones) keeps it: a
            // pixel or two of bar is not worth a display other than the firmware's own.
            if (hp - stockHeight(valid) <= 2) hp = stockHeight(valid);
        }
        points = valid;
        this.quality = quality == AUTO || quality == 2 ? quality : 3;
        scale = this.quality == AUTO ? (saving ? 2 : 3) : this.quality;
        heightPoints = hp;
        width = points * scale;
        height = heightPoints * scale;
    }

    /** Exactly these, already checked (parse). */
    private PhoneDisplay(int points, int scale, int heightPoints) {
        this.points = points;
        this.quality = scale;
        this.scale = scale;
        this.heightPoints = heightPoints;
        width = points * scale;
        height = heightPoints * scale;
    }

    /** The iPhone 13's shape (390 x 844) at this width, rounded in points to an even number. */
    static int stockHeight(int points) {
        return 2 * Math.round(points * 422f / 390f);
    }

    /** The tallest height in points taken at this width: 12:5, even. */
    static int maxHeight(int points) {
        return points * 6 / 5 * 2;
    }

    String spec() { return mode() + "@" + scale; }

    /**
     * The display ikernel.args asks for (its last --phone-display), else this one; null for the
     * standard one, and where ikernel.args gives its own --panel (which ikernel would otherwise
     * replace with this) for one the settings leave to the boot: AUTO quality, or the default
     * size and quality, whose shape only follows the screen.
     */
    PhoneDisplay effective(java.util.List<String> args) {
        int i = args.lastIndexOf("--phone-display");
        if (i < 0 && args.contains("--panel") && (quality == AUTO || (points == 390 && quality == 3))) return null;
        if (i < 0) return standard() ? null : this;
        PhoneDisplay asked = i + 1 < args.size() ? parse(args.get(i + 1)) : null;
        if (asked == null) throw new IllegalArgumentException("Invalid --phone-display");
        return asked;
    }

    /**
     * A spec exactly as spec() writes it, WxH@SCALE (no signs, spaces or leading zeros), if it
     * is one ikernel takes; null otherwise. identity.cpp's configure_display takes the same.
     */
    static PhoneDisplay parse(String spec) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("([1-9]\\d{0,4})x([1-9]\\d{0,4})@([23])").matcher(spec);
        if (!m.matches()) return null;
        int w = Integer.parseInt(m.group(1)), h = Integer.parseInt(m.group(2)), s = Integer.parseInt(m.group(3));
        if (w % s != 0 || h % s != 0) return null;
        int points = w / s, hp = h / s;
        boolean offered = false;
        for (int p : WIDTHS) if (p == points) offered = true;
        if (!offered || hp % 2 != 0 || hp < stockHeight(points) || hp > maxHeight(points)) return null;
        return new PhoneDisplay(points, s, hp);
    }

    // MobileGestalt saves the scale from /chosen across boots, even when the panel
    // has changed. Drop just its generated cache before launchd starts any clients.
    static boolean refreshScale(java.io.File root, int previous, int scale) {
        if (previous == scale) return true;
        java.io.File cache = new java.io.File(root, "private/var/containers/Shared/SystemGroup/"
                + "systemgroup.com.apple.mobilegestaltcache/Library/Caches/com.apple.MobileGestalt.plist");
        return cache.delete() || !cache.exists();
    }

    boolean standard() { return points == 390 && scale == 3 && heightPoints == stockHeight(390); }
    String mode() { return width + "x" + height; }
}
