package com.gathin.tvhome;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.LibVosk;
import org.vosk.LogLevel;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.File;
import java.io.FileInputStream;

/**
 * « Dis-moi Jarvis »: listens for the wake phrase without the remote, on the TV itself, offline (Vosk).
 *
 * Nothing leaves the TV until the phrase is heard: the sound is read here, decoded here against a tiny
 * grammar (the phrase plus look-alike words and [unk] to soak up everything else), and thrown away. On a
 * sure enough « Jarvis » the microphone is let go and {@link Listener#onWake()} runs on the main thread;
 * the home screen's panel then listens like the OK button.
 *
 * Runs only while the home screen or the night screen is in front (an app in the foreground of Android 11
 * is the only one that gets real sound), never while Jarvis listens, thinks or speaks, never during the
 * weekday screen-off. The model (vosk-model-small-fr-0.22, about 65 MB) is pushed beside the theme, in
 * the launcher's external files folder; without it nothing happens.
 * A microphone that is missing, or sends only zeros for a minute (switched off, flat battery), is let go
 * and looked at again every 30 s: no decoding and no busy loop meanwhile. It stays loaded for a few minutes
 * after a stop, so going back and forth between the night screen and Home does not load it again.
 */
final class WakeWord {

    interface Listener { void onWake(); }

    static final String MODEL_DIR = "vosk-model-small-fr-0.22";
    private static final String TAG = "WakeWord";
    private static final int RATE = 16000;
    /** The words Vosk may hear: the phrase, look-alikes that would otherwise be forced into « jarvis », and [unk]. */
    private static final String GRAMMAR = "[\"dis-moi jarvis\", \"jarvis\", \"dis-moi\", \"travis\", \"davis\", "
            + "\"service\", \"jarre\", \"gare\", \"vice\", \"avis\", \"paris\", \"[unk]\"]";
    /** Vosk's word confidence needed for « jarvis » after « dis-moi ». */
    private static final double CONF_PHRASE = 0.70;
    /** How long the model stays in memory after a stop (Home <-> night screen, a short app visit). */
    private static final long KEEP_MODEL_MS = 3 * 60_000L;

    /** When the night screen heard the phrase and closed (uptime): Home listens if it is back in front soon after. */
    static volatile long listenOnHomeAt;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Object lock = new Object();
    private static Model model;
    private static Thread thread;
    private static volatile boolean running;
    private static Listener listener;
    private static int generation;

    private WakeWord() {}

    /** True when the model has been pushed to the TV. */
    static boolean available(Context c) {
        File d = dir(c);
        return d != null && new File(d, "am/final.mdl").isFile();
    }

    private static File dir(Context c) {
        File base = c.getExternalFilesDir(null);
        return base == null ? null : new File(base, MODEL_DIR);
    }

    /** Starts listening for the phrase (main thread). Calling it again only changes who is told. */
    static void start(Context c, Listener l) {
        listener = l;
        main.removeCallbacks(freeModel);
        if (running) return;
        if (!available(c)) {
            Log.i(TAG, "no model in " + dir(c) + ": wake word off");
            return;
        }
        running = true;
        final int gen = ++generation;
        final File d = dir(c);
        final Context app = c.getApplicationContext();
        thread = new Thread(() -> loop(app, d, gen), "WakeWord");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        thread.start();
    }

