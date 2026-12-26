package com.zaa.player;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.ErrorCode;
import org.libtorrent4j.SessionHandle;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.swig.settings_pack;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/** Plays a real torrent, shared by a second engine on this machine. */
public class TorrentTest {
    private static boolean engine;

    @Rule public final TemporaryFolder tmp = new TemporaryFolder();
    private final Object owner = new Object();
    private SessionManager sharer;
    private volatile String refusal;

    @BeforeClass
    public static void loadEngine() throws Exception {
        if (!System.getProperty("os.name").equals("Linux") || !System.getProperty("os.arch").equals("amd64")) return;
        File so = File.createTempFile("torrent4j", ".so");
        so.deleteOnExit();
        try (InputStream in = TorrentTest.class.getResourceAsStream("/lib/x86_64/libtorrent4j.so");
             FileOutputStream out = new FileOutputStream(so)) {
            byte[] b = new byte[1 << 16];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
        }
        System.setProperty("libtorrent4j.jni.path", so.getAbsolutePath());
        TorrentEngine.idleStopS = 2;
        engine = true;
    }

    @After
    public void stop() {
        TorrentEngine.release(owner);
        if (sharer != null) sharer.stop();
    }

    @Test
    public void picksTheRightFile() {
        List<String> names = Arrays.asList("Show/Show.S01E01.mkv", "Show/show.s1e02.mkv", "Show/Extras.mkv", "Show/info.txt");
        List<Long> sizes = Arrays.asList(10L, 9L, 50L, 99L);
        TorrentLink l = new TorrentLink();
        assertEquals(2, l.pick(names, sizes)); // the biggest video
        l.title = "Show S01E02 · Pilot";
        assertEquals(1, l.pick(names, sizes));
        l.fileName = "show.s01e01.MKV";
        assertEquals(0, l.pick(names, sizes));
        l.file = 2;
        assertEquals(2, l.pick(names, sizes));
        l.file = 7; // not in this torrent
        assertEquals(0, l.pick(names, sizes));
        assertEquals(-1, new TorrentLink().pick(Arrays.asList("a.exe"), Arrays.asList(5L)));
        assertNull(TorrentLink.parse("magnet:?xt=urn:btih:nothash"));
        assertNull(TorrentLink.parse("https://h/1.mkv"));
    }

    /** Shares film.mkv (first and last of its pieces with other files) and returns its magnet link. */
    private String share(byte[] film) throws Exception {
        File dir = tmp.newFolder("shared", "Pack");
        byte[] meta = torrent(dir, new String[]{"a-other.mkv", "film.mkv", "z-other.mkv"},
                random(12_000_001, 1), film, random(30_000_003, 2)); // the last one is no part of the film, either
        TorrentInfo info = new TorrentInfo(meta);
        sharer = new SessionManager(false);
        SettingsPack s = new SettingsPack()
                .setString(settings_pack.string_types.listen_interfaces.swigValue(), "127.0.0.1:0");
        s.setEnableDht(false);
        SessionParams params = new SessionParams(s);
        params.setPosixDiskIO();
        sharer.start(params);
        AddTorrentParams p = new AddTorrentParams();
        p.setTorrentInfo(info);
        p.setSavePath(dir.getParent());
        p.setFlags(TorrentFlags.APPLY_IP_FILTER);
        ErrorCode ec = new ErrorCode(new org.libtorrent4j.swig.error_code());
        org.libtorrent4j.TorrentHandle h = new SessionHandle(sharer.swig()).addTorrent(p, ec);
        assertFalse(ec.getMessage(), ec.isError());
        for (int i = 0; i < 300 && !h.status().isSeeding(); i++) Thread.sleep(100); // it checks its files first
        assertTrue(h.status().isSeeding());
        h.setUploadLimit(12 << 20);
        int port = 0;
        for (int i = 0; i < 50 && (port = new SessionHandle(sharer.swig()).getListenPort()) == 0; i++) Thread.sleep(100);
        TorrentLink l = new TorrentLink();
        l.hash = info.infoHash().toHex();
        l.fileName = "film.mkv";
        return l.url() + "&x.pe=127.0.0.1:" + port;
    }

