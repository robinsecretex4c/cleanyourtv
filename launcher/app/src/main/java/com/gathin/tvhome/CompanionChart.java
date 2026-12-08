package com.gathin.tvhome;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;

import java.util.Locale;

/** A small bar or line chart drawn natively for the Compagnon card (show_panel "barres" / "courbe"). */
final class CompanionChart extends View {
    private final String[] labels;
    private final double[] values;
    private final boolean line;
    private final String unit;
    private final float density;
    private final Paint axis = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint value = new Paint(Paint.ANTI_ALIAS_FLAG);

    CompanionChart(Context c, String[] labels, double[] values, boolean line, String unit, Typeface tf) {
        super(c);
        this.labels = labels;
        this.values = values;
        this.line = line;
        this.unit = unit == null ? "" : unit;
        density = c.getResources().getDisplayMetrics().density;
        axis.setColor(0x40FFFFFF);
        axis.setStrokeWidth(Math.max(1, density));
        stroke.setColor(0xFFFF5C9E);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(2.5f * density);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        dot.setColor(0xFFFFFFFF);
        label.setColor(0xB3FFFFFF);
        label.setTextSize(12 * density);
        label.setTextAlign(Paint.Align.CENTER);
        label.setTypeface(tf);
        value.setColor(0xFFFFFFFF);
        value.setTextSize(13 * density);
        value.setTextAlign(Paint.Align.CENTER);
        value.setTypeface(tf);
    }

    private String fmt(double v) {
        return format(v, unit);
    }

    static String format(double v, String unit) {
        if (unit == null) unit = "";
        String s = Math.abs(v - Math.rint(v)) < 1e-9 ? String.format(Locale.FRANCE, "%d", (long) Math.rint(v))
                : String.format(Locale.FRANCE, Math.abs(v) < 10 ? "%.2f" : "%.1f", v);
        return unit.isEmpty() ? s : s + (unit.length() <= 2 && !unit.startsWith("°") ? " " : "") + unit;
    }

    @Override
    protected void onDraw(Canvas c) {
        int n = values.length;
        if (n == 0) return;
        float w = getWidth(), h = getHeight();
        float top = 22 * density, bottom = h - 22 * density, left = 6 * density, right = w - 6 * density;
        double min = 0, max = 0;
        for (double v : values) { min = Math.min(min, v); max = Math.max(max, v); }
        if (line) {   // a line uses its own range, so small changes show
            min = values[0];
            max = values[0];
            for (double v : values) { min = Math.min(min, v); max = Math.max(max, v); }
            double pad = (max - min) * 0.15 + 1e-6;
            min -= pad;
            max += pad;
        }
        if (max - min < 1e-9) max = min + 1;
        float slot = (right - left) / n;
        float zeroY = (float) (bottom - (0 - min) / (max - min) * (bottom - top));
        if (zeroY > bottom || zeroY < top) zeroY = bottom;
        c.drawLine(left, zeroY, right, zeroY, axis);
        boolean every = n <= 7;
        if (line) {
            Path p = new Path(), area = new Path();
            for (int i = 0; i < n; i++) {
                float x = left + slot * (i + 0.5f);
                float y = (float) (bottom - (values[i] - min) / (max - min) * (bottom - top));
                if (i == 0) { p.moveTo(x, y); area.moveTo(x, bottom); }
                p.lineTo(x, y);
                area.lineTo(x, y);
                if (i == n - 1) area.lineTo(x, bottom);
            }
            area.close();
            fill.setShader(new LinearGradient(0, top, 0, bottom, 0x66FF5C9E, 0x00FF5C9E, Shader.TileMode.CLAMP));
            c.drawPath(area, fill);
            c.drawPath(p, stroke);
            for (int i = 0; i < n; i++) {
                float x = left + slot * (i + 0.5f);
                float y = (float) (bottom - (values[i] - min) / (max - min) * (bottom - top));
                c.drawCircle(x, y, 3.5f * density, dot);
                if (every || i == 0 || i == n - 1 || i % 2 == 0) c.drawText(fmt(values[i]), x, y - 8 * density, value);
            }
        } else {
            float bw = Math.min(slot * 0.62f, 46 * density);
            for (int i = 0; i < n; i++) {
                float x = left + slot * (i + 0.5f);
                float y = (float) (bottom - (values[i] - min) / (max - min) * (bottom - top));
                float y0 = Math.min(y, zeroY), y1 = Math.max(y, zeroY);
                fill.setShader(new LinearGradient(0, y0, 0, y1, 0xFFFF5C9E, 0x80A0C8FF, Shader.TileMode.CLAMP));
                c.drawRoundRect(x - bw / 2, y0, x + bw / 2, Math.max(y1, y0 + 2), 4 * density, 4 * density, fill);
                c.drawText(fmt(values[i]), x, y0 - 6 * density, value);
            }
        }
        for (int i = 0; i < n; i++) {
            if (!every && i % 2 == 1) continue;
            String s = labels[i];
            if (s.length() > 9) s = s.substring(0, 8) + "…";
            c.drawText(s, left + slot * (i + 0.5f), h - 6 * density, label);
        }
    }
}
