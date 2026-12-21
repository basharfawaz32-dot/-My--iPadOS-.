package dev.idroid.panel;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextClock;
import android.widget.TextView;

import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * iPadOS's Lock Screen, drawn by the app over the panel: a big clock and date over a wallpaper, a swipe up from
 * the bottom, a passcode pad, and Face ID where Android lets an app ask for the face. iOS here has no passcode of
 * its own (no Secure Enclave), so this is the lock. It comes up whenever the screen goes off. A long press on the
 * clock customizes it, as on an iPad. It guards iPadOS only: with Android's own lock off, it is not a replacement
 * for it against someone who leaves the app by other means.
 */
public final class LockScreen extends FrameLayout {
    /** Locked now (a cold start shows the lock). Read by MainActivity to keep keys from iOS. */
    static volatile boolean locked;
    private static boolean started;

    private static final String PREFS = "lockscreen";
    private static final int[][] WALLS = {
            {0xFF0B1B3A, 0xFF1F4E8C, 0xFF7FB2F0},
            {0xFF2B0F54, 0xFFB8336A, 0xFFFFA26B},
            {0xFF0F2027, 0xFF203A43, 0xFF2C7A7B},
            {0xFF1A1A2E, 0xFF16213E, 0xFF0F3460},
            {0xFF3A1C71, 0xFFD76D77, 0xFFFFAF7B},
            {0xFF134E5E, 0xFF71B280, 0xFFD6F5C9},
            {0xFF232526, 0xFF414345, 0xFF7B7F83},
            {0xFF000000, 0xFF000000, 0xFF000000},
    };
    private static final int[] CLOCK_COLORS = {
            0xFFFFFFFF, 0xFF000000, 0xFFFFD60A, 0xFFFF9F0A, 0xFFFF375F, 0xFF64D2FF, 0xFFBF5AF2};
    private static final String[][] FONT_NAMES = {
            {"Bold", "عريض"}, {"Thin", "رفيع"}, {"Light", "خفيف"}, {"Serif", "سيريف"}, {"Mono", "أحادي"}};
    private static final String[] LETTERS = {"", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ"};
    private static final long[] LOCKOUT_MIN = {1, 5, 15, 60};

    private enum Mode { UNLOCK, VERIFY, NEW, CONFIRM }

    private final Activity act;
    private final SharedPreferences sp;
    private final float dp;
    private final View wallpaper;
    private final FrameLayout homeLayer;
    private final TextView dateView;
    private final TextClock clock;
    private final FrameLayout padLayer;
    private final TextView padTitle;
    private final LinearLayout dots;
    private final TextView padCancel;
    private final FrameLayout sheet;
    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { lock(); }
    };

    private Mode mode = Mode.UNLOCK;
    private Runnable onSuccess;
    private String entry = "", firstEntry = "";
    private int newDigits = 6;
    private boolean padShown, sheetShown, faceRunning, animating;
    private CancellationSignal faceCancel;
    private float downY;
    private long downAt;
    private final Runnable longPress = () -> { if (locked && !padShown && !sheetShown) customize(); };

