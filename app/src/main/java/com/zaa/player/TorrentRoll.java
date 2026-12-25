package com.zaa.player;

import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.ErrorCode;
import org.libtorrent4j.PeerInfo;
import org.libtorrent4j.PieceIndexBitfield;
import org.libtorrent4j.Priority;
import org.libtorrent4j.SessionHandle;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.TcpEndpoint;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.TorrentStatus;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/**
 * Plays a film that's bigger than the room for it: fetches it in sections, each into a file of its own, and deletes
 * a section once it has been watched. At most two are kept, so the room needed doesn't depend on the film's size.
 *
 * <p>A torrent can't forget a piece it has, so each section is the same torrent opened anew. What has been deleted is
 * therefore never offered to others. The files have gaps where nothing was fetched, which take no room (see
 * {@link TorrentEngine.Rule#gaps}).
 *
 * <p>Everything here is called with the lock on the {@link TorrentEngine.Play} held; what changes the torrent, on
 * the engine's own thread.
 */
final class TorrentRoll {
    private static final long BIGGEST = 400_000_000, SMALLEST = 48_000_000;
    /** Kept from the film's ends for as long as it's open: players read them again on every start. */
    private static final long HEAD_BYTES = 4L << 20, TAIL_BYTES = 8L << 20;
    private static final long NEAR_BYTES = 12L << 20, START_BYTES = 2L << 20, BACK_BYTES = 4L << 20;
    /** A player often looks somewhere for a moment only: wait this long before going there. */
    private static final long LOOK_MS = 300;

    /** A stretch of the film, in pieces: {@code from} up to, but not including, {@code to}. */
    private static final class Section {
        int from, to;
        File dir;
        BitSet have = new BitSet();
        boolean done;
        /** Pieces in its file from before it was moved somewhere else. */
        int stray;
    }

    private final TorrentEngine.Play p;
    private final TorrentInfo info;
    private final String fileName;
    private final int per, keep, head, tail;
    private final List<Section> all = new ArrayList<>();
    /** The one the torrent is fetching now. */
    private Section cur;
    private final File endsDir;
    private final BitSet ends = new BitSet();
    private final java.util.LinkedHashSet<String> met = new java.util.LinkedHashSet<>();
    private int at = -1, askedAt = -1, waitingFor = -1;
    private long waitingSince;
    private int count;
    boolean paused;

    /** Bytes a section may have when {@code room} is free, or 0 when that's too little. */
    static long sectionBytes(long room, long pieceLength) {
        long ends = pieces(HEAD_BYTES, pieceLength) + pieces(TAIL_BYTES, pieceLength) + 1;
        // two sections, half of one that may be moved, and the ends twice
        long each = Math.min(BIGGEST, (long) ((room - 2 * ends * pieceLength) / 2.5));
        each -= each % pieceLength;
        return each >= SMALLEST && each >= 4 * pieceLength ? each : 0;
    }

    /** The room {@link #sectionBytes} needs at least, when pieces are of the usual sizes. */
    static long leastRoom() {
        return (long) (SMALLEST * 2.5) + 60_000_000;
    }

    private static long pieces(long bytes, long pieceLength) {
        return Math.max(1, (bytes + pieceLength - 1) / pieceLength);
    }

    /** Takes over the torrent in {@code p}, whose file list is known and which has {@code p.saveDir} to itself. */
    TorrentRoll(TorrentEngine.Play p, TorrentInfo info, String fileName, long sectionBytes) {
        this.p = p;
        this.info = info;
        this.fileName = fileName;
        per = (int) (sectionBytes / p.pieceLength);
        keep = Math.max(1, per / 8);
        head = (int) pieces(HEAD_BYTES, p.pieceLength);
        tail = (int) pieces(TAIL_BYTES, p.pieceLength);
        endsDir = new File(p.dir, "ends");
    }

    // ---------------------------------------------------------------- for the reader

    /** The player is at {@code piece}. Returns the file to read it from, or null while it isn't here. */
    File file(int piece) {
        if (piece != at) {
            boolean jumped = piece < at || piece > at + near();
            at = piece;
            if (wanted(at)) {
                // what was in a hurry before the jump would still go first
                if (jumped) p.handle.clearPieceDeadlines();
                if (jumped || at < askedAt || at >= askedAt + Math.max(1, near() / 2)) ask();
                hurry();
            }
        }
        File dir = dirOf(piece);
        if (dir == null && wanted(piece) && p.handle.havePiece(piece)) {
            cur.have.set(piece);
            dir = cur.dir;
        }
        return dir == null ? null : new File(dir, fileName);
    }

