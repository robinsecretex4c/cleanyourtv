package com.gathin.tvhome;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;

/**
 * The Compagnon's glass card, and how it unfolds over the home screen while talking.
 *
 * The layer is full screen from the start and the card is the rounded rectangle cut out of it (its outline):
 * unfolding only moves that rectangle, the glass drawn in it and the constellation's frame (ConstellationView
 * .setFrame), so nothing is laid out and no GL surface is made again on the way. The apps, the time and the
 * top bar fade out on a hardware layer; the video stays behind, around the card.
 */
final class CardFrame {
    interface SlotRect { boolean get(Rect r); }

    private static final long OPEN_MS = 360, CLOSE_MS = 380;
    /** Quick start, long soft landing, no bounce. */
    private static final PathInterpolator CURVE = new PathInterpolator(0.2f, 0f, 0f, 1f);

    SlotRect slotRect;
    private final FrameLayout layer;
    private final FrameLayout inner;
    private final ConstellationView constellation;
    private final View apps;
    private final Drawable glass;
    private final float radius;
    private final int margin;
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect folded = new Rect(), unfolded = new Rect(), tmp = new Rect();
    private final RectF cur = new RectF();
    private float f;
    private boolean open, focused;
    private ValueAnimator anim;

    CardFrame(Context c, FrameLayout layer, FrameLayout inner, ConstellationView constellation, View apps,
              Drawable glass, float radius, int margin) {
        this.layer = layer;
        this.inner = inner;
        this.constellation = constellation;
        this.apps = apps;
        this.glass = glass;
        this.radius = radius;
        this.margin = margin;
        float d = c.getResources().getDisplayMetrics().density;
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(Math.max(2, Math.round(2 * d)));
        rim.setColor(0xB3FFFFFF);
        layer.setBackground(new Drawable() {
            @Override public void draw(Canvas canvas) {
                if (cur.isEmpty()) return;
                glass.setBounds(Math.round(cur.left), Math.round(cur.top), Math.round(cur.right), Math.round(cur.bottom));
                glass.draw(canvas);
                if (focused) {
                    float h = rim.getStrokeWidth() / 2;
                    canvas.drawRoundRect(cur.left + h, cur.top + h, cur.right - h, cur.bottom - h, radius - h, radius - h, rim);
                }
            }
            @Override public void setAlpha(int a) { }
            @Override public void setColorFilter(ColorFilter cf) { }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        });
        layer.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                if (cur.isEmpty()) o.setEmpty();
                else o.setRoundRect(Math.round(cur.left), Math.round(cur.top), Math.round(cur.right), Math.round(cur.bottom), radius);
            }
        });
        layer.setClipToOutline(true);
        elevation = 10 * d;
        layer.setElevation(elevation);
    }

    private final float elevation;

    boolean isOpen() {
        return open;
    }

    void setFocused(boolean on) {
        if (on == focused) return;
        focused = on;
        layer.invalidate();
    }

    /** The slot or the screen changed size: both rectangles again. */
    void place() {
        View parent = (View) layer.getParent();
        if (parent == null || slotRect == null || !slotRect.get(tmp)) return;
        folded.set(tmp);
        unfolded.set(margin, margin, parent.getWidth() - margin, parent.getHeight() - margin);
        layer.post(() -> {
            innerTo(open ? unfolded : folded);
            apply();
        });
    }

    void open() {
        if (open) return;
        open = true;
        innerTo(unfolded);   // the talk button and the panels take the big card at once: the outline hides it
        if (apps instanceof ViewGroup) ((ViewGroup) apps).setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        apps.animate().cancel();
        apps.animate().alpha(0f).setStartDelay(0).setDuration(150).withLayer().start();
        animateTo(1f, OPEN_MS);
    }

    void close() {
        if (!open) return;
        open = false;
        if (apps instanceof ViewGroup) ((ViewGroup) apps).setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        apps.animate().cancel();
        apps.animate().alpha(1f).setStartDelay(140).setDuration(260).withLayer().start();
        animateTo(0f, CLOSE_MS);
    }

    private void animateTo(float target, long ms) {
        if (anim != null) anim.cancel();
        long d = Math.max(120, Math.round(ms * Math.abs(target - f)));
        anim = ValueAnimator.ofFloat(f, target);
        anim.setDuration(d);
        anim.setInterpolator(CURVE);
        anim.addUpdateListener(a -> {
            f = (float) a.getAnimatedValue();
            apply();
        });
        anim.addListener(new AnimatorListenerAdapter() {
            boolean cancelled;
            @Override public void onAnimationCancel(Animator a) { cancelled = true; }
            @Override public void onAnimationEnd(Animator a) {
                if (cancelled) return;
                if (!open) innerTo(folded);
                layer.setElevation(elevation);
            }
        });
        layer.setElevation(0);   // a shadow redrawn for a new outline on every frame is the costly part: none on the way
        anim.start();
    }

    private void apply() {
        cur.set(lerp(folded.left, unfolded.left), lerp(folded.top, unfolded.top),
                lerp(folded.right, unfolded.right), lerp(folded.bottom, unfolded.bottom));
        layer.invalidateOutline();
        layer.invalidate();
        constellation.setFrame(cur.left, cur.top, cur.right, cur.bottom, 0);
    }

    private float lerp(int a, int b) {
        return a + (b - a) * f;
    }

    private void innerTo(Rect r) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) inner.getLayoutParams();
        if (lp.leftMargin == r.left && lp.topMargin == r.top && lp.width == r.width() && lp.height == r.height()) return;
        lp.leftMargin = r.left;
        lp.topMargin = r.top;
        lp.width = r.width();
        lp.height = r.height();
        inner.setLayoutParams(lp);
    }
}
