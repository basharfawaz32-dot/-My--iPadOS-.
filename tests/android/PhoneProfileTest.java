// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

public final class PhoneProfileTest {
    public static void main(String[] args) {
        int[] onePlus12 = {379, 379, 923, 923, 923, 867, 867, 1024};
        if (PhoneProfile.performanceCpus(onePlus12) != 0xfc)
            throw new AssertionError("OnePlus 12");
        int[] reordered = {1024, 867, 923, 923, 379, 379, 867, 923};
        if (PhoneProfile.performanceCpus(reordered) != 0xcf)
            throw new AssertionError("CPU order");
        if (PhoneProfile.performanceCpus(new int[]{400, 400, 800, 800, 950, 1024}) != 0x3c
                || PhoneProfile.performanceCpus(new int[]{400,400,400,400,800,800,900,1024}) != 0xf0)
            throw new AssertionError("other topologies");
        for (int[] unsupported : new int[][]{
                {}, {800,800,800,800}, {400,400,400,1024}, {400,400,700,800,800,900,1024},
                {0,400,800,800,900,1024}, {400,400,800,800,900,1025}, new int[32]}) {
            if (PhoneProfile.performanceCpus(unsupported) != 0)
                throw new AssertionError("unsupported topology");
        }
    }
}