    private File dirOf(int piece) {
        for (Section s : all) if (s.have.get(piece)) return s.dir;
        return ends.get(piece) ? endsDir : null;
    }

    private Section around(int piece) {
        for (Section s : all) if (piece >= s.from && piece < s.to) return s;
        return null;
    }

    private boolean isEnd(int piece) {
        return piece >= p.firstPiece && piece < p.firstPiece + head || piece > p.lastPiece - tail && piece <= p.lastPiece;
    }

    /** Is the torrent fetching this one? */
    private boolean wanted(int piece) {
        return piece >= cur.from && piece < cur.to || isEnd(piece) && !ends.get(piece);
    }

    /** How many pieces after the player's are in a hurry. */
    private int near() {
        return (int) Math.max(1, NEAR_BYTES / p.pieceLength);
    }

    /** The next few seconds first. */
    private void hurry() {
        if (!wanted(at)) return;
        int to = Math.min(p.lastPiece, at + near());
        for (int i = at; i <= to && wanted(i); i++) {
            if (!cur.have.get(i)) p.handle.setPieceDeadline(i, (i - at) * 250);
        }
    }

    // ---------------------------------------------------------------- on the engine's thread

    /** Looks at what has come, and goes on to the next section when it's time. */
    void step(SessionManager session) throws IOException {
        if (paused) return;
        PieceIndexBitfield got = p.handle.status(org.libtorrent4j.swig.torrent_handle.query_pieces).pieces(); // (left out unless asked for)
        int n = got.size();
        for (int i = cur.from; i < cur.to; i++) if (i < n && got.getBit(i)) cur.have.set(i);
        for (int i = p.firstPiece; i <= p.lastPiece; i = i == p.firstPiece + head - 1 ? Math.max(i + 1, p.lastPiece - tail + 1) : i + 1) {
            if (i < n && got.getBit(i)) cur.have.set(i);
        }
        // what's behind the player isn't worth waiting for
        cur.done = cur.have.nextClearBit(at < cur.to ? Math.max(cur.from, at) : cur.from) >= cur.to;
        meet();
        Section here = around(at);
        if (dirOf(at) == null && !wanted(at)) { // (in no section, or in a gap of one that isn't being fetched)
            long now = System.currentTimeMillis();
            if (waitingFor != at) {
                waitingFor = at;
                waitingSince = now;
            }
            if (now - waitingSince >= LOOK_MS) goTo(session, at);
        } else if (here != null && here.done && here.to <= p.lastPiece && around(here.to) == null) {
            Section before = here.from > p.firstPiece ? around(here.from - 1) : null;
            if (before == null || at >= here.from + keep) {
                for (Section s : new ArrayList<>(all)) if (s != here) drop(s);
                AppLog.i("torrent", "next section, from piece " + here.to);
                open(session, here.to);
            }
        }
        int to = at;
        while (to <= p.lastPiece && dirOf(to) != null) to++;
        Section last = around(Math.max(at, to - 1));
        p.here = (long) (to - at) * p.pieceLength;
        // that's all for now: the end, or the next section has to wait for this one to be watched
        p.filled = to > p.lastPiece || to > at && last != null && to == last.to && around(to) == null;
    }

    private void goTo(SessionManager session, int piece) throws IOException {
        int from = (int) Math.max(p.firstPiece, piece - Math.max(1, BACK_BYTES / p.pieceLength));
        int had = cur.have.cardinality() + cur.stray;
        TorrentStatus now = p.handle.status();
        // hardly anything in it: the same torrent can go there, if it's still connected (see priorities())
        if (now.numPeers() > 0 && !now.isFinished() && had * 2 <= per) {
            for (Section s : new ArrayList<>(all)) if (s != cur) drop(s);
            keepEnds(cur);
            cur.stray = had;
            cur.have.clear();
            place(cur, from);
            p.handle.clearPieceDeadlines();
            ask();
            hurry();
            return;
        }
        for (Section s : new ArrayList<>(all)) drop(s);
        AppLog.i("torrent", "new section, from piece " + from);
        open(session, from);
        hurry();
    }

    private void place(Section s, int from) {
        s.from = from;
        s.to = Math.min(p.lastPiece + 1, from + per);
        s.done = false;
    }

    /** The first section uses the torrent that's already open. */
    void begin(int piece) {
        cur = new Section();
        cur.dir = p.saveDir;
        place(cur, piece);
        all.add(cur);
        at = piece;
        ask();
        p.handle.setDownloadLimit(0);
        hurry();
    }

