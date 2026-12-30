package com.zaa.player;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Online/offline status for every channel, kept in a plain file (fast with 70,000+ channels).
 * "Online" is kept until the channel's link changes or it fails to play; "offline" is re-checked.
 */
public final class StatusStore {

    public static final byte ONLINE = 1;
    public static final byte OFFLINE = 2;
    /** Encrypted (DRM): answers fine but can only play in the broadcaster's own app. */
    public static final byte PROTECTED = 3;

    /** status, the link it was checked with (hash), when, and for offline ones: since when and how often. */
    public static final class Entry {
        public final byte state;
        public final int urlHash;
        public final long time;
        /** When it went offline (offline only). */
        public final long since;
        /** Checks in a row that found it offline. */
        public final int fails;
        /** It had been seen working before it went offline. */
        public final boolean wasOnline;

        Entry(byte state, int urlHash, long time) {
            this(state, urlHash, time, time, state == OFFLINE ? 1 : 0, false);
        }

        Entry(byte state, int urlHash, long time, long since, int fails, boolean wasOnline) {
            this.state = state;
            this.urlHash = urlHash;
            this.time = time;
            this.since = since;
            this.fails = fails;
            this.wasOnline = wasOnline;
        }
    }

    private static volatile StatusStore instance;
    /** Bumped on every change, so screens can tell when to refresh. */
    private volatile int version;

    private final File file;
    private final Map<String, Entry> map = new HashMap<>();
    private boolean dirty;

    private StatusStore(File file) {
        this.file = file;
    }

    /** Loads on first use (call from a background thread the first time). */
    public static synchronized StatusStore get(Context ctx) {
        if (instance == null) {
            Context app = ctx.getApplicationContext();
            instance = new StatusStore(new File(app.getFilesDir(), "status.tsv"));
            instance.load();
            instance.importOldOffline(app);
            instance.forgetWrongClock(app);
        }
        return instance;
    }

