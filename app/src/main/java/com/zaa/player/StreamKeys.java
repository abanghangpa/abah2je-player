package com.zaa.player;

import android.net.Uri;
import android.util.Base64;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Makes keys written straight into playlists work:
 * <ul>
 *   <li>serves {@code data:} URIs — {@code #EXT-X-KEY:…,URI="data:…;base64,KEY"} in a stream's
 *       own media playlist; Media3 can't fetch {@code data:} itself;</li>
 *   <li>injects a {@code #EXT-X-KEY} line taken from the channel list into the stream's media
 *       playlists, for streams whose playlists carry no key of their own.</li>
 * </ul>
 * The stream's own key always wins: nothing is injected when the media playlist already has a
 * {@code #EXT-X-KEY} line.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class) // uses Media3 APIs marked unstable on purpose
public final class StreamKeys {

    private static final Pattern URI_ATTR = Pattern.compile("URI=\"([^\"]+)\"");
    private static final int MAX_PLAYLIST = 4 * 1024 * 1024; // playlists are a few KB

    private StreamKeys() {}

    /**
     * Wraps a data-source factory so the keys above work. {@code extXKey} is the
     * {@code #EXT-X-KEY} attribute list from the channel list (e.g.
     * {@code METHOD=AES-128,URI="data:…"}), or null when the list has no key for the stream.
     */
    public static DataSource.Factory wrap(final DataSource.Factory inner, final String extXKey) {
        return () -> new KeyDataSource(inner.createDataSource(), extXKey);
    }

    // ------------------------------------------------------------------ playlist tag

    /**
     * Rewrites {@code URI="KEY"} (a bare hex or base64 key) into a {@code data:} URI so the
     * player can fetch it. Real URIs pass through unchanged.
     */
    static String normalizeKeyAttrs(String attrs) {
        Matcher m = URI_ATTR.matcher(attrs);
        if (!m.find()) return attrs;
        InlineKey k = InlineKey.parse(m.group(1));
        if (k == null || k.kid != null) return attrs;
        String dataUri = "data:;base64," + Base64.encodeToString(k.key, Base64.NO_WRAP);
        return attrs.substring(0, m.start(1)) + dataUri + attrs.substring(m.end(1));
    }

    /**
     * Adds the channel list's {@code #EXT-X-KEY} line to a fetched HLS playlist — but only to a
     * media playlist (not a master list) that has no key line of its own.
     */
    static byte[] injectKey(byte[] playlist, String extXKey) {
        String text = new String(playlist, StandardCharsets.UTF_8);
        String up = text.toUpperCase(Locale.ROOT);
        if (!up.contains("#EXTM3U")) return playlist;
        if (!up.contains("#EXT-X-TARGETDURATION") && !up.contains("#EXTINF")) return playlist;
        for (String line : text.split("\n", -1)) {
            if (line.trim().toUpperCase(Locale.ROOT).startsWith("#EXT-X-KEY")) return playlist;
        }
        int nl = text.indexOf('\n');
        if (nl < 0) return playlist;
        String out = text.substring(0, nl + 1) + "#EXT-X-KEY:" + extXKey + "\n"
                + text.substring(nl + 1);
        return out.getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ data: URIs

    /** Decodes a data: URI ("data:[<type>][;base64],<payload>") to its bytes, or null. */
    static byte[] decodeDataUri(String uri) {
        if (uri == null || !uri.toLowerCase(Locale.ROOT).startsWith("data:")) return null;
        int comma = uri.indexOf(',');
        if (comma < 0) return null;
        String meta = uri.substring(5, comma).toLowerCase(Locale.ROOT);
        String payload = uri.substring(comma + 1);
        if (meta.contains("base64")) {
            return InlineKey.b64urlDecode(payload.indexOf('%') >= 0 ? urlDecode(payload) : payload);
        }
        byte[] raw = urlDecode(payload).getBytes(StandardCharsets.ISO_8859_1);
        // lists sometimes write the key as hex text instead of base64
        String s = new String(raw, StandardCharsets.ISO_8859_1);
        if (s.matches("[0-9a-fA-F]{32}") || s.matches("[0-9a-fA-F]{64}")) {
            byte[] b = new byte[s.length() / 2];
            for (int i = 0; i < b.length; i++) {
                b[i] = (byte) ((Character.digit(s.charAt(2 * i), 16) << 4)
                        | Character.digit(s.charAt(2 * i + 1), 16));
            }
            return b;
        }
        return raw;
    }

    /** Percent-decoding that leaves "+" alone (URLDecoder would turn it into a space). */
    private static String urlDecode(String s) {
        if (s.indexOf('%') < 0) return s;
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                try {
                    out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                    i += 2;
                    continue;
                } catch (NumberFormatException ignored) {
                }
            }
            out.write(c);
        }
        return new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    // ------------------------------------------------------------------ data source

    /** Serves data: URIs and injects the channel list's key; everything else passes through. */
    private static final class KeyDataSource implements DataSource {

        private final DataSource inner;
        private final String extXKey;

        private ByteArrayInputStream local;
        private byte[] sniffed = new byte[0]; // bytes already read from inner, to replay
        private int sniffedPos;
        private Uri uri;
        private boolean innerOpened;

        KeyDataSource(DataSource inner, String extXKey) {
            this.inner = inner;
            this.extXKey = extXKey;
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            inner.addTransferListener(transferListener);
        }

        @Override
        public long open(DataSpec spec) throws IOException {
            uri = spec.uri;

            // Key (or anything else) in a data: URI: serve it from memory
            if ("data".equalsIgnoreCase(spec.uri.getScheme())) {
                byte[] b = decodeDataUri(spec.uri.toString());
                if (b == null) throw new IOException("Can't read key: " + spec.uri);
                return openLocal(b, spec);
            }

            long length = inner.open(spec);
            innerOpened = true;
            if (extXKey == null) return length;

            // The channel list's key: rewrite the stream's own media playlist when it has none.
            // Sniff the first bytes, then replay them if the response turns out not to be one.
            byte[] head = new byte[7];
            int got = 0;
            while (got < head.length) {
                int n = inner.read(head, got, head.length - got);
                if (n < 0) break;
                got += n;
            }
            if (got == head.length && "#EXTM3U".equals(new String(head, StandardCharsets.UTF_8))) {
                byte[] rest = readAll(inner);
                byte[] all = new byte[head.length + rest.length];
                System.arraycopy(head, 0, all, 0, head.length);
                System.arraycopy(rest, 0, all, head.length, rest.length);
                return openLocal(injectKey(all, extXKey), spec);
            }
            sniffed = java.util.Arrays.copyOf(head, got);
            sniffedPos = 0;
            return length;
        }

        private long openLocal(byte[] full, DataSpec spec) {
            int from = spec.position > 0 && spec.position < full.length ? (int) spec.position : 0;
            int to = spec.length > 0 && from + spec.length < full.length
                    ? (int) (from + spec.length) : full.length;
            local = new ByteArrayInputStream(full, from, to - from);
            return to - from;
        }

        /** Playlists are small; this is only called once a response proved to be one. */
        private static byte[] readAll(DataSource src) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024);
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = src.read(buf, 0, buf.length)) != -1) {
                if (out.size() + n > MAX_PLAYLIST) throw new IOException("Playlist too large");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (local != null) return local.read(buffer, offset, length); // -1 = end of input
            if (sniffedPos < sniffed.length) { // replay what the sniff already read
                int n = Math.min(length, sniffed.length - sniffedPos);
                System.arraycopy(sniffed, sniffedPos, buffer, offset, n);
                sniffedPos += n;
                return n;
            }
            return inner.read(buffer, offset, length);
        }

        @Override
        public Uri getUri() {
            return local != null ? uri : inner.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return innerOpened ? inner.getResponseHeaders() : Collections.emptyMap();
        }

        @Override
        public void close() throws IOException {
            local = null;
            sniffed = new byte[0];
            if (innerOpened) {
                innerOpened = false;
                inner.close();
            }
        }
    }
}
