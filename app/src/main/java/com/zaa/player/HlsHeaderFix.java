package com.zaa.player;

import android.net.Uri;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;

import java.io.IOException;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Some servers send HLS playlists without the {@code #EXTM3U} first line (or with junk such as a
 * byte-order mark or blank lines before it). The player refuses those ("Input does not start with
 * the #EXTM3U header"). This wrapper looks at the first bytes of every response: when they are HLS
 * tags ({@code #EXTINF}, {@code #EXT-X-…}) without the header, it adds {@code #EXTM3U} in front.
 *
 * It also refuses answers that are certainly not a stream: a web page, JSON or an XML error sent
 * with "200 OK" (an expired or signed link, a login, captcha or block page). Those fail at once
 * with ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE instead of reaching the parsers as "no extractor
 * could read the stream" / "malformed playlist". What it saw is reported to a {@link Listener}.
 * Video pieces and everything else pass through untouched.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class) // uses Media3 APIs marked unstable on purpose
public final class HlsHeaderFix {

    private static final int SNIFF = StreamSniff.BYTES;
    private static final byte[] HEADER = "#EXTM3U\n".getBytes(StandardCharsets.UTF_8);

    private HlsHeaderFix() {}

    /** Told what each response turned out to be (see {@link StreamSniff}). Called on loader threads. */
    public interface Listener {
        void onSniffed(Uri uri, int kind, String contentType, String firstBytes);
    }

    public static DataSource.Factory wrap(final DataSource.Factory inner) {
        return wrap(inner, null);
    }

    public static DataSource.Factory wrap(final DataSource.Factory inner, final Listener listener) {
        return () -> new FixDataSource(inner.createDataSource(), listener);
    }

    /** First value of a response header, any letter case, or null. */
    static String header(Map<String, List<String>> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, List<String>> h : headers.entrySet()) {
            if (h.getKey() != null && h.getKey().equalsIgnoreCase(name)
                    && h.getValue() != null && !h.getValue().isEmpty()) return h.getValue().get(0);
        }
        return null;
    }

    /** Bytes to skip at the start: a byte-order mark and blank lines before "#EXTM3U". */
    static int junkBeforeHeader(byte[] b, int n) {
        int i = 0;
        if (n >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) i = 3;
        while (i < n && (b[i] == ' ' || b[i] == '\t' || b[i] == '\r' || b[i] == '\n')) i++;
        if (i == 0) return 0;
        String rest = new String(b, i, n - i, StandardCharsets.ISO_8859_1).toUpperCase(Locale.ROOT);
        return rest.startsWith("#EXTM3U") ? i : 0;
    }

    private static final class FixDataSource implements DataSource {

        private final DataSource inner;
        private final Listener listener;
        private byte[] prefix = new byte[0]; // bytes served before the rest of the response
        private InputStream gunzip;          // set when the answer came gzip-compressed and unpacked
        private int prefixPos;
        private boolean opened;

        FixDataSource(DataSource inner, Listener listener) {
            this.inner = inner;
            this.listener = listener;
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            inner.addTransferListener(transferListener);
        }

        @Override
        public long open(DataSpec spec) throws IOException {
            long length = inner.open(spec);
            opened = true;
            prefix = new byte[0];
            prefixPos = 0;
            if (spec.position != 0) return length; // a later part of a file: not a playlist's start

            byte[] head = new byte[SNIFF];
            int got = 0;
            while (got < head.length) {
                int r = inner.read(head, got, head.length - got);
                if (r < 0) break;
                got += r;
            }
            int kind = StreamSniff.kind(head, got);
            Map<String, List<String>> rh = inner.getResponseHeaders();
            String contentType = header(rh, "Content-Type");
            if (kind == StreamSniff.EMPTY && spec.length == 0) kind = StreamSniff.UNKNOWN; // nothing was asked for
            if (listener != null) listener.onSniffed(spec.uri, kind, contentType, StreamSniff.hex(head, got, 16));
            if (kind == StreamSniff.GZIP) {
                // the request asked for gzip itself (a playlist's Accept-Encoding), so nobody unpacked it
                AppLog.w("play", "answer is gzip-compressed and wasn't unpacked: unpacking it · "
                        + AppLog.safe(spec.uri.toString()));
                gunzip = new GZIPInputStream(new HeadThenInner(java.util.Arrays.copyOf(head, got), inner));
                return C_LENGTH_UNSET;
            }
            if (StreamSniff.isNotMedia(kind)) {
                // a web page / JSON / XML error with "200 OK": no extractor or playlist parser can use it
                String preview = new String(head, 0, Math.min(got, 160), StandardCharsets.UTF_8)
                        .replaceAll("https?://\\S+", "[link]").replaceAll("\\s+", " ").trim();
                AppLog.w("play", "server sent " + StreamSniff.name(kind) + " instead of a stream: "
                        + AppLog.safe(spec.uri.toString())
                        + (contentType != null ? " · Content-Type " + contentType : "")
                        + " · \"" + preview + "\"");
                throw new HttpDataSource.InvalidContentTypeException(
                        (contentType != null ? contentType : "unknown") + " (" + StreamSniff.name(kind) + ")", spec);
            }
            String text = new String(head, 0, got, StandardCharsets.UTF_8);
            int skip = junkBeforeHeader(head, got);
            if (StreamProbe.isHeaderlessHls(text)) {
                AppLog.w("play", "playlist has no #EXTM3U header: adding it");
                prefix = new byte[HEADER.length + got];
                System.arraycopy(HEADER, 0, prefix, 0, HEADER.length);
                System.arraycopy(head, 0, prefix, HEADER.length, got);
                return length == C_LENGTH_UNSET ? length : length + HEADER.length;
            }
            if (skip > 0) {
                AppLog.w("play", "playlist has junk before #EXTM3U: skipping it");
                prefix = java.util.Arrays.copyOfRange(head, skip, got);
                return length == C_LENGTH_UNSET ? length : length - skip;
            }
            prefix = java.util.Arrays.copyOf(head, got);
            return length;
        }

        private static final long C_LENGTH_UNSET = androidx.media3.common.C.LENGTH_UNSET;

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (gunzip != null) {
                int r = gunzip.read(buffer, offset, length);
                return r < 0 ? androidx.media3.common.C.RESULT_END_OF_INPUT : r;
            }
            if (prefixPos < prefix.length) {
                int n = Math.min(length, prefix.length - prefixPos);
                System.arraycopy(prefix, prefixPos, buffer, offset, n);
                prefixPos += n;
                return n;
            }
            return inner.read(buffer, offset, length);
        }

        @Override
        public Uri getUri() {
            return inner.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return inner.getResponseHeaders();
        }

        @Override
        public void close() throws IOException {
            gunzip = null;
            prefix = new byte[0];
            prefixPos = 0;
            if (opened) {
                opened = false;
                inner.close();
            }
        }
    }

    /** The bytes already read, then the rest of the response: the input for unpacking gzip. */
    private static final class HeadThenInner extends InputStream {
        private final byte[] head;
        private final DataSource inner;
        private int pos;

        HeadThenInner(byte[] head, DataSource inner) {
            this.head = head;
            this.inner = inner;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int r = read(one, 0, 1);
            return r < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (pos < head.length) {
                int n = Math.min(len, head.length - pos);
                System.arraycopy(head, pos, b, off, n);
                pos += n;
                return n;
            }
            int r = inner.read(b, off, len);
            return r == androidx.media3.common.C.RESULT_END_OF_INPUT ? -1 : r;
        }
    }
}