    private void open(SessionManager session, int from) throws IOException {
        meet();
        session.remove(p.handle); // its files stay: they're still being watched
        Section s = new Section();
        s.dir = new File(p.dir, "s" + ++count);
        s.dir.mkdirs();
        place(s, from);
        cur = s;
        AddTorrentParams params = AddTorrentParams.parseMagnetUri(p.url.replaceAll("&so=\\d+", ""));
        List<TcpEndpoint> known = new ArrayList<>(params.peers());
        for (String ip : met) {
            int colon = ip.lastIndexOf(':');
            known.add(new TcpEndpoint(ip.substring(0, colon).replace("[", "").replace("]", ""), Integer.parseInt(ip.substring(colon + 1))));
        }
        params.setTorrentInfo(info);
        params.setTrackers(p.link.trackers);
        params.peers(known);
        params.setSavePath(s.dir.getAbsolutePath());
        params.setFlags(TorrentFlags.APPLY_IP_FILTER);
        params.piecePriorities(priorities());
        ErrorCode ec = new ErrorCode(new org.libtorrent4j.swig.error_code());
        TorrentHandle h = new SessionHandle(session.swig()).addTorrent(params, ec);
        if (ec.isError() || h == null || !h.isValid()) throw new IOException("couldn't open a section: " + ec.getMessage());
        p.handle = h;
        all.add(s);
    }

    /**
     * Remembers who shares the film, so the next section starts at once. Only those the torrent reached itself: the
     * address of one that came to us isn't where it can be reached.
     */
    private void meet() {
        try {
            for (PeerInfo i : p.handle.peerInfo()) {
                String ip = i.ip().replaceFirst("^\\w+://", "");
                if ((i.flags() & 1 << 5) == 0 || i.totalDownload() == 0 || !ip.matches("[\\[\\]0-9a-fA-F.:]+:\\d+")) continue;
                met.remove(ip); // (the latest are kept)
                met.add(ip);
            }
            for (java.util.Iterator<String> i = met.iterator(); met.size() > 100; i.remove()) i.next();
        } catch (RuntimeException e) { // they'll be found again, only slower
            AppLog.w("torrent", "couldn't note the devices: " + e.getMessage());
        }
    }

    private void ask() {
        askedAt = at;
        p.handle.prioritizePieces(priorities());
    }

    private Priority[] priorities() {
        Priority[] out = new Priority[p.pieces];
        java.util.Arrays.fill(out, Priority.IGNORE);
        int near = Math.max(at < cur.to ? at : cur.from, cur.from);
        // all of it, the nearest first: the others hang up on a downloader that has what it wants
        for (int i = cur.from; i < cur.to; i++) {
            long far = (long) (i - near) * p.pieceLength;
            out[i] = far < 0 ? Priority.LOW : far < START_BYTES ? Priority.TOP_PRIORITY : far < 2 * NEAR_BYTES
                    ? Priority.SIX : far < 6 * NEAR_BYTES ? Priority.FIVE : Priority.DEFAULT;
        }
        for (int i = 0; i < p.pieces; i++) {
            if (!isEnd(i) || ends.get(i)) continue;
            // the film's very start and end are needed before it can play
            boolean first = i == p.firstPiece || (long) (p.lastPiece - i) * p.pieceLength < START_BYTES;
            if (first || i >= at && (long) (i - at) * p.pieceLength < START_BYTES) out[i] = Priority.TOP_PRIORITY;
            else if (out[i] == Priority.IGNORE) out[i] = Priority.LOW;
        }
        return out;
    }

    private void drop(Section s) {
        keepEnds(s);
        all.remove(s);
        TorrentEngine.deleteSoon(s.dir);
    }

    /** Copies what {@code s} has of the film's ends to where they stay. */
    private void keepEnds(Section s) {
        byte[] b = null;
        for (int i = s.have.nextSetBit(0); i >= 0; i = s.have.nextSetBit(i + 1)) {
            if (!isEnd(i) || ends.get(i)) continue;
            if (b == null) b = new byte[p.pieceLength];
            long from = Math.max(0, (long) i * p.pieceLength - p.offset);
            int n = (int) (Math.min(p.size, (i + 1L) * p.pieceLength - p.offset) - from);
            File to = new File(endsDir, fileName);
            to.getParentFile().mkdirs();
            try (RandomAccessFile in = new RandomAccessFile(new File(s.dir, fileName), "r");
                 RandomAccessFile out = new RandomAccessFile(to, "rw")) {
                in.seek(from);
                in.readFully(b, 0, n);
                out.seek(from);
                out.write(b, 0, n);
                ends.set(i);
            } catch (IOException e) { // fetched again when needed
                AppLog.w("torrent", "couldn't keep a piece: " + e.getMessage());
            }
        }
    }
}
