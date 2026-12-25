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

    private static final Map<String, Boolean> gaps = new ConcurrentHashMap<>();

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

    /** The roomiest one a film can be kept on in sections (see {@link TorrentRoll}), or null. */
    static File bestForSections(Context c) {
        for (Place p : places(c)) if (gaps(p.dir)) return p.dir;
        return null;
    }

    /** Do files with gaps in them take no room for the gaps? Not on the FAT kinds, common on USB drives. */
    static boolean gaps(File dir) {
        Boolean known = gaps.get(dir.getPath());
        if (known != null) return known;
        File f = new File(dir, "gap-test");
        boolean ok = false;
        try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
            r.seek(8 << 20);
            r.write(1);
            r.getFD().sync();
            ok = android.system.Os.fstat(r.getFD()).st_blocks * 512 < 4 << 20;
        } catch (IOException | android.system.ErrnoException | RuntimeException e) {
            AppLog.w("torrent", "couldn't test for gaps: " + e.getMessage());
        }
        f.delete();
        gaps.put(dir.getPath(), ok);
        return ok;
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

    /** For the Torrents menu: the device, what films can go on, and what it has but keeps from the app. */
    static String describe(Context c) {
        StringBuilder s = new StringBuilder(Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE + "\n");
        List<Place> all = places(c);
        for (int i = 0; i < all.size(); i++) {
            Place p = all.get(i);
            s.append(i == 0 ? "\n▶ " : "\n     ").append(p.name).append(": ").append(gb(p.free)).append(" free of ")
                    .append(gb(p.dir.getTotalSpace()));
        }
        if (all.isEmpty()) s.append("\nNo storage can be used right now.");
        for (File f : added(c)) {
            s.append("\n\n⚠ Added as device storage: ").append(f.getTotalSpace() > 0
                    ? gb(f.getUsableSpace()) + " free of " + gb(f.getTotalSpace()) : "size unknown")
                    .append("\nThis app isn't on it. Move the app there and films go there too.");
        }
        for (String hidden : hidden(c, all)) s.append("\n\n⚠ ").append(hidden).append("\nAndroid keeps this one from apps.");
        s.append("\n\nDetails");
        long claimed = claimed(c);
        if (claimed > 0) s.append("\nThe device says it has ").append(gb(claimed));
        for (File d : dirs(c)) {
            File up = d.getParentFile(); // (exists even when it can't be used)
            s.append("\n").append(up.getPath()).append(": ").append(gb(up.getUsableSpace())).append(" of ").append(gb(up.getTotalSpace()))
                    .append(up.canWrite() ? "" : ", can't be used");
        }
        return s.toString();
    }

    /** The size the device gives itself in its settings, or 0. */
    private static long claimed(Context c) {
        if (Build.VERSION.SDK_INT < 26) return 0;
        try {
            return ((android.app.usage.StorageStatsManager) c.getSystemService(Context.STORAGE_STATS_SERVICE))
                    .getTotalBytes(StorageManager.UUID_DEFAULT);
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }

    /**
     * Finds out if there's more room than reported, by asking the storage itself to set aside 1 GB more than it says is
     * free. Nothing is written, and it's given back at once.
     */
    static String test(Context c) {
        StringBuilder s = new StringBuilder();
        for (File d : dirs(c)) {
            File up = d.getParentFile();
            long free = up.getUsableSpace(), want = free + 1_000_000_000;
            s.append(s.length() == 0 ? "" : "\n\n").append(up.getPath()).append("\nSays ").append(gb(free)).append(" free. ");
            File f = new File(up, "space-test");
            try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
                android.system.Os.posix_fallocate(r.getFD(), 0, want);
                long got = android.system.Os.fstat(r.getFD()).st_blocks * 512;
                s.append(got >= want ? "But it also gave " + gb(want) + ": there IS more room than it says."
                        : "It can't be tested: it agreed to " + gb(want) + " but set aside " + gb(got) + ".");
            } catch (android.system.ErrnoException e) {
                s.append(e.errno == android.system.OsConstants.ENOSPC || e.errno == android.system.OsConstants.EFBIG
                        ? "Asked for " + gb(want) + ", it refused: there's no more room."
                        : "It can't be tested (" + android.system.OsConstants.errnoName(e.errno) + ").");
            } catch (IOException | RuntimeException e) {
                s.append("It can't be tested (").append(e.getMessage()).append(").");
            } finally {
                f.delete();
            }
        }
        AppLog.i("torrent", "space test: " + s.toString().replace('\n', ' '));
        return s.toString();
    }

    private static String gb(long bytes) {
        return String.format(Locale.US, "%.1f GB", bytes / 1e9);
    }

    /** Is there added device storage that the app could be moved to? */
    static boolean canMove(Context c) {
        return !added(c).isEmpty();
    }

    /** Drives made part of the device's own storage, other than the one the app is on. */
    private static List<File> added(Context c) {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader("/proc/self/mounts"))) {
            return addedIn(r, c.getApplicationInfo().dataDir);
        } catch (IOException | RuntimeException e) {
            return new ArrayList<>();
        }
    }

    static List<File> addedIn(java.io.BufferedReader mounts, String appDir) throws IOException {
        List<File> out = new ArrayList<>();
        for (String line; (line = mounts.readLine()) != null; ) {
            String[] part = line.split(" ");
            if (part.length < 2 || !part[1].matches("/mnt/expand/[^/]+")) continue;
            File f = new File(part[1]);
            if (!appDir.startsWith(part[1] + "/") && !out.contains(f)) out.add(f);
        }
        return out;
    }

    /** Plugged-in drives that Android lists but doesn't let apps use directly. */
    private static List<String> hidden(Context c, List<Place> usable) {
        List<String> out = new ArrayList<>();
        if (Build.VERSION.SDK_INT < 24) return out;
        try {
            StorageManager sm = (StorageManager) c.getSystemService(Context.STORAGE_SERVICE);
            List<StorageVolume> seen = new ArrayList<>();
            for (Place p : usable) {
                StorageVolume v = sm.getStorageVolume(p.dir);
                if (v != null) seen.add(v);
            }
            for (StorageVolume v : sm.getStorageVolumes()) {
                if (!v.isPrimary() && !seen.contains(v)) out.add(v.getDescription(c) + " (" + v.getState() + ")");
            }
        } catch (RuntimeException e) {
            AppLog.w("torrent", "couldn't list hidden drives: " + e.getMessage());
        }
        return out;
    }
}
