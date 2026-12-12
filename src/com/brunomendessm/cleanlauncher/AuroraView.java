package com.brunomendessm.cleanlauncher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.os.Build;
import android.os.Debug;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Calendar;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Slowly drifting colour blobs over a dark base, drawn on its own hardware layer.
 *
 * Why it is cheap (on a Mi TV Stick 4K: ~9% of one core in total, app + SurfaceFlinger + composer,
 * down from 60-79% when it was a View redrawn at 30 fps):
 *  - It is a SurfaceView, so the display hardware composes it under the UI. Moving focus never
 *    redraws the background, and a new background frame never redraws the UI.
 *  - All pixel work is on the GPU: the field is evaluated into a tiny 128x72 half-float texture,
 *    then stretched to the screen with bilinear filtering and dithered in the same pass.
 *  - At least {@link #MIN_FPS} frames a second. More only when the colours change fast (high
 *    brightness): the field is probed on a coarse grid on the CPU (microseconds) and the next frame
 *    is timed so that no pixel moves more than {@link #STEP} of an 8-bit level between frames,
 *    up to {@link #MAX_FPS}.
 *
 * No banding: the field keeps sub-8-bit precision (half floats) up to the last pass, where a fixed
 * noise below one 8-bit step is added before the GPU rounds to the 8-bit buffer (real dithering),
 * plus a faint grey grain ({@link #GRAIN}) that survives the TV's own scaling. Without GLES 3 the
 * field is 8-bit and faint bands can show. Stops completely while paused.
 */
final class AuroraView extends SurfaceView implements SurfaceHolder.Callback2 {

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

    /** Field size; the GPU stretches it to the screen. */
    private static final int W = 128, H = 72;
    /** Largest change, in 8-bit levels, that any pixel may make from one shown frame to the next. */
    private static final float STEP = 0.5f;
    /** Grain strength, as the opacity of a grey noise layer over the background (0.02 = 2%). */
    private static final float GRAIN = 0.02f;
    /** Noise tile size; large enough that the grain doesn't show a repeating pattern. */
    private static final int NOISE = 256;
    private static final int MIN_FPS = 15, MAX_FPS = 30;
    private static final long MIN_GAP_MS = 1000 / MAX_FPS, MAX_GAP_MS = 1000 / MIN_FPS;
    /** Coarse probe grid (blob radii are > 60 field units, so 8-unit spacing is plenty). */
    private static final int PX = 16, PY = 9;

    private static final String TAG = "Aurora";

    private final boolean animate;
    private final long t0 = System.nanoTime();
    private final HandlerThread thread = new HandlerThread("aurora");
    private final Handler gl;

    // Set on the UI thread, read on the GL thread.
    private volatile int mode = AUTO;
    private volatile float brightness = DEFAULT_BRIGHTNESS;
    private volatile boolean running;

    // ---- GL thread only from here on.
    private EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
    private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
    private EGLConfig cfg;
    private EGLSurface surface = EGL14.EGL_NO_SURFACE;
    private boolean glFailed, es3;
    private int width, height;
    private int fieldProg, ditherProg, fbo, fieldTex, noiseTex, vbo;
    private int uBase, uCol, uBlob, uBright, uInv, uField, uNoise;
    private boolean halfFloat;

    private final float[] pal = new float[15];
    private int palMode = -1;
    private float palBright = -1f;
    private long lastPalette;
    private final float[] blob = new float[12];    // x, y, 1/r^2 per blob
    private final float[] col = new float[12];
    private final float[] base = new float[3];
    private final float[] shade = new float[PY];
    private final float[] shown = new float[PX * PY * 3];
    private final float[] probe = new float[PX * PY * 3];
    private boolean hasShown;
    private long shownAt;
    private boolean scheduled;
    private long due;

    // Optional stats: adb shell setprop log.tag.Aurora DEBUG
    private boolean stats;
    private long statsFrom, statCpuNs, statGpuNs;
    private int statFrames, statChecks, statGpuN;
    private float statMaxStep, statSumStep;

    AuroraView(Context c) {
        super(c);
        // Respect "Remove animations" in accessibility settings.
        animate = Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled();
        for (int j = 0; j < PY; j++) shade[j] = shadeAt((j + 0.5f) * H / PY);
        // Opaque 8-bit buffer: the display hardware composes it without blending.
        getHolder().setFormat(PixelFormat.RGBX_8888);
        getHolder().addCallback(this);
        thread.start();
        gl = new Handler(thread.getLooper());
    }

    // ------------------------------------------------------------------ public API (UI thread)

    static int paletteCount() {
        return PALETTES.length;
    }

    /** A solid colour that represents a palette, for preview dots. */
    static int[] previewColors(int mode) {
        int[] p = PALETTES[mode == AUTO ? KEY_PALETTES[currentKey()] : mode];
        return new int[] {0xFF000000 | p[1], 0xFF000000 | p[2], 0xFF000000 | p[3]};
    }

    void setMode(int m) {
        mode = m < 0 || m >= PALETTES.length ? AUTO : m;
        gl.post(this::redraw);
    }

    void setBrightness(float b) {
        brightness = Math.max(MIN_BRIGHTNESS, Math.min(1f, b));
        gl.post(this::redraw);
    }

    void start() {
        if (running) return;
        running = true;
        gl.post(() -> {
            stats = Log.isLoggable(TAG, Log.DEBUG);
            resetStats();
            redraw();
        });
    }

    void stop() {
        running = false;
        gl.post(() -> {
            gl.removeCallbacks(check);
            scheduled = false;
            if (stats) logStats();
        });
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        running = false;
        gl.post(() -> {
            gl.removeCallbacks(check);
            releaseGl();
            thread.quitSafely();
        });
    }

    // ------------------------------------------------------------------ surface callbacks

    @Override public void surfaceCreated(SurfaceHolder holder) {
        runAndWait(() -> createSurface(holder));
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
        runAndWait(() -> { width = w; height = h; });
    }

    /** Called before the window shows the surface: draw now so it never flashes black. */
    @Override public void surfaceRedrawNeeded(SurfaceHolder holder) {
        runAndWait(this::redraw);
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        runAndWait(this::destroySurface);
    }

    private void runAndWait(Runnable r) {
        final CountDownLatch done = new CountDownLatch(1);
        gl.post(() -> {
            try { r.run(); } finally { done.countDown(); }
        });
        try { done.await(1, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
    }

    // ------------------------------------------------------------------ scheduling (GL thread)

    private final Runnable check = this::check;

    /** Draws right away (new palette, brightness or surface) and restarts the schedule. */
    private void redraw() {
        if (surface == EGL14.EGL_NO_SURFACE) {
            if (glFailed) drawFallback();
            return;
        }
        long cpu0 = stats ? Debug.threadCpuTimeNanos() : 0;
        float t = now();
        update(t);
        probeField();
        present(0f);
        if (stats) statCpuNs += Debug.threadCpuTimeNanos() - cpu0;
        schedule(MAX_GAP_MS, true);
    }

    /**
     * Shows the next frame and times the one after: every MAX_GAP_MS (MIN_FPS), or sooner if at the
     * current speed some pixel would otherwise move more than STEP levels (the motion is smooth, so
     * the speed measured over the last frame is a close guess).
     */
    private void check() {
        scheduled = false;
        if (!running || surface == EGL14.EGL_NO_SURFACE) return;
        long cpu0 = stats ? Debug.threadCpuTimeNanos() : 0;
        statChecks++;
        update(now());
        float d = probeField();
        long since = Math.max(1, SystemClock.uptimeMillis() - shownAt);
        present(d);
        long next = d > 0 ? (long) (STEP * since / d) : MAX_GAP_MS;
        if (stats) {
            statCpuNs += Debug.threadCpuTimeNanos() - cpu0;
            if (SystemClock.uptimeMillis() - statsFrom >= 30_000) logStats();
        }
        schedule(next, false);
    }

    /**
     * Next frame ms after the previous deadline (not after now), so the time spent rendering doesn't
     * stretch the interval and the rate really is MIN_FPS. If we fell behind, go now: no catch-up burst.
     */
    private void schedule(long ms, boolean replace) {
        if (!running || !animate) return;
        if (scheduled && !replace) return;
        long now = SystemClock.uptimeMillis();
        due = Math.max(now, (replace ? now : due) + Math.max(MIN_GAP_MS, Math.min(MAX_GAP_MS, ms)));
        gl.removeCallbacks(check);
        gl.postAtTime(check, due);
        scheduled = true;
    }

    private float now() {
        return (System.nanoTime() - t0) / 1e9f;
    }

    // ------------------------------------------------------------------ the field (CPU side)

    /** Palette and blob positions for time t; the same numbers feed the probe and the shader. */
    private void update(float t) {
        long wall = System.currentTimeMillis();
        int m = mode;
        float br = brightness;
        if (m != palMode || br != palBright || wall - lastPalette > 30_000) {
            loadPalette(m);
            palMode = m;
            palBright = br;
            lastPalette = wall;
        }
        for (int i = 0; i < 4; i++) {
            float[] b = BLOBS[i];
            blob[i * 3] = (b[0] + b[2] * (float) Math.sin(t * b[3] + b[4])) * W;
            blob[i * 3 + 1] = (b[1] + b[5] * (float) Math.cos(t * b[6] + b[7])) * H;
            float r = b[8] * W * (1f + 0.08f * (float) Math.sin(t * 0.21f + i * 1.7f));
            blob[i * 3 + 2] = 1f / (r * r);
        }
        for (int c = 0; c < 3; c++) base[c] = pal[c];
        System.arraycopy(pal, 3, col, 0, 12);
    }

    /** Evaluates the field on the coarse grid; returns the largest change (8-bit levels) since the last shown frame. */
    private float probeField() {
        final float br = palBright;
        float max = 0f;
        int k = 0;
        for (int j = 0; j < PY; j++) {
            final float y = (j + 0.5f) * H / PY;
            final float sh = shade[j] * br;
            for (int i = 0; i < PX; i++) {
                final float x = (i + 0.5f) * W / PX;
                float r = base[0], g = base[1], b = base[2];
                for (int n = 0; n < 4; n++) {
                    float dx = x - blob[n * 3], dy = y - blob[n * 3 + 1];
                    float f = 1f - (dx * dx + dy * dy) * blob[n * 3 + 2];
                    if (f > 0f) {
                        f = f * f * STRENGTH;
                        r += col[n * 3] * f;
                        g += col[n * 3 + 1] * f;
                        b += col[n * 3 + 2] * f;
                    }
                }
                r = Math.min(255f, r * sh);
                g = Math.min(255f, g * sh);
                b = Math.min(255f, b * sh);
                max = Math.max(max, Math.max(Math.abs(r - shown[k]), Math.max(Math.abs(g - shown[k + 1]), Math.abs(b - shown[k + 2]))));
                probe[k++] = r;
                probe[k++] = g;
                probe[k++] = b;
            }
        }
        return max;
    }

    private static float shadeAt(float y) {
        // Darker towards the bottom, so the app row always reads well.
        float s = clamp((y / (H - 1) - 0.30f) / 0.70f);
        s = s * s * (3 - 2 * s);
        return 1f - 0.50f * s;
    }

    private void loadPalette(int m) {
        if (m != AUTO) {
            int[] p = PALETTES[m];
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

    // ------------------------------------------------------------------ GPU side

    // Pass 1: the field at 128x72, same maths as probeField(), stored with sub-8-bit precision.
    private static final String VS =
            "attribute vec2 p;\nvoid main(){ gl_Position = vec4(p, 0.0, 1.0); }\n";
    private static final String FIELD_FS =
            "precision highp float;\n"
            + "uniform vec3 uBase; uniform vec3 uCol[4]; uniform vec3 uBlob[4]; uniform float uBright;\n"
            + "void main(){\n"
            + "  vec2 p = vec2(gl_FragCoord.x - 0.5, " + H + ".0 - gl_FragCoord.y - 0.5);\n"
            + "  vec3 c = uBase;\n"
            + "  for (int i = 0; i < 4; i++) {\n"
            + "    vec2 d = p - uBlob[i].xy;\n"
            + "    float f = max(0.0, 1.0 - dot(d, d) * uBlob[i].z);\n"
            + "    c += uCol[i] * (f * f * " + STRENGTH + ");\n"
            + "  }\n"
            + "  float s = clamp((p.y / " + (H - 1) + ".0 - 0.30) / 0.70, 0.0, 1.0);\n"
            + "  s = s * s * (3.0 - 2.0 * s);\n"
            + "  c = min(vec3(255.0), c * (1.0 - 0.5 * s) * uBright);\n"
            + "  gl_FragColor = vec4(c / 255.0, 1.0);\n"
            + "}\n";
    // Pass 2: bilinear stretch, then
    //  - grain: grey noise, as strong as a noise layer at GRAIN opacity but zero-mean (blacks stay
    //    black). It survives the TV's own scaling/format conversion, which can smooth away a
    //    one-step dither and bring faint bands back;
    //  - dither: per-channel noise in [-0.5, 0.5) of one 8-bit step; the GPU's round-to-nearest into
    //    the 8-bit buffer then gives floor(v + u), u uniform in [0,1): unbiased dithering.
    private static final String DITHER_FS =
            "precision highp float;\n"
            + "uniform sampler2D uField; uniform sampler2D uNoise; uniform vec2 uInv;\n"
            + "void main(){\n"
            + "  vec3 c = texture2D(uField, gl_FragCoord.xy * uInv).rgb;\n"
            + "  vec4 n = texture2D(uNoise, gl_FragCoord.xy * (1.0 / " + NOISE + ".0));\n"
            + "  float grain = (n.a - 0.5) * " + GRAIN + ";\n"
            + "  gl_FragColor = vec4(c + grain + (n.rgb - 0.5) * (1.0 / 255.0), 1.0);\n"
            + "}\n";

    private void createSurface(SurfaceHolder holder) {
        if (glFailed) return;
        try {
            if (ctx == EGL14.EGL_NO_CONTEXT) initGl();
            surface = EGL14.eglCreateWindowSurface(dpy, cfg, holder.getSurface(), new int[] {EGL14.EGL_NONE}, 0);
            if (surface == EGL14.EGL_NO_SURFACE) throw new RuntimeException("eglCreateWindowSurface " + EGL14.eglGetError());
            if (!EGL14.eglMakeCurrent(dpy, surface, surface, ctx)) throw new RuntimeException("eglMakeCurrent " + EGL14.eglGetError());
            if (ditherProg == 0) initResources();
        } catch (Throwable t) {
            Log.w(TAG, "GL unavailable, plain background", t);
            glFailed = true;
            releaseGl();
        }
    }

    private void destroySurface() {
        gl.removeCallbacks(check);
        scheduled = false;
        if (surface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            EGL14.eglDestroySurface(dpy, surface);
            surface = EGL14.EGL_NO_SURFACE;
        }
        hasShown = false;
    }

    private void initGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        if (!EGL14.eglInitialize(dpy, v, 0, v, 1)) throw new RuntimeException("eglInitialize");
        for (int version : new int[] {3, 2}) {
            int bit = version == 3 ? 0x40 /* EGL_OPENGL_ES3_BIT_KHR */ : EGL14.EGL_OPENGL_ES2_BIT;
            int[] attrs = {
                    EGL14.EGL_RENDERABLE_TYPE, bit, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 0, EGL14.EGL_DEPTH_SIZE, 0, EGL14.EGL_STENCIL_SIZE, 0,
                    EGL14.EGL_NONE};
            EGLConfig[] configs = new EGLConfig[16];
            int[] n = new int[1];
            if (!EGL14.eglChooseConfig(dpy, attrs, 0, configs, 0, configs.length, n, 0) || n[0] == 0) continue;
            cfg = null;
            for (int i = 0; i < n[0] && cfg == null; i++) {
                // Exactly RGB888, no alpha, to match the RGBX surface.
                if (attr(configs[i], EGL14.EGL_RED_SIZE) == 8 && attr(configs[i], EGL14.EGL_ALPHA_SIZE) == 0) cfg = configs[i];
            }
            if (cfg == null) cfg = configs[0];
            ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT,
                    new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, version, EGL14.EGL_NONE}, 0);
            if (ctx != EGL14.EGL_NO_CONTEXT) {
                es3 = version == 3;
                return;
            }
        }
        throw new RuntimeException("no EGL context");
    }

    private int attr(EGLConfig c, int a) {
        int[] v = new int[1];
        EGL14.eglGetConfigAttrib(dpy, c, a, v, 0);
        return v[0];
    }

    private void initResources() {
        fieldProg = program(VS, FIELD_FS);
        ditherProg = program(VS, DITHER_FS);
        uBase = GLES20.glGetUniformLocation(fieldProg, "uBase");
        uCol = GLES20.glGetUniformLocation(fieldProg, "uCol");
        uBlob = GLES20.glGetUniformLocation(fieldProg, "uBlob");
        uBright = GLES20.glGetUniformLocation(fieldProg, "uBright");
        uField = GLES20.glGetUniformLocation(ditherProg, "uField");
        uNoise = GLES20.glGetUniformLocation(ditherProg, "uNoise");
        uInv = GLES20.glGetUniformLocation(ditherProg, "uInv");

        // One triangle that covers the whole viewport.
        FloatBuffer tri = ByteBuffer.allocateDirect(6 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        tri.put(new float[] {-1f, -1f, 3f, -1f, -1f, 3f}).position(0);
        int[] ids = new int[1];
        GLES20.glGenBuffers(1, ids, 0);
        vbo = ids[0];
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 6 * 4, tri, GLES20.GL_STATIC_DRAW);

        noiseTex = texture(GLES20.GL_NEAREST, GLES20.GL_REPEAT);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, NOISE, NOISE, 0, GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE, ditherNoise());

        fieldTex = texture(GLES20.GL_LINEAR, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glGenFramebuffers(1, ids, 0);
        fbo = ids[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        halfFloat = false;
        if (es3) {
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, W, H, 0, GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT, null);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fieldTex, 0);
            halfFloat = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE;
        }
        if (!halfFloat) {
            // Fallback: 8-bit field. Still dithered, but faint bands can show in very dark gradients.
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, W, H, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fieldTex, 0);
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glDisable(GLES20.GL_DITHER);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);

        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "GL " + GLES20.glGetString(GLES20.GL_RENDERER) + " es3=" + es3 + " halfFloat=" + halfFloat);
        }
    }

    private static int texture(int filter, int wrap) {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, wrap);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, wrap);
        return t[0];
    }

    /**
     * RGB: full-range white noise per channel (the shader scales it to one 8-bit step).
     * A: grain, triangular distribution (sum of two uniforms), which looks like film grain.
     */
    private static ByteBuffer ditherNoise() {
        int n = NOISE;
        ByteBuffer px = ByteBuffer.allocateDirect(n * n * 4);
        Random rnd = new Random(7);
        for (int i = 0; i < n * n; i++) {
            px.put((byte) rnd.nextInt(256)).put((byte) rnd.nextInt(256)).put((byte) rnd.nextInt(256))
                    .put((byte) ((rnd.nextInt(256) + rnd.nextInt(256)) >> 1));
        }
        px.position(0);
        return px;
    }

    private static int program(String vs, String fs) {
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs));
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs));
        GLES20.glBindAttribLocation(p, 0, "p");
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("link: " + GLES20.glGetProgramInfoLog(p));
        return p;
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("compile: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    /** Renders the current field and shows it; step = how far it moved since the last one (stats). */
    private void present(float step) {
        if (width == 0 || height == 0) return;
        // Stats only: wall time from first command to glFinish = upper bound of the GPU time.
        // (GL_EXT_disjoint_timer_query is not used: on this Mali driver it makes the GPU fault.)
        long gpu0 = stats ? System.nanoTime() : 0;

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo);
        GLES20.glEnableVertexAttribArray(0);
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, 0);

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glViewport(0, 0, W, H);
        GLES20.glUseProgram(fieldProg);
        GLES20.glUniform3fv(uBase, 1, base, 0);
        GLES20.glUniform3fv(uCol, 4, col, 0);
        GLES20.glUniform3fv(uBlob, 4, blob, 0);
        GLES20.glUniform1f(uBright, palBright);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3);

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, width, height);
        GLES20.glUseProgram(ditherProg);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fieldTex);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, noiseTex);
        GLES20.glUniform1i(uField, 0);
        GLES20.glUniform1i(uNoise, 1);
        GLES20.glUniform2f(uInv, 1f / width, 1f / height);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3);

        if (stats) {
            GLES20.glFinish();
            statGpuNs += System.nanoTime() - gpu0;
            statGpuN++;
        }
        EGL14.eglSwapBuffers(dpy, surface);

        System.arraycopy(probe, 0, shown, 0, shown.length);
        shownAt = SystemClock.uptimeMillis();
        hasShown = true;
        if (stats) {
            statFrames++;
            statSumStep += step;
            statMaxStep = Math.max(statMaxStep, step);
        }
    }

    /** No GL: at least a plain background in the palette's base colour. */
    private void drawFallback() {
        SurfaceHolder h = getHolder();
        Canvas c = null;
        try {
            c = h.lockCanvas();
            if (c == null) return;
            loadPalette(mode);
            float b = brightness;
            c.drawRGB((int) (pal[0] * b), (int) (pal[1] * b), (int) (pal[2] * b));
        } catch (Throwable ignored) {
        } finally {
            if (c != null) h.unlockCanvasAndPost(c);
        }
    }

    private void releaseGl() {
        destroySurface();
        if (ctx != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglDestroyContext(dpy, ctx);
            ctx = EGL14.EGL_NO_CONTEXT;
        }
        if (dpy != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglTerminate(dpy);
            dpy = EGL14.EGL_NO_DISPLAY;
        }
        fieldProg = ditherProg = 0;
    }

    // ------------------------------------------------------------------ stats

    private void resetStats() {
        statsFrom = SystemClock.uptimeMillis();
        statCpuNs = statGpuNs = 0;
        statFrames = statChecks = statGpuN = 0;
        statMaxStep = statSumStep = 0f;
    }

    private void logStats() {
        float secs = Math.max(0.001f, (SystemClock.uptimeMillis() - statsFrom) / 1000f);
        Log.d(TAG, String.format(java.util.Locale.ROOT,
                "%.0fs: %.2f frames/s, %.2f checks/s, step avg %.2f max %.2f lv, thread cpu %.3f%%, %.3f ms/frame, gpu<=%.2f ms/frame",
                secs, statFrames / secs, statChecks / secs,
                statFrames > 0 ? statSumStep / statFrames : 0f, statMaxStep,
                statCpuNs / 1e7f / secs, statFrames > 0 ? statCpuNs / 1e6f / statFrames : 0f,
                statGpuN > 0 ? statGpuNs / 1e6f / statGpuN : 0f));
        resetStats();
    }
}
