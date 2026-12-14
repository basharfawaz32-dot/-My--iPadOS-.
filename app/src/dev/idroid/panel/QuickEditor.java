// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.function.IntConsumer;

/** A live preview and a draft shared by the two pages of the navigation menu. */
final class QuickEditor {
    private final Activity activity;
    private final Ui ui;
    private final ScrollView scroll;
    private final LinearLayout body;
    private QuickLayout draft;

    static void show(Activity activity) {
        QuickEditor editor = new QuickEditor(activity);
        new AlertDialog.Builder(activity, R.style.Idroid_Dialog)
                .setTitle(R.string.nav_customize)
                .setView(editor.scroll)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.nav_editor_save, (d, which) -> editor.draft.save(activity))
                .show();
    }

    private QuickEditor(Activity activity) {
        this.activity = activity;
        ui = new Ui(activity);
        scroll = new ScrollView(activity);
        body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        body.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        scroll.addView(body);
        render(QuickLayout.read(activity));
    }

    private void render(QuickLayout layout) {
        // 恢复默认也只替换草稿。取消或返回时，正在使用的菜单保持原样。
        draft = layout;
        body.removeAllViews();
        scroll.scrollTo(0, 0);
        ImageView preview = new ImageView(activity);
        preview.setImageResource(R.drawable.quick_button);
        preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        body.addView(preview, ui.dp(64), ui.dp(64));
        slider(R.string.nav_editor_size, 40, 64, layout.size, value -> {
            layout.size = value;
            preview.setScaleX((value - 4) / 64f);
            preview.setScaleY((value - 4) / 64f);
        });
        slider(R.string.nav_editor_opacity, 40, 100, layout.opacity, value -> {
            layout.opacity = value;
            preview.setAlpha(value / 100f);
        });
        ui.label(body, activity.getString(R.string.nav_editor_hint), 13, ui.textSecondary);
        group(R.string.nav_editor_primary, layout.primary, QuickLayout.PRIMARY_ROWS);
        group(R.string.nav_editor_tools, layout.tools, QuickLayout.TOOL_ROWS);
        ui.button(body, activity.getString(R.string.nav_editor_reset), v -> render(new QuickLayout()));
    }

    private void slider(int label, int min, int max, int value, IntConsumer change) {
        TextView title = ui.label(body, activity.getString(label, value), 15, ui.textPrimary);
        title.setGravity(Gravity.CENTER);
        SeekBar bar = new SeekBar(activity);
        bar.setMin(min);
        bar.setMax(max);
        bar.setProgress(value);
        bar.setThumbTintList(ColorStateList.valueOf(ui.accent));
        bar.setProgressTintList(ColorStateList.valueOf(ui.accent));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(ui.line));
        bar.setId(View.generateViewId());
        title.setLabelFor(bar.getId());
        change.accept(value);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar b, int progress, boolean user) {
                title.setText(activity.getString(label, progress));
                change.accept(progress);
            }
            public void onStartTrackingTouch(SeekBar b) {}
            public void onStopTrackingTouch(SeekBar b) {}
        });
        body.addView(bar, LinearLayout.LayoutParams.MATCH_PARENT, ui.dp(48));
    }

    private void group(int heading, QuickAction[] slots, int... columns) {
        LinearLayout card = ui.card(body, activity.getString(heading));
        int index = 0;
        for (int count : columns) {
            LinearLayout row = new LinearLayout(activity);
            card.addView(row);
            for (int i = 0; i < count; i++) slot(row, slots, index++);
        }
    }

    private void slot(LinearLayout row, QuickAction[] slots, int index) {
        TextView tile = new TextView(activity);
        tile.setGravity(Gravity.CENTER);
        tile.setTextSize(12);
        // 长翻译和大字号允许整行随文本长高，外层页面可以滚动。
        tile.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
        tile.setCompoundDrawablePadding(ui.dp(4));
        tile.setPadding(ui.dp(4), ui.dp(8), ui.dp(4), ui.dp(8));
        tile.setMinimumHeight(ui.dp(76));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1);
        int gap = ui.dp(3);
        lp.setMargins(gap, gap, gap, gap);
        row.addView(tile, lp);
        bind(tile, slots[index]);
        boolean fixed = slots[index].command == null;
        tile.setTextColor(fixed ? ui.textSecondary : ui.textPrimary);
        if (fixed) {
            tile.setEnabled(false);
            tile.setCompoundDrawableTintList(ColorStateList.valueOf(ui.textSecondary));
            return;
        }
        tile.setBackground(new RippleDrawable(ColorStateList.valueOf(ui.line), ui.sheet(ui.dp(12)), null));
        tile.setOnClickListener(v -> {
            QuickAction[] options = QuickAction.choices();
            String[] names = new String[options.length];
            int selected = -1;
            for (int i = 0; i < options.length; i++) {
                names[i] = activity.getString(options[i].label);
                if (options[i] == slots[index]) selected = i;
            }
            ui.choose(activity.getString(R.string.nav_editor_choose), names, selected, which -> {
                slots[index] = options[which];
                bind(tile, slots[index]);
            });
        });
    }

    private void bind(TextView tile, QuickAction action) {
        tile.setText(action.label);
        tile.setTooltipText(tile.getText());
        tile.setCompoundDrawablesWithIntrinsicBounds(0, action.icon, 0, 0);
    }
}
