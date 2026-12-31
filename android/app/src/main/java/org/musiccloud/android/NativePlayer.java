package org.musiccloud.android;

import android.content.ComponentName;
import android.content.Context;
import android.os.Bundle;

import androidx.annotation.OptIn;
import androidx.core.content.ContextCompat;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionError;
import androidx.media3.session.SessionResult;
import androidx.media3.session.SessionToken;

import com.google.common.util.concurrent.ListenableFuture;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

@OptIn(markerClass = UnstableApi.class)
final class NativePlayer implements AutoCloseable {
    private final Context context;
    private final Runnable change;
    private final Runnable connected;
    private final Runnable failed;
    private ListenableFuture<MediaController> connecting;
    private MediaController controller;

    NativePlayer(Context context, Runnable change, Runnable connected, Runnable failed) {
        this.context = context;
        this.change = change;
        this.connected = connected;
        this.failed = failed;
    }

    MediaController controller() { return controller; }

    void connect() {
        if (connecting != null) return;
        SessionToken session = new SessionToken(context, new ComponentName(context, PlaybackService.class));
        ListenableFuture<MediaController> future = new MediaController.Builder(context, session)
                .setListener(new MediaController.Listener() {
                    @Override public void onDisconnected(MediaController disconnected) {
                        if (controller != disconnected) return;
                        close();
                        failed.run();
                    }
                    @Override public void onExtrasChanged(MediaController controller, Bundle extras) { change.run(); }
                }).buildAsync();
        connecting = future;
        future.addListener(() -> {
            if (connecting != future) return;
            try {
                controller = future.get();
            } catch (InterruptedException | ExecutionException error) {
                close();
                failed.run();
                return;
            }
            controller.addListener(new Player.Listener() {
                @Override public void onEvents(Player player, Player.Events events) { change.run(); }
            });
            connected.run();
            change.run();
        }, ContextCompat.getMainExecutor(context));
    }

    void play(List<MediaItem> items, int index, long position, boolean autoplay, int mode, float speed) {
        if (controller == null || !controller.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS)) return;
        if (!autoplay) controller.pause();
        mode(mode);
        controller.setPlaybackSpeed(speed);
        controller.setMediaItems(items, index, Math.max(0, position));
        controller.prepare();
        if (autoplay) controller.play();
    }

    void toggle() {
        if (controller == null || controller.getCurrentMediaItem() == null) return;
        if (controller.getPlayWhenReady() && controller.getPlayerError() == null
                && controller.getPlaybackState() != Player.STATE_ENDED) {
            controller.pause();
        } else {
            if (controller.getPlayerError() != null || controller.getPlaybackState() == Player.STATE_IDLE) controller.prepare();
            if (controller.getPlaybackState() == Player.STATE_ENDED) controller.seekToDefaultPosition();
            controller.play();
        }
    }

    void skip(boolean next) {
        if (controller == null) return;
        if (next) controller.seekToNextMediaItem();
        else controller.seekToPreviousMediaItem();
    }

    void seek(long position) {
        if (controller != null && controller.isCurrentMediaItemSeekable()) controller.seekTo(Math.max(0, position));
    }

    void mode(int mode) {
        if (controller == null) return;
        controller.setRepeatMode(mode == 1 ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_ALL);
        controller.setShuffleModeEnabled(mode == 2);
    }

    String quality() {
        if (controller == null) return "";
        MediaItem track = controller.getCurrentMediaItem();
        Bundle data = controller.getSessionExtras();
        return track != null && track.mediaId.equals(data.getString(PlaybackService.MEDIA_ID))
                ? data.getString(PlaybackService.QUALITY, "") : "";
    }

    boolean localAudio() {
        if (controller == null) return false;
        MediaItem track = controller.getCurrentMediaItem();
        Bundle data = controller.getSessionExtras();
        return track != null && track.mediaId.equals(data.getString(PlaybackService.MEDIA_ID))
                && data.getBoolean(PlaybackService.LOCAL_AUDIO);
    }

    boolean qualityAutoAdjusted() {
        if (controller == null) return false;
        MediaItem track = controller.getCurrentMediaItem();
        Bundle data = controller.getSessionExtras();
        return track != null && track.mediaId.equals(data.getString(PlaybackService.MEDIA_ID))
                && data.getBoolean(PlaybackService.QUALITY_AUTO_ADJUSTED, false);
    }

    boolean command(SessionCommand command, Bundle arguments, Consumer<SessionResult> callback) {
        MediaController target = controller;
        if (target == null || !target.isSessionCommandAvailable(command)) return false;
        var result = target.sendCustomCommand(command, arguments);
        result.addListener(() -> {
            if (target != controller) return;
            try { callback.accept(result.get()); }
            catch (InterruptedException | ExecutionException | CancellationException error) {
                callback.accept(new SessionResult(SessionError.ERROR_UNKNOWN));
            }
        }, ContextCompat.getMainExecutor(context));
        return true;
    }

    static long duration(MediaController controller) {
        if (controller == null || controller.getDuration() == C.TIME_UNSET) return 0;
        return controller.getDuration();
    }

    @Override public void close() {
        if (connecting == null) return;
        ListenableFuture<MediaController> future = connecting;
        connecting = null;
        controller = null;
        MediaController.releaseFuture(future);
    }
}
