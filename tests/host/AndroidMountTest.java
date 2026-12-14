// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class AndroidMountTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void writeBytes(File f, byte[] data) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("mkdirs failed: " + parent);
        }
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        f.delete();
    }

    public static void main(String[] args) throws Exception {
        // Mode preference parsing.
        check(AndroidMount.Mode.fromPref(null) == AndroidMount.Mode.OFF, "null mode");
        check(AndroidMount.Mode.fromPref("off") == AndroidMount.Mode.OFF, "off mode");
        check(AndroidMount.Mode.fromPref("ro") == AndroidMount.Mode.READ_ONLY, "ro mode");
        check(AndroidMount.Mode.fromPref("rw") == AndroidMount.Mode.READ_WRITE, "rw mode");
        check(AndroidMount.Mode.fromPref("bogus") == AndroidMount.Mode.OFF, "unknown mode");

        File tmp = Files.createTempDirectory("android-mount-test").toFile();
        try {
            File root = new File(tmp, "root");
            File host = new File(tmp, "sdcard");
            check(root.mkdirs() && host.mkdirs(), "mkdir root/host");

            // 1. Before Files.app creates LocalStorage: fallback to /private/var/mobile/Android.
            AndroidMount.Target fallback = AndroidMount.resolveTarget(root, true, false);
            check(fallback != null && !fallback.inFilesApp
                    && AndroidMount.IOS_FALLBACK_GUEST.equals(fallback.guestPath),
                    "ios fallback target");
            List<String> fallbackArgs = AndroidMount.prepareKernelArgs(
                    root, host, true, false, AndroidMount.Mode.READ_ONLY, Collections.emptyList());
            check(fallbackArgs.equals(Arrays.asList("--mount-ro",
                    AndroidMount.IOS_FALLBACK_GUEST + "=" + host.getPath())),
                    "ios fallback args: " + fallbackArgs);
            File fallbackStub = new File(root, "private/var/mobile/Android");
            check(fallbackStub.isDirectory(), "fallback stub created");

            // 2. Unrelated AppGroup + binary plist LocalStorage AppGroup.
            File unrelated = new File(root, "private/var/mobile/Containers/Shared/AppGroup/0000-OTHER");
            writeBytes(new File(unrelated, AndroidMount.METADATA_PLIST),
                    "<string>group.com.apple.other</string>".getBytes(StandardCharsets.UTF_8));
            check(new File(unrelated, AndroidMount.FILE_PROVIDER_STORAGE).mkdirs(), "mkdir unrelated");
            check(AndroidMount.findLocalStorage(root) == null, "unrelated group ignored");

            File localGroup = new File(root, "private/var/mobile/Containers/Shared/AppGroup/1111-LOCAL");
            byte[] bplist = ("bplist00\0\1" + AndroidMount.LOCAL_STORAGE_GROUP + "\0\2")
                    .getBytes(StandardCharsets.UTF_8);
            writeBytes(new File(localGroup, AndroidMount.METADATA_PLIST), bplist);
            // Missing File Provider Storage directory must not match yet.
            check(AndroidMount.findLocalStorage(root) == null, "missing File Provider Storage");

            File localStorage = new File(localGroup, AndroidMount.FILE_PROVIDER_STORAGE);
            check(localStorage.mkdirs(), "mkdir File Provider Storage");
            check(localStorage.equals(AndroidMount.findLocalStorage(root)), "findLocalStorage binary plist");

            // 3. Enabled read-only mount into File Provider Storage/Android cleans empty fallback stub.
            String expectedGuest = "/private/var/mobile/Containers/Shared/AppGroup/1111-LOCAL/"
                    + AndroidMount.FILE_PROVIDER_STORAGE + "/" + AndroidMount.FOLDER_NAME;
            List<String> roArgs = AndroidMount.prepareKernelArgs(
                    root, host, true, false, AndroidMount.Mode.READ_ONLY, Collections.emptyList());
            check(roArgs.equals(Arrays.asList("--mount-ro", expectedGuest + "=" + host.getPath())),
                    "ios ro args: " + roArgs);
            File filesStub = new File(localStorage, AndroidMount.FOLDER_NAME);
            check(filesStub.isDirectory(), "Files.app Android stub created");
            check(!fallbackStub.exists(), "unused empty fallback stub removed");

            // 4. Read-write mode emits --mount.
            List<String> rwArgs = AndroidMount.prepareKernelArgs(
                    root, host, true, false, AndroidMount.Mode.READ_WRITE, Collections.emptyList());
            check(rwArgs.equals(Arrays.asList("--mount", expectedGuest + "=" + host.getPath())),
                    "ios rw args: " + rwArgs);

            // 5. Explicit --mount or --mount-ro in ikernel.args takes precedence.
            check(AndroidMount.prepareKernelArgs(
                    root, host, true, false, AndroidMount.Mode.READ_ONLY,
                    Arrays.asList("--mount-ro", "/tmp/x=/tmp/y")).isEmpty(),
                    "ikernel.args override respected");

            // 6. Disabling removes an empty stub, but NEVER deletes a non-empty directory.
            check(AndroidMount.prepareKernelArgs(
                    root, host, true, false, AndroidMount.Mode.OFF, Collections.emptyList()).isEmpty(),
                    "off returns empty");
            check(!filesStub.exists(), "empty stub removed when disabled");

            check(filesStub.mkdirs(), "recreate stub");
            File userFile = new File(filesStub, "keep.epub");
            writeBytes(userFile, "book".getBytes(StandardCharsets.UTF_8));
            check(AndroidMount.prepareKernelArgs(
                    root, host, true, false, AndroidMount.Mode.OFF, Collections.emptyList()).isEmpty(),
                    "off with non-empty dir");
            check(userFile.isFile(), "non-empty directory and user file preserved");

            // 7. macOS target requires /Users/darwin to exist; Watch is unsupported.
            check(AndroidMount.resolveTarget(root, false, true) == null, "mac without home");
            check(new File(root, "Users/darwin").mkdirs(), "mkdir mac home");
            List<String> macArgs = AndroidMount.prepareKernelArgs(
                    root, host, false, true, AndroidMount.Mode.READ_ONLY, Collections.emptyList());
            check(macArgs.equals(Arrays.asList("--mount-ro", AndroidMount.MAC_GUEST + "=" + host.getPath())),
                    "mac args: " + macArgs);
            check(new File(root, "Users/darwin/Android").isDirectory(), "mac stub created");
            check(AndroidMount.prepareKernelArgs(
                    root, host, false, false, AndroidMount.Mode.READ_ONLY, Collections.emptyList()).isEmpty(),
                    "watch unsupported");

            System.out.println("AndroidMountTest passed");
        } finally {
            deleteTree(tmp);
        }
    }
}
