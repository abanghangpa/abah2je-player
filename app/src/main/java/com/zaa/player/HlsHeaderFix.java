package com.zaa.player;

import android.net.Uri;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Some servers send HLS playlists without the {@code #EXTM3U} first line (or with junk such as a
 * byte-order mark or blank lines before it). The player refuses those ("Input does not start with
 * the #EXTM3U header"). This wrapper looks at the first bytes of every response: when they are HLS
 * tags ({@code #EXTINF}, {@code #EXT-X-…}) without the header, it adds {@code #EXTM3U} in front.
 * Video pieces and everything else pass through untouched.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class) // uses Media3 APIs marked unstable on purpose
public final class HlsHeaderFix {

    private static final int SNIFF = 64;
    private static final byte[] HEADER = "#EXTM3U\n".getBytes(StandardCharsets.UTF_8);

    private HlsHeaderFix() {}

    public static DataSource.Factory wrap(final DataSource.Factory inner) {
        return () -> new FixDataSource(inner.createDataSource());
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
        private byte[] prefix = new byte[0]; // bytes served before the rest of the response
        private int prefixPos;
        private boolean opened;

        FixDataSource(DataSource inner) {
            this.inner = inner;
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
            prefix = new byte[0];
            prefixPos = 0;
            if (opened) {
                opened = false;
                inner.close();
            }
        }
    }
}