    /** Stops listening and lets the microphone go (main thread); the model is freed a few minutes later. */
    static void stop() {
        if (!running && thread == null) return;
        running = false;
        listener = null;
        Thread t = thread;
        thread = null;
        if (t != null) {
            try {
                t.join(400);   // the loop reads 100 ms at a time: the microphone is free before the panel takes it
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        main.removeCallbacks(freeModel);
        main.postDelayed(freeModel, KEEP_MODEL_MS);
    }

    private static final Runnable freeModel = () -> {
        if (running) return;
        new Thread(() -> {
            synchronized (lock) {
                if (running || model == null) return;
                model.close();
                model = null;
                Log.i(TAG, "model freed");
            }
        }, "WakeWordFree").start();
    };

    private static void loop(Context c, File dir, int gen) {
        AudioRecord rec = null;
        Recognizer rz = null;
        synchronized (lock) {
            try {
                while (running && gen == generation && usbMic(c) == null) {   // no receiver: the model is not even loaded
                    Log.i(TAG, "no USB microphone: trying again in 30 s");
                    pause(c, gen);
                }
                if (!running || gen != generation) return;
                if (model == null) {
                    long t0 = SystemClock.elapsedRealtime();
                    LibVosk.setLogLevel(LogLevel.WARNINGS);
                    model = new Model(dir.getAbsolutePath());
                    Log.i(TAG, "model loaded in " + (SystemClock.elapsedRealtime() - t0) + " ms");
                }
                if (!running || gen != generation) return;
                rz = new Recognizer(model, RATE, GRAMMAR);
                rz.setWords(true);
                short[] buf = new short[RATE / 10];
                while (running && gen == generation) {
                    AudioDeviceInfo usb = usbMic(c);
                    if (usb == null) {   // the wireless microphone's receiver is unplugged: look again in 30 s
                        Log.i(TAG, "no USB microphone: trying again in 30 s");
                        pause(c, gen);
                        continue;
                    }
                    int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                    rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, RATE));
                    rec.setPreferredDevice(usb);
                    if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                        Log.w(TAG, "microphone not available: trying again in 30 s");
                        rec.release();
                        rec = null;
                        pause(c, gen);
                        continue;
                    }
                    rec.startRecording();
                    Log.i(TAG, "listening (USB: " + usb.getProductName() + ")");
                    double peak = 0;
                    long lastProp = 0, lastSound = SystemClock.elapsedRealtime();
                    boolean woke = false, flat = false;
                    while (running && gen == generation) {
                        int n = rec.read(buf, 0, buf.length);
                        if (n < 0) { Log.w(TAG, "read " + n); flat = true; break; }
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastProp > 1000) {
                            lastProp = now;
                            testHook(c);
                            if (verbose) Log.i(TAG, "test: level " + Math.round(peak));
                            peak = 0;
                        }
                        if (n == 0) continue;
                        boolean zeros = true;
                        for (int i = 0; i < n && zeros; i++) zeros = buf[i] == 0;
                        if (zeros) {   // a microphone that is off or out of battery sends exact zeros: nothing to decode
                            if (now - lastSound > 60_000) { flat = true; break; }
                            continue;
                        }
                        lastSound = now;
                        if (verbose) {
                            double e = 0;
                            for (int i = 0; i < n; i++) e += buf[i] * (double) buf[i];
                            peak = Math.max(peak, Math.sqrt(e / n));
                        }
                        if (rz.acceptWaveForm(buf, n) && heard(rz.getResult())) { woke = true; break; }
                    }
                    try { rec.stop(); } catch (RuntimeException ignored) { /* not started */ }
                    rec.release();
                    rec = null;
                    if (woke) {
                        running = false;
                        final Listener l = listener;
                        main.post(() -> {
                            if (l != null) l.onWake();
                        });
                        break;
                    }
                    if (flat) {   // let the microphone go, look again in 30 s
                        Log.i(TAG, "silent microphone for a minute: pausing 30 s");
                        rz.reset();
                        pause(c, gen);
                    }
                }
            } catch (Throwable e) {   // a missing or broken model, the native library: never take Home down
                Log.w(TAG, "stopped: " + e);
                running = false;
            } finally {
                if (rec != null) {
                    try { rec.stop(); } catch (RuntimeException ignored) { /* not started */ }
                    rec.release();
                }
                if (rz != null) rz.close();
            }
        }
    }

    /** 30 s without the microphone, waking up twice a second to stop quickly (and for the test hook). */
    private static void pause(Context c, int gen) {
        long until = SystemClock.elapsedRealtime() + 30_000;
        while (running && gen == generation && SystemClock.elapsedRealtime() < until) {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
            testHook(c);
        }
    }

    /** Decides on one final result: « dis-moi jarvis », sure enough. « jarvis » alone is in the grammar only so that
     *  it is not forced into the phrase; on its own it is ignored (films said it twice in 13 minutes of tests). */
    private static boolean heard(String json) {
        try {
            if (verbose) Log.i(TAG, "test: heard " + json.replaceAll("\\s+", " "));
            JSONArray w = new JSONObject(json).optJSONArray("result");
            if (w == null) return false;
            for (int i = 0; i < w.length(); i++) {
                JSONObject o = w.getJSONObject(i);
                if (!"jarvis".equals(o.optString("word"))) continue;
                double conf = o.optDouble("conf", 0);
                boolean phrase = i > 0 && "dis-moi".equals(w.getJSONObject(i - 1).optString("word"));
                boolean ok = phrase && conf >= CONF_PHRASE;
                Log.i(TAG, (ok ? "WAKE " : "ignored ") + (phrase ? "dis-moi " : "") + "jarvis conf=" + String.format(java.util.Locale.ROOT, "%.2f", conf));
                if (ok) return true;
            }
        } catch (Exception ignored) {
            // not JSON: nothing heard
        }
        return false;
    }

    /** The USB microphone plugged into the TV, the one that hears the room (the built-in one gives zeros). */
    private static AudioDeviceInfo usbMic(Context c) {
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return null;
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_USB_DEVICE || t == AudioDeviceInfo.TYPE_USB_HEADSET) return d;
        }
        return null;
    }

    /** A soft two-note chime: the TV heard its name. */
    static void chime() {
        new Thread(() -> {
            int rate = 22050, n = rate * 26 / 100;
            short[] s = new short[n];
            for (int i = 0; i < n; i++) {
                double t = i / (double) rate;
                double f = t < 0.11 ? 880 : 1318.5;
                double local = t < 0.11 ? t : t - 0.11;
                double env = Math.min(1, local * 200) * Math.exp(-local * 14);
                s[i] = (short) (Math.sin(2 * Math.PI * f * t) * env * 0.22 * Short.MAX_VALUE);
            }
            playPcm(s, rate, 1);
        }, "WakeChime").start();
    }

    private static void playPcm(short[] s, int rate, int channels) {
        AudioTrack at = null;
        try {
            at = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(channels == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(rate * channels * 2 / 5).build();
            at.play();
            for (int i = 0; i < s.length; i += rate) at.write(s, i, Math.min(rate, s.length - i));   // blocks while it plays
            Thread.sleep(300);
        } catch (Exception ignored) {
            // no sound: the listening animation still shows
        } finally {
            if (at != null) at.release();
        }
    }

    // ------------------------------------------------------------------ test hook

    /**
     * Test hook: adb shell setprop debug.compagnon.wake "play-<name>-x" plays <name>.wav (16-bit PCM) from
     * the launcher's wake-test folder through the TV's speakers while the phrase is listened for: the sound
     * of a film, or the phrase itself, heard by the microphone as it would be in the room. A new value each time.
     */
    private static String lastTest;
    /** debug.compagnon.wake "log-x": the microphone level and every result in the log, for the tests only. */
    private static volatile boolean verbose;

    private static void testHook(Context c) {
        String v = "";
        try {
            Object o = Class.forName("android.os.SystemProperties").getMethod("get", String.class)
                    .invoke(null, "debug.compagnon.wake");
            v = o == null ? "" : o.toString().trim();
        } catch (Exception ignored) {
            // not available
        }
        if (lastTest == null) { lastTest = v; return; }
        if (v.isEmpty() || v.equals(lastTest)) return;
        lastTest = v;
        String[] p = v.split("-");
        if (p[0].equals("log")) { verbose = true; return; }
        if (p[0].equals("quiet")) { verbose = false; return; }
        if (p.length < 2) return;
        File base = c.getExternalFilesDir(null);
        if (base == null) return;
        File f = new File(base, "wake-test/" + p[1] + ".wav");
        if ("play".equals(p[0])) new Thread(() -> playWav(f), "WakeTest").start();
        else if ("feed".equals(p[0])) feed(f);   // decoded straight from the file (16 kHz mono): the microphone left out
    }

    /** Test: decodes a 16 kHz mono file with the same grammar and rule, on the wake thread (the model is loaded). */
    private static void feed(File f) {
        if (model == null) return;
        try (FileInputStream in = new FileInputStream(f); Recognizer r = new Recognizer(model, RATE, GRAMMAR)) {
            r.setWords(true);
            byte[] b = new byte[(int) f.length()];
            int n = 0, k;
            while (n < b.length && (k = in.read(b, n, b.length - n)) > 0) n += k;
            long t0 = SystemClock.elapsedRealtime();
            int wakes = 0, chunk = RATE / 5 * 2;   // 200 ms of bytes
            for (int i = 44; i < n; i += chunk) {
                if (r.acceptWaveForm(java.util.Arrays.copyOfRange(b, i, Math.min(n, i + chunk)), Math.min(chunk, n - i))
                        && heard(r.getResult())) wakes++;
            }
            if (heard(r.getFinalResult())) wakes++;
            Log.i(TAG, "test: feed " + f.getName() + " -> " + wakes + " wake(s), " + (n - 44) / 2 / RATE + " s of sound in "
                    + (SystemClock.elapsedRealtime() - t0) + " ms");
        } catch (Exception e) {
            Log.w(TAG, "test: feed " + e);
        }
    }

    private static void playWav(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            int channels = (b[22] & 0xFF) | (b[23] & 0xFF) << 8;
            int rate = (b[24] & 0xFF) | (b[25] & 0xFF) << 8 | (b[26] & 0xFF) << 16 | (b[27] & 0xFF) << 24;
            int at = 12;   // find the "data" chunk
            while (at + 8 < n && !(b[at] == 'd' && b[at + 1] == 'a' && b[at + 2] == 't' && b[at + 3] == 'a')) {
                at += 8 + ((b[at + 4] & 0xFF) | (b[at + 5] & 0xFF) << 8 | (b[at + 6] & 0xFF) << 16 | (b[at + 7] & 0xFF) << 24);
            }
            at += 8;
            short[] s = new short[(n - at) / 2];
            for (int i = 0; i < s.length; i++) s[i] = (short) ((b[at + 2 * i] & 0xFF) | b[at + 2 * i + 1] << 8);
            Log.i(TAG, "test: playing " + f.getName() + " (" + s.length / channels / rate + " s)");
            playPcm(s, rate, channels);
            Log.i(TAG, "test: done " + f.getName());
        } catch (Exception e) {
            Log.w(TAG, "test: " + e);
        }
    }
}
