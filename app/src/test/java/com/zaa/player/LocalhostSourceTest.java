package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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

    /** A tiny web server (Android unit tests have no com.sun.net.httpserver): path -> type + body. */
    private static final class LocalServer {
        final Map<String, String[]> types = new ConcurrentHashMap<>();
        final Map<String, byte[]> bodies = new ConcurrentHashMap<>();
        final ServerSocket socket;
        final Thread thread;

        LocalServer() throws IOException {
            socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> {
                while (!socket.isClosed()) {
                    try {
                        final Socket s = socket.accept();
                        new Thread(() -> serve(s)).start();
                    } catch (IOException e) {
                        return; // closed
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        void route(String path, String type, byte[] body) {
            types.put(path, new String[] {type});
            bodies.put(path, body);
        }

        void route(String path, String type, String body) {
            route(path, type, body.getBytes(StandardCharsets.UTF_8));
        }

        private void serve(Socket s) {
            try (Socket c = s) {
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(c.getInputStream(), StandardCharsets.ISO_8859_1));
                String line = in.readLine();
                if (line == null) return;
                String[] parts = line.split(" ");
                String method = parts.length > 0 ? parts[0] : "GET";
                String path = parts.length > 1 ? parts[1] : "/";
                int q = path.indexOf('?');
                if (q >= 0) path = path.substring(0, q);
                while ((line = in.readLine()) != null && !line.isEmpty()) {
                    // headers are not needed
                }
                byte[] body = bodies.get(path);
                String head;
                if (body == null) {
                    body = new byte[0];
                    head = "HTTP/1.1 404 Not Found\r\n";
                } else {
                    head = "HTTP/1.1 200 OK\r\nContent-Type: " + types.get(path)[0] + "\r\n";
                }
                head += "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
                OutputStream out = c.getOutputStream();
                out.write(head.getBytes(StandardCharsets.ISO_8859_1));
                if (!"HEAD".equals(method)) out.write(body);
                out.flush();
            } catch (IOException ignored) {
                // the client hung up
            }
        }

        void stop() throws IOException {
            socket.close();
        }
    }

    private LocalServer server;
    private String base;

    @Before
    public void start() throws Exception {
        server = new LocalServer();
        server.route("/ch/559148_", "application/vnd.apple.mpegurl",
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720\nvariant.m3u8\n");
        server.route("/ch/variant.m3u8", "application/vnd.apple.mpegurl",
                "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nseg1.ts\n");
        byte[] ts = new byte[376]; // two MPEG-TS packets
        ts[0] = 0x47;
        ts[188] = 0x47;
        server.route("/ch/seg1.ts", "video/mp2t", ts);
        server.route("/playlist.m3u", "audio/x-mpegurl",
                "#EXTM3U\n#EXTINF:-1,Local\nhttp://localhost/ch/559148_\n");
        base = "http://localhost:" + server.port();
    }

    @After
    public void stop() throws IOException {
        server.stop();
    }

    // ── the channel check plays a localhost link ──

    @Test
    public void probePlaysLocalhostChannel() {
        assertEquals(StreamProbe.ONLINE, StreamProbe.check(base + "/ch/559148_", HEADERS));
    }

    @Test
    public void probePlaysLoopbackIpToo() {
        assertEquals(StreamProbe.ONLINE,
                StreamProbe.check("http://127.0.0.1:" + server.port() + "/ch/559148_", HEADERS));
    }

    @Test
    public void probeIsOfflineWhenNothingServesTheLink() {
        // the local stream app isn't running: port 1 refuses connections at once
        assertEquals(StreamProbe.OFFLINE, StreamProbe.check("http://localhost:1/ch/1", HEADERS));
    }

    @Test
    public void probeIsOfflineWhenLocalServerSendsAWebPage() {
        server.route("/ch/page", "text/html", "<html><body>login</body></html>");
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
