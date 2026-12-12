package com.brunomendessm.cleanlauncher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorSpace;
import android.graphics.ComposeShader;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Build;
import android.util.Half;
import android.view.Choreographer;
import android.view.View;

import java.nio.ShortBuffer;
import java.util.Calendar;
import java.util.Random;

/**
 * Slowly drifting colour blobs over a dark base.
 *
 * Cheap on weak TV hardware: the gradient is computed into a tiny 128x72 bitmap at ~30 fps
 * and stretched to the screen with bilinear filtering on the GPU.
 *
 * No banding (Android 10+): the bitmap is half-float (RGBA_F16), so the stretch keeps sub-8-bit
 * precision, and in the same GPU pass a tiny noise (below one 8-bit step) is added before the
 * result is rounded to the 8-bit screen. That is real dithering. Older versions use plain 8-bit.
 * Stops completely while paused.
 */
final class AuroraView extends View implements Choreographer.FrameCallback {

    /** Palette 0 follows the time of day; the rest are fixed. Names live in R.array.palette_names. */
    static final int AUTO = 0;

    // Each palette: base colour, then four blob colours.
    private static final int[][] PALETTES = {
            null, // AUTO
            {0x0A0814, 0x3B2A9E, 0x6A1F8C, 0x153A8A, 0x8A1F5A}, // Aurora (violet night)
            {0x050E15, 0x0E6870, 0x1F4BA0, 0x23709A, 0x3A3494}, // Ocean
            {0x140912, 0xC23A55, 0xD0652E, 0x8A35B8, 0x2F43A8}, // Sunset
            {0x07120C, 0x1F7A4D, 0x2E8F7A, 0x5C8A2A, 0x1C4F7A}, // Forest
            {0x140A10, 0xB8407A, 0xD0708F, 0x7A3FA8, 0xC25A4A}, // Rose
            {0x0C0C0E, 0x3A3A44, 0x55555F, 0x2A2A33, 0x46464F}, // Graphite
            {0x120B12, 0xC2553A, 0xD38A3E, 0x6B3FA8, 0x2E4FA0}, // Dawn
    };

    // Time-of-day keyframes for AUTO: hour -> palette index.
    private static final float[] KEY_HOURS = {3f, 7f, 13f, 18.5f, 22f, 27f};
    private static final int[] KEY_PALETTES = {1, 7, 2, 3, 1, 1};

    // Blob motion: centre x/y, x amplitude/speed/phase, y amplitude/speed/phase, radius (in widths).
    private static final float[][] BLOBS = {
            {0.22f, 0.20f, 0.28f, 0.16f, 0.0f, 0.20f, 0.13f, 1.0f, 0.60f},
            {0.82f, 0.30f, 0.26f, 0.12f, 2.0f, 0.24f, 0.17f, 0.3f, 0.52f},
            {0.55f, 0.88f, 0.34f, 0.14f, 4.0f, 0.18f, 0.11f, 2.2f, 0.66f},
            {0.08f, 0.78f, 0.24f, 0.19f, 1.3f, 0.26f, 0.15f, 3.7f, 0.48f},
    };
    private static final float STRENGTH = 0.40f;
    /** Default overall brightness of the background (1 = full colour). Users change it in the picker. */
    static final float DEFAULT_BRIGHTNESS = 0.25f;
    static final float MIN_BRIGHTNESS = 0.05f;

    private static final int W = 128, H = 72;
    private static final long FRAME_NS = 33_000_000L;

    private Bitmap frame;
    private int[] pixels;          // 8-bit path
    private ShortBuffer halves;    // half-float path
    private BitmapShader frameShader;
    private Bitmap noise;
    private final Paint dithered = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Matrix stretch = new Matrix();
    private final boolean highPrecision;
    private final float[] shade = new float[H];
    private final float[] pal = new float[15];
    private final float[] bx = new float[4], by = new float[4], inv = new float[4];
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect src = new Rect(0, 0, W, H);
    private final RectF dst = new RectF();
    private final long t0 = System.nanoTime();
    private final boolean animate;

