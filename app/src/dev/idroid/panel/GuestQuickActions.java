// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;

/** Guest actions shared by the settings entry and the optional panel button. */
final class GuestQuickActions {
    static final String ACTION = "dev.idroid.panel.GUEST_QUICK_ACTIONS";
    private final MainActivity activity;
    private final PanelView panel;
    private final Ui ui;
    private final SharedPreferences prefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener changed = (p, key) -> {
        if (QuickButton.ENABLED.equals(key) || QuickLayout.SIZE.equals(key)
                || QuickLayout.OPACITY.equals(key)) updateButton();
    };
    private QuickButton floating;
    private boolean active;
    private Dialog dialog;
    private boolean restarting;

    GuestQuickActions(MainActivity activity, PanelView panel) {
        this.panel = panel;
        this.activity = activity;
        ui = new Ui(activity);
        prefs = activity.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    void setActive(boolean active) {
        this.active = active;
        if (active) prefs.registerOnSharedPreferenceChangeListener(changed);
        else {
            prefs.unregisterOnSharedPreferenceChangeListener(changed);
            close();
        }
        updateButton();
    }

    void onDensityChanged() {
        // 密度变化不再重建 Activity。取消旧菜单的长按，按新密度恢复已保存的大小和停靠位置。
        close();
        if (floating != null) {
            ViewGroup root = activity.findViewById(android.R.id.content);
            root.removeView(floating);
            floating = null;
        }
        updateButton();
    }

    private void updateButton() {
        boolean show = active && !restarting && dialog == null && QuickButton.enabled(prefs);
        if (show && floating == null) {
            floating = new QuickButton(activity, prefs, this::show, panel::home);
            floating.attach(activity.findViewById(android.R.id.content));
        }
        if (show) floating.apply(QuickLayout.read(activity));
        if (floating != null) floating.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void close() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    private int dp(int size) {
        return ui.dp(size);
    }

    private GradientDrawable background(int radius, int top, int bottom) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{top, bottom});
        g.setCornerRadius(dp(radius));
        g.setStroke(dp(1), 0x88ffffff);
        return g;
    }

