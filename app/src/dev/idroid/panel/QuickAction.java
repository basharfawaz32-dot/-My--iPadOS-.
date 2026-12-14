// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.ArrayList;

/**
 * Register a shortcut with its icon, label and handler here. Names persist across
 * updates. Never turn preferences into arbitrary guest commands or intents.
 */
enum QuickAction {
    BACK(R.drawable.ic_tray_back, R.string.nav_back, (a, panel) -> panel.quickBack()),
    HOME(R.drawable.nav_home, R.string.nav_home, (a, panel) -> panel.home()),
    ASSIST(R.drawable.nav_assist, R.string.nav_enable_assist, guest('E')),
    APPS(R.drawable.ic_tray_switcher, R.string.nav_switcher, (a, panel) -> panel.appSwitcher()),
    CONTROL(R.drawable.nav_control, R.string.nav_control, guest('C')),
    NOTIFICATIONS(R.drawable.nav_notifications, R.string.nav_notifications, guest('N')),
    WIFI(R.drawable.nav_wifi, R.string.nav_wifi, guest('W')),
    LOCATION(R.drawable.nav_location, R.string.nav_location, guest('L')),
    IPA(R.drawable.nav_ipa, R.string.ipa_pick, (a, panel) -> {
        InstallActivity.pick(a);
        return true;
    }),
    SWITCH(R.drawable.nav_switch, R.string.nav_switch, (a, panel) -> {
        SettingsActivity.open(a, SettingsActivity.DEVICES);
        return true;
    }),
    NAVIGATION(R.drawable.quick_button, R.string.category_navigation, (a, panel) -> {
        SettingsActivity.open(a, SettingsActivity.NAVIGATION);
        return true;
    }),
    // 固定槽位不接受普通点击指令，始终能进二级菜单，重启始终需要长按。
    MORE(R.drawable.nav_settings, R.string.nav_more, null),
    RESTART(R.drawable.nav_restart, R.string.nav_restart, null);

    interface Command { boolean run(MainActivity activity, PanelView panel); }

    final int icon, label;
    final Command command;

    QuickAction(int icon, int label, Command command) {
        this.icon = icon;
        this.label = label;
        this.command = command;
    }

    private static Command guest(char code) {
        return (a, panel) -> Installer.quickAction(a, (byte)code);
    }

    static QuickAction[] choices() {
        ArrayList<QuickAction> actions = new ArrayList<>();
        for (QuickAction action : values()) if (action.command != null) actions.add(action);
        return actions.toArray(new QuickAction[0]);
    }
}
