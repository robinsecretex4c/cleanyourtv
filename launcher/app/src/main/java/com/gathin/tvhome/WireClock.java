package com.gathin.tvhome;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * The night screen's texts, drawn and woven by the constellation (ConstellationView, full screen under this view).
 *
 * The time is drawn as text (readable from far), with its outline traced by a thin continuous line. A few soft
 * fibres leave real nodes of the network (ConstellationView.anchors, so they follow its slow turns) and reach
 * the time, the date and the alarm and weather line. On each new minute and each time the camera dives into
 * the network or comes back out, all the texts change the same way: the fibres draw back and the texts fade
 * out, then the fibres reach out again, the time's outline is traced along them and every text fades back in.
 * Nothing else moves. Canvas only, about 30 frames a second; arrays are reused.
 */
final class WireClock extends View {
    private static final long OUT_MS = 900, IN_MS = 1900, FRAME_MS = 33;
    private static final int ICE = 0x9FDBFF, MAG = 0xFF4FA0, WHITE = 0xF4F6FF;
    private static final int[] FIBRE_COLORS = {ICE, WHITE, MAG, ICE};
    private static final int SEG = 24;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fibre = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;

    private ConstellationView source;
    private final float[] nodes = new float[ConstellationView.ANCHORS * 3 + 3];
    private boolean haveNodes;
    private float lastDiving = -1;

    private String text = "", shown = "";
    private float originX, baseline;
    private Path textPath = new Path();
    private final List<Path> contours = new ArrayList<>();
    private final List<Float> lengths = new ArrayList<>();
    private float textRight, textTop;
    /** Fibre ends on the small lines under the time. */
    private final List<float[]> lineEnds = new ArrayList<>();
    /** Views that change exactly like the time (the date, the alarm and weather line). */
    private final List<View> followers = new ArrayList<>();
    private long changeStart = -1;
    private boolean pendingIsNew;
    private int color = 0xFF505662;
    private final float[] seg = new float[(SEG + 1) * 2];
    private final float[] segLines = new float[SEG * 4];
    private final Path part = new Path();

    WireClock(Context c, Typeface tf, float textSizePx) {
        super(c);
        density = c.getResources().getDisplayMetrics().density;
        fill.setTypeface(tf);
        fill.setTextSize(textSizePx);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(Math.max(1f, 0.9f * density));
        outline.setStrokeJoin(Paint.Join.ROUND);
        fibre.setStyle(Paint.Style.STROKE);
        fibre.setStrokeCap(Paint.Cap.ROUND);
        fibre.setStrokeWidth(Math.max(1f, 0.8f * density));
        setWillNotDraw(false);
    }

    void setSource(ConstellationView c) {
        source = c;
    }

    void addFollower(View v) {
        followers.add(v);
    }

    /** Where the time sits: its left edge and baseline (this view's coordinates). */
    void setOrigin(float x, float base) {
        if (x == originX && base == baseline) return;
        originX = x;
        baseline = base;
        layoutText(shown.isEmpty() ? text : shown);
        if (changeStart < 0) change();
    }

    void setLineAnchors(float[][] ends) {
        lineEnds.clear();
        for (float[] e : ends) lineEnds.add(e);
    }

    void setColor(int c) {
        color = c;
    }

    void setText(String s) {
        if (s == null || s.equals(text)) return;
        text = s;
        if (baseline != 0) change();
    }

    /** All the texts come undone and are woven again (new minute, or the camera changed its plan). */
    private void change() {
        long now = SystemClock.uptimeMillis();
        if (changeStart >= 0 && now - changeStart < OUT_MS) return;   // already on its way out
        changeStart = shown.isEmpty() ? now - OUT_MS : now;           // the first time: straight in
        invalidate();
    }

    private void layoutText(String s) {
        shown = s;
        textPath = new Path();
        contours.clear();
        lengths.clear();
        if (s.isEmpty() || baseline == 0) return;
        fill.getTextPath(s, 0, s.length(), originX, baseline, textPath);
        PathMeasure pm = new PathMeasure(textPath, false);
        do {
            float len = pm.getLength();
            if (len < 2) continue;
            Path p = new Path();
            pm.getSegment(0, len, p, true);
            contours.add(p);
            lengths.add(len);
        } while (pm.nextContour());
        textRight = originX + fill.measureText(s);
        textTop = baseline + fill.ascent() * 0.72f;
    }

