package org.musiccloud.android;

import android.content.Context;
import android.net.Uri;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.okhttp.OkHttpDataSource;

import com.jcraft.jsch.JSchException;

import org.json.JSONException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** A playback-only connection whose lifetime is independent of the WebView. */
@OptIn(markerClass = UnstableApi.class)
final class PlaybackTransport implements DataSource.Factory {
    private static final MediaType JSON = MediaType.get("application/json");
    private static final long MAX_ARTWORK_BYTES = 16L * 1024 * 1024;
    private final Context context;
    private final BiConsumer<Uri, String> qualityListener;
    private volatile String token = "";
    private volatile MusicCloudProxy tunnel;
    private OkHttpClient client;
    private String proxyHost = "";
    private String proxyPort = "";
    private boolean closed;

    PlaybackTransport(Context context, BiConsumer<Uri, String> qualityListener) {
        this.context = context;
        this.qualityListener = qualityListener;
    }

    void authorize(String value) {
        token = value;
    }

    static Uri streamUri(String songId, String quality) {
        return Uri.parse("https://" + BuildConfig.TLS_HOST + "/api/stream/" + songId)
                .buildUpon().appendQueryParameter("quality", quality).build();
    }

    static Uri artworkUri(String value) {
        if (value.isEmpty()) return null;
        Uri uri = Uri.parse(value.startsWith("/") ? "https://" + BuildConfig.TLS_HOST + value : value);
        if (!BuildConfig.PUBLIC_HTTPS_HOST.isEmpty() && isHttpsOrigin(uri, BuildConfig.PUBLIC_HTTPS_HOST)) {
            uri = uri.buildUpon().authority(BuildConfig.TLS_HOST).build();
        }
        return isArtworkUri(uri) ? uri : null;
    }

    static boolean isArtworkUri(Uri uri) {
        if (uri == null || !sameOrigin(uri)) return false;
        String path = uri.getPath();
        return path != null && (path.startsWith("/covers/") || path.startsWith("/custom-covers/"));
    }

    private static boolean sameOrigin(Uri uri) {
        return isHttpsOrigin(uri, BuildConfig.TLS_HOST);
    }

    private static boolean isHttpsOrigin(Uri uri, String host) {
        return "https".equals(uri.getScheme()) && host.equalsIgnoreCase(uri.getHost())
                && (uri.getPort() == -1 || uri.getPort() == 443) && uri.getUserInfo() == null;
    }

    private synchronized OkHttpClient client() throws IOException {
        if (closed) throw new IOException("Playback connection was closed");
        try {
            Activation activation = new Activation(context);
            String host = activation.override("host");
            String port = activation.override("port");
            if (tunnel != null && proxyHost.equals(host) && proxyPort.equals(port)) {
                tunnel.ensureConnected();
                return client;
            }
            disconnect();
            Activation.Settings settings = activation.restore();
            if (settings == null) throw new IOException("Playback authorization is unavailable");
            tunnel = new MusicCloudProxy(settings, host.isEmpty() ? settings.ipv4 : host,
                    port.isEmpty() ? settings.sshPort : Integer.parseInt(port));
            proxyHost = host;
            proxyPort = port;
        } catch (GeneralSecurityException | JSONException | JSchException | IllegalArgumentException error) {
            throw new IOException("Could not open the playback connection", error);
        }
        client = new OkHttpClient.Builder()
                .proxy(new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", tunnel.port())))
                .connectTimeout(12, TimeUnit.SECONDS).readTimeout(50, TimeUnit.SECONDS)
                .followRedirects(false).followSslRedirects(false)
                .addInterceptor(chain -> {
                    Request request = chain.request();
                    if (!request.url().encodedPath().matches("/api/stream/[1-9][0-9]*")) return chain.proceed(request);
                    String access = token;
                    if (access.isEmpty()) throw new IOException("MusicCloud sign-in expired");
                    Request.Builder authenticated = request.newBuilder().url(request.url().newBuilder()
                            .setQueryParameter("token", access).build());
                    String range = request.header("Range");
                    if (range != null && range.matches("bytes=[0-9]+-")) {
                        // The server caps open-ended browser requests. Ask for the rest of the file after a seek.
                        authenticated.header("Range", range + Long.MAX_VALUE);
                    }
                    return chain.proceed(authenticated.build());
                }).build();
        return client;
    }

    void report(String songId, boolean stats, String expectedToken) {
        if (expectedToken.isEmpty() || !token.equals(expectedToken)) return;
        String base = "https://" + BuildConfig.TLS_HOST + "/api/";
        Request.Builder request = new Request.Builder().header("Authorization", "Bearer " + expectedToken);
        if (stats) {
            request.url(base + "stats/" + songId).post(RequestBody.create(new byte[0], null));
        } else {
            request.url(base + "users/me/last-played").put(RequestBody.create("{\"song_id\":" + songId + "}", JSON));
        }
        try {
            OkHttpClient current = client();
            if (!token.equals(expectedToken)) return;
            var call = current.newCall(request.build());
            call.timeout().timeout(5, TimeUnit.SECONDS);
            try (Response ignored = call.execute()) { }
        } catch (IOException ignored) { }
    }

    byte[] readArtwork(Uri uri) throws IOException {
        if (!isArtworkUri(uri)) throw new UnavailableArtwork("Unsupported cover address");
        var call = client().newCall(new Request.Builder().url(uri.toString()).build());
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

    static final class UnavailableArtwork extends IOException {
        UnavailableArtwork(String message) { super(message); }
    }

    void networkChanged() {
        MusicCloudProxy current = tunnel;
        if (current != null) current.networkChanged();
    }

    private void disconnect() {
        if (client != null) {
            client.dispatcher().cancelAll();
            client.connectionPool().evictAll();
            client = null;
        }
        if (tunnel != null) {
            tunnel.close();
            tunnel = null;
        }
    }

    synchronized void close() {
        closed = true;
        token = "";
        disconnect();
    }

    @Override public DataSource createDataSource() {
        return new DataSource() {
            private final List<TransferListener> listeners = new ArrayList<>();
            private OkHttpDataSource delegate;
            private Uri originalUri;

            @Override public void addTransferListener(TransferListener listener) {
                listeners.add(listener);
                if (delegate != null) delegate.addTransferListener(listener);
            }

            @Override public long open(DataSpec spec) throws IOException {
                if (!sameOrigin(spec.uri)) throw new IOException("Unsupported playback address");
                originalUri = spec.uri;
                delegate = new OkHttpDataSource.Factory(client()).setUserAgent("MusicCloudAndroidNative/1").createDataSource();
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
                return delegate.read(buffer, offset, length);
            }

            @Override public Uri getUri() { return originalUri; }

            @Override public Map<String, List<String>> getResponseHeaders() {
                return delegate != null ? delegate.getResponseHeaders() : Collections.emptyMap();
            }

            @Override public void close() {
                if (delegate != null) delegate.close();
                delegate = null;
                originalUri = null;
            }
        };
    }
}
