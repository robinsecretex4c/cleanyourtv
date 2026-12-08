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
    private static final int MSG_ASK = 2;
    private static final int MSG_ANSWER = 10;
    private static final int MSG_ERROR = 11;
    private static final String KEY_TEXT = "text";

    private enum State { IDLE, LISTENING, THINKING, SPEAKING }

    private final Activity activity;
    private final View appsSide;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final float density;
    private Typeface regular = Typeface.DEFAULT;
    private Typeface medium = Typeface.DEFAULT_BOLD;

    private LinearLayout panel;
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
        File clip = new File(Config.dir(activity), CompanionVideo.FILE_NAME);
        if (cfg.optBoolean("companion_video", false) && clip.isFile()) {
            // While it plays the apps' own plain background steps aside so the video shows behind them too.
            p.video = CompanionVideo.behind(stage, clip, cfg.optInt("companion_video_dim", 30), root);
        }
        // The card floats: a margin all round, a little less on the apps' side.
        FrameLayout slot = new FrameLayout(activity);
        slot.setPadding(p.dp(26), p.dp(26), p.dp(10), p.dp(26));
        slot.setClipToPadding(false);
        slot.addView(p.build(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        split.addView(slot, new LinearLayout.LayoutParams(panelW, ViewGroup.LayoutParams.MATCH_PARENT));
        split.addView(root, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        stage.addView(split, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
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
        panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(0, 0, 0, 0);
        panel.setBackground(glass());
        panel.setElevation(dp(10));
        panel.setClipChildren(false);

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("Compagnon", 26, 0xFFFFFFFF, medium);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        status = text("", 12, 0xB3FFFFFF, medium);
        status.setLetterSpacing(0.14f);
        status.setAllCaps(true);
        header.addView(status);
        panel.addView(header);
        header.setVisibility(View.GONE);   // no text in the card: the constellation shows what the Compagnon does

        scroll = new ScrollView(activity);
        scroll.setFocusable(false);
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(dp(40));
        scroll.setVerticalScrollBarEnabled(false);
        messages = new LinearLayout(activity);
        messages.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(messages);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        sp.topMargin = dp(14);
        panel.addView(scroll, sp);
        scroll.setVisibility(View.GONE);

        partial = text("", 17, 0x99FFFFFF, regular);
        partial.setGravity(Gravity.END);
        partial.setMinHeight(dp(26));
        panel.addView(partial);
        partial.setVisibility(View.GONE);

        talk = new Button(activity);
        talk.setText("Parler");
        talk.setAllCaps(false);
        talk.setTypeface(medium);
        talk.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        talk.setStateListAnimator(null);
        talk.setTextColor(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {}}, new int[]{0xFF111111, 0xFFFFFFFF}));
        talk.setBackground(talkBackground());
        talk.setFocusable(true);
        talk.setId(View.generateViewId());
        talk.setNextFocusUpId(talk.getId());
        talk.setNextFocusDownId(talk.getId());
        talk.setNextFocusLeftId(talk.getId());
        talk.setOnClickListener(v -> onTalkPressed());
        talk.setOnFocusChangeListener((v, has) -> {
            if (has && !greetedThisVisit && greeting != null && state == State.IDLE) {
                greetedThisVisit = true;
                speak(greeting);
            }
        });
        // The whole card: the constellation, the talk button over it (no text, a brighter rim when focused),
        // and a short line at the bottom that only shows for an error.
        FrameLayout stage = new FrameLayout(activity);
        constellation = new ConstellationView(activity, 200);
        stage.addView(constellation, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        talk.setText("");
        talk.setContentDescription("Parler au Compagnon");
        stage.addView(talk, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        errorLine = text("", 14, 0xFFFFD6D9, regular);
        errorLine.setGravity(Gravity.CENTER);
        errorLine.setPadding(dp(18), dp(8), dp(18), dp(8));
        errorLine.setVisibility(View.GONE);
        FrameLayout.LayoutParams ep = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        ep.bottomMargin = dp(16);
        stage.addView(errorLine, ep);
        stage.setClipToOutline(true);
        stage.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View v, android.graphics.Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(30)); }
        });
        panel.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setState(State.IDLE);
        return panel;
    }

    /**
     * Frosted glass without blur (RenderEffect needs Android 12; this TV runs 11): a dark tinted translucent
     * fill, a soft white sheen at the top, and a thin bright rim, in a card with big rounded corners.
     */
    private android.graphics.drawable.Drawable glass() {
        float r = dp(30);
        GradientDrawable fill = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x8C000000, 0x8C000000, 0x8C000000});
        fill.setCornerRadius(r);
        GradientDrawable sheen = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x26FFFFFF, 0x08FFFFFF, 0x00FFFFFF});
        sheen.setCornerRadius(r);
        GradientDrawable rim = new GradientDrawable();
        rim.setCornerRadius(r);
        rim.setColor(0);
        rim.setStroke(Math.max(1, dp(1)), 0x47FFFFFF);
        return new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{fill, sheen, rim});
    }

    private StateListDrawable talkBackground() {
        GradientDrawable on = new GradientDrawable();
        on.setColor(0x0DFFFFFF);
        on.setStroke(Math.max(2, dp(2)), 0xB3FFFFFF);
        on.setCornerRadius(dp(30));
        GradientDrawable off = new GradientDrawable();
        off.setColor(0);
        off.setCornerRadius(dp(30));
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, on);
        s.addState(new int[]{}, off);
        return s;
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

    private void setState(State s) {
        state = s;
        if (constellation != null) constellation.setMode(s == State.LISTENING ? ConstellationView.LISTEN
                : s == State.THINKING ? ConstellationView.THINK : s == State.SPEAKING ? ConstellationView.SPEAK : ConstellationView.IDLE);
        switch (s) {
            case LISTENING: status.setText("Je t'écoute"); break;
            case THINKING: status.setText("Je réfléchis"); break;
            case SPEAKING: status.setText("Je parle"); break;
            default: status.setText(bound ? "OK pour parler" : "");
        }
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
        if (inPanel) {
            if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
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

    // ------------------------------------------------------------------ lifecycle

    void onResume() {
        if (video != null) video.onResume();
        if (constellation != null) constellation.resume();
    }

    void onPause() {
        if (video != null) video.onPause();
        if (constellation != null) constellation.pause();
        requestId++;
        if (recognizer != null) recognizer.cancel();
        if (tts != null) tts.stop();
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
            if (state == State.IDLE) setState(State.IDLE);
            if (greeting == null) {
                helloId = ++requestId;
                send(MSG_HELLO, helloId, null);
            }
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            service = null;   // Android binds again by itself when the Compagnon comes back
            if (state == State.THINKING) {
                setState(State.IDLE);
                addBubble("Le Compagnon s'est arrêté. Réessaie.", Kind.ERROR);
            }
        }
    };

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

    private boolean send(int what, int id, String text) {
        if (service == null) return false;
        Message m = Message.obtain(null, what, id, 0);
        m.replyTo = incoming;
        if (text != null) {
            Bundle b = new Bundle();
            b.putString(KEY_TEXT, text);
            m.setData(b);
        }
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
        if (msg.arg1 != requestId || state != State.THINKING) return true;   // stale answer
        if (msg.what == MSG_ANSWER) {
            addBubble(text, Kind.BOT);
            speak(text);
        } else {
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
            return;
        }
        setState(State.SPEAKING);
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "c" + System.nanoTime());
    }

    private void onSpeechFinished() {
        if (state == State.SPEAKING) setState(State.IDLE);
    }

    private void onTalkPressed() {
        switch (state) {
            case SPEAKING:
                if (tts != null) tts.stop();
                setState(State.IDLE);
                startListening();
                break;
            case LISTENING:
                if (recognizer != null) recognizer.stopListening();
                break;
            case THINKING:
                requestId++;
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
        @Override public void onRmsChanged(float rmsdB) {}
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
            if (!send(MSG_ASK, id, t.trim())) {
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
