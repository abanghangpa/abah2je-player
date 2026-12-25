package com.zaa.player;

import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.ErrorCode;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.Priority;
import org.libtorrent4j.SessionHandle;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.TorrentStatus;
import org.libtorrent4j.swig.settings_pack;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Plays one torrent at a time (with libtorrent). Only the file being watched is fetched, at full
 * speed for a stretch ahead of where the player is and at a trickle after that; {@link TorrentSource} reads it from disk as pieces arrive.
 * Everything is deleted when the film is left, and nothing is shared after that.
 *
 * <p>Native calls run on this class's own thread or the player's loading thread, never the main one.
 */
final class TorrentEngine {
    /** Sharing back while watching is part of how torrents work, but it mustn't fill the connection. */
    private static final int UPLOAD_LIMIT = 256 * 1024;
    /** How far ahead of the player to fetch: the first part in a hurry, the rest as it comes. */
    private static final long URGENT_BYTES = 12L << 20;
    static long aheadBytes = 80L << 20; // (tests make it smaller)
    /**
     * Speed once that stretch is here. Never zero: a downloader that wants nothing is hung up on by the
     * others, and finding them again takes a minute.
     */
    private static final int TRICKLE = 48 * 1024;
    private static final long SPARE_BYTES = 300L << 20;
    private static final long FIND_MS = 45_000, STALL_MS = 60_000;
    private static final int IDLE_STOP_S = 20;

    /** Why a torrent can't play, in words for the screen. (Media3 doesn't retry a FileNotFoundException.) */
    static final class Failed extends java.io.FileNotFoundException {
        Failed(String why) {
            super(why);
        }
    }

    /** Asked before and while a torrent runs. */
    interface Rule {
        /** Why torrents mustn't run now, or null. */
        String refusal();
    }

    /** The file being played. */
    static final class Play {
        final String url;
        final TorrentLink link;
        final File dir;
        final Rule rule;
        Object owner;
        volatile boolean closed;
        volatile Failed failed;
        volatile TorrentHandle handle;
        private boolean ready;
        /** Set once {@link #ready}. */
        File file;
        long size, offset;
        int pieceLength, firstPiece, lastPiece, pieces;
        /** Where the player is, how far to hurry, and the first piece from there that's missing. */
        private int focus = -1, aheadTo = -1, missing = -1;
        private boolean slowed;
        /** For the screen. */
        volatile int peers, rate;

        Play(String url, TorrentLink link, File dir, Object owner, Rule rule) {
            this.url = url;
            this.link = link;
            this.dir = dir;
            this.owner = owner;
            this.rule = rule;
        }
    }

