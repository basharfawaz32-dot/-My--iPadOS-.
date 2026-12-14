// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * The iPhone (or the Apple Watch: Device) that runs on this device: boots it (Kernel) and shows its screen, on the whole
 * of this one's, with its sound. The Android volume keys are the phone's volume keys; there
 * is no side button (iOS is set not to lock: tools/fwprep/data.go).
 */
public final class MainActivity extends Activity {
    /** Wait before re-hiding unexpectedly visible bars so transient swipe peeks are not fought. */
    private static final long IMMERSIVE_REHIDE_DELAY_MS = 2000;

    private PanelLink link;
    private volatile AudioLink sound;   // published to the haptics thread
    private int panelAudioPort;  // set only after this activity's panel starts
    private CameraLink camera;
    private HapticLink haptics;         // iOS's haptics, for this device's motor
    private VolumeLink volume;          // iOS's volume, for the phone's media volume
    private android.media.AudioManager audio;
    private int maxVolume;
    private float guestVolume = -1;  // iOS's, the last said
    private volatile float sentVolume = -1;   // what the phone last told the guest
    private volatile long guestAt;   // when iOS's last came
    private PanelView panel;
    private GuestQuickActions quickActions;
    private QuickButton floatingButton;
    private android.widget.PopupWindow panelMenu;
    private HomeReady homeReady;
    private Kernel.EndListener end;  // Kernel.onEnd while this activity is the one
    private boolean watch;
    private boolean mac;
    private android.widget.FrameLayout macRoot;
    private int lastDensityDpi;
    private MacControls macControls;
    private MacExternalDisplay macExternal;
    private Thread bootWatch;  // the boot's end, if this app process started it (watchBoot)
    private int bootWatched = -1;  // the boot that watcher belongs to: a new boot gets its own

    /** The watch's case around its panel, with the Digital Crown and the side button (WatchCase). */
    private WatchCase watchCase;

    private android.view.View withWatchCase(PanelView panel) {
        android.widget.FrameLayout all = new android.widget.FrameLayout(this);
        all.addView(panel);
        all.addView(watchCase = new WatchCase(this, panel, () -> link));
        return all;
    }

    private int session, shown = -1;
    private boolean started, configured, ringerRegistered;
    private final SharedPreferences.OnSharedPreferenceChangeListener panelSettingChanged = (prefs, key) -> {
        if (!started) return;
        if (GuestPower.key(this).equals(key)) showPowerState();
        else if (PanelSettings.SOUND.equals(key)) syncGuestAudio();
    };

    /** macOS desktop overlay around the panel: floating IME keyboard + Mac modifier bar. */
    private android.view.View withMacControls(PanelView panel) {
        android.widget.FrameLayout all = new android.widget.FrameLayout(this);
        macRoot = all;
        all.addView(panel);
        macControls = new MacControls(this, () -> link);
        macExternal = new MacExternalDisplay(this, panel,
                (available, active, label) -> {
                    if (macControls != null) macControls.setExternalDisplay(available, active, label);
                },
                event -> macControls != null && macControls.handleKeyEvent(event));
        macControls.setOnExternalToggle(macExternal::toggle);
        all.addView(macControls);
        return all;
    }