    static LockScreen attach(Activity a, FrameLayout root) {
        LockScreen l = new LockScreen(a);
        root.addView(l, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        if (Build.VERSION.SDK_INT >= 33) a.registerReceiver(l.screenOff, f, Context.RECEIVER_NOT_EXPORTED);
        else a.registerReceiver(l.screenOff, f);
        if (!started) { started = true; locked = l.enabled(); }
        l.refresh();
        return l;
    }

    void detach() {
        try { act.unregisterReceiver(screenOff); } catch (IllegalArgumentException e) { /* already gone */ }
        cancelFace();
        removeCallbacks(longPress);
    }

    /** Back while locked: closes what is open on the lock, never leaves it. */
    void back() {
        if (sheetShown) closeSheet();
        else if (padShown) showHome();
    }

    private LockScreen(Activity a) {
        super(a);
        act = a;
        sp = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        dp = a.getResources().getDisplayMetrics().density;
        setClickable(true);
        setFocusable(false);

        wallpaper = new View(a);
        addView(wallpaper, new LayoutParams(-1, -1));

        homeLayer = new FrameLayout(a);
        addView(homeLayer, new LayoutParams(-1, -1));
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        LayoutParams bp = new LayoutParams(-1, -2);
        bp.topMargin = px(96);
        homeLayer.addView(box, bp);
        TextView lockIcon = new TextView(a);
        lockIcon.setText("\uD83D\uDD12");
        lockIcon.setTextSize(22);
        lockIcon.setAlpha(0.85f);
        box.addView(lockIcon);
        dateView = new TextView(a);
        dateView.setTextSize(24);
        dateView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        dateView.setGravity(Gravity.CENTER);
        box.addView(dateView);
        clock = new TextClock(a);
        clock.setFormat12Hour("h:mm");
        clock.setFormat24Hour("HH:mm");
        clock.setTextSize(132);
        clock.setIncludeFontPadding(false);
        clock.setGravity(Gravity.CENTER);
        box.addView(clock);
        View bar = new View(a);  // the Home bar
        GradientDrawable barBg = new GradientDrawable();
        barBg.setColor(0xCCFFFFFF);
        barBg.setCornerRadius(px(3));
        bar.setBackground(barBg);
        LayoutParams barP = new LayoutParams(px(180), px(5));
        barP.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        barP.bottomMargin = px(14);
        homeLayer.addView(bar, barP);
        homeLayer.setOnTouchListener((v, e) -> homeTouch(e));

        padLayer = new FrameLayout(a);
        padLayer.setBackgroundColor(0x66000000);
        padLayer.setClickable(true);
        padLayer.setVisibility(GONE);
        addView(padLayer, new LayoutParams(-1, -1));
        LinearLayout pad = new LinearLayout(a);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.setGravity(Gravity.CENTER_HORIZONTAL);
        LayoutParams pp = new LayoutParams(-2, -2, Gravity.CENTER);
        padLayer.addView(pad, pp);
        padTitle = new TextView(a);
        padTitle.setTextColor(Color.WHITE);
        padTitle.setTextSize(22);
        padTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        pad.addView(padTitle);
        dots = new LinearLayout(a);
        dots.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(-2, -2);
        dl.topMargin = px(26);
        dl.bottomMargin = px(34);
        pad.addView(dots, dl);
        pad.addView(buildKeys());
        padCancel = new TextView(a);
        padCancel.setTextColor(Color.WHITE);
        padCancel.setTextSize(18);
        padCancel.setPadding(px(30), px(18), px(30), px(8));
        padCancel.setOnClickListener(v -> {
            if (entry.length() > 0) { entry = entry.substring(0, entry.length() - 1); drawDots(); updateCancel(); }
            else showHome();
        });
        pad.addView(padCancel);

        sheet = new FrameLayout(a);
        sheet.setBackgroundColor(0x99000000);
        sheet.setClickable(true);
        sheet.setVisibility(GONE);
        addView(sheet, new LayoutParams(-1, -1));
    }

    // ---- state ----

    private boolean enabled() { return sp.getBoolean("on", true); }
    private boolean hasCode() { return sp.contains("hash"); }
    private int digits() { return sp.getInt("digits", 6); }
    private boolean faceOn() { return sp.getBoolean("face", true); }
    private boolean ar() { return Locale.getDefault().getLanguage().equals("ar"); }
    private String t(String en, String arabic) { return ar() ? arabic : en; }
    private int px(float v) { return Math.round(v * dp); }

    /** Applies the saved look and the on/off state; at the start, and after the customizing. */
    private void refresh() {
        int w = Math.max(0, Math.min(WALLS.length - 1, sp.getInt("wall", 0)));
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, WALLS[w]);
        wallpaper.setBackground(g);
        int color = CLOCK_COLORS[Math.max(0, Math.min(CLOCK_COLORS.length - 1, sp.getInt("clockColor", 0)))];
        clock.setTextColor(color);
        dateView.setTextColor(color);
        int f = Math.max(0, Math.min(FONT_NAMES.length - 1, sp.getInt("font", 0)));
        Typeface tf;
        switch (f) {
            case 1: tf = Typeface.create("sans-serif-thin", Typeface.NORMAL); break;
            case 2: tf = Typeface.create("sans-serif-light", Typeface.NORMAL); break;
            case 3: tf = Typeface.create("serif", Typeface.BOLD); break;
            case 4: tf = Typeface.create("monospace", Typeface.BOLD); break;
            default: tf = Typeface.create("sans-serif", Typeface.BOLD);
        }
        clock.setTypeface(tf);
        dateView.setText(new SimpleDateFormat("EEEE d MMMM", Locale.getDefault()).format(new Date()));
        if (!enabled()) {
            locked = false;
            setVisibility(GONE);
        } else if (locked) {
            setVisibility(VISIBLE);
        }
    }

