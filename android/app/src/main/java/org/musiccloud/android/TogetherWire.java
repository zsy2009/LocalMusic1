package org.musiccloud.android;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

import static org.musiccloud.android.MusicCloudApi.json;

/**
 * All callbacks re-enter the service looper and check socket identity before mutation.
 * Implements staged reconnection aligned with server grace periods (30s member / 60s owner).
 */
final class TogetherWire {
    interface Sink {
        void packet(JSONObject message);
        void changed();
    }

    static final long SILENT_RECONNECT_MS = 2_000L;
    static final long MEMBER_RECONNECT_BUDGET_MS = 45_000L;
    static final long OWNER_RECONNECT_BUDGET_MS = 75_000L;
    static final long NETWORK_CHANGE_DEBOUNCE_MS = 300L;

    private static final OkHttpClient CLIENT = new OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).pingInterval(18, TimeUnit.SECONDS).build();
    private final Handler main = new Handler(Looper.getMainLooper());
    interface Credentials {
        long userId();
        String token() throws IOException;
        void refresh(String expired) throws IOException;
    }
    private final Credentials credentials;
    private final WebSocket.Factory sockets;
    private final Sink sink;
    final TogetherClock clock = new TogetherClock();
    final TogetherNetworkHealth health = new TogetherNetworkHealth();
    private WebSocket socket;
    private JSONObject initial;
    private int attempts, generation;
    private long lastPong;
    private long disconnectedSinceMs = -1L;
    private boolean hadRoomSession;
    private boolean ownerRole;
    private Runnable pendingNetworkReconnect;
    private long lastNetworkChangeMs = -1L;
    private String access = "";
    String status = "未连接";
    boolean ready;
    boolean serverSupportsReady;
    int retries;

    TogetherWire(MusicCloudApi api, MusicCloudApi.Account owner, Sink sink) {
        this(new Credentials() {
            public long userId() { return owner.userId; }
            public String token() throws IOException { return api.togetherToken(owner); }
            public void refresh(String expired) throws IOException { api.refreshTogether(owner, expired); }
        }, CLIENT, sink);
    }

    TogetherWire(Credentials credentials, WebSocket.Factory sockets, Sink sink) {
        this.credentials = credentials;
        this.sockets = sockets;
        this.sink = sink;
    }

    static JSONObject command(JSONObject state, String type, Object... args) {
        JSONObject data = json(args);
        try {
            data.put("type", type);
            if (!data.has("request_id")) data.put("request_id", UUID.randomUUID().toString());
            if (!data.has("room_id")) data.put("room_id", state.optString("room_id"));
            if (!data.has("playback_id")) data.put("playback_id", state.optString("playback_id"));
            if (!data.has("revision")) data.put("revision", state.optLong("revision"));
            if (!data.has("queue_revision")) data.put("queue_revision", state.optLong("queue_revision"));
        } catch (JSONException impossible) { throw new IllegalArgumentException(impossible); }
        return data;
    }

    private static JSONObject withCapabilities(JSONObject message) {
        if (message == null) return null;
        try {
            JSONObject copy = new JSONObject(message.toString());
            String type = copy.optString("type");
            if ("CREATE".equals(type) || "JOIN".equals(type) || "RESUME_ROOM".equals(type)
                    || "RECOVER".equals(type) || "GET_STATE".equals(type)) {
                copy.put("supports_ready", true);
            }
            return copy;
        } catch (JSONException ignored) {
            return message;
        }
    }

    void setOwnerRole(boolean owner) { this.ownerRole = owner; }

    void start(JSONObject message) {
        initial = withCapabilities(message);
        attempts = 0;
        disconnectedSinceMs = -1L;
        hadRoomSession = false;
        serverSupportsReady = false;
        lastNetworkChangeMs = -1L;
        health.reset();
        connect();
    }

    boolean pending() { return initial != null; }

    int generation() { return generation; }

    boolean isSilentReconnecting() {
        return !ready && hadRoomSession && initial != null && disconnectedSinceMs >= 0
                && (SystemClock.elapsedRealtime() - disconnectedSinceMs) < SILENT_RECONNECT_MS;
    }

    boolean isVisibleReconnecting() {
        return !ready && hadRoomSession && initial != null && disconnectedSinceMs >= 0
                && (SystemClock.elapsedRealtime() - disconnectedSinceMs) >= SILENT_RECONNECT_MS;
    }

    void networkChanged() {
        if (initial == null) return;
        long now = SystemClock.elapsedRealtime();
        if (lastNetworkChangeMs < 0 || now - lastNetworkChangeMs >= NETWORK_CHANGE_DEBOUNCE_MS) {
            lastNetworkChangeMs = now;
            if (pendingNetworkReconnect != null) {
                main.removeCallbacks(pendingNetworkReconnect);
                pendingNetworkReconnect = null;
            }
            connect();
            return;
        }
        if (pendingNetworkReconnect != null) main.removeCallbacks(pendingNetworkReconnect);
        long delay = Math.max(50L, NETWORK_CHANGE_DEBOUNCE_MS - (now - lastNetworkChangeMs));
        pendingNetworkReconnect = () -> {
            pendingNetworkReconnect = null;
            if (initial == null) return;
            lastNetworkChangeMs = SystemClock.elapsedRealtime();
            connect();
        };
        main.postDelayed(pendingNetworkReconnect, delay);
    }

    private void connect() {
        reset();
        if (hadRoomSession) {
            long now = SystemClock.elapsedRealtime();
            if (disconnectedSinceMs < 0) disconnectedSinceMs = now;
            status = (now - disconnectedSinceMs < SILENT_RECONNECT_MS) ? "已连接" : "正在重连";
        } else {
            status = attempts == 0 ? "连接中" : "正在重连";
        }
        sink.changed();
        Request request = new Request.Builder().url(MusicCloudEndpoint.ORIGIN + "/api/ws").build();
        socket = sockets.newWebSocket(request, new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response response) {
                main.post(() -> {
                    if (ws != socket) return;
                    try {
                        access = credentials.token();
                        // Strictly keep AUTH frame to {type, access_token} for backward compatibility.
                        ws.send(json("type","AUTH","access_token",access).toString());
                    } catch (IOException e) { fail("INVALID_TOKEN"); }
                });
            }
            @Override public void onMessage(WebSocket ws, String text) {
                main.post(() -> {
                    if (ws != socket) return;
                    try { receive(new JSONObject(text)); }
                    catch (JSONException invalid) { fail("INVALID_MESSAGE"); }
                });
            }
            @Override public void onClosing(WebSocket ws, int code, String reason) {
                ws.close(1000, "");
                main.post(() -> lost(ws));
            }
            @Override public void onFailure(WebSocket ws, Throwable error, Response response) {
                main.post(() -> {
                    if (ws != socket) return;
                    if (response != null && (response.code() == 403 || response.code() == 404)) fail("UNAVAILABLE");
                    else lost(ws);
                });
            }
        });
        WebSocket current = socket;
        main.postDelayed(() -> { if (!ready) lost(current); }, 10_000);
        if (hadRoomSession && isSilentReconnecting()) {
            long remaining = Math.max(50L, SILENT_RECONNECT_MS - (SystemClock.elapsedRealtime() - disconnectedSinceMs));
            main.postDelayed(() -> {
                if (!ready && initial != null && hadRoomSession) {
                    status = "正在重连";
                    sink.changed();
                }
            }, remaining);
        }
    }

    private void lost(WebSocket ws) {
        if (ws != socket || initial == null) return;
        reset();
        long now = SystemClock.elapsedRealtime();
        if (disconnectedSinceMs < 0) disconnectedSinceMs = now;
        long elapsed = now - disconnectedSinceMs;
        long budget = hadRoomSession
                ? (ownerRole ? OWNER_RECONNECT_BUDGET_MS : MEMBER_RECONNECT_BUDGET_MS)
                : 25_000L;
        attempts++;
        if (elapsed >= budget || (!hadRoomSession && attempts > 6)) {
            fail("DISCONNECTED");
            return;
        }
        retries++;
        status = (hadRoomSession && elapsed < SILENT_RECONNECT_MS) ? "已连接" : "正在重连";
        sink.changed();

        long baseDelay;
        if (attempts == 1) {
            baseDelay = 350L;
        } else {
            long graceWindow = ownerRole ? 62_000L : 32_000L;
            long cap = elapsed < graceWindow ? 4_000L : 8_000L;
            baseDelay = Math.min(cap, Math.round(500.0 * Math.pow(1.75, Math.min(attempts - 1, 6))));
        }
        long jittered = Math.max(200L, Math.round(baseDelay * ThreadLocalRandom.current().nextDouble(0.70, 1.15)));
        main.postDelayed(this::connect, jittered);
    }

    void stop() {
        initial = null;
        hadRoomSession = false;
        ownerRole = false;
        disconnectedSinceMs = -1L;
        serverSupportsReady = false;
        status = "未连接";
        health.reset();
        reset();
    }

    private void reset() {
        generation++;
        pendingNetworkReconnect = null;
        main.removeCallbacksAndMessages(null);
        if (socket != null) socket.close(1000, "");
        socket = null;
        access = "";
        ready = false;
    }

    private void fail(String code) {
        stop();
        sink.packet(json("type","ERROR","code",code));
    }

    boolean send(JSONObject message) {
        return ready && socket != null && socket.send(message.toString());
    }

    void pingNow() {
        if (ready) ping();
    }

    private void ping() {
        send(json("type","PING","client_ms",SystemClock.elapsedRealtime()));
    }

    private void heartbeat() {
        if (!ready) return;
        if (SystemClock.elapsedRealtime() - lastPong > 35_000) { lost(socket); return; }
        ping();
        main.postDelayed(this::heartbeat, 15_000);
    }

    private void receive(JSONObject message) {
        long now = SystemClock.elapsedRealtime();
        long server = message.optLong("server_time_ms");
        switch (message.optString("type")) {
            case "AUTH_SUCCESS" -> {
                if (message.optLong("user_id") != credentials.userId()) { fail("INVALID_TOKEN"); return; }
                serverSupportsReady = false;
                JSONArray caps = message.optJSONArray("capabilities");
                if (caps != null) {
                    for (int i = 0; i < caps.length(); i++) {
                        if ("ready".equals(caps.optString(i))) { serverSupportsReady = true; break; }
                    }
                }
                clock.seed(server, now);
                lastPong = now;
                disconnectedSinceMs = -1L;
                ready = true;
                status = "已连接";
                send(initial);
                heartbeat();
                for (int delay : new int[]{350, 900, 1700}) main.postDelayed(this::ping, delay);
            }
            case "PONG" -> {
                lastPong = now;
                clock.sample(message.optLong("client_ms"), server, now);
                if (clock.lastDelay >= 0) {
                    health.recordRttSample(clock.lastDelay);
                    sink.changed();
                }
            }
            case "STATE" -> {
                JSONObject state = message.optJSONObject("state");
                if (state == null) { fail("INVALID_MESSAGE"); return; }
                attempts = 0;
                disconnectedSinceMs = -1L;
                hadRoomSession = true;
                if (!state.isNull("prepare")) serverSupportsReady = true;
                initial = withCapabilities(json("type","RESUME_ROOM","room_id",state.optString("room_id")));
                sink.packet(message);
            }
            case "REJECT" -> {
                if ("ALREADY_JOINED".equals(message.optString("code")) && attempts > 0
                        && initial != null && "CREATE".equals(initial.optString("type")))
                    send(withCapabilities(json("type","RECOVER")));
                else sink.packet(message);
            }
            case "ERROR" -> {
                String code = message.optString("code");
                if ("TOKEN_EXPIRED".equals(code)) {
                    String expired = access;
                    reset();
                    int expected = generation;
                    new Thread(() -> {
                        try {
                            credentials.refresh(expired);
                            main.post(() -> { if (expected == generation) connect(); });
                        } catch (IOException failure) {
                            main.post(() -> { if (expected == generation) fail(code); });
                        }
                    }, "MusicCloudTogetherRefresh").start();
                } else if ("HEARTBEAT_TIMEOUT".equals(code) || "SERVICE_UNAVAILABLE".equals(code)) lost(socket);
                else fail(code);
            }
            default -> sink.packet(message);
        }
    }
}
