// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

enum RenderMode {
    AUTO, SYSTEM, TURNIP, CPU;

    static RenderMode parse(String value) {
        if (value != null) {
            for (RenderMode mode : values()) if (mode.name().equals(value)) return mode;
        }
        return AUTO;
    }

    static RenderMode effective(RenderMode requested, boolean cpuMarker) {
        return cpuMarker ? CPU : requested;
    }

    boolean matchesLoader(boolean bundledLoaded, boolean shimFellBack) {
        if (this == TURNIP) return bundledLoaded && !shimFellBack;
        return this == SYSTEM && !bundledLoaded && !shimFellBack;
    }

    List<RenderMode> driverOrder(boolean turnipPresent, boolean preferLastTurnip) {
        switch (this) {
            case CPU: return Collections.emptyList();
            case TURNIP: return turnipPresent ? Collections.singletonList(TURNIP) : Collections.emptyList();
            case SYSTEM: return Collections.singletonList(SYSTEM);
            default:
                if (!turnipPresent) return Collections.singletonList(SYSTEM);
                return preferLastTurnip ? Arrays.asList(TURNIP, SYSTEM) : Arrays.asList(SYSTEM, TURNIP);
        }
    }
}
