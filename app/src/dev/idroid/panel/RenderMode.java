// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

enum RenderMode {
    AUTO, SYSTEM, TURNIP, PANVK, CPU;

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
        if (this == TURNIP || this == PANVK) return bundledLoaded && !shimFellBack;
        return this == SYSTEM && !bundledLoaded && !shimFellBack;
    }

    List<RenderMode> driverOrder(boolean turnipPresent, boolean preferLastTurnip) {
        return driverOrder(turnipPresent, false, preferLastTurnip ? TURNIP : SYSTEM);
    }

    List<RenderMode> driverOrder(boolean turnipPresent, boolean panvkPresent, RenderMode preferred) {
        switch (this) {
            case CPU: return Collections.emptyList();
            case TURNIP: return turnipPresent ? Collections.singletonList(TURNIP) : Collections.emptyList();
            case PANVK: return panvkPresent ? Collections.singletonList(PANVK) : Collections.emptyList();
            case SYSTEM: return Collections.singletonList(SYSTEM);
            default:
                List<RenderMode> available = new ArrayList<>();
                available.add(SYSTEM);
                if (turnipPresent) available.add(TURNIP);
                if (panvkPresent) available.add(PANVK);
                if (available.remove(preferred)) available.add(0, preferred);
                return available;
        }
    }
}
