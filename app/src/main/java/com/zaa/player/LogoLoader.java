package com.zaa.player;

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
    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(
            // Home Theatre's posters are bigger than logos: use more where the device has it
            (int) Math.max(12 * 1024 * 1024, Math.min(32 * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8))) {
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

    /** Logos are also saved on the device so they aren't downloaded again on every launch. */
    private static volatile java.io.File diskDir;
    private static final long DISK_LIMIT = 60L * 1024 * 1024;   // trim back to 40 MB above this

    private LogoLoader() {}

    /** Logos that couldn't be downloaded are asked for again the next time they're shown. */
    static void tryFailedAgain() {
        FAILED.clear();
    }

    /** Call once at startup; also trims the cache in the background if it grew too big. */
    public static void init(android.content.Context ctx) {
        if (diskDir != null) return;
        java.io.File dir = new java.io.File(ctx.getCacheDir(), "logos");
        dir.mkdirs();
        diskDir = dir;
        POOL.execute(() -> trim(dir));
    }

    private static void trim(java.io.File dir) {
        java.io.File[] files = dir.listFiles();
        if (files == null) return;
        long total = 0;
        for (java.io.File f : files) total += f.length();
        if (total < DISK_LIMIT) return;
        java.util.Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (java.io.File f : files) {
            if (total < 40L * 1024 * 1024) break;
            total -= f.length();
            f.delete();
        }
    }

    private static java.io.File diskFile(String url) {
        java.io.File dir = diskDir;
        if (dir == null) return null;
        return new java.io.File(dir, Integer.toHexString(url.hashCode()) + "_" + url.length());
    }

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
        java.io.File cached = diskFile(url);
        byte[] data = null;
        if (cached != null && cached.exists()) {
            try (InputStream in = new java.io.FileInputStream(cached)) {
                data = Http.readAll(in);
                cached.setLastModified(System.currentTimeMillis()); // recently used: keep it
            } catch (Exception ignored) {
                data = null;
            }
        }
        if (data == null) {
            try (InputStream in = Http.open(null, url, null)) {
                data = Http.readAll(in);
            } catch (Throwable t) {
                return null;
            }
            if (cached != null && data.length > 0 && data.length < 512 * 1024) {
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(cached)) {
                    out.write(data);
                } catch (Exception ignored) {
                }
            }
        }
        return decode(data);
    }

    private static Bitmap decode(byte[] data) {
        try {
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
