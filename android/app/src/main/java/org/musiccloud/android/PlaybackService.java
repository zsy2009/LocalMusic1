package org.musiccloud.android;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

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

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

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
    static final SessionCommand AUTHORIZE = new SessionCommand("musiccloud.authorize", Bundle.EMPTY);
    static final SessionCommand SET_QUEUE = new SessionCommand("musiccloud.set_queue", Bundle.EMPTY);
    static final SessionCommand SET_ARTWORK = new SessionCommand("musiccloud.set_artwork", Bundle.EMPTY);
    static final SessionCommand SPECTRUM = new SessionCommand("musiccloud.spectrum", Bundle.EMPTY);
    static final String MEDIA_ID = "mediaId";
    static final String QUALITY = "quality";
    private static final List<String> QUALITIES = Arrays.asList("original", "hires", "lossless", "high", "standard");

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reporter = Executors.newSingleThreadExecutor();
    private final PlaybackSpectrum spectrum = new PlaybackSpectrum();
    private final Map<Uri, String> observedQualities = new HashMap<>();
    private PlaybackTransport transport;
    private PlaybackArtwork artwork;
    private NetworkChanges networkChanges;
    private ExoPlayer player;
    private MediaSession session;
    private String accessToken = "";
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
        transport = new PlaybackTransport(getApplicationContext(), (uri, quality) -> main.post(() -> {
            if (session != null && !accessToken.isEmpty() && QUALITIES.contains(quality)) {
                observedQualities.put(uri, quality);
                updateQuality();
            }
        }));
        artwork = new PlaybackArtwork(getCacheDir(), transport);
        networkChanges = new NetworkChanges(this, main, () -> reporter.execute(() -> {
            transport.networkChanged();
            main.post(() -> {
                if (session == null) return;
                artwork.networkAvailable();
                if (!player.getPlayWhenReady() || !canRetry(player.getPlayerError())) return;
                main.removeCallbacks(resumeStream);
                player.prepare();
            });
        }));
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
                                if (status == 401 || status == 403 || isTerminalConnectionError(failure.exception)) {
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
        session = new MediaSession.Builder(this, player)
                .setCallback(new Controls())
                .setSessionActivity(PendingIntent.getActivity(this, 0, openApp,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                .setBitmapLoader(artwork)
                .build();
        // A restored selection should only show in the system once playback has started.
        setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER);
        player.addListener(new Player.Listener() {
            @Override public void onEvents(Player state, Player.Events events) {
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
                    reportedStats = false;
                }
                main.removeCallbacks(recordStats);
                MediaItem item = state.getCurrentMediaItem();
                if (item == null || !state.isPlaying()) return;
                recoveryAttempts = 0;
                if (!item.mediaId.equals(lastPlayed)) {
                    lastPlayed = item.mediaId;
                    report(item.mediaId, false);
                }
                if (!reportedStats) main.postDelayed(recordStats, 30_000);
            }

            @Override public void onPlayerError(PlaybackException error) {
                MediaItem item = player.getCurrentMediaItem();
                if (item == null || item.localConfiguration == null) return;
                if (httpStatus(error) == 503 && !"original".equals(requestedQuality(item))) {
                    int index = player.getCurrentMediaItemIndex();
                    long position = player.getCurrentPosition();
                    player.replaceMediaItem(index, withQuality(item, "original"));
                    player.seekTo(index, position);
                    player.prepare();
                } else if (player.getPlayWhenReady() && canRetry(error)) {
                    main.removeCallbacks(resumeStream);
                    main.postDelayed(resumeStream, MusicCloudProxy.retryDelay(recoveryAttempts));
                    recoveryAttempts = Math.min(4, recoveryAttempts + 1);
                }
            }
        });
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
            var commands = defaults.buildUpon().add(AUTHORIZE).add(SET_QUEUE).add(SET_ARTWORK).add(SPECTRUM).build();
            return MediaSession.ConnectionResult.accept(commands, playerCommands);
        }

        @Override public ListenableFuture<SessionResult> onCustomCommand(MediaSession session,
                MediaSession.ControllerInfo controller, SessionCommand command, Bundle args) {
            if (controller.getUid() != getApplicationInfo().uid) {
                return result(SessionError.ERROR_PERMISSION_DENIED);
            }
            try {
                if (AUTHORIZE.equals(command)) {
                    String next = args.getString("token", "");
                    if (next.length() > 8192 || !next.matches("[A-Za-z0-9._-]*")) {
                        return result(SessionError.ERROR_BAD_VALUE);
                    }
                    authorize(next);
                } else if (SET_QUEUE.equals(command)) {
                    if (accessToken.isEmpty()) return result(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED);
                    setQueue(new JSONObject(args.getString("queue", "")));
                } else if (SET_ARTWORK.equals(command)) {
                    if (accessToken.isEmpty()) return result(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED);
                    updateArtwork(args.getString(MEDIA_ID, ""), PlaybackTransport.artworkUri(args.getString("cover", "")));
                } else if (SPECTRUM.equals(command)) {
                    spectrum.setEnabled(args.getBoolean("enabled") && !accessToken.isEmpty());
                    Bundle response = new Bundle();
                    response.putByteArray("levels", spectrum.levels());
                    return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS, response));
                } else {
                    return result(SessionError.ERROR_NOT_SUPPORTED);
                }
            } catch (JSONException | IllegalArgumentException error) {
                return result(SessionError.ERROR_BAD_VALUE);
            }
            return result(SessionResult.RESULT_SUCCESS);
        }
    }

    private static ListenableFuture<SessionResult> result(int code) {
        return Futures.immediateFuture(new SessionResult(code));
    }

    private void authorize(String next) {
        if (accessToken.equals(next)) return;
        player.pause();
        player.stop();
        player.clearMediaItems();
        accessToken = next;
        transport.authorize(next);
        observedQualities.clear();
        lastPlayed = "";
        reportedStats = false;
        spectrum.setEnabled(false);
        updateQuality();
    }

    private void setQueue(JSONObject data) throws JSONException {
        JSONArray songs = data.getJSONArray("songs");
        int index = data.getInt("index");
        if (index < 0 || index >= songs.length()) throw new JSONException("Invalid playlist position");
        String preferred = qualityOrOriginal(data.optString("preferred"));
        String selected = qualityOrOriginal(data.optString("quality"));
        List<MediaItem> items = new ArrayList<>(songs.length());
        for (int i = 0; i < songs.length(); i++) {
            JSONObject song = songs.getJSONObject(i);
            long songId = song.getLong("id");
            if (songId < 1) throw new JSONException("Invalid song ID");
            String id = Long.toString(songId);
            MediaMetadata metadata = new MediaMetadata.Builder()
                    .setTitle(song.getString("title")).setArtist(song.optString("artist"))
                    .setAlbumTitle(song.optString("album")).setIsPlayable(true)
                    .setArtworkUri(PlaybackTransport.artworkUri(song.optString("cover"))).build();
            items.add(withQuality(new MediaItem.Builder().setMediaId(id).setMediaMetadata(metadata).build(),
                    i == index ? selected : preferred));
        }
        int mode = data.optInt("mode");
        float speed = (float) data.optDouble("speed", 1);
        long position = Math.max(0L, Math.round(data.optDouble("position", 0) * 1000));
        player.setRepeatMode(mode == 1 ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_ALL);
        player.setShuffleModeEnabled(mode == 2);
        player.setPlaybackSpeed(Math.max(.25f, Math.min(4, speed)));
        player.setVolume(data.optBoolean("muted") ? 0f : 1f);
        if (!data.optBoolean("autoplay")) player.pause();
        player.setMediaItems(items, index, position);
        player.prepare();
        if (data.optBoolean("autoplay")) player.play();
        updateQuality();
    }

    private static MediaItem withQuality(MediaItem item, String quality) {
        Bundle extras = new Bundle();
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

    private static boolean isTerminalConnectionError(Throwable error) {
        return MusicCloudProxy.isCertificateError(error) || MusicCloudProxy.isAuthorizationError(error);
    }

    static boolean canRetry(PlaybackException error) {
        if (error == null || isTerminalConnectionError(error)) return false;
        int status = httpStatus(error);
        return status >= 500 || error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                || error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                || error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED;
    }

    private void report(String id, boolean stats) {
        String token = accessToken;
        if (!token.isEmpty()) reporter.execute(() -> transport.report(id, stats, token));
    }

    @Override public void onDestroy() {
        networkChanges.close();
        main.removeCallbacksAndMessages(null);
        session.release();
        session = null;
        artwork.close();
        reporter.shutdownNow();
        new Thread(transport::close, "MusicCloudPlaybackDisconnect").start();
        player.release();
        super.onDestroy();
    }
}