    private int mode = AUTO;
    private float brightness = DEFAULT_BRIGHTNESS;
    private long lastFrame, lastPalette;
    private boolean running;

    AuroraView(Context c) {
        super(c);
        // Darker towards the bottom, so the app row always reads well.
        for (int y = 0; y < H; y++) {
            float v = (float) y / (H - 1);
            float s = clamp((v - 0.30f) / 0.70f);
            s = s * s * (3 - 2 * s);
            shade[y] = 1f - 0.50f * s;
        }
        // Respect "Remove animations" in accessibility settings.
        animate = Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled();

        boolean hp = false;
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ColorSpace cs = ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB);
                frame = Bitmap.createBitmap(W, H, Bitmap.Config.RGBA_F16, false, cs);
                halves = ShortBuffer.allocate(W * H * 4);
                noise = ditherNoise();
                frameShader = new BitmapShader(frame, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                hp = true;
            } catch (Throwable t) {
                hp = false;
            }
        }
        highPrecision = hp;
        if (!hp) {
            frame = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
            pixels = new int[W * H];
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (!highPrecision || w == 0 || h == 0) return;
        // Stretch the tiny frame over the view; the noise stays 1:1 with screen pixels.
        stretch.setScale((float) w / W, (float) h / H);
        frameShader.setLocalMatrix(stretch);
        BitmapShader noiseShader = new BitmapShader(noise, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
        Shader oneStep = new LinearGradient(0, 0, 1, 0, 0xFF010101, 0xFF010101, Shader.TileMode.CLAMP);
        Shader subStepNoise = new ComposeShader(noiseShader, oneStep, PorterDuff.Mode.MULTIPLY);
        dithered.setShader(new ComposeShader(frameShader, subStepNoise, PorterDuff.Mode.ADD));
    }

    /**
     * Full-range 8-bit noise. Shaders can't hold sub-8-bit values in a texture, so the noise is scaled
     * down by 1/255 inside the GPU shader (multiplied by a constant 0x010101 colour), giving each channel
     * a uniform offset in [0, 1) of one 8-bit step. The frame is stored half a step lower, so on average
     * nothing changes, but rounding to the 8-bit screen now dithers.
     */
    private static Bitmap ditherNoise() {
        int n = 64;
        int[] px = new int[n * n];
        Random rnd = new Random(7);
        for (int i = 0; i < px.length; i++) {
            px[i] = 0xFF000000 | (rnd.nextInt(256) << 16) | (rnd.nextInt(256) << 8) | rnd.nextInt(256);
        }
        return Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888);
    }

    static int paletteCount() {
        return PALETTES.length;
    }

    /** A solid colour that represents a palette, for preview dots. */
    static int[] previewColors(int mode) {
        int[] p = PALETTES[mode == AUTO ? KEY_PALETTES[currentKey()] : mode];
        return new int[] {0xFF000000 | p[1], 0xFF000000 | p[2], 0xFF000000 | p[3]};
    }

    void setMode(int mode) {
        this.mode = mode < 0 || mode >= PALETTES.length ? AUTO : mode;
        lastPalette = 0;
        render();
        invalidate();
    }

    void setBrightness(float b) {
        brightness = Math.max(MIN_BRIGHTNESS, Math.min(1f, b));
        render();
        invalidate();
    }

    void start() {
        if (running) return;
        running = true;
        lastPalette = 0;
        render();
        invalidate();
        if (animate) Choreographer.getInstance().postFrameCallback(this);
    }

    void stop() {
        running = false;
        Choreographer.getInstance().removeFrameCallback(this);
    }

    @Override
    public void doFrame(long now) {
        if (!running) return;
        if (now - lastFrame >= FRAME_NS) {
            lastFrame = now;
            render();
            invalidate();
        }
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        dst.set(0, 0, getWidth(), getHeight());
        if (highPrecision && dithered.getShader() != null) canvas.drawRect(dst, dithered);
        else canvas.drawBitmap(frame, src, dst, paint);
    }

    private void render() {
        long wall = System.currentTimeMillis();
        if (lastPalette == 0 || wall - lastPalette > 30_000) {
            loadPalette();
            lastPalette = wall;
        }
        float t = (System.nanoTime() - t0) / 1e9f;
        for (int i = 0; i < 4; i++) {
            float[] b = BLOBS[i];
            bx[i] = (b[0] + b[2] * (float) Math.sin(t * b[3] + b[4])) * W;
            by[i] = (b[1] + b[5] * (float) Math.cos(t * b[6] + b[7])) * H;
            float r = b[8] * W * (1f + 0.08f * (float) Math.sin(t * 0.21f + i * 1.7f));
            inv[i] = 1f / (r * r);
        }
        final float r0 = pal[0], g0 = pal[1], b0 = pal[2];
        final boolean hp = highPrecision;
        final float bias = 0.5f;   // half an 8-bit step, compensates the dither noise
        final short one = hp ? Half.toHalf(1f) : 0;
        if (hp) halves.clear();
        int k = 0;
        for (int y = 0; y < H; y++) {
            final float sh = shade[y] * brightness;
            for (int x = 0; x < W; x++) {
                float r = r0, g = g0, b = b0;
                for (int i = 0; i < 4; i++) {
                    float dx = x - bx[i], dy = y - by[i];
                    float d = (dx * dx + dy * dy) * inv[i];
                    if (d < 1f) {
                        float f = 1f - d;
                        f = f * f * STRENGTH;
                        int o = 3 + i * 3;
                        r += pal[o] * f;
                        g += pal[o + 1] * f;
                        b += pal[o + 2] * f;
                    }
                }
                if (hp) {
                    halves.put(Half.toHalf((Math.min(255f, r * sh) - bias) / 255f));
                    halves.put(Half.toHalf((Math.min(255f, g * sh) - bias) / 255f));
                    halves.put(Half.toHalf((Math.min(255f, b * sh) - bias) / 255f));
                    halves.put(one);
                } else {
                    int ir = (int) Math.min(255f, r * sh);
                    int ig = (int) Math.min(255f, g * sh);
                    int ib = (int) Math.min(255f, b * sh);
                    pixels[k++] = 0xFF000000 | (ir << 16) | (ig << 8) | ib;
                }
            }
        }
        if (hp) {
            halves.rewind();
            frame.copyPixelsFromBuffer(halves);
        } else {
            frame.setPixels(pixels, 0, W, 0, 0, W, H);
        }
    }

    private void loadPalette() {
        if (mode != AUTO) {
            int[] p = PALETTES[mode];
            for (int i = 0; i < 5; i++) put(i, p[i], p[i], 0f);
            return;
        }
        int key = currentKey();
        float h = hourNow();
        if (h < KEY_HOURS[0]) h += 24f;
        float span = KEY_HOURS[key + 1] - KEY_HOURS[key];
        float f = clamp((h - KEY_HOURS[key]) / span);
        f = f * f * (3 - 2 * f);
        int[] a = PALETTES[KEY_PALETTES[key]], b = PALETTES[KEY_PALETTES[key + 1]];
        for (int i = 0; i < 5; i++) put(i, a[i], b[i], f);
    }

    private void put(int slot, int a, int b, float f) {
        for (int c = 0; c < 3; c++) {
            int shift = 16 - c * 8;
            float va = (a >> shift) & 0xFF, vb = (b >> shift) & 0xFF;
            pal[slot * 3 + c] = va + (vb - va) * f;
        }
    }

    private static float hourNow() {
        Calendar c = Calendar.getInstance();
        return c.get(Calendar.HOUR_OF_DAY) + c.get(Calendar.MINUTE) / 60f;
    }

    private static int currentKey() {
        float h = hourNow();
        if (h < KEY_HOURS[0]) h += 24f;
        for (int i = 0; i < KEY_HOURS.length - 1; i++) {
            if (h >= KEY_HOURS[i] && h < KEY_HOURS[i + 1]) return i;
        }
        return KEY_HOURS.length - 2;
    }

    private static float clamp(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }
}
