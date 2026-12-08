package com.gathin.tvhome;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The wallpaper button's chooser (Compagnon home screen with "companion_video"): a small glass card with the
 * background's thumbnail between two arrows. Left/Right switch the home screen's background at once (and it is
 * remembered); OK or Back close. The choices: the theme's companion.mp4, every video in the theme's "fonds"
 * folder (compagnon-tv/ajouter-fond.sh), and plain black. The black veil over the video stays as it is.
 */
final class WallpaperPicker {
    static final String BLACK = "noir";
    private static final String PREFS = "compagnon";
    private static final String KEY = "fond";

    private WallpaperPicker() {}

    /** {key, label}: key is the path under the theme directory, or BLACK. */
    static List<String[]> choices(Context c) {
        List<String[]> out = new ArrayList<>();
        File dir = Config.dir(c);
        if (dir != null && new File(dir, CompanionVideo.FILE_NAME).isFile()) {
            out.add(new String[]{CompanionVideo.FILE_NAME, "Vidéo d'origine"});
        }
        File[] vids = dir == null ? null : new File(dir, ThemeFiles.VIDEO_BACKGROUNDS)
                .listFiles((d, name) -> ThemeFiles.videoBackground(name));
        if (vids != null) {
            Arrays.sort(vids, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));   // newest first
            for (File f : vids) {
                String n = f.getName().substring(0, f.getName().length() - 4).replace('-', ' ').trim();
                if (n.isEmpty()) n = "Vidéo";
                out.add(new String[]{ThemeFiles.VIDEO_BACKGROUNDS + "/" + f.getName(),
                        Character.toUpperCase(n.charAt(0)) + n.substring(1)});
            }
        }
        out.add(new String[]{BLACK, "Fond noir"});
        return out;
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String chosenKey(Context c) {
        String k = prefs(c).getString(KEY, CompanionVideo.FILE_NAME);
        for (String[] ch : choices(c)) if (ch[0].equals(k)) return k;
        return choices(c).get(0)[0];   // the chosen video was removed: the first one
    }

    /** The clip to play, or null for plain black. */
    static File chosenFile(Context c) {
        String k = chosenKey(c);
        File dir = Config.dir(c);
        return BLACK.equals(k) || dir == null ? null : new File(dir, k);
    }

    // ------------------------------------------------------------------ the dialog

    static void show(Activity activity, CompanionVideo video, View returnFocus) {
        new WallpaperPicker.Card(activity, video, returnFocus).open();
    }

    private static final class Card {
        private final Activity activity;
        private final CompanionVideo video;
        private final View returnFocus;
        private final float density;
        private final List<String[]> choices;
        private final Map<String, Bitmap> thumbs = new HashMap<>();
        private final Handler main = new Handler(Looper.getMainLooper());
        private int index;
        private Dialog dialog;
        private ImageView image;
        private TextView label;
        private TextView counter;
        private boolean closed;

        Card(Activity activity, CompanionVideo video, View returnFocus) {
            this.activity = activity;
            this.video = video;
            this.returnFocus = returnFocus;
            this.density = activity.getResources().getDisplayMetrics().density;
            this.choices = choices(activity);
            String k = chosenKey(activity);
            for (int i = 0; i < choices.size(); i++) if (choices.get(i)[0].equals(k)) index = i;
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
            t.setGravity(Gravity.CENTER);
            return t;
        }

        void open() {
            Typeface regular = null, medium = null;
            try {
                regular = activity.getResources().getFont(R.font.outfit_regular);
                medium = activity.getResources().getFont(R.font.outfit_medium);
            } catch (RuntimeException ignored) {
                // the system font then
            }
            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setPadding(dp(26), dp(22), dp(26), dp(20));
            GradientDrawable glass = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{0xD9202024, 0xD90C0C0E});
            glass.setCornerRadius(dp(28));
            glass.setStroke(Math.max(1, dp(1)), 0x47FFFFFF);
            card.setBackground(glass);

