package com.gathin.tvhome;

import android.animation.TimeAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.Typeface;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * The night screen's clock, woven by the constellation: each digit is a chain of small points joined by thin
 * threads, sampled along the font's outline. Fibres grow from the constellation's heart (the hub) out to the
 * digits. On each new minute the points of the old time slide to the new time's outline and the threads re-knit.
 * Canvas only, and it draws nothing between two changes (about 2 s of animation a minute).
 */
final class WireClock extends View {
    private static final long WEAVE_MS = 2200;
    private static final float STEP_DP = 7f;

    private final Paint thread = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fibre = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glyphs = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private final TimeAnimator anim = new TimeAnimator();

    private String text = "";
    private float originX, baseline, hubX, hubY;
    /** Where each point starts and ends this weave, and the contour each point belongs to. */
    private float[] fromX = new float[0], fromY = new float[0], toX = new float[0], toY = new float[0];
    private int[] contour = new int[0];
    /** Fibre ends (on the digits and the small lines under them). */
    private final List<float[]> anchors = new ArrayList<>();
    private float t = 1f;
    private boolean firstWeave = true;
    private int color = 0xFF505662;
    private float[] lines = new float[0], points = new float[0], oldLines = new float[0];

    WireClock(Context c, Typeface tf, float textSizePx) {
        super(c);
        density = c.getResources().getDisplayMetrics().density;
        glyphs.setTypeface(tf);
        glyphs.setTextSize(textSizePx);
        thread.setStyle(Paint.Style.STROKE);
        thread.setStrokeWidth(Math.max(1f, 0.8f * density));
        dot.setStyle(Paint.Style.STROKE);
        dot.setStrokeCap(Paint.Cap.ROUND);
        dot.setStrokeWidth(2.6f * density);
        fibre.setStyle(Paint.Style.STROKE);
        fibre.setStrokeWidth(Math.max(1f, 0.7f * density));
        setWillNotDraw(false);
        anim.setTimeListener((a, total, dt) -> {
            t = Math.min(1f, total / (float) WEAVE_MS);
            build();
            invalidate();
            if (t >= 1f) a.end();
        });
    }

    /** The heart of the constellation, where the fibres come from (in this view's coordinates). */
    void setHub(float x, float y) {
        hubX = x;
        hubY = y;
    }

    /** Where the text sits: its left edge and baseline (this view's coordinates). */
    void setOrigin(float x, float base) {
        if (x == originX && base == baseline) return;
        originX = x;
        baseline = base;
        String s = text;
        text = "";
        setText(s);
    }

    /** Extra fibre ends, for the date and alarm lines under the clock. */
    void setLineAnchors(float[][] ends) {
        anchors.clear();
        for (float[] e : ends) anchors.add(e);
        invalidate();
    }

    void setColor(int c) {
        if (c == color) return;
        color = c;
        invalidate();
    }

    void setText(String s) {
        if (s == null || s.equals(text) || baseline == 0) {
            if (s != null && baseline == 0) text = s;
            return;
        }
        text = s;
        List<float[]> pts = new ArrayList<>();
        List<Integer> ids = new ArrayList<>();
        Path p = new Path();
        glyphs.getTextPath(s, 0, s.length(), originX, baseline, p);
        PathMeasure pm = new PathMeasure(p, true);
        float step = STEP_DP * density;
        int id = 0;
        float[] pos = new float[2];
        do {
            float len = pm.getLength();
            if (len < step * 1.5f) continue;
            int n = Math.max(3, Math.round(len / step));
            for (int i = 0; i < n; i++) {
                pm.getPosTan(len * i / n, pos, null);
                pts.add(new float[]{pos[0], pos[1]});
                ids.add(id);
            }
            id++;
        } while (pm.nextContour());
        int m = pts.size();
        float[] nx = new float[m], ny = new float[m], sx = new float[m], sy = new float[m];
        int[] nc = new int[m];
        float[] curX = currentX(), curY = currentY();
        int old = curX.length;
        for (int i = 0; i < m; i++) {
            nx[i] = pts.get(i)[0];
            ny[i] = pts.get(i)[1];
            nc[i] = ids.get(i);
            if (old == 0 || firstWeave) {   // the first time: everything grows out of the hub
                sx[i] = hubX;
                sy[i] = hubY;
            } else {
                int j = (int) ((long) i * old / m);
                sx[i] = curX[j];
                sy[i] = curY[j];
            }
        }
        firstWeave = false;
        oldLines = lines;   // the old threads stay where they were and come undone while the points leave
        fromX = sx;
        fromY = sy;
        toX = nx;
        toY = ny;
        contour = nc;
        t = 0f;
        build();
        if (anim.isStarted()) anim.end();
        anim.start();
    }

