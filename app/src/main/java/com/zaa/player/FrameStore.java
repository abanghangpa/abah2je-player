package com.zaa.player;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Still frames for "Continue watching": one small picture per channel, saved when you leave it.
 * Live TV has no thumbnails of its own, so this is the only picture we can show. Old frames are
 * dropped so the row never shows yesterday's news as if it were current.
 */
public final class FrameStore {
    /** Frames older than this aren't shown (the logo/letter tile is used instead). */
    public static final long MAX_AGE_MS = 3L * 24 * 3600_000L;
    private static final int W = 320, H = 180;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();

    private FrameStore() {}

    private static File dir(Context c) {
        File d = new File(c.getFilesDir(), "frames");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static String nameFor(String key) {
        return Integer.toHexString(key.hashCode()) + "-" + key.length() + ".jpg";
    }

    public static File fileFor(Context c, String key) {
        return key == null ? null : new File(dir(c), nameFor(key));
    }

    /** A usable (recent enough) frame for this channel, or null. */
    public static File frameFor(Context c, String key) {
        File f = fileFor(c, key);
        if (f == null || !f.exists()) return null;
        if (System.currentTimeMillis() - f.lastModified() > MAX_AGE_MS) return null;
        return f;
    }

    /** Scales, checks and saves a captured frame in the background. Takes ownership of the bitmap. */
    public static void save(final Context c, final String key, final Bitmap frame) {
        if (key == null || frame == null) return;
        final Context app = c.getApplicationContext();
        IO.execute(() -> {
            try {
                if (looksBlank(frame)) return; // protected (DRM) video or nothing drawn yet
                Bitmap small = Bitmap.createScaledBitmap(frame, W, H, true);
                File out = fileFor(app, key);
                File tmp = new File(out.getPath() + ".tmp");
                try (FileOutputStream fo = new FileOutputStream(tmp)) {
                    small.compress(Bitmap.CompressFormat.JPEG, 72, fo);
                }
                if (!tmp.renameTo(out)) tmp.delete();
                if (small != frame) small.recycle();
                prune(app, Store.recent(app));
            } catch (Throwable ignored) {
                // a missing thumbnail is never worth a crash
            } finally {
                frame.recycle();
            }
        });
    }

    /** Mostly-black or flat frames say nothing: skip them. */
    private static boolean looksBlank(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        if (w < 16 || h < 16) return true;
        long sum = 0;
        int min = 255, max = 0, n = 0;
        for (int y = h / 10; y < h; y += Math.max(1, h / 12)) {
            for (int x = w / 10; x < w; x += Math.max(1, w / 16)) {
                int p = b.getPixel(x, y);
                int l = (((p >> 16) & 0xFF) * 3 + ((p >> 8) & 0xFF) * 6 + (p & 0xFF)) / 10;
                sum += l;
                if (l < min) min = l;
                if (l > max) max = l;
                n++;
            }
        }
        return n == 0 || sum / n < 10 || max - min < 6;
    }

    /** Keeps frames only for channels still in the recently-watched list, and not too old. */
    public static void prune(Context c, List<String> recentKeys) {
        Set<String> keep = new HashSet<>();
        for (String k : recentKeys) if (k != null) keep.add(nameFor(k));
        File[] files = dir(c).listFiles();
        if (files == null) return;
        long now = System.currentTimeMillis();
        for (File f : files) {
            if (!keep.contains(f.getName()) || now - f.lastModified() > MAX_AGE_MS) f.delete();
        }
    }

    /** Small decode for the Continue watching tiles. */
    public static Bitmap load(File f) {
        try {
            return BitmapFactory.decodeFile(f.getPath());
        } catch (Throwable e) {
            return null;
        }
    }

    /** "Just now", "25 min ago", "2 h ago", "Yesterday", "3 days ago". */
    public static String ageLabel(long ms) {
        long min = Math.max(0, ms) / 60_000L;
        if (min < 2) return "Just now";
        if (min < 60) return min + " min ago";
        long h = min / 60;
        if (h < 24) return h + " h ago";
        long d = h / 24;
        return d == 1 ? "Yesterday" : d + " days ago";
    }
}
