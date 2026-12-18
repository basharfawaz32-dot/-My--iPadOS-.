// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;

/**
 * The App Store of this project (guest/appstore, scripts/build-appstore.sh) in the root: put
 * into iOS's install inbox (as the Assistant is, Installer), with the built-in App Store's icon
 * images, and the built-in app tagged hidden so that SpringBoard leaves its icon out and ours,
 * called App Store too, is the one on the Home Screen. Where the package carries no store
 * (assets/appstore), nothing here does anything and the built-in one stays.
 */
final class StoreGuest {
    private static final String TAG = "iDroid";
    private static final String APP = "GuestAppStore.app";
    private static final String BUNDLED = "assets/appstore/Payload/" + APP + "/";
    private static final String MARKER = ".guestappstore";

    private StoreGuest() { }

    private static final String APPLE_ID = "com.apple.AppStore";
    private static final String OURS_ID = "dev.idroid.appstore";

    /** At every boot of an iPad's system, before the guest starts; harmless to repeat. */
    static void prepare(Context c, File root) {
        StringBuilder log = new StringBuilder();
        File home = null;
        try {
            if (!bundled(c)) return;
            Device device = Device.current(c);
            home = device.home(c);
            SharedPreferences prefs = c.getSharedPreferences("store", Context.MODE_PRIVATE);
            @SuppressWarnings("deprecation")
            long version = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionCode;
            File apple = findApple(root, log);
            File inbox = new InstallJobs(home).inbox;
            boolean there = installed(root);
            boolean wait = pending(inbox);
            log.append("version=").append(version).append(" installed=").append(there)
               .append(" pending=").append(wait).append(" staged=")
               .append(prefs.getLong("appstore_staged", -1)).append('\n');
            if ((!there || prefs.getLong("appstore_staged", -1) != version) && !wait) {
                if (stage(c, home, inbox, apple, log)) prefs.edit().putLong("appstore_staged", version).apply();
                wait = true;
            }
            if (apple != null) {
                try { hide(apple, log); } catch (IOException e) { log.append("hide failed: ").append(e).append('\n'); }
            }
            // Ours takes the place of the built-in one on the Home Screen and in the Dock.
            if (there || wait) swapLayout(root, log);
        } catch (IOException | RuntimeException | android.content.pm.PackageManager.NameNotFoundException e) {
            Log.w(TAG, "cannot prepare the App Store", e);
            log.append("error: ").append(e).append('\n');
        } finally {
            if (home != null) try {
                Files.write(new File(home, "store-guest.log").toPath(), log.toString().getBytes("UTF-8"));
            } catch (IOException e) {
                Log.w(TAG, "no store log", e);
            }
        }
    }

    /** The built-in App Store: by its usual places first, then by looking for its identifier. */
    private static File findApple(File root, StringBuilder log) {
        File f = first(root, "Applications/AppStore.app", "System/Applications/AppStore.app");
        if (f == null) {
            String[] parents = {"Applications", "System/Applications", "private/var/containers/Bundle/Application"};
            outer:
            for (String parent : parents) {
                File[] dirs = new File(root, parent).listFiles();
                if (dirs == null) continue;
                for (File d : dirs) {
                    File[] cand = d.getName().endsWith(".app") ? new File[]{d} : d.listFiles();
                    if (cand == null) continue;
                    for (File a : cand) {
                        File info = new File(a, "Info.plist");
                        if (!a.getName().endsWith(".app") || !info.isFile() || info.length() > (1 << 20)) continue;
                        try {
                            if (contains(info, APPLE_ID)) { f = a; break outer; }
                        } catch (IOException ignored) { }
                    }
                }
            }
        }
        log.append("apple=").append(f == null ? "NOT FOUND" : f.getAbsolutePath()).append('\n');
        if (f != null) {
            File[] files = f.listFiles();
            if (files != null) {
                java.util.Arrays.sort(files);
                int n = 0;
                for (File x : files) {
                    if (n++ >= 80) break;
                    log.append("  ").append(x.getName()).append(' ').append(x.length()).append('\n');
                }
            }
        } else {
            for (String d : new String[]{"", "Applications", "System/Applications", "private/var/containers/Bundle/Application"}) {
                String[] names = new File(root, d).list();
                log.append("ls /").append(d).append(": ").append(names == null ? "-" : java.util.Arrays.toString(
                        names.length > 40 ? java.util.Arrays.copyOf(names, 40) : names)).append('\n');
            }
        }
        return f;
    }

    private static boolean contains(File f, String needle) throws IOException {
        String text = new String(Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.ISO_8859_1);
        return text.contains(needle);
    }

    /** SpringBoard's saved layout: the built-in App Store's place goes to ours. */
    private static void swapLayout(File root, StringBuilder log) {
        File dir = new File(root, "private/var/mobile/Library/SpringBoard");
        File[] files = dir.listFiles();
        log.append("springboard=").append(files == null ? "NOT FOUND " + dir : java.util.Arrays.toString(dir.list())).append('\n');
        if (files == null) return;
        for (File f : files) {
            String n = f.getName();
            if (!f.isFile() || !n.endsWith(".plist") || !n.contains("Icon") || f.length() > (4 << 20)) continue;
            try {
                byte[] data = Files.readAllBytes(f.toPath());
                String text = new String(data, java.nio.charset.StandardCharsets.ISO_8859_1);
                boolean hasApple = text.contains(APPLE_ID);
                boolean hasOurs = text.contains(OURS_ID);
                log.append("  ").append(n).append(" apple=").append(hasApple).append(" ours=").append(hasOurs).append('\n');
                if (!hasApple || hasOurs) continue;
                byte[] swapped = PlistTools.replaceString(data, APPLE_ID, OURS_ID);
                if (swapped == null) { log.append("    cannot rewrite\n"); continue; }
                File backup = new File(dir, n + ".orig");
                if (!backup.exists()) Files.write(backup.toPath(), data);
                File fresh = new File(dir, n + ".new");
                try (FileOutputStream out = new FileOutputStream(fresh)) { out.write(swapped); }
                log.append(fresh.renameTo(f) ? "    swapped\n" : "    rename failed\n");
            } catch (IOException | RuntimeException e) {
                log.append("  ").append(n).append(": ").append(e).append('\n');
            }
        }
    }