    private float[] currentX() {
        float[] r = new float[toX.length];
        float e = ease(t);
        for (int i = 0; i < r.length; i++) r[i] = fromX[i] + (toX[i] - fromX[i]) * e;
        return r;
    }

    private float[] currentY() {
        float[] r = new float[toY.length];
        float e = ease(t);
        for (int i = 0; i < r.length; i++) r[i] = fromY[i] + (toY[i] - fromY[i]) * e;
        return r;
    }

    private static float ease(float k) {
        return k * k * (3 - 2 * k);
    }

    /** Points and threads for this moment of the weave. */
    private void build() {
        float[] x = currentX(), y = currentY();
        int n = x.length;
        points = new float[n * 2];
        for (int i = 0; i < n; i++) {
            points[2 * i] = x[i];
            points[2 * i + 1] = y[i];
        }
        // each point joins the next one of its contour; the last one closes the loop
        lines = new float[n * 4];
        int k = 0;
        for (int i = 0; i < n; i++) {
            int j = i + 1 < n && contour[i + 1] == contour[i] ? i + 1 : first(i);
            lines[k++] = x[i];
            lines[k++] = y[i];
            lines[k++] = x[j];
            lines[k++] = y[j];
        }
    }

    private int first(int i) {
        int c = contour[i];
        while (i > 0 && contour[i - 1] == c) i--;
        return i;
    }

    @Override
    protected void onDraw(Canvas c) {
        if (points.length == 0) return;
        float e = ease(t);
        int rgb = color & 0xFFFFFF;
        int a = color >>> 24;
        // the old threads come undone in the first part of the weave, the new ones knit in the last part
        float undo = 1f - Math.min(1f, t / 0.4f), knit = Math.max(0f, (t - 0.55f) / 0.45f);
        if (undo > 0f && oldLines.length > 0) {
            thread.setColor((Math.round(a * 0.65f * undo) << 24) | rgb);
            c.drawLines(oldLines, thread);
        }
        if (knit > 0f) {
            thread.setColor((Math.round(a * 0.65f * ease(knit)) << 24) | rgb);
            c.drawLines(lines, thread);
        }
        dot.setColor((a << 24) | rgb);
        c.drawPoints(points, dot);
        // a few fibres from the constellation's heart: one per digit, one per small line
        fibre.setColor((Math.round(a * 0.22f) << 24) | rgb);
        Path f = new Path();
        int every = Math.max(1, contour.length / 4);
        for (int i = 0; i < contour.length; i += every) {
            if (i > 0 && contour[i] == contour[i - every]) continue;
            curve(f, points[2 * i], points[2 * i + 1]);
        }
        for (float[] end : anchors) curve(f, end[0], end[1]);
        c.drawPath(f, fibre);
    }

    /** A soft curve from the hub to (x, y), bowing a little downward. */
    private void curve(Path f, float x, float y) {
        float mx = (hubX + x) / 2, my = (hubY + y) / 2 + 40 * density;
        f.moveTo(hubX, hubY);
        f.quadTo(mx, my, x, y);
    }

    @Override
    protected void onDetachedFromWindow() {
        anim.end();
        super.onDetachedFromWindow();
    }
}
