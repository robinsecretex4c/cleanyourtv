package com.gathin.tvhome;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.TypedValue;
import android.view.FocusFinder;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;

/**
 * Panneau « Compagnon » sur la moitié gauche de l'écran d'accueil (option config.json "companion_panel": true).
 *
 * Le panneau écoute (SpeechRecognizer, service de reconnaissance par défaut de la télé) et parle
 * (TextToSpeech) ; pour la réponse il envoie le texte au service com.robin.compagnon/.CompanionService,
 * qui garde la clé API et l'accès à internet. Le launcher n'a ni la clé ni la permission INTERNET.
 * Le service est protégé par une permission « signature » : il faut que le launcher et le Compagnon
 * soient signés avec la même clé (les deux compilés sur le même ordinateur).
 *
 * Navigation : Gauche depuis le bord gauche des applis → le bouton Parler ; Droite depuis le panneau →
 * retour à l'appli qui avait le focus. OK sur Parler : parler ; OK pendant qu'il parle : l'interrompre.
 * Aucun service d'accessibilité : Accueil et le volume ne sont pas touchés.
 */
final class CompanionPanel {
    static final String PKG = "com.robin.compagnon";
    private static final String SERVICE = PKG + ".CompanionService";
    private static final float WIDTH_FRACTION = 0.38f;

    // Protocole de CompanionService (com.robin.compagnon).
    private static final int MSG_HELLO = 1;
    /** To the Compagnon: arg2 = the day's backlight, set for good (LightPicker). */
    static final int MSG_BACKLIGHT_DAY = 8;
    private static final int MSG_BRIEF = 9;
    private static final int MSG_ASK = 2;
    private static final int MSG_PREVIEW = 4;
    private static final int MSG_STOP = 5;
    private static final int MSG_ANSWER = 10;
    private static final int MSG_ERROR = 11;
    private static final int MSG_SPEAK_END = 12;
    private static final String VOICE_GOOGLE = "google";
    /** OpenAI text-to-speech voices (gpt-4o-mini-tts), with a word on each. */
    private static final String[][] VOICES = {
            {VOICE_GOOGLE, "Voix de la télé", "Google, gratuite"},
            {"marin", "Marin", "naturelle, posée"}, {"cedar", "Cedar", "naturelle, grave"},
            {"alloy", "Alloy", "neutre"}, {"ash", "Ash", "claire"}, {"ballad", "Ballad", "douce"},
            {"coral", "Coral", "chaleureuse"}, {"echo", "Echo", "calme"}, {"fable", "Fable", "expressive"},
            {"nova", "Nova", "vive"}, {"onyx", "Onyx", "grave"}, {"sage", "Sage", "posée"},
            {"shimmer", "Shimmer", "lumineuse"}, {"verse", "Verse", "expressive"}};
    private static final String KEY_TEXT = "text";

    private enum State { IDLE, LISTENING, THINKING, SPEAKING }

    private final Activity activity;
    private final View appsSide;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final float density;
    private Typeface regular = Typeface.DEFAULT;
    private Typeface medium = Typeface.DEFAULT_BOLD;

    /** Full screen, above the apps: the card is the rounded rectangle cut out of it (see CardFrame). */
    private FrameLayout panel;
    private CardFrame card;
    private View slot;
    private TextView status;
    private TextView partial;
    private Button talk;
    private LinearLayout messages;
    private ScrollView scroll;

    private Messenger service;
    private boolean bound;
    private final Messenger incoming = new Messenger(new Handler(Looper.getMainLooper(), this::onReply));
    private int requestId;
    private int helloId = -1;

    private SpeechRecognizer recognizer;
    private TextToSpeech tts;
    private boolean ttsReady;
    private State state = State.IDLE;
    private String greeting;
    private boolean greetedThisVisit;
    private View lastAppFocus;
    private CompanionVideo video;
    private ConstellationView constellation;
    private TextView errorLine;
    // Card overlays: the menu (Up from the card), the conversation, the voices, a visual from the AI, a confirmation.
    private FrameLayout cardStage;
    private LinearLayout menu;
    private View menuHandle;
    private ScrollView voiceScroll;
    private LinearLayout voiceList;
    private FrameLayout info;
    private TextView confirm;
    private JSONObject pendingAction;
    private Intent pendingIntent;
    private boolean serviceSpeaking;
    private int previewId = -1;
    private String appNamesCache;
    private long appNamesAt;
    private final java.util.Random rnd = new java.util.Random();
    private final Runnable hideInfo = this::closeInfo;
    private final Runnable cancelPending = this::cancelAction;
    private final Runnable wordTick = new Runnable() {
        @Override public void run() {
            if (!serviceSpeaking) return;
            if (constellation != null && rnd.nextInt(5) != 0) constellation.onWord();
            main.postDelayed(this, 180 + rnd.nextInt(140));
        }
    };
    private final Runnable hideError = () -> { if (errorLine != null) errorLine.setVisibility(View.GONE); };

