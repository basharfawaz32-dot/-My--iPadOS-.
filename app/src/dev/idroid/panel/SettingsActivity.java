// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.os.Handler;
import android.os.Looper;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.EnumMap;
import java.util.EnumSet;

/**
 * The app's settings: what the launcher's shortcut opens (a long press on the app's icon,
 * res/xml/shortcuts.xml), the setup guide and the guest controls. A task of its
 * own (AndroidManifest.xml), so that opening it leaves iOS's where it is.
 */
public final class SettingsActivity extends Activity {
    private enum Page { MAIN, FIRMWARE, ABOUT, LICENSES, TEXT }

    private static final String OPEN_FIRMWARE = "dev.idroid.panel.settings.FIRMWARE";

    static Intent firmwareIntent(Context c) {
        return new Intent(c, SettingsActivity.class).setAction(OPEN_FIRMWARE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    private final EnumSet<Device> selectedFirmware = EnumSet.noneOf(Device.class);
    private final EnumMap<Device, TextView> firmwareProgress = new EnumMap<>(Device.class);
    private final EnumMap<Device, CheckBox> firmwareChoices = new EnumMap<>(Device.class);
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean firmwareBusy;
    private Button firmwareAction;
    private TextView storageSummary;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (page == Page.FIRMWARE) {
                if (firmwareBusy != DownloadService.running()) render();
                else refreshFirmware();
            }
            main.postDelayed(this, 1000);
        }
    };

    private Ui ui;
    private int WHITE, GREY, GREEN, RED;  // the palette (Ui), under the names the code reads
    static final String SITE = "https://idroid.run";
    static final String SOURCE = "https://github.com/" + UpdateCheck.REPO;

    private Page page = Page.MAIN;
    private String textAsset;  // the TEXT page's: an asset of the APK (the licenses)
    private String hint;       // a choice just made, said under the card it belongs to
    private TextView back, title;
    private LinearLayout body;
    private ScrollView scroll;
    private TextView updateDetail, logsDetail;
    private final BootDiagnostics diagnostics = new BootDiagnostics();
    private AlertDialog crashes;

    @Override protected void onStart() {
        super.onStart();
        diagnostics.resume();
    }

    @Override protected void onResume() {
        super.onResume();
        if (page == Page.FIRMWARE) render();
        main.postDelayed(tick, 1000);
    }

    @Override protected void onPause() {
        main.removeCallbacks(tick);
        super.onPause();
    }

    @Override protected void onStop() {
        diagnostics.pause();
        if (crashes != null) crashes.dismiss();
        super.onStop();
    }
    private boolean checking, collecting;

