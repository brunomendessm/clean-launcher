package com.brunomendessm.cleanlauncher;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/** Simple line icons drawn in a 24x24 box, so the app ships no image assets. */
final class LineIcon extends Drawable {
    static final int GRID = 0, PLAY = 1, SLIDERS = 2, WIFI = 3, WIFI_OFF = 4, ETHERNET = 5, PALETTE = 6, CHECK = 7, GEAR = 8, CHEVRON_LEFT = 9, CHEVRON_RIGHT = 10, MOVE = 11;

    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF r = new RectF();
    private int kind, level = 3, alpha = 255;

    LineIcon(int kind, int color) {
        this.kind = kind;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setStrokeWidth(1.8f);
        fill.setStyle(Paint.Style.FILL);
        setColor(color);
    }

    void setColor(int color) {
        stroke.setColor(color);
        fill.setColor(color);
        alpha = (color >>> 24);
        invalidateSelf();
    }

    /** Soft drop shadow (hardware-accelerated on Android 9+, ignored on older versions). */
    void setShadow(boolean on) {
        if (on) {
            stroke.setShadowLayer(1.6f, 0f, 0.6f, 0x99000000);
            fill.setShadowLayer(1.6f, 0f, 0.6f, 0x99000000);
        } else {
            stroke.clearShadowLayer();
            fill.clearShadowLayer();
        }
        invalidateSelf();
    }

    void set(int kind, int level) {
        if (this.kind == kind && this.level == level) return;
        this.kind = kind;
        this.level = level;
        invalidateSelf();
    }

    @Override
    public void draw(Canvas c) {
        Rect b = getBounds();
        float s = Math.min(b.width(), b.height()) / 24f;
        c.save();
        c.translate(b.left + (b.width() - 24 * s) / 2f, b.top + (b.height() - 24 * s) / 2f);
        c.scale(s, s);
        switch (kind) {
            case GRID:
                for (int i = 0; i < 2; i++) {
                    for (int j = 0; j < 2; j++) {
                        r.set(3.5f + i * 9.5f, 3.5f + j * 9.5f, 10.5f + i * 9.5f, 10.5f + j * 9.5f);
                        c.drawRoundRect(r, 2f, 2f, stroke);
                    }
                }
                break;
            case PLAY:
                path.reset();
                path.moveTo(7.5f, 4.5f);
                path.lineTo(19.5f, 12f);
                path.lineTo(7.5f, 19.5f);
                path.close();
                c.drawPath(path, stroke);
                break;
            case SLIDERS:
                c.drawLine(3f, 8f, 12.4f, 8f, stroke);
                c.drawLine(17.6f, 8f, 21f, 8f, stroke);
                c.drawCircle(15f, 8f, 2.6f, stroke);
                c.drawLine(3f, 16f, 6.4f, 16f, stroke);
                c.drawLine(11.6f, 16f, 21f, 16f, stroke);
                c.drawCircle(9f, 16f, 2.6f, stroke);
                break;
            case WIFI:
            case WIFI_OFF:
                for (int k = 1; k <= 3; k++) {
                    boolean on = kind == WIFI && k <= level;
                    stroke.setAlpha(on ? alpha : alpha * 3 / 10);
                    float rad = 4.6f * k;
                    r.set(12f - rad, 19f - rad, 12f + rad, 19f + rad);
                    c.drawArc(r, 225f, 90f, false, stroke);
                }
                stroke.setAlpha(alpha);
                fill.setAlpha(kind == WIFI ? alpha : alpha * 3 / 10);
                c.drawCircle(12f, 19f, 1.6f, fill);
                fill.setAlpha(alpha);
                if (kind == WIFI_OFF) c.drawLine(4f, 4f, 20f, 20f, stroke);
                break;
            case ETHERNET:
                r.set(5f, 4f, 19f, 15f);
                c.drawRoundRect(r, 2f, 2f, stroke);
                c.drawLine(9f, 15f, 9f, 18.5f, stroke);
                c.drawLine(15f, 15f, 15f, 18.5f, stroke);
                c.drawLine(6f, 20f, 18f, 20f, stroke);
                break;
            case PALETTE:
                c.drawCircle(12f, 12f, 8.5f, stroke);
                c.drawCircle(8.5f, 10f, 1.4f, fill);
                c.drawCircle(12f, 7.5f, 1.4f, fill);
                c.drawCircle(15.5f, 10f, 1.4f, fill);
                c.drawCircle(14f, 15f, 1.4f, fill);
                break;
            case GEAR:
                for (int k = 0; k < 8; k++) {
                    c.save();
                    c.rotate(45f * k, 12f, 12f);
                    r.set(10.3f, 2.2f, 13.7f, 6.2f);
                    c.drawRoundRect(r, 0.9f, 0.9f, fill);
                    c.restore();
                }
                c.drawCircle(12f, 12f, 6.4f, stroke);
                c.drawCircle(12f, 12f, 2.6f, stroke);
                break;
            case CHEVRON_LEFT:
            case CHEVRON_RIGHT:
                stroke.setStrokeWidth(2.6f);
                path.reset();
                if (kind == CHEVRON_LEFT) {
                    path.moveTo(14.5f, 6f);
                    path.lineTo(8.5f, 12f);
                    path.lineTo(14.5f, 18f);
                } else {
                    path.moveTo(9.5f, 6f);
                    path.lineTo(15.5f, 12f);
                    path.lineTo(9.5f, 18f);
                }
                c.drawPath(path, stroke);
                stroke.setStrokeWidth(1.8f);
                break;
            case MOVE:
                // Left-right double arrow.
                stroke.setStrokeWidth(2.2f);
                c.drawLine(3.5f, 12f, 20.5f, 12f, stroke);
                path.reset();
                path.moveTo(7.5f, 8f);
                path.lineTo(3.5f, 12f);
                path.lineTo(7.5f, 16f);
                path.moveTo(16.5f, 8f);
                path.lineTo(20.5f, 12f);
                path.lineTo(16.5f, 16f);
                c.drawPath(path, stroke);
                stroke.setStrokeWidth(1.8f);
                break;
            case CHECK:
                stroke.setStrokeWidth(2.4f);
                path.reset();
                path.moveTo(4.5f, 12.5f);
                path.lineTo(9.5f, 17.5f);
                path.lineTo(19.5f, 6.5f);
                c.drawPath(path, stroke);
                stroke.setStrokeWidth(1.8f);
                break;
        }
        c.restore();
    }

    @Override public void setAlpha(int a) { }
    @Override public void setColorFilter(ColorFilter cf) { }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
