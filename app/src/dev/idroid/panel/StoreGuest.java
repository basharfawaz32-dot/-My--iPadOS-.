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

    /** At every boot of an iPad's system, before the guest starts; harmless to repeat. */
    static void prepare(Context c, File root) {
        try {
            if (!bundled(c)) return;
            Device device = Device.current(c);
            File home = device.home(c);
            SharedPreferences prefs = c.getSharedPreferences("store", Context.MODE_PRIVATE);
            @SuppressWarnings("deprecation")
            long version = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionCode;
            File apple = first(root, "Applications/AppStore.app", "System/Applications/AppStore.app");
            File inbox = new InstallJobs(home).inbox;
            boolean there = installed(root);
            if ((!there || prefs.getLong("appstore_staged", -1) != version) && !pending(inbox)) {
                if (stage(c, home, inbox, apple)) prefs.edit().putLong("appstore_staged", version).apply();
            }
            if (apple != null) hide(apple);
        } catch (IOException | RuntimeException | android.content.pm.PackageManager.NameNotFoundException e) {
            Log.w(TAG, "cannot prepare the App Store", e);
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

    private static boolean stage(Context c, File home, File inbox, File apple) throws IOException {
        if (!inbox.isDirectory() && !inbox.mkdirs()) throw new IOException("no inbox");
        String id = InstallJobs.newId();
        File stage = new File(home, "store-stage/" + id);
        try {
            if (GuestFiles.copy(c, "assets/appstore/", stage) < 2) throw new IOException("could not stage the App Store");
            File app = new File(stage, "Payload/" + APP);
            File exe = new File(app, "GuestAppStore");
            if (!exe.setExecutable(true, false)) Log.w(TAG, "cannot make the App Store's program executable");
            if (apple != null) {
                // The built-in app's icon images, so that ours looks the same as the one it replaces.
                File[] files = apple.listFiles();
                if (files != null) for (File f : files)
                    if (f.isFile() && (f.getName().startsWith("AppIcon") || f.getName().equals("Assets.car")))
                        Files.copy(f.toPath(), new File(app, f.getName()).toPath(),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            if (!new File(stage, MARKER).createNewFile()) Log.w(TAG, "no marker for the staged App Store");
            if (!stage.renameTo(new File(inbox, id))) throw new IOException("cannot publish the App Store");
            Installer.wakeInstaller(inbox);
            return true;
        } finally {
            InstallJobs.deletePart(stage);
        }
    }

    /** SBAppTags = ["hidden"] in the built-in app's Info.plist; the original is kept beside it. */
    private static void hide(File apple) throws IOException {
        File plist = new File(apple, "Info.plist");
        byte[] now = Files.readAllBytes(plist.toPath());
        byte[] tagged = PlistTools.hidden(now);
        if (tagged == null) return;  // already tagged, or not a plist this can read
        File backup = new File(apple, "Info.plist.orig");
        if (!backup.exists()) Files.write(backup.toPath(), now);
        File fresh = new File(apple, "Info.plist.new");
        try (FileOutputStream out = new FileOutputStream(fresh)) { out.write(tagged); }
        if (!fresh.renameTo(plist)) throw new IOException("cannot tag the built-in App Store");
    }
}