    private static float ease(float k) {
        k = Math.max(0f, Math.min(1f, k));
        return k * k * (3 - 2 * k);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (source != null && source.anchors(nodes)) haveNodes = true;
        float yaw = haveNodes ? nodes[ConstellationView.ANCHORS * 3] : 0;
        float diving = haveNodes ? nodes[ConstellationView.ANCHORS * 3 + 2] : 0;
        if (lastDiving >= 0 && diving != lastDiving) change();   // the camera changes its plan: everything recomposes
        lastDiving = diving;
        long now = SystemClock.uptimeMillis();
        // 0..1 out, then 0..1 in; "fibres" = how far the fibres reach, "show" = how much the texts show
        float fibres = 1f, show = 1f, trace = 1f;
        if (changeStart >= 0) {
            long e = now - changeStart;
            if (e < OUT_MS) {
                float k = ease(e / (float) OUT_MS);
                fibres = 1 - k;
                show = 1 - k;
            } else {
                if (!shown.equals(text)) layoutText(text);
                float k = (e - OUT_MS) / (float) IN_MS;
                fibres = ease(k / 0.45f);
                trace = ease((k - 0.25f) / 0.5f);
                show = ease((k - 0.5f) / 0.5f);
                if (k >= 1) changeStart = -1;
            }
        }
        // a slight drift with the camera's slow turns, the same for every text
        float dx = 6 * density * (float) Math.sin(yaw * 0.5f) - (1 - show) * 10 * density;
        for (View f : followers) {
            f.setTranslationX(dx);
            f.setAlpha(show);
        }
        int a = color >>> 24, rgb = color & 0xFFFFFF;
        float lum = (color & 0xFF) / 255f;
        if (haveNodes) drawFibres(c, fibres, lum, dx);
        if (!contours.isEmpty()) {
            c.save();
            c.translate(dx, 0);
            // the outline is traced along, then the time fades in inside it
            outline.setColor((Math.round(a * 0.55f * Math.max(trace * (changeStart >= 0 && now - changeStart < OUT_MS ? show : 1), 0)) << 24) | rgb);
            if (trace >= 1f) {
                c.drawPath(textPath, outline);
            } else if (trace > 0f) {
                for (int i = 0; i < contours.size(); i++) {
                    part.reset();
                    new PathMeasure(contours.get(i), false).getSegment(0, lengths.get(i) * trace, part, true);
                    c.drawPath(part, outline);
                }
            }
            if (show > 0f) {
                fill.setColor((Math.round(a * 0.82f * show) << 24) | rgb);
                c.drawPath(textPath, fill);
            }
            c.restore();
        }
        postInvalidateDelayed(FRAME_MS);
    }

    /** Soft continuous fibres from the network's nodes: two to the time, one to each small line. */
    private void drawFibres(Canvas c, float reach, float lum, float dx) {
        if (reach <= 0.01f || contours.isEmpty()) return;
        float midY = (textTop + baseline) / 2;
        List<float[]> ends = new ArrayList<>(4);
        ends.add(new float[]{originX + dx, midY});
        ends.add(new float[]{(originX + textRight) / 2 + dx, textTop});
        for (float[] e : lineEnds) ends.add(new float[]{e[0] + dx, e[1]});
        for (int f = 0; f < ends.size(); f++) {
            int j = (f * 5 + 3) % ConstellationView.ANCHORS;
            for (int tries = 0; tries < 4 && nodes[3 * j + 2] < 0.2f; tries++) j = (j + 3) % ConstellationView.ANCHORS;
            float sx = nodes[3 * j], sy = nodes[3 * j + 1], ex = ends.get(f)[0], ey = ends.get(f)[1];
            float bow = (f % 2 == 0 ? 1 : -1) * 36 * density;
            sample(sx, sy, sx + (ex - sx) * 0.4f, sy + bow, ex - 80 * density, ey, ex, ey);
            int upto = Math.max(1, Math.round(SEG * reach));
            int col = FIBRE_COLORS[f % FIBRE_COLORS.length];
            int alpha = Math.max(0, Math.min(255, Math.round(255 * 0.22f * (0.35f + 0.9f * lum) * nodes[3 * j + 2])));
            fibre.setColor((alpha << 24) | col);
            c.drawLines(segLines, 0, upto * 4, fibre);
        }
    }

    private void sample(float x0, float y0, float x1, float y1, float x2, float y2, float x3, float y3) {
        for (int s = 0; s <= SEG; s++) {
            float u = s / (float) SEG, iu = 1 - u;
            seg[2 * s] = iu * iu * iu * x0 + 3 * iu * iu * u * x1 + 3 * iu * u * u * x2 + u * u * u * x3;
            seg[2 * s + 1] = iu * iu * iu * y0 + 3 * iu * iu * u * y1 + 3 * iu * u * u * y2 + u * u * u * y3;
        }
        for (int s = 0; s < SEG; s++) {
            segLines[4 * s] = seg[2 * s];
            segLines[4 * s + 1] = seg[2 * s + 1];
            segLines[4 * s + 2] = seg[2 * s + 2];
            segLines[4 * s + 3] = seg[2 * s + 3];
        }
    }
}