    /** The screen went off (or the start): the lock comes up at once, ahead of the next wake. */
    private void lock() {
        if (!enabled()) return;
        locked = true;
        cancelFace();
        animating = false;
        setTranslationY(0);
        setAlpha(1f);
        sheet.setVisibility(GONE);
        sheetShown = false;
        padLayer.setVisibility(GONE);
        padShown = false;
        homeLayer.setAlpha(1f);
        entry = "";
        refresh();
        setVisibility(VISIBLE);
    }

    private void unlock() {
        if (!locked || animating) return;
        animating = true;
        cancelFace();
        animate().translationY(-getHeight()).alpha(0f).setDuration(320)
                .setInterpolator(new android.view.animation.DecelerateInterpolator())
                .withEndAction(() -> {
                    animating = false;
                    locked = false;
                    setVisibility(GONE);
                    setTranslationY(0);
                    setAlpha(1f);
                    padLayer.setVisibility(GONE);
                    padShown = false;
                    homeLayer.setAlpha(1f);
                }).start();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && locked && getVisibility() == VISIBLE) postDelayed(this::startFace, 400);
    }

    // ---- home layer: the clock, the swipe, the long press ----

    private boolean homeTouch(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downY = e.getRawY();
                downAt = SystemClock.uptimeMillis();
                postDelayed(longPress, 700);
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dy = downY - e.getRawY();
                if (Math.abs(dy) > px(14)) removeCallbacks(longPress);
                if (dy > 0 && !animating) setTranslationY(-dy * 0.6f);
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                removeCallbacks(longPress);
                float dy = downY - e.getRawY();
                long dt = Math.max(1, SystemClock.uptimeMillis() - downAt);
                boolean swiped = e.getActionMasked() == MotionEvent.ACTION_UP
                        && (dy > getHeight() * 0.12f || (dy > px(60) && dy / dt > 0.8f));
                if (swiped) {
                    if (hasCode()) {
                        animate().translationY(0).setDuration(160).start();
                        beginPad(Mode.UNLOCK, null);
                    } else {
                        setTranslationY(-dy * 0.6f);
                        unlock();
                    }
                } else {
                    animate().translationY(0).setDuration(200).start();
                }
                return true;
            }
            default:
                return true;
        }
    }

    private void showHome() {
        padShown = false;
        entry = "";
        padLayer.animate().alpha(0f).setDuration(180).withEndAction(() -> {
            if (!padShown) padLayer.setVisibility(GONE);
        }).start();
        homeLayer.animate().alpha(1f).setDuration(180).start();
    }

    // ---- the passcode pad ----

    private View buildKeys() {
        LinearLayout grid = new LinearLayout(act);
        grid.setOrientation(LinearLayout.VERTICAL);
        int[][] rows = {{1, 2, 3}, {4, 5, 6}, {7, 8, 9}, {-1, 0, -1}};
        for (int[] row : rows) {
            LinearLayout r = new LinearLayout(act);
            r.setGravity(Gravity.CENTER);
            for (int d : row) {
                if (d < 0) {
                    r.addView(new View(act), new LinearLayout.LayoutParams(px(84), px(84)));
                    continue;
                }
                r.addView(key(d), new LinearLayout.LayoutParams(px(84), px(84)));
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) r.getChildAt(r.getChildCount() - 1).getLayoutParams();
                lp.setMargins(px(10), px(7), px(10), px(7));
            }
            grid.addView(r);
        }
        return grid;
    }

    private View key(int d) {
        LinearLayout k = new LinearLayout(act);
        k.setOrientation(LinearLayout.VERTICAL);
        k.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x33FFFFFF);
        bg.setStroke(px(1), 0x33FFFFFF);
        k.setBackground(bg);
        TextView n = new TextView(act);
        n.setText(String.valueOf(d));
        n.setTextColor(Color.WHITE);
        n.setTextSize(32);
        n.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        n.setGravity(Gravity.CENTER);
        k.addView(n);
        if (d >= 2 && d <= 9) {
            TextView l = new TextView(act);
            l.setText(LETTERS[d - 1]);
            l.setTextColor(Color.WHITE);
            l.setTextSize(9);
            l.setGravity(Gravity.CENTER);
            k.addView(l);
        }
        k.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                bg.setColor(0x88FFFFFF);
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                press(d);
            } else if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                bg.setColor(0x33FFFFFF);
            }
            return true;
        });
        return k;
    }

    private void beginPad(Mode m, Runnable ok) {
        if (sheetShown) closeSheet();
        mode = m;
        onSuccess = ok;
        entry = "";
        firstEntry = "";
        padShown = true;
        padTitle.setText(titleFor(m));
        drawDots();
        updateCancel();
        padLayer.setAlpha(0f);
        padLayer.setVisibility(VISIBLE);
        padLayer.animate().alpha(1f).setDuration(200).start();
        homeLayer.animate().alpha(0f).setDuration(200).start();
        if (m == Mode.UNLOCK) startFace();
    }

    private String titleFor(Mode m) {
        switch (m) {
            case NEW: return t("Enter a New Passcode", "أدخل رمزاً جديداً");
            case CONFIRM: return t("Re-enter your Passcode", "أعد إدخال الرمز");
            default: return t("Enter Passcode", "أدخل الرمز");
        }
    }

    private int length() { return (mode == Mode.NEW || mode == Mode.CONFIRM) ? newDigits : digits(); }

    private void drawDots() {
        dots.removeAllViews();
        int n = length();
        for (int i = 0; i < n; i++) {
            View d = new View(act);
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            if (i < entry.length()) g.setColor(Color.WHITE);
            else { g.setColor(0x00000000); g.setStroke(px(1.5f), Color.WHITE); }
            d.setBackground(g);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px(14), px(14));
            lp.setMargins(px(9), 0, px(9), 0);
            dots.addView(d, lp);
        }
    }

    private void updateCancel() {
        padCancel.setText(entry.length() > 0 ? t("Delete", "حذف") : t("Cancel", "إلغاء"));
    }

    private long lockedUntil() { return sp.getLong("until", 0); }

    private void press(int d) {
        long wait = lockedUntil() - System.currentTimeMillis();
        if (wait > 0 && (mode == Mode.UNLOCK || mode == Mode.VERIFY)) {
            long m = (wait + 59999) / 60000;
            padTitle.setText(t("Try again in " + m + " min", "حاول بعد " + m + " د"));
            return;
        }
        if (entry.length() >= length()) return;
        entry += d;
        drawDots();
        updateCancel();
        if (entry.length() == length()) postDelayed(this::complete, 120);
    }

    private void complete() {
        String code = entry;
        switch (mode) {
            case UNLOCK:
            case VERIFY:
                if (check(code)) {
                    sp.edit().putInt("fails", 0).putLong("until", 0).apply();
                    Runnable ok = onSuccess;
                    if (mode == Mode.UNLOCK) { unlock(); }
                    else { hidePadNow(); if (ok != null) ok.run(); }
                } else {
                    wrong();
                }
                break;
            case NEW:
                firstEntry = code;
                mode = Mode.CONFIRM;
                entry = "";
                padTitle.setText(titleFor(mode));
                drawDots();
                updateCancel();
                break;
            case CONFIRM:
                if (code.equals(firstEntry)) {
                    save(code);
                    Runnable ok = onSuccess;
                    hidePadNow();
                    if (ok != null) ok.run();
                } else {
                    mode = Mode.NEW;
                    padTitle.setText(t("Passcodes Did Not Match. Try Again.", "الرمزان غير متطابقين. حاول مجدداً."));
                    shake();
                    entry = "";
                    firstEntry = "";
                    drawDots();
                    updateCancel();
                }
                break;
            default:
                break;
        }
    }

    private void hidePadNow() {
        padShown = false;
        entry = "";
        padLayer.setVisibility(GONE);
        homeLayer.setAlpha(1f);
    }

    private void wrong() {
        int fails = sp.getInt("fails", 0) + 1;
        SharedPreferences.Editor ed = sp.edit().putInt("fails", fails);
        if (fails % 5 == 0) {
            long min = LOCKOUT_MIN[Math.min(LOCKOUT_MIN.length - 1, fails / 5 - 1)];
            ed.putLong("until", System.currentTimeMillis() + min * 60000);
            padTitle.setText(t("Try again in " + min + " min", "حاول بعد " + min + " د"));
        } else {
            padTitle.setText(t("Wrong Passcode", "الرمز خاطئ"));
        }
        ed.apply();
        shake();
        entry = "";
        drawDots();
        updateCancel();
    }

    private void shake() {
        performHapticFeedback(HapticFeedbackConstants.REJECT);
        dots.animate().translationX(px(14)).setDuration(60).withEndAction(() ->
                dots.animate().translationX(-px(14)).setDuration(90).withEndAction(() ->
                        dots.animate().translationX(0).setDuration(60).start()).start()).start();
    }

    private static String hash(String code, byte[] salt) {
        try {
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] h = f.generateSecret(new PBEKeySpec(code.toCharArray(), salt, 20000, 256)).getEncoded();
            return Base64.encodeToString(h, Base64.NO_WRAP);
        } catch (java.security.GeneralSecurityException e) {
            return "";
        }
    }

    private boolean check(String code) {
        String salt = sp.getString("salt", null), h = sp.getString("hash", null);
        if (salt == null || h == null) return true;
        return h.equals(hash(code, Base64.decode(salt, Base64.NO_WRAP)));
    }

    private void save(String code) {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        sp.edit().putString("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString("hash", hash(code, salt)).putInt("digits", code.length())
                .putInt("fails", 0).putLong("until", 0).apply();
    }

    /** Forgotten passcode: `adb shell am broadcast -n dev.idroid.panel/.LockResetReceiver` (shell only: it holds DUMP). */
    public static void reset(Context c) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove("hash").remove("salt").putInt("fails", 0).putLong("until", 0).apply();
    }

    // ---- Face ID ----

    private boolean faceAvailable() {
        if (Build.VERSION.SDK_INT < 30) return false;
        BiometricManager bm = act.getSystemService(BiometricManager.class);
        return bm != null && bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK)
                == BiometricManager.BIOMETRIC_SUCCESS;
    }

    private void startFace() {
        if (faceRunning || !locked || !hasCode() || !faceOn() || sheetShown || !faceAvailable()) return;
        if (getVisibility() != VISIBLE || !hasWindowFocus()) return;
        faceRunning = true;
        faceCancel = new CancellationSignal();
        try {
            BiometricPrompt p = new BiometricPrompt.Builder(act)
                    .setTitle("Face ID")
                    .setNegativeButton(t("Use Passcode", "استخدم الرمز"), act.getMainExecutor(), (d, w) -> { })
                    .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
                    .setConfirmationRequired(false)
                    .build();
            p.authenticate(faceCancel, act.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) {
                    faceRunning = false;
                    if (mode == Mode.UNLOCK || !padShown) unlock();
                }
                @Override public void onAuthenticationError(int code, CharSequence msg) { faceRunning = false; }
            });
        } catch (RuntimeException e) {
            faceRunning = false;
            android.util.Log.w("iDroid", "Face ID unavailable", e);
        }
    }

    private void cancelFace() {
        if (faceCancel != null) { try { faceCancel.cancel(); } catch (RuntimeException e) { /* done */ } }
        faceCancel = null;
        faceRunning = false;
    }

    // ---- customizing (a long press on the clock) ----

    private void customize() {
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        if (hasCode()) beginPad(Mode.VERIFY, this::openSheet);
        else openSheet();
    }

    private void closeSheet() {
        sheetShown = false;
        sheet.setVisibility(GONE);
        refresh();
    }

    private void openSheet() {
        cancelFace();
        sheetShown = true;
        sheet.removeAllViews();
        ScrollView sv = new ScrollView(act);
        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(px(22), px(20), px(22), px(20));
        GradientDrawable cb = new GradientDrawable();
        cb.setColor(0xE62C2C2E);
        cb.setCornerRadius(px(28));
        card.setBackground(cb);
        sv.addView(card);
        int w = Math.min(px(560), getWidth() > 0 ? getWidth() - px(32) : px(560));
        LayoutParams lp = new LayoutParams(w, -2, Gravity.CENTER);
        lp.topMargin = px(24);
        lp.bottomMargin = px(24);
        sheet.addView(sv, lp);

        card.addView(head(t("Customize Lock Screen", "تخصيص شاشة القفل")));
        card.addView(toggle(t("Lock Screen", "شاشة القفل"), enabled(), on -> sp.edit().putBoolean("on", on).apply()));
        card.addView(label(t("Passcode", "رمز المرور")));
        LinearLayout digitsRow = row();
        if (!hasCode()) {
            digitsRow.addView(chip("4", newDigits == 4, v -> { newDigits = 4; openSheet(); }));
            digitsRow.addView(chip("6", newDigits == 6, v -> { newDigits = 6; openSheet(); }));
            digitsRow.addView(action(t("Set Passcode", "تعيين رمز"), v -> beginPad(Mode.NEW, this::openSheet)));
        } else {
            digitsRow.addView(action(t("Change", "تغيير"), v -> {
                newDigits = digits();
                beginPad(Mode.VERIFY, () -> beginPad(Mode.NEW, this::openSheet));
            }));
            digitsRow.addView(action(t("Turn Off", "إيقاف"), v ->
                    beginPad(Mode.VERIFY, () -> { reset(act); openSheet(); })));
        }
        card.addView(digitsRow);
        boolean face = faceAvailable();
        card.addView(toggle("Face ID", face && faceOn(), on -> sp.edit().putBoolean("face", on).apply()));
        if (!face) card.addView(note(t("Face ID is not offered to apps on this tablet; the passcode is used.",
                "هذا التابلت لا يتيح بصمة الوجه للتطبيقات، فيُستخدم الرمز.")));

        card.addView(label(t("Wallpaper", "الخلفية")));
        HorizontalScrollView hs = new HorizontalScrollView(act);
        LinearLayout sw = row();
        for (int i = 0; i < WALLS.length; i++) {
            final int idx = i;
            View s = new View(act);
            GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, WALLS[i]);
            g.setCornerRadius(px(14));
            if (sp.getInt("wall", 0) == i) g.setStroke(px(3), Color.WHITE);
            s.setBackground(g);
            s.setOnClickListener(v -> { sp.edit().putInt("wall", idx).apply(); refresh(); openSheet(); });
            LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(px(64), px(86));
            sl.rightMargin = px(10);
            sw.addView(s, sl);
        }
        hs.addView(sw);
        card.addView(hs);

        card.addView(label(t("Clock Style", "نمط الساعة")));
        HorizontalScrollView fs = new HorizontalScrollView(act);
        LinearLayout fr = row();
        for (int i = 0; i < FONT_NAMES.length; i++) {
            final int idx = i;
            fr.addView(chip(FONT_NAMES[i][ar() ? 1 : 0], sp.getInt("font", 0) == i,
                    v -> { sp.edit().putInt("font", idx).apply(); refresh(); openSheet(); }));
        }
        fs.addView(fr);
        card.addView(fs);

        card.addView(label(t("Clock Color", "لون الساعة")));
        HorizontalScrollView cs = new HorizontalScrollView(act);
        LinearLayout cr = row();
        for (int i = 0; i < CLOCK_COLORS.length; i++) {
            final int idx = i;
            View s = new View(act);
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(CLOCK_COLORS[i]);
            g.setStroke(px(sp.getInt("clockColor", 0) == i ? 3 : 1), sp.getInt("clockColor", 0) == i ? 0xFF0A84FF : 0x66FFFFFF);
            s.setBackground(g);
            s.setOnClickListener(v -> { sp.edit().putInt("clockColor", idx).apply(); refresh(); openSheet(); });
            LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(px(44), px(44));
            sl.rightMargin = px(12);
            cr.addView(s, sl);
        }
        cs.addView(cr);
        card.addView(cs);

        TextView done = action(t("Done", "تم"), v -> closeSheet());
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, -2);
        dlp.topMargin = px(22);
        done.setLayoutParams(dlp);
        done.setGravity(Gravity.CENTER);
        card.addView(done);
        sheet.setVisibility(VISIBLE);
    }

    private interface OnToggle { void on(boolean v); }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(act);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, px(6), 0, px(6));
        return r;
    }

    private TextView head(String s) {
        TextView v = new TextView(act);
        v.setText(s);
        v.setTextColor(Color.WHITE);
        v.setTextSize(22);
        v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        v.setPadding(0, 0, 0, px(10));
        return v;
    }

    private TextView label(String s) {
        TextView v = new TextView(act);
        v.setText(s);
        v.setTextColor(0xFF9A9AA0);
        v.setTextSize(13);
        v.setPadding(0, px(16), 0, px(4));
        return v;
    }

    private TextView note(String s) {
        TextView v = new TextView(act);
        v.setText(s);
        v.setTextColor(0xFF9A9AA0);
        v.setTextSize(12);
        return v;
    }

    private View toggle(String s, boolean on, OnToggle cb) {
        LinearLayout r = row();
        TextView l = new TextView(act);
        l.setText(s);
        l.setTextColor(Color.WHITE);
        l.setTextSize(17);
        r.addView(l, new LinearLayout.LayoutParams(0, -2, 1f));
        Switch sw = new Switch(act);
        sw.setChecked(on);
        sw.setOnCheckedChangeListener((b, v) -> cb.on(v));
        r.addView(sw);
        return r;
    }

    private TextView chip(String s, boolean sel, View.OnClickListener l) {
        TextView v = new TextView(act);
        v.setText(s);
        v.setTextSize(15);
        v.setTextColor(sel ? Color.BLACK : Color.WHITE);
        v.setPadding(px(16), px(8), px(16), px(8));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(px(18));
        g.setColor(sel ? Color.WHITE : 0x33FFFFFF);
        v.setBackground(g);
        v.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = px(10);
        v.setLayoutParams(lp);
        return v;
    }

    private TextView action(String s, View.OnClickListener l) {
        TextView v = new TextView(act);
        v.setText(s);
        v.setTextSize(16);
        v.setTextColor(Color.WHITE);
        v.setPadding(px(18), px(10), px(18), px(10));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(px(18));
        g.setColor(0xFF0A84FF);
        v.setBackground(g);
        v.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = px(10);
        v.setLayoutParams(lp);
        return v;
    }
}
