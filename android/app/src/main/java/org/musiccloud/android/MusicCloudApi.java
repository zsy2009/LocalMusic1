package org.musiccloud.android;

import android.content.Context;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.File;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLException;

import okhttp3.Cache;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

final class MusicCloudApi {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static MusicCloudApi instance;

    private final Object accountLock = new Object();
    private final Object refreshLock = new Object();
    private final CopyOnWriteArrayList<Runnable> accountListeners = new CopyOnWriteArrayList<>();
    private final SessionStore store;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).build();
    private final OkHttpClient images;
    private final CoverCache coverCache;
    private volatile Account account;
    private int accountGeneration;

    static synchronized MusicCloudApi get(Context context) {
        if (instance == null) instance = new MusicCloudApi(context.getApplicationContext());
        return instance;
    }

    private MusicCloudApi(Context context) {
        store = new SessionStore(context);
        coverCache = new CoverCache(context);
        images = client.newBuilder().callTimeout(12, TimeUnit.SECONDS)
                .cache(new Cache(new File(context.getCacheDir(), "covers"), 48L * 1024 * 1024)).build();
    }

    Account activeAccount() { return account; }

    String togetherToken(Account owner) throws SessionExpired {
        if (owner == null || owner != account) throw new SessionExpired();
        return owner.tokens.access;
    }

    void refreshTogether(Account owner, String expired) throws IOException {
        Tokens credentials = owner.tokens;
        if (credentials.access.equals(expired)) refresh(owner, credentials);
    }
    boolean canRestore() { return account != null || store.hasSession(); }
    void watchAccount(Runnable listener) { accountListeners.add(listener); }
    void unwatchAccount(Runnable listener) { accountListeners.remove(listener); }

    Account restore() throws IOException {
        Account restored;
        synchronized (accountLock) {
            if (account != null) return account;
            String value = store.read();
            if (value.isEmpty()) throw new SessionExpired();
            try {
                restored = new Account(tokens(new JSONObject(value)));
            } catch (JSONException | IOException error) {
                store.clear();
                throw new SessionExpired();
            }
            account = restored;
        }
        notifyAccount();
        return restored;
    }

    Account signIn(String username, String password) throws IOException {
        int generation;
        synchronized (accountLock) { generation = accountGeneration; }
        Tokens credentials = tokens(post(null, "/api/auth/login", json("username", username, "password", password)));
        Account signedIn = new Account(credentials);
        synchronized (accountLock) {
            if (accountGeneration != generation) throw new SessionExpired();
            store.save(credentials.serialize());
            account = signedIn;
            accountGeneration++;
        }
        notifyAccount();
        return signedIn;
    }

    void signOut() { expire(null); }

    private void expire(Account expected) {
        synchronized (accountLock) {
            if (expected != null && expected != account) return;
            account = null;
            accountGeneration++;
            store.clear();
        }
        notifyAccount();
    }

    void identify(Account owner, long id) {
        if (account != owner || owner.userId == id) return;
        owner.userId = id;
        notifyAccount();
    }

    private void notifyAccount() {
        for (Runnable listener : accountListeners) listener.run();
    }

    Response authenticated(Account expected, Request request, boolean queryToken, Sender sender) throws IOException {
        if (expected == null || expected != account) throw new SessionExpired();
        Tokens previous = expected.tokens;
        Response response = sender.send(authorized(request, previous, queryToken));
        if (response.code() != 401) return response;
        response.close();
        Tokens refreshed = refresh(expected, previous);
        if (expected != account) throw new SessionExpired();
        return sender.send(authorized(request, refreshed, queryToken));
    }

    private Tokens refresh(Account expected, Tokens previous) throws IOException {
        synchronized (refreshLock) {
            if (expected != account) throw new SessionExpired();
            if (previous != expected.tokens) return expected.tokens;
            Tokens updated;
            try {
                updated = tokens(post(null, "/api/auth/refresh", json("refresh_token", previous.refresh)));
            } catch (HttpError error) {
                if (error.status == 401 || error.status == 403 || error.status == 404) {
                    expire(expected);
                    if (error.status == 401) throw new SessionExpired();
                }
                throw error;
            }
            synchronized (accountLock) {
                if (expected != account) throw new SessionExpired();
                expected.tokens = updated;
                try { store.save(updated.serialize()); }
                catch (IOException ignored) { store.clear(); }
            }
            return updated;
        }
    }

    private static Request authorized(Request request, Tokens credentials, boolean queryToken) {
        if (!MusicCloudEndpoint.matches(request.url())) throw new IllegalArgumentException("Invalid service address");
        Request.Builder builder = request.newBuilder();
        if (queryToken) {
            builder.url(request.url().newBuilder().setQueryParameter("token", credentials.access).build());
        } else {
            builder.header("Authorization", "Bearer " + credentials.access);
        }
        return builder.build();
    }

    JSONObject get(Account owner, String path) throws IOException {
        return object(request(owner, request(path).get().build(), path.startsWith("/api/song_info/")));
    }

    JSONArray list(Account owner, String path) throws IOException {
        return array(request(owner, request(path).get().build(), false));
    }

    JSONObject post(Account owner, String path, JSONObject body) throws IOException {
        return object(request(owner, request(path).post(body(body)).build(), false));
    }

    JSONObject translateLyrics(Account owner, long id, String revision) throws IOException {
        String path = "/api/lyrics/" + id + "/translation?revision=" + Uri.encode(revision);
        Request translation = request(path).post(body(json())).build();
        var slowClient = client.newBuilder().readTimeout(90, TimeUnit.SECONDS).build();
        return object(request(owner, translation, false, req -> slowClient.newCall(req).execute()));
    }

    JSONObject put(Account owner, String path, JSONObject body) throws IOException {
        return object(request(owner, request(path).put(body(body)).build(), false));
    }

    void delete(Account owner, String path) throws IOException {
        request(owner, request(path).delete().build(), false);
    }

    JSONObject upload(Account owner, String path, RequestBody body) throws IOException {
        return object(request(owner, request(path).post(body).build(), false));
    }

    Response download(Account owner, String path) throws IOException {
        if (!path.matches("/api/(?:ticket|announcement)-attachments/[1-9][0-9]*")) {
            throw new IOException("附件地址无效。");
        }
        return checked(authenticated(owner, request(path).get().build(), false, this::executeDownload));
    }

    Response downloadSong(Account owner, long id, String quality, android.net.Network route,
                          long offset, String validator, java.util.function.Consumer<Call> track) throws IOException {
        Request.Builder audio = request("/api/stream/" + id + "?quality=" + Uri.encode(quality))
                .header("Accept-Encoding", "identity").get();
        if (offset > 0) audio.header("Range", "bytes=" + offset + "-" + Long.MAX_VALUE)
                .header("If-Range", validator);
        // Bind both DNS and sockets. A default-route switch cannot silently move a retry to cellular.
        OkHttpClient download = client.newBuilder().socketFactory(route.getSocketFactory())
                .dns(host -> java.util.Arrays.asList(route.getAllByName(host)))
                .retryOnConnectionFailure(false).build();
        return checked(authenticated(owner, audio.build(), true, request -> {
            Call call = download.newCall(request);
            call.timeout().clearTimeout();
            track.accept(call);
            return call.execute();
        }));
    }

    byte[] readImage(Uri uri) throws IOException {
        byte[] saved = coverCache.read(uri);
        return saved == null ? readRemoteImage(uri, request -> images.newCall(request).execute()) : saved;
    }

    CoverCache coverCache() { return coverCache; }

    private byte[] readRemoteImage(Uri uri, Sender sender) throws IOException {
        if (uri == null || !MusicCloudEndpoint.matches(uri)) throw new IOException("封面地址无效。");
        try (Response response = checked(sender.send(new Request.Builder().url(uri.toString()).build()))) {
            var body = response.body();
            if (body == null || body.contentLength() > CoverCache.MAX_IMAGE_BYTES
                    || body.source().request(CoverCache.MAX_IMAGE_BYTES + 1L)) {
                throw new IOException("图片大小超出限制。");
            }
            return body.source().readByteArray();
        }
    }

    void clearImages() throws IOException { images.cache().evictAll(); }

    void cancelRequests() {
        // The image client shares the API client's dispatcher.
        client.dispatcher().cancelAll();
    }

    void networkChanged() {
        client.dispatcher().executorService().execute(() -> client.connectionPool().evictAll());
    }

    private Object request(Account owner, Request request, boolean queryToken) throws IOException {
        return request(owner, request, queryToken, this::execute);
    }

    private Object request(Account owner, Request request, boolean queryToken, Sender sender) throws IOException {
        try (Response response = checked(owner == null ? sender.send(request)
                : authenticated(owner, request, queryToken, sender))) {
            if (response.body() == null || response.code() == 204) return new JSONObject();
            try { return new JSONTokener(response.body().string()).nextValue(); }
            catch (JSONException error) { throw new IOException("服务器返回的数据格式有误。", error); }
        }
    }

    private Response execute(Request request) throws IOException {
        return client.newCall(request).execute();
    }

    private Response executeDownload(Request request) throws IOException {
        var call = client.newCall(request);
        call.timeout().clearTimeout();
        return call.execute();
    }

    private static Response checked(Response response) throws IOException {
        if (response.isSuccessful()) return response;
        try (response) {
            int status = response.code();
            Object detail = null;
            try { detail = new JSONObject(response.peekBody(16_384).string()).opt("detail"); }
            catch (JSONException ignored) { }
            String message = detail instanceof JSONObject object ? text(object, "message")
                    : detail instanceof String value ? value : "";
            throw new HttpError(status, message);
        }
    }

    static String describe(Exception error) {
        if (error instanceof SessionExpired) return "登录已过期，请重新登录。";
        if (error instanceof HttpError failure) {
            return switch (failure.getMessage()) {
                case "Invalid username or password" -> "用户名或密码错误。";
                case "Old password is incorrect", "Incorrect old password" -> "原密码错误。";
                case "" -> "服务器请求失败（HTTP " + failure.status + "）。";
                default -> failure.getMessage();
            };
        }
        if (error instanceof SSLException) return "服务器证书验证失败。";
        if (error instanceof SocketTimeoutException) return "连接超时，请重试。";
        String message = error.getMessage();
        if (message != null && message.matches("(?s).*?[\\u4E00-\\u9FFF].*")) return message;
        return "请求失败，请检查网络后重试。";
    }

    static JSONObject json(Object... pairs) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException error) { throw new IllegalArgumentException(error); }
        return result;
    }

    static String text(JSONObject object, String key) {
        return object.isNull(key) ? "" : object.optString(key, "");
    }

    private static JSONObject object(Object value) throws IOException {
        if (value instanceof JSONObject object) return object;
        throw new IOException("服务器返回的数据格式有误。");
    }

    private static JSONArray array(Object value) throws IOException {
        if (value instanceof JSONArray items) return items;
        throw new IOException("服务器返回的列表格式有误。");
    }

    private static Tokens tokens(JSONObject object) throws IOException {
        String access = text(object, "access_token");
        String refresh = text(object, "refresh_token");
        if (!access.matches("[A-Za-z0-9._-]{1,8192}") || !refresh.matches("[A-Za-z0-9._-]{1,8192}")) {
            throw new IOException("服务器未返回有效的登录状态。");
        }
        return new Tokens(access, refresh);
    }

    static Request.Builder request(String path) {
        HttpUrl address = HttpUrl.get(MusicCloudEndpoint.ORIGIN + path);
        if (!path.startsWith("/") || !MusicCloudEndpoint.matches(address)) throw new IllegalArgumentException("Invalid service address");
        return new Request.Builder().url(address).header("User-Agent", "MusicCloudAndroidNative/" + BuildConfig.VERSION_NAME);
    }

    private static RequestBody body(JSONObject json) { return RequestBody.create(json.toString(), JSON); }

    static final class Account {
        private volatile Tokens tokens;
        volatile long userId;
        private Account(Tokens tokens) { this.tokens = tokens; }
    }

    private record Tokens(String access, String refresh) {
        String serialize() { return json("access_token", access, "refresh_token", refresh).toString(); }
    }

    static final class HttpError extends IOException {
        final int status;
        HttpError(int status, String message) { super(message); this.status = status; }
    }

    static final class SessionExpired extends IOException { }

    final class CoverRequests {
        private final Set<Call> active = ConcurrentHashMap.newKeySet();
        private volatile boolean cancelled;

        JSONArray catalog(Account owner) throws IOException {
            if (owner == null) throw new SessionExpired();
            return withCalls(client, sender -> array(request(owner, request("/api/songs").get().build(), false, sender)));
        }

        byte[] image(Uri uri) throws IOException { return withCalls(images, sender -> readRemoteImage(uri, sender)); }

        void cancel() {
            cancelled = true;
            for (Call call : active) call.cancel();
        }

        private <T> T withCalls(OkHttpClient client, CoverRequest<T> job) throws IOException {
            var calls = new ArrayList<Call>(1);
            try {
                return job.run(request -> {
                    Call call = client.newCall(request);
                    calls.add(call);
                    active.add(call);
                    if (cancelled) call.cancel();
                    return call.execute();
                });
            } finally { active.removeAll(calls); }
        }
    }

    private interface CoverRequest<T> { T run(Sender sender) throws IOException; }
    interface Sender { Response send(Request request) throws IOException; }
}