            card.addView(text("Fond d'écran", 20, 0xFFFFFFFF, medium));

            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView left = text("‹", 40, 0xCCFFFFFF, regular);
            TextView right = text("›", 40, 0xCCFFFFFF, regular);
            left.setPadding(0, 0, dp(14), dp(6));
            right.setPadding(dp(14), 0, 0, dp(6));
            left.setOnClickListener(v -> move(-1));
            right.setOnClickListener(v -> move(1));
            FrameLayout frame = new FrameLayout(activity);
            GradientDrawable fb = new GradientDrawable();
            fb.setColor(0xFF000000);
            fb.setCornerRadius(dp(16));
            fb.setStroke(Math.max(1, dp(1)), 0x33FFFFFF);
            frame.setBackground(fb);
            frame.setClipToOutline(true);
            frame.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View v, android.graphics.Outline o) {
                    o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(16));
                }
            });
            image = new ImageView(activity);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            frame.addView(image, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            row.addView(left);
            row.addView(frame, new LinearLayout.LayoutParams(dp(320), dp(180)));
            row.addView(right);
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rp.topMargin = dp(16);
            card.addView(row, rp);

            label = text("", 17, 0xFFFFFFFF, medium);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(14);
            card.addView(label, lp);
            counter = text("", 13, 0x99FFFFFF, regular);
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cp.topMargin = dp(8);
            card.addView(counter, cp);

            dialog = new Dialog(activity);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setContentView(card);
            Window w = dialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);   // the background must show as it changes
                w.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            dialog.setOnKeyListener((d, code, e) -> {
                if (e.getAction() != KeyEvent.ACTION_DOWN) {
                    return code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT;
                }
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_LEFT: move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT: move(1); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER:
                    case KeyEvent.KEYCODE_ENTER:
                    case KeyEvent.KEYCODE_NUMPAD_ENTER:
                        d.dismiss();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_UP:
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        return true;
                    default:
                        return false;
                }
            });
            dialog.setOnDismissListener(d -> {
                closed = true;
                for (Bitmap b : thumbs.values()) if (b != null) b.recycle();
                thumbs.clear();
                if (returnFocus != null) returnFocus.requestFocus();
            });
            render();
            dialog.show();
            loadThumbs();
        }

        private void move(int d) {
            if (choices.size() < 2) return;
            index = (index + d + choices.size()) % choices.size();
            String k = choices.get(index)[0];
            prefs(activity).edit().putString(KEY, k).apply();
            if (video != null) video.setClip(chosenFile(activity));
            render();
        }

        private void render() {
            String[] ch = choices.get(index);
            label.setText(ch[1]);
            counter.setText((index + 1) + " / " + choices.size() + "   ·   ◀ ▶ pour changer, OK pour garder");
            Bitmap b = thumbs.get(ch[0]);
            image.setImageBitmap(b);
        }

        /** A frame of each video, decoded off the main thread, small. */
        private void loadThumbs() {
            File dir = Config.dir(activity);
            if (dir == null) return;
            new Thread(() -> {
                for (String[] ch : choices) {
                    if (closed) return;
                    if (BLACK.equals(ch[0])) continue;
                    Bitmap small = null;
                    MediaMetadataRetriever r = new MediaMetadataRetriever();
                    try {
                        r.setDataSource(new File(dir, ch[0]).getPath());
                        Bitmap f = r.getFrameAtTime(3_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                        if (f != null) {
                            int w = dp(320), h = Math.max(1, Math.round((float) f.getHeight() * w / f.getWidth()));
                            small = Bitmap.createScaledBitmap(f, w, h, true);
                            if (small != f) f.recycle();
                        }
                    } catch (RuntimeException ignored) {
                        // no thumbnail: the frame stays black
                    } finally {
                        try {
                            r.release();
                        } catch (Exception ignored) {
                            // already released
                        }
                    }
                    final Bitmap b = small;
                    main.post(() -> {
                        if (closed) {
                            if (b != null) b.recycle();
                            return;
                        }
                        thumbs.put(ch[0], b);
                        render();
                    });
                }
            }, "wallpaper-thumbs").start();
        }
    }
}