    private static final Object lock = new Object();
    private static final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "torrents");
        t.setDaemon(true);
        return t;
    });
    private static volatile Play current;
    private static SessionManager session; // only used on exec
    private static ScheduledFuture<?> idleStop; // only used on exec
    private static int count;

    private TorrentEngine() {}

    // ---------------------------------------------------------------- called by the player

    /** Opens a magnet link, waiting until the torrent's file list is known. Blocking. */
    static Play open(File root, Object owner, String url, Rule rule) throws IOException {
        final Play p;
        synchronized (lock) {
            Play old = current;
            if (old != null && !old.closed && old.failed == null && old.url.equals(url)) {
                old.owner = owner;
                p = old;
                exec.execute(() -> resume(p));
            } else {
                TorrentLink link = TorrentLink.parse(url);
                if (link == null) throw new Failed("That isn't a torrent link.");
                if (old != null) close(old);
                p = new Play(url, link, new File(root, System.currentTimeMillis() + "-" + ++count), owner, rule);
                current = p;
                exec.execute(() -> add(p));
            }
        }
        long since = System.currentTimeMillis();
        while (true) {
            check(p);
            TorrentHandle h = p.handle;
            if (h != null) {
                try {
                    TorrentStatus s = h.status();
                    note(p, s);
                    if (s.hasMetadata()) {
                        prepare(p, h);
                        return p;
                    }
                } catch (RuntimeException e) {
                    throw gone(p, e);
                }
            }
            if (System.currentTimeMillis() - since > FIND_MS) throw new Failed("Nobody is sharing this torrent right now.");
            sleep(50);
        }
    }

    /**
     * Waits for the piece with byte {@code pos} of the file. Returns how many bytes can be read from
     * there. Blocking.
     */
    static long await(Play p, long pos) throws IOException {
        long abs = p.offset + pos;
        int piece = (int) (abs / p.pieceLength);
        long end = Math.min((piece + 1L) * p.pieceLength, p.offset + p.size);
        long got = -1, since = System.currentTimeMillis();
        try {
            focus(p, piece);
            while (true) {
                check(p);
                if (p.handle.havePiece(piece)) return end - abs;
                TorrentStatus s = p.handle.status();
                note(p, s);
                if (s.errorCode().isError()) throw new Failed("Torrent error: " + s.errorCode().getMessage());
                long now = System.currentTimeMillis();
                if (s.totalPayloadDownload() != got) {
                    got = s.totalPayloadDownload();
                    since = now;
                } else if (now - since > STALL_MS) {
                    throw new Failed("Nobody is sending this torrent right now.");
                }
                sleep(80);
            }
        } catch (RuntimeException e) {
            throw gone(p, e);
        }
    }

    /** The film is only being left for a moment (another app is on screen): keep it, but stop the traffic. */
    static void pause(Object owner) {
        final Play p = current;
        if (p == null || p.owner != owner) return;
        exec.execute(() -> {
            try {
                if (p.handle != null && !p.closed) p.handle.pause();
            } catch (RuntimeException ignored) {
            }
        });
    }

    /** Stops {@code owner}'s torrent and deletes what was fetched. */
    static void release(Object owner) {
        synchronized (lock) {
            Play p = current;
            if (p == null || p.owner != owner) return;
            current = null;
            close(p);
        }
    }

    /** "3 devices · 1.2 MB/s", or null when {@code owner} isn't playing a torrent. */
    static String progress(Object owner) {
        Play p = current;
        if (p == null || p.owner != owner || p.closed) return null;
        return p.peers == 0 ? "Looking for devices that have this film…"
                : "From " + p.peers + (p.peers == 1 ? " device" : " devices") + " · "
                + String.format(java.util.Locale.US, "%.1f MB/s", p.rate / 1048576f);
    }

    /** Deletes what a crash or a force stop left behind. */
    static void cleanUp(File root) {
        exec.execute(() -> {
            File[] left = root.listFiles();
            Play p = current;
            if (left != null) for (File f : left) if (p == null || !p.dir.equals(f)) delete(f);
        });
    }

    // ---------------------------------------------------------------- waiting

    private static void check(Play p) throws IOException {
        if (p.failed != null) throw p.failed;
        if (p.closed) throw new InterruptedIOException("The torrent was closed");
        String no = p.rule.refusal();
        if (no != null) {
            synchronized (lock) {
                if (current == p) current = null;
                close(p);
            }
            throw p.failed = new Failed(no);
        }
    }

    private static void sleep(long ms) throws InterruptedIOException {
        try {
            Thread.sleep(ms); // the player interrupts this when it seeks or closes
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        }
    }

    private static void note(Play p, TorrentStatus s) {
        p.peers = s.numPeers();
        p.rate = s.downloadPayloadRate();
    }

    /** The torrent was removed under a waiting reader. */
    private static IOException gone(Play p, RuntimeException e) {
        if (p.closed) return new InterruptedIOException("The torrent was closed");
        AppLog.w("torrent", "engine error: " + e.getMessage());
        return new Failed("The torrent player had a problem.");
    }

    // ---------------------------------------------------------------- choosing what to fetch

    /** Once the file list is known: picks the file, and drops the others. */
    private static void prepare(Play p, TorrentHandle h) throws IOException {
        synchronized (p) {
            if (p.ready) return;
            // until the film is picked any piece may be fetched, so go slowly (focus() ends it)
            p.slowed = true;
            h.setDownloadLimit(TRICKLE);
            TorrentInfo info = h.torrentFile();
            FileStorage files = info.files();
            List<String> names = new ArrayList<>();
            List<Long> sizes = new ArrayList<>();
            for (int i = 0; i < files.numFiles(); i++) {
                names.add(files.filePath(i));
                sizes.add(files.fileSize(i));
            }
            int f = p.link.pick(names, sizes);
            if (f < 0 || sizes.get(f) <= 0) throw p.failed = new Failed("There's no video in this torrent.");
            p.size = sizes.get(f);
            needSpace(p, p.size);
            p.offset = files.fileOffset(f);
            p.pieceLength = info.pieceLength();
            p.pieces = info.numPieces();
            p.firstPiece = (int) (p.offset / p.pieceLength);
            p.lastPiece = (int) ((p.offset + p.size - 1) / p.pieceLength);
            p.file = new File(p.dir, names.get(f));
            Priority[] which = new Priority[names.size()];
            java.util.Arrays.fill(which, Priority.IGNORE);
            which[f] = Priority.DEFAULT;
            h.prioritizeFiles(which);
            // takes effect a moment later, and would undo what focus() sets if it came after it
            int other = p.firstPiece > 0 ? 0 : p.lastPiece < p.pieces - 1 ? p.pieces - 1 : -1;
            for (int i = 0; other >= 0 && i < 100 && h.piecePriority(other) != Priority.IGNORE; i++) {
                check(p);
                sleep(50);
            }
            p.ready = true;
            AppLog.i("torrent", "file " + (f + 1) + " of " + names.size() + ", " + (p.size >> 20) + " MB, pieces of "
                    + (p.pieceLength >> 10) + " KB");
        }
    }

    private static void needSpace(Play p, long bytes) throws Failed {
        File at = p.dir;
        while (at != null && !at.exists()) at = at.getParentFile();
        long free = at == null ? 0 : at.getUsableSpace();
        if (free < bytes + SPARE_BYTES) {
            throw p.failed = new Failed(String.format(java.util.Locale.US,
                    "This version is %.1f GB, and this device has only %.1f GB free. Pick a smaller one.",
                    bytes / 1e9, free / 1e9));
        }
    }

    /** Hurries the pieces from {@code piece} on; the rest of the film stays wanted, but last. */
    private static void focus(Play p, int piece) {
        synchronized (p) {
            if (piece == p.focus) return;
            TorrentHandle h = p.handle;
            int to = (int) Math.min(p.lastPiece, piece + Math.max(2, aheadBytes / p.pieceLength));
            if (p.focus < 0 || piece < p.focus || piece > p.aheadTo) { // somewhere else in the film
                h.clearPieceDeadlines();
                Priority[] all = new Priority[p.pieces];
                java.util.Arrays.fill(all, Priority.IGNORE);
                for (int i = p.firstPiece; i <= p.lastPiece; i++) all[i] = i >= piece && i <= to ? Priority.DEFAULT : Priority.LOW;
                // many files keep their index at the end, and need it before they can start
                all[p.firstPiece] = Priority.DEFAULT;
                all[p.lastPiece] = Priority.DEFAULT;
                h.prioritizePieces(all);
            } else {
                for (int i = p.aheadTo + 1; i <= to; i++) h.piecePriority(i, Priority.DEFAULT);
            }
            p.focus = piece;
            p.aheadTo = to;
            p.missing = piece;
            pace(p);
            int hurry = (int) Math.min(to, piece + Math.max(1, URGENT_BYTES / p.pieceLength));
            for (int i = piece; i <= hurry; i++) if (!h.havePiece(i)) h.setPieceDeadline(i, (i - piece) * 250);
        }
    }

    /** Full speed until the stretch ahead is here, then a trickle. */
    private static void pace(Play p) {
        synchronized (p) {
            if (p.focus < 0) return;
            while (p.missing <= p.aheadTo && p.handle.havePiece(p.missing)) p.missing++;
            int want = p.aheadTo - p.focus + 1, have = p.missing - p.focus;
            boolean slow = have >= want || p.slowed && have * 4L >= want * 3L; // refills once a quarter is used up
            if (slow == p.slowed) return;
            p.slowed = slow;
            p.handle.setDownloadLimit(slow ? TRICKLE : 0);
        }
    }

    // ---------------------------------------------------------------- on the engine's own thread

    /** Twice a second while a torrent is open: the player doesn't read while it's paused or has enough. */
    private static void tick(Play p) {
        if (p.closed) return;
        try {
            pace(p);
        } catch (RuntimeException e) {
            AppLog.w("torrent", "pace: " + e.getMessage());
        }
        exec.schedule(() -> tick(p), 500, TimeUnit.MILLISECONDS);
    }

    private static void add(Play p) {
        if (p.closed) return;
        try {
            if (idleStop != null) idleStop.cancel(false);
            idleStop = null;
            if (p.link.size > 0) needSpace(p, p.link.size);
            if (session == null) start();
            p.dir.mkdirs();
            AddTorrentParams params = AddTorrentParams.parseMagnetUri(
                    p.url.replaceAll("&so=\\d+", "")); // (libtorrent would fetch that whole file; prepare() decides)
            params.setSavePath(p.dir.getAbsolutePath());
            params.setFlags(TorrentFlags.APPLY_IP_FILTER);
            ErrorCode ec = new ErrorCode(new org.libtorrent4j.swig.error_code());
            TorrentHandle h = new SessionHandle(session.swig()).addTorrent(params, ec);
            if (ec.isError() || h == null || !h.isValid()) throw new IllegalStateException(ec.getMessage());
            p.handle = h;
            exec.schedule(() -> tick(p), 500, TimeUnit.MILLISECONDS);
            AppLog.i("torrent", "opened, " + p.link.trackers.size() + " trackers");
        } catch (Failed e) {
            p.failed = e;
        } catch (LinkageError e) { // the native library is missing or doesn't load
            AppLog.e("torrent", "no engine on this device: " + e.getMessage());
            p.failed = new Failed("This device can't run the torrent player.");
        } catch (RuntimeException e) {
            AppLog.e("torrent", "couldn't open: " + e.getMessage());
            p.failed = new Failed("Couldn't open this torrent.");
        }
    }

    private static void start() {
        SettingsPack s = new SettingsPack()
                .uploadRateLimit(UPLOAD_LIMIT)
                .connectionsLimit(120)
                .setString(settings_pack.string_types.listen_interfaces.swigValue(), "0.0.0.0:0,[::]:0")
                .setInteger(settings_pack.int_types.min_reconnect_time.swigValue(), 10)
                // requests in flight still arrive after slowing down: keep one second's worth, not three
                .setInteger(settings_pack.int_types.request_queue_time.swigValue(), 1)
                // nothing on the home network is changed or told about it
                .setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
                .setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
                .setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), false);
        SessionManager m = new SessionManager(false);
        SessionParams params = new SessionParams(s);
        // plain file access: the default maps files into memory and catches the process's SIGSEGV/SIGBUS to
        // do it, which clashes with the Java runtime's own use of them (and with a disk that fills up)
        params.setPosixDiskIO();
        m.start(params);
        session = m;
    }

    private static void resume(Play p) {
        try {
            if (p.handle != null && !p.closed) p.handle.resume();
        } catch (RuntimeException ignored) {
        }
    }

    /** Call with the lock held. */
    private static void close(final Play p) {
        if (p.closed) return;
        p.closed = true;
        exec.execute(() -> {
            try {
                if (p.handle != null && session != null) session.remove(p.handle, SessionHandle.DELETE_FILES);
            } catch (RuntimeException e) {
                AppLog.w("torrent", "couldn't remove: " + e.getMessage());
            }
            exec.schedule(() -> delete(p.dir), 2, TimeUnit.SECONDS); // (what the engine left)
            if (idleStop != null) idleStop.cancel(false);
            // the next episode starts faster with the engine still running; otherwise it goes too
            idleStop = exec.schedule(TorrentEngine::stopIfIdle, IDLE_STOP_S, TimeUnit.SECONDS);
        });
    }

    private static void stopIfIdle() {
        if (current != null || session == null) return;
        session.stop();
        session = null;
        AppLog.i("torrent", "engine stopped");
    }

    private static void delete(File f) {
        File[] in = f.listFiles();
        if (in != null) for (File x : in) delete(x);
        f.delete();
    }
}
