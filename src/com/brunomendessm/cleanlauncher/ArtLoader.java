package com.brunomendessm.cleanlauncher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.widget.ImageView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Loads "continue watching" artwork off the main thread: https (the only reason the launcher uses the
 * internet) or content:// URIs. Images are centre-cropped to card size, kept in a small memory cache
 * and saved to the app's cache folder so they aren't downloaded again. No cookies, no tracking.
 */
final class ArtLoader {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MEMORY_ITEMS = 40;
    private static final long MAX_AGE_MS = 14L * 24 * 3600 * 1000;

    private final Context context;
    private final File dir;
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Bitmap> memory = new LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) { return size() > MEMORY_ITEMS; }
    };

    ArtLoader(Context c) {
        context = c.getApplicationContext();
        dir = new File(context.getCacheDir(), "art");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        pool.execute(this::prune);
    }

    /** Shows the image in target when ready (fading in); ignored if target was reused for another image. */
    void load(final String uri, final int w, final int h, final ImageView target) {
        if (uri == null) return;
        final String key = uri + "@" + w + "x" + h;
        target.setTag(key);
        Bitmap cached;
        synchronized (memory) { cached = memory.get(key); }
        if (cached != null) {
            target.setImageBitmap(cached);
            return;
        }
        pool.execute(() -> {
            Bitmap b = null;
            try {
                byte[] data = bytes(uri);
                if (data != null) b = decodeCropped(data, w, h);
            } catch (Throwable ignored) { }
            final Bitmap result = b;
            if (result == null) return;
            synchronized (memory) { memory.put(key, result); }
            main.post(() -> {
                if (!key.equals(target.getTag())) return;
                target.setImageBitmap(result);
                target.setAlpha(0f);
                target.animate().alpha(1f).setDuration(220).start();
            });
        });
    }

    private byte[] bytes(String uri) throws IOException {
        if (uri.startsWith("https://") || uri.startsWith("http://")) {
            File f = new File(dir, Integer.toHexString(uri.hashCode()) + "_" + uri.length());
            if (f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.setLastModified(System.currentTimeMillis());
                return readAll(new FileInputStream(f));
            }
            HttpURLConnection c = (HttpURLConnection) new URL(uri).openConnection();
            try {
                c.setConnectTimeout(8000);
                c.setReadTimeout(12000);
                c.setInstanceFollowRedirects(true);
                c.setUseCaches(false);
                c.setRequestProperty("User-Agent", "CleanLauncher");
                if (c.getResponseCode() != 200) return null;
                byte[] data = readAll(c.getInputStream());
                if (data != null) {
                    try (FileOutputStream out = new FileOutputStream(f)) { out.write(data); } catch (IOException ignored) { }
                }
                return data;
            } finally {
                c.disconnect();
            }
        }
        return readAll(context.getContentResolver().openInputStream(Uri.parse(uri)));
    }

    private static byte[] readAll(InputStream in) throws IOException {
        if (in == null) return null;
        try (InputStream is = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = is.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > MAX_BYTES) return null;
            }
            return out.toByteArray();
        }
    }

    /** Decodes at a reduced size, then centre-crops exactly to w x h. */
    private static Bitmap decodeCropped(byte[] data, int w, int h) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        int sample = 1;
        while (o.outWidth / (sample * 2) >= w && o.outHeight / (sample * 2) >= h) sample *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        Bitmap src = BitmapFactory.decodeByteArray(data, 0, data.length, o);
        if (src == null) return null;
        float s = Math.max((float) w / src.getWidth(), (float) h / src.getHeight());
        int cw = Math.round(w / s), ch = Math.round(h / s);
        int cx = (src.getWidth() - cw) / 2, cy = (src.getHeight() - ch) / 2;
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        new Canvas(out).drawBitmap(src, new Rect(cx, cy, cx + cw, cy + ch), new Rect(0, 0, w, h),
                new Paint(Paint.FILTER_BITMAP_FLAG));
        src.recycle();
        return out;
    }

    /** Drops cached files not used for two weeks. */
    private void prune() {
        File[] files = dir.listFiles();
        if (files == null) return;
        long now = System.currentTimeMillis();
        for (File f : files) {
            //noinspection ResultOfMethodCallIgnored
            if (now - f.lastModified() > MAX_AGE_MS) f.delete();
        }
    }
}
