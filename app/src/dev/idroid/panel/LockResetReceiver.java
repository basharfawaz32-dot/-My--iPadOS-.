package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** `adb shell am broadcast -n dev.idroid.panel/.LockResetReceiver`: removes a forgotten Lock Screen passcode. Only the shell holds DUMP. */
public final class LockResetReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        LockScreen.reset(c);
    }
}
