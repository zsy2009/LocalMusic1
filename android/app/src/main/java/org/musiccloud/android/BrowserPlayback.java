package org.musiccloud.android;

import android.content.ComponentName;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionError;
import androidx.media3.session.SessionResult;
import androidx.media3.session.SessionToken;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebViewFeature;

import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Connects the visible WebView to the independent media session. Runs on the main thread. */
@OptIn(markerClass = UnstableApi.class)
final class BrowserPlayback {
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor executor = main::post;
    private ListenableFuture<MediaController> connection;
    private MediaController controller;
    private JavaScriptReplyProxy reply;
    private String token = "";
    private int attachment;
    private boolean ready;
    private boolean visible;
    private boolean readingSpectrum;

    private final Runnable publish = () -> {
        if (visible && ready) sendState("state", 0, false);
        scheduleProgress();
    };

    BrowserPlayback(Context context) {
        this.context = context.getApplicationContext();
    }

    void message(String input, JavaScriptReplyProxy sender) throws JSONException {
        JSONObject data = new JSONObject(input);
        String type = data.getString("type");
        if ("attach".equals(type)) {
            token = data.getString("token");
            reply = sender;
            ready = false;
            attachment++;
            if (controller != null) authorize();
            else if (connection == null) connect();
            return;
        }
        if (!ready || controller == null || token.isEmpty()) return;
        switch (type) {
            case "queue" -> {
                int request = data.getInt("request");
                Bundle args = new Bundle();
                args.putString("queue", data.getJSONObject("queue").toString());
                command(PlaybackService.SET_QUEUE, args, result -> {
                    if (result.resultCode == SessionResult.RESULT_SUCCESS) sendState("loaded", request, false);
                    else send("failed", request, null);
                });
            }
            case "artwork" -> {
                Bundle args = new Bundle();
                args.putString(PlaybackService.MEDIA_ID, data.getString("id"));
                args.putString("cover", data.getString("cover"));
                controller.sendCustomCommand(PlaybackService.SET_ARTWORK, args);
            }
            case "play" -> {
                if (controller.getPlaybackState() == Player.STATE_IDLE) controller.prepare();
                if (controller.getPlaybackState() == Player.STATE_ENDED) controller.seekToDefaultPosition();
                controller.play();
            }
            case "pause" -> controller.pause();
            case "seek" -> controller.seekTo(Math.max(0, Math.round(data.getDouble("position") * 1000)));
            case "next" -> skip(true);
            case "previous" -> skip(false);
            case "mode" -> {
                int mode = data.getInt("mode");
                controller.setRepeatMode(mode == 1 ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_ALL);
                controller.setShuffleModeEnabled(mode == 2);
            }
            case "speed" -> controller.setPlaybackSpeed((float) Math.max(.25, Math.min(4, data.getDouble("speed"))));
            case "mute" -> controller.setVolume(data.getBoolean("muted") ? 0f : 1f);
            case "spectrum" -> readSpectrum(visible && data.getBoolean("enabled"));
            default -> { }
        }
    }

    private void connect() {
        SessionToken session = new SessionToken(context, new ComponentName(context, PlaybackService.class));
        var pending = new MediaController.Builder(context, session).setListener(new MediaController.Listener() {
            @Override public void onDisconnected(MediaController lost) {
                if (controller == lost) {
                    send("unavailable", 0, null);
                    detach();
                }
            }

            @Override public void onExtrasChanged(MediaController player, Bundle extras) {
                if (controller == player) scheduleUpdate();
            }
        }).buildAsync();
        connection = pending;
        Futures.addCallback(pending, new FutureCallback<MediaController>() {
            @Override public void onSuccess(MediaController player) {
                if (connection != pending) return;
                controller = player;
                controller.addListener(new Player.Listener() {
                    @Override public void onEvents(Player player, Player.Events events) { scheduleUpdate(); }
                });
                authorize();
            }

            @Override public void onFailure(Throwable error) {
                if (connection == pending) {
                    send("unavailable", 0, null);
                    detach();
                }
            }
        }, executor);
    }

    private void authorize() {
        Bundle args = new Bundle();
        args.putString("token", token);
        command(PlaybackService.AUTHORIZE, args, result -> {
            if (result.resultCode != SessionResult.RESULT_SUCCESS) {
                send("unavailable", 0, null);
                return;
            }
            ready = true;
            sendState("attached", 0, true);
            scheduleProgress();
        });
    }

