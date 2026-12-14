// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Pure-Java guest mount point resolution and ikernel argument preparation for exposing
 * Android shared storage directly inside iOS (Files / reading apps) or macOS (Finder).
 *
 * Kept free of android.* imports so host JVM unit tests can exercise it directly.
 */
final class AndroidMount {
    static final String FOLDER_NAME = "Android";
    static final String LOCAL_STORAGE_GROUP = "group.com.apple.FileProvider.LocalStorage";
    static final String METADATA_PLIST = ".com.apple.mobile_container_manager.metadata.plist";
    static final String FILE_PROVIDER_STORAGE = "File Provider Storage";
    static final String IOS_FALLBACK_GUEST = "/private/var/mobile/" + FOLDER_NAME;
    static final String MAC_GUEST = "/Users/darwin/" + FOLDER_NAME;
    private static final int MAX_PLIST_BYTES = 256 * 1024;
    private static final byte[] LOCAL_STORAGE_BYTES = LOCAL_STORAGE_GROUP.getBytes(StandardCharsets.UTF_8);

    enum Mode {
        OFF("off"),
        READ_ONLY("ro"),
        READ_WRITE("rw");

        final String prefValue;

        Mode(String prefValue) {
            this.prefValue = prefValue;
        }

        static Mode fromPref(String value) {
            if ("ro".equals(value)) return READ_ONLY;
            if ("rw".equals(value)) return READ_WRITE;
            return OFF;
        }
    }

    static final class Target {
        final String guestPath;
        final boolean inFilesApp;

        Target(String guestPath, boolean inFilesApp) {
            this.guestPath = guestPath;
            this.inFilesApp = inFilesApp;
        }
    }

    private AndroidMount() { }

    /**
     * Locates the iOS "On My iPhone" / "On My iPad" File Provider Storage directory created
     * by containermanagerd for group.com.apple.FileProvider.LocalStorage. Returns null if
     * the container has not been created yet (never fabricates a container UUID).
     */
    static File findLocalStorage(File root) {
        if (root == null) return null;
        File appGroups = new File(root, "private/var/mobile/Containers/Shared/AppGroup");
        File[] children = appGroups.listFiles();
        if (children == null || children.length == 0) return null;
        Arrays.sort(children, Comparator.comparing(File::getName));
        for (File group : children) {
            if (!group.isDirectory() || isSymlink(group)) continue;
            File plist = new File(group, METADATA_PLIST);
            if (!plist.isFile() || !containsBytes(plist, LOCAL_STORAGE_BYTES)) continue;
            File storage = new File(group, FILE_PROVIDER_STORAGE);
            if (storage.isDirectory() && !isSymlink(storage)) return storage;
        }
        return null;
    }

    /**
     * Chooses the single canonical guest mount path for Android shared storage.
     *
     * A single mount point avoids reverse-lookup ambiguity in ikernel (path::from_host)
     * when LocalStorageFileProvider resolves open directory descriptors via F_GETPATH.
     */
    static Target resolveTarget(File root, boolean ios, boolean mac) {
        if (root == null) return null;
        if (ios) {
            File localStorage = findLocalStorage(root);
            if (localStorage != null) {
                String uuid = localStorage.getParentFile().getName();
                String guest = "/private/var/mobile/Containers/Shared/AppGroup/" + uuid
                        + "/" + FILE_PROVIDER_STORAGE + "/" + FOLDER_NAME;
                return new Target(guest, true);
            }
            return new Target(IOS_FALLBACK_GUEST, false);
        }
        if (mac) {
            File home = new File(root, "Users/darwin");
            if (home.isDirectory() && !isSymlink(home)) return new Target(MAC_GUEST, true);
        }
        return null;
    }

    static boolean hasMountOverride(List<String> extraArgs) {
        if (extraArgs == null) return false;
        for (String arg : extraArgs) {
            if ("--mount".equals(arg) || "--mount-ro".equals(arg)) return true;
        }
        return false;
    }

    /**
     * Prepares the guest stub directory (so parent directory listings show "Android" as a
     * real directory rather than a symlink rejected by /.nofollow/) and returns the ikernel
     * CLI arguments to mount hostStorage. When disabled or unavailable, removes any empty
     * stub directory left by an earlier boot without touching non-empty directories.
     */
    static List<String> prepareKernelArgs(File root, File hostStorage, boolean ios, boolean mac,
                                          Mode mode, List<String> extraArgs) {
        if (root == null || hasMountOverride(extraArgs)) return Collections.emptyList();
        if (mode == null || mode == Mode.OFF || !isUsableHostDir(hostStorage)) {
            cleanupEmptyStubs(root, ios, mac);
            return Collections.emptyList();
        }
        Target target = resolveTarget(root, ios, mac);
        if (target == null) return Collections.emptyList();
        File stub = new File(root, target.guestPath.substring(1));
        if (!stub.exists() && !stub.mkdirs()) return Collections.emptyList();
        if (!stub.isDirectory() || isSymlink(stub)) return Collections.emptyList();
        if (ios && target.inFilesApp) {
            // Once Files.app has created LocalStorage, drop an unused empty fallback stub.
            deleteIfEmptyDir(new File(root, IOS_FALLBACK_GUEST.substring(1)));
        }
        String flag = mode == Mode.READ_WRITE ? "--mount" : "--mount-ro";
        return Arrays.asList(flag, target.guestPath + "=" + hostStorage.getPath());
    }

    static void cleanupEmptyStubs(File root, boolean ios, boolean mac) {
        if (root == null) return;
        if (ios) {
            File localStorage = findLocalStorage(root);
            if (localStorage != null) deleteIfEmptyDir(new File(localStorage, FOLDER_NAME));
            deleteIfEmptyDir(new File(root, IOS_FALLBACK_GUEST.substring(1)));
        } else if (mac) {
            deleteIfEmptyDir(new File(root, MAC_GUEST.substring(1)));
        }
    }

    static boolean deleteIfEmptyDir(File dir) {
        if (dir == null || !dir.exists() || isSymlink(dir) || !dir.isDirectory()) return false;
        String[] entries = dir.list();
        if (entries == null || entries.length != 0) return false;
        return dir.delete();
    }

    private static boolean isUsableHostDir(File dir) {
        if (dir == null || !dir.isDirectory() || !dir.canRead()) return false;
        String path = dir.getPath();
        return path.startsWith("/") && path.length() > 1;
    }

    private static boolean isSymlink(File f) {
        try {
            return Files.isSymbolicLink(f.toPath());
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean containsBytes(File file, byte[] needle) {
        if (needle.length == 0) return true;
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                int take = Math.min(n, MAX_PLIST_BYTES - total);
                out.write(buf, 0, take);
                total += take;
                if (total >= MAX_PLIST_BYTES) break;
            }
            byte[] hay = out.toByteArray();
            return indexOf(hay, needle) >= 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        int limit = hay.length - needle.length;
        outer:
        for (int i = 0; i <= limit; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
