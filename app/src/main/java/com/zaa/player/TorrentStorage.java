package com.zaa.player;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where a torrent's film is kept while it's watched: whichever of this device's storages has the most room, so a
 * USB drive or SD card is used when it has more than the small built-in one. Not for the main thread.
 */
final class TorrentStorage {
    /** FAT32, common on USB drives, can't hold a bigger file. */
    private static final long FAT_LIMIT = (4L << 30) - 1;
    /** Drive -> can it hold bigger files? Remembered, as finding out writes to it. */
    private static final Map<String, Boolean> bigFiles = new ConcurrentHashMap<>();

    static final class Place {
        final File dir;
        final String name;
        final long free;

        Place(File dir, String name, long free) {
            this.dir = dir;
            this.name = name;
            this.free = free;
        }
    }

    private TorrentStorage() {}

    /** Every folder films may be in, whether usable now or not. The first is on the built-in storage. */
    static List<File> dirs(Context c) {
        List<File> out = new ArrayList<>();
        out.add(new File(c.getNoBackupFilesDir(), "torrents")); // not the cache: Android may empty that during a film
        try {
            for (File f : c.getExternalCacheDirs()) if (f != null) out.add(new File(f, "torrents"));
        } catch (RuntimeException e) { // seen on boxes with a broken drive
            AppLog.w("torrent", "couldn't list the drives: " + e.getMessage());
        }
        return out;
    }

    /** The usable ones, most room first; equal ones (the same storage seen twice) keep the built-in first. */
    static List<Place> places(Context c) {
        List<Place> out = new ArrayList<>();
        List<File> dirs = dirs(c);
        for (int i = 0; i < dirs.size(); i++) {
            File d = dirs.get(i);
            try {
                if (i > 0 && !Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(d))) continue;
                // the "external" storage most devices have is the built-in one again
                if (i > 0 && Environment.isExternalStorageEmulated(d) && !elsewhere(d, dirs.get(0))) continue;
                if (!d.isDirectory() && !d.mkdirs() || !d.canWrite()) continue;
                out.add(new Place(d, i == 0 ? "Built-in storage" : name(c, d), free(c, d)));
            } catch (RuntimeException e) {
                AppLog.w("torrent", "a drive can't be used: " + e.getMessage());
            }
        }
        java.util.Collections.sort(out, (a, b) -> Long.compare(b.free, a.free));
        return out;
    }

    static File best(Context c) {
        List<Place> all = places(c);
        if (all.isEmpty()) return dirs(c).get(0);
        AppLog.i("torrent", "keeping the film on " + all.get(0).name + ", " + (all.get(0).free >> 20) + " MB free");
        return all.get(0).dir;
    }

    /** Has a drive been added and made part of the device's own storage? */
    private static boolean elsewhere(File d, File builtIn) {
        return d.getParentFile().getTotalSpace() != builtIn.getParentFile().getTotalSpace(); // (the folders above exist)
    }

    private static String name(Context c, File d) {
        if (Build.VERSION.SDK_INT >= 24) {
            StorageVolume v = ((StorageManager) c.getSystemService(Context.STORAGE_SERVICE)).getStorageVolume(d);
            String s = v == null ? null : v.getDescription(c);
            if (s != null && !s.isEmpty()) return s;
        }
        return "Added storage";
    }

    /** Room in {@code dir}, with what Android can clear of other apps' temporary files. */
    static long free(Context c, File dir) {
        long free = dir.getUsableSpace();
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                StorageManager sm = (StorageManager) c.getSystemService(Context.STORAGE_SERVICE);
                free = Math.max(free, sm.getAllocatableBytes(sm.getUuidForPath(dir)));
            } catch (IOException | RuntimeException ignored) { // not on USB drives and cards
            }
        }
        return free > FAT_LIMIT && !takesBigFiles(dir) ? FAT_LIMIT + TorrentEngine.SPARE_BYTES : free;
    }

    /** Has Android clear other apps' temporary files if that's needed for {@code bytes}. */
    static void makeRoom(Context c, File dir, long bytes) {
        if (Build.VERSION.SDK_INT < 26 || dir.getUsableSpace() >= bytes) return;
        try {
            StorageManager sm = (StorageManager) c.getSystemService(Context.STORAGE_SERVICE);
            sm.allocateBytes(sm.getUuidForPath(dir), bytes);
        } catch (IOException | RuntimeException e) {
            AppLog.w("torrent", "couldn't make room: " + e.getMessage());
        }
    }

    private static boolean takesBigFiles(File dir) {
        Boolean known = bigFiles.get(dir.getPath());
        if (known != null) return known;
        File f = new File(dir, "size-test");
        boolean ok;
        try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
            r.setLength(FAT_LIMIT + 1); // takes no real room
            ok = true;
        } catch (IOException e) {
            ok = false;
        }
        f.delete();
        bigFiles.put(dir.getPath(), ok);
        return ok;
    }

    /** For the Torrents menu. */
    static String describe(Context c) {
        StringBuilder s = new StringBuilder();
        for (Place p : places(c)) {
            s.append(s.length() == 0 ? "▶ " : "\n     ").append(p.name)
                    .append(String.format(Locale.US, ": %.1f GB free", p.free / 1e9));
        }
        return s.length() == 0 ? "No storage can be used right now." : s.toString();
    }
}