    /** Writes the files and describes them (by hand: libtorrent's own maker maps files, see TorrentEngine.start). */
    private static byte[] torrent(File dir, String[] names, byte[]... files) throws Exception {
        ByteArrayOutputStream hashes = new ByteArrayOutputStream(), out = new ByteArrayOutputStream();
        MessageDigest sha = MessageDigest.getInstance("SHA-1");
        int inPiece = 0;
        StringBuilder list = new StringBuilder();
        for (int i = 0; i < files.length; i++) {
            Files.write(new File(dir, names[i]).toPath(), files[i]);
            for (int at = 0; at < files[i].length; ) { // pieces run on from one file into the next
                int n = Math.min((1 << 20) - inPiece, files[i].length - at);
                sha.update(files[i], at, n);
                at += n;
                inPiece += n;
                if (inPiece == 1 << 20 || i == files.length - 1 && at == files[i].length) {
                    hashes.write(sha.digest());
                    inPiece = 0;
                }
            }
            list.append("d6:lengthi").append(files[i].length).append("e4:pathl").append(names[i].length()).append(':')
                    .append(names[i]).append("ee");
        }
        out.write(("d4:infod5:filesl" + list + "e4:name4:Pack12:piece lengthi1048576e6:pieces" + hashes.size() + ":")
                .getBytes(StandardCharsets.UTF_8));
        out.write(hashes.toByteArray());
        out.write("ee".getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static byte[] random(int size, long seed) {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        return b;
    }

    /** What the player does: waits for bytes, then reads them from the file. */
    private static byte[] read(TorrentEngine.Play p, long pos, int length) throws IOException {
        byte[] out = new byte[length];
        for (int got = 0; got < length; ) {
            int n = (int) Math.min(length - got, TorrentEngine.await(p, pos + got));
            try (RandomAccessFile in = new RandomAccessFile(TorrentEngine.file(p, pos + got), "r")) {
                in.seek(pos + got);
                in.readFully(out, got, n);
            }
            got += n;
        }
        return out;
    }

    @Test(timeout = 120_000)
    public void playsSeeksAndCleansUp() throws Exception {
        assumeTrue(engine);
        TorrentEngine.aheadBytes = 16 << 20;
        byte[] film = random(120_000_007, 3);
        String url = share(film);
        File root = tmp.newFolder("cache");
        TorrentEngine.Play p = TorrentEngine.open(root, owner, url, () -> refusal);
        assertEquals("film.mkv", p.file.getName());
        assertEquals(film.length, p.size);

        // the start, the very end (where an index often is), then a jump back to the middle
        assertArrayEquals(Arrays.copyOfRange(film, 0, 3_000_000), read(p, 0, 3_000_000));
        assertArrayEquals(Arrays.copyOfRange(film, film.length - 70_000, film.length), read(p, film.length - 70_000, 70_000));
        assertArrayEquals(Arrays.copyOfRange(film, 20_000_000, 24_000_000), read(p, 20_000_000, 4_000_000));

        // a stretch ahead is fetched, then only a trickle, and nothing of the other films
        for (int i = 0; i < 200 && p.handle.getDownloadLimit() <= 0; i++) Thread.sleep(100);
        assertTrue(p.handle.havePiece((int) ((p.offset + 38_000_000) >> 20)));
        long before = -1, now = p.handle.status().totalPayloadDownload();
        for (int i = 0; i < 15 && now - before > 1_000_000; i++) { // what was already asked for still comes
            Thread.sleep(1000);
            before = now;
            now = p.handle.status().totalPayloadDownload();
        }
        assertTrue("only a trickle", now - before <= 1_000_000);
        assertFalse("stopped hurrying before the end", p.handle.status().isFinished());
        assertTrue("still connected", p.handle.status().numPeers() > 0);
        int others = 0, all = 0; // (a few can slip in before the file list has been read)
        for (int i = 0; i < p.pieces; i++) {
            if (i >= p.firstPiece && i <= p.lastPiece) continue;
            all++;
            if (p.handle.havePiece(i)) others++;
        }
        assertTrue(others + " pieces of other films, of " + all, others <= all / 4);

        // asked for again: the same download goes on
        assertTrue(p == TorrentEngine.open(root, owner, url, () -> refusal));
        for (int at = 0; at < film.length; at += 10_000_000) {
            int n = Math.min(10_000_000, film.length - at);
            assertArrayEquals(Arrays.copyOfRange(film, at, at + n), read(p, at, n));
        }
        assertTrue(TorrentEngine.progress(owner), TorrentEngine.progress(owner).contains("device"));

        // off Wi-Fi: stops at once
        refusal = "Wi-Fi only";
        try {
            TorrentEngine.await(p, 0);
            fail();
        } catch (TorrentEngine.Failed e) {
            assertEquals("Wi-Fi only", e.getMessage());
        }
        refusal = null;
        for (int i = 0; i < 100 && root.list().length > 0; i++) Thread.sleep(100);
        assertEquals("nothing is left on disk", 0, root.list().length);
    }

    @Test(timeout = 60_000)
    public void anotherFilmReplacesTheFirst() throws Exception {
        assumeTrue(engine);
        byte[] film = random(5_000_000, 4);
        String url = share(film);
        File root = tmp.newFolder("cache");
        TorrentEngine.Play first = TorrentEngine.open(root, owner, url, () -> null);
        TorrentEngine.Play second = TorrentEngine.open(root, owner, url + "&x=2", () -> null); // same torrent, opened anew
        assertTrue(first.closed);
        assertArrayEquals(film, read(second, 0, film.length));
        TorrentEngine.release(new Object()); // an old player screen closing late
        assertFalse(second.closed);
    }

    /** The Home button: what was fetched goes at once, with the app still running, and coming back plays again. */
    @Test(timeout = 60_000)
    public void leavingDeletesAtOnce() throws Exception {
        assumeTrue(engine);
        byte[] film = random(30_000_000, 5);
        String url = share(film);
        File root = tmp.newFolder("cache");
        TorrentEngine.Play p = TorrentEngine.open(root, owner, url, () -> null);
        assertArrayEquals(Arrays.copyOf(film, 20_000_000), read(p, 0, 20_000_000));
        assertTrue(taken(root) >= 20_000_000);
        TorrentEngine.release(owner);
        long left = System.currentTimeMillis();
        while (root.list().length > 0 && System.currentTimeMillis() - left < 10_000) Thread.sleep(50);
        long took = System.currentTimeMillis() - left;
        assertTrue("took " + took + " ms", took < 4_000);
        TorrentEngine.Play again = TorrentEngine.open(root, owner, url, () -> null);
        assertTrue(again != p);
        assertArrayEquals(film, read(again, 0, film.length));
        TorrentEngine.release(owner);
    }

    @Test(timeout = 60_000)
    public void startsEarlyWhileBrowsing() throws Exception {
        assumeTrue(engine);
        for (int i = 0; i < 400 && TorrentEngine.running(); i++) Thread.sleep(100); // an earlier test's
        TorrentEngine.warm(() -> "Wi-Fi only");
        Thread.sleep(500);
        assertFalse(TorrentEngine.running());
        TorrentEngine.warm(() -> null);
        for (int i = 0; i < 100 && !TorrentEngine.running(); i++) Thread.sleep(50);
        assertTrue(TorrentEngine.running());
        TorrentEngine.cool();
        for (int i = 0; i < 300 && TorrentEngine.running(); i++) Thread.sleep(100);
        assertFalse(TorrentEngine.running());
    }

    @Test(timeout = 20_000)
    public void tooBigForTheDevice() throws Exception {
        assumeTrue(engine);
        TorrentLink l = new TorrentLink();
        l.hash = "0123456789abcdef0123456789abcdef01234567";
        l.size = Long.MAX_VALUE / 2;
        try {
            TorrentEngine.open(tmp.newFolder("cache"), owner, l.url(), withRoom(200_000_000));
            fail();
        } catch (TorrentEngine.Failed e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Pick a smaller one"));
        }
    }

    /** The film before is only deleted a moment later, and the roomiest storage may change with it. */
    @Test(timeout = 60_000)
    public void waitsForRoomThenUsesTheRoomiest() throws Exception {
        assumeTrue(engine);
        byte[] film = random(5_000_000, 6);
        String url = share(film) + "&xl=" + film.length;
        final File small = tmp.newFolder("small"), big = tmp.newFolder("big");
        final long since = System.currentTimeMillis();
        TorrentEngine.deleteSoon(tmp.newFolder("before")); // (takes 2 s)
        TorrentEngine.Play p = TorrentEngine.open(null, owner, url, new TorrentEngine.Rule() {
            @Override
            public String refusal() {
                return null;
            }

            private boolean freed() {
                return System.currentTimeMillis() - since > 1500;
            }

            @Override
            public File root() {
                return freed() ? big : small;
            }

            @Override
            public long free(File dir) {
                return dir.equals(big) ? 1L << 40 : 0;
            }
        });
        assertArrayEquals(film, read(p, 0, film.length));
        assertEquals(0, small.list().length);
        assertEquals(1, big.list().length);
    }

    /** A busy device: the start has come before the app gets round to asking for more. The sharer mustn't hang up. */
    @Test(timeout = 50_000)
    public void staysConnectedWhenTheStartComesFirst() throws Exception {
        assumeTrue(engine);
        byte[] film = random(40_000_000, 10);
        TorrentEngine.Play p = TorrentEngine.open(tmp.newFolder("cache"), owner, share(film), () -> null);
        // the start comes before the engine gets round to asking for more
        java.util.concurrent.CountDownLatch later = new java.util.concurrent.CountDownLatch(1);
        TorrentEngine.busy(later);
        try {
            TorrentEngine.focus(p, p.firstPiece);
            for (int i = 0; i < 200 && !p.handle.havePiece(p.firstPiece); i++) Thread.sleep(100);
            assertTrue("the start is here", p.handle.havePiece(p.firstPiece));
            Thread.sleep(1_500); // and what else was asked for with it
            assertFalse("looks finished", p.handle.status().isFinished());
            assertTrue("nobody left", p.handle.status().numPeers() > 0);
        } finally {
            later.countDown();
        }
        assertArrayEquals(film, read(p, 0, film.length));
    }

    private static TorrentEngine.Rule withRoom(long bytes) {
        return new TorrentEngine.Rule() {
            @Override
            public String refusal() {
                return null;
            }

            @Override
            public long free(File dir) {
                return bytes;
            }
        };
    }

    /** What's really taken: the files have gaps. */
    private static long taken(File f) throws Exception {
        Process du = new ProcessBuilder("du", "-sk", f.getPath()).start();
        try (java.util.Scanner in = new java.util.Scanner(du.getInputStream())) {
            return in.nextLong() * 1024; // what it really takes: the files have gaps
        }
    }

    /** 260 MB with room for 200: in sections of about 50 MB, never more than two and a bit on disk. */
    @Test(timeout = 170_000)
    public void playsInSectionsWhatDoesNotFit() throws Exception {
        assumeTrue(engine);
        byte[] film = random(260_000_007, 8);
        String url = share(film);
        File root = tmp.newFolder("cache");
        TorrentEngine.Play p = TorrentEngine.open(root, owner, url, withRoom(TorrentEngine.SPARE_BYTES + 160_000_000));
        assertTrue(p.roll != null);
        final long[] most = {0};
        final boolean[] over = {false};
        Thread watch = new Thread(() -> {
            while (!over[0]) {
                try {
                    most[0] = Math.max(most[0], taken(root));
                    Thread.sleep(200);
                } catch (Exception ignored) { // being deleted
                }
            }
        });
        watch.start();
        try {
            same(film, p, 0, 100_000); // what a player does to resume: the start, the index at the end, then its place
            same(film, p, film.length - 70_000, 70_000);
            for (int at = 90_000_000; at < 150_000_000; at += 5_000_000) same(film, p, at, 5_000_000);
            // the player has enough for now: the rest of this section still comes, and the next one after it
            for (int i = 0; i < 400 && p.here < 55_000_000; i++) Thread.sleep(100);
            assertTrue("only " + p.here + " ahead", p.here >= 55_000_000);
            same(film, p, 135_000_000, 5_000_000); // a little back, and far back
            for (int at = 10_000_000; at < 65_000_000; at += 5_000_000) same(film, p, at, 5_000_000);
            same(film, p, 6_000_000, 1_000_000); // just before where that jump went
            same(film, p, 0, 100_000); // the start and the end are still here
            same(film, p, film.length - 70_000, 70_000);
            assertTrue(p == TorrentEngine.open(root, owner, url, p.rule));
            for (int at = 210_000_000; at < film.length; at += 5_000_000) same(film, p, at, Math.min(5_000_000, film.length - at));
        } finally {
            over[0] = true;
            watch.join();
        }
        assertTrue("took " + most[0], most[0] > 40_000_000 && most[0] < 175_000_000);
        TorrentEngine.release(owner);
        for (int i = 0; i < 100 && root.list().length > 0; i++) Thread.sleep(100);
        assertEquals("nothing is left on disk", 0, root.list().length);
    }

    /** What a player does first: a little of the start, then the index at the end, which mustn't wait for the rest. */
    @Test(timeout = 60_000)
    public void indexComesFirstInSections() throws Exception {
        assumeTrue(engine);
        byte[] film = random(260_000_007, 9);
        String url = share(film);
        for (org.libtorrent4j.TorrentHandle h : new SessionHandle(sharer.swig()).torrents()) h.setUploadLimit(1 << 20);
        TorrentEngine.Play p = TorrentEngine.open(tmp.newFolder("cache"), owner, url, withRoom(TorrentEngine.SPARE_BYTES + 160_000_000));
        assertTrue(p.roll != null);
        same(film, p, 0, 70_000);
        same(film, p, film.length - 2_500_000, 2_500_000);
        long got = p.handle.status().totalPayloadDownload();
        assertTrue("fetched " + got, got < 11_000_000);
    }

    private static void same(byte[] film, TorrentEngine.Play p, int at, int n) throws IOException {
        assertArrayEquals(Arrays.copyOfRange(film, at, at + n), read(p, at, n));
    }

    @Test
    public void sectionsFitTheRoom() {
        assertEquals(0, TorrentRoll.sectionBytes(100_000_000, 1 << 20));
        assertTrue(TorrentRoll.sectionBytes(TorrentRoll.leastRoom(), 1 << 20) > 0);
        long room = 1_300_000_000, each = TorrentRoll.sectionBytes(room, 4 << 20);
        assertTrue("" + each, each > 380_000_000 && each <= 400_000_000 && each % (4 << 20) == 0);
        assertEquals(0, TorrentRoll.sectionBytes(300_000_000, 32 << 20)); // pieces too big for it
    }
}
