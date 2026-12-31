package org.musiccloud.android;

import android.content.Context;
import android.net.Uri;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.TransferListener;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** Select before SimpleCache so a transcoded prefix never gets joined to an original file. */
@OptIn(markerClass = UnstableApi.class)
final class DownloadDataSource implements DataSource {
    private final Context context;
    private final SongDownloadStore store;
    private final AtomicLong account;
    private final Factory online;
    private final PlaybackPreloadCache.SourceListener listener;
    private final List<TransferListener> transfers = new ArrayList<>();
    private DataSource source;
    private Uri stream;
    private long owner;
    private SongDownloadStore.Local local;

    DownloadDataSource(Context context, SongDownloadStore store, AtomicLong account, Factory online,
                       PlaybackPreloadCache.SourceListener listener) {
        this.context = context;
        this.store = store;
        this.account = account;
        this.online = online;
        this.listener = listener;
    }

    @Override public void addTransferListener(TransferListener transfer) {
        transfers.add(transfer);
        if (source != null) source.addTransferListener(transfer);
    }

    @Override public long open(DataSpec spec) throws IOException {
        long uid = account.get();
        // Keep the encoding fixed across seeks and retries of this progressive media period.
        if (!spec.uri.equals(stream) || uid != owner) {
            stream = spec.uri;
            owner = uid;
            local = null;
            String id = PlaybackService.songIdFromStreamUri(stream);
            if (uid > 0 && !id.isEmpty() && MusicCloudEndpoint.matches(stream)) {
                try { local = store.best(uid, Long.parseLong(id)); }
                catch (RuntimeException unavailable) { local = null; }
            }
        }
        if (local != null) {
            source = new DefaultDataSource.Factory(context).createDataSource();
            try {
                long length = start(spec.withUri(local.uri()));
                listener.opened(uid, stream, local.quality());
                return length;
            } catch (IOException | RuntimeException unavailable) {
                try { close(); } catch (IOException ignored) { }
                if (spec.position != 0) throw new IOException("Local file unavailable during seek", unavailable);
                local = null;
            }
        }
        source = online.createDataSource();
        listener.opened(uid, stream, null);
        return start(spec);
    }

    private long start(DataSpec spec) throws IOException {
        for (TransferListener transfer : transfers) source.addTransferListener(transfer);
        return source.open(spec);
    }

    @Override public int read(byte[] data, int offset, int length) throws IOException {
        return source.read(data, offset, length);
    }

    @Override public Uri getUri() { return source == null ? null : stream; }

    @Override public Map<String, List<String>> getResponseHeaders() {
        return source == null ? java.util.Collections.emptyMap() : source.getResponseHeaders();
    }

    @Override public void close() throws IOException {
        DataSource previous = source;
        source = null;
        if (previous != null) previous.close();
    }
}
