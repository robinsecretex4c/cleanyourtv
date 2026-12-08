package com.gathin.tvhome;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.speech.tts.TextToSpeech;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Night screen and alarm clock of the Compagnon (NightAlarm). Three moments:
 * - NIGHT: almost black, a small constellation breathing very dimly, the time, the next alarm and the weather
 *   small and dark grey; the panel backlight is very low (picture_backlight, through the Compagnon app). Any key
 *   only wakes the screen: it closes the night screen and goes back to the home screen.
 * - DAWN: from 5 minutes before the alarm, the constellation and the text brighten little by little.
 * - RING: a soft chime whose volume rises, then the Compagnon says good morning with the date and the weather.
 *   OK or Back stop it, Down rings again in 9 minutes. It stops by itself after 15 minutes.
 * The weather comes from Open-Meteo through the Compagnon app (the launcher has no internet): no AI, no token.
 */
public class NightActivity extends Activity {
    private static final int NIGHT = 0, DAWN = 1, RING = 2, OFF = 3;
    static final String EXTRA_OFF = "off", EXTRA_OFF_UNTIL = "off_until";
    /** True while the night screen is in front (NightReceiver: the day "off" only replaces Home or this). */
    static boolean inFront;
    private long offUntil;
    private static final long RING_MAX_MS = 15 * 60_000L;
    private static final int MSG_WEATHER = 6, MSG_WEATHER_RESULT = 13;
    /** To the Compagnon: arg2 = backlight 0-100, 1000 + ‰ of the day's backlight, or -1 for the day's again. */
    static final int MSG_BACKLIGHT = 7;
    private static final int NIGHT_BACKLIGHT = 8;
    private int sentBacklight = Integer.MIN_VALUE;
    private WireClock wire;
    private TextView dateLabel;
    private FrameLayout root;
    private View rowView;

