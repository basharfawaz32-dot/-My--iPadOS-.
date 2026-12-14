// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;

/** An opt-in suggestion for the iPhone panel. Keep explicit display choices independent. */
final class PhoneProfile {
    static final String ENABLED = "phone-performance";

    // Select at least half the cores only when it is separated from the little cores.
    // Never pin a homogeneous CPU, a lone prime core or an incomplete topology.
    static int performanceCpus(int[] capacity) {
        if (capacity.length < 4 || capacity.length > 31) return 0;
        int peak = 0, mask = 0;
        for (int c : capacity) {
            if (c <= 0 || c > 1024) return 0;
            peak = Math.max(peak, c);
        }
        for (int i = 0; i < capacity.length; i++) {
            if (capacity[i] * 4 >= peak * 3) mask |= 1 << i;
            else if (capacity[i] * 5 > peak * 3) return 0;
        }
        int count = Integer.bitCount(mask);
        return count >= 4 && count * 2 >= capacity.length && count < capacity.length ? mask : 0;
    }

    private static String read(String path) throws IOException {
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String value = r.readLine();
            return value == null ? "" : value.trim();
        }
    }

    static int detect() {
        try {
            String cpu = "/sys/devices/system/cpu/";
            String present = read(cpu + "present");
            if (!present.matches("0-[0-9]{1,2}")) return 0;
            int[] capacity = new int[Integer.parseInt(present.substring(2)) + 1];
            for (int i = 0; i < capacity.length; i++)
                capacity[i] = Integer.parseInt(read(cpu + "cpu" + i + "/cpu_capacity"));
            return performanceCpus(capacity);
        } catch (IOException | SecurityException | NumberFormatException e) {
            return 0;
        }
    }
}
