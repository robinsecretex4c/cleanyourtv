package com.gathin.tvhome;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The light button's card (Compagnon home screen): the panel's real backlight for the day and for the night
 * screen. Up/Down pick the line, Left/Right change it, applied at once so the result shows: the day's value is
 * set for good (the Compagnon app writes picture_backlight), the night's is shown while its line is picked and
 * kept for the night screen (NightActivity.nightBacklight). OK or Back close, with the day's light back.
 */
final class LightPicker {
    private static final int DAY_MIN = 10, DAY_MAX = 100, DAY_STEP = 4, NIGHT_MIN = 1, NIGHT_MAX = 40, NIGHT_STEP = 1;

    private final Activity activity;
    private final CompanionPanel panel;
    private final View returnFocus;
    private final float density;
    private int day, night, row;
    private final TextView[] values = new TextView[2];
    private final View[] fills = new View[2];
    private final LinearLayout[] rows = new LinearLayout[2];

    private LightPicker(Activity a, CompanionPanel p, View back) {
        activity = a;
        panel = p;
        returnFocus = back;
        density = a.getResources().getDisplayMetrics().density;
        day = Settings.Global.getInt(a.getContentResolver(), "picture_backlight", 68);
        night = NightActivity.nightBacklight(a);
    }

    static void show(Activity a, CompanionPanel p, View back) {
        new LightPicker(a, p, back).open();
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    private TextView text(String s, int sp, int color, Typeface tf) {
        TextView t = new TextView(activity);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (tf != null) t.setTypeface(tf);
        t.setIncludeFontPadding(false);
        return t;
    }

    private void open() {
        Typeface regular = null, medium = null;
        try {
            regular = activity.getResources().getFont(R.font.outfit_regular);
            medium = activity.getResources().getFont(R.font.outfit_medium);
        } catch (RuntimeException ignored) {
            // the system font then
        }
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(26), dp(22), dp(26), dp(20));
        GradientDrawable glass = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xD9202024, 0xD90C0C0E});
        glass.setCornerRadius(dp(28));
        glass.setStroke(Math.max(1, dp(1)), 0x47FFFFFF);
        card.setBackground(glass);
        TextView title = text("Luminosité", 20, 0xFFFFFFFF, medium);
        title.setGravity(Gravity.CENTER);
        card.addView(title, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        String[] names = {"Écran", "Écran de nuit"};
        for (int i = 0; i < 2; i++) {
            LinearLayout r = new LinearLayout(activity);
            r.setOrientation(LinearLayout.HORIZONTAL);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(dp(16), dp(12), dp(16), dp(12));
            r.addView(text(names[i], 17, 0xFFFFFFFF, medium), new LinearLayout.LayoutParams(dp(140), ViewGroup.LayoutParams.WRAP_CONTENT));
            FrameLayout bar = new FrameLayout(activity);
            GradientDrawable track = new GradientDrawable();
            track.setColor(0x26FFFFFF);
            track.setCornerRadius(dp(3));
            bar.setBackground(track);
            View fill = new View(activity);
            GradientDrawable fd = new GradientDrawable();
            fd.setColor(0xE6FFFFFF);
            fd.setCornerRadius(dp(3));
            fill.setBackground(fd);
            bar.addView(fill, new FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT));
            fills[i] = fill;
            r.addView(bar, new LinearLayout.LayoutParams(dp(220), dp(6)));
            TextView v = text("", 17, 0xFFFFFFFF, regular);
            v.setGravity(Gravity.END);
            values[i] = v;
            r.addView(v, new LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT));
            rows[i] = r;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(i == 0 ? 16 : 6);
            card.addView(r, lp);
        }
        TextView hint = text("▲ ▼ choisir   ·   ◀ ▶ régler   ·   OK pour fermer", 13, 0x99FFFFFF, regular);
        hint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hp.topMargin = dp(14);
        card.addView(hint, hp);

        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(card);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);   // the screen must show as its light changes
            w.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.setOnKeyListener((d, code, e) -> {
            boolean arrow = code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
                    || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN;
            if (e.getAction() != KeyEvent.ACTION_DOWN) return arrow;
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP: pick(0); return true;
                case KeyEvent.KEYCODE_DPAD_DOWN: pick(1); return true;
                case KeyEvent.KEYCODE_DPAD_LEFT: change(-1); return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT: change(1); return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_NUMPAD_ENTER:
                    d.dismiss();
                    return true;
                default:
                    return false;
            }
        });
        dialog.setOnDismissListener(d -> {
            panel.sendArg(NightActivity.MSG_BACKLIGHT, -1);   // the day's light again
            if (returnFocus != null) returnFocus.requestFocus();
        });
        render();
        dialog.show();
    }

    private void pick(int r) {
        if (r == row) return;
        row = r;
        // the night's line shows the night's light; the day's line, the day's
        panel.sendArg(NightActivity.MSG_BACKLIGHT, row == 1 ? night : -1);
        render();
    }

    private void change(int dir) {
        if (row == 0) {
            day = Math.max(DAY_MIN, Math.min(DAY_MAX, day + dir * DAY_STEP));
            panel.sendArg(CompanionPanel.MSG_BACKLIGHT_DAY, day);
        } else {
            night = Math.max(NIGHT_MIN, Math.min(NIGHT_MAX, night + dir * NIGHT_STEP));
            NightAlarm.prefs(activity).edit().putInt("nuit", night).apply();
            panel.sendArg(NightActivity.MSG_BACKLIGHT, night);
        }
        render();
    }

    private void render() {
        int[] v = {day, night}, max = {DAY_MAX, NIGHT_MAX};
        for (int i = 0; i < 2; i++) {
            values[i].setText(String.valueOf(v[i]));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(16));
            bg.setColor(i == row ? 0x1FFFFFFF : 0);
            if (i == row) bg.setStroke(Math.max(1, dp(1)), 0x66FFFFFF);
            rows[i].setBackground(bg);
            ViewGroup.LayoutParams lp = fills[i].getLayoutParams();
            lp.width = Math.round(dp(220) * v[i] / (float) max[i]);
            fills[i].setLayoutParams(lp);
        }
    }
}
