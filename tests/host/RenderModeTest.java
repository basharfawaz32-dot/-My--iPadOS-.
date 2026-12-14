// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Arrays;

import static dev.idroid.panel.RenderMode.*;

public final class RenderModeTest {
    public static void main(String[] args) {
        expect(AUTO, RenderMode.parse(null));
        expect(AUTO, RenderMode.parse("unknown"));
        for (RenderMode mode : values()) {
            expect(mode, RenderMode.parse(mode.name()));
            expect(CPU, RenderMode.effective(mode, true));
            expect(mode, RenderMode.effective(mode, false));
        }
        order(AUTO, true, false, SYSTEM, TURNIP);
        order(AUTO, true, true, TURNIP, SYSTEM);
        order(AUTO, false, true, SYSTEM);
        order(SYSTEM, true, true, SYSTEM);
        order(SYSTEM, false, false, SYSTEM);
        order(TURNIP, true, false, TURNIP);
        order(TURNIP, false, true);
        order(CPU, true, true);
        expect(Arrays.asList(PANVK, SYSTEM, TURNIP), AUTO.driverOrder(true, true, PANVK));
        expect(Arrays.asList(SYSTEM, TURNIP, PANVK), AUTO.driverOrder(true, true, SYSTEM));
        expect(Arrays.asList(SYSTEM, PANVK), AUTO.driverOrder(false, true, TURNIP));
        expect(Arrays.asList(TURNIP), TURNIP.driverOrder(true, true, PANVK));
        expect(Arrays.asList(), TURNIP.driverOrder(false, true, PANVK));
        expect(Arrays.asList(SYSTEM), SYSTEM.driverOrder(true, true, PANVK));
        expect(Arrays.asList(PANVK), PANVK.driverOrder(true, true, TURNIP));
        expect(Arrays.asList(), PANVK.driverOrder(true, false, TURNIP));
        expect(true, TURNIP.matchesLoader(true, false));
        expect(false, TURNIP.matchesLoader(false, true));
        expect(false, TURNIP.matchesLoader(false, false));
        expect(false, TURNIP.matchesLoader(true, true));
        expect(true, SYSTEM.matchesLoader(false, false));
        expect(false, SYSTEM.matchesLoader(true, false));
        expect(true, PANVK.matchesLoader(true, false));
        expect(false, PANVK.matchesLoader(false, false));
        expect(false, PANVK.matchesLoader(true, true));
        System.out.println("RenderModeTest passed");
    }

    private static void order(RenderMode mode, boolean turnipPresent, boolean lastTurnip, RenderMode... expected) {
        expect(Arrays.asList(expected), mode.driverOrder(turnipPresent, lastTurnip));
    }

    private static void expect(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
