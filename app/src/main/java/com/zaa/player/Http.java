package com.zaa.player;

import android.content.Context;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Small HTTP helper: follows redirects (incl. http<->https) and supports content:// files. */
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
        String current = url;
        for (int hop = 0; hop < 8; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", ua(userAgent));
            c.setRequestProperty("Accept", "*/*");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new IOException("Redirect without location");
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            if (code >= 400) {
                c.disconnect();
                throw new IOException("Server replied HTTP " + code);
            }
            return c.getInputStream();
        }
        throw new IOException("Too many redirects");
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
