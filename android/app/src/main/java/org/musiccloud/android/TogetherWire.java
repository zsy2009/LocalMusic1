package org.musiccloud.android;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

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

/** All callbacks re-enter the service looper and check socket identity before mutation. */
final class TogetherWire {
    interface Sink {
        void packet(JSONObject message);
        void changed();
    }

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
    private WebSocket socket;
    private JSONObject initial;
    private int attempts, generation;
    private long lastPong;
    private String access = "";
    String status = "未连接";
    boolean ready;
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
            data.put("type", type).put("request_id", UUID.randomUUID().toString())
                    .put("room_id", state.optString("room_id")).put("playback_id", state.optString("playback_id"))
                    .put("revision", state.optLong("revision")).put("queue_revision", state.optLong("queue_revision"));
        } catch (JSONException impossible) { throw new IllegalArgumentException(impossible); }
        return data;
    }

    void start(JSONObject message) {
        initial = message;
        attempts = 0;
        connect();
    }

    boolean pending() { return initial != null; }

    void networkChanged() {
        if (initial != null) connect();
    }

    private void connect() {
        reset();
        status = attempts == 0 ? "连接中" : "正在重连";
        sink.changed();
        Request request = new Request.Builder().url(MusicCloudEndpoint.ORIGIN + "/api/ws").build();
        socket = sockets.newWebSocket(request, new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response response) {
                main.post(() -> {
                    if (ws != socket) return;
                    try {
                        access = credentials.token();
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
        main.postDelayed(() -> { if (!ready) lost(current); }, 12000);
    }

    private void lost(WebSocket ws) {
        if (ws != socket || initial == null) return;
        reset();
        if (++attempts > 8) { fail("DISCONNECTED"); return; }
        retries++;
        status = "连接中断，正在重试";
        sink.changed();
        main.postDelayed(this::connect, (long)(Math.min(12000, 500 << attempts)
                * ThreadLocalRandom.current().nextDouble(.65, 1.15)));
    }

    void stop() {
        initial = null;
        status = "未连接";
        reset();
    }

    private void reset() {
        generation++;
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

    private void ping() {
        send(json("type","PING","client_ms",SystemClock.elapsedRealtime()));
    }

    private void heartbeat() {
        if (!ready) return;
        if (SystemClock.elapsedRealtime() - lastPong > 35000) { lost(socket); return; }
        ping();
        main.postDelayed(this::heartbeat, 15000);
    }

    private void receive(JSONObject message) {
        long now = SystemClock.elapsedRealtime();
        long server = message.optLong("server_time_ms");
        switch (message.optString("type")) {
            case "AUTH_SUCCESS" -> {
                if (message.optLong("user_id") != credentials.userId()) { fail("INVALID_TOKEN"); return; }
                clock.seed(server, now);
                lastPong = now;
                ready = true;
                status = "已连接";
                send(initial);
                heartbeat();
                for (int delay : new int[]{350, 900, 1700}) main.postDelayed(this::ping, delay);
            }
            case "PONG" -> {
                lastPong = now;
                clock.sample(message.optLong("client_ms"), server, now);
            }
            case "STATE" -> {
                JSONObject state = message.optJSONObject("state");
                if (state == null) { fail("INVALID_MESSAGE"); return; }
                attempts = 0;
                initial = json("type","RESUME_ROOM","room_id",state.optString("room_id"));
                sink.packet(message);
            }
            case "REJECT" -> {
                if ("ALREADY_JOINED".equals(message.optString("code")) && attempts > 0
                        && initial != null && "CREATE".equals(initial.optString("type")))
                    send(json("type","RECOVER"));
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