    private static boolean bundled(Context c) {
        try (java.util.zip.ZipFile apk = new java.util.zip.ZipFile(c.getApplicationInfo().sourceDir)) {
            java.util.zip.ZipEntry info = apk.getEntry(BUNDLED + "Info.plist");
            java.util.zip.ZipEntry exe = apk.getEntry(BUNDLED + "GuestAppStore");
            return info != null && exe != null && exe.getSize() > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static File first(File root, String... paths) {
        for (String p : paths) {
            File f = new File(root, p);
            if (new File(f, "Info.plist").isFile()) return f;
        }
        return null;
    }

    private static boolean installed(File root) {
        File[] containers = new File(root, "private/var/containers/Bundle/Application").listFiles();
        if (containers != null) for (File d : containers)
            if (new File(d, APP + "/Info.plist").isFile()) return true;
        return false;
    }

    /** Whether an earlier staging of ours still waits in the inbox for the installer. */
    private static boolean pending(File inbox) {
        File[] entries = inbox.listFiles();
        if (entries != null) for (File e : entries)
            if (new File(e, MARKER).exists()) return true;
        return false;
    }

    private static boolean stage(Context c, File home, File inbox, File apple, StringBuilder log) throws IOException {
        if (!inbox.isDirectory() && !inbox.mkdirs()) throw new IOException("no inbox");
        String id = InstallJobs.newId();
        File stage = new File(home, "store-stage/" + id);
        try {
            if (GuestFiles.copy(c, "assets/appstore/", stage) < 2) throw new IOException("could not stage the App Store");
            File app = new File(stage, "Payload/" + APP);
            File exe = new File(app, "GuestAppStore");
            if (!exe.setExecutable(true, false)) Log.w(TAG, "cannot make the App Store's program executable");
            int copied = 0;
            if (apple != null) {
                // The built-in app's icon images, so that ours looks the same as the one it replaces.
                File[] files = apple.listFiles();
                if (files != null) for (File f : files) {
                    String n = f.getName();
                    if (f.isFile() && (n.startsWith("AppIcon") || n.startsWith("Icon") && n.endsWith(".png") || n.equals("Assets.car"))) {
                        Files.copy(f.toPath(), new File(app, n).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        copied++;
                        log.append("icon copied: ").append(n).append('\n');
                    }
                }
            }
            if (!new File(app, "AppIcon60x60@2x.png").isFile()) {
                // Ours own, so that it never goes without one: blue, with the white A.
                writeIcon(new File(app, "AppIcon60x60@2x.png"), 120);
                writeIcon(new File(app, "AppIcon76x76@2x~ipad.png"), 152);
                writeIcon(new File(app, "AppIcon83.5x83.5@2x~ipad.png"), 167);
                log.append("icon: generated (copied ").append(copied).append(")\n");
            }
            if (!new File(stage, MARKER).createNewFile()) Log.w(TAG, "no marker for the staged App Store");
            if (!stage.renameTo(new File(inbox, id))) throw new IOException("cannot publish the App Store");
            Installer.wakeInstaller(inbox);
            log.append("staged ").append(id).append('\n');
            return true;
        } finally {
            InstallJobs.deletePart(stage);
        }
    }

    /** SBAppTags = ["hidden"] in the built-in app's Info.plist; the original is kept beside it. */
    private static void hide(File apple, StringBuilder log) throws IOException {
        File plist = new File(apple, "Info.plist");
        byte[] now = Files.readAllBytes(plist.toPath());
        byte[] tagged = PlistTools.hidden(now);
        if (tagged == null) { log.append("hide: already tagged or unreadable\n"); return; }
        File backup = new File(apple, "Info.plist.orig");
        if (!backup.exists()) Files.write(backup.toPath(), now);
        File fresh = new File(apple, "Info.plist.new");
        try (FileOutputStream out = new FileOutputStream(fresh)) { out.write(tagged); }
        if (!fresh.renameTo(plist)) throw new IOException("cannot tag the built-in App Store");
        log.append("hide: tagged\n");
    }

    private static void writeIcon(File out, int size) throws IOException {
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas cv = new android.graphics.Canvas(bmp);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        p.setShader(new android.graphics.LinearGradient(0, 0, 0, size, 0xFF19C8FC, 0xFF1D62F0, android.graphics.Shader.TileMode.CLAMP));
        cv.drawRect(0, 0, size, size, p);
        p.setShader(null);
        p.setColor(0xFFFFFFFF);
        p.setStyle(android.graphics.Paint.Style.STROKE);
        p.setStrokeWidth(size * 0.085f);
        p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
        float l = size * 0.25f, r = size * 0.75f, t = size * 0.22f, b = size * 0.78f, m = size * 0.5f;
        cv.drawLine(m, t, l, b, p);
        cv.drawLine(m, t, r, b, p);
        cv.drawLine(size * 0.36f, size * 0.60f, size * 0.64f, size * 0.60f, p);
        try (FileOutputStream o = new FileOutputStream(out)) {
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o);
        }
    }
}