    private void syncMacDisplay() {
        if (!mac) return;
        int displayId = MacExternalDisplay.activityDisplayId(this);
        MacExternalDisplay.setLaunchDisplayId(displayId);
        setRequestedOrientation(displayId == android.view.Display.DEFAULT_DISPLAY
                ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        if (macExternal != null) macExternal.onActivityDisplayChanged();
    }

    private void rebuildMacControls() {
        boolean wasOpen = macControls.isKeyboardOpen();
        if (wasOpen) macControls.setKeyboardOpen(false);
        macRoot.removeView(macControls);
        macControls = new MacControls(this, () -> link);
        if (macExternal != null) macControls.setOnExternalToggle(macExternal::toggle);
        macRoot.addView(macControls);
        if (wasOpen) macControls.setKeyboardOpen(true);
        if (macExternal != null) macExternal.refreshState();
    }

    private final Runnable reapplyImmersive = () -> {
        if (!hasWindowFocus() || isFinishing() || isInMultiWindowMode()) return;
        if (Build.VERSION.SDK_INT >= 30 && !shouldRehideSystemBarsApi30()) return;
        applyImmersiveMode();
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!Device.current(this).ios()) WifiLink.stop();
        if (Setup.needed(this)) {  // a device not set up yet: the guide first
            startActivity(new Intent(this, SetupActivity.class));
            finish();
            return;
        }
        BatteryLink.start(this);  // the phone's battery, for the iOS running here
        TorchLink.start(this);    // the phone's camera LED, for the iOS running here
        if (Device.current(this).ios()) WifiLink.start(this);
        // The whole screen, under the system bars and around a camera cutout, as the
        // phone's own panel goes around its.
        if (Build.VERSION.SDK_INT >= 28) configureDisplayCutout();
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        audio = getSystemService(android.media.AudioManager.class);
        maxVolume = Math.max(1, audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
        Device device = Device.current(this);
        // The watcher has already stopped or rebooted the guest. Renew its Android links on
        // restart; on halt keep the OFF preference even though we close the guest window.
        end = (endedDevice, restart, generation) -> runOnUiThread(() -> {
            if (isFinishing() || isDestroyed() || Kernel.onEnd != end
                    || device != endedDevice || Device.current(this) != device
                    || Kernel.generation() != generation) return;
            int power = GuestPower.state(this);
            if (restart && power == GuestPower.ON) recreate();
            else if (!restart && power == GuestPower.OFF) finishAndRemoveTask();
        });
        Kernel.onEnd = end;
        watch = device == Device.WATCH;
        mac = device == Device.MAC;
        lastDensityDpi = getResources().getConfiguration().densityDpi;
        if (mac) {
            syncMacDisplay();
        } else {
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        }
        configured = true;
        if (Build.VERSION.SDK_INT >= 30) installImmersiveInsetsListener();
        applyImmersiveMode();
        if (Build.VERSION.SDK_INT >= 34) followBackGestures();
        else if (Build.VERSION.SDK_INT >= 33) takeBack();
        if (device.ios()) Installer.recover(this);
        if (savedInstanceState == null) Installer.handle(this, getIntent());  // IPA files (InstallActivity)
        if (device == Device.PHONE) quickActions = new GuestQuickActions(this);
        if (savedInstanceState == null) handleQuickActions(getIntent());
        UpdateCheck.onLaunch(this);  // a newer release on GitHub: offered in a dialog
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (hasWindowFocus()) GuestClipboard.onPanelFocus(this);
        Installer.handle(this, intent);
        handleQuickActions(intent);
    }

    private void handleQuickActions(android.content.Intent intent) {
        if (quickActions == null || !GuestQuickActions.ACTION.equals(intent.getAction())) return;
        if (hasWindowFocus() && resumed) showMenu(null);
        else pendingQuickActions = true;
    }

    private boolean pendingQuickActions;

    /** Back from the right edge or system button goes Home (Digital Crown on a watch). */
    private void backWithoutGesture() {
        if (macControls != null && macControls.isKeyboardOpen()) {
            macControls.setKeyboardOpen(false);
            return;
        }
        if (mac || panel == null || !panel.showsIos() || (watch && link == null)) {
            moveTaskToBack(true);
            return;
        }
        if (watch) {
            link.key(PanelLink.USAGE_HOME, true);
            link.key(PanelLink.USAGE_HOME, false);
        } else {
            panel.home(false);
        }
    }

    /**
     * Before Android 14, Back does not report a swipe edge. Unless Back-to-Home is enabled,
     * use only a right-edge touch seen by the panel or a Back with no known touch on a device
     * with a Back button. The middle of the left edge belongs to iOS itself.
     */
    private void backUnseen() {
        if (mac || panel == null || !panel.showsIos()) {
            backWithoutGesture();
            return;
        }
        int edge = panel.takenEdge();
        if (backGoesHome() || edge == PanelView.EDGE_RIGHT || (edge == PanelView.EDGE_NONE && hasBackButton()))
            backWithoutGesture();
    }

    /**
     * Whether Android is known to have a back button. Before Android 10 it always has. From
     * then on the system's own setting says (config_navBarInteractionMode: 2 is gestures, no
     * button), read through this activity's resources: the navigation mode is an overlay of the
     * framework's, which Resources.getSystem() does not have applied. A system that does not
     * say is not known to have one.
     */
    private boolean hasBackButton() {
        if (Build.VERSION.SDK_INT < 29) return true;
        int id = getResources().getIdentifier("config_navBarInteractionMode", "integer", "android");
        return id != 0 && getResources().getInteger(id) != 2;
    }

    /** Also route a Back from the left edge to iOS Home when explicitly requested. */
    private boolean backGoesHome() {
        return PanelSettings.prefs(this).getBoolean(PanelSettings.BACK_HOME, false);
    }

    private void showMenu(View anchor) {
        if (!resumed || isInPictureInPictureMode()) return;
        PanelView current = panel;
        if (current == null && (anchor != null || quickActions == null)) return;
        dismissPanelMenu();
        panelMenu = PanelControls.menu(this, anchor, current != null,
                () -> current != null && panel == current && current.showsIos(), quickActions, id -> {
            if (panel != current) return;
            if (id == R.id.guest_back && current != null) current.back();
            else if ((id == R.id.guest_home || id == R.id.guest_switcher) && current != null)
                current.home(id == R.id.guest_switcher);
            else if (id == R.id.panel_settings) startActivity(new Intent(this, SettingsActivity.class));
            else if (id == R.id.pick_ipa) InstallActivity.pick(this);
            else if (id == R.id.power_off && current != null) confirmPowerOff();
            else if (quickActions != null && current != null
                    && (id == R.id.quick_restart || current.showsIos())) quickActions.run(id);
        });
    }

    private void dismissPanelMenu() {
        if (panelMenu != null) panelMenu.dismiss();
        panelMenu = null;
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        InstallActivity.picked(this, request, result, data);
    }

    private void confirmPowerOff() {
        new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle(R.string.power_off_question).setMessage(R.string.power_off_detail)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.power_off, (dialog, which) -> {
                    GuestPower.stop(getApplicationContext());
                }).show();
    }

