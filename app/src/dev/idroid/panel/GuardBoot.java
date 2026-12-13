// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * The desktop guard across a reboot: the choice made in the settings survives as a flag, but the
 * overlay service does not, so the boot puts it back and re-offers iDroid's home role to keep the
 * alias enabled after the system restarts.
 */
public final class GuardBoot extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        if (!Guard.enabled(context)) return;
        HomeRole.offer(context, true);
        GuardOverlay.start(context);
    }
}