    private synchronized void load() {
        if (!file.exists()) return;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8), 64 * 1024)) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.split("\t", -1);
                if (f.length < 4) continue;
                try {
                    long t = Long.parseLong(f[3]);
                    if (f.length >= 7) {
                        map.put(f[0], new Entry(Byte.parseByte(f[1]), Integer.parseInt(f[2]), t,
                                Long.parseLong(f[4]), Integer.parseInt(f[5]), "1".equals(f[6])));
                    } else {
                        map.put(f[0], new Entry(Byte.parseByte(f[1]), Integer.parseInt(f[2]), t));
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** Earlier versions kept offline channels in settings; move them here once. */
    private void importOldOffline(Context c) {
        SharedPreferences p = c.getSharedPreferences("offline", Context.MODE_PRIVATE);
        Map<String, ?> old = p.getAll();
        if (old.isEmpty()) return;
        synchronized (this) {
            for (Map.Entry<String, ?> e : old.entrySet()) {
                long t = e.getValue() instanceof Long ? (Long) e.getValue() : 0L;
                if (!map.containsKey(e.getKey())) map.put(e.getKey(), new Entry(OFFLINE, 0, t));
            }
            dirty = true;
        }
        p.edit().clear().apply();
        save();
    }

    /**
     * Channels marked offline while the device's clock was wrong (before the app was even installed) weren't
     * offline: their secure links were refused. Left like that they'd count as dead for years.
     */
    private void forgetWrongClock(Context c) {
        try {
            forgetOfflineBefore(c.getPackageManager().getPackageInfo(c.getPackageName(), 0).firstInstallTime);
        } catch (Exception ignored) {
        }
    }

    synchronized void forgetOfflineBefore(long installedAt) {
        java.util.Iterator<Entry> it = map.values().iterator();
        while (it.hasNext()) {
            Entry e = it.next();
            if (e.state != OFFLINE || e.since >= installedAt - 24 * 3600_000L) continue;
            it.remove();
            dirty = true;
            version++;
        }
    }

    /** Current change counter, or -1 if the store hasn't been loaded yet (never blocks). */
    public static int versionIfLoaded() {
        StatusStore s = instance;
        return s == null ? -1 : s.version;
    }

    public synchronized Entry entry(String key) {
        return map.get(key);
    }

    /** Known online with this exact link. */
    public synchronized boolean isOnline(Channel c) {
        Entry e = c.key == null ? null : map.get(c.key);
        return e != null && e.state == ONLINE && e.urlHash == c.url.hashCode();
    }

    /** Known offline with this exact link. */
    public synchronized boolean isOffline(Channel c) {
        Entry e = c.key == null ? null : map.get(c.key);
        return e != null && e.state == OFFLINE && e.urlHash == c.url.hashCode();
    }

    /** Needs a check: never checked, or checked with a different link. Offline ones are excluded. */
    public synchronized boolean needsSweep(Channel c) {
        if (c.key == null) return false;
        Entry e = map.get(c.key);
        if (e == null) return true;
        if (e.state == OFFLINE) return false; // the hourly offline re-check handles these
        if (c.drm) return false;               // the playlist already says it's protected
        return e.urlHash != c.url.hashCode();
    }

    public synchronized void setOnline(Channel c) {
        if (c.key == null) return;
        map.put(c.key, new Entry(ONLINE, c.url.hashCode(), System.currentTimeMillis()));
        dirty = true;
        version++;
    }

    public synchronized void setOffline(Channel c) {
        if (c.key == null || WrongClock.behind()) return; // (with a wrong clock every secure link fails)
        long now = System.currentTimeMillis();
        int h = c.url.hashCode();
        Entry prev = map.get(c.key);
        Entry e;
        if (prev != null && prev.state == OFFLINE && prev.urlHash == h) {
            e = new Entry(OFFLINE, h, now, prev.since, prev.fails + 1, prev.wasOnline); // still down
        } else {
            boolean played = prev != null && prev.state == ONLINE && prev.urlHash == h;
            e = new Entry(OFFLINE, h, now, now, 1, played);                           // just went down
        }
        map.put(c.key, e);
        dirty = true;
        version++;
    }

    public synchronized void setProtected(Channel c) {
        if (c.key == null) return;
        map.put(c.key, new Entry(PROTECTED, c.url.hashCode(), System.currentTimeMillis()));
        dirty = true;
        version++;
    }

    /** Stores a {@link StreamProbe} result. */
    public void setResult(Channel c, int probe) {
        if (probe == StreamProbe.ONLINE) setOnline(c);
        else if (probe == StreamProbe.PROTECTED) setProtected(c);
        else setOffline(c);
    }

    /** key -> link hash, for channels found to be DRM-protected. */
    public synchronized Map<String, Integer> protectedOnes() {
        Map<String, Integer> out = new HashMap<>();
        for (Map.Entry<String, Entry> e : map.entrySet()) {
            if (e.getValue().state == PROTECTED) out.put(e.getKey(), e.getValue().urlHash);
        }
        return out;
    }

    /** For callers that only know the key (older code paths). */
    public synchronized void setOfflineKey(String key) {
        Entry e = map.get(key);
        map.put(key, new Entry(OFFLINE, e != null ? e.urlHash : 0, System.currentTimeMillis()));
        dirty = true;
        version++;
    }

    public synchronized void setOnlineKey(String key, String url) {
        map.put(key, new Entry(ONLINE, url.hashCode(), System.currentTimeMillis()));
        dirty = true;
        version++;
    }

    /** key -> entry, for channels currently offline. */
    public synchronized Map<String, Entry> offlineEntries() {
        Map<String, Entry> out = new HashMap<>();
        for (Map.Entry<String, Entry> e : map.entrySet()) {
            if (e.getValue().state == OFFLINE) out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    /** key -> last checked time, for channels currently offline. */
    public synchronized Map<String, Long> offline() {
        Map<String, Long> out = new HashMap<>();
        for (Map.Entry<String, Entry> e : map.entrySet()) {
            if (e.getValue().state == OFFLINE) out.put(e.getKey(), e.getValue().time);
        }
        return out;
    }

    /** key -> link hash, for channels known online. */
    public synchronized Map<String, Integer> online() {
        Map<String, Integer> out = new HashMap<>();
        for (Map.Entry<String, Entry> e : map.entrySet()) {
            if (e.getValue().state == ONLINE) out.put(e.getKey(), e.getValue().urlHash);
        }
        return out;
    }

    /** Forget every "online" result so everything gets swept again (offline ones stay). */
    public synchronized void clearOnline() {
        java.util.Iterator<Entry> it = map.values().iterator();
        while (it.hasNext()) if (it.next().state == ONLINE) it.remove();
        dirty = true;
        version++;
    }

    /** Writes the file if anything changed. Call off the main thread. */
    public void save() {
        Map<String, Entry> copy;
        synchronized (this) {
            if (!dirty) return;
            copy = new HashMap<>(map);
            dirty = false;
        }
        File tmp = new File(file.getPath() + ".tmp");
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(tmp), StandardCharsets.UTF_8), 64 * 1024)) {
            for (Map.Entry<String, Entry> e : copy.entrySet()) {
                String k = e.getKey().replace('\t', ' ').replace('\n', ' ');
                Entry v = e.getValue();
                w.write(k);
                w.write('\t');
                w.write(Byte.toString(v.state));
                w.write('\t');
                w.write(Integer.toString(v.urlHash));
                w.write('\t');
                w.write(Long.toString(v.time));
                w.write('\t');
                w.write(Long.toString(v.since));
                w.write('\t');
                w.write(Integer.toString(v.fails));
                w.write('\t');
                w.write(v.wasOnline ? "1" : "0");
                w.write('\n');
            }
        } catch (Exception e) {
            synchronized (this) {
                dirty = true;
            }
            return;
        }
        if (!tmp.renameTo(file)) {
            file.delete();
            tmp.renameTo(file);
        }
    }

    /** Drops statuses of channels whose playlist was deleted. */
    public void removeSourcesExcept(java.util.Set<String> sourceIds) {
        boolean removed = false;
        synchronized (this) {
            java.util.Iterator<String> it = map.keySet().iterator();
            while (it.hasNext()) {
                String k = it.next();
                int bar = k.indexOf('|');
                if (bar > 0 && !sourceIds.contains(k.substring(0, bar))) {
                    it.remove();
                    removed = true;
                }
            }
            if (removed) {
                dirty = true;
                version++;
            }
        }
        if (removed) save();
    }

    public synchronized int size() {
        return map.size();
    }
}
