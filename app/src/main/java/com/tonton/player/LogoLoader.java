package com.tonton.player;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Minimal async image loader for channel logos with a memory cache. */
public final class LogoLoader {

    private static final int MAX_PX = 160;
    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(12 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };
    private static final Set<String> FAILED = new HashSet<>();   // main thread only
    private static final Set<String> LOADING = new HashSet<>();  // main thread only
    /** Newest request first: when scrolling fast, rows on screen now load before ones scrolled past. */
    private static final ExecutorService POOL = new java.util.concurrent.ThreadPoolExecutor(4, 4,
            30, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingDeque<Runnable>() {
                @Override
                public boolean offer(Runnable r) {
                    return offerFirst(r);
                }
            });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private LogoLoader() {}

    public static void load(final String url, final ImageView view) {
        view.setTag(url);
        if (url == null || url.isEmpty() || FAILED.contains(url)) {
            view.setImageDrawable(null);
            return;
        }
        Bitmap cached = CACHE.get(url);
        if (cached != null) {
            view.setImageBitmap(cached);
            return;
        }
        view.setImageDrawable(null);
        if (!LOADING.add(url)) {
            // already loading; re-check once it's likely done
            MAIN.postDelayed(() -> {
                if (url.equals(view.getTag())) {
                    Bitmap b = CACHE.get(url);
                    if (b != null) view.setImageBitmap(b);
                }
            }, 1500);
            return;
        }
        POOL.execute(() -> {
            if (!url.equals(view.getTag())) {
                // the row scrolled away before we got to it: skip the download
                MAIN.post(() -> LOADING.remove(url));
                return;
            }
            final Bitmap bmp = fetch(url);
            MAIN.post(() -> {
                LOADING.remove(url);
                if (bmp == null) {
                    FAILED.add(url);
                    return;
                }
                CACHE.put(url, bmp);
                if (url.equals(view.getTag())) view.setImageBitmap(bmp);
            });
        });
    }

    private static Bitmap fetch(String url) {
        try (InputStream in = Http.open(null, url, null)) {
            byte[] data = Http.readAll(in);
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= MAX_PX && bounds.outHeight / (sample * 2) >= MAX_PX / 2) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
        } catch (Throwable t) {
            return null;
        }
    }
}
