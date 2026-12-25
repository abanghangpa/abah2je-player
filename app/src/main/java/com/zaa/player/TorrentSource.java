package com.zaa.player;

import android.net.Uri;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceException;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.IOException;
import java.io.File;
import java.io.RandomAccessFile;

/** Gives the player a torrent's file, waiting for each piece to arrive (see {@link TorrentEngine}). */
@OptIn(markerClass = UnstableApi.class)
final class TorrentSource extends BaseDataSource {
    private final Object owner;
    private final TorrentEngine.Rule rule;
    private TorrentEngine.Play play;
    private RandomAccessFile in;
    private File file;
    private Uri uri;
    private long pos, left, readable;
    private boolean started;

    private TorrentSource(Object owner, TorrentEngine.Rule rule) {
        super(true);
        this.owner = owner;
        this.rule = rule;
    }

    static DataSource.Factory factory(Object owner, TorrentEngine.Rule rule, TransferListener meter) {
        return () -> {
            TorrentSource s = new TorrentSource(owner, rule);
            if (meter != null) s.addTransferListener(meter);
            return s;
        };
    }

    @Override
    public long open(DataSpec spec) throws IOException {
        transferInitializing(spec);
        uri = spec.uri;
        play = TorrentEngine.open(null, owner, spec.uri.toString(), rule);
        if (spec.position > play.size) {
            throw new DataSourceException(androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE);
        }
        pos = spec.position;
        left = play.size - pos;
        if (spec.length != C.LENGTH_UNSET) left = Math.min(left, spec.length);
        readable = 0;
        started = true;
        transferStarted(spec);
        return left;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (left == 0) return C.RESULT_END_OF_INPUT;
        if (readable == 0) {
            readable = TorrentEngine.await(play, pos);
            File now = TorrentEngine.file(play, pos); // exists from its first piece on
            if (!now.equals(file)) {
                if (in != null) in.close(); // (a deleted file takes room for as long as it's open)
                in = new RandomAccessFile(now, "r");
                file = now;
            }
            in.seek(pos);
        }
        int n = in.read(buffer, offset, (int) Math.min(length, Math.min(readable, left)));
        if (n <= 0) throw new IOException("The torrent's file ended early");
        pos += n;
        left -= n;
        readable -= n;
        bytesTransferred(n);
        return n;
    }

    @Override
    public Uri getUri() {
        return uri;
    }

    @Override
    public void close() throws IOException {
        uri = null;
        play = null;
        try {
            if (in != null) in.close();
        } finally {
            in = null;
            file = null;
            if (started) {
                started = false;
                transferEnded();
            }
        }
    }
}