    private LinearLayout.LayoutParams cell() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(76), dp(52));
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        return lp;
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER);
        row.setMotionEventSplittingEnabled(false);
        parent.addView(row);
        return row;
    }

    private ImageButton button(LinearLayout row, int icon, int label, Runnable action, boolean tile) {
        ImageButton b = new ImageButton(activity);
        b.setContentDescription(activity.getString(label));
        b.setTooltipText(activity.getString(label));
        b.setPadding(0, 0, 0, 0);
        b.setImageResource(icon);
        b.setScaleType(ImageView.ScaleType.CENTER);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x66ffffff),
                tile ? background(17, 0x558f99a8, 0x50293442) : null, background(tile ? 17 : 24, -1, -1)));
        b.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams small = new LinearLayout.LayoutParams(dp(48), dp(48));
        small.setMargins(dp(2), 0, dp(2), 0);
        row.addView(b, tile ? cell() : small);
        return b;
    }

    private void unavailable() {
        Toast.makeText(activity, R.string.nav_unavailable, Toast.LENGTH_SHORT).show();
    }

    private void perform(QuickAction action) {
        if (action == QuickAction.MORE) {
            page(true);
            return;
        }
        close();
        if (!action.command.run(activity, panel)) unavailable();
    }

    private String network() {
        ConnectivityManager cm = activity.getSystemService(ConnectivityManager.class);
        NetworkCapabilities n = cm.getNetworkCapabilities(cm.getActiveNetwork());
        if (n == null) return activity.getString(R.string.nav_offline);
        String transport = n.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi"
                : n.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? activity.getString(R.string.nav_mobile)
                : n.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? activity.getString(R.string.nav_ethernet) : activity.getString(R.string.nav_network);
        if (n.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transport += " · VPN";
        return transport + "\n" + activity.getString(n.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ? R.string.nav_online : R.string.nav_limited);
    }

    void show() {
        if (!active || restarting || dialog != null) return;
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setOnDismissListener(d -> {
            if (d == dialog) dialog = null;
            updateButton();
        });
        Window w = dialog.getWindow();
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        // 使用当前窗口内的坐标，分屏时不叠加屏幕偏移。关闭悬浮球后仍可从设置居中打开。
        if (floating != null && floating.isShown() && floating.anchor().isLaidOut()) {
            int[] xy = new int[2];
            floating.anchor().getLocationInWindow(xy);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.gravity = Gravity.LEFT | Gravity.TOP;
            lp.x = xy[0];
            lp.y = xy[1];
            w.setAttributes(lp);
        }
        page(false);
        // 先 setContentView 创建 DecorView，再让系统设置窗口模糊。
        if (Build.VERSION.SDK_INT >= 31) w.setBackgroundBlurRadius(dp(22));
        dialog.show();
        updateButton();
    }

    private void page(boolean more) {
        // 两页共用同一个窗口，切换时不会短暂露出悬浮球或让点按落到客体上。
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setMotionEventSplittingEnabled(false);
        int pad = dp(more ? 12 : 4);
        box.setPadding(pad, pad, pad, pad);
        QuickLayout layout = QuickLayout.read(activity);
        if (more) toolsHeader(box);
        QuickAction[] slots = more ? layout.tools : layout.primary;
        ArrayList<ImageButton> locations = new ArrayList<>();
        int i = 0;
        for (int columns : more ? QuickLayout.TOOL_ROWS : QuickLayout.PRIMARY_ROWS) {
            LinearLayout row = row(box);
            for (int k = 0; k < columns; ++k) {
                QuickAction action = slots[i++];
                if (action == QuickAction.RESTART) {
                    row.addView(new HoldPower(), cell());
                    continue;
                }
                ImageButton b = button(row, action.icon, action.label, () -> perform(action), more);
                if (columns == 1) b.getLayoutParams().width = dp(160);
                if (action == QuickAction.LOCATION) locations.add(b);
                if (action == QuickAction.CONTROL) {
                    b.setContentDescription(activity.getString(R.string.nav_control_hint));
                    b.setTooltipText(activity.getString(R.string.nav_control_hint));
                    b.setOnLongClickListener(v -> { perform(QuickAction.NOTIFICATIONS); return true; });
                }
            }
        }

        int width = dp(more ? 206 : 164);
        HorizontalScrollView horizontal = new HorizontalScrollView(activity);
        horizontal.setFillViewport(true);
        horizontal.addView(box, width, WindowManager.LayoutParams.WRAP_CONTENT);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(horizontal);
        dialog.setContentView(scroll);
        Window w = dialog.getWindow();
        w.setBackgroundDrawable(background(more ? 25 : 30, 0xcf525967, 0xdd20232b));
        w.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
        // 同一页的多个定位按钮共用一次查询。未知时保持中性，不用安卓状态推断客体开关。
        if (!locations.isEmpty()) GuestLocation.query(activity, enabled -> {
            if (enabled == null || !box.isAttachedToWindow()) return;
            for (ImageButton b : locations) {
                String label = activity.getString(enabled ? R.string.nav_location_on : R.string.nav_location_off);
                b.setContentDescription(label);
                b.setTooltipText(label);
                if (enabled) {
                    b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x66ffffff),
                            background(more ? 17 : 24, 0xff389bff, 0xff0063d9), null));
                } else {
                    b.setImageResource(R.drawable.nav_location_off);
                }
            }
        });
    }

    private void toolsHeader(LinearLayout box) {
        LinearLayout top = row(box);
        button(top, R.drawable.nav_back, R.string.back, () -> page(false), false);
        TextView net = new TextView(activity);
        net.setGravity(Gravity.CENTER);
        net.setTextColor(0xffffffff);
        net.setTextSize(12);
        net.setIncludeFontPadding(false);
        top.addView(net, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        net.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            private final Runnable refresh = new Runnable() {
                public void run() {
                    net.setText("Android\n" + network());
                    net.postDelayed(this, 2000);
                }
            };
            public void onViewAttachedToWindow(View v) { refresh.run(); }
            public void onViewDetachedFromWindow(View v) { net.removeCallbacks(refresh); }
        });
        if (MainActivity.hasPip(activity)) {
            button(top, R.drawable.nav_pip, R.string.settings_pip, () -> {
                close();
                if (!activity.enterSmallWindow()) unavailable();
            }, false);
        }
    }

    private void restart() {
        if (restarting) return;
        restarting = true;
        close();
        Context app = activity.getApplicationContext();
        new Thread(() -> {
            Kernel.restartPhone(app);
            activity.runOnUiThread(() -> {
                if (!activity.isFinishing() && !activity.isDestroyed()) activity.recreate();
            });
        }, "restart guest").start();
    }

    /** Release, leaving the tile, a second pointer or closing the dialog cancels the hold. */
    private final class HoldPower extends ImageButton {
        private static final long HOLD_MS = 1500;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private long since;
        private final Runnable fire = () -> {
            if (since == 0 || !isShown()) return;
            cancel();
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            restart();
        };

        HoldPower() {
            super(activity);
            setContentDescription(activity.getString(R.string.nav_restart));
            setScaleType(ScaleType.CENTER);
            setBackground(background(17, 0x666f4248, 0x60382026));
            setPadding(0, 0, 0, 0);
            setImageResource(R.drawable.nav_restart);
            setColorFilter(0xffff827c);
            // Keyboard and accessibility users confirm in a dialog instead of holding the screen.
            setOnClickListener(v -> new android.app.AlertDialog.Builder(activity)
                    .setMessage(R.string.nav_confirm_restart)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok, (d, which) -> restart()).show());
        }

        private void cancel() {
            since = 0;
            removeCallbacks(fire);
            invalidate();
        }

        @Override protected void onDetachedFromWindow() { cancel(); super.onDetachedFromWindow(); }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    since = SystemClock.uptimeMillis();
                    postDelayed(fire, HOLD_MS);
                    invalidate();
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (e.getX() < 0 || e.getY() < 0 || e.getX() >= getWidth() || e.getY() >= getHeight()) cancel();
                    break;
                default: cancel();
            }
            return true;
        }

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            float r = dp(19), x = getWidth() / 2f, y = getHeight() / 2f;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            paint.setColor(0x75ffa9a4);
            c.drawCircle(x, y, r, paint);
            if (since != 0) {
                paint.setColor(0xffff766e);
                c.drawArc(x-r, y-r, x+r, y+r, -90, Math.min(360f,
                        (SystemClock.uptimeMillis()-since) * 360f / HOLD_MS), false, paint);
                postInvalidateOnAnimation();
            }
        }
    }
}
