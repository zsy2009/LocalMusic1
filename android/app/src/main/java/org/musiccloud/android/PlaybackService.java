package org.musiccloud.android;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.MainThread;
import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.TeeAudioProcessor;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionError;
import androidx.media3.session.SessionResult;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@OptIn(markerClass = UnstableApi.class)
public final class PlaybackService extends MediaSessionService {
    static final SessionCommand SET_QUALITY = new SessionCommand("musiccloud.set_quality", Bundle.EMPTY);
    static final SessionCommand SET_ARTWORK = new SessionCommand("musiccloud.set_artwork", Bundle.EMPTY);
    static final SessionCommand SPECTRUM = new SessionCommand("musiccloud.spectrum", Bundle.EMPTY);
    static final String SPECTRUM_ENABLED = "enabled";
    static final String SPECTRUM_LEVELS = "levels";
    static final String MEDIA_ID = "mediaId";
    static final String QUALITY = "quality";
    private static final List<String> QUALITIES = Arrays.asList("original", "hires", "lossless", "high", "standard");
    // The activity and this service share the same process and main looper.
    private static WeakReference<PlaybackService> running = new WeakReference<>(null);

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reporter = Executors.newSingleThreadExecutor();
    private final PlaybackSpectrum spectrum = new PlaybackSpectrum();
    private final Map<Uri, String> observedQualities = new HashMap<>();
    private final Runnable accountChanged = () -> main.post(this::syncAccount);
    private MusicCloudApi api;
    private PlaybackTransport transport;
    private PlaybackArtwork artwork;
    private NetworkChanges networkChanges;
    private ExoPlayer player;
    private TogetherPlayer together;

