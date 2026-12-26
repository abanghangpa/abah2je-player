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
 * A film there isn't room for is fetched and deleted in sections instead (see {@link TorrentRoll}).
 * Everything is deleted when the film is left, and nothing is shared after that.
 *
 * <p>Native calls run on this class's own thread or the player's loading thread, never the main one.
 */
final class TorrentEngine {
    /** Sharing back while watching is part of how torrents work, but it mustn't fill the connection. */
    private static final int UPLOAD_LIMIT = 256 * 1024;
    /** How far ahead of the player to fetch: the first part in a hurry, the rest as it comes. */
    private static final long URGENT_BYTES = 12L << 20;
    private static final long INDEX_BYTES = 2L << 20;
    /** What's asked for on its own after a start or a jump. */
    private static final long START_BYTES = 2L << 20;
    static long aheadBytes = 160L << 20; // (tests make it smaller)
    /**
     * Speed once that stretch is here. Never zero: a downloader that wants nothing is hung up on by the
     * others, and finding them again takes a minute.
     */
    private static final int TRICKLE = 48 * 1024;
    /** Half seconds to wait for room: the film before this one is deleted a moment after it's closed. */
    private static final int ROOM_TRIES = 8;
    /** Someone who was going to send hasn't for this long: connect again. */
    private static final long STUCK_MS = 12_000;
    static final long SPARE_BYTES = 300L << 20;
    private static final long FIND_MS = 60_000, ASK_AGAIN_MS = 45_000;
    static int idleStopS = 20; // (tests make it shorter)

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

        /** Keep looking for as long as it takes, rather than giving this torrent up when nobody answers. */
        default boolean patient() {
            return true;
        }

        /** Where to keep the film. */
        default File root() {
            return null;
        }

        /** Where to keep a film in sections, or null if that can't be done. */
        default File sectionsRoot() {
            return null;
        }

        /** Do files with gaps in them take no room for the gaps in {@code dir}? */
        default boolean gaps(File dir) {
            return true;
        }

        /** Room for it in {@code dir}. */
        default long free(File dir) {
            return dir.getUsableSpace();
        }