    @Override
    protected void onActivityResult(int request, int result, android.content.Intent data) {
        super.onActivityResult(request, result, data);
        InstallActivity.picked(this, request, result, data);
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        WindowBrightness.apply(this);
        ui = new Ui(this);
        WHITE = ui.textPrimary;
        GREY = ui.textSecondary;
        GREEN = ui.ok;
        RED = ui.error;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);
        root.setFitsSystemWindows(true);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(12), dp(16), dp(4));
        back = new TextView(this);
        back.setText("‹");
        back.setTextSize(34);
        back.setTextColor(GREEN);
        back.setPadding(dp(8), 0, dp(12), dp(4));
        back.setContentDescription(getString(R.string.back));
        back.setOnClickListener(v -> goBack());
        bar.addView(back);
        title = new TextView(this);
        title.setTextSize(28);
        title.setTextColor(WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(title);
        root.addView(bar);

        scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(8), dp(16), dp(24));
        scroll.addView(body);
        ui.column(body);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);

        if (saved != null) {
            page = Page.valueOf(saved.getString("page", Page.MAIN.name()));
            textAsset = saved.getString("text");
            String[] selection = saved.getStringArray("firmware");
            if (selection != null)
                for (String name : selection) selectedFirmware.add(Device.valueOf(name));
        } else if (OPEN_FIRMWARE.equals(getIntent().getAction())) {
            page = Page.FIRMWARE;
        }
        if (Build.VERSION.SDK_INT >= 33) takeBack();
        render();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (OPEN_FIRMWARE.equals(intent.getAction())) go(Page.FIRMWARE);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("page", page.name());
        out.putString("text", textAsset);
        String[] selection = new String[selectedFirmware.size()];
        int index = 0;
        for (Device device : selectedFirmware) selection[index++] = device.name();
        out.putStringArray("firmware", selection);
    }

    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {  // before Android 13
        goBack();
    }

    private void goBack() {
        switch (page) {
            case MAIN: finish(); return;
            case TEXT: go(Page.LICENSES); return;
            default: go(Page.MAIN);
        }
    }

    private void go(Page p) {
        page = p;
        hint = null;  // a choice's note belongs to the page it was made on
        render();
        scroll.scrollTo(0, 0);
    }

    private void render() {
        body.removeAllViews();
        updateDetail = logsDetail = null;
        firmwareProgress.clear();
        firmwareChoices.clear();
        firmwareAction = null;
        storageSummary = null;
        switch (page) {
            case MAIN: main(); break;
            case FIRMWARE: firmware(); break;
            case ABOUT: about(); break;
            case LICENSES: licenses(); break;
            case TEXT: text(); break;
        }
    }

    // ---- the pages ----

    private void main() {
        title.setText(R.string.settings_title);
        LinearLayout g = group(null);
        row(g, getString(R.string.firmware_library), getString(R.string.firmware_library_detail),
                v -> go(Page.FIRMWARE));
        updateDetail = row(g, getString(R.string.settings_update), getString(R.string.settings_version, version()), v -> checkUpdate());
        if (checking) updateDetail.setText(R.string.update_checking);
        g = group(getString(R.string.settings_device));
        Device current = Device.current(this);
        for (Device d : Device.listed()) {
            boolean now = d == current;
            String detail = d.system + " " + d.version + (now ? " · " + getString(R.string.settings_device_current) : "");
            row(g, d.name, detail, v -> { if (!now) confirmSwitch(this, d); });
        }
        if (current.ios()) {
            row(g, getString(R.string.ipa_pick), getString(R.string.ipa_pick_detail, current.system),
                    v -> InstallActivity.pick(this));
            row(g, getString(R.string.ipa_history), getString(R.string.ipa_history_detail),
                    v -> { Installer.recover(this); InstallHistory.show(this); });
            row(g, getString(R.string.net_check), getString(R.string.net_check_detail),
                    v -> NetworkCheck.show(this, current));
        }
        if (current == Device.PHONE && MainActivity.hasPip(this)) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            boolean on = prefs.getBoolean(MainActivity.PIP, false);
            ui.switchRow(g, getString(R.string.settings_pip),
                    getString(on ? R.string.settings_pip_on : R.string.settings_pip_off, current.words(current.kind)), on,
                    (button, checked) -> {
                        prefs.edit().putBoolean(MainActivity.PIP, checked).apply();
                        button.post(this::render);  // (not inside the switch's own callback)
                    });
        }
        if (current == Device.WATCH) {
            // On a wrist by default: a watch on its charger shows Nightstand mode when left alone.
            boolean on = BatteryLink.watchOnCharger(this);
            ui.switchRow(g, getString(R.string.settings_watch_charger),
                    getString(on ? R.string.settings_watch_charger_on : R.string.settings_watch_charger_off), on,
                    (button, checked) -> {
                        BatteryLink.setWatchOnCharger(this, checked);
                        button.post(this::render);
                    });
        }
        if (Device.current(this) == Device.PHONE) {
            android.content.SharedPreferences prefs = getSharedPreferences(PhoneDisplay.PREFS, MODE_PRIVATE);
            PhoneDisplay display = new PhoneDisplay(prefs.getInt(PhoneDisplay.WIDTH, 390),
                    prefs.getInt(PhoneDisplay.SCALE, 3));
            LinearLayout screen = group(getString(R.string.phone_display));
            row(screen, getString(R.string.phone_zoom), getString(R.string.phone_points, display.points),
                    v -> chooseDisplay(prefs, display, true));
            row(screen, getString(R.string.phone_quality), display.scale + "× · " + display.mode(),
                    v -> chooseDisplay(prefs, display, false));
            // The default is worth knowing only while these still are; a choice just made says what it takes.
            ui.footer(screen, hint != null ? hint : getString(R.string.display_next_boot));
        }
        g = group(getString(R.string.panel_brightness));
        android.widget.SeekBar brightness = new android.widget.SeekBar(this);
        android.widget.Switch follow = WindowBrightness.controls(this, null, brightness);
        follow.setText(null);
        ui.controlRow(g, getString(R.string.panel_brightness_follow), null, follow, null);
        LinearLayout.LayoutParams bar = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        bar.leftMargin = bar.rightMargin = dp(16);
        bar.bottomMargin = dp(12);
        g.addView(brightness, bar);
        if (Gpu.carriesTurnip(this)) {
            Gpu.TurnipMode mode = Gpu.TurnipMode.current(this);
            LinearLayout gpu = group(null);
            row(gpu, getString(R.string.settings_turnip_mode),
                    getString(R.string.settings_turnip_detail, getString(mode.label)), v -> chooseTurnipMode(mode));
            ui.footer(gpu, Device.current(this).words(getString(R.string.display_next_boot)));
        }
        if (Device.current(this) == Device.PHONE) {
            // The features of the running iOS, apart from how it is shown.
            LinearLayout guest = group(null);
            row(guest, getString(R.string.nav_title), getString(R.string.nav_detail), v -> {
                startActivity(new android.content.Intent(this, MainActivity.class)
                        .setAction(GuestQuickActions.ACTION)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                                | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP));
            });
            row(guest, getString(R.string.clip_title), getString(R.string.clip_detail), v -> GuestClipboard.menu(this));
        }
        g = group(null);
        row(g, getString(R.string.settings_feedback), getString(R.string.settings_feedback_detail), v -> feedback());
        logsDetail = row(g, getString(R.string.settings_logs), getString(R.string.settings_logs_detail), v -> shareLogs());
        if (collecting) logsDetail.setText(R.string.logs_collecting);
        row(g, getString(R.string.diag_title), null, v -> diagnostics.show(this));
        row(g, getString(R.string.exit_title), getString(R.string.exit_detail), v -> ExitReport.preview(this));
        if (Device.current(this).ios())
            row(g, getString(R.string.crashes_title), getString(R.string.crashes_detail), v -> showCrashes());
        g = group(null);
        row(g, getString(R.string.settings_about), null, v -> go(Page.ABOUT));
        row(g, getString(R.string.settings_licenses), null, v -> go(Page.LICENSES));
    }

    private void firmware() {
        title.setText(R.string.firmware_library);
        paragraph(getString(R.string.firmware_library_intro));
        firmwareBusy = DownloadService.running();
        if (DownloadService.setupRunning()) paragraph(getString(R.string.firmware_setup_busy));

        LinearLayout images = group(getString(R.string.firmware_images));
        for (Device device : Device.listed()) {
            boolean available = !device.installed(this) && !FirmwareDownload.downloaded(this, device);
            if (!available) selectedFirmware.remove(device);
            CheckBox box = new CheckBox(this);
            box.setContentDescription(device.name);
            box.setChecked(selectedFirmware.contains(device));
            box.setEnabled(available && !firmwareBusy);
            box.setVisibility(available ? View.VISIBLE : View.GONE);
            box.setOnCheckedChangeListener((button, checked) -> {
                if (checked) selectedFirmware.add(device);
                else selectedFirmware.remove(device);
                refreshSelection();
            });
            LinearLayout words = new LinearLayout(this);
            words.setOrientation(LinearLayout.VERTICAL);
            label(words, device.name, 17, WHITE);
            label(words, getString(R.string.firmware_image_detail, device.system, device.version,
                    device.build, Setup.bytes(device.downloadTotal())), 13, GREY);
            firmwareProgress.put(device, label(words, "", 13, GREY));
            firmwareChoices.put(device, box);
            ui.controlRow(images, words, box, box.isEnabled() ? v -> box.toggle() : null);
        }

        storageSummary = label(body, "", 14, GREY);
        storageSummary.setPadding(0, dp(12), 0, 0);
        if (getSystemService(ConnectivityManager.class).isActiveNetworkMetered())
            paragraph(getString(R.string.firmware_batch_metered));

        if (DownloadService.batchRunning()) {
            ui.button(body, getString(R.string.firmware_pause_batch), v -> {
                v.setEnabled(false);
                DownloadService.pause(this);
            });
        } else if (!DownloadService.setupRunning()) {
            firmwareAction = ui.button(body, getString(R.string.firmware_download_selected), v -> {
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED)
                    requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, 1);
                DownloadService.startBatch(this, selectedFirmware);
                v.setEnabled(false);
                main.postDelayed(() -> { if (page == Page.FIRMWARE) render(); }, 150);
            });
            ui.primary(firmwareAction);
        }

        LinearLayout options = group(getString(R.string.firmware_options));
        int connections = FirmwareDownload.connectionCount(this);
        row(options, getString(R.string.firmware_connections), Integer.toString(connections), v -> {
            int[] counts = FirmwareDownload.CONNECTION_CHOICES;
            String[] choices = new String[counts.length];
            int checked = 0;
            for (int i = 0; i < counts.length; i++) {
                choices[i] = Integer.toString(counts[i]);
                if (counts[i] == connections) checked = i;
            }
            ui.choose(getString(R.string.firmware_connections), choices, checked, which -> {
                FirmwareDownload.setConnectionCount(this, counts[which]);
                render();
            });
        });
        ui.footer(options, getString(R.string.firmware_connections_detail));
        refreshFirmware();
    }

    private void refreshFirmware() {
        for (Device device : Device.listed()) {
            TextView detail = firmwareProgress.get(device);
            boolean installed = device.installed(this);
            boolean downloaded = FirmwareDownload.downloaded(this, device);
            String text;
            int color = GREY;
            if (installed || downloaded) {
                text = getString(installed ? R.string.firmware_installed : R.string.firmware_downloaded);
                color = GREEN;
            } else {
                FirmwareDownload.Status status = DownloadService.setupRunning() ? null : DownloadService.batchStatus(device);
                long have = FirmwareDownload.have(this, device);
                text = have == 0 ? "" : getString(R.string.firmware_progress, Setup.bytes(have),
                        Setup.bytes(device.downloadTotal()));
                if (status != null) {
                    switch (status.phase) {
                        case IDLE:
                            if (DownloadService.batchRunning()) text = getString(R.string.firmware_queued);
                            break;
                        case CONNECTING: text = getString(R.string.firmware_connecting); break;
                        case DOWNLOADING:
                            text = getString(R.string.firmware_progress, Setup.bytes(status.done),
                                    Setup.bytes(device.downloadTotal()));
                            break;
                        case WAITING: text = getString(R.string.firmware_waiting, status.retryIn); break;
                        case VERIFYING: text = getString(R.string.firmware_verifying); break;
                        case PAUSED:
                            text = text.isEmpty() ? getString(R.string.firmware_paused)
                                    : getString(R.string.firmware_paused) + " · " + text;
                            break;
                        case FAILED:
                            text = getString(R.string.firmware_error,
                                    status.noSpace ? getString(R.string.firmware_no_space) : status.error);
                            color = RED;
                            break;
                        default: break;
                    }
                }
            }
            CheckBox box = firmwareChoices.get(device);
            if (installed || downloaded) {
                selectedFirmware.remove(device);
                box.setVisibility(View.GONE);
            }
            detail.setText(text);
            detail.setTextColor(color);
            detail.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        }
        refreshSelection();
    }

    private void refreshSelection() {
        long free = Setup.freeStorage(this);
        long remaining = 0;
        for (Device device : selectedFirmware)
            remaining += Math.max(0, device.downloadTotal() - FirmwareDownload.have(this, device));
        long required = remaining + FirmwareDownload.STORAGE_RESERVE;
        boolean fits = selectedFirmware.isEmpty() || required <= free;
        String summary;
        if (selectedFirmware.isEmpty())
            summary = getString(R.string.firmware_storage_free, Setup.bytes(free));
        else if (fits)
            summary = getString(R.string.firmware_storage_selection, Setup.bytes(remaining), Setup.bytes(free));
        else
            summary = getString(R.string.device_storage_low, Setup.bytes(free), Setup.bytes(required));
        storageSummary.setText(summary);
        storageSummary.setTextColor(fits ? GREY : RED);
        if (firmwareAction != null) {
            firmwareAction.setEnabled(!selectedFirmware.isEmpty() && fits && !DownloadService.running());
            firmwareAction.setAlpha(firmwareAction.isEnabled() ? 1f : .45f);
        }
    }

    private void chooseTurnipMode(Gpu.TurnipMode current) {
        Gpu.TurnipMode[] modes = Gpu.TurnipMode.values();
        String[] labels = new String[modes.length];
        for (int i = 0; i < modes.length; i++) labels[i] = getString(modes[i].label);
        ui.choose(getString(R.string.settings_turnip_mode), labels, current.ordinal(), which -> {
            modes[which].save(this);
            render();
        });
    }

    static void showDeviceSwitcher(Activity activity) {
        Device current = Device.current(activity);
        java.util.List<Device> choices = new java.util.ArrayList<>();
        java.util.List<String> labels = new java.util.ArrayList<>();
        for (Device device : Device.listed()) {
            if (device == current || !device.firmwareReady(activity)) continue;
            choices.add(device);
            labels.add(activity.getString(device.installed(activity)
                    ? R.string.settings_device_switch_installed : R.string.settings_device_switch_downloaded,
                    device.name, device.system, device.version));
        }
        if (choices.isEmpty()) return;
        new AlertDialog.Builder(activity)
                .setTitle(R.string.settings_device_switch_button)
                .setItems(labels.toArray(new String[0]), (dialog, which) -> confirmSwitch(activity, choices.get(which)))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static void confirmSwitch(Activity activity, Device target) {
        if (showSwitchBusy(activity)) return;
        Device current = Device.current(activity);
        boolean ready = target.firmwareReady(activity);
        new AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.settings_device_switch, target.name))
                .setMessage(activity.getString(ready ? R.string.settings_device_switch_save
                        : R.string.settings_device_switch_detail, current.name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.settings_device_switch_button, (dialog, which) -> {
                    if (Device.current(activity) != current || showSwitchBusy(activity)) return;
                    Device.switchAsync(activity, target, () -> {
                        Context app = activity.getApplicationContext();
                        app.startActivity(new Intent(app, MainActivity.class)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
                        if (activity instanceof SettingsActivity) activity.finish();
                    });
                })
                .show();
    }

    private static boolean showSwitchBusy(Activity activity) {
        if (!DownloadService.running() && !Device.switching()) return false;
        android.widget.Toast.makeText(activity, Device.switching() ? R.string.settings_device_switch_busy
                : R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
        return true;
    }

    private void chooseDisplay(android.content.SharedPreferences prefs, PhoneDisplay current, boolean zoom) {
        int[] choices = zoom ? PhoneDisplay.WIDTHS : new int[]{2, 3};
        String[] labels = new String[choices.length];
        int checked = 0;
        for (int i = 0; i < choices.length; i++) {
            int n = choices[i];
            if (n == (zoom ? current.points : current.scale)) checked = i;
            PhoneDisplay mode = zoom ? new PhoneDisplay(n, current.scale) : new PhoneDisplay(current.points, n);
            labels[i] = zoom ? getString(R.string.phone_points, n) : n + "× · " + mode.mode();
        }
        ui.choose(getString(zoom ? R.string.phone_zoom : R.string.phone_quality), labels, checked, which -> {
            prefs.edit().putInt(zoom ? PhoneDisplay.WIDTH : PhoneDisplay.SCALE, choices[which]).apply();
            hint = getString(R.string.phone_next_boot);
            render();
        });
    }

    private void about() {
        title.setText(R.string.settings_about);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setGravity(Gravity.CENTER_HORIZONTAL);
        head.setPadding(0, dp(16), 0, dp(8));
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
        head.addView(icon, new LinearLayout.LayoutParams(dp(88), dp(88)));
        TextView name = label(head, "iDroid", 24, WHITE);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setPadding(0, dp(10), 0, 0);
        name.setGravity(Gravity.CENTER_HORIZONTAL);
        label(head, getString(R.string.settings_version, version()), 14, GREY).setGravity(Gravity.CENTER_HORIZONTAL);
        body.addView(head);

        paragraph(getString(R.string.about_body));
        LinearLayout g = group(null);
        row(g, getString(R.string.about_site), "idroid.run", v -> UpdateCheck.open(this, SITE));
        row(g, getString(R.string.about_source), "github.com/" + UpdateCheck.REPO, v -> UpdateCheck.open(this, SOURCE));
        row(g, getString(R.string.about_releases), null, v -> UpdateCheck.open(this, SOURCE + "/releases"));
        paragraph(getString(R.string.about_firmware));
        paragraph(getString(R.string.about_trademark));
    }

    private void licenses() {
        title.setText(R.string.settings_licenses);
        paragraph(getString(R.string.licenses_body));
        LinearLayout g = group(null);
        row(g, getString(R.string.licenses_gpl), "GPL-3.0-or-later", v -> showText("LICENSE"));
        if (hasAsset("NOTICES.txt"))
            row(g, getString(R.string.licenses_notices), null, v -> showText("NOTICES.txt"));

        g = group(getString(R.string.licenses_components));
        row(g, "reims-vgpu", "GPL-2.0-or-later OR LGPL-3.0-or-later",
                v -> UpdateCheck.open(this, "https://github.com/steelbrain/reims-vgpu"));
        row(g, "metal2vulkan", "GPL-2.0-or-later OR LGPL-3.0-or-later",
                v -> UpdateCheck.open(this, "https://github.com/steelbrain/metal2vulkan"));
        row(g, "go-apfs", "Apache-2.0", v -> UpdateCheck.open(this, "https://github.com/blacktop/go-apfs"));
        row(g, "lzfse-cgo (LZFSE)", "MIT, BSD-3-Clause", v -> UpdateCheck.open(this, "https://github.com/blacktop/lzfse-cgo"));
        row(g, "go-plist", "BSD", v -> UpdateCheck.open(this, "https://github.com/blacktop/go-plist"));
        row(g, "golang-lru", "MPL-2.0", v -> UpdateCheck.open(this, "https://github.com/hashicorp/golang-lru"));
        row(g, "Go", "BSD-3-Clause", v -> UpdateCheck.open(this, "https://go.dev/LICENSE"));
        row(g, getString(R.string.licenses_robot), "CC BY 3.0",
                v -> UpdateCheck.open(this, "https://developer.android.com/distribute/marketing-tools/brand-guidelines"));
    }

    private void showText(String asset) {
        textAsset = asset;
        go(Page.TEXT);
    }

    private void text() {
        title.setText("LICENSE".equals(textAsset) ? R.string.licenses_gpl : R.string.licenses_notices);
        TextView t = label(body, reflow(readAsset(textAsset)), 13, WHITE);
        t.setTextIsSelectable(true);
    }

    /**
     * A license file's lines, broken for a terminal's 80 columns, made into paragraphs that the
     * screen breaks: a line goes on the one before it unless it is blank, or indented (a
     * paragraph's or a section's start), or the one before is blank or a part's heading
     * ("== name", scripts/build-apk.sh).
     */
    static String reflow(String text) {
        StringBuilder out = new StringBuilder();
        String before = "";
        for (String line : text.replace("\r\n", "\n").split("\n", -1)) {
            boolean joins = !before.trim().isEmpty() && !line.trim().isEmpty() && !line.startsWith(" ")
                    && !line.startsWith("\t") && !line.startsWith("==") && !before.startsWith("==");
            if (joins) out.append(' ').append(line.trim());
            else out.append(out.length() > 0 ? "\n" : "").append(line.trim());
            before = line;
        }
        return out.toString();
    }

    // ---- what the rows do ----

    private void checkUpdate() {
        if (checking) return;
        checking = true;
        if (updateDetail != null) {
            updateDetail.setText(R.string.update_checking);
            updateDetail.setTextColor(GREY);
        }
        UpdateCheck.check(this, (newer, error) -> {
            checking = false;
            if (isFinishing() || isDestroyed()) return;
            if (updateDetail != null) {
                if (error != null) {
                    updateDetail.setText(getString(R.string.update_failed, error));
                    updateDetail.setTextColor(RED);
                } else if (newer == null) {
                    updateDetail.setText(getString(R.string.update_latest, version()));
                    updateDetail.setTextColor(GREEN);
                } else {
                    updateDetail.setText(getString(R.string.update_available, newer.version));
                    updateDetail.setTextColor(GREEN);
                }
            }
            if (newer != null) UpdateCheck.offer(this, newer, false);
        });
    }

    /** Read only when opened. No archive, saved history or share intent. */
    private void showCrashes() {
        Device device = Device.current(this);
        if (!device.ios() || crashes != null) return;
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(R.string.crashes_title)
                .setMessage(R.string.crashes_reading).setPositiveButton(android.R.string.ok, null).show();
        crashes = dialog;
        dialog.setOnDismissListener(d -> crashes = null);
        new Thread(() -> {
            java.util.List<AppCrashes.Entry> entries;
            try {
                entries = AppCrashes.read(new java.io.File(device.home(this), "ikernel.log"));
            } catch (IOException | SecurityException | UnsupportedOperationException e) {
                entries = null;
            }
            final java.util.List<AppCrashes.Entry> found = entries;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !dialog.isShowing()) return;
                if (device != Device.current(this)) { dialog.dismiss(); return; }
                if (found == null) { dialog.setMessage(getString(R.string.crashes_failed)); return; }
                StringBuilder message = new StringBuilder(getString(R.string.crashes_scope,
                        AppCrashes.GROUPS, AppCrashes.LIMIT / 1024));
                if (found.isEmpty()) message.append("\n\n").append(getString(R.string.crashes_empty));
                for (AppCrashes.Entry e : found) {
                    message.append("\n\n").append(getString(e.extension ? R.string.crashes_extension
                            : R.string.crashes_app, e.process, e.signal, e.count));
                }
                dialog.setMessage(message);
            });
        }, "app-crashes").start();
    }

    /** The logs in an archive (LogShare), made on a thread of its own, then the share sheet. */
    private void shareLogs() {
        if (collecting) return;
        collecting = true;
        if (logsDetail != null) {
            logsDetail.setText(R.string.logs_collecting);
            logsDetail.setTextColor(GREY);
        }
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            java.io.File zip = null;
            String error = null;
            try {
                zip = LogShare.collect(app);
            } catch (IOException | RuntimeException e) {
                error = String.valueOf(e.getMessage());
            }
            final java.io.File z = zip;
            final String err = error;
            runOnUiThread(() -> {
                collecting = false;
                if (isFinishing() || isDestroyed()) return;
                if (logsDetail != null) {
                    logsDetail.setText(z != null ? getString(R.string.settings_logs_detail) : getString(R.string.logs_failed, err));
                    logsDetail.setTextColor(z != null ? GREY : RED);
                }
                if (z != null) LogShare.share(this, z);
            });
        }, "logs").start();
    }

    /**
     * GitHub's chooser of what to open: the bug form (ISSUE_TEMPLATE/bug.yml), or Discussions
     * for a question or an idea. Not issues/new with a text, which opens a blank issue past the
     * form. The device's facts reach the report in the logs' device.txt.
     */
    private void feedback() {
        UpdateCheck.open(this, SOURCE + "/issues/new/choose");
    }

    /** This device and app, as a Markdown list: the logs' device.txt. */
    static String device(android.content.Context c) {
        StringBuilder s = new StringBuilder();
        s.append("- iDroid: ").append(UpdateCheck.currentVersion(c)).append('\n');
        s.append("- Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n");
        if (Build.VERSION.SDK_INT >= 31) s.append("- SoC: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n');
        else s.append("- Hardware: ").append(Build.HARDWARE).append('\n');
        s.append("- Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        s.append("- ROM: ").append(Build.DISPLAY).append('\n');
        s.append("- Kernel: ").append(Setup.kernelRelease()).append('\n');
        s.append("- Memory: ").append(Setup.bytes(Setup.totalMemory(c))).append('\n');
        Setup.CpuCheck cpu = Setup.checkCpu();
        String missing = cpu.missingRequired;
        s.append("- CPU: ").append(missing == null ? "ok" : missing.isEmpty() ? "not arm64" : "missing " + missing)
                .append(cpu.emulated == null ? "" : ", in software: " + cpu.emulated).append('\n');
        s.append("- Setup: ").append(Setup.needed(c) ? "not done" : "done")
                .append(", firmware ").append(Kernel.hasFirmware(c) ? "installed" : "not installed").append('\n');
        return s.toString();
    }

    private String version() {
        return UpdateCheck.currentVersion(this);
    }

    // ---- the pieces ----

    private int dp(float v) {
        return ui.dp(v);
    }

    private TextView label(LinearLayout parent, CharSequence s, float sp, int color) {
        return ui.label(parent, s, sp, color);
    }

    private void paragraph(CharSequence s) {
        ui.paragraph(body, s);
    }

    /** A card of rows, with a heading above it if one is given. */
    private LinearLayout group(String heading) {
        return ui.card(body, heading);
    }

    /** A row of a card: its label, a line under it if given (returned, to change), and a chevron. */
    private TextView row(LinearLayout group, String label, String detail, View.OnClickListener click) {
        return ui.row(group, label, detail, click);
    }

    private boolean hasAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (IOException e) {
            return getString(R.string.licenses_missing, name);
        }
    }
}