    /** Follow Android's left-edge gesture in iOS unless Back is configured to go Home. */
    @android.annotation.TargetApi(34)
    private void followBackGestures() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackAnimationCallback() {
                    private boolean following;  // a gesture under way, which iOS takes
                    private boolean fromLeft;   // an iOS left-edge gesture, taken or not

                    @Override
                    public void onBackStarted(BackEvent e) {
                        // Android 14 can also report a Back button as a left-edge gesture.
                        fromLeft = !mac && !backGoesHome() && e.getSwipeEdge() == BackEvent.EDGE_LEFT;
                        following = fromLeft && panel != null && panel.backStart(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackProgressed(BackEvent e) {
                        if (following && panel != null) panel.backMove(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackCancelled() {
                        if (following && panel != null) panel.backEnd(false);
                        following = fromLeft = false;
                    }

                    @Override
                    public void onBackInvoked() {
                        boolean wasFollowing = following, wasFromLeft = fromLeft;
                        following = fromLeft = false;
                        if (wasFollowing && panel != null) panel.backEnd(true);
                        // One from the left that iOS did not take is no Home either.
                        else if (!wasFromLeft || panel == null || !panel.showsIos()) backWithoutGesture();
                    }
                });
    }

    /** Android 13: back is a callback, with nothing of the gesture before its end. */
    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::backUnseen);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        // Before Android 13 back is a key (from 13 on, onCreate's callback has it), with nothing
        // of the gesture before its end.
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) backUnseen();
            return true;
        }
        if (macControls != null && macControls.handleKeyEvent(e)) return true;
        int usage;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                if (link == null) return super.dispatchKeyEvent(e);
                if (watch) { usage = 0; break; }  // the Digital Crown, below
                if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
                    volumeKey(e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP, e.getAction() == KeyEvent.ACTION_DOWN);
                return true;
            // A headset's or keyboard's media keys: the consumer page's, as an iPhone's accessories send them.
            case KeyEvent.KEYCODE_HEADSETHOOK:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: usage = PanelLink.USAGE_PLAY_PAUSE; break;
            case KeyEvent.KEYCODE_MEDIA_PLAY: usage = PanelLink.USAGE_PLAY; break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE: usage = PanelLink.USAGE_PAUSE; break;
            case KeyEvent.KEYCODE_MEDIA_NEXT: usage = PanelLink.USAGE_NEXT; break;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS: usage = PanelLink.USAGE_PREVIOUS; break;
            case KeyEvent.KEYCODE_VOLUME_MUTE: usage = PanelLink.USAGE_MUTE; break;
            default: return super.dispatchKeyEvent(e);
        }
        // A watch has no volume keys: this device's turn its Digital Crown, one way each, and
        // go on turning it while held (the crown is pressed, and the side button, on the case).
        if (watch && usage == 0) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && watchCase != null)
                watchCase.spin(e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP, e.getRepeatCount());
            return true;
        }
        if (link != null && e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
            link.key(usage, e.getAction() == KeyEvent.ACTION_DOWN);
        return true;
    }

    /** Draws into the display cutout so the iOS status bar renders edge-to-edge. */
    @android.annotation.TargetApi(28)
    private void configureDisplayCutout() {
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attrs);
    }

    static final String NAV_BAR = "navigation-bar";

    /**
     * Whether Android's navigation bar stays shown (a phone's setting, off by default): with
     * every bar hidden, a swipe up from the bottom edge meant for iOS's home indicator can
     * reveal Android's bar instead (three-button navigation, or gestures on some devices).
     */
    private boolean keepsNavigationBar() {
        return Build.VERSION.SDK_INT >= 30 && Device.current(this) == Device.PHONE
                && getSharedPreferences("panel", MODE_PRIVATE).getBoolean(NAV_BAR, false);
    }

    /** The panel in a container padded by the navigation bar while it is kept shown. */
    @android.annotation.TargetApi(30)
    private View aboveNavigationBar(View root) {
        root.setBackgroundColor(0xff000000);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets nav = keepsNavigationBar()
                    ? insets.getInsets(WindowInsets.Type.navigationBars()) : android.graphics.Insets.NONE;
            v.setPadding(nav.left, 0, nav.right, nav.bottom);
            return insets;
        });
        return root;
    }

    /** The system bars that immersive mode hides. */
    @android.annotation.TargetApi(30)
    private int hiddenBars() {
        return keepsNavigationBar() ? WindowInsets.Type.statusBars() : WindowInsets.Type.systemBars();
    }

    /** Re-hides system bars if they stay visible unexpectedly, without fighting transient peeks or IME. */
    @android.annotation.TargetApi(30)
    private void installImmersiveInsetsListener() {
        View decor = getWindow().getDecorView();
        decor.setOnApplyWindowInsetsListener((v, insets) -> {
            if (hasWindowFocus() && !isInMultiWindowMode()
                    && (insets.isVisible(WindowInsets.Type.statusBars())
                        || (!keepsNavigationBar() && insets.isVisible(WindowInsets.Type.navigationBars())))
                    && !insets.isVisible(WindowInsets.Type.ime())) {
                v.removeCallbacks(reapplyImmersive);
                v.postDelayed(reapplyImmersive, IMMERSIVE_REHIDE_DELAY_MS);
            } else {
                v.removeCallbacks(reapplyImmersive);
            }
            return v.onApplyWindowInsets(insets);
        });
    }

    @android.annotation.TargetApi(30)
    private boolean shouldRehideSystemBarsApi30() {
        View decor = getWindow().peekDecorView();
        WindowInsets insets = decor != null ? decor.getRootWindowInsets() : null;
        if (insets == null) return true;
        if (insets.isVisible(WindowInsets.Type.ime())) return false;
        return insets.isVisible(WindowInsets.Type.statusBars())
                || (!keepsNavigationBar() && insets.isVisible(WindowInsets.Type.navigationBars()));
    }

    /** Sticky immersive fullscreen: edge swipes reveal transient bars instead of exiting immediately. */
    private void applyImmersiveMode() {
        if (isFinishing() || isInPictureInPictureMode()) return;
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        if (Build.VERSION.SDK_INT >= 30) applyImmersiveApi30();
        else applyImmersiveLegacy();
    }

    @android.annotation.TargetApi(30)
    private void applyImmersiveApi30() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        int hide = hiddenBars();
        c.hide(hide);
        if (hide != WindowInsets.Type.systemBars()) c.show(WindowInsets.Type.navigationBars());
        if (hide != shownBarsApplied) {  // the setting changed: the panel's padding follows it
            shownBarsApplied = hide;
            View decor = getWindow().peekDecorView();
            if (decor != null) decor.requestApplyInsets();
        }
    }

    private int shownBarsApplied;

    @SuppressWarnings("deprecation")
    private void applyImmersiveLegacy() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    static final String PIP = "picture-in-picture";
    private boolean resumed;

    static boolean hasPip(android.content.Context c) {
        return c.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE);
    }

    private boolean wantsPip() {
        return Device.current(this) == Device.PHONE && getSharedPreferences("panel", MODE_PRIVATE).getBoolean(PIP, false);
    }

    // Use the displayed panel, excluding any letterboxing. The guest keeps its boot geometry.
    private android.app.PictureInPictureParams pipParams() {
        android.app.PictureInPictureParams.Builder b = new android.app.PictureInPictureParams.Builder();
        android.graphics.RectF bounds = new android.graphics.RectF();
        panel.screen(bounds);
        if (!bounds.isEmpty()) {
            int[] xy = new int[2];
            // Android 13 QPR1 and later add the window origin. On the first 13 release
            // Shell may instead fall back to the task bounds for an offset split pane.
            if (Build.VERSION.SDK_INT >= 33) panel.getLocationInWindow(xy);
            else panel.getLocationOnScreen(xy);
            bounds.offset(xy[0], xy[1]);
            android.graphics.Rect source = new android.graphics.Rect();
            bounds.round(source);
            // Stay just inside Android's supported interval of 1:2.39 to 2.39:1.
            int ratio = Math.round(10000f * bounds.width() / bounds.height());
            b.setAspectRatio(new android.util.Rational(Math.max(4200, Math.min(23800, ratio)), 10000));
            if (!source.isEmpty()) b.setSourceRectHint(source);
        }
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(wantsPip());
        return b.build();
    }

    private void updatePip() {
        if (Build.VERSION.SDK_INT < 31 || !resumed || Device.current(this) != Device.PHONE || !hasPip(this)
                || isFinishing() || isDestroyed() || isInPictureInPictureMode()) return;
        try {
            // The power page replaces the panel in this same activity.
            setPictureInPictureParams(panel != null ? pipParams()
                    : new android.app.PictureInPictureParams.Builder().setAutoEnterEnabled(false).build());
        }
        catch (IllegalStateException | IllegalArgumentException e) { android.util.Log.w("iDroid", "PiP unavailable", e); }
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (Build.VERSION.SDK_INT >= 31 || panel == null || watch || isFinishing()
                || isInPictureInPictureMode() || !hasPip(this) || !wantsPip()) return;
        try { enterPictureInPictureMode(pipParams()); }
        catch (IllegalStateException | IllegalArgumentException e) { android.util.Log.w("iDroid", "PiP unavailable", e); }
    }

    private void openCameraLink() {
        if (camera != null) return;
        try { camera = new CameraLink(this); }
        catch (java.io.IOException e) { android.util.Log.w("iDroidCamera", "Cannot serve camera", e); }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean small, android.content.res.Configuration config) {
        super.onPictureInPictureModeChanged(small, config);
        if (floatingButton != null) floatingButton.setActive(resumed && !small);
        if (small) {
            dismissPanelMenu();
            if (quickActions != null) quickActions.close();
        }
        if (panel == null) return;
        // The panel and audio stay connected until onStop. Release capture while minimized.
        if (small) {
            panel.cancelTouches();
            if (camera != null) { camera.close(); camera = null; }
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            applyKeepOn();
            if (resumed) {
                openCameraLink();
                applyImmersiveMode();
                updatePip();
            }
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        syncMacDisplay();
        if (newConfig.densityDpi != lastDensityDpi) {
            lastDensityDpi = newConfig.densityDpi;
            if (panel != null) panel.onDensityChanged();
            if (watchCase != null) watchCase.onDensityChanged();
            if (mac && macRoot != null && macControls != null) rebuildMacControls();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        syncMacDisplay();
        if (floatingButton != null) floatingButton.setActive(!isInPictureInPictureMode());
        if (panel != null && !isInPictureInPictureMode()) openCameraLink();
        updatePip();
        WindowBrightness.apply(this);
        applyKeepOn();
        applyImmersiveMode();
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (floatingButton != null) floatingButton.setActive(false);
        dismissPanelMenu();
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        pendingQuickActions = false;
        if (quickActions != null) quickActions.close();
        super.onPause();
    }

    // The volume keys are the iPhone's. Both held together are its screenshot: the side button
    // with volume up (this device's power key is Android's, which no app is given). As the
    // second goes down, iOS has volume down let go (with volume up and the side button it would
    // be the emergency slider) and the side button pressed; as either comes up, the side button
    // and volume up are let go, and nothing more is sent until both are up.
    private boolean volUpHeld, volDownHeld, chord, iosVolUp, iosVolDown;

    private void volumeKey(boolean up, boolean down) {
        if (up) volUpHeld = down; else volDownHeld = down;
        if (chord) {
            if (!down && iosVolUp) {
                link.key(PanelLink.USAGE_POWER, false);
                link.key(PanelLink.USAGE_VOLUME_UP, false);
                iosVolUp = false;
            }
            if (!volUpHeld && !volDownHeld) chord = false;
            return;
        }
        if (down && volUpHeld && volDownHeld) {
            chord = true;
            if (iosVolDown) link.key(PanelLink.USAGE_VOLUME_DOWN, false);
            iosVolDown = false;
            if (!iosVolUp) link.key(PanelLink.USAGE_VOLUME_UP, true);
            iosVolUp = true;
            link.key(PanelLink.USAGE_POWER, true);
            return;
        }
        link.key(up ? PanelLink.USAGE_VOLUME_UP : PanelLink.USAGE_VOLUME_DOWN, down);
        if (up) iosVolUp = down; else iosVolDown = down;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) GuestClipboard.onPanelFocus(this);
        if (hasFocus) {
            WindowBrightness.apply(this);
            if (pendingQuickActions) {
                pendingQuickActions = false;
                showMenu(null);
            }
            applyImmersiveMode();
        } else {
            View decor = getWindow().peekDecorView();
            if (decor != null) decor.removeCallbacks(reapplyImmersive);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!configured) return;
        started = true;
        PanelSettings.prefs(this).registerOnSharedPreferenceChangeListener(panelSettingChanged);
        showPowerState();
    }

    private void showPowerState() {
        int state = GuestPower.state(this);
        if (state != shown) {
            disconnectPanel();
            dismissPanelMenu();
            if (quickActions != null) quickActions.close();
            if (floatingButton != null) {
                floatingButton.setActive(false);
                floatingButton = null;
            }
            shown = state;
            if (state == GuestPower.ON) {
                panel = new PanelView(this);
                if (watch) {
                    setContentView(withWatchCase(panel));
                } else if (mac) {
                    setContentView(withMacControls(panel));
                } else {
                    homeReady = new HomeReady(this, panel);
                    FrameLayout root = new FrameLayout(this);
                    boolean pad = Device.current(this) == Device.PAD;
                    if (!pad && Build.VERSION.SDK_INT >= 30) {
                        // The popup uses the outer frame's bounds and raw insets; only the
                        // separate panel container is padded for a persistent navigation bar.
                        FrameLayout content = new FrameLayout(this);
                        content.addView(panel);
                        root.addView(aboveNavigationBar(content));
                    } else {
                        root.addView(pad ? panel.withZoomButton() : panel);
                    }
                    floatingButton = new QuickButton(root, this::showMenu);
                    if (!pad) {
                        PanelView currentPanel = panel;
                        floatingButton.setTooltipText(getString(R.string.nav_button_detail));
                        floatingButton.setOnLongClickListener(v -> {
                            if (resumed && panel == currentPanel && !isInPictureInPictureMode())
                                currentPanel.home(false);
                            return true;
                        });
                    }
                    floatingButton.setActive(resumed && !isInPictureInPictureMode());
                    if (!pad && hasPip(this)) panel.onLayout(this::updatePip);
                    setContentView(root);
                }
            } else {
                panel = null;
                homeReady = null;
                watchCase = null;
                macControls = null;
                macExternal = null;
                updatePip();
                showPowerPage(state);
            }
        }
        if (state == GuestPower.ON && link == null) connectPanel();
        if (state == GuestPower.STOPPING) GuestPower.stop(getApplicationContext());
    }

    private void showPowerPage(int state) {
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(PanelControls.powerPage(this, state, () -> {
            if (state == GuestPower.OFF) GuestPower.start(this);
            else GuestPower.stop(getApplicationContext());
        }));
    }

    private void applyKeepOn() {
        if (panel != null && panel.isPanelOn() && !isInPictureInPictureMode()
                && PanelSettings.prefs(this).getBoolean(PanelSettings.KEEP_ON, true))
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void connectPanel() {
        final int current = ++session;
        final Context app = getApplicationContext();
        applyKeepOn();
        final PanelLink startLink = new PanelLink(panel, this);
        panel.setLink(startLink);
        link = startLink;
        // Seed the phone's ringer position before starting the boot thread so
        // PanelLink's connect handshake never sends its default (ring=true) ahead
        // of the actual Android ringer mode (#1103).
        startLink.ringer(audio.getRingerMode() == android.media.AudioManager.RINGER_MODE_NORMAL);
        syncMacDisplay();
        BootStats previous = Kernel.stats;
        GuestPower.boot(app, (result, first) -> {
            if (session != current || !started || shown != GuestPower.ON) return;
            BootStats stats = Kernel.stats;
            panel.observe(startLink, stats, previous != stats);
            int port = Kernel.panelPort;
            if (result != Kernel.State.FAILED && port > 0) {
                startLink.start(port);
                panelAudioPort = port + 1;
                syncGuestAudio();
            }
            if (homeReady != null) homeReady.start();  // after the boot: a new one has removed what the last said
            if (result == Kernel.State.FAILED)
                panel.setStatus(Device.current(app).words(app.getString(R.string.status_failed)).toString(),
                        app.getString(R.string.status_failed_detail));
            else if (first) {
                panel.clearFailure();  // a first boot on its way is not the failure the last one left
                panel.setStatus(app.getString(R.string.status_first_boot), app.getString(R.string.status_first_boot_detail));
            }
            else if (Kernel.started())
                panel.clearFailure();  // a new system: the failure the last boot ended with is not its own
            if (result == Kernel.State.RUNNING && Kernel.started()) watchBoot(app);
        });
        if (!isInPictureInPictureMode()) openCameraLink();
        haptics = HapticLink.open(this, () -> {
            AudioLink currentAudio = sound;
            return currentAudio == null ? 0 : currentAudio.outputLatencyMs();
        });
        volume = new VolumeLink(new java.io.File(Kernel.home(this), "volume.sock").getPath(),
                this::onGuestVolume, mac ? this::syncMacVolume : null);
        volume.start();
        audio.registerAudioDeviceCallback(deviceCallback, volumeHandler);
        volumeHandler.postDelayed(volumePoll, 1000);
        android.content.IntentFilter ringer = new android.content.IntentFilter(android.media.AudioManager.RINGER_MODE_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(ringerMode, ringer, android.content.Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(ringerMode, ringer);
        ringerRegistered = true;
        if (macExternal != null) macExternal.start();
    }

    /**
     * The phone's ringer mode, as iOS's ring/silent switch: silent or vibrate is the switch at
     * silent. A phone with no switch would otherwise be taken for one at silent.
     */
    private final android.content.BroadcastReceiver ringerMode = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context context, android.content.Intent intent) {
            PanelLink l = link;
            if (l != null) l.ringer(audio.getRingerMode() == android.media.AudioManager.RINGER_MODE_NORMAL);
        }
    };

    /**
     * A boot that ends after it started: ikernel is up, then its first process, launchd, exits
     * (a guest process trapped, a daemon crash-looped until the system gave up) and the panel
     * never answers. The panel used to keep the boot screen, and the reason stayed in
     * files/ikernel.log, where only adb found it. This watches the system this app process
     * started for five minutes and, when it ends, says so with the log's last word on it
     * (Kernel.why: the guest process and its signal, launchd's status).
     */
    private void watchBoot(android.content.Context app) {
        final int boot = Kernel.generation();  // this boot's: another one's end is not this one's
        // A watcher of an earlier boot may still be alive (its report is dropped by Kernel.report):
        // that is not a reason to leave this boot unwatched.
        if (bootWatch != null && bootWatch.isAlive() && bootWatched == boot) return;
        bootWatched = boot;
        final PanelView watchedPanel = panel;
        bootWatch = new Thread(() -> {
            for (int i = 0; i < 150; i++) {
                android.os.SystemClock.sleep(2000);
                if (!Kernel.ended()) continue;
                String why = Kernel.why(app);
                Kernel.report(boot, () -> watchedPanel.showFailure(  // unless a later boot took over
                        Device.current(app).words(app.getString(R.string.status_failed)).toString(),
                        why != null ? why : app.getString(R.string.status_failed_detail)));
                return;
            }
        }, "boot-watch");
        bootWatch.start();
    }

    private final android.os.Handler volumeHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    /** The phone's own volume, to iOS: only a change, and not while iOS's is landing. */
    private final Runnable volumePoll = new Runnable() {
        @Override
        public void run() {
            panel.sampleFrames();
            float v = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) / (float) maxVolume;
            boolean landing = android.os.SystemClock.uptimeMillis() - guestAt < 1500;
            if (!landing && (sentVolume < 0 || Math.abs(v - sentVolume) > 0.5f / maxVolume)) {
                sentVolume = v;
                VolumeLink l = volume;
                if (l != null) l.set(v);
            }
            volumeHandler.postDelayed(this, 1000);
        }
    };

    /** An output came or went: its step can be Android's own, so iOS's is applied again. */
    private final android.media.AudioDeviceCallback deviceCallback = new android.media.AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(android.media.AudioDeviceInfo[] added) { applyGuestVolume(); }
        @Override public void onAudioDevicesRemoved(android.media.AudioDeviceInfo[] removed) { applyGuestVolume(); }
    };

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == CameraLink.REQUEST && camera != null)
            camera.permissionResult(results.length != 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
    }

    /** Seeds macOS with Android's current media volume whenever the volume link connects. */
    private void syncMacVolume() {
        float v = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) / (float) maxVolume;
        sentVolume = v;
        VolumeLink l = volume;
        if (l != null) l.set(v);
    }

    /**
     * iOS's volume: the phone's media volume follows it, so the sound heard is the volume the
     * iOS HUD shows (the keys are iOS's, and its HUD is the one that appears).
     */
    private void onGuestVolume(float v) {
        guestVolume = v;
        guestAt = android.os.SystemClock.uptimeMillis();
        sentVolume = v;  // what the phone has now came from iOS
        applyGuestVolume();
    }

    /** iOS's volume on the media stream; applied again as the output changes (a route, a
     *  device of its own volume), which Android does without telling this app. */
    private void applyGuestVolume() {
        float v = guestVolume;
        if (v < 0) return;
        int step = Math.round(v * maxVolume);
        if (step < 0) step = 0;
        if (step > maxVolume) step = maxVolume;
        if (audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) != step)
            audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, step, 0);
    }

    private void disconnectPanel() {
        ++session;
        if (camera != null) { camera.close(); camera = null; }
        if (haptics != null) { haptics.close(); haptics = null; }
        if (panel != null) panel.sampleFrames();
        if (volume != null) {
            volumeHandler.removeCallbacks(volumePoll);
            audio.unregisterAudioDeviceCallback(deviceCallback);
            if (ringerRegistered) { unregisterReceiver(ringerMode); ringerRegistered = false; }
            volume.stop();
            volume = null;
        }
        panelAudioPort = 0;
        syncGuestAudio();
        if (link != null) {
            link.stop();
            link = null;
        }
        if (homeReady != null) homeReady.stop();
        if (macExternal != null) macExternal.stop();
        volUpHeld = volDownHeld = chord = iosVolUp = iosVolDown = false;  // the new link's server has none down
        if (panel != null) panel.setLink(null);
    }

    @Override protected void onStop() {
        started = false;
        PanelSettings.prefs(this).unregisterOnSharedPreferenceChangeListener(panelSettingChanged);
        disconnectPanel();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (Kernel.onEnd == end) Kernel.onEnd = null;
        if (mac && isFinishing()) MacExternalDisplay.setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY);
        super.onDestroy();
    }

    /** PiP keeps the panel started, so changing the preference must also update its audio. */
    private void syncGuestAudio() {
        boolean play = started && panelAudioPort > 0
                && PanelSettings.prefs(this).getBoolean(PanelSettings.SOUND, true);
        if (play && sound == null) {
            AudioLink next = new AudioLink();
            next.start(panelAudioPort);
            sound = next;
        } else if (!play && sound != null) {
            AudioLink previous = sound;
            sound = null;
            previous.stop();
        }
    }
}