    private void command(SessionCommand command, Bundle args, Consumer<SessionResult> done) {
        MediaController source = controller;
        int request = attachment;
        Futures.addCallback(source.sendCustomCommand(command, args), new FutureCallback<SessionResult>() {
            @Override public void onSuccess(SessionResult result) {
                if (controller == source && request == attachment) done.accept(result);
            }

            @Override public void onFailure(Throwable error) {
                onSuccess(new SessionResult(SessionError.ERROR_SESSION_DISCONNECTED));
            }
        }, executor);
    }

    private void skip(boolean next) {
        if (controller.getMediaItemCount() == 0) return;
        int index = next ? controller.getNextMediaItemIndex() : controller.getPreviousMediaItemIndex();
        if (index == C.INDEX_UNSET) index = next ? 0 : controller.getMediaItemCount() - 1;
        controller.seekToDefaultPosition(index);
        if (controller.getPlaybackState() == Player.STATE_IDLE) controller.prepare();
        controller.play();
    }

    private void readSpectrum(boolean enabled) {
        if (controller == null || (!enabled && !readingSpectrum)) return;
        readingSpectrum = enabled;
        Bundle args = new Bundle();
        args.putBoolean("enabled", enabled);
        command(PlaybackService.SPECTRUM, args, result -> {
            byte[] levels = result.extras.getByteArray("levels");
            if (visible && readingSpectrum && enabled && levels != null && levels.length != 0) {
                send("spectrum", 0, Base64.encodeToString(levels, Base64.NO_WRAP));
            }
        });
    }

    private void scheduleUpdate() {
        main.removeCallbacks(publish);
        if (visible && ready) main.post(publish);
    }

    private void scheduleProgress() {
        main.removeCallbacks(publish);
        if (visible && ready && controller != null && controller.isPlaying()) main.postDelayed(publish, 250);
    }

    void setVisible(boolean visible) {
        this.visible = visible;
        if (!visible) readSpectrum(false);
        scheduleUpdate();
    }

    void signOut() {
        if (controller == null) return;
        Bundle args = new Bundle();
        args.putString("token", "");
        controller.sendCustomCommand(PlaybackService.AUTHORIZE, args);
    }

    void detach() {
        main.removeCallbacks(publish);
        readSpectrum(false);
        attachment++;
        ready = false;
        token = "";
        reply = null;
        controller = null;
        if (connection != null) {
            var old = connection;
            connection = null;
            MediaController.releaseFuture(old);
        }
    }

    private void sendState(String type, int request, boolean includeQueue) {
        try {
            MediaItem item = controller.getCurrentMediaItem();
            String id = item == null ? "" : item.mediaId;
            Bundle extras = controller.getSessionExtras();
            Bundle itemExtras = item == null ? null : item.mediaMetadata.extras;
            String requested = itemExtras == null ? "original" : itemExtras.getString(PlaybackService.QUALITY, "original");
            String quality = id.equals(extras.getString(PlaybackService.MEDIA_ID))
                    ? extras.getString(PlaybackService.QUALITY, requested) : requested;
            long duration = controller.getDuration();
            int mode = controller.getRepeatMode() == Player.REPEAT_MODE_ONE ? 1 : controller.getShuffleModeEnabled() ? 2 : 0;
            var error = controller.getPlayerError();
            boolean playbackError = error != null && !PlaybackService.canRetry(error);
            JSONObject state = new JSONObject()
                    .put("id", id).put("index", controller.getCurrentMediaItemIndex())
                    .put("position", controller.getCurrentPosition() / 1000.0)
                    .put("duration", duration == C.TIME_UNSET ? JSONObject.NULL : duration / 1000.0)
                    .put("paused", !controller.getPlayWhenReady() || controller.getPlaybackState() == Player.STATE_ENDED || playbackError)
                    .put("playing", controller.isPlaying()).put("quality", quality)
                    .put("mode", mode).put("speed", controller.getPlaybackParameters().speed)
                    .put("muted", controller.getVolume() == 0f)
                    .put("error", playbackError ? Math.max(1, PlaybackService.httpStatus(error)) : 0);
            if (includeQueue) {
                JSONArray ids = new JSONArray();
                for (int i = 0; i < controller.getMediaItemCount(); i++) ids.put(controller.getMediaItemAt(i).mediaId);
                state.put("queue", ids);
            }
            send(type, request, state);
        } catch (JSONException ignored) { }
    }

    private void send(String type, int request, Object payload) {
        if (reply == null || !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return;
        try {
            reply.postMessage(new JSONObject().put("type", type).put("request", request).put("data", payload).toString());
        } catch (JSONException | IllegalStateException ignored) { }
    }
}