    /** The panel when the theme asks for it and the Compagnon app is installed; null otherwise (nothing changes). */
    static CompanionPanel attach(Activity activity) {
        JSONObject cfg = readConfig(activity);
        if (!cfg.optBoolean("companion_panel", false)) return null;
        try {
            activity.getPackageManager().getPackageInfo(PKG, 0);
        } catch (PackageManager.NameNotFoundException e) {
            return null;   // Compagnon absent: the home screen stays as it was
        }
        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content == null || content.getChildCount() != 1) return null;
        View root = content.getChildAt(0);
        CompanionPanel p = new CompanionPanel(activity, root);
        content.removeView(root);
        // stage (black) -> [optional full-screen video, split -> [floating glass card, the apps]]
        FrameLayout stage = new FrameLayout(activity);
        stage.setBackgroundColor(0xFF000000);
        LinearLayout split = new LinearLayout(activity);
        split.setOrientation(LinearLayout.HORIZONTAL);
        int screenW = activity.getResources().getDisplayMetrics().widthPixels;
        int panelW = Math.round(screenW * WIDTH_FRACTION);
        if (cfg.optBoolean("companion_video", false)) {
            // While it plays the apps' own plain background steps aside so the video shows behind them too.
            // The clip is the one chosen with the wallpaper button (WallpaperPicker), companion.mp4 at first.
            p.video = CompanionVideo.behind(stage, WallpaperPicker.chosenFile(activity), cfg.optInt("companion_video_dim", 30), root);
        }
        // The card floats: a margin all round, a little less on the apps' side.
        // The slot only keeps the card's place in the row; the card itself is drawn by the full-screen layer
        // above (p.panel), so it can unfold over the apps while talking without anything being laid out again.
        View slot = new View(activity);
        slot.setPadding(p.dp(26), p.dp(26), p.dp(10), p.dp(26));
        p.slot = slot;
        split.addView(slot, new LinearLayout.LayoutParams(panelW, ViewGroup.LayoutParams.MATCH_PARENT));
        split.addView(root, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        stage.addView(split, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        stage.addView(p.build(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        slot.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> p.card.place());
        content.addView(stage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        p.bind();
        p.tts = new TextToSpeech(activity.getApplicationContext(), p::onTtsInit);
        return p;
    }

    /** The pushed theme's config.json (tools/theme.sh), or an empty object: every option is off by default. */
    static JSONObject readConfig(Context ctx) {
        File dir = Config.dir(ctx);
        if (dir == null) return new JSONObject();
        File f = new File(dir, Config.FILE_NAME);
        if (!f.isFile() || f.length() > 64 * 1024) return new JSONObject();
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int n = 0, r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            return new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private CompanionPanel(Activity activity, View appsSide) {
        this.activity = activity;
        this.appsSide = appsSide;
        this.density = activity.getResources().getDisplayMetrics().density;
        try {
            regular = activity.getResources().getFont(R.font.outfit_regular);
            medium = activity.getResources().getFont(R.font.outfit_medium);
        } catch (RuntimeException ignored) {
            // the system font then
        }
    }

    // ------------------------------------------------------------------ view

    private View build() {
        panel = new FrameLayout(activity);
        panel.setClipChildren(false);
        // header and partial are kept (status text, the words heard so far) but not shown in the card

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("Jarvis", 26, 0xFFFFFFFF, medium);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        status = text("", 12, 0xB3FFFFFF, medium);
        status.setLetterSpacing(0.14f);
        status.setAllCaps(true);
        header.addView(status);
        header.setVisibility(View.GONE);   // no text in the card: the constellation shows what the Compagnon does

        scroll = new ScrollView(activity);
        scroll.setFocusable(false);
        scroll.setFillViewport(true);
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(dp(40));
        scroll.setVerticalScrollBarEnabled(false);
        messages = new LinearLayout(activity);
        messages.setOrientation(LinearLayout.VERTICAL);
        messages.setPadding(dp(16), dp(64), dp(16), dp(20));
        scroll.addView(messages);
        scroll.setVisibility(View.GONE);

        partial = text("", 17, 0x99FFFFFF, regular);
        partial.setGravity(Gravity.END);
        partial.setMinHeight(dp(26));
        partial.setVisibility(View.GONE);

        talk = new Button(activity);
        talk.setText("Parler");
        talk.setAllCaps(false);
        talk.setTypeface(medium);
        talk.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        talk.setStateListAnimator(null);
        talk.setTextColor(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {}}, new int[]{0xFF111111, 0xFFFFFFFF}));
        talk.setBackground(null);   // the focus rim is drawn by the card (CardFrame), so it follows its edges
        talk.setFocusable(true);
        talk.setId(View.generateViewId());
        talk.setNextFocusUpId(talk.getId());
        talk.setNextFocusDownId(talk.getId());
        talk.setNextFocusLeftId(talk.getId());
        talk.setOnClickListener(v -> onTalkPressed());
        // The whole card: the constellation, the talk button over it (no text, a brighter rim when focused),
        // and a short line at the bottom that only shows for an error.
        FrameLayout stage = new FrameLayout(activity);
        // full screen from the start (its GL surface is made once), drawn inside the card's rectangle
        constellation = new ConstellationView(activity, 200);
        panel.addView(constellation, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        talk.setText("");
        talk.setContentDescription("Parler à Jarvis");
        stage.addView(talk, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        errorLine = text("", 14, 0xFFFFD6D9, regular);
        errorLine.setGravity(Gravity.CENTER);
        errorLine.setPadding(dp(18), dp(8), dp(18), dp(8));
        errorLine.setVisibility(View.GONE);
        FrameLayout.LayoutParams ep = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        ep.bottomMargin = dp(16);
        stage.addView(errorLine, ep);
        addOverlays(stage);
        cardStage = stage;
        panel.addView(stage, new FrameLayout.LayoutParams(0, 0));
        card = new CardFrame(activity, panel, stage, constellation, appsSide, glass(), dp(30), dp(26));
        card.slotRect = r -> {
            if (slot == null) return false;
            r.set(slot.getLeft() + slot.getPaddingLeft(), slot.getTop() + slot.getPaddingTop(),
                    slot.getRight() - slot.getPaddingRight(), slot.getBottom() - slot.getPaddingBottom());
            return r.width() > 0;
        };
        talk.setOnFocusChangeListener((v, has) -> {
            card.setFocused(has);
            if (menuHandle != null) menuHandle.setVisibility(has && !card.isOpen() ? View.VISIBLE : View.INVISIBLE);
            if (has && !greetedThisVisit && greeting != null && state == State.IDLE) {
                greetedThisVisit = true;
                speak(greeting);
            }
        });

        setState(State.IDLE);
        return panel;
    }

    /** The overlays over the constellation, in z order: visual, conversation, voices, menu, confirmation. */
    private void addOverlays(FrameLayout stage) {
        int M = ViewGroup.LayoutParams.MATCH_PARENT, W = ViewGroup.LayoutParams.WRAP_CONTENT;
        info = new FrameLayout(activity);
        info.setPadding(dp(22), dp(22), dp(22), dp(22));
        info.setVisibility(View.GONE);
        stage.addView(info, new FrameLayout.LayoutParams(M, M));

        scroll.setBackgroundColor(0xD9050507);
        stage.addView(scroll, new FrameLayout.LayoutParams(M, M));

        voiceScroll = new ScrollView(activity);
        voiceScroll.setBackgroundColor(0xD9050507);
        voiceScroll.setVerticalScrollBarEnabled(false);
        voiceList = new LinearLayout(activity);
        voiceList.setOrientation(LinearLayout.VERTICAL);
        voiceList.setPadding(dp(16), dp(64), dp(16), dp(20));
        voiceScroll.addView(voiceList);
        voiceScroll.setVisibility(View.GONE);
        stage.addView(voiceScroll, new FrameLayout.LayoutParams(M, M));

        // A small bar at the top while the card has focus: Up opens the menu.
        menuHandle = new View(activity);
        GradientDrawable hb = new GradientDrawable();
        hb.setColor(0x80FFFFFF);
        hb.setCornerRadius(dp(2));
        menuHandle.setBackground(hb);
        menuHandle.setVisibility(View.INVISIBLE);
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(dp(34), dp(4), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        hp.topMargin = dp(10);
        stage.addView(menuHandle, hp);

        menu = new LinearLayout(activity);
        menu.setOrientation(LinearLayout.HORIZONTAL);
        menu.setGravity(Gravity.CENTER);
        menu.setPadding(dp(12), dp(14), dp(12), 0);
        menu.addView(menuButton("Conversation", this::showConversation));
        menu.addView(menuButton("Voix", this::showVoices));
        menu.addView(menuButton("Nuit", () -> {
            closeOverlays();
            NightActivity.start(activity);
        }));
        menu.addView(menuButton("Applis", () -> {
            closeOverlays();
            if (activity instanceof MainActivity) ((MainActivity) activity).onLibraryRequested();
        }));
        menu.setVisibility(View.GONE);
        stage.addView(menu, new FrameLayout.LayoutParams(M, W, Gravity.TOP));

        confirm = text("", 15, 0xFFFFFFFF, medium);
        confirm.setGravity(Gravity.CENTER);
        confirm.setLineSpacing(0, 1.2f);
        confirm.setPadding(dp(16), dp(12), dp(16), dp(12));
        GradientDrawable cb = new GradientDrawable();
        cb.setColor(0xE6101014);
        cb.setStroke(Math.max(1, dp(1)), 0x66FFFFFF);
        cb.setCornerRadius(dp(18));
        confirm.setBackground(cb);
        confirm.setVisibility(View.GONE);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(M, W, Gravity.BOTTOM);
        cp.setMargins(dp(16), 0, dp(16), dp(18));
        stage.addView(confirm, cp);
    }

    private Button menuButton(String label, Runnable action) {
        Button b = new Button(activity);
        b.setText(label);
        b.setAllCaps(false);
        b.setTypeface(medium);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setStateListAnimator(null);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        b.setTextColor(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {}}, new int[]{0xFF111111, 0xFFFFFFFF}));
        b.setBackground(pill(0x33FFFFFF, 0xFFFFFFFF, dp(16)));
        b.setFocusable(true);
        b.setOnClickListener(v -> action.run());
        b.setOnFocusChangeListener((v, has) -> {
            if (!has) main.post(() -> {
                View f = activity.getCurrentFocus();
                if (menu.getVisibility() == View.VISIBLE && (f == null || !isInside(f, menu))) menu.setVisibility(View.GONE);
            });
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(4), 0, dp(4), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private StateListDrawable pill(int off, int on, int radius) {
        GradientDrawable a = new GradientDrawable();
        a.setColor(on);
        a.setCornerRadius(radius);
        GradientDrawable b = new GradientDrawable();
        b.setColor(off);
        b.setStroke(Math.max(1, dp(1)), 0x29FFFFFF);
        b.setCornerRadius(radius);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, a);
        s.addState(new int[]{}, b);
        return s;
    }

    // ------------------------------------------------------------------ menu, conversation, voices

    private void openMenu() {
        closeInfo();
        menu.setVisibility(View.VISIBLE);
        menu.getChildAt(0).requestFocus();
    }

    private boolean anyOverlay() {
        return menu.getVisibility() == View.VISIBLE || scroll.getVisibility() == View.VISIBLE
                || voiceScroll.getVisibility() == View.VISIBLE;
    }

    /** Closes the menu, the conversation and the voices, and gives the focus back to the card. */
    private void closeOverlays() {
        boolean had = isInside(activity.getCurrentFocus(), cardStage) && activity.getCurrentFocus() != talk;
        menu.setVisibility(View.GONE);
        scroll.setVisibility(View.GONE);
        scroll.setFocusable(false);
        voiceScroll.setVisibility(View.GONE);
        voiceList.removeAllViews();
        if (had) talk.requestFocus();
    }

    private void showConversation() {
        closeOverlays();
        menu.setVisibility(View.GONE);
        if (messages.getChildCount() == 0) addBubble("Pas encore de conversation.", Kind.BOT);
        scroll.setVisibility(View.VISIBLE);
        scroll.setFocusable(true);
        scroll.requestFocus();
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        scroll.requestFocus();
    }

    private android.content.SharedPreferences prefs() {
        return activity.getSharedPreferences("compagnon", Context.MODE_PRIVATE);
    }

    private String voice() {
        return prefs().getString("voice", VOICE_GOOGLE);
    }

    private void showVoices() {
        closeOverlays();
        String current = voice();
        View focus = null;
        TextView head = text("Voix de Jarvis", 18, 0xFFFFFFFF, medium);
        head.setPadding(dp(6), 0, 0, dp(10));
        voiceList.addView(head);
        for (String[] v : VOICES) {
            Button b = new Button(activity);
            boolean on = v[0].equals(current);
            b.setText((on ? "✓  " : "     ") + v[1] + "  ·  " + v[2]);
            b.setAllCaps(false);
            b.setTypeface(on ? medium : regular);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            b.setStateListAnimator(null);
            b.setMinHeight(0);
            b.setMinimumHeight(0);
            b.setPadding(dp(14), dp(10), dp(14), dp(10));
            b.setTextColor(new android.content.res.ColorStateList(
                    new int[][]{{android.R.attr.state_focused}, {}}, new int[]{0xFF111111, 0xFFFFFFFF}));
            b.setBackground(pill(on ? 0x33FFFFFF : 0x00000000, 0xFFFFFFFF, dp(14)));
            b.setOnClickListener(x -> chooseVoice(v[0]));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(4);
            voiceList.addView(b, lp);
            if (on) focus = b;
        }
        voiceScroll.setVisibility(View.VISIBLE);
        if (focus == null) focus = voiceList.getChildAt(1);
        focus.requestFocus();
    }

    private void chooseVoice(String v) {
        prefs().edit().putString("voice", v).apply();
        chooseVoiceMark(v);
        stopSpeech();
        requestId++;
        if (VOICE_GOOGLE.equals(v)) {
            speak("Bonjour, c'est la voix de la télé.");
        } else {
            previewId = requestId;
            Bundle b = new Bundle();
            b.putString("voice", v);
            b.putString(KEY_TEXT, "Salut, c'est ma nouvelle voix. Elle te plaît ?");
            if (send(MSG_PREVIEW, previewId, b)) setState(State.THINKING);
        }
    }

    /** Marks the chosen voice without rebuilding the list (the focus stays where it is). */
    private void chooseVoiceMark(String v) {
        for (int i = 1; i < voiceList.getChildCount(); i++) {
            Button b = (Button) voiceList.getChildAt(i);
            String[] d = VOICES[i - 1];
            boolean on = d[0].equals(v);
            b.setText((on ? "✓  " : "     ") + d[1] + "  ·  " + d[2]);
            b.setTypeface(on ? medium : regular);
            b.setBackground(pill(on ? 0x33FFFFFF : 0x00000000, 0xFFFFFFFF, dp(14)));
        }
    }

    // ------------------------------------------------------------------ what the AI shows and opens

    private void showInfo(JSONObject p, byte[] image) {
        info.removeAllViews();
        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xB3050507);
        bg.setStroke(Math.max(1, dp(1)), 0x33FFFFFF);
        bg.setCornerRadius(dp(22));
        col.setBackground(bg);
        col.setPadding(dp(20), dp(18), dp(20), dp(18));
        String type = p.optString("type");
        TextView title = text(p.optString("titre"), 20, 0xFFFFFFFF, medium);
        title.setLineSpacing(0, 1.1f);
        col.addView(title);
        org.json.JSONArray items = p.optJSONArray("elements");
        if (items == null) items = new org.json.JSONArray();
        String unit = p.optString("unite", "");
        int M = ViewGroup.LayoutParams.MATCH_PARENT, W = ViewGroup.LayoutParams.WRAP_CONTENT;
        if (("barres".equals(type) || "courbe".equals(type)) && items.length() > 0) {
            int n = items.length();
            String[] labels = new String[n];
            double[] values = new double[n];
            for (int i = 0; i < n; i++) {
                JSONObject e = items.optJSONObject(i);
                labels[i] = e == null ? "" : e.optString("label");
                values[i] = e == null ? 0 : e.optDouble("valeur", 0);
                if (Double.isNaN(values[i])) values[i] = 0;
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(M, 0, 1f);
            lp.topMargin = dp(14);
            col.addView(new CompanionChart(activity, labels, values, "courbe".equals(type), unit, regular), lp);
        } else if ("image".equals(type) && image != null) {
            android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeByteArray(image, 0, image.length);
            if (bm != null) {
                android.widget.ImageView iv = new android.widget.ImageView(activity);
                iv.setImageBitmap(bm);
                iv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(M, 0, 1f);
                lp.topMargin = dp(14);
                col.addView(iv, lp);
            }
        } else if ("chiffres".equals(type)) {
            for (int i = 0; i < items.length() && i < 4; i++) {
                JSONObject e = items.optJSONObject(i);
                if (e == null) continue;
                String big = e.optString("texte", "");
                if (big.isEmpty() && e.has("valeur")) big = CompanionChart.format(e.optDouble("valeur"), unit);
                TextView v = text(big, 34, 0xFFFFFFFF, medium);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(M, W);
                lp.topMargin = dp(16);
                col.addView(v, lp);
                TextView l = text(e.optString("label"), 14, 0xB3FFFFFF, regular);
                l.setPadding(0, dp(4), 0, 0);
                col.addView(l);
            }
        } else {
            for (int i = 0; i < items.length() && i < 8; i++) {
                JSONObject e = items.optJSONObject(i);
                if (e == null) continue;
                String t = e.optString("label");
                if (!e.optString("texte", "").isEmpty()) t += " · " + e.optString("texte");
                TextView v = text("•  " + t, 16, 0xFFF4F4F4, regular);
                v.setLineSpacing(0, 1.12f);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(M, W);
                lp.topMargin = dp(10);
                col.addView(v, lp);
            }
        }
        boolean fill = col.getChildCount() > 1 && col.getChildAt(1).getLayoutParams() instanceof LinearLayout.LayoutParams
                && ((LinearLayout.LayoutParams) col.getChildAt(1).getLayoutParams()).weight > 0;
        info.addView(col, new FrameLayout.LayoutParams(M, fill ? M : W, Gravity.CENTER));
        info.setVisibility(View.VISIBLE);
        if (constellation != null) constellation.setAlpha(0.35f);
        main.removeCallbacks(hideInfo);
        main.postDelayed(hideInfo, 20000);
    }

    private void closeInfo() {
        main.removeCallbacks(hideInfo);
        if (info != null && info.getVisibility() == View.VISIBLE) {
            info.setVisibility(View.GONE);
            info.removeAllViews();
        }
        if (constellation != null) constellation.setAlpha(1f);
    }

    /** open_app / open_url from the AI: nothing opens until OK on the card. */
    private void proposeAction(JSONObject a) {
        String type = a.optString("type");
        Intent intent = null;
        String what = null;
        if ("open_app".equals(type)) {
            Object[] app = findApp(a.optString("nom"));
            if (app == null) {
                addBubble("Je ne trouve pas l'appli « " + a.optString("nom") + " » sur la télé.", Kind.ERROR);
                return;
            }
            intent = (Intent) app[1];
            what = (String) app[0];
        } else if ("open_url".equals(type)) {
            android.net.Uri u = android.net.Uri.parse(a.optString("url").trim());
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("https") && !scheme.equals("http") || u.getHost() == null) {
                addBubble("Adresse web invalide.", Kind.ERROR);
                return;
            }
            intent = new Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE);
            // A browser can list several activities (this TV's has a phone one and a TV one): take the TV one.
            android.content.pm.ResolveInfo pick = null;
            for (android.content.pm.ResolveInfo r : activity.getPackageManager().queryIntentActivities(intent, 0)) {
                // Android TV's "no browser" stub only shows an error: never pick it.
                if (r.activityInfo.packageName.startsWith("com.google.android.tv.frameworkpackagestubs")) continue;
                String cls = r.activityInfo.name.substring(r.activityInfo.name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                if (pick == null || cls.contains("tv")) pick = r;
            }
            if (pick != null) intent.setComponent(new ComponentName(pick.activityInfo.packageName, pick.activityInfo.name));
            what = "la page " + u.getHost().replaceFirst("^www\\.", "");
        }
        if (intent == null) return;
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        pendingAction = a;
        pendingIntent = intent;
        confirm.setText("Ouvrir " + what + " ?\nOK pour ouvrir · Retour pour annuler");
        confirm.setVisibility(View.VISIBLE);
        if (!talk.isFocused()) {
            View f = activity.getCurrentFocus();
            if (f != null && isInside(f, appsSide)) lastAppFocus = f;
            talk.requestFocus();
        }
        main.removeCallbacks(cancelPending);
        main.postDelayed(cancelPending, 25000);
    }

    private void cancelAction() {
        main.removeCallbacks(cancelPending);
        pendingAction = null;
        pendingIntent = null;
        if (confirm != null) confirm.setVisibility(View.GONE);
    }

    private void runAction() {
        Intent i = pendingIntent;
        cancelAction();
        if (i == null) return;
        stopSpeech();
        setState(State.IDLE);
        try {
            activity.startActivity(i);
        } catch (RuntimeException e) {
            addBubble(Intent.ACTION_VIEW.equals(i.getAction())
                    ? "Aucun navigateur sur la télé pour ouvrir cette page." : "Impossible d'ouvrir l'appli.", Kind.ERROR);
        }
    }

    /** The launchable apps: {label, launch intent}, TV launcher entries first. */
    private java.util.List<Object[]> apps() {
        PackageManager pm = activity.getPackageManager();
        java.util.List<Object[]> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String cat : new String[]{Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER}) {
            Intent q = new Intent(Intent.ACTION_MAIN).addCategory(cat);
            for (android.content.pm.ResolveInfo r : pm.queryIntentActivities(q, 0)) {
                String pkg = r.activityInfo.packageName;
                if (pkg.equals(activity.getPackageName()) || pkg.equals(PKG) || !seen.add(pkg)) continue;
                Intent li = new Intent(Intent.ACTION_MAIN).addCategory(cat)
                        .setComponent(new ComponentName(pkg, r.activityInfo.name));
                out.add(new Object[]{String.valueOf(r.loadLabel(pm)), li, pkg});
            }
        }
        return out;
    }

    private String appNames() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (appNamesCache == null || now - appNamesAt > 120000) {
            StringBuilder sb = new StringBuilder();
            for (Object[] a : apps()) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(a[0]);
            }
            appNamesCache = sb.toString();
            appNamesAt = now;
        }
        return appNamesCache;
    }

    private static String norm(String s) {
        s = java.text.Normalizer.normalize(s == null ? "" : s, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
        return s.replaceAll("[^a-z0-9]", "");
    }

    /** The best app for a spoken name: same name, then a name that starts or contains it, then the package. */
    private Object[] findApp(String name) {
        String q = norm(name);
        if (q.isEmpty()) return null;
        Object[] best = null;
        int bestScore = 0;
        for (Object[] a : apps()) {
            String l = norm((String) a[0]);
            String pkg = ((String) a[2]).toLowerCase(Locale.ROOT);
            int score = l.equals(q) ? 100 : l.startsWith(q) || q.startsWith(l) && l.length() >= 3 ? 60
                    : l.contains(q) ? 40 : pkg.contains(q) ? 30 : 0;
            if (score > bestScore) {
                bestScore = score;
                best = a;
            }
        }
        return best;
    }

    /**
     * Frosted glass without blur (RenderEffect needs Android 12; this TV runs 11): a dark tinted translucent
     * fill, a soft white sheen at the top, and a thin bright rim, in a card with big rounded corners.
     */
    private android.graphics.drawable.Drawable glass() {
        float r = dp(30);
        // the dark glass and its top sheen in one fill (one full-card blend instead of two: the card unfolds
        // to nearly the whole screen): 55 % black, lit 15 % white at the top, 3 % in the middle
        GradientDrawable fill = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x9A262626, 0x8F080808, 0x8C000000});
        fill.setCornerRadius(r);
        GradientDrawable rim = new GradientDrawable();
        rim.setCornerRadius(r);
        rim.setColor(0);
        rim.setStroke(Math.max(1, dp(1)), 0x47FFFFFF);
        return new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{fill, rim});
    }

    private TextView text(String s, int sp, int color, Typeface tf) {
        TextView t = new TextView(activity);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(tf);
        t.setIncludeFontPadding(false);
        return t;
    }

    private enum Kind { USER, BOT, ERROR }

    private void addBubble(String s, Kind kind) {
        if (kind == Kind.ERROR && errorLine != null) {
            errorLine.bringToFront();
            errorLine.setText(s);
            errorLine.setVisibility(View.VISIBLE);
            main.removeCallbacks(hideError);
            main.postDelayed(hideError, 9000);
        }
        TextView tv = text(s, kind == Kind.ERROR ? 15 : 18,
                kind == Kind.ERROR ? 0xFFFFD6D9 : 0xFFF4F4F4, regular);
        tv.setIncludeFontPadding(true);
        tv.setLineSpacing(0, 1.12f);
        tv.setPadding(dp(18), dp(10), dp(18), dp(10));
        GradientDrawable b = new GradientDrawable();
        float r = dp(20), small = dp(6);
        if (kind == Kind.USER) {
            b.setColor(0x38FFFFFF);
            b.setStroke(Math.max(1, dp(1)), 0x29FFFFFF);
            b.setCornerRadii(new float[]{r, r, r, r, small, small, r, r});
        } else if (kind == Kind.BOT) {
            b.setColor(0x1FFFFFFF);
            b.setStroke(Math.max(1, dp(1)), 0x29FFFFFF);
            b.setCornerRadii(new float[]{r, r, r, r, r, r, small, small});
        } else {
            b.setColor(0x99701820);
            b.setCornerRadius(dp(12));
        }
        tv.setBackground(b);
        tv.setFocusable(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        lp.gravity = kind == Kind.USER ? Gravity.END : Gravity.START;
        if (kind == Kind.USER) lp.leftMargin = dp(36); else lp.rightMargin = dp(36);
        messages.addView(tv, lp);
        while (messages.getChildCount() > 30) messages.removeViewAt(0);
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private final Runnable fold = () -> {
        if (state == State.IDLE && pendingAction == null && card != null) {
            card.close();
            if (menuHandle != null && talk.hasFocus()) menuHandle.setVisibility(View.VISIBLE);
        }
    };

    private void setState(State s) {
        state = s;
        if (card != null) {
            main.removeCallbacks(fold);
            if (s != State.IDLE) {
                if (menuHandle != null) menuHandle.setVisibility(View.INVISIBLE);
                card.open();
            } else if (card.isOpen()) {
                main.postDelayed(fold, 4000);
            }
        }
        if (constellation != null) constellation.setMode(s == State.LISTENING ? ConstellationView.LISTEN
                : s == State.THINKING ? ConstellationView.THINK : s == State.SPEAKING ? ConstellationView.SPEAK : ConstellationView.IDLE);
        switch (s) {
            case LISTENING: status.setText("Je t'écoute"); break;
            case THINKING: status.setText("Je réfléchis"); break;
            case SPEAKING: status.setText("Je parle"); break;
            default: status.setText(bound ? "OK pour parler" : "");
        }
        wakeWord();
    }

    // ------------------------------------------------------------------ « Dis-moi Jarvis »

    private boolean resumed;

    /** The wake phrase is listened for only while the panel waits: never while Jarvis listens, thinks or speaks. */
    private void wakeWord() {
        main.removeCallbacks(startWake);
        if (resumed && state == State.IDLE) main.postDelayed(startWake, 700);   // after the last word has died away
        else WakeWord.stop();
    }

    private final Runnable startWake = this::startWake;

    private void startWake() {
        if (resumed && state == State.IDLE) WakeWord.start(activity, this::onWake);
    }

    /** « Dis-moi Jarvis » heard on the home screen: a chime, then the panel listens as if OK had been pressed. */
    private void onWake() {
        if (!resumed || state != State.IDLE) return;
        WakeWord.chime();
        listenNow(350);
    }

    private void listenNow(long delay) {
        if (activity instanceof MainActivity) ((MainActivity) activity).noteUse();
        cancelAction();
        closeOverlays();
        greetedThisVisit = true;   // no greeting over the listening
        talk.requestFocus();
        card.open();
        main.postDelayed(() -> {
            if (resumed && (state == State.IDLE || state == State.SPEAKING)) onTalkPressed();
        }, delay);
    }

    private int dp(int v) {
        return Math.round(v * density);
    }

    // ------------------------------------------------------------------ navigation

    /**
     * Left/Right between the two halves. Called first thing from MainActivity.dispatchKeyEvent; true when the
     * key was taken here.
     */
    boolean dispatchKey(KeyEvent event, View focused) {
        if (event.getAction() != KeyEvent.ACTION_DOWN || focused == null) return false;
        int code = event.getKeyCode();
        boolean inPanel = isInside(focused, panel);
        if (inPanel && focused != talk) {
            // Inside an overlay of the card: the arrows stay in it; Down from the menu goes back to the card.
            boolean vertical = code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN;
            boolean arrow = vertical || code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT;
            if (!arrow) return false;
            if (focused == scroll) {
                if (vertical) scroll.smoothScrollBy(0, (code == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1) * dp(120));
                return true;
            }
            ViewGroup box = isInside(focused, menu) ? menu : isInside(focused, voiceList) ? voiceList : null;
            if (box == menu && code == KeyEvent.KEYCODE_DPAD_DOWN) {
                closeOverlays();
                talk.requestFocus();
                return true;
            }
            if (box == null) return true;
            int dir = code == KeyEvent.KEYCODE_DPAD_UP ? View.FOCUS_UP : code == KeyEvent.KEYCODE_DPAD_DOWN ? View.FOCUS_DOWN
                    : code == KeyEvent.KEYCODE_DPAD_LEFT ? View.FOCUS_LEFT : View.FOCUS_RIGHT;
            View next = FocusFinder.getInstance().findNextFocus(box, focused, dir);
            if (next != null) next.requestFocus();
            return true;
        }
        if (inPanel) {
            if (code == KeyEvent.KEYCODE_DPAD_UP) {
                openMenu();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (card.isOpen()) {
                    if (state != State.IDLE) return true;   // while talking the apps are away
                    main.removeCallbacks(fold);
                    card.close();
                }
                if (lastAppFocus != null && lastAppFocus.isAttachedToWindow() && lastAppFocus.isShown()
                        && lastAppFocus.requestFocus()) return true;
                View tile = appsSide.findViewById(R.id.card);   // the first dock tile, not the top-bar pill
                if (tile == null || !tile.isShown() || !tile.requestFocus()) appsSide.requestFocus(View.FOCUS_RIGHT);
                return true;
            }
            // Up, Down and Left stay on the button.
            return code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_DPAD_LEFT;
        }
        if (code == KeyEvent.KEYCODE_DPAD_LEFT && appsSide instanceof ViewGroup && isInside(focused, appsSide)) {
            View next = FocusFinder.getInstance().findNextFocus((ViewGroup) appsSide, focused, View.FOCUS_LEFT);
            // The focus finder also returns views far below or above (a dock tile seen from a top-bar pill):
            // only a view on the same row counts as "something to the left"; otherwise Left goes to the panel.
            if (next == null || !sameRow((ViewGroup) appsSide, focused, next)) {
                lastAppFocus = focused;
                talk.requestFocus();
                return true;
            }
        }
        return false;
    }

    private static boolean sameRow(ViewGroup root, View a, View b) {
        android.graphics.Rect ra = new android.graphics.Rect(), rb = new android.graphics.Rect();
        a.getDrawingRect(ra);
        b.getDrawingRect(rb);
        root.offsetDescendantRectToMyCoords(a, ra);
        root.offsetDescendantRectToMyCoords(b, rb);
        int cb = rb.centerY();
        return cb >= ra.top && cb <= ra.bottom;
    }

    private static boolean isInside(View v, View container) {
        for (View p = v; p != null; ) {
            if (p == container) return true;
            Object parent = p.getParent();
            p = parent instanceof View ? (View) parent : null;
        }
        return false;
    }

    /** The video background, for the wallpaper button; null when the theme has none. */
    CompanionVideo video() {
        return video;
    }

    // ------------------------------------------------------------------ lifecycle

    /**
     * Test hook: adb shell setprop debug.compagnon.ask "question" sends that question as if it had been said
     * (a new text each time). Only the shell can set debug.* properties.
     */
    private String lastDebugAsk;
    private final Runnable debugAsk = new Runnable() {
        @Override public void run() {
            String q = "";
            try {
                Object v = Class.forName("android.os.SystemProperties").getMethod("get", String.class)
                        .invoke(null, "debug.compagnon.ask");
                q = v == null ? "" : v.toString().trim();
            } catch (Exception ignored) {
                // not available
            }
            debugNight();
            if (lastDebugAsk == null) lastDebugAsk = q;   // what was set before this visit does not count
            else if (!q.isEmpty() && !q.equals(lastDebugAsk)) {
                lastDebugAsk = q;
                android.util.Log.i("CompanionPanel", "test ask, state=" + state);
                if (state == State.IDLE || state == State.SPEAKING) {
                    stopSpeech();
                    closeInfo();
                    cancelAction();
                    Bundle b = new Bundle();
                    b.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, new ArrayList<>(java.util.Collections.singletonList(q)));
                    listener.onResults(b);
                }
            }
            main.postDelayed(this, 1000);
        }
    };

    /**
     * Test hook: adb shell setprop debug.compagnon.night "night-1" (night screen), "alarm-<seconds from now>-x"
     * (an alarm that soon rings, with its dawn shortened to what is left). A new value each time.
     */
    private String lastDebugNight;
    private void debugNight() {
        String v = "";
        try {
            Object o = Class.forName("android.os.SystemProperties").getMethod("get", String.class)
                    .invoke(null, "debug.compagnon.night");
            v = o == null ? "" : o.toString().trim();
        } catch (Exception ignored) {
            // not available
        }
        if (lastDebugNight == null) { lastDebugNight = v; return; }
        if (v.isEmpty() || v.equals(lastDebugNight)) return;
        lastDebugNight = v;
        if (v.startsWith("night")) NightActivity.start(activity);
        else if (v.startsWith("off-")) {   // "off-<seconds>-x": the weekday screen-off, for a short test
            try {
                long until = System.currentTimeMillis() + Long.parseLong(v.split("-")[1]) * 1000L;
                activity.startActivity(new Intent(activity, NightActivity.class).putExtra(NightActivity.EXTRA_OFF, true)
                        .putExtra(NightActivity.EXTRA_OFF_UNTIL, until).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException ignored) {
                // bad value
            }
        }
        else if (v.startsWith("open")) card.open();
        else if (v.startsWith("close")) card.close();
        else if (v.startsWith("alarm-")) {
            try {
                long in = Long.parseLong(v.split("-")[1]) * 1000L;
                activity.startActivity(new Intent(activity, NightActivity.class)
                        .putExtra(NightAlarm.EXTRA_AT, System.currentTimeMillis() + in)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException ignored) {
                // bad value
            }
        }
    }

    /** The night screen dims the real backlight through the Compagnon: on the home screen it is the day's again. */
    private void dayBacklight() {
        if (service == null) return;
        try {
            service.send(Message.obtain(null, NightActivity.MSG_BACKLIGHT, 0, -1));
        } catch (RemoteException ignored) {
            // the Compagnon went away
        }
    }

    /** A message to the Compagnon app with arg2 (the screen's light: NightActivity.MSG_BACKLIGHT, LightPicker). */
    boolean sendArg(int what, int arg2) {
        if (service == null) return false;
        try {
            service.send(Message.obtain(null, what, 0, arg2));
            return true;
        } catch (RemoteException e) {
            return false;
        }
    }

    /** Blue key: the Compagnon reads the day's 5 main news (kept 3 h by the app, so a second press costs nothing). */
    void dailyBrief() {
        if (state == State.LISTENING || state == State.THINKING) return;
        if (state == State.SPEAKING) stopSpeech();
        talk.requestFocus();
        greetedThisVisit = true;
        setState(State.THINKING);
        int id = ++requestId;
        Bundle b = new Bundle();
        b.putString("voice", voice());
        if (!send(MSG_BRIEF, id, b)) {
            setState(State.IDLE);
            addBubble("L'appli Compagnon ne répond pas. Réessaie.", Kind.ERROR);
        }
    }

    void onResume() {
        resumed = true;
        long heardAt = WakeWord.listenOnHomeAt;
        WakeWord.listenOnHomeAt = 0;
        if (heardAt > 0 && android.os.SystemClock.uptimeMillis() - heardAt < 5000) {   // the night screen heard « Dis-moi Jarvis » and closed itself
            listenNow(600);
        } else {
            wakeWord();
        }
        if (service == null && bound) rebind();
        dayBacklight();
        main.removeCallbacks(debugAsk);
        main.post(debugAsk);
        if (video != null) video.onResume();
        if (constellation != null) constellation.resume();
    }

    void onPause() {
        resumed = false;
        main.removeCallbacks(startWake);
        WakeWord.stop();
        main.removeCallbacks(debugAsk);
        if (video != null) video.onPause();
        if (constellation != null) constellation.pause();
        requestId++;
        if (recognizer != null) recognizer.cancel();
        stopSpeech();
        cancelAction();
        closeInfo();
        closeOverlays();
        partial.setText("");
        greetedThisVisit = false;
        setState(State.IDLE);
    }

    void onDestroy() {
        if (video != null) video.onPause();
        if (recognizer != null) recognizer.destroy();
        recognizer = null;
        if (tts != null) tts.shutdown();
        tts = null;
        if (bound) {
            try {
                activity.unbindService(connection);
            } catch (IllegalArgumentException ignored) {
                // already unbound
            }
            bound = false;
        }
    }

    // ------------------------------------------------------------------ service

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = new Messenger(binder);
            if (activity.hasWindowFocus()) dayBacklight();
            if (state == State.IDLE) setState(State.IDLE);
            if (greeting == null) {
                helloId = ++requestId;
                send(MSG_HELLO, helloId, null);
            }
        }
        @Override public void onBindingDied(ComponentName name) {
            // The Compagnon app was updated or stopped: bind again so the card keeps working.
            service = null;
            main.post(CompanionPanel.this::rebind);
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            service = null;   // Android binds again by itself when the Compagnon comes back
            if (state == State.THINKING) {
                setState(State.IDLE);
                addBubble("Le Compagnon s'est arrêté. Réessaie.", Kind.ERROR);
            }
        }
    };

    private void rebind() {
        if (bound) {
            try {
                activity.unbindService(connection);
            } catch (IllegalArgumentException ignored) {
                // already unbound
            }
            bound = false;
        }
        Intent i = new Intent().setComponent(new ComponentName(PKG, SERVICE));
        try {
            bound = activity.bindService(i, connection, Context.BIND_AUTO_CREATE);
        } catch (SecurityException e) {
            bound = false;
        }
    }

    private void bind() {
        Intent i = new Intent().setComponent(new ComponentName(PKG, SERVICE));
        try {
            bound = activity.bindService(i, connection, Context.BIND_AUTO_CREATE);
        } catch (SecurityException e) {
            bound = false;
        }
        if (!bound) {
            addBubble("Je n'arrive pas à joindre l'appli Compagnon (permission ou version). "
                    + "Réinstalle le Compagnon puis le launcher.", Kind.ERROR);
        }
    }

    private boolean send(int what, int id, Bundle data) {
        if (service == null) return false;
        Message m = Message.obtain(null, what, id, 0);
        m.replyTo = incoming;
        if (data != null) m.setData(data);
        try {
            service.send(m);
            return true;
        } catch (RemoteException e) {
            return false;
        }
    }

    private boolean onReply(Message msg) {
        String text = msg.getData() == null ? null : msg.getData().getString(KEY_TEXT);
        if (text == null) text = "";
        if (msg.arg1 == helloId && msg.what == MSG_ANSWER) {
            greeting = text;
            addBubble(text, Kind.BOT);
            if (talk.isFocused() && !greetedThisVisit && state == State.IDLE) {
                greetedThisVisit = true;
                speak(text);
            }
            return true;
        }
        android.util.Log.i("CompanionPanel", "reply what=" + msg.what + " id=" + msg.arg1 + "/" + requestId + " state=" + state + (msg.what == 11 && text != null ? " erreur=" + text : ""));
        if (msg.arg1 != requestId) return true;   // stale answer
        Bundle d = msg.getData() == null ? new Bundle() : msg.getData();
        if (msg.what == MSG_SPEAK_END) {
            if (serviceSpeaking) {
                serviceSpeaking = false;
                main.removeCallbacks(wordTick);
                onSpeechFinished();
            } else if (msg.arg1 == previewId && state == State.THINKING) {
                setState(State.IDLE);
            }
            return true;
        }
        if (state != State.THINKING) return true;
        if (msg.what == MSG_ANSWER) {
            addBubble(text, Kind.BOT);
            String panelJson = d.getString("panel");
            if (panelJson != null) {
                try {
                    showInfo(new JSONObject(panelJson), d.getByteArray("image"));
                } catch (org.json.JSONException ignored) {
                    // a visual that does not parse is skipped
                }
            }
            String action = d.getString("action");
            if (action != null) {
                try {
                    proposeAction(new JSONObject(action));
                } catch (org.json.JSONException ignored) {
                    // idem
                }
            }
            String alarmActions = d.getString("alarm_actions");
            if (alarmActions != null) {
                try {
                    org.json.JSONArray arr = new org.json.JSONArray(alarmActions);
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject a = arr.getJSONObject(i);
                        if ("start_night_mode".equals(a.optString("type"))) {
                            nightAfterSpeech = true;
                            continue;
                        }
                        String err = NightAlarm.apply(activity, a);
                        if (err != null) addBubble(err, Kind.ERROR);
                    }
                } catch (org.json.JSONException ignored) {
                    // skipped
                }
            }
            if (d.getString("voice_error") != null) addBubble(d.getString("voice_error"), Kind.ERROR);
            if (d.getBoolean("service_speaks", false)) {
                serviceSpeaking = true;
                setState(State.SPEAKING);
                main.removeCallbacks(wordTick);
                main.post(wordTick);
            } else {
                speak(text);
            }
        } else {
            if (msg.arg1 == previewId) {
                // That voice does not work (credit, name…): back to the TV's voice.
                if (voiceScroll.getVisibility() == View.VISIBLE) chooseVoiceMark(VOICE_GOOGLE);
                prefs().edit().putString("voice", VOICE_GOOGLE).apply();
            }
            previewId = -1;
            setState(State.IDLE);
            addBubble(text, Kind.ERROR);
        }
        return true;
    }

    // ------------------------------------------------------------------ voice

    private void onTtsInit(int result) {
        main.post(() -> {
            if (tts == null) return;
            if (result != TextToSpeech.SUCCESS) return;
            int lang = tts.setLanguage(Locale.FRANCE);
            if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
                lang = tts.setLanguage(Locale.FRENCH);
            }
            ttsReady = lang != TextToSpeech.LANG_MISSING_DATA && lang != TextToSpeech.LANG_NOT_SUPPORTED;
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) {}
                @Override public void onRangeStart(String id, int start, int end, int frame) {
                    ConstellationView c = constellation;
                    if (c != null) c.onWord();
                }
                @Override public void onDone(String id) { main.post(CompanionPanel.this::onSpeechFinished); }
                @Override public void onError(String id) { main.post(CompanionPanel.this::onSpeechFinished); }
                @Override public void onStop(String id, boolean interrupted) {
                    main.post(CompanionPanel.this::onSpeechFinished);
                }
            });
        });
    }

    private void speak(String text) {
        if (!ttsReady || tts == null) {
            setState(State.IDLE);
            onSpeechFinished();
            return;
        }
        setState(State.SPEAKING);
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "c" + System.nanoTime());
    }

    private boolean nightAfterSpeech;

    private void onSpeechFinished() {
        if (state == State.SPEAKING) setState(State.IDLE);
        if (nightAfterSpeech) {
            nightAfterSpeech = false;
            main.postDelayed(() -> NightActivity.start(activity), 800);
        }
    }

    /** Stops whichever voice is speaking: the TV's or the Compagnon app's (OpenAI). */
    private void stopSpeech() {
        if (tts != null) tts.stop();
        main.removeCallbacks(wordTick);
        send(MSG_STOP, 0, null);
        serviceSpeaking = false;
        previewId = -1;
    }

    /**
     * Back on the home screen (MainActivity.onBackPressed): closes what is open on the card, else goes to the
     * card and listens. Only the home screen's own Back: nothing is caught in the other apps.
     */
    boolean onBack() {
        if (pendingAction != null) {
            cancelAction();
            return true;
        }
        if (anyOverlay()) {
            closeOverlays();
            talk.requestFocus();
            return true;
        }
        if (info.getVisibility() == View.VISIBLE) {
            closeInfo();
            return true;
        }
        if (card.isOpen() && (state == State.IDLE || state == State.SPEAKING)) {
            if (state == State.SPEAKING) {
                stopSpeech();
                setState(State.IDLE);
            }
            main.removeCallbacks(fold);
            fold.run();
            return true;
        }
        View f = activity.getCurrentFocus();
        if (f != null && f != talk && isInside(f, appsSide)) lastAppFocus = f;
        greetedThisVisit = true;   // no greeting over the listening
        talk.requestFocus();
        if (state == State.IDLE || state == State.SPEAKING) onTalkPressed();
        return true;
    }

    private void onTalkPressed() {
        if (pendingAction != null) {
            runAction();
            return;
        }
        switch (state) {
            case SPEAKING:
                stopSpeech();
                setState(State.IDLE);
                startListening();
                break;
            case LISTENING:
                if (recognizer != null) recognizer.stopListening();
                break;
            case THINKING:
                requestId++;
                stopSpeech();
                setState(State.IDLE);
                startListening();
                break;
            default:
                startListening();
        }
    }

    private void startListening() {
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 0x0C0A);
            addBubble("Autorise le micro, puis appuie à nouveau sur OK.", Kind.ERROR);
            return;
        }
        if (service == null) {
            addBubble("L'appli Compagnon ne répond pas. Vérifie qu'elle est installée.", Kind.ERROR);
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
            addBubble("Aucune reconnaissance vocale sur la télé (l'Assistant Google est-il désactivé ?).", Kind.ERROR);
            return;
        }
        if (recognizer == null) {
            try {
                recognizer = SpeechRecognizer.createSpeechRecognizer(activity);
                recognizer.setRecognitionListener(listener);
            } catch (RuntimeException e) {
                recognizer = null;
                addBubble("Impossible de démarrer la reconnaissance vocale.", Kind.ERROR);
                return;
            }
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fr-FR");
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "fr-FR");
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.getPackageName());
        partial.setText("");
        closeInfo();
        cancelAction();
        setState(State.LISTENING);
        try {
            recognizer.startListening(i);
        } catch (RuntimeException e) {
            setState(State.IDLE);
            addBubble("La reconnaissance vocale a refusé de démarrer. Réessaie.", Kind.ERROR);
        }
    }

    private final RecognitionListener listener = new RecognitionListener() {
        @Override public void onReadyForSpeech(Bundle params) { status.setText("Je t'écoute"); }
        @Override public void onBeginningOfSpeech() {}
        @Override public void onRmsChanged(float rmsdB) {
            if (constellation != null) constellation.setVoiceLevel(rmsdB);   // « Onde de ta voix »
        }
        @Override public void onBufferReceived(byte[] buffer) {}
        @Override public void onEndOfSpeech() { status.setText("Je réfléchis"); }
        @Override public void onEvent(int eventType, Bundle params) {}

        @Override public void onPartialResults(Bundle b) {
            String t = first(b);
            if (t != null && !t.isEmpty()) partial.setText(t);
        }

        @Override public void onResults(Bundle b) {
            partial.setText("");
            String t = first(b);
            if (t == null || t.trim().isEmpty()) {
                setState(State.IDLE);
                addBubble("Je n'ai rien entendu. Appuie sur OK et parle-moi.", Kind.ERROR);
                return;
            }
            addBubble(t.trim(), Kind.USER);
            setState(State.THINKING);
            int id = ++requestId;
            Bundle ask = new Bundle();
            ask.putString(KEY_TEXT, t.trim());
            ask.putString("voice", voice());
            ask.putString("apps", appNames());
            ask.putString("alarm", NightAlarm.describe(activity));
            if (!send(MSG_ASK, id, ask)) {
                setState(State.IDLE);
                addBubble("L'appli Compagnon ne répond pas. Réessaie.", Kind.ERROR);
            }
        }

        @Override public void onError(int error) {
            partial.setText("");
            setState(State.IDLE);
            addBubble(recognitionError(error), Kind.ERROR);
            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT) {
                if (recognizer != null) recognizer.destroy();
                recognizer = null;
            }
        }
    };

    private static String first(Bundle b) {
        if (b == null) return null;
        ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return r == null || r.isEmpty() ? null : r.get(0);
    }

    private static String recognitionError(int e) {
        switch (e) {
            case SpeechRecognizer.ERROR_NO_MATCH:
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                return "Je n'ai pas compris. Appuie sur OK et réessaie.";
            case SpeechRecognizer.ERROR_AUDIO:
                return "Le micro ne répond pas. Réessaie.";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return "La reconnaissance vocale n'a pas accès au micro.";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                return "La reconnaissance vocale a besoin d'internet : vérifie le Wi-Fi.";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                return "La reconnaissance vocale est occupée. Réessaie dans un instant.";
            default:
                return "Erreur de reconnaissance vocale (" + e + "). Réessaie.";
        }
    }
}
