package com.gathin.tvhome;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.View;

import java.util.Random;

/**
 * The night screen « Galaxie » (Canvas, about 30 frames a second, nothing allocated per frame but the text paths).
 *
 * Pure black, only stars and fibres (white, ice blue, magenta):
 * - three spiral arms of 100 stars (radius 70..290, angle = arm·120° + r/95), flattened to an ellipse, thicker at the
 *   centre, turning very slowly; each star is joined to its 2 nearest neighbours of the same arm; soft twinkle,
 *   a halo on the big ones; everything melts towards the screen's edges;
 * - an outer orbit of 80 stars (radius 310) is a 24 h dial, 0 h at the top: a white star for now, a magenta star
 *   for the alarm, a magenta arc between them with a small light running along it, « RÉVEIL 7:30 » beside it;
 * - the time in the centre, drawn as a constellation (polyline glyphs on a 4×6 grid, a star on every vertex),
 *   woven stroke by stroke; the date written along the top of the orbit, the weather along its bottom (Outfit 200,
 *   spaced small capitals);
 * - a very slow camera (yaw ±0.2 rad over ~130 s, slight pitch), no shake. Every one or two minutes a dive: the
 *   fibres and texts come undone, the stars scatter into a nebula, the camera flies in (4 s), stays (5 s), comes
 *   out (4 s) and everything is woven again. On each new minute the same undoing and weaving, without the dive.
 */
final class GalaxyView extends View {
    private static final int WHITE = 0xEEF3FF, ICE = 0x8FE3FF, MAG = 0xFF4FC3;
    private static final int ARMS = 3, PER_ARM = 100, ORBIT = 80;
    private static final float ORBIT_R = 310, TEXT_R = 334, PITCH = 0.582f;   // sin(0.582) = 0.55

    // ---- stars: arms then the orbit
    private final int n = ARMS * PER_ARM;
    private final float[] r = new float[n], a0 = new float[n], h = new float[n], size = new float[n];
    private final float[] ox = new float[n], oy = new float[n], oh = new float[n], tw = new float[n], ph = new float[n];
    private final int[] col = new int[n];
    private final int[] ea, eb;
    private final float[] sx = new float[n], sy = new float[n], sk = new float[n], sa = new float[n];
    private final float[] obx = new float[ORBIT], oby = new float[ORBIT], oba = new float[ORBIT];
    private final float[] tmp = new float[4];

    // ---- texts and the dial
    private String time = "", shownTime = "";
    private String date = "", weather = "", alarmText = "";
    private String shownDate = "", shownWeather = "", shownAlarm = "";
    private long alarmAt;
    private float light;
    private float[][] glyphSeg = new float[0][];   // x0 y0 x1 y1 per segment (grid units, with the jitter)
    private float[][] glyphDot = new float[0][];
    private float glyphW;

    // ---- timeline
    private static final int FORMED = 0, UNDO = 1, FLY_IN = 2, INSIDE = 3, FLY_OUT = 4, WEAVE = 5;
    private int phase = WEAVE;
    private float phaseT, form, scatter, dive;
    private boolean diving;
    private float nextDive = 70, t;
    private long last;
    private long propT, statT, drawMs;
    private int frames;
    private int lastDebug = -1;

