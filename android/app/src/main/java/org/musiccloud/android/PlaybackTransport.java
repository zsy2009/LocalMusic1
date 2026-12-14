package org.musiccloud.android;

import android.net.Uri;

import androidx.annotation.OptIn;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource.HttpDataSourceException;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.okhttp.OkHttpDataSource;

import java.io.IOException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import javax.net.ssl.SSLPeerUnverifiedException;

import okhttp3.ConnectionPool;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** A playback connection whose lifetime is independent of the activity. */
@OptIn(markerClass = UnstableApi.class)
final class PlaybackTransport implements DataSource.Factory {
    private static final MediaType JSON = MediaType.get("application/json");
    private static final long MAX_ARTWORK_BYTES = 16L * 1024 * 1024;
    private static final long STREAM_READ_TIMEOUT_SECONDS = 6;
    private final BiConsumer<Uri, String> qualityListener;
    private final MusicCloudApi api;
    private volatile OkHttpClient client;
    private volatile MusicCloudApi.Account account;
    private volatile boolean closed;

    PlaybackTransport(MusicCloudApi api, BiConsumer<Uri, String> qualityListener) {
        this.api = api;
        this.qualityListener = qualityListener;
        client = new OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS).readTimeout(50, TimeUnit.SECONDS)
                .followRedirects(false).followSslRedirects(false)
                .addInterceptor(chain -> {
                    Request request = chain.request();
                    if (closed) throw new IOException("Playback connection was closed");
                    if (!MusicCloudEndpoint.matches(request.url())) throw new IOException("Unsupported playback address");
                    if (!request.url().encodedPath().matches("/api/stream/[1-9][0-9]*")) return chain.proceed(request);
                    MusicCloudApi.Account owner = account;
                    Request.Builder stream = request.newBuilder();
                    String range = request.header("Range");
                    if (range != null && range.matches("bytes=[0-9]+-")) {
                        // The server caps open-ended ranges. Ask for the rest of the file after a seek.
                        stream.header("Range", range + Long.MAX_VALUE);
                    }
                    Response response = api.authenticated(owner, stream.build(), true, chain::proceed);
                    // Encoding can take time before headers arrive. Bound stalls only while reading audio.
                    if (response.isSuccessful() && response.body() != null) {
                        response.body().source().timeout().timeout(STREAM_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    }
                    return response;
                }).build();
    }

    void authorize(MusicCloudApi.Account value) {
        account = value;
    }

    static Uri streamUri(String songId, String quality) {
        return Uri.parse(MusicCloudEndpoint.ORIGIN + "/api/stream/" + songId)
                .buildUpon().appendQueryParameter("quality", quality).build();
    }

    static Uri artworkUri(String value) {
        if (value.isEmpty()) return null;
        Uri uri = Uri.parse(value.startsWith("/") ? MusicCloudEndpoint.ORIGIN + value : value);
        return isArtworkUri(uri) ? uri : null;
    }

    static boolean isArtworkUri(Uri uri) {
        if (uri == null || !MusicCloudEndpoint.matches(uri)) return false;
        String path = uri.getPath();
        return path != null && (path.startsWith("/covers/") || path.startsWith("/custom-covers/"));
    }

    static long retryDelay(int failedAttempts) {
        return 500L << Math.min(4, failedAttempts);
    }