    @MainThread static TogetherPlayer together() {
        PlaybackService service = running.get();
        return service == null || service.session == null ? null : service.together;
    }
    private MediaSession session;
    private MusicCloudApi.Account account;
    private String lastPlayed = "";
    private boolean reportedStats;
    private int recoveryAttempts;
    private final Runnable resumeStream = () -> {
        if (player.getPlayWhenReady() && canRetry(player.getPlayerError())) player.prepare();
    };
    private final Runnable recordStats = () -> {
        MediaItem item = player.getCurrentMediaItem();
        if (item != null && player.isPlaying()) {
            reportedStats = true;
            report(item.mediaId, true);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        api = MusicCloudApi.get(this);
        transport = new PlaybackTransport(api, (uri, quality) -> main.post(() -> {
            if (session != null && account != null && QUALITIES.contains(quality)) {
                observedQualities.put(uri, quality);
                updateQuality();
            }
        }));
        artwork = new PlaybackArtwork(getCacheDir(), transport);
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(this) {
            @Override protected AudioSink buildAudioSink(Context context, boolean floatOutput, boolean trackParams) {
                return new DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(floatOutput)
                        .setEnableAudioTrackPlaybackParams(trackParams)
                        .setAudioProcessors(new AudioProcessor[]{new TeeAudioProcessor(spectrum)})
                        .build();
            }
        };
        player = new ExoPlayer.Builder(this, renderers)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(transport)
                        .setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy(6) {
                            @Override public long getRetryDelayMsFor(LoadErrorInfo failure) {
                                int status = httpStatus(failure.exception);
                                if (status == 401 || status == 403 || PlaybackTransport.isTerminalFailure(failure.exception)) {
                                    return C.TIME_UNSET;
                                }
                                String quality = failure.loadEventInfo.dataSpec.uri.getQueryParameter("quality");
                                if (status == 503 && quality != null && !"original".equals(quality)) return C.TIME_UNSET;
                                return super.getRetryDelayMsFor(failure);
                            }
                        }))
                .setLoadControl(new DefaultLoadControl.Builder()
                        .setBufferDurationsMs(25_000, 60_000, 1_200, 3_500)
                        .setPrioritizeTimeOverSizeThresholds(true).build())
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build();
        Intent openApp = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        together = new TogetherPlayer(this, player);
        session = new MediaSession.Builder(this, together)
                .setCallback(new Controls())
                .setSessionActivity(PendingIntent.getActivity(this, 0, openApp,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                .setBitmapLoader(artwork)
                .build();
        // A restored selection should only show in the system once playback has started.
        setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER);
        api.watchAccount(accountChanged);
        syncAccount();
        player.addListener(new Player.Listener() {
            @Override public void onEvents(Player state, Player.Events events) {
                if (session == null) return;
                if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED,
                        Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                        Player.EVENT_PLAYBACK_STATE_CHANGED)) {
                    artwork.updateWindow(state);
                }
                if (!events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_PLAY_WHEN_READY_CHANGED)) return;
                updateQuality();
                if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) || !state.getPlayWhenReady()) {
                    main.removeCallbacks(resumeStream);
                    recoveryAttempts = 0;
                }
                if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) reportedStats = false;
                main.removeCallbacks(recordStats);
                if (together.active()) return;
                MediaItem item = state.getCurrentMediaItem();
                if (item != null && events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                    PlaybackSource.remember(getSharedPreferences("native_preferences", MODE_PRIVATE), item);
                }
                if (item == null || !state.isPlaying()) return;
                recoveryAttempts = 0;
                if (!item.mediaId.equals(lastPlayed)) {
                    lastPlayed = item.mediaId;
                    report(item.mediaId, false);
                }
                if (!reportedStats) main.postDelayed(recordStats, 30_000);
            }

            @Override public void onPlayerError(PlaybackException error) {
                if (session == null) return;
                MediaItem item = player.getCurrentMediaItem();
                if (item == null || item.localConfiguration == null) return;
                if (httpStatus(error) == 503 && !"original".equals(requestedQuality(item))) {
                    changeQuality("original");
                } else if (player.getPlayWhenReady() && canRetry(error)) {
                    main.removeCallbacks(resumeStream);
                    main.postDelayed(resumeStream, PlaybackTransport.retryDelay(recoveryAttempts));
                    recoveryAttempts = Math.min(4, recoveryAttempts + 1);
                }
            }
        });
        networkChanges = new NetworkChanges(this, main, () -> {
            transport.networkChanged();
            if (together.wire != null) together.wire.networkChanged();
            artwork.networkAvailable();
            if (!player.getPlayWhenReady() || !canRetry(player.getPlayerError())) return;
            main.removeCallbacks(resumeStream);
            player.prepare();
        });
        running = new WeakReference<>(this);
    }

    @MainThread static void stopForAppExit(Context context) {
        PlaybackService service = running.get();
        if (service == null) {
            context.stopService(new Intent(context, PlaybackService.class));
            return;
        }
        // Release the session first so controllers such as the lock screen disconnect too.
        service.releasePlayback();
        service.stopForeground(STOP_FOREGROUND_REMOVE);
        service.stopSelf();
    }

    @Override public MediaSession onGetSession(MediaSession.ControllerInfo controller) {
        return controller.getUid() == getApplicationInfo().uid || controller.isTrusted() ? session : null;
    }

    private final class Controls implements MediaSession.Callback {
        @Override public MediaSession.ConnectionResult onConnect(MediaSession session, MediaSession.ControllerInfo controller) {
            var defaults = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS;
            var playerCommands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                    .remove(Player.COMMAND_SET_MEDIA_ITEM).remove(Player.COMMAND_CHANGE_MEDIA_ITEMS).build();
            if (controller.getUid() != getApplicationInfo().uid) {
                return MediaSession.ConnectionResult.accept(defaults, playerCommands);
            }
            var commands = defaults.buildUpon().add(SET_QUALITY).add(SET_ARTWORK).add(SPECTRUM).build();
            return MediaSession.ConnectionResult.accept(commands, MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS);
        }

        @Override public ListenableFuture<List<MediaItem>> onAddMediaItems(MediaSession session,
                MediaSession.ControllerInfo controller, List<MediaItem> items) {
            syncAccount();
            if (controller.getUid() != getApplicationInfo().uid || account == null) {
                return Futures.immediateFailedFuture(new SecurityException("MusicCloud sign-in required"));
            }
            List<MediaItem> resolved = new ArrayList<>(items.size());
            for (MediaItem item : items) {
                if (!item.mediaId.matches("[1-9][0-9]*")) {
                    return Futures.immediateFailedFuture(new IllegalArgumentException("Invalid song ID"));
                }
                MediaMetadata metadata = item.mediaMetadata;
                Uri cover = PlaybackTransport.isArtworkUri(metadata.artworkUri) ? metadata.artworkUri : null;
                MediaItem source = new MediaItem.Builder().setMediaId(item.mediaId)
                        .setMediaMetadata(metadata.buildUpon().setArtworkUri(cover).build()).build();
                resolved.add(withQuality(source, qualityOrOriginal(requestedQuality(item))));
            }
            return Futures.immediateFuture(resolved);
        }

        @Override public ListenableFuture<SessionResult> onCustomCommand(MediaSession session,
                MediaSession.ControllerInfo controller, SessionCommand command, Bundle args) {
            if (controller.getUid() != getApplicationInfo().uid) {
                return result(SessionError.ERROR_PERMISSION_DENIED);
            }
            syncAccount();
            if (account == null) return result(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED);
            if (SET_QUALITY.equals(command)) {
                String quality = qualityOrOriginal(args.getString(QUALITY, "original"));
                MediaItem current = player.getCurrentMediaItem();
                if (current != null && args.getBoolean("preferred")) {
                    int index = player.getCurrentMediaItemIndex();
                    updateQueueQuality(0, index, quality);
                    updateQueueQuality(index + 1, player.getMediaItemCount(), quality);
                    changeQuality(quality);
                } else if (current != null && current.mediaId.equals(args.getString(MEDIA_ID))) {
                    changeQuality(quality);
                }
            } else if (SET_ARTWORK.equals(command)) {
                updateArtwork(args.getString(MEDIA_ID, ""), PlaybackTransport.artworkUri(args.getString("cover", "")));
            } else if (SPECTRUM.equals(command)) {
                spectrum.setEnabled(args.getBoolean(SPECTRUM_ENABLED));
                Bundle response = new Bundle();
                response.putByteArray(SPECTRUM_LEVELS, spectrum.levels());
                return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS, response));
            } else {
                return result(SessionError.ERROR_NOT_SUPPORTED);
            }
            return result(SessionResult.RESULT_SUCCESS);
        }
    }

    private static ListenableFuture<SessionResult> result(int code) {
        return Futures.immediateFuture(new SessionResult(code));
    }

    private void syncAccount() {
        MusicCloudApi.Account next = api.activeAccount();
        if (session == null || account == next) return;
        player.pause();
        player.stop();
        player.clearMediaItems();
        together.disconnect(true);
        account = next;
        transport.authorize(next);
        observedQualities.clear();
        lastPlayed = "";
        reportedStats = false;
        spectrum.setEnabled(false);
        updateQuality();
    }

    private void changeQuality(String quality) {
        MediaItem item = player.getCurrentMediaItem();
        if (item == null || requestedQuality(item).equals(quality)) return;
        int index = player.getCurrentMediaItemIndex();
        long position = player.getCurrentPosition();
        player.replaceMediaItem(index, withQuality(item, quality));
        player.seekTo(index, position);
        player.prepare();
        updateQuality();
    }

    private void updateQueueQuality(int start, int end, String quality) {
        if (start >= end) return;
        List<MediaItem> updated = new ArrayList<>(end - start);
        for (int index = start; index < end; index++) {
            MediaItem item = player.getMediaItemAt(index);
            updated.add(requestedQuality(item).equals(quality) ? item : withQuality(item, quality));
        }
        player.replaceMediaItems(start, end, updated);
    }

    static MediaItem withQuality(MediaItem item, String quality) {
        Bundle extras = item.mediaMetadata.extras == null ? new Bundle() : new Bundle(item.mediaMetadata.extras);
        extras.putString(QUALITY, quality);
        return item.buildUpon().setUri(PlaybackTransport.streamUri(item.mediaId, quality))
                .setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build()).build();
    }

    private void updateArtwork(String id, Uri cover) {
        for (int i = 0; i < player.getMediaItemCount(); i++) {
            MediaItem item = player.getMediaItemAt(i);
            if (item.mediaId.equals(id) && !Objects.equals(item.mediaMetadata.artworkUri, cover)) {
                player.replaceMediaItem(i, item.buildUpon()
                        .setMediaMetadata(item.mediaMetadata.buildUpon().setArtworkUri(cover).build()).build());
            }
        }
    }

    private static String requestedQuality(MediaItem item) {
        Bundle extras = item.mediaMetadata.extras;
        return extras == null ? "original" : extras.getString(QUALITY, "original");
    }

    private static String qualityOrOriginal(String value) {
        return QUALITIES.contains(value) ? value : "original";
    }

    private void updateQuality() {
        MediaItem current = player.getCurrentMediaItem();
        Bundle extras = new Bundle();
        if (current != null && current.localConfiguration != null) {
            extras.putString(MEDIA_ID, current.mediaId);
            extras.putString(QUALITY, observedQualities.getOrDefault(current.localConfiguration.uri, requestedQuality(current)));
        }
        Bundle old = session.getSessionExtras();
        if (!old.getString(MEDIA_ID, "").equals(extras.getString(MEDIA_ID, ""))
                || !old.getString(QUALITY, "").equals(extras.getString(QUALITY, ""))) {
            session.setSessionExtras(extras);
        }
    }

    static int httpStatus(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpDataSource.InvalidResponseCodeException http) return http.responseCode;
        }
        return 0;
    }

    static boolean canRetry(PlaybackException error) {
        if (error == null || PlaybackTransport.isTerminalFailure(error)) return false;
        int status = httpStatus(error);
        if (status != 0) return status == 408 || status == 429 || status >= 500;
        return error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                || error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                || error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED;
    }

    private void report(String id, boolean stats) {
        MusicCloudApi.Account owner = account;
        if (owner != null) reporter.execute(() -> transport.report(id, stats, owner));
    }

    @Override public void onDestroy() {
        if (running.get() == this) running.clear();
        releasePlayback();
        super.onDestroy();
    }

    private void releasePlayback() {
        if (session == null) return;
        together.disconnect(false);
        api.unwatchAccount(accountChanged);
        networkChanges.close();
        main.removeCallbacksAndMessages(null);
        MediaSession released = session;
        session = null;
        account = null;
        released.release();
        artwork.close();
        reporter.shutdownNow();
        new Thread(transport::close, "MusicCloudPlaybackDisconnect").start();
        player.release();
    }
}
