// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;

public class GpuDriverTest {
    public static void main(String[] args) throws Exception {
        if (!Gpu.supportsLinearDisplay(Device.PHONE, "marblein", "SM7475", 37)
                || !Gpu.supportsLinearDisplay(Device.PHONE, "marble", "SM7475", 37)) {
            throw new AssertionError("Poco F5 linear display mode");
        }
        if (Gpu.supportsLinearDisplay(Device.MAC, "marblein", "SM7475", 37)
                || Gpu.supportsLinearDisplay(Device.PHONE, "other", "SM7475", 37)
                || Gpu.supportsLinearDisplay(Device.PHONE, "marblein", "SM8550", 37)
                || Gpu.supportsLinearDisplay(Device.PHONE, "marblein", "SM7475", 36)) {
            throw new AssertionError("linear display mode escaped the tested scope");
        }
        File home = Files.createTempDirectory("gpu-driver").toFile();
        File driver = new File(home, "gpu-driver"), log = new File(home, "gpu-host.log");
        try {
            Files.write(driver.toPath(), Arrays.asList("system", "current"));
            if (Gpu.preferTurnip(home, "current", Device.MAC)) throw new AssertionError("no log");
            Files.write(log.toPath(), Arrays.asList("reims-vgpu: device lost (rt-device-lost)"));
            if (!Gpu.preferTurnip(home, "current", Device.MAC)) throw new AssertionError("lost GPU");
            if (Gpu.preferTurnip(home, "new", Device.MAC)) throw new AssertionError("update");
            if (Gpu.preferTurnip(home, "current", Device.PHONE)) throw new AssertionError("phone");
            Files.write(driver.toPath(), Arrays.asList("turnip", "current"));
            if (!Gpu.preferTurnip(home, "current", Device.PHONE)) throw new AssertionError("remembered");
        } finally {
            Files.deleteIfExists(log.toPath());
            Files.deleteIfExists(driver.toPath());
            Files.delete(home.toPath());
        }
    }
}
