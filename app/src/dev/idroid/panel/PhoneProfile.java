// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;

/** An opt-in suggestion for the iPhone panel. Keep explicit display choices independent. */
final class PhoneProfile {
    static final String ENABLED = "phone-performance";

    // The SM8650 has two efficiency cores and six performance cores. Identify the
    // clusters by capacity, without assuming the vendor's CPU numbering.
    static int performanceCpus(String soc, String gpu, int[] capacity) {
        if (!"SM8650".equalsIgnoreCase(soc) || !gpu.matches("(?i)Adreno ?750(v[0-9]+)?")
                || capacity.length != 8) return 0;
        int peak = 0, mask = 0;
        for (int c : capacity) {
            if (c <= 0 || c > 1024) return 0;
            peak = Math.max(peak, c);
        }
        for (int i = 0; i < capacity.length; i++)
            if (capacity[i] * 4 >= peak * 3) mask |= 1 << i;
        return Integer.bitCount(mask) == 6 ? mask : 0;
    }

    private static String read(String path) throws IOException {
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String value = r.readLine();
            return value == null ? "" : value.trim();
        }
    }

    static int detect(String soc) {
        if (!"SM8650".equalsIgnoreCase(soc)) return 0;
        try {
            String gpu = read("/sys/class/kgsl/kgsl-3d0/gpu_model");
            int[] capacity = new int[8];
            for (int i = 0; i < capacity.length; i++)
                capacity[i] = Integer.parseInt(read("/sys/devices/system/cpu/cpu" + i + "/cpu_capacity"));
            return performanceCpus(soc, gpu, capacity);
        } catch (IOException | SecurityException | NumberFormatException e) {
            return 0;
        }
    }
}
