// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

public final class PhoneProfileTest {
    public static void main(String[] args) {
        int[] onePlus12 = {379, 379, 923, 923, 923, 867, 867, 1024};
        if (PhoneProfile.performanceCpus("SM8650", "Adreno750v2", onePlus12) != 0xfc)
            throw new AssertionError("OnePlus 12");
        int[] reordered = {1024, 867, 923, 923, 379, 379, 867, 923};
        if (PhoneProfile.performanceCpus("sm8650", "Adreno 750", reordered) != 0xcf)
            throw new AssertionError("CPU order");
        if (PhoneProfile.performanceCpus("SM8550", "Adreno750", onePlus12) != 0
                || PhoneProfile.performanceCpus("SM8650", "Adreno740", onePlus12) != 0
                || PhoneProfile.performanceCpus("SM8650", "", onePlus12) != 0
                || PhoneProfile.performanceCpus("SM8650", "Adreno750", new int[4]) != 0)
            throw new AssertionError("unmatched hardware");
        onePlus12[1] = 0;
        if (PhoneProfile.performanceCpus("SM8650", "Adreno750", onePlus12) != 0)
            throw new AssertionError("missing capacity");
    }
}
