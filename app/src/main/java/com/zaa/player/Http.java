package com.zaa.player;

import android.content.Context;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Small HTTP helper: follows redirects (incl. http<->https) and supports content:// files.
 * Requests to the Worker go through OkHttp with {@link WorkerDns}, so a Wi-Fi network that blocks
 * the Worker through DNS can't stop sign-in or the playlist.
 */
public final class Http {

    public static final String DEFAULT_UA = StreamHeaders.PLAYER_UA;

    private Http() {}

    public static String ua(String custom) {
        return custom != null && !custom.trim().isEmpty() ? custom.trim() : DEFAULT_UA;
    }

    public static InputStream open(Context ctx, String url, String userAgent) throws IOException {
        if (url.startsWith("content://") || url.startsWith("file://")) {
            if (ctx == null) throw new IOException("No context for local file");
            InputStream in = ctx.getContentResolver().openInputStream(Uri.parse(url));
            if (in == null) throw new IOException("Could not open file");
            return in;
        }
        if (WorkerDns.isWorkerUrl(url)) {
            okhttp3.Response r = workerGet(url, userAgent, null);
            okhttp3.ResponseBody body = r.body();
            if (body == null) { r.close(); throw new IOException("Empty reply"); }
            return body.byteStream(); // closing it closes the response
        }
        return connect(url, userAgent, null).getInputStream();
    }

    private static okhttp3.OkHttpClient workerClient;

    /** OkHttp with encrypted DNS for the Worker's host (other hosts, e.g. after a redirect, use the normal DNS). */
    static synchronized okhttp3.OkHttpClient workerClient() {
        if (workerClient == null) {
            workerClient = new okhttp3.OkHttpClient.Builder()
                    .dns(WorkerDns.get())
                    .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .build();
        }
        return workerClient;
    }

    /** GET through {@link #workerClient()}; 304 (with an etag) and 2xx come back open, 4xx/5xx throw. */
    private static okhttp3.Response workerGet(String url, String userAgent, String etag) throws IOException {
        okhttp3.Request.Builder b = new okhttp3.Request.Builder().url(url)
                .header("User-Agent", ua(userAgent))
                .header("Accept", "*/*");
        if (etag != null && !etag.isEmpty()) b.header("If-None-Match", etag);
        okhttp3.Response r = workerClient().newCall(b.build()).execute();
        int code = r.code();
        if (code == 304 && etag != null) return r;
        if (code >= 400) {
            r.close();
            throw new HttpError(code, null);
        }
        return r;
    }

    /** A download that may have been skipped because the file hasn't changed since {@code etag}. */
    public static final class Fetched {
        public final boolean notModified;
        public final byte[] body;
        public final String etag;

        Fetched(boolean notModified, byte[] body, String etag) {
            this.notModified = notModified;
            this.body = body;
            this.etag = etag;
        }
    }

    /** Downloads {@code url} unless the server says it's unchanged since {@code etag} (HTTP 304). */
    public static Fetched getIfChanged(String url, String userAgent, String etag) throws IOException {
        if (WorkerDns.isWorkerUrl(url)) {
            try (okhttp3.Response r = workerGet(url, userAgent, etag)) {
                if (r.code() == 304) return new Fetched(true, null, etag);
                okhttp3.ResponseBody body = r.body();
                if (body == null) throw new IOException("Empty reply");
                try (InputStream in = body.byteStream()) {
                    return new Fetched(false, readAll(in), r.header("ETag"));
                }
            }
        }
        HttpURLConnection c = connect(url, userAgent, etag);
        try {
            if (c.getResponseCode() == 304) return new Fetched(true, null, etag);
            try (InputStream in = c.getInputStream()) {
                return new Fetched(false, readAll(in), c.getHeaderField("ETag"));
            }
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection connect(String url, String userAgent, String etag) throws IOException {
        String current = url;
        for (int hop = 0; hop < 8; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", ua(userAgent));
            c.setRequestProperty("Accept", "*/*");
            if (etag != null && !etag.isEmpty()) c.setRequestProperty("If-None-Match", etag);
            int code = c.getResponseCode();
            if (code == 304 && etag != null) return c;
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new IOException("Redirect without location");
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            if (code >= 400) {
                String resetAt = null;
                if ((code == 403 || code == 429) && "0".equals(c.getHeaderField("X-RateLimit-Remaining"))) {
                    resetAt = resetTime(c.getHeaderField("X-RateLimit-Reset"));
                }
                c.disconnect();
                throw new HttpError(code, resetAt);
            }
            return c;
        }
        throw new IOException("Too many redirects");
    }

    /** An HTTP error reply. {@code limited}: the server's lookup limit (e.g. GitHub's 60 an hour) is used up. */
    public static final class HttpError extends IOException {
        public final int code;
        public final boolean limited;
        /** When the limit resets, as a local time like "21:45", or "" if unknown. */
        public final String resetAt;

        HttpError(int code, String resetAt) {
            super("Server replied HTTP " + code + (resetAt != null ? " (lookup limit reached)" : ""));
            this.code = code;
            this.limited = resetAt != null;
            this.resetAt = resetAt != null ? resetAt : "";
        }
    }

    private static String resetTime(String epochSeconds) {
        try {
            long t = Long.parseLong(epochSeconds.trim()) * 1000L;
            return new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(new java.util.Date(t));
        } catch (Exception e) {
            return "";
        }
    }

    public static String getString(Context ctx, String url, String userAgent) throws IOException {
        try (InputStream in = open(ctx, url, userAgent)) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        }
    }

    /** Largest response we'll hold in memory (big playlists are ~20 MB); stops a hostile server crashing us. */
    public static final int MAX_BYTES = 64 * 1024 * 1024;

    public static byte[] readAll(InputStream in) throws IOException {
        return readAll(in, MAX_BYTES);
    }

    public static byte[] readAll(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (out.size() + n > maxBytes) throw new IOException("Response too large (over " + (maxBytes >> 20) + " MB)");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