        /** Called when it fits: a chance to clear what's in the way. */
        default void makeRoom(File dir, long bytes) {
        }
    }

    /** The file being played. */
    static final class Play {
        final String url;
        final TorrentLink link;
        /** Where to keep films, or null to ask the rule; and this one's own folder there, once it's chosen. */
        final File root;
        final String name;
        volatile File dir;
        /** The folder in {@link #dir} the torrent was first opened in. */
        File saveDir;
        /** Set when it's fetched in sections; then {@link #file} isn't used. */
        volatile TorrentRoll roll;
        final Rule rule;
        Object owner;
        volatile boolean closed;
        volatile Failed failed;
        volatile TorrentHandle handle;
        private volatile boolean ready;
        /** Set once {@link #ready}. */
        File file;
        long size, offset;
        int pieceLength, firstPiece, lastPiece, pieces;
        /** Where the player is, how far to hurry, and the first piece from there that's missing. */
        private int focus = -1, aheadTo = -1, missing = -1;
        private boolean slowed;
        /** Until this piece is here nothing after it is asked for; -1 once the start has come. */
        private int startTo = -1;
        /** The priority each piece was last given. */
        private Priority[] asked;
        /** For the screen. */
        volatile int peers, rate;
        private volatile long dataAt = System.currentTimeMillis();
        private long bytes, askedAt = System.currentTimeMillis(), shookAt;
        /** What's here from the player's place on without a gap, and whether that's all that's wanted for now. */
        volatile long here;
        volatile boolean filled;
        /** Bytes a second the film uses, or 0 until its length is known. */
        private volatile long perSecond;
        /** How much of what's needed to start is here, or -1. */
        private volatile int percent = -1;

        Play(String url, TorrentLink link, File root, String name, Object owner, Rule rule) {
            this.url = url;
            this.link = link;
            this.root = root;
            this.name = name;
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
    private static volatile SessionManager session; // only changed on exec
    private static ScheduledFuture<?> idleStop; // only used on exec
    private static int count;
    /** Films and sections being deleted: their room comes free in a moment. */
    private static final java.util.concurrent.atomic.AtomicInteger deleting = new java.util.concurrent.atomic.AtomicInteger();
    /** While Home Theatre is open the engine stays connected, up to this time, so films start sooner. */
    private static volatile long warmUntil;
    private static volatile Rule warmRule;
    private static final long WARM_MS = 10 * 60_000;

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
            } else {
                TorrentLink link = TorrentLink.parse(url);
                if (link == null) throw new Failed("That isn't a torrent link.");
                if (old != null) close(old);
                p = new Play(url, link, root, System.currentTimeMillis() + "-" + ++count, owner, rule);
                current = p;
                exec.execute(() -> add(p));
            }
        }
        long since = System.currentTimeMillis();
        while (true) {
            check(p);
            if (p.ready) return p;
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
            if (!rule.patient() && System.currentTimeMillis() - since > FIND_MS) throw new Failed("Nobody is sharing this torrent right now.");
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
        if (p.roll != null) {
            awaitSection(p, piece);
            return end - abs;
        }
        try {
            focus(p, piece);
            for (int i = 0; ; i++) {
                check(p);
                sayWaiting(p, piece, i);
                widen(p);
                if (p.handle.havePiece(piece)) return end - abs;
                TorrentStatus s = p.handle.status();
                note(p, s);
                if (s.errorCode().isError()) throw new Failed("Torrent error: " + s.errorCode().getMessage());
                sleep(80); // however long it takes: giving up would throw away what's here
            }
        } catch (RuntimeException e) {
            throw gone(p, e);
        }
    }

    /** For the log: every 10 s or so, what the player is held up by. */
    private static void sayWaiting(Play p, int piece, int turn) {
        if (turn == 0 || turn % 120 != 0) return;
        AppLog.i("torrent", "waiting for piece " + (piece - p.firstPiece + 1) + " of " + (p.lastPiece - p.firstPiece + 1)
                + (p.roll != null ? " (in sections)" : "") + ": " + p.peers + " devices, " + (p.rate >> 10) + " KB/s, "
                + (p.bytes >> 20) + " MB so far");
    }

    private static void awaitSection(Play p, int piece) throws IOException {
        for (int i = 0; ; i++) {
            check(p);
            sayWaiting(p, piece, i);
            try {
                synchronized (p) {
                    if (p.closed) continue;
                    if (p.roll.file(piece) != null) return;
                    TorrentStatus s = p.handle.status();
                    note(p, s);
                    if (s.errorCode().isError()) throw new Failed("Torrent error: " + s.errorCode().getMessage());
                }
            } catch (RuntimeException e) {
                throw gone(p, e);
            }
            if (i % 3 == 0) exec.execute(() -> step(p));
            sleep(80);
        }
    }

    /** The file to read byte {@code pos} of the film from, once {@link #await} has said it's here. */
    static File file(Play p, long pos) throws IOException {
        if (p.roll == null) return p.file;
        synchronized (p) {
            File f = p.roll.file((int) ((p.offset + pos) / p.pieceLength));
            if (f == null) throw new IOException("That part of the film was deleted");
            return f;
        }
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
        long quiet = (System.currentTimeMillis() - p.dataAt) / 1000;
        String wait = quiet < 30 ? "" : "\nNothing has arrived for " + quiet + " s. Still trying. You can pick another link in the menu.";
        if (p.peers == 0) return "Looking for devices that have this film…" + wait;
        return (p.percent >= 0 && p.percent < 100 ? "Loading ahead so it plays without stopping: " + p.percent + "%\n" : "") + "From " + p.peers + (p.peers == 1 ? " device" : " devices") + " · "
                + String.format(java.util.Locale.US, "%.1f MB/s", p.rate / 1048576f)
                + (p.perSecond > 0 ? String.format(java.util.Locale.US, " (the film needs %.1f)", p.perSecond / 1048576f) : "") + wait;
    }

    /**
     * Is enough of the film here to play on without stopping? Asked by the player before it starts, and
     * again after it had to stop.
     *
     * @param durationMs the film's length, or 0 when it isn't known
     * @param bufferedMs what the player itself has in memory
     */
    static boolean enough(Object owner, long durationMs, long bufferedMs, boolean again) {
        Play p = current;
        if (p == null || p.owner != owner || p.closed || p.size <= 0) return true;
        long perSecond = durationMs > 0 ? Math.max(1, p.size * 1000 / durationMs) : 500_000;
        p.perSecond = durationMs > 0 ? perSecond : 0;
        long need = TorrentPick.secondsAhead(p.rate, perSecond, again);
        long have = bufferedMs / 1000 + p.here / perSecond;
        boolean ok = p.filled || have >= need;
        p.percent = ok ? -1 : (int) Math.min(99, have * 100 / need);
        return ok;
    }

    /** Deletes what a crash or a force stop left behind. */
    static void cleanUp(java.util.concurrent.Callable<List<File>> roots) {
        exec.execute(() -> {
            try {
                for (File root : roots.call()) {
                    File[] left = root.listFiles();
                    Play p = current;
                    if (left != null) for (File f : left) if (p == null || !f.equals(p.dir)) delete(f);
                }
            } catch (Exception e) {
                AppLog.w("torrent", "couldn't clean up: " + e.getMessage());
            }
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
        long now = System.currentTimeMillis(), got = s.totalPayloadDownload();
        if (got != p.bytes) {
            p.bytes = got;
            p.dataAt = now;
        }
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
            // a copy: the engine's own is gone once the torrent is closed
            TorrentInfo info = new TorrentInfo(new org.libtorrent4j.swig.torrent_info(h.torrentFile().swig()));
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
            p.offset = files.fileOffset(f);
            p.pieceLength = info.pieceLength();
            boolean fits = fits(p, p.dir.getParentFile(), p.size);
            for (int i = 0; !fits && deleting.get() > 0 && i < ROOM_TRIES; i++) {
                check(p);
                sleep(500);
                fits = fits(p, p.dir.getParentFile(), p.size);
            }
            p.pieces = info.numPieces();
            p.firstPiece = (int) (p.offset / p.pieceLength);
            p.lastPiece = (int) ((p.offset + p.size - 1) / p.pieceLength);
            p.file = new File(p.saveDir, names.get(f));
            long section = 0;
            if (!fits) {
                File root = p.dir.getParentFile();
                if (!p.rule.gaps(existing(root))) throw p.failed = noRoom(p, p.size); // (add() chose one where it works, if any)
                section = TorrentRoll.sectionBytes(p.rule.free(existing(root)) - SPARE_BYTES, p.pieceLength);
                if (section == 0) throw p.failed = noRoom(p, p.size);
                p.rule.makeRoom(existing(root), section * 5 / 2 + SPARE_BYTES);
            }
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
            if (section > 0) {
                TorrentRoll roll = new TorrentRoll(p, info, names.get(f), section);
                roll.begin(p.firstPiece);
                p.roll = roll;
                AppLog.i("torrent", "too big to keep whole: in sections of " + (section >> 20) + " MB");
            }
            p.ready = true;
            AppLog.i("torrent", "file " + (f + 1) + " of " + names.size() + ", " + (p.size >> 20) + " MB, pieces of "
                    + (p.pieceLength >> 10) + " KB");
        }
    }

    private static File existing(File at) {
        while (at != null && !at.exists()) at = at.getParentFile();
        return at == null ? new File("/") : at;
    }

    /** Is there room for the whole film? Clears what's in the way if so. */
    private static boolean fits(Play p, File root, long bytes) {
        File at = existing(root);
        if (p.rule.free(at) - SPARE_BYTES < bytes) return false;
        p.rule.makeRoom(at, bytes + SPARE_BYTES);
        return true;
    }

    private static Failed noRoom(Play p, long bytes) {
        long free = p.rule.free(existing(p.dir.getParentFile()));
        return new Failed(String.format(java.util.Locale.US,
                "This version is %.1f GB, and the storage on this device has only %.1f GB free. Pick a smaller one, or free up "
                        + "space: with about %.1f GB free any size plays.",
                bytes / 1e9, free / 1e9, (TorrentRoll.leastRoom() + SPARE_BYTES) / 1e9));
    }

    /**
     * Hurries the pieces from {@code piece} on. After a start or a jump only what's needed to play is asked
     * for (see {@link #widen}): anything else would share the connection with it and hold it up.
     */
    static void focus(Play p, int piece) {
        synchronized (p) {
            if (piece == p.focus) return;
            TorrentHandle h = p.handle;
            int to = (int) Math.min(p.lastPiece, piece + Math.max(2, aheadBytes / p.pieceLength));
            boolean jumped = p.focus < 0 || piece < p.focus || piece > p.aheadTo;
            int hurry = (int) Math.min(to, piece + Math.max(1, URGENT_BYTES / p.pieceLength));
            p.focus = piece;
            p.aheadTo = to;
            p.missing = piece;
            if (jumped) {
                h.clearPieceDeadlines();
                p.startTo = (int) Math.min(to, piece + Math.max(1, START_BYTES / p.pieceLength));
                if (startCame(p)) p.startTo = -1;
                prioritize(p);
            } else if (p.startTo < 0) {
                grade(p);
            }
            pace(p);
            for (int i = piece; i <= hurry; i++) if (!h.havePiece(i)) h.setPieceDeadline(i, (i - piece) * 250);
        }
    }

    /** Call with the lock on {@code p} held. */
    private static void prioritize(Play p) {
        boolean starting = p.startTo >= 0;
        Priority[] all = new Priority[p.pieces];
        java.util.Arrays.fill(all, Priority.IGNORE);
        for (int i = p.firstPiece; i <= p.lastPiece; i++) {
            // (never nothing for the rest: a download that has all it wants looks finished, the others hang up on it,
            // and it takes a while to be connected again)
            if (starting) all[i] = i >= p.focus && i <= p.startTo ? Priority.TOP_PRIORITY : Priority.LOW;
            else all[i] = i >= p.focus && i <= p.aheadTo ? Priority.DEFAULT : Priority.LOW;
        }
        // many files keep their index at the end, and need it before they can start
        all[p.firstPiece] = Priority.TOP_PRIORITY;
        for (int i = Math.max(p.firstPiece, p.lastPiece - tail(p)); i <= p.lastPiece; i++) all[i] = Priority.TOP_PRIORITY;
        p.handle.prioritizePieces(all);
        p.asked = all;
        if (!starting) grade(p);
    }

    /** The nearer to the player, the sooner: in no order, the next minutes would be full of holes. */
    private static void grade(Play p) {
        for (int i = p.focus; i <= p.aheadTo; i++) {
            long far = (long) (i - p.focus) * p.pieceLength;
            Priority want = far < URGENT_BYTES ? Priority.TOP_PRIORITY : far < 3 * URGENT_BYTES ? Priority.SIX
                    : far < 6 * URGENT_BYTES ? Priority.FIVE : Priority.DEFAULT;
            if (p.asked[i].swig() >= want.swig()) continue;
            p.asked[i] = want;
            if (!p.handle.havePiece(i)) p.handle.piecePriority(i, want);
        }
    }

    private static boolean startCame(Play p) {
        int want = p.startTo - p.focus + 1, have = 0;
        for (int i = p.focus; i <= p.startTo; i++) if (p.handle.havePiece(i)) have++;
        return have * 2 >= want || p.handle.havePiece(p.focus);
    }

    /**
     * Asks for the rest too once the start has come, or half of it: the others hang up on a downloader that has
     * all it wants (see {@link #TRICKLE}).
     */
    private static void widen(Play p) {
        synchronized (p) {
            if (p.focus < 0 || p.startTo < 0) return;
            if (!startCame(p)) return;
            p.startTo = -1;
            prioritize(p);
        }
    }

    /** How many pieces before the last one may hold the file's index too. */
    private static int tail(Play p) {
        return (int) (INDEX_BYTES / p.pieceLength);
    }

    /** Full speed until the stretch ahead is here, then a trickle. */
    private static void pace(Play p) {
        synchronized (p) {
            if (p.focus < 0) return;
            while (p.missing <= p.aheadTo && p.handle.havePiece(p.missing)) p.missing++;
            int want = p.aheadTo - p.focus + 1, have = p.missing - p.focus;
            p.here = (long) have * p.pieceLength;
            p.filled = have >= want;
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
            note(p, p.handle.status());
            if (p.roll != null) {
                step(p);
            } else {
                widen(p);
                pace(p);
            }
            long now = System.currentTimeMillis();
            if (!p.filled && now - Math.max(p.dataAt, p.askedAt) > ASK_AGAIN_MS) { // look for others
                p.askedAt = now;
                p.handle.forceReannounce();
                p.handle.forceDHTAnnounce();
            }
            if (!p.filled && now - Math.max(p.dataAt, p.shookAt) > STUCK_MS && stuck(p)) {
                p.shookAt = now + STUCK_MS;
                AppLog.i("torrent", "nothing comes from a device that said it would: connecting again");
                p.handle.pause(); // hangs up; what has come is kept
                p.handle.resume();
            }
        } catch (RuntimeException e) {
            AppLog.w("torrent", "pace: " + e.getMessage());
        }
        exec.schedule(() -> tick(p), 500, TimeUnit.MILLISECONDS);
    }

    /** Did someone let us download, and then send nothing? A connection can hang like that for good. */
    private static boolean stuck(Play p) {
        for (org.libtorrent4j.PeerInfo i : p.handle.peerInfo()) {
            boolean interesting = (i.flags() & 1) != 0, refuses = (i.flags() & 1 << 3) != 0, late = (i.flags() & 1 << 12) != 0;
            if (interesting && !refuses && late) return true;
        }
        return false;
    }

    private static void step(Play p) {
        synchronized (p) {
            if (p.closed || p.roll == null || session == null) return;
            try {
                p.roll.step(session);
            } catch (IOException | RuntimeException e) {
                AppLog.e("torrent", "sections: " + e.getMessage());
                p.failed = new Failed("The torrent player had a problem.");
            }
        }
    }

    /** Deletes on this class's own thread, now and once more: the engine may still be writing. */
    static void deleteSoon(File f) {
        deleting.incrementAndGet();
        exec.execute(() -> delete(f));
        exec.schedule(() -> {
            delete(f);
            deleting.decrementAndGet();
        }, 2, TimeUnit.SECONDS);
    }

    private static void add(Play p) {
        if (p.closed) return;
        try {
            if (idleStop != null) idleStop.cancel(false);
            idleStop = null;
            File root = p.root != null ? p.root : p.rule.root();
            p.dir = new File(root, p.name);
            if (p.link.size > 0 && !fits(p, root, p.link.size)) {
                if (deleting.get() > 0) { // the film before this one: that happens on this thread too
                    exec.schedule(() -> add(p), 500, TimeUnit.MILLISECONDS);
                    return;
                }
                File sections = p.root != null ? p.root : p.rule.sectionsRoot();
                if (sections == null || !p.rule.gaps(existing(sections))
                        || p.rule.free(existing(sections)) - SPARE_BYTES < TorrentRoll.leastRoom()) throw noRoom(p, p.link.size);
                p.dir = new File(sections, p.name);
            }
            p.saveDir = new File(p.dir, "s0");
            if (session == null) start();
            p.saveDir.mkdirs();
            AddTorrentParams params = AddTorrentParams.parseMagnetUri(
                    p.url.replaceAll("&so=\\d+", "")); // (libtorrent would fetch that whole file; prepare() decides)
            params.setSavePath(p.saveDir.getAbsolutePath());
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
                // enough asked for ahead to keep far-away devices sending without pauses
                .setInteger(settings_pack.int_types.request_queue_time.swigValue(), 3)
                // ask every tracker at once: one at a time (the default), a dead one holds things up for up to 30 s
                .setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
                .setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
                // try many devices quickly, and give up sooner on those that don't answer
                .setBoolean(settings_pack.bool_types.smooth_connects.swigValue(), false)
                .setInteger(settings_pack.int_types.torrent_connect_boost.swigValue(), 80)
                .setInteger(settings_pack.int_types.connection_speed.swigValue(), 60)
                .setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 7)
                // more than one way into the network where devices find each other without trackers
                .setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), "dht.libtorrent.org:25401,"
                        + "router.bittorrent.com:6881,router.utorrent.com:6881,dht.transmissionbt.com:6881")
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

    /** Call with the lock held. */
    private static void close(final Play p) {
        if (p.closed) return;
        p.closed = true;
        deleting.incrementAndGet();
        exec.execute(() -> {
            try {
                if (p.handle != null && session != null) session.remove(p.handle, SessionHandle.DELETE_FILES);
            } catch (RuntimeException e) {
                AppLog.w("torrent", "couldn't remove: " + e.getMessage());
            }
            if (p.dir != null) delete(p.dir);
            exec.schedule(() -> { // (the engine may still have been writing)
                deleting.decrementAndGet();
                if (p.dir != null) sureDeleted(p, 5);
            }, 2, TimeUnit.SECONDS);
            stopSoon(); // the next episode starts faster with the engine still running; otherwise it goes too
        });
    }

    /** For tests: keeps the engine's own thread from doing anything else until then. */
    static void busy(java.util.concurrent.CountDownLatch until) {
        exec.execute(() -> {
            try {
                until.await(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        });
    }

    private static void sureDeleted(Play p, int tries) {
        delete(p.dir);
        if (!p.dir.exists()) {
            AppLog.i("torrent", "film's data deleted, " + p.rule.free(existing(p.dir)) / 1_000_000 + " MB free");
        } else if (tries > 0) {
            exec.schedule(() -> sureDeleted(p, tries - 1), 3, TimeUnit.SECONDS);
        } else {
            AppLog.w("torrent", "couldn't delete all of the film's data");
        }
    }

    /** Someone is browsing films: joins the network now, as finding the first devices takes a while. */
    static void warm(Rule rule) {
        warmRule = rule;
        warmUntil = System.currentTimeMillis() + WARM_MS;
        exec.execute(() -> {
            if (session != null || !warm()) return;
            try {
                start();
                AppLog.i("torrent", "engine ready");
                if (current == null) stopSoon();
            } catch (LinkageError | RuntimeException e) { // playing something says why
                AppLog.w("torrent", "couldn't start early: " + e.getMessage());
            }
        });
    }

    /** Home Theatre was left: the engine goes soon, unless a film is using it. */
    static void cool() {
        warmRule = null;
    }

    static boolean running() {
        return session != null;
    }

    private static boolean warm() {
        Rule rule = warmRule;
        return rule != null && System.currentTimeMillis() < warmUntil && rule.refusal() == null;
    }

    private static void stopSoon() {
        if (idleStop != null) idleStop.cancel(false);
        idleStop = exec.schedule(TorrentEngine::stopIfIdle, idleStopS, TimeUnit.SECONDS);
    }

    private static void stopIfIdle() {
        if (current != null || session == null) return;
        if (warm()) {
            stopSoon();
            return;
        }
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
