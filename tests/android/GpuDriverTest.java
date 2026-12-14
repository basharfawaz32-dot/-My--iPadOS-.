// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;

public class GpuDriverTest {
    public static void main(String[] args) throws Exception {
        // At 8 GB there is no memory warning. The CPU result alone keeps the notice.
        if (!Gpu.Probe.SERVICES.cpuRendering() || !Gpu.Probe.NO_HOST.cpuRendering()
                || !Gpu.Probe.REFUSED.cpuRendering() || Gpu.Probe.YES.cpuRendering()
                || Gpu.Probe.EXPERIMENTAL.cpuRendering()
                || Gpu.Probe.APPS.cpuRendering()) throw new AssertionError("CPU performance notice");
        File home = Files.createTempDirectory("gpu-driver").toFile();
        File driver = new File(home, "gpu-driver"), log = new File(home, "gpu-host.log");
        File isp = new File(home, "root/System/Library/MediaCapture/ISP.mediacapture");
        try {
            java.util.List<String> expected = new java.util.ArrayList<>(Arrays.asList(
                    "--gpu", "@dev.idroid.panel.gpu", "--gpu-only", "MercuryPosterExtension",
                    "--gpu-only", "CollectionsPoster"));
            if (!Gpu.phoneServiceOptions(home).equals(expected)) throw new AssertionError("no ISP");
            Files.createDirectories(isp.getParentFile().toPath());
            Files.createFile(isp.toPath());
            expected.addAll(Arrays.asList("--gpu-only", "cameracaptured"));
            if (!Gpu.phoneServiceOptions(home).equals(expected)) throw new AssertionError("ISP preview");
            Files.write(driver.toPath(), Arrays.asList("system", "current"));
            if (Gpu.preferTurnip(home, "current", Device.MAC)) throw new AssertionError("no log");
            Files.write(log.toPath(), Arrays.asList("reims-vgpu: device lost (rt-device-lost)"));
            if (!Gpu.preferTurnip(home, "current", Device.MAC)) throw new AssertionError("lost GPU");
            if (Gpu.preferTurnip(home, "new", Device.MAC)) throw new AssertionError("update");
            if (Gpu.preferTurnip(home, "current", Device.PHONE)) throw new AssertionError("phone");
            Files.write(driver.toPath(), Arrays.asList("turnip", "current"));
            if (!Gpu.preferTurnip(home, "current", Device.PHONE)) throw new AssertionError("remembered");
            Files.write(driver.toPath(), Arrays.asList("panvk", "current"));
            if (Gpu.preferTurnip(home, "current", Device.PHONE)) throw new AssertionError("panvk");
        } finally {
            for (File f = isp; !f.equals(home); f = f.getParentFile()) Files.deleteIfExists(f.toPath());
            Files.deleteIfExists(log.toPath());
            Files.deleteIfExists(driver.toPath());
            Files.delete(home.toPath());
        }
    }
}