    /** The woven clock follows the (invisible) clock text, and its fibres start at the constellation's heart. */
    private void placeWire() {
        if (wire == null || texts.getWidth() == 0) return;
        wire.setHub(constellation.getLeft() + constellation.getWidth() / 2f, constellation.getTop() + constellation.getHeight() / 2f);
        wire.setOrigin(texts.getLeft() + clock.getLeft() + clock.getPaddingLeft(), texts.getTop() + clock.getTop() + clock.getBaseline());
        float in = dp(10);
        wire.setLineAnchors(new float[][]{
                {texts.getLeft() + dateLabel.getLeft() - in, texts.getTop() + dateLabel.getTop() + dateLabel.getHeight() / 2f},
                {texts.getLeft() + rowView.getLeft() - in, texts.getTop() + rowView.getTop() + rowView.getHeight() / 2f}});
        wire.setText(clock.getText().toString());
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private int mode = NIGHT;
    private long alarmAt;
    private long ringStart;
    private boolean spoke;
    private float density;

    private ConstellationView constellation;
    private TextView clock, alarmLabel, weatherLabel, hint;
    private Icon alarmIcon, weatherIcon;
    private LinearLayout texts;
    private AudioTrack chime;
    private TextToSpeech tts;
    private boolean ttsReady;

    private Messenger service;
    private boolean bound;
    private Bundle weather;
    private long weatherAt;

    /** Weekday daytime: screen off until 16:30 (NightAlarm.offUntil). */
    static void startOff(Context c) {
        c.startActivity(new Intent(c, NightActivity.class).putExtra(EXTRA_OFF, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    static void start(Context c) {
        c.startActivity(new Intent(c, NightActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        density = getResources().getDisplayMetrics().density;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        Typeface light = Typeface.DEFAULT;
        try {
            light = getResources().getFont(R.font.outfit_regular);
        } catch (RuntimeException ignored) {
            // the system font then
        }
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        constellation = new ConstellationView(this, 120);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(dp(380), dp(440), Gravity.CENTER_VERTICAL | Gravity.START);
        cp.leftMargin = dp(70);
        root.addView(constellation, cp);
        // the constellation's square edges melt into the black: a round fade on top of it
        View fadeEdge = new View(this);
        android.graphics.drawable.GradientDrawable vignette = new android.graphics.drawable.GradientDrawable();
        vignette.setGradientType(android.graphics.drawable.GradientDrawable.RADIAL_GRADIENT);
        vignette.setGradientRadius(dp(225));
        vignette.setColors(new int[]{0x00000000, 0x00000000, 0xFF000000});
        fadeEdge.setBackground(vignette);
        root.addView(fadeEdge, new FrameLayout.LayoutParams(cp));

        texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        clock = text(112, light);
        clock.setSingleLine(true);
        clock.setText("00:00");
        clock.setVisibility(View.INVISIBLE);   // keeps the place; the constellation's threads draw the time (WireClock)
        texts.addView(clock, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dateLabel = text(20, light);
        dateLabel.setLetterSpacing(0.08f);
        LinearLayout.LayoutParams dp0 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dp0.topMargin = dp(18);
        texts.addView(dateLabel, dp0);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        alarmIcon = new Icon(this, Icon.ALARM);
        row.addView(alarmIcon, new LinearLayout.LayoutParams(dp(22), dp(22)));
        alarmLabel = text(22, light);
        alarmLabel.setPadding(dp(8), 0, dp(30), 0);
        row.addView(alarmLabel);
        weatherIcon = new Icon(this, Icon.CLOUD);
        row.addView(weatherIcon, new LinearLayout.LayoutParams(dp(24), dp(24)));
        weatherLabel = text(22, light);
        weatherLabel.setPadding(dp(8), 0, 0, 0);
        row.addView(weatherLabel);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rp.topMargin = dp(14);
        texts.addView(row, rp);
        hint = text(16, light);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hp.topMargin = dp(30);
        texts.addView(hint, hp);
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL | Gravity.START);
        tp.leftMargin = dp(520);
        tp.rightMargin = dp(40);
        root.addView(texts, tp);
        wire = new WireClock(this, light, clock.getTextSize());
        root.addView(wire, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addOnLayoutChangeListener((v, l, t, r, b2, ol, ot, or, ob) -> placeWire());
        dateLabel.setAlpha(0f);
        row.setAlpha(0f);
        dateLabel.animate().alpha(1f).setStartDelay(1100).setDuration(1400).start();
        row.animate().alpha(1f).setStartDelay(1500).setDuration(1400).start();
        rowView = row;
        setContentView(root);
        tts = new TextToSpeech(getApplicationContext(), st -> main.post(() -> {
            if (tts == null || st != TextToSpeech.SUCCESS) return;
            int l = tts.setLanguage(Locale.FRANCE);
            ttsReady = l != TextToSpeech.LANG_MISSING_DATA && l != TextToSpeech.LANG_NOT_SUPPORTED;
        }));
        bind();
        handle(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        handle(i);
    }

    private void handle(Intent i) {
        long at = i == null ? 0 : i.getLongExtra(NightAlarm.EXTRA_AT, 0);
        if (at > 0) {
            alarmAt = at;
            boolean noDawn = i.getBooleanExtra(NightAlarm.EXTRA_NO_DAWN, false);
            if (noDawn || System.currentTimeMillis() >= at) startRing();
            else mode = DAWN;
        } else if (i != null && i.getBooleanExtra(EXTRA_OFF, false) && mode != RING
                && (NightAlarm.offUntil() > 0 || i.getLongExtra(EXTRA_OFF_UNTIL, 0) > System.currentTimeMillis())) {
            mode = OFF;
            long test = i.getLongExtra(EXTRA_OFF_UNTIL, 0);   // a short test range (CompanionPanel's shell hook)
            offUntil = test > 0 ? test : NightAlarm.offUntil();
        } else if (mode != RING) {
            mode = NIGHT;
        }
        boolean off = mode == OFF;
        constellation.setVisibility(off ? View.INVISIBLE : View.VISIBLE);
        texts.setVisibility(off ? View.INVISIBLE : View.VISIBLE);
        wire.setVisibility(off ? View.INVISIBLE : View.VISIBLE);
        main.removeCallbacks(tick);
        main.post(tick);
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    private TextView text(int sp, Typeface tf) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(tf);
        t.setIncludeFontPadding(false);
        t.setTextColor(0xFF3B3F4A);
        return t;
    }

    // ------------------------------------------------------------------ the minute and the light

    /** 0 = night, 1 = full day: how bright the whole screen is. */
    private float light() {
        if (mode == RING) return 1f;
        if (mode == DAWN) {
            float k = 1f - (alarmAt - System.currentTimeMillis()) / (float) NightAlarm.DAWN_MS;
            k = Math.max(0f, Math.min(1f, k));
            return k * k * (3 - 2 * k);
        }
        return 0f;
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            long now = System.currentTimeMillis();
            if (mode == OFF) {
                if (now >= offUntil) {   // 16:30: the screen comes back on the home screen
                    finish();
                    return;
                }
                sendBacklight(0);
                main.postDelayed(this, Math.max(200, Math.min(30_000, offUntil - now)));
                return;
            }
            if (mode == DAWN && now >= alarmAt) startRing();
            if (mode == RING && now - ringStart > RING_MAX_MS) {
                stopAlarm();
                return;
            }
            float e = light();
            constellation.setAlpha(0.26f + 0.74f * e);
            int col = grey(Math.round(46 + e * (236 - 46)));
            for (TextView t : new TextView[]{dateLabel, alarmLabel, weatherLabel, hint}) t.setTextColor(col);
            alarmIcon.setColor(col);
            weatherIcon.setColor(col);
            wire.setColor(grey(Math.round(96 + e * (255 - 96))));
            String hm = new SimpleDateFormat("HH:mm", Locale.FRANCE).format(new Date(now));
            clock.setText(hm);
            wire.setText(hm);
            dateLabel.setText(new SimpleDateFormat("EEEE d MMMM", Locale.FRANCE).format(new Date(now)).toUpperCase(Locale.FRANCE));
            String next = mode == NIGHT ? NightAlarm.nextLabel(NightActivity.this)
                    : new SimpleDateFormat("HH:mm", Locale.FRANCE).format(alarmAt);
            alarmLabel.setText(next.isEmpty() ? "—" : next);
            hint.setText(mode == RING ? "OK : arrêter   ·   Bas : encore 9 min" : "");
            backlight(e);
            if (now - weatherAt > 30 * 60_000L) askWeather();
            if (mode == RING) chimeVolume();
            main.postDelayed(this, mode == NIGHT ? 15_000 : 1000);
        }
    };

    // ------------------------------------------------------------------ backlight

    private static int grey(int g) {
        g = Math.max(0, Math.min(255, g));
        return 0xFF000000 | (g << 16) | (Math.min(255, Math.round(g * 1.04f)) << 8) | Math.min(255, Math.round(g * 1.14f));
    }

    /**
     * The panel's real backlight (picture_backlight, set by the Compagnon app, which holds the permission and keeps
     * the day's value to put back). Night: very low; dawn: back up little by little; ringing: the day's.
     */
    private void backlight(float e) {
        sendBacklight(e >= 1f ? -1 : e <= 0f ? NIGHT_BACKLIGHT : 1000 + Math.round(e * 1000));
    }

    private void sendBacklight(int v) {
        if (v == sentBacklight || service == null) return;
        try {
            service.send(Message.obtain(null, MSG_BACKLIGHT, 0, v));
            sentBacklight = v;
        } catch (RemoteException ignored) {
            // the Compagnon went away
        }
    }

    /** Kept for the home screen's call: the panel puts the day's backlight back itself (CompanionPanel). */
    static void restoreBacklight(Context c) {
    }

    // ------------------------------------------------------------------ ringing

    private void startRing() {
        if (mode == RING) return;
        mode = RING;
        ringStart = System.currentTimeMillis();
        spoke = false;
        try {
            chime = makeChime();
            chime.setVolume(0.05f);
            chime.play();
        } catch (RuntimeException e) {
            chime = null;
        }
        main.postDelayed(this::sayGoodMorning, 20_000);
    }

    /** Three soft bell notes (C5 E5 G5) and a rest, about 4 s, looped. */
    private static AudioTrack makeChime() {
        int rate = 22050, n = rate * 4;
        short[] pcm = new short[n];
        double[] f = {523.25, 659.25, 783.99};
        for (int k = 0; k < 3; k++) {
            int start = (int) (k * 0.45 * rate);
            for (int i = 0; i < rate * 2.2 && start + i < n; i++) {
                double t = i / (double) rate, env = Math.exp(-t * 2.4) * Math.min(1, t * 80);
                double s = Math.sin(2 * Math.PI * f[k] * t) + 0.25 * Math.sin(2 * Math.PI * f[k] * 2 * t);
                pcm[start + i] += (short) (s * env * 6500);
            }
        }
        AudioTrack a = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(n * 2).build();
        a.write(pcm, 0, n);
        a.setLoopPoints(0, n, -1);
        return a;
    }

    /** From 5 % to 100 % over 90 seconds; quieter while the Compagnon speaks. */
    private void chimeVolume() {
        if (chime == null) return;
        float k = Math.min(1f, (System.currentTimeMillis() - ringStart) / 90_000f);
        float v = 0.05f + 0.95f * k;
        if (tts != null && tts.isSpeaking()) v *= 0.15f;
        try {
            chime.setVolume(v);
        } catch (RuntimeException ignored) {
            // released
        }
    }

    private void sayGoodMorning() {
        if (mode != RING || spoke) return;
        spoke = true;
        if (!ttsReady) return;
        String name = weather == null ? "" : weather.getString("name", "");
        StringBuilder s = new StringBuilder("Bonjour").append(name.isEmpty() ? "" : " " + name).append(" ! Nous sommes ")
                .append(new SimpleDateFormat("EEEE d MMMM", Locale.FRANCE).format(new Date())).append(", il est ")
                .append(new SimpleDateFormat("H 'heures' mm", Locale.FRANCE).format(new Date())).append(". ");
        if (weather != null && weather.containsKey("temp")) {
            s.append("À ").append(weather.getString("city", "Paris")).append(", il fait ")
                    .append(Math.round(weather.getDouble("temp"))).append(" degrés, ")
                    .append(describe(weather.getInt("code"))).append(", avec ")
                    .append(Math.round(weather.getDouble("max"))).append(" degrés au plus fort de la journée.");
        }
        tts.speak(s.toString(), TextToSpeech.QUEUE_FLUSH, null, "bonjour");
    }

    private void stopAlarm() {
        long at = alarmAt;
        releaseChime();
        if (tts != null) tts.stop();
        main.removeCallbacksAndMessages(null);
        NightAlarm.done(this, at);
        finish();
    }

    private void snooze() {
        releaseChime();
        if (tts != null) tts.stop();
        NightAlarm.snooze(this, 9);
        mode = NIGHT;
        main.removeCallbacks(tick);
        main.post(tick);
    }

    private void releaseChime() {
        if (chime != null) {
            try {
                chime.stop();
            } catch (RuntimeException ignored) {
                // not playing
            }
            chime.release();
            chime = null;
        }
    }

    // ------------------------------------------------------------------ keys

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_MUTE) {
            return super.dispatchKeyEvent(e);
        }
        if (e.getAction() != KeyEvent.ACTION_UP) return true;   // act on release, so the key does nothing else
        boolean stop = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_BACK;
        if (mode == NIGHT || mode == OFF) {
            finish();   // the first key only wakes the screen
        } else if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
            snooze();
        } else if (stop) {
            stopAlarm();
        }
        return true;
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onResume() {
        super.onResume();
        inFront = true;
        constellation.resume();
        main.removeCallbacks(tick);
        main.post(tick);
    }

    @Override
    protected void onPause() {
        inFront = false;
        sendBacklight(-1);
        sentBacklight = Integer.MIN_VALUE;
        constellation.pause();
        main.removeCallbacks(tick);
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (mode != RING && !isFinishing()) finish();   // another app came over the night screen: it is over
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        releaseChime();
        if (tts != null) tts.shutdown();
        tts = null;
        if (bound) {
            try {
                unbindService(connection);
            } catch (IllegalArgumentException ignored) {
                // already unbound
            }
        }
        NightAlarm.schedule(this);
        super.onDestroy();
    }

    // ------------------------------------------------------------------ weather (Compagnon app, Open-Meteo)

    private final Messenger incoming = new Messenger(new Handler(Looper.getMainLooper(), msg -> {
        if (msg.what == MSG_WEATHER_RESULT && msg.getData() != null && msg.getData().containsKey("temp")) {
            weather = msg.getData();
            weatherAt = System.currentTimeMillis();
            weatherLabel.setText(Math.round(weather.getDouble("temp")) + " °C");
            weatherIcon.setKind(iconFor(weather.getInt("code")));
        }
        return true;
    }));

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            service = new Messenger(b);
            askWeather();
            main.removeCallbacks(tick);
            main.post(tick);
        }
        @Override public void onServiceDisconnected(ComponentName n) {
            service = null;
        }
    };

    private void bind() {
        try {
            bound = bindService(new Intent().setComponent(new ComponentName(CompanionPanel.PKG, CompanionPanel.PKG + ".CompanionService")),
                    connection, Context.BIND_AUTO_CREATE);
        } catch (SecurityException e) {
            bound = false;
        }
    }

    private void askWeather() {
        if (service == null) return;
        weatherAt = System.currentTimeMillis() - 25 * 60_000L;   // retry in 5 min if no answer
        Message m = Message.obtain(null, MSG_WEATHER);
        m.replyTo = incoming;
        try {
            service.send(m);
        } catch (RemoteException ignored) {
            // the Compagnon went away
        }
    }

    /** WMO weather codes (Open-Meteo) in French, short. */
    static String describe(int c) {
        if (c == 0) return "ciel dégagé";
        if (c <= 2) return "quelques nuages";
        if (c == 3) return "ciel couvert";
        if (c <= 48) return "brouillard";
        if (c <= 57) return "bruine";
        if (c <= 67) return "pluie";
        if (c <= 77) return "neige";
        if (c <= 82) return "averses";
        if (c <= 86) return "averses de neige";
        return "orages";
    }

    private static int iconFor(int c) {
        if (c <= 1) return Icon.SUN;
        if (c <= 48) return Icon.CLOUD;
        if ((c >= 71 && c <= 77) || c == 85 || c == 86) return Icon.SNOW;
        return Icon.RAIN;
    }

    /** Thin line icons, drawn: alarm clock, sun, cloud, rain, snow. */
    static final class Icon extends View {
        static final int ALARM = 0, SUN = 1, CLOUD = 2, RAIN = 3, SNOW = 4;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int kind;

        Icon(Context c, int kind) {
            super(c);
            this.kind = kind;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
        }

        void setColor(int c) {
            if (p.getColor() != c) {
                p.setColor(c);
                invalidate();
            }
        }

        void setKind(int k) {
            kind = k;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float s = Math.min(getWidth(), getHeight()) / 24f;
            c.save();
            c.scale(s, s);
            p.setStrokeWidth(1.6f);
            switch (kind) {
                case ALARM:
                    c.drawCircle(12, 13, 7, p);
                    c.drawLine(12, 9, 12, 13, p);
                    c.drawLine(12, 13, 14.5f, 15, p);
                    c.drawLine(5, 4, 2.5f, 6.5f, p);
                    c.drawLine(19, 4, 21.5f, 6.5f, p);
                    break;
                case SUN:
                    c.drawCircle(12, 12, 4.5f, p);
                    for (int i = 0; i < 8; i++) {
                        double a = i * Math.PI / 4;
                        c.drawLine((float) (12 + Math.cos(a) * 7.5), (float) (12 + Math.sin(a) * 7.5),
                                (float) (12 + Math.cos(a) * 10), (float) (12 + Math.sin(a) * 10), p);
                    }
                    break;
                default:
                    Path cloud = new Path();
                    cloud.moveTo(7, 16);
                    cloud.lineTo(17, 16);
                    cloud.arcTo(new RectF(13.5f, 8.5f, 20.5f, 16), 90, -180, false);
                    cloud.arcTo(new RectF(6.5f, 4.5f, 16.5f, 14.5f), -20, -150, false);
                    cloud.arcTo(new RectF(3.5f, 9.5f, 10.5f, 16.5f), -90, -180, false);
                    c.drawPath(cloud, p);
                    if (kind == RAIN) for (int i = 0; i < 3; i++) c.drawLine(8 + i * 4, 18.5f, 7 + i * 4, 21, p);
                    if (kind == SNOW) for (int i = 0; i < 3; i++) c.drawCircle(8 + i * 4, 20, 0.6f, p);
            }
            c.restore();
        }
    }
}
