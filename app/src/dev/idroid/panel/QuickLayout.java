// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import static dev.idroid.panel.QuickAction.*;

/** An editable snapshot. Save all changes together, independently of visibility and docking. */
final class QuickLayout {
    static final String SIZE = "quick-button-size", OPACITY = "quick-button-opacity";
    static final int[] PRIMARY_ROWS = {3, 3}, TOOL_ROWS = {2, 1, 2};
    int size = 48, opacity = 100;
    final QuickAction[] primary = {BACK, HOME, MORE, ASSIST, APPS, CONTROL};
    final QuickAction[] tools = {WIFI, LOCATION, IPA, SWITCH, RESTART};

    static QuickLayout read(Context c) {
        SharedPreferences prefs = c.getSharedPreferences("panel", Context.MODE_PRIVATE);
        QuickLayout layout = new QuickLayout();
        layout.size = Math.max(40, Math.min(64, prefs.getInt(SIZE, layout.size)));
        layout.opacity = Math.max(40, Math.min(100, prefs.getInt(OPACITY, layout.opacity)));
        read(prefs, "quick-primary-", layout.primary);
        read(prefs, "quick-tools-", layout.tools);
        return layout;
    }

    private static void read(SharedPreferences prefs, String prefix, QuickAction[] slots) {
        for (int i = 0; i < slots.length; ++i) {
            if (slots[i].command == null) continue;
            String name = prefs.getString(prefix + i, null);
            if (name == null) continue;
            // 删除或改名的动作只让自己的槽位回退，不能挤掉设置或绕过长按重启。
            for (QuickAction action : QuickAction.values())
                if (action.command != null && action.name().equals(name)) slots[i] = action;
        }
    }

    void save(Context c) {
        SharedPreferences.Editor e = c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit();
        e.putInt(SIZE, size).putInt(OPACITY, opacity);
        for (int i = 0; i < primary.length; ++i) e.putString("quick-primary-" + i, primary[i].name());
        for (int i = 0; i < tools.length; ++i) e.putString("quick-tools-" + i, tools[i].name());
        e.apply();
    }
}