    // ---- drawing: batches, reused every frame
    private static final int LV = 13, PL = 9;
    private static final int[] COLS = {WHITE, ICE, MAG};
    private final float[][] lineB = new float[3 * LV][];
    private final int[] lineN = new int[3 * LV];
    private final float[][] ptB = new float[3 * PL * 4][];
    private final int[] ptN = new int[3 * PL * 4];
    private final float[] tl = new float[1200], pBig = new float[600], pSmall = new float[200];
    private static int ci(int rgb) { return rgb == ICE ? 1 : rgb == MAG ? 2 : 0; }
    // ---- drawing
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG), dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowP = new Paint(Paint.FILTER_BITMAP_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Bitmap[] glow = new Bitmap[3];
    private final Path path = new Path();
    private final android.graphics.RectF dst = new android.graphics.RectF();
    private float S = 1, cx, cy, W, H;
    private float yaw, pitch = PITCH, camD = 1600;

    GalaxyView(Context c, Typeface outfit200) {
        super(c);
        Random rnd = new Random(42);
        for (int arm = 0, i = 0; arm < ARMS; arm++) {
            for (int q = 0; q < PER_ARM; q++, i++) {
                float rr = 70 + 220 * (float) Math.pow(rnd.nextFloat(), 0.85);
                r[i] = rr;
                a0[i] = (float) (arm * Math.PI * 2 / 3 + rr / 95 + rnd.nextGaussian() * 0.16);
                float thick = 6 + 22 * (1 - (rr - 70) / 220);
                h[i] = (float) rnd.nextGaussian() * thick;
                float s = rnd.nextFloat();
                size[i] = s > 0.9f ? 1.9f + rnd.nextFloat() * 0.8f : 0.7f + s * 0.9f;
                float cc = rnd.nextFloat();
                col[i] = cc < 0.12f ? MAG : cc < 0.42f ? ICE : WHITE;
                double th = rnd.nextFloat() * Math.PI * 2, ph2 = Math.acos(2 * rnd.nextFloat() - 1);
                float d = 40 + rnd.nextFloat() * 70;
                ox[i] = (float) (Math.cos(th) * Math.sin(ph2)) * d;
                oy[i] = (float) (Math.sin(th) * Math.sin(ph2)) * d;
                oh[i] = (float) Math.cos(ph2) * d;
                tw[i] = 0.6f + rnd.nextFloat() * 1.4f;
                ph[i] = rnd.nextFloat() * 7;
            }
        }
        // 2 nearest neighbours in the same arm (the spin keeps the distances)
        int[] la = new int[n * 2], lb = new int[n * 2];
        int m = 0;
        java.util.HashSet<Long> seen = new java.util.HashSet<>();
        for (int i = 0; i < n; i++) {
            int arm = i / PER_ARM;
            int b1 = -1, b2 = -1;
            float d1 = Float.MAX_VALUE, d2 = Float.MAX_VALUE;
            float xi = r[i] * (float) Math.cos(a0[i]), yi = r[i] * (float) Math.sin(a0[i]);
            for (int j = arm * PER_ARM; j < (arm + 1) * PER_ARM; j++) {
                if (j == i) continue;
                float dx = r[j] * (float) Math.cos(a0[j]) - xi, dy = r[j] * (float) Math.sin(a0[j]) - yi, dh = h[j] - h[i];
                float d = dx * dx + dy * dy + dh * dh;
                if (d < d1) { d2 = d1; b2 = b1; d1 = d; b1 = j; } else if (d < d2) { d2 = d; b2 = j; }
            }
            for (int b : new int[]{b1, b2}) {
                if (b < 0) continue;
                long key = Math.min(i, b) * 100000L + Math.max(i, b);
                if (seen.add(key)) { la[m] = i; lb[m] = b; m++; }
            }
        }
        ea = java.util.Arrays.copyOf(la, m);
        eb = java.util.Arrays.copyOf(lb, m);
        for (int b = 0; b < lineB.length; b++) lineB[b] = new float[m * 4];
        for (int b = 0; b < ptB.length; b++) ptB[b] = new float[n * 2];

        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        dot.setStyle(Paint.Style.FILL);
        text.setTypeface(outfit200);
        int[] cols = {WHITE, ICE, MAG};
        for (int k = 0; k < 3; k++) {
            Bitmap b = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
            Paint g = new Paint(Paint.ANTI_ALIAS_FLAG);
            int cc = 0xFF000000 | cols[k];
            g.setShader(new RadialGradient(32, 32, 32, new int[]{cc, (0x55 << 24) | cols[k], 0}, new float[]{0, 0.25f, 1}, Shader.TileMode.CLAMP));
            new Canvas(b).drawCircle(32, 32, 32, g);
            glow[k] = b;
        }
        setWillNotDraw(false);
    }

    // ---------------------------------------------------------------- inputs (NightActivity)

    void setTime(String hm) {
        if (hm == null || hm.equals(time)) return;
        boolean first = time.isEmpty();
        time = hm;
        if (first) { layoutGlyphs(hm); shownTime = hm; }
        else if (phase == FORMED) go(UNDO);   // a new minute: undone and woven again, without the dive
    }

    void setDate(String d) { date = d == null ? "" : d; if (shownDate.isEmpty()) shownDate = date; }
    void setWeather(String w) { weather = w == null ? "" : w; if (shownWeather.isEmpty() || phase == FORMED && form >= 1) shownWeather = weather; }
    void setAlarm(long at, String label) {
        alarmAt = at;
        alarmText = at > 0 && label != null && !label.isEmpty() ? "RÉVEIL " + label : "";
        if (shownAlarm.isEmpty()) shownAlarm = alarmText;
    }
    /** 0 = night (texts at about 55 %), 1 = day (dawn, ringing). */
    void setLight(float e) { light = Math.max(0, Math.min(1, e)); }

    private void go(int p) { phase = p; phaseT = 0; }

    // ---------------------------------------------------------------- the glyphs of the time

    private static final float[][][] DIGITS = {
            {{0, 1, 1, 0, 3, 0, 4, 1, 4, 5, 3, 6, 1, 6, 0, 5, 0, 1}},
            {{1, 1.2f, 2.5f, 0, 2.5f, 6}},
            {{0, 1, 1, 0, 3, 0, 4, 1, 4, 2, 0, 6, 4, 6}},
            {{0, .6f, 1, 0, 3, 0, 4, 1, 4, 2, 3, 3, 1.6f, 3}, {3, 3, 4, 4, 4, 5, 3, 6, 1, 6, 0, 5.4f}},
            {{3, 6, 3, 0, 0, 4, 4, 4}},
            {{4, 0, .4f, 0, 0, 3, 3, 3, 4, 4, 4, 5, 3, 6, 1, 6, 0, 5.4f}},
            {{3.6f, 0, 1.5f, 0, 0, 1.8f, 0, 5, 1, 6, 3, 6, 4, 5, 4, 4, 3, 3, 1, 3, 0, 4}},
            {{0, 0, 4, 0, 1.4f, 6}},
            {{1, 3, 0, 2, 0, 1, 1, 0, 3, 0, 4, 1, 4, 2, 3, 3, 1, 3, 0, 4, 0, 5, 1, 6, 3, 6, 4, 5, 4, 4, 3, 3}},
            {{4, 2, 3, 3, 1, 3, 0, 2, 0, 1, 1, 0, 3, 0, 4, 1, 4, 4.2f, 2.4f, 6, .6f, 6}},
    };

    private void layoutGlyphs(String s) {
        java.util.ArrayList<float[]> segs = new java.util.ArrayList<>(), dots = new java.util.ArrayList<>();
        float x = 0;
        Random j = new Random(s.hashCode());
        for (int c = 0; c < s.length(); c++) {
            char ch = s.charAt(c);
            if (ch == ':') {
                dots.add(new float[]{x + 0.5f, 1.9f});
                dots.add(new float[]{x + 0.5f, 4.1f});
                x += 1 + 1.3f;
                continue;
            }
            int d = ch - '0';
            if (d < 0 || d > 9) continue;
            for (float[] poly : DIGITS[d]) {
                float px = 0, py = 0;
                float jx = 0, jy = 0;
                for (int k = 0; k + 1 < poly.length; k += 2) {
                    float nx = x + poly[k] + (float) j.nextGaussian() * 0.08f, ny = poly[k + 1] + (float) j.nextGaussian() * 0.08f;
                    if (k > 0) segs.add(new float[]{px, py, nx, ny});
                    px = nx; py = ny;
                }
            }
            x += 4 + 1.3f;
        }
        glyphSeg = segs.toArray(new float[0][]);
        glyphDot = dots.toArray(new float[0][]);
        glyphW = Math.max(0, x - 1.3f);
    }

    // ---------------------------------------------------------------- the timeline

    private static float ease(float k) { k = Math.max(0, Math.min(1, k)); return k * k * (3 - 2 * k); }
    private static float clamp(float v) { return v < 0 ? 0 : v > 1 ? 1 : v; }

    private void step(float dt) {
        t += dt;
        phaseT += dt;
        switch (phase) {
            case FORMED:
                form = 1; scatter = Math.max(0, scatter - dt);
                if ((nextDive -= dt) <= 0) { diving = true; go(UNDO); }
                break;
            case UNDO: {
                float k = ease(phaseT / (diving ? 1.4f : 0.9f));
                form = 1 - k;
                scatter = Math.max(scatter, k * (diving ? 1f : 0.25f));
                if (k >= 1) go(diving ? FLY_IN : WEAVE);
                break;
            }
            case FLY_IN:
                dive = ease(phaseT / 4f);
                if (phaseT >= 4) go(INSIDE);
                break;
            case INSIDE:
                dive = 1;
                if (phaseT >= 5) go(FLY_OUT);
                break;
            case FLY_OUT:
                dive = 1 - ease(phaseT / 4f);
                if (phaseT >= 4) { dive = 0; go(WEAVE); }
                break;
            case WEAVE: {
                if (phaseT <= dt) {   // the new texts, all at once
                    if (!time.equals(shownTime) || glyphSeg.length == 0) { layoutGlyphs(time); shownTime = time; }
                    shownDate = date; shownWeather = weather; shownAlarm = alarmText;
                }
                float k = phaseT / 2.2f;
                form = ease(k);
                scatter = Math.min(scatter, 1 - ease(k * 1.3f));
                if (k >= 1) {
                    form = 1; scatter = 0;
                    if (diving) { diving = false; nextDive = 60 + new Random().nextFloat() * 60; }
                    go(FORMED);
                    if (!time.equals(shownTime)) go(UNDO);
                }
                break;
            }
        }
        // the camera: very slow yaw and a slight pitch, no shake
        yaw = 0.2f * (float) Math.sin(t * Math.PI * 2 / 130);
        pitch = PITCH + 0.07f * (float) Math.sin(t * Math.PI * 2 / 170 + 1);
        camD = 1600 - 1430 * dive;
    }

    private void debugDive() {
        long now = SystemClock.uptimeMillis();
        if (now - propT < 1000) return;
        propT = now;
        int v = -1;
        try {
            Object o = Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, "debug.compagnon.dive");
            String s = o == null ? "" : o.toString().trim();
            v = s.isEmpty() ? -1 : Integer.parseInt(s);
        } catch (Exception ignored) {
            // no test
        }
        if (v == 1 && lastDebug != 1 && phase == FORMED) nextDive = 0;   // adb: setprop debug.compagnon.dive 1
        lastDebug = v;
    }

    // ---------------------------------------------------------------- projection

    /** Disk point (x, y in the disk plane, h = thickness) to the screen: tmp = x, y, scale, visibility. */
    private float cY = 1, sY, cP, sP;

    private void proj(float x, float y, float hh) {
        float x1 = x * cY + y * sY, z1 = -x * sY + y * cY;
        float ys = z1 * sP - hh * cP, zd = z1 * cP + hh * sP;
        // diving: the camera comes down the view axis, beside the core, between the stars
        x1 -= 30 * dive;
        float depth = camD + zd;
        float vis = clamp((depth - 40) / 140);
        float k = 1600f / Math.max(40, depth) * (camD / 1600f) + (1 - camD / 1600f) * 0;
        k = Math.min(k, 6);
        tmp[0] = cx + x1 * k * S;
        tmp[1] = cy + ys * k * S;
        tmp[2] = k;
        tmp[3] = vis;
    }

    private float edge(float x, float y) {
        float dx = (x - W / 2) / (W * 0.5f), dy = (y - H / 2) / (H * 0.5f);
        float d = (float) Math.sqrt(dx * dx + dy * dy);
        return d <= 0.78f ? 1 : d >= 1.02f ? 0 : 1 - ease((d - 0.78f) / 0.24f);
    }

    private static int argb(float a, int rgb) {
        return (Math.max(0, Math.min(255, Math.round(a * 255))) << 24) | rgb;
    }

    private Bitmap glowOf(int rgb) { return rgb == MAG ? glow[2] : rgb == ICE ? glow[1] : glow[0]; }

    private void halo(Canvas c, float x, float y, float rad, int rgb, float a) {
        if (a <= 0.01f) return;
        glowP.setAlpha(Math.max(0, Math.min(255, Math.round(a * 255))));
        dst.set(x - rad, y - rad, x + rad, y + rad);
        c.drawBitmap(glowOf(rgb), null, dst, glowP);
    }

    // ---------------------------------------------------------------- one frame

    @Override
    protected void onDraw(Canvas c) {
        long now = SystemClock.uptimeMillis();
        float dt = last == 0 ? 0.033f : Math.min(0.1f, (now - last) / 1000f);
        last = now;
        debugDive();
        step(dt);
        W = getWidth(); H = getHeight();
        S = W / 1280f;
        cx = W / 2; cy = H / 2 + 6 * S;
        cY = (float) Math.cos(yaw); sY = (float) Math.sin(yaw); cP = (float) Math.cos(pitch); sP = (float) Math.sin(pitch);
        float spin = t * 0.025f, sc = ease(scatter);
        float bright = 0.62f + 0.38f * light, textA = 0.55f + 0.4f * light;

        // stars of the arms
        for (int i = 0; i < n; i++) {
            float a = a0[i] + spin;
            float x = r[i] * (float) Math.cos(a) + ox[i] * sc, y = r[i] * (float) Math.sin(a) + oy[i] * sc, hh = h[i] + oh[i] * sc;
            proj(x, y, hh);
            sx[i] = tmp[0]; sy[i] = tmp[1]; sk[i] = tmp[2];
            sa[i] = tmp[3] * edge(tmp[0], tmp[1]);
        }
        // fibres (fade with the undoing and the scattering), drawn in a few batches: colour x alpha step
        float fib = form * (1 - sc) * bright;
        if (fib > 0.01f) {
            java.util.Arrays.fill(lineN, 0);
            for (int e = 0; e < ea.length; e++) {
                int p = ea[e], q = eb[e];
                float al = 0.2f * fib * Math.min(sa[p], sa[q]) * (0.7f + 0.3f * Math.min(sk[p], 1.4f));
                int lv = Math.min(LV - 1, Math.round(al / 0.02f));
                if (lv <= 0) continue;
                int b = ci(col[p]) * LV + lv, o = lineN[b];
                float[] arr = lineB[b];
                arr[o] = sx[p]; arr[o + 1] = sy[p]; arr[o + 2] = sx[q]; arr[o + 3] = sy[q];
                lineN[b] = o + 4;
            }
            line.setStrokeWidth(Math.max(1f, 0.9f * S));
            for (int b = 0; b < lineB.length; b++) {
                if (lineN[b] == 0) continue;
                line.setColor(argb((b % LV) * 0.02f, COLS[b / LV]));
                c.drawLines(lineB[b], 0, lineN[b], line);
            }
        }
        // stars: round points in batches (colour x alpha step x size step), halos on the big ones
        java.util.Arrays.fill(ptN, 0);
        for (int i = 0; i < n; i++) {
            if (sa[i] < 0.01f) continue;
            float twk = 0.72f + 0.28f * (float) Math.sin(t * tw[i] + ph[i]);
            float k = Math.min(sk[i], 4), rad = size[i] * S * (0.8f + 0.35f * k) * (1 + 0.5f * sc);
            float al = sa[i] * twk * bright;
            int lv = Math.min(PL - 1, Math.round(al * 0.95f * (PL - 1)));
            if (lv > 0) {
                int sz = rad < 1.3f * S ? 0 : rad < 2.2f * S ? 1 : rad < 3.5f * S ? 2 : 3;
                int b = (ci(col[i]) * PL + lv) * 4 + sz, o = ptN[b];
                ptB[b][o] = sx[i]; ptB[b][o + 1] = sy[i];
                ptN[b] = o + 2;
            }
            if (size[i] > 1.8f || (sc > 0.3f && i % 4 == 0)) halo(c, sx[i], sy[i], rad * (size[i] > 1.8f ? 7 : 4.5f), col[i], al * (size[i] > 1.8f ? 0.45f : 0.18f * sc));
        }
        dot.setStyle(Paint.Style.STROKE);
        dot.setStrokeCap(Paint.Cap.ROUND);
        for (int b = 0; b < ptB.length; b++) {
            if (ptN[b] == 0) continue;
            int sz = b % 4, lv = (b / 4) % PL, cc = b / 4 / PL;
            dot.setStrokeWidth(S * (sz == 0 ? 2f : sz == 1 ? 3.4f : sz == 2 ? 5.4f : 8f));
            dot.setColor(argb(lv / (float) (PL - 1), COLS[cc]));
            c.drawPoints(ptB[b], 0, ptN[b], dot);
        }
        dot.setStyle(Paint.Style.FILL);

        // the 24 h orbit, fixed (it does not turn with the arms)
        float dialA = (1 - dive) * bright;
        for (int i = 0; i < ORBIT; i++) {
            double a = -Math.PI / 2 + i * Math.PI * 2 / ORBIT;
            proj(ORBIT_R * (float) Math.cos(a), ORBIT_R * (float) Math.sin(a), 0);
            obx[i] = tmp[0]; oby[i] = tmp[1]; oba[i] = tmp[3] * edge(tmp[0], tmp[1]) * dialA;
        }
        if (dialA > 0.01f) {
            int o = 0, pb = 0, ps = 0;
            for (int i = 0; i < ORBIT; i++) {
                int j = (i + 1) % ORBIT;
                tl[o++] = obx[i]; tl[o++] = oby[i]; tl[o++] = obx[j]; tl[o++] = oby[j];
                if (i % 10 == 0) { pBig[pb++] = obx[i]; pBig[pb++] = oby[i]; } else { pSmall[ps++] = obx[i]; pSmall[ps++] = oby[i]; }
            }
            line.setStrokeWidth(Math.max(1f, 0.8f * S));
            line.setColor(argb(0.12f * form * dialA, ICE));
            c.drawLines(tl, 0, o, line);
            dot.setStyle(Paint.Style.STROKE);
            dot.setStrokeWidth(2.8f * S);
            dot.setColor(argb(0.55f * dialA, WHITE));
            c.drawPoints(pBig, 0, pb, dot);
            dot.setStrokeWidth(1.8f * S);
            dot.setColor(argb(0.45f * dialA, ICE));
            c.drawPoints(pSmall, 0, ps, dot);
            dot.setStyle(Paint.Style.FILL);
        }
        java.util.Calendar cal = java.util.Calendar.getInstance();
        float nowH = cal.get(java.util.Calendar.HOUR_OF_DAY) + cal.get(java.util.Calendar.MINUTE) / 60f;
        float aNow = dialAngle(nowH);
        if (alarmAt > System.currentTimeMillis() && alarmAt - System.currentTimeMillis() < 24 * 3600_000L && dialA > 0.01f) {
            java.util.Calendar ac = java.util.Calendar.getInstance();
            ac.setTimeInMillis(alarmAt);
            float alH = ac.get(java.util.Calendar.HOUR_OF_DAY) + ac.get(java.util.Calendar.MINUTE) / 60f;
            float span = alH - nowH;
            if (span <= 0) span += 24;
            // the magenta arc, from now to the alarm, woven with the rest
            int steps = Math.max(8, Math.round(span * 6));
            float drawn = steps * form;
            line.setStrokeWidth(Math.max(1f, 1.4f * S));
            float lx = 0, ly = 0;
            int o = 0;
            for (int s2 = 0; s2 <= drawn && o + 4 <= tl.length; s2++) {
                proj(ORBIT_R * (float) Math.cos(dialAngle(nowH + span * s2 / steps)), ORBIT_R * (float) Math.sin(dialAngle(nowH + span * s2 / steps)), 0);
                if (s2 > 0) { tl[o++] = lx; tl[o++] = ly; tl[o++] = tmp[0]; tl[o++] = tmp[1]; }
                lx = tmp[0]; ly = tmp[1];
            }
            line.setColor(argb(0.5f * dialA, MAG));
            c.drawLines(tl, 0, o, line);
            // the little light running along it
            float run = (t * 0.09f) % 1f;
            proj(ORBIT_R * (float) Math.cos(dialAngle(nowH + span * run)), ORBIT_R * (float) Math.sin(dialAngle(nowH + span * run)), 0);
            halo(c, tmp[0], tmp[1], 9 * S, MAG, 0.8f * dialA * form * (float) Math.sin(Math.PI * run));
            // the alarm star and its label
            float aA = dialAngle(alH);
            proj(ORBIT_R * (float) Math.cos(aA), ORBIT_R * (float) Math.sin(aA), 0);
            float axs = tmp[0], ays = tmp[1];
            halo(c, axs, ays, 22 * S, MAG, 0.75f * dialA);
            dot.setColor(argb(0.95f * dialA, 0xFFFFFF));
            c.drawCircle(axs, ays, 2.2f * S, dot);
            if (!shownAlarm.isEmpty()) {
                text.setTextSize(12 * S);
                text.setLetterSpacing(2.5f / 12f);
                text.setTextAlign(axs >= cx ? Paint.Align.LEFT : Paint.Align.RIGHT);
                text.setColor(argb(textA * form * dialA, 0xFF8FD6));
                float dx = axs - cx, dy = ays - cy, L = (float) Math.max(1, Math.hypot(dx, dy));
                c.drawText(shownAlarm, axs + dx / L * 16 * S, ays + dy / L * 16 * S + 4 * S, text);
            }
        }
        // now: a white star on the dial
        proj(ORBIT_R * (float) Math.cos(aNow), ORBIT_R * (float) Math.sin(aNow), 0);
        halo(c, tmp[0], tmp[1], 16 * S, WHITE, 0.55f * dialA);
        dot.setColor(argb(dialA, 0xFFFFFF));
        c.drawCircle(tmp[0], tmp[1], 2f * S, dot);

        // the date along the top of the orbit, the weather along its bottom
        text.setTextAlign(Paint.Align.LEFT);
        arcText(c, shownDate, true, 15 * S, textA * form * (1 - dive));
        arcText(c, shownWeather, false, 13 * S, textA * 0.9f * form * (1 - dive));

        // the time, a constellation woven stroke by stroke
        drawTime(c, textA);
        long spent = SystemClock.uptimeMillis() - now;
        drawMs += spent; frames++;
        if (now - statT > 5000) {
            android.util.Log.i("Galaxie", String.format(java.util.Locale.ROOT, "%.1f i/s, dessin %.1f ms", frames * 1000f / (now - statT), drawMs / (float) Math.max(1, frames)));
            statT = now; frames = 0; drawMs = 0;
        }
        postInvalidateDelayed(Math.max(0, 22 - spent));   // the next vsync after that: about 30 frames a second
    }

    @Override
    protected void onVisibilityChanged(View v, int visibility) {
        super.onVisibilityChanged(v, visibility);
        last = 0;
        if (visibility == VISIBLE) invalidate();
    }

    /** Hour of the day (0..24) to the angle on the dial: 0 h at the top, clockwise. */
    private static float dialAngle(float hour) {
        return (float) (-Math.PI / 2 + hour / 24 * Math.PI * 2);
    }

    private void arcText(Canvas c, String s, boolean top, float size, float a) {
        if (s.isEmpty() || a <= 0.01f) return;
        text.setTextSize(size);
        text.setLetterSpacing(3f / 15f);
        text.setColor(argb(a, 0xDDE3F2));
        path.reset();
        float span = 0.95f;
        for (int i = 0; i <= 40; i++) {
            float u = i / 40f;
            double ang = top ? -Math.PI / 2 - span + 2 * span * u : Math.PI / 2 + span - 2 * span * u;
            proj(TEXT_R * (float) Math.cos(ang), TEXT_R * (float) Math.sin(ang), 0);
            if (i == 0) path.moveTo(tmp[0], tmp[1]); else path.lineTo(tmp[0], tmp[1]);
        }
        float len = new android.graphics.PathMeasure(path, false).getLength(), w = text.measureText(s);
        c.drawTextOnPath(s, path, Math.max(0, (len - w) / 2), top ? -6 * S : size * 0.95f, text);
    }

    private void drawTime(Canvas c, float textA) {
        if (glyphSeg.length == 0 && glyphDot.length == 0) return;
        float u = 16 * S * (1 + 0.6f * dive), gx = cx - glyphW * u / 2, gy = cy - 3 * u - dive * 30 * S;
        float p = form, nS = glyphSeg.length;
        float hide = 1 - dive;
        if (hide <= 0.01f) return;
        int o = 0, q = 0;
        for (int i = 0; i < glyphSeg.length && o + 4 <= tl.length; i++) {
            float st = i / Math.max(1f, nS) * 0.7f, f = clamp((p - st) / 0.3f);
            if (f <= 0) continue;
            float[] sgm = glyphSeg[i];
            float x0 = gx + sgm[0] * u, y0 = gy + sgm[1] * u, x1 = gx + sgm[2] * u, y1 = gy + sgm[3] * u;
            tl[o++] = x0; tl[o++] = y0; tl[o++] = x0 + (x1 - x0) * f; tl[o++] = y0 + (y1 - y0) * f;
            if (q + 4 <= pBig.length) {
                pBig[q++] = x0; pBig[q++] = y0;
                if (f >= 1) { pBig[q++] = x1; pBig[q++] = y1; }
            }
        }
        for (int i = 0; i < glyphDot.length && q + 2 <= pBig.length; i++) {
            if (p < 0.5f) break;
            pBig[q++] = gx + glyphDot[i][0] * u; pBig[q++] = gy + glyphDot[i][1] * u;
        }
        // a soft ice-blue halo under fine white fibres, stars on every vertex
        float tw2 = 0.9f + 0.1f * (float) Math.sin(t * 1.7f);
        line.setStrokeWidth(4.5f * S);
        line.setColor(argb(0.09f * textA * hide, ICE));
        c.drawLines(tl, 0, o, line);
        line.setStrokeWidth(Math.max(1f, 1.1f * S));
        line.setColor(argb(0.85f * textA * hide, WHITE));
        c.drawLines(tl, 0, o, line);
        dot.setStyle(Paint.Style.STROKE);
        dot.setStrokeWidth(13 * S);
        dot.setColor(argb(0.06f * textA * hide * tw2, ICE));
        c.drawPoints(pBig, 0, q, dot);
        dot.setStrokeWidth(7 * S);
        dot.setColor(argb(0.14f * textA * hide * tw2, ICE));
        c.drawPoints(pBig, 0, q, dot);
        dot.setStrokeWidth(3.4f * S);
        dot.setColor(argb(Math.min(1, textA * hide * 1.1f), 0xFFFFFF));
        c.drawPoints(pBig, 0, q, dot);
        dot.setStyle(Paint.Style.FILL);
    }

    private void star(Canvas c, float x, float y, float a, int i) {
        if (a <= 0.01f) return;
        float twk = 0.8f + 0.2f * (float) Math.sin(t * 1.7f + i * 1.3f);
        halo(c, x, y, 7 * S, i % 5 == 0 ? MAG : ICE, 0.5f * a * twk);
        dot.setColor(argb(Math.min(1, a * twk * 1.1f), 0xFFFFFF));
        c.drawCircle(x, y, 1.7f * S, dot);
    }
}
