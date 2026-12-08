package com.zaa.player;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * A small web server on the phone that a TV plays from while casting. The phone fetches the real
 * stream (with the channel's headers, user agent, cookies and keys) and passes it on as a plain
 * stream: playlists are rewritten so every segment, key and variant also comes through here, and
 * CORS headers are added for Google Cast. Only reachable on the local network, and only for
 * addresses the phone itself handed out (each cast gets a random session id).
 */
final class StreamRelay {
    private static StreamRelay instance;

    static synchronized StreamRelay get() {
        if (instance == null) instance = new StreamRelay();
        return instance;
    }

    private static final class Session {
        final Map<String, String> headers;
        final String hlsKey;

        Session(Map<String, String> headers, String hlsKey) {
            this.headers = headers;
            this.hlsKey = hlsKey;
        }
    }

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final OkHttpClient http = new OkHttpClient.Builder()
            .dns(WorkerDns.get())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build();
    private ServerSocket server;
    private ExecutorService pool;
    private String origin; // http://ip:port

    private StreamRelay() {}

    /** The phone's address on the Wi-Fi (or wired/hotspot) network, or null. */
    static String lanAddress() {
        String fallback = null;
        try {
            for (Enumeration<NetworkInterface> e = NetworkInterface.getNetworkInterfaces(); e != null && e.hasMoreElements(); ) {
                NetworkInterface nif = e.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName().toLowerCase(Locale.ROOT);
                for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) continue;
                    if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap")
                            || name.startsWith("swlan")) {
                        return a.getHostAddress();
                    }
                    if (fallback == null && !name.startsWith("rmnet") && !name.startsWith("tun")) {
                        fallback = a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return fallback;
    }

    /** Starts the server (once). Returns "http://ip:port". */
    synchronized String start() throws IOException {
        String ip = lanAddress();
        if (ip == null) throw new IOException("This phone isn't on a Wi-Fi network");
        if (server != null && !server.isClosed() && origin != null && origin.contains("//" + ip + ":")) return origin;
        stop();
        server = new ServerSocket(0, 50);
        origin = "http://" + ip + ":" + server.getLocalPort();
        pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "cast-relay");
            t.setDaemon(true);
            return t;
        });
        final ServerSocket s = server;
        pool.execute(() -> {
            while (!s.isClosed()) {
                try {
                    final Socket client = s.accept();
                    pool.execute(() -> serve(client));
                } catch (IOException e) {
                    break;
                }
            }
        });
        AppLog.i("cast", "relay listening on " + origin);
        return origin;
    }

    /** A new relay session for one channel; returns its base address ("http://ip:port/r/<id>"). */
    String open(Map<String, String> headers, String hlsKey) throws IOException {
        String o = start();
        byte[] rnd = new byte[9];
        new SecureRandom().nextBytes(rnd);
        StringBuilder id = new StringBuilder();
        for (byte b : rnd) id.append(String.format(Locale.US, "%02x", b));
        sessions.clear(); // one channel at a time
        sessions.put(id.toString(), new Session(new HashMap<>(headers), hlsKey));
        return o + "/r/" + id;
    }

    synchronized void stop() {
        sessions.clear();
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) {
            }
            server = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
        origin = null;
    }

    // ---------- one request ----------

    private void serve(Socket client) {
        try (Socket sock = client) {
            sock.setSoTimeout(30_000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            String requestLine = readLine(in);
            if (requestLine == null) return;
            Map<String, String> reqHeaders = new HashMap<>();
            String line;
            int total = 0;
            while ((line = readLine(in)) != null && !line.isEmpty() && total < 16_384) {
                total += line.length();
                int c = line.indexOf(':');
                if (c > 0) reqHeaders.put(line.substring(0, c).trim().toLowerCase(Locale.ROOT), line.substring(c + 1).trim());
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.ROOT);
            OutputStream out = sock.getOutputStream();
            if (method.equals("OPTIONS")) { // Cast receivers ask first (CORS)
                writeHead(out, 204, "No Content", cors(new HashMap<>()));
                return;
            }
            if (!method.equals("GET") && !method.equals("HEAD")) {
                writeHead(out, 405, "Method Not Allowed", cors(new HashMap<>()));
                return;
            }
            handle(parts[1], method.equals("HEAD"), reqHeaders, out);
        } catch (Exception e) {
            // the TV closed the connection or the stream ended: nothing to report
        }
    }

    private void handle(String path, boolean head, Map<String, String> req, OutputStream out) throws IOException {
        // /r/<session>/u/<b64>/<name>   /r/<session>/b/<b64 folder>/<rest>   /r/<session>/d/<b64 data uri>/key
        String query = "";
        int q = path.indexOf('?');
        if (q >= 0) {
            query = path.substring(q);
            path = path.substring(0, q);
        }
        String[] seg = path.split("/", 6);
        if (seg.length < 5 || !"r".equals(seg[1])) {
            writeHead(out, 404, "Not Found", cors(new HashMap<>()));
            return;
        }
        Session s = sessions.get(seg[2]);
        if (s == null) {
            writeHead(out, 404, "Not Found", cors(new HashMap<>()));
            return;
        }
        String base = path.substring(0, path.indexOf(seg[2]) + seg[2].length());
        String kind = seg[3];
        String target;
        if (kind.equals("u")) {
            target = CastProtocol.unb64(seg[4]);
        } else if (kind.equals("b")) {
            target = CastProtocol.unb64(seg[4]) + (seg.length > 5 ? seg[5] : "") + query;
        } else if (kind.equals("d")) {
            byte[] key = StreamKeys.decodeDataUri(CastProtocol.unb64(seg[4]));
            if (key == null) {
                writeHead(out, 404, "Not Found", cors(new HashMap<>()));
                return;
            }
            Map<String, String> h = cors(new HashMap<>());
            h.put("Content-Type", "application/octet-stream");
            h.put("Content-Length", String.valueOf(key.length));
            writeHead(out, 200, "OK", h);
            if (!head) out.write(key);
            return;
        } else {
            writeHead(out, 404, "Not Found", cors(new HashMap<>()));
            return;
        }
        String relayBase = originOf() + base;

        Request.Builder rb = new Request.Builder().url(target);
        for (Map.Entry<String, String> e : s.headers.entrySet()) rb.header(e.getKey(), e.getValue());
        if (req.containsKey("range")) rb.header("Range", req.get("range"));
        try (Response resp = http.newCall(rb.build()).execute()) {
            if (resp.code() >= 400 || resp.body() == null) {
                AppLog.w("cast", "relay: source answered HTTP " + resp.code() + " for " + AppLog.safe(target));
                writeHead(out, resp.code(), "Error", cors(new HashMap<>()));
                return;
            }
            String finalUrl = resp.request().url().toString();
            String type = resp.header("Content-Type", "");
            String lowerType = type == null ? "" : type.toLowerCase(Locale.ROOT);
            String lowerUrl = finalUrl.toLowerCase(Locale.ROOT);
            BufferedInputStream body = new BufferedInputStream(resp.body().byteStream(), 65_536);
            body.mark(32);
            byte[] peek = new byte[16];
            int n = 0, r;
            while (n < peek.length && (r = body.read(peek, n, peek.length - n)) > 0) n += r;
            body.reset();
            String start = new String(peek, 0, n, StandardCharsets.ISO_8859_1).replace("\uFEFF", "").replace("ï»¿", "");
            boolean hls = start.startsWith("#EXTM3U");
            boolean mpd = !hls && (lowerType.contains("dash") || lowerUrl.contains(".mpd"))
                    && (start.startsWith("<?xml") || start.startsWith("<MPD"));
            if (hls || mpd) {
                byte[] all = readAll(body, 8 * 1024 * 1024);
                if (hls && s.hlsKey != null) all = StreamKeys.injectKey(all, s.hlsKey);
                String text = new String(all, StandardCharsets.UTF_8);
                String rewritten = hls ? CastProtocol.rewriteHls(text, finalUrl, relayBase)
                        : CastProtocol.rewriteMpd(text, finalUrl, relayBase);
                byte[] bytes = rewritten.getBytes(StandardCharsets.UTF_8);
                Map<String, String> h = cors(new HashMap<>());
                h.put("Content-Type", hls ? "application/vnd.apple.mpegurl" : "application/dash+xml");
                h.put("Content-Length", String.valueOf(bytes.length));
                h.put("Cache-Control", "no-cache");
                writeHead(out, 200, "OK", h);
                if (!head) out.write(bytes);
                return;
            }
            Map<String, String> h = cors(new HashMap<>());
            h.put("Content-Type", type == null || type.isEmpty() ? guessType(lowerUrl) : type);
            for (String name : new String[]{"Content-Length", "Content-Range", "Accept-Ranges"}) {
                String v = resp.header(name);
                if (v != null) h.put(name, v);
            }
            writeHead(out, resp.code(), resp.code() == 206 ? "Partial Content" : "OK", h);
            if (head) return;
            byte[] buf = new byte[65_536];
            while ((r = body.read(buf)) > 0) out.write(buf, 0, r);
            out.flush();
        }
    }

    private synchronized String originOf() {
        return origin;
    }

    static String guessType(String lowerUrl) {
        if (lowerUrl.contains(".mp4") || lowerUrl.contains(".m4s")) return "video/mp4";
        if (lowerUrl.contains(".ts")) return "video/mp2t";
        if (lowerUrl.contains(".aac")) return "audio/aac";
        if (lowerUrl.contains(".vtt")) return "text/vtt";
        return "application/octet-stream";
    }

    private static Map<String, String> cors(Map<String, String> h) {
        h.put("Access-Control-Allow-Origin", "*");
        h.put("Access-Control-Allow-Headers", "*");
        h.put("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS");
        h.put("Access-Control-Expose-Headers", "Content-Length, Content-Range");
        h.put("Connection", "close");
        return h;
    }

    private static void writeHead(OutputStream out, int code, String reason, Map<String, String> headers) throws IOException {
        StringBuilder b = new StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        for (Map.Entry<String, String> e : headers.entrySet()) b.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        b.append("\r\n");
        out.write(b.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.append((char) c);
            if (b.length() > 8192) break;
        }
        return c == -1 && b.length() == 0 ? null : b.toString();
    }

    private static byte[] readAll(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(16_384);
        byte[] buf = new byte[16_384];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (out.size() + n > max) throw new IOException("playlist too large");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
