// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;

public class GpuDriverTest {
    private static void expectMode(String saved, boolean profile, Gpu.TurnipMode expected, String... options) {
        Gpu.TurnipMode mode = Gpu.TurnipMode.resolve(saved, profile);
        if (mode != expected) throw new AssertionError("mode: " + saved + " -> " + mode);
        java.util.List<String> actual = new java.util.ArrayList<>();
        Gpu.addTurnipOptions(actual, profile, mode);
        if (!actual.equals(Arrays.asList(options))) throw new AssertionError("options: " + actual);
    }

    public static void main(String[] args) throws Exception {
        expectMode(null, false, Gpu.TurnipMode.SAFE, "--env", "TU_DEBUG=noubwc");
        expectMode(null, true, Gpu.TurnipMode.A840, "--env", "IDROID_READABLE_SCANOUT=1", "--env", "TU_DEBUG=noubwc,idroid840");
        expectMode("A840", true, Gpu.TurnipMode.A840, "--env", "IDROID_READABLE_SCANOUT=1", "--env", "TU_DEBUG=noubwc,idroid840");
        expectMode("A840", false, Gpu.TurnipMode.SAFE, "--env", "TU_DEBUG=noubwc");
        expectMode("SAFE", true, Gpu.TurnipMode.SAFE, "--env", "IDROID_READABLE_SCANOUT=1", "--env", "TU_DEBUG=noubwc");
        expectMode("SYSMEM", true, Gpu.TurnipMode.SYSMEM, "--env", "IDROID_READABLE_SCANOUT=1", "--env", "TU_DEBUG=sysmem,noubwc");
        expectMode("unknown", true, Gpu.TurnipMode.SAFE, "--env", "IDROID_READABLE_SCANOUT=1", "--env", "TU_DEBUG=noubwc");
        expectMode("UBWC", true, Gpu.TurnipMode.UBWC, "--env", "IDROID_READABLE_SCANOUT=1", "--env", "TU_DEBUG=");
        expectMode("UBWC_HINT", true, Gpu.TurnipMode.UBWC_HINT,
                "--env", "IDROID_READABLE_SCANOUT=1", "--env", "TU_DEBUG=", "--env", "FD_DEV_FEATURES=enable_tp_ubwc_flag_hint=1");
        File home = Files.createTempDirectory("gpu-driver").toFile();
        File driver = new File(home, "gpu-driver"), log = new File(home, "gpu-host.log");
        try {
            if (!Gpu.preferTurnip(home, "current", Device.PHONE, true)) throw new AssertionError("profile");
            Files.write(driver.toPath(), Arrays.asList("system", "current"));
            if (Gpu.preferTurnip(home, "current", Device.PHONE, true)) throw new AssertionError("fallback");
            if (!Gpu.preferTurnip(home, "new", Device.PHONE, true)) throw new AssertionError("new profile");
            if (Gpu.preferTurnip(home, "current", Device.MAC, false)) throw new AssertionError("no log");
            Files.write(log.toPath(), Arrays.asList("reims-vgpu: device lost (rt-device-lost)"));
            if (!Gpu.preferTurnip(home, "current", Device.MAC, false)) throw new AssertionError("lost GPU");
            if (Gpu.preferTurnip(home, "new", Device.MAC, false)) throw new AssertionError("update");
            if (Gpu.preferTurnip(home, "current", Device.PHONE, false)) throw new AssertionError("phone");
            Files.write(driver.toPath(), Arrays.asList("turnip", "current"));
            if (!Gpu.preferTurnip(home, "current", Device.PHONE, false)) throw new AssertionError("remembered");
        } finally {
            Files.deleteIfExists(log.toPath());
            Files.deleteIfExists(driver.toPath());
            Files.delete(home.toPath());
        }
    }
}
