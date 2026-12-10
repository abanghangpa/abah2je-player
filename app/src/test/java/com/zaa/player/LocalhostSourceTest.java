package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Local sources end to end: a tiny web server on 127.0.0.1 stands in for the local stream app
 * that serves links like ip7's "http://localhost/ch/559148_", and the app's own probe and
 * fetch stack must play them — with and without internet, which the JVM never has here.
 */
public class LocalhostSourceTest {

    private static final Map<String, String> HEADERS =
            Collections.singletonMap("User-Agent", StreamHeaders.PLAYER_UA);

    private HttpServer server;
    private String base;

    @Before
    public void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/ch/559148_", ex -> send(ex, "application/vnd.apple.mpegurl",
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720\nvariant.m3u8\n"));
        server.createContext("/ch/variant.m3u8", ex -> send(ex, "application/vnd.apple.mpegurl",
                "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nseg1.ts\n"));
        byte[] ts = new byte[376]; // two MPEG-TS packets
        ts[0] = 0x47;
        ts[188] = 0x47;
        server.createContext("/ch/seg1.ts", ex -> sendBytes(ex, "video/mp2t", ts));
        server.createContext("/playlist.m3u", ex -> send(ex, "audio/x-mpegurl",
                "#EXTM3U\n#EXTINF:-1,Local\nhttp://localhost/ch/559148_\n"));
        server.start();
        base = "http://localhost:" + server.getAddress().getPort();
    }

    @After
    public void stop() {
        server.stop(0);
    }

    private static void send(HttpExchange ex, String type, String body) throws IOException {
        sendBytes(ex, type, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(HttpExchange ex, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(200, body.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
        }
    }

    // ── the channel check plays a localhost link ──

    @Test
    public void probePlaysLocalhostChannel() {
        assertEquals(StreamProbe.ONLINE, StreamProbe.check(base + "/ch/559148_", HEADERS));
    }

    @Test
    public void probePlaysLoopbackIpToo() {
        assertEquals(StreamProbe.ONLINE,
                StreamProbe.check("http://127.0.0.1:" + server.getAddress().getPort() + "/ch/559148_", HEADERS));
    }

    @Test
    public void probeIsOfflineWhenNothingServesTheLink() {
        // the local stream app isn't running: port 1 refuses connections at once
        assertEquals(StreamProbe.OFFLINE, StreamProbe.check("http://localhost:1/ch/1", HEADERS));
    }

    @Test
    public void probeIsOfflineWhenLocalServerSendsAWebPage() {
        server.createContext("/ch/page", ex -> send(ex, "text/html", "<html><body>login</body></html>"));
        assertEquals(StreamProbe.OFFLINE, StreamProbe.check(base + "/ch/page", HEADERS));
    }

    // ── the app's download stack (playlists from localhost too) ──

    @Test
    public void appFetchStackReachesLocalhost() throws Exception {
        Http.Fetched f = Http.getIfChanged(base + "/playlist.m3u", "test-ua", null);
        assertFalse(f.notModified);
        String text = new String(f.body, StandardCharsets.UTF_8);
        assertTrue(text.startsWith("#EXTM3U"));
        assertTrue(text.contains("http://localhost/ch/559148_"));
    }

    // ── sniffing what a local server sent ──

    @Test
    public void sniffReadsLocalHls() {
        byte[] b = "#EXTM3U\n#EXT-X-VERSION:3\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(StreamSniff.HLS, StreamSniff.kind(b, b.length));
    }

    // ── DNS never mangles local names ──

    @Test
    public void safeDnsKeepsLocalhostLocal() throws Exception {
        assertFalse(SafeDns.isPublicName("localhost"));
        assertFalse(SafeDns.INSTANCE.avoidSystemDns("localhost"));
        assertFalse(SafeDns.INSTANCE.lookup("localhost").isEmpty());
        for (java.net.InetAddress a : SafeDns.INSTANCE.lookup("localhost")) {
            assertTrue(a.isLoopbackAddress());
        }
    }
}
