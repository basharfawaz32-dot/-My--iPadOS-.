// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

/** Controls on the Android side of the panel. */
final class PanelControls {
    private static final int INK = 0xfff1f3f5, MUTED = 0xffb2bfca, ACCENT = 0xff99e4d1,
            RED = 0xffffada8, SHEET = 0xff1a212a, TILE = 0xff27313c;

    private static int dp(Context c, int v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }
    private static GradientDrawable shape(Context c, int color, int radius) {
        GradientDrawable g = new GradientDrawable(); g.setColor(color); g.setCornerRadius(dp(c, radius)); return g;
    }
    private static RippleDrawable press(Context c, int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x28788799), shape(c, color, radius), null);
    }
    private static TextView text(Context c, int label, int sp, int color) {
        TextView v = new TextView(c); v.setText(label); v.setTextSize(sp); v.setTextColor(color);
        v.setGravity(Gravity.CENTER); v.setIncludeFontPadding(false); return v;
    }
    private static void medium(TextView v) { v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL)); }
    private static ImageView icon(Context c, int res, int tint) {
        ImageView icon = new ImageView(c); icon.setImageResource(res); icon.setColorFilter(tint);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO); return icon;
    }
    private static void pad(View v, int l, int t, int r, int b) {
        Context c=v.getContext(); v.setPadding(dp(c,l),dp(c,t),dp(c,r),dp(c,b));
    }

    static Dialog confirmRestart(Activity c, Runnable confirmed) {
        Dialog dialog = new Dialog(c);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(shape(c,SHEET,24));
        pad(card,18,18,18,18);

        ScrollView scroll = new ScrollView(c);
        scroll.setFillViewport(false);
        LinearLayout message = new LinearLayout(c);
        message.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(message);
        // The confirmation buttons keep their space when the message wraps or the window is short.
        card.addView(scroll,new LinearLayout.LayoutParams(-1,-2,1f));

        LinearLayout heading = new LinearLayout(c);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        ImageView badge = icon(c,R.drawable.nav_restart,RED);
        badge.setBackground(shape(c,0xff432c34,14));
        pad(badge,10,10,10,10);
        heading.addView(badge,dp(c,40),dp(c,40));
        TextView title = text(c,R.string.nav_confirm_restart,20,INK);
        medium(title); title.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0,-2,1);
        titleLp.setMarginStart(dp(c,12)); heading.addView(title,titleLp);
        message.addView(heading);

        TextView detail = text(c,R.string.nav_restart_detail,14,MUTED);
        detail.setGravity(Gravity.START); pad(detail,0,12,0,0); message.addView(detail);

        LinearLayout buttons = new LinearLayout(c);
        buttons.setBaselineAligned(false);
        Button cancel = choice(c,android.R.string.cancel,TILE,INK);
        Button restart = choice(c,R.string.nav_restart,0xff64323d,0xffffe4e0);
        buttons.addView(cancel,new LinearLayout.LayoutParams(0,-1,1));
        LinearLayout.LayoutParams positive = new LinearLayout.LayoutParams(0,-1,1);
        positive.setMarginStart(dp(c,8)); buttons.addView(restart,positive);
        LinearLayout.LayoutParams actions = new LinearLayout.LayoutParams(-1,-2);
        actions.topMargin = dp(c,18);
        card.addView(buttons,actions);
        cancel.setOnClickListener(v -> dialog.dismiss());
        restart.setOnClickListener(v -> { dialog.dismiss(); confirmed.run(); });

        dialog.setContentView(card);
        dialog.setCanceledOnTouchOutside(true);
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(.48f);
        dialog.show();
        Rect visible = new Rect();
        c.getWindow().getDecorView().getWindowVisibleDisplayFrame(visible);
        int width = Math.min(dp(c,312),visible.width()-dp(c,32));
        if (width>0) window.setLayout(width,WindowManager.LayoutParams.WRAP_CONTENT);
        cancel.requestFocus();
        return dialog;
    }

    private static Button choice(Context c, int label, int background, int ink) {
        Button b = new Button(c);
        b.setText(label); b.setTextColor(ink); b.setTextSize(14); b.setAllCaps(false);
        medium(b); b.setMinHeight(dp(c,48)); b.setMinimumHeight(dp(c,48));
        b.setMinWidth(0); b.setMinimumWidth(0); pad(b,8,8,8,8);
        b.setBackground(press(c,background,13));
        return b;
    }

    interface Action { void run(int id); }
    static PopupWindow menu(Activity c, View anchor, boolean panelRunning,
                            java.util.function.BooleanSupplier ready,
                            GuestQuickActions guest, Action handler) {
        View root = c.findViewById(android.R.id.content);
        Rect visible = new Rect(); root.getWindowVisibleDisplayFrame(visible);
        int margin = dp(c,12), w = Math.min(dp(c,292), visible.width()-2*margin);
        if (w <= 0 || visible.height() <= 2*margin) return null;
        ScrollView sheet = new ScrollView(c); sheet.setBackground(shape(c,SHEET,24)); sheet.setClipToOutline(true);
        LinearLayout body = new LinearLayout(c); body.setOrientation(LinearLayout.VERTICAL); pad(body,12,14,12,12); sheet.addView(body);
        TextView title = text(c,R.string.quick_actions,15,INK); medium(title); title.setGravity(Gravity.START);
        pad(title,6,0,6,10); body.addView(title);
        PopupWindow window = new PopupWindow(sheet,w,-2,true);
        window.setBackgroundDrawable(shape(c,SHEET,24)); window.setElevation(dp(c,10)); window.setOutsideTouchable(true);
        window.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        java.util.ArrayList<View> guestTiles = new java.util.ArrayList<>();
        boolean navigate = ready.getAsBoolean();
        TextView network = guest == null ? null : new TextView(c);
        int[] ids = {R.id.guest_back,R.id.guest_home,R.id.guest_switcher,R.id.pick_ipa,R.id.panel_settings,R.id.power_off};
        int[] labels = {R.string.guest_back,R.string.guest_home,R.string.guest_switcher,R.string.pick_ipa,R.string.panel_settings,R.string.power_off};
        int[] icons = {R.drawable.action_back,R.drawable.action_home,R.drawable.action_switcher,R.drawable.action_install,R.drawable.action_settings,R.drawable.action_power};
        addTiles(c, body, window, handler, ids, labels, icons, panelRunning, navigate, false, guestTiles);
        if (guest != null) {
            View divider = new View(c);
            divider.setBackgroundColor(0xff36414d);
            divider.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams rule = new LinearLayout.LayoutParams(-1,dp(c,1));
            rule.setMargins(dp(c,4),dp(c,12),dp(c,4),dp(c,12));
            body.addView(divider,rule);
            int[] actions = {R.id.quick_control,R.id.quick_notifications,R.id.quick_wifi,
                    R.id.quick_location,R.id.quick_assist,R.id.quick_restart};
            int[] names = {R.string.nav_control,R.string.nav_notifications,R.string.nav_wifi,
                    R.string.nav_location,R.string.nav_enable_assist,R.string.nav_restart};
            int[] art = {R.drawable.nav_control,R.drawable.action_notifications,R.drawable.nav_wifi,
                    R.drawable.nav_location,R.drawable.nav_assist,R.drawable.nav_restart};
            addTiles(c, body, window, handler, actions, names, art, panelRunning, navigate, true, guestTiles);
            network.setTextSize(12); network.setTextColor(MUTED);
            pad(network,6,10,6,0); body.addView(network);
            network.setText(guest.network());
        }
        sheet.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.UNSPECIFIED);
        int h=Math.min(sheet.getMeasuredHeight(),visible.height()-2*margin); window.setHeight(h);
        int x=visible.centerX()-w/2, y=visible.centerY()-h/2;
        if (anchor != null && anchor.isAttachedToWindow()) {
            int[] pos=new int[2]; anchor.getLocationOnScreen(pos);
            x=pos[0]+anchor.getWidth()/2-w/2;
            int gap=dp(c,8), below=pos[1]+anchor.getHeight()+gap;
            y=below+h<=visible.bottom-margin?below:pos[1]-gap-h;
        }
        x=Math.max(visible.left+margin,Math.min(x,visible.right-margin-w));
        y=Math.max(visible.top+margin,Math.min(y,visible.bottom-margin-h));
        window.showAtLocation(root,Gravity.TOP|Gravity.LEFT,x,y);
        Runnable refresh = new Runnable() {
            private boolean enabled = navigate;
            private long nextNetwork = android.os.SystemClock.uptimeMillis() + 2000;
            @Override public void run() {
                if (!window.isShowing()) return;
                boolean current = ready.getAsBoolean();
                if (current != enabled) {
                    enabled = current;
                    for (View tile : guestTiles) setTileEnabled(tile, enabled);
                }
                long now = android.os.SystemClock.uptimeMillis();
                if (network != null && now >= nextNetwork) {
                    network.setText(guest.network());
                    nextNetwork = now + 2000;
                }
                sheet.postDelayed(this, 350);
            }
        };
        window.setOnDismissListener(() -> sheet.removeCallbacks(refresh));
        sheet.postDelayed(refresh, 350);
        return window;
    }

    private static void setTileEnabled(View tile, boolean enabled) {
        tile.setFocusable(enabled);
        tile.setEnabled(enabled);
        tile.setAlpha(enabled?1f:.4f);
    }

    private static void addTiles(Activity c, LinearLayout body, PopupWindow window, Action handler,
                                 int[] ids, int[] labels, int[] icons,
                                 boolean panelRunning, boolean navigate, boolean guestOnly,
                                 java.util.List<View> guestTiles) {
        for (int i=0; i<ids.length; ) {
            LinearLayout row = new LinearLayout(c); row.setBaselineAligned(false);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1,-2);
            if (i>0) rowLp.topMargin = dp(c,6); body.addView(row,rowLp);
            for (int col=0; col<2; col++,i++) {
                final int id=ids[i];
                boolean power=id==R.id.power_off || id==R.id.quick_restart;
                boolean needsGuest=guestOnly ? id!=R.id.quick_restart : i<3;
                boolean enabled=power ? panelRunning : !needsGuest || navigate;
                LinearLayout tile = new LinearLayout(c) {
                    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
                        super.onInitializeAccessibilityNodeInfo(info); info.setClassName(Button.class.getName());
                    }
                };
                tile.setId(id); tile.setGravity(Gravity.CENTER); tile.setOrientation(LinearLayout.VERTICAL);
                tile.setBackground(press(c,TILE,14)); tile.setMinimumHeight(dp(c,64)); pad(tile,4,8,4,8);
                tile.addView(icon(c,icons[i],power?RED:(i<3&&!guestOnly)?ACCENT:MUTED),dp(c,21),dp(c,21));
                TextView label=text(c,labels[i],13,power?RED:INK); label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                pad(label,0,4,0,0); tile.addView(label); tile.setContentDescription(c.getString(labels[i]));
                tile.setOnClickListener(v -> { window.dismiss(); handler.run(id); });
                if (needsGuest) guestTiles.add(tile);
                setTileEnabled(tile, enabled);
                LinearLayout.LayoutParams cell=new LinearLayout.LayoutParams(0,-1,1); if(col!=0) cell.leftMargin=dp(c,6); row.addView(tile,cell);
            }
        }
    }

    static View powerPage(Context c, int state, Runnable action) {
        LinearLayout page=new LinearLayout(c); page.setOrientation(LinearLayout.VERTICAL); page.setGravity(Gravity.CENTER);
        page.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,new int[]{0xff18232c,0xff10161d,0xff0e141a})); pad(page,24,24,24,24);
        ImageView badge=icon(c,R.drawable.action_power,ACCENT); badge.setBackground(shape(c,0xff253e40,28)); pad(badge,17,17,17,17);
        page.addView(badge,dp(c,66),dp(c,66));
        TextView title=text(c,state==GuestPower.OFF?R.string.guest_off:state==GuestPower.STOPPING?R.string.powering_off:R.string.power_off_failed,24,INK);
        medium(title); pad(title,0,20,0,6); page.addView(title);
        if(state==GuestPower.OFF) page.addView(text(c,R.string.power_on_hint,15,MUTED));
        if(state!=GuestPower.STOPPING) {
            Button button=new Button(c); button.setText(state==GuestPower.OFF?R.string.power_on:R.string.retry_shutdown);
            button.setAllCaps(false); button.setTextSize(16); medium(button); button.setTextColor(0xff122522);
            button.setBackground(press(c,ACCENT,28)); pad(button,32,12,32,12); button.setMinWidth(dp(c,146)); button.setMinHeight(dp(c,50));
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);lp.topMargin=dp(c,24);page.addView(button,lp); button.setOnClickListener(v->action.run());
        }
        return page;
    }

    private PanelControls() { }
}