    static boolean isTerminalFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof CertificateException || cause instanceof CertPathValidatorException
                    || cause instanceof SSLPeerUnverifiedException || cause instanceof MusicCloudApi.SessionExpired) return true;
        }
        return false;
    }

    void report(String songId, boolean stats, MusicCloudApi.Account owner) {
        if (owner == null || account != owner) return;
        String base = MusicCloudEndpoint.ORIGIN + "/api/";
        Request.Builder request = new Request.Builder();
        if (stats) {
            request.url(base + "stats/" + songId).post(RequestBody.create(new byte[0], null));
        } else {
            request.url(base + "users/me/last-played").put(RequestBody.create("{\"song_id\":" + songId + "}", JSON));
        }
        try (Response ignored = api.authenticated(owner, request.build(), false, authorized -> {
            var call = client.newCall(authorized);
            call.timeout().timeout(5, TimeUnit.SECONDS);
            return call.execute();
        })) { }
        catch (IOException ignored) { }
    }

    byte[] readArtwork(Uri uri) throws IOException {
        if (!isArtworkUri(uri)) throw new UnavailableArtwork("Unsupported cover address");
        byte[] saved = api.coverCache().read(uri);
        if (saved != null) return saved;
        var call = client.newCall(new Request.Builder().url(uri.toString()).build());
        call.timeout().timeout(5, TimeUnit.SECONDS);
        try (Response response = call.execute()) {
            int status = response.code();
            if (!response.isSuccessful()) {
                if (status == 408 || status == 429 || status >= 500) throw new IOException("Cover request failed: " + status);
                throw new UnavailableArtwork("Cover request failed: " + status);
            }
            var body = response.body();
            if (body == null || body.contentLength() > MAX_ARTWORK_BYTES || body.source().request(MAX_ARTWORK_BYTES + 1)) {
                throw new UnavailableArtwork("Unsupported cover size");
            }
            return body.source().readByteArray();
        }
    }

    int coverCacheGeneration() { return api.coverCache().generation(); }

    static final class UnavailableArtwork extends IOException {
        UnavailableArtwork(String message) { super(message); }
    }

    synchronized void networkChanged() {
        if (!closed) client = client.newBuilder().connectionPool(new ConnectionPool()).build();
    }

    void close() {
        synchronized (this) {
            closed = true;
            account = null;
        }
        client.dispatcher().cancelAll();
        client.connectionPool().evictAll();
    }

    @Override public DataSource createDataSource() {
        return new DataSource() {
            private final List<TransferListener> listeners = new ArrayList<>();
            private OkHttpDataSource delegate;
            private DataSpec openedSpec;
            private OkHttpClient openedClient;

            @Override public void addTransferListener(TransferListener listener) {
                listeners.add(listener);
                if (delegate != null) delegate.addTransferListener(listener);
            }

            @Override public long open(DataSpec spec) throws IOException {
                if (!MusicCloudEndpoint.matches(spec.uri)) throw new IOException("Unsupported playback address");
                openedSpec = spec;
                openedClient = client;
                delegate = new OkHttpDataSource.Factory(openedClient).setUserAgent("MusicCloudAndroidNative/1").createDataSource();
                for (TransferListener listener : listeners) delegate.addTransferListener(listener);
                long length = delegate.open(spec);
                if (spec.uri.getPath() != null && spec.uri.getPath().startsWith("/api/stream/")) {
                    for (Map.Entry<String, List<String>> header : delegate.getResponseHeaders().entrySet()) {
                        if ("X-MusicCloud-Quality".equalsIgnoreCase(header.getKey()) && !header.getValue().isEmpty()) {
                            qualityListener.accept(spec.uri, header.getValue().get(0));
                            break;
                        }
                    }
                }
                return length;
            }

            @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                if (length > 0 && openedClient != client) {
                    // Let Media3 close the old response and resume from the last byte it received.
                    throw new HttpDataSourceException("Playback network changed", openedSpec,
                            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, HttpDataSourceException.TYPE_READ);
                }
                return delegate.read(buffer, offset, length);
            }

            @Override public Uri getUri() { return openedSpec == null ? null : openedSpec.uri; }

            @Override public Map<String, List<String>> getResponseHeaders() {
                return delegate != null ? delegate.getResponseHeaders() : Collections.emptyMap();
            }

            @Override public void close() {
                try {
                    if (delegate != null) delegate.close();
                } finally {
                    delegate = null;
                    openedSpec = null;
                    openedClient = null;
                }
            }
        };
    }
}
