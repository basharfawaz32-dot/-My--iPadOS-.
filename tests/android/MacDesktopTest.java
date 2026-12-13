// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public final class MacDesktopTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void checkEq(Object actual, Object expected, String msg) {
        if (actual == null ? expected != null : !actual.equals(expected)) {
            throw new AssertionError(msg + ": expected [" + expected + "] got [" + actual + "]");
        }
    }

    public static void main(String[] args) {
        // Default mode per Android API level
        check(MacDesktop.Mode.defaultModeForApi(28) == MacDesktop.Mode.VIRTUAL_SDK, "API 28");
        check(MacDesktop.Mode.defaultModeForApi(30) == MacDesktop.Mode.MIRROR_UHID, "API 30");
        check(MacDesktop.Mode.defaultModeForApi(34) == MacDesktop.Mode.MIRROR_UHID, "API 34");
        check(MacDesktop.Mode.defaultModeForApi(35) == MacDesktop.Mode.VIRTUAL_UHID, "API 35");
        check(MacDesktop.Mode.defaultModeForApi(36) == MacDesktop.Mode.VIRTUAL_UHID, "API 36");

        // Default preset is AUTO
        MacDesktop.Config cfg = new MacDesktop.Config();
        check(cfg.preset == MacDesktop.Preset.AUTO, "default preset AUTO");
        check(!cfg.enabled, "disabled by default");
        checkEq(MacDesktop.Preset.fromName(null), MacDesktop.Preset.AUTO, "fromName(null)");
        checkEq(MacDesktop.Preset.fromName("UNKNOWN"), MacDesktop.Preset.AUTO, "fromName(unknown)");

        // AUTO geometry resolution
        int[] autoPhone = MacDesktop.resolveGeometry(cfg, 1080, 2400, 420);
        checkEq(MacDesktop.panelSpec(autoPhone), "2400x1080@420", "AUTO portrait phone -> landscape");
        int[] autoSmall = MacDesktop.resolveGeometry(cfg, 800, 600, 240);
        checkEq(MacDesktop.panelSpec(autoSmall), "1920x1080@240", "AUTO small fallback");
        int[] auto4k = MacDesktop.resolveGeometry(cfg, 3840, 2160, 300);
        checkEq(MacDesktop.panelSpec(auto4k), "2560x1440@300", "AUTO 4K capped keeping 16:9");

        // Fixed presets
        cfg.preset = MacDesktop.Preset.FHD_16_9;
        checkEq(MacDesktop.panelSpec(MacDesktop.resolveGeometry(cfg, 1080, 2400, 420)),
                "1920x1080@160", "FHD 16:9");
        cfg.preset = MacDesktop.Preset.WQXGA_16_10;
        checkEq(MacDesktop.panelSpec(MacDesktop.resolveGeometry(cfg, 1080, 2400, 420)),
                "2560x1600@220", "WQXGA 16:10");

        // Custom resolution: portrait normalization, even rounding, bounds clamping
        cfg.preset = MacDesktop.Preset.CUSTOM;
        cfg.customWidth = 769;
        cfg.customHeight = 1365;
        int[] customLandscape = MacDesktop.resolveGeometry(cfg, 0, 0, 0);
        check(customLandscape[0] == 1364 && customLandscape[1] == 768,
                "custom portrait-to-landscape & even rounding");

        cfg.customWidth = 100;
        cfg.customHeight = 9999;
        int[] customClamped = MacDesktop.resolveGeometry(cfg, 0, 0, 0);
        check(customClamped[0] == MacDesktop.MAX_WIDTH && customClamped[1] == MacDesktop.MIN_HEIGHT,
                "custom landscape clamping");

        // Install commands per host OS
        checkEq(MacDesktop.HostOs.MACOS.installCommand(), "brew install scrcpy", "macOS install");
        checkEq(MacDesktop.HostOs.WINDOWS.installCommand(), "winget install Genymobile.scrcpy", "Windows install");
        checkEq(MacDesktop.HostOs.LINUX.installCommand(), "sudo apt install scrcpy", "Linux install");

        // Command generation across OSes and modes
        cfg.preset = MacDesktop.Preset.FHD_16_9;
        cfg.mode = MacDesktop.Mode.VIRTUAL_UHID;
        cfg.hostOs = MacDesktop.HostOs.MACOS;
        cfg.forwardAudio = true;
        checkEq(MacDesktop.buildCommand(cfg, 1080, 2400, 420),
                "scrcpy --new-display=1920x1080/160 --start-app=dev.idroid.panel --no-vd-system-decorations --fullscreen --keyboard=uhid --mouse=uhid --shortcut-mod=ralt --stay-awake",
                "macOS VIRTUAL_UHID");

        cfg.hostOs = MacDesktop.HostOs.WINDOWS;
        cfg.forwardAudio = false;
        checkEq(MacDesktop.buildCommand(cfg, 1080, 2400, 420),
                "scrcpy.exe --new-display=1920x1080/160 --start-app=dev.idroid.panel --no-vd-system-decorations --fullscreen --keyboard=uhid --mouse=uhid --shortcut-mod=rctrl --stay-awake --no-audio",
                "Windows VIRTUAL_UHID no-audio");

        cfg.hostOs = MacDesktop.HostOs.LINUX;
        cfg.mode = MacDesktop.Mode.MIRROR_UHID;
        cfg.turnScreenOff = true;
        cfg.forwardAudio = true;
        checkEq(MacDesktop.buildCommand(cfg, 1080, 2400, 420),
                "scrcpy --fullscreen --keyboard=uhid --mouse=uhid --turn-screen-off --shortcut-mod=rctrl --stay-awake",
                "Linux MIRROR_UHID");

        cfg.turnScreenOff = false;
        checkEq(MacDesktop.buildCommand(cfg, 1080, 2400, 420),
                "scrcpy --fullscreen --keyboard=uhid --mouse=uhid --shortcut-mod=rctrl --stay-awake",
                "Linux MIRROR_UHID screen-on");

        cfg.mode = MacDesktop.Mode.VIRTUAL_SDK;
        checkEq(MacDesktop.buildCommand(cfg, 1080, 2400, 420),
                "scrcpy --new-display=1920x1080/160 --start-app=dev.idroid.panel --no-vd-system-decorations --fullscreen --shortcut-mod=rctrl --stay-awake",
                "Linux VIRTUAL_SDK");

        cfg.mode = MacDesktop.Mode.EXTERNAL_DISPLAY;
        checkEq(MacDesktop.buildCommand(cfg, 1080, 2400, 420), "", "EXTERNAL_DISPLAY empty command");
    }
}
