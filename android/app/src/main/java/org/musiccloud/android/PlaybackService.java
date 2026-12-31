package org.musiccloud.android;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
    static final String LOCAL_AUDIO = "localAudio";
    private final Map<Uri, String> localQualities = new HashMap<>();
    static final String QUALITY_AUTO_ADJUSTED = "qualityAutoAdjusted";
    private static final List<String> QUALITIES = Arrays.asList("original", "hires", "lossless", "high", "standard");
    // The activity and this service share the same process and main looper.
    private static WeakReference<PlaybackService> running = new WeakReference<>(null);

    private record SongQualityMeta(List<String> available, long sourceBitrateBps, boolean fromSongInfo) { }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reporter = Executors.newSingleThreadExecutor();
    private final PlaybackSpectrum spectrum = new PlaybackSpectrum();
    private final Map<Uri, String> observedQualities = new HashMap<>();
    private final Map<String, SongQualityMeta> songQualityCache = new ConcurrentHashMap<>();
    private final Set<String> loadingSongQuality = ConcurrentHashMap.newKeySet();
    private final Runnable accountChanged = () -> main.post(this::syncAccount);
    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener = (sp, key) -> {
        if ("adaptive_quality_policy".equals(key)) {
            main.post(() -> applyPolicyOrPreferredToCurrent(false));
        }
    };
    final LocalPlaybackGate gate = new LocalPlaybackGate();
    final AdaptiveQualityController adaptiveQuality = new AdaptiveQualityController();
    private SharedPreferences prefs;
    private MusicCloudApi api;
    private PlaybackTransport transport;
    private PlaybackPreloadCache preloadCache;
    private AudioInterruptionController audioController;
    private PlaybackArtwork artwork;
    private NetworkChanges networkChanges;
    private ExoPlayer player;
    private TogetherPlayer together;

    @MainThread static TogetherPlayer together() {
        PlaybackService service = running.get();
        return service == null || service.session == null ? null : service.together;
    }

    @MainThread static LocalPlaybackGate playbackGate() {
        PlaybackService service = running.get();
        return service == null || service.session == null ? null : service.gate;
    }

    private MediaSession session;
    private MusicCloudApi.Account account;
    private String lastPlayed = "";
    private boolean reportedStats;
    private int recoveryAttempts;
    private float userVolume = 1f;
    private float duckScale = 1f;
    private boolean personalWantsPlay;
    private long bufferingStartedAtMs = -1L;
    private long initialLoadStartedAtMs = -1L;
    private boolean trackEverReady;
    private boolean replacingCurrentItem;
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
    private final Runnable qualityAndPreloadTick = new Runnable() {
        @Override public void run() {
            if (session == null) return;
            evaluateAdaptiveAndPersonalPreload();
            main.postDelayed(this, 2_000L);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences("native_preferences", MODE_PRIVATE);
        prefs.registerOnSharedPreferenceChangeListener(prefListener);
        api = MusicCloudApi.get(this);
        transport = new PlaybackTransport(api, (uri, quality) -> main.post(() -> {
            if (session != null && account != null && QUALITIES.contains(quality)) {
                observedQualities.put(uri, quality);
                String requested = uri.getQueryParameter("quality");
                if (requested != null && !"original".equals(requested) && "original".equals(quality)) {
                    String sid = songIdFromStreamUri(uri);
                    if (!sid.isEmpty()) markQualityUnavailable(sid, requested);
                    MediaItem cur = player.getCurrentMediaItem();
                    if (cur != null && cur.localConfiguration != null && uri.equals(cur.localConfiguration.uri)
                            && "original".equals(prefs.getString("quality", "original"))) {
                        adaptiveQuality.onServerFallbackToOriginal();
                    }
                }
                updateQuality();
            }
        }), (bytes, elapsedMs) -> main.post(() -> {
            if (session != null) adaptiveQuality.recordTransferSample(bytes, elapsedMs);
        }));
        preloadCache = new PlaybackPreloadCache(this, transport);
        preloadCache.sourceListener = (owner, uri, quality) -> main.post(() -> {
            if (session == null || account == null || owner != account.userId) return;
            if (quality == null) localQualities.remove(uri);
            else localQualities.put(uri, quality);
            updateQuality();
        });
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
        // AudioFocus & noisy routing are owned exclusively by AudioInterruptionController to prevent
        // conflicts between Media3's internal focus manager and LocalPlaybackGate.
        player = new ExoPlayer.Builder(this, renderers)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(preloadCache.mediaDataSourceFactory())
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
                        .setBufferDurationsMs(25_000, 60_000, 1_500, 3_500)
                        .setPrioritizeTimeOverSizeThresholds(true).build())
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
                .setHandleAudioBecomingNoisy(false)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build();

        audioController = new AudioInterruptionController(this, main, new AudioInterruptionController.Callback() {
            @Override public void onFocusLossTransient(boolean viaExternalSink) {
                if (session == null) return;
                boolean wasActive = together.active()
                        ? (together.isActivelyListeningOrScheduled()
                                || (together.isWaitingForTrack() && !gate.hasLocalInterruptionOrPause()))
                        : (personalWantsPlay || player.getPlayWhenReady());
                gate.onTransientFocusLoss(wasActive, viaExternalSink);
                player.setPlayWhenReady(false);
                if (together.active()) together.onLocalGateChanged();
            }

            @Override public void onFocusLossPermanent() {
                if (session == null) return;
                gate.onPermanentFocusLoss();
                personalWantsPlay = false;
                player.setPlayWhenReady(false);
                if (together.active()) together.onLocalGateChanged();
            }

            @Override public void onFocusGain(boolean hasExternalSinkNow) {
                if (session == null) return;
                boolean autoResume = prefs.getBoolean("audio_resume_interruption", true);
                boolean pauseNoisy = prefs.getBoolean("audio_pause_noisy", true);
                boolean mayResume = gate.onAudioFocusGain(autoResume, pauseNoisy, hasExternalSinkNow,
                        SystemClock.elapsedRealtime());
                if (together.active()) {
                    together.onLocalGateChanged(mayResume);
                } else if (mayResume && personalWantsPlay && player.getCurrentMediaItem() != null) {
                    emitAudioIfPermitted(true, false);
                }
            }

            @Override public void onDuckScaleChanged(float scale) {
                duckScale = scale;
                applyEffectiveVolume();
            }

            @Override public void onExternalSinkLost() {
                if (session == null) return;
                boolean pauseNoisy = prefs.getBoolean("audio_pause_noisy", true);
                boolean wasActive = together.active()
                        ? (together.isActivelyListeningOrScheduled()
                                || (together.isWaitingForTrack() && !gate.hasLocalInterruptionOrPause()))
                        : (personalWantsPlay || player.getPlayWhenReady());
                gate.onOutputDeviceLost(pauseNoisy, wasActive, SystemClock.elapsedRealtime());
                if (gate.hasBlocker(LocalPlaybackGate.Blocker.OUTPUT_DEVICE_LOST)) {
                    player.setPlayWhenReady(false);
                    if (!gate.hasBlocker(LocalPlaybackGate.Blocker.AUDIO_FOCUS_TRANSIENT) && audioController != null) {
                        audioController.abandonFocus();
                    }
                    if (together.active()) together.onLocalGateChanged();
                }
            }

            @Override public void onExternalSinkReconnected() {
                if (session == null) return;
                boolean autoResumeReconnect = prefs.getBoolean("audio_resume_reconnect", false);
                boolean inCall = audioController.isInCallOrCommunicationMode();
                boolean mayResume = gate.onOutputDeviceReconnected(autoResumeReconnect,
                        SystemClock.elapsedRealtime(), inCall);
                if (mayResume) {
                    if (together.active()) {
                        together.onLocalGateChanged(true);
                    } else if (personalWantsPlay && player.getCurrentMediaItem() != null) {
                        emitAudioIfPermitted(true, false);
                    }
                }
            }
        });

        Intent openApp = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        together = new TogetherPlayer(this, player, gate, preloadCache, adaptiveQuality, new TogetherPlayer.ServiceHost() {
            @Override public boolean requestEmitAudio(boolean wantPlay) {
                return emitAudioIfPermitted(wantPlay, true);
            }
            @Override public void applyVolume(float volume) {
                userVolume = Math.max(0f, Math.min(1f, volume));
                applyEffectiveVolume();
            }
            @Override public float userVolume() { return userVolume; }
            @Override public boolean isMeteredNetwork() { return PlaybackService.this.isMeteredNetwork(); }
            @Override public boolean isConfirmedUnmeteredWifi() { return PlaybackService.this.isConfirmedUnmeteredWifi(); }
            @Override public boolean hasExternalSink() { return audioController != null && audioController.hasExternalMediaSink(); }
            @Override public List<String> availableQualities(String songId) { return PlaybackService.this.availableQualitiesFor(songId); }
            @Override public long sourceBitrateBps(String songId) { return PlaybackService.this.sourceBitrateFor(songId); }
            @Override public void ensureSongQualityLoaded(String songId) { PlaybackService.this.ensureSongQualityLoaded(songId); }
            @Override public void switchQualityPreservingState(String quality, long targetPositionMs, boolean autoAdjusted) {
                PlaybackService.this.switchQualityPreservingState(quality, targetPositionMs, autoAdjusted);
            }
            @Override public void onPersonalPlayWhenReady(boolean play) {
                personalWantsPlay = play;
                if (play) {
                    gate.onExplicitUserResume();
                    emitAudioIfPermitted(true, false);
                } else {
                    if (gate.hasDeviceInterruption()) gate.onUserLocalPause();
                    else gate.clearAutoResumeFlags();
                    emitAudioIfPermitted(false, false);
                }
            }
            @Override public void restorePersonalFromTogether(boolean wantPlay) {
                personalWantsPlay = wantPlay;
                emitAudioIfPermitted(wantPlay, false);
            }
        });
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
            @Override public void onMediaItemTransition(MediaItem transitioned, int reason) {
                if (session == null || replacingCurrentItem || together.active()) return;
                if (account == null || transitioned == null || !transitioned.mediaId.matches("[1-9][0-9]*")) return;
                ensureSongQualityLoaded(transitioned.mediaId);
                String policy = prefs.getString("adaptive_quality_policy", AdaptiveQualityController.POLICY_ADAPTIVE);
                String pref = prefs.getString("quality", "original");
                String chosen = adaptiveQuality.selectForNewTrack(transitioned.mediaId, pref,
                        availableQualitiesFor(transitioned.mediaId), sourceBitrateFor(transitioned.mediaId),
                        policy, isMeteredNetwork(), false, SystemClock.elapsedRealtime());
                if (!chosen.equals(requestedQuality(transitioned))) {
                    switchQualityPreservingState(chosen, player.getCurrentPosition(), adaptiveQuality.isAutoAdjusted());
                } else {
                    updateQuality();
                }
            }

            @Override public void onEvents(Player state, Player.Events events) {
                if (session == null) return;
                long now = SystemClock.elapsedRealtime();
                if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                    reportedStats = false;
                    trackEverReady = false;
                    initialLoadStartedAtMs = now;
                    bufferingStartedAtMs = -1L;
                    MediaItem transitioned = state.getCurrentMediaItem();
                    if (transitioned != null) ensureSongQualityLoaded(transitioned.mediaId);
                }
                if (events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)) {
                    int pb = state.getPlaybackState();
                    if (pb == Player.STATE_BUFFERING) {
                        if (bufferingStartedAtMs < 0) bufferingStartedAtMs = now;
                        if (trackEverReady) adaptiveQuality.onRebufferStart(now);
                        // Pause background next-track preload whenever current track is buffering.
                        preloadCache.cancelPreload();
                    } else if (pb == Player.STATE_READY) {
                        boolean wasRebuffering = trackEverReady && bufferingStartedAtMs >= 0;
                        trackEverReady = true;
                        bufferingStartedAtMs = -1L;
                        initialLoadStartedAtMs = -1L;
                        if (wasRebuffering) {
                            adaptiveQuality.onRebufferEnd(now);
                            if (together.active()) together.onRebufferRecovered(now);
                        }
                    } else if (pb == Player.STATE_IDLE || pb == Player.STATE_ENDED) {
                        bufferingStartedAtMs = -1L;
                        adaptiveQuality.onRebufferEnd(now);
                    }
                }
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
                main.removeCallbacks(recordStats);
                if (together.active()) return;
                MediaItem item = state.getCurrentMediaItem();
                if (item != null && events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                    PlaybackSource.remember(prefs, item);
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
                    changeQuality("original", false);
                } else if (player.getPlayWhenReady() && canRetry(error)) {
                    main.removeCallbacks(resumeStream);
                    main.postDelayed(resumeStream, PlaybackTransport.retryDelay(recoveryAttempts));
                    recoveryAttempts = Math.min(4, recoveryAttempts + 1);
                }
            }
        });
        networkChanges = new NetworkChanges(this, main, () -> {
            transport.networkChanged();
            String preloadMode = prefs.getString("preload_next_mode", PlaybackPreloadCache.MODE_SMART);
            if (!PlaybackPreloadCache.shouldAllowPreload(preloadMode, isMeteredNetwork(), isConfirmedUnmeteredWifi())) {
                preloadCache.cancelPreload();
            }
            if (together.wire != null) together.wire.networkChanged();
            artwork.networkAvailable();
            if (!player.getPlayWhenReady() || !canRetry(player.getPlayerError())) return;
            main.removeCallbacks(resumeStream);
            player.prepare();
        });
        main.postDelayed(qualityAndPreloadTick, 2_000L);
        running = new WeakReference<>(this);
    }

    private void applyEffectiveVolume() {
        if (player != null) player.setVolume(userVolume * duckScale);
    }

    private boolean emitAudioIfPermitted(boolean wantPlay, boolean fromTogether) {
        if (session == null || player == null) return false;
        if (!wantPlay) {
            if (player.getPlayWhenReady()) player.setPlayWhenReady(false);
            // Keep held focus (including any active DUCKED state) during brief inter-track sync wait
            // so switching tracks never prematurely un-ducks over navigation/system prompts.
            boolean prebufferSyncHold = fromTogether && together != null && together.active()
                    && gate.hasBlocker(LocalPlaybackGate.Blocker.WAITING_FOR_SYNC)
                    && !gate.hasLocalInterruptionOrPause()
                    && !gate.hasBlocker(LocalPlaybackGate.Blocker.QUEUE_EMPTY);
            if (!prebufferSyncHold && !gate.hasBlocker(LocalPlaybackGate.Blocker.AUDIO_FOCUS_TRANSIENT)
                    && audioController != null) {
                audioController.abandonFocus();
            }
            return false;
        }
        if (!gate.canRequestAudioFocus(true)) {
            if (player.getPlayWhenReady()) player.setPlayWhenReady(false);
            return false;
        }
        int result = audioController == null ? AudioManager.AUDIOFOCUS_REQUEST_GRANTED : audioController.requestFocus();
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            applyEffectiveVolume();
            if (!player.getPlayWhenReady()) player.setPlayWhenReady(true);
            return true;
        }
        if (result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
            gate.onDelayedFocusPending(true, audioController != null && audioController.hasExternalMediaSink());
            if (player.getPlayWhenReady()) player.setPlayWhenReady(false);
            if (fromTogether) together.onLocalGateChanged();
            return false;
        }
        gate.onPermanentFocusLoss();
        if (player.getPlayWhenReady()) player.setPlayWhenReady(false);
        if (fromTogether) together.onLocalGateChanged();
        return false;
    }

    private boolean isMeteredNetwork() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        return cm == null || cm.getActiveNetwork() == null || cm.isActiveNetworkMetered();
    }

    private boolean isConfirmedUnmeteredWifi() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm == null) return false;
        Network active = cm.getActiveNetwork();
        if (active == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
        if (caps == null) return false;
        boolean wifiOrEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
        return wifiOrEthernet
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                && !cm.isActiveNetworkMetered();
    }

    static String songIdFromStreamUri(Uri uri) {
        if (uri == null || uri.getPath() == null) return "";
        String path = uri.getPath();
        String prefix = "/api/stream/";
        if (!path.startsWith(prefix)) return "";
        String id = path.substring(prefix.length());
        return id.matches("[1-9][0-9]*") ? id : "";
    }

    private void markQualityUnavailable(String songId, String quality) {
        SongQualityMeta existing = songQualityCache.get(songId);
        List<String> base = existing != null ? existing.available() : AdaptiveQualityController.LADDER;
        List<String> filtered = new ArrayList<>();
        for (String q : base) {
            if (!q.equals(quality)) filtered.add(q);
        }
        if (filtered.isEmpty()) filtered.add("original");
        songQualityCache.put(songId, new SongQualityMeta(java.util.Collections.unmodifiableList(filtered),
                existing == null ? 0L : existing.sourceBitrateBps(),
                existing != null && existing.fromSongInfo()));
    }

    /**
     * Returns confirmed available qualities for {@code songId}, or {@code null} if {@code /api/song_info}
     * has not completed yet so preferred lossless/Hi-Res is not prematurely rejected.
     */
    List<String> availableQualitiesFor(String songId) {
        if (songId == null || songId.isEmpty()) return null;
        SongQualityMeta meta = songQualityCache.get(songId);
        return meta != null ? meta.available() : null;
    }

    long sourceBitrateFor(String songId) {
        if (songId == null || songId.isEmpty()) return 0L;
        SongQualityMeta meta = songQualityCache.get(songId);
        return meta != null ? meta.sourceBitrateBps() : 0L;
    }

    void ensureSongQualityLoaded(String songId) {
        if (session == null || account == null || songId == null || !songId.matches("[1-9][0-9]*")) return;
        SongQualityMeta cached = songQualityCache.get(songId);
        if ((cached != null && cached.fromSongInfo()) || !loadingSongQuality.add(songId)) return;
        MusicCloudApi.Account owner = account;
        reporter.execute(() -> {
            try {
                org.json.JSONObject info = api.get(owner, "/api/song_info/" + songId);
                AudioQuality parsed = new AudioQuality(info);
                long bps = info.optLong("bit_rate", 0L);
                if (bps <= 0L && info.optBoolean("is_lossless", false)) {
                    int sr = info.optInt("sample_rate", 0);
                    int bits = info.optInt("bits_per_sample", 0);
                    if (sr > 0 && bits > 0) bps = Math.round(sr * (long) bits * 2L * 0.65);
                }
                songQualityCache.put(songId, new SongQualityMeta(parsed.available, bps, true));
            } catch (Exception ignored) {
                // Keep conservative fallback if offline or unavailable.
            } finally {
                loadingSongQuality.remove(songId);
            }
        });
    }

    private void evaluateAdaptiveAndPersonalPreload() {
        MediaItem current = player.getCurrentMediaItem();
        if (current == null || account == null) return;
        ensureSongQualityLoaded(current.mediaId);
        long now = SystemClock.elapsedRealtime();
        long bufferedAhead = Math.max(0L, player.getBufferedPosition() - player.getCurrentPosition());
        long initialWait = (!trackEverReady && initialLoadStartedAtMs > 0) ? (now - initialLoadStartedAtMs) : 0L;
        boolean buffering = player.getPlaybackState() == Player.STATE_BUFFERING;
        String policy = prefs.getString("adaptive_quality_policy", AdaptiveQualityController.POLICY_ADAPTIVE);

        // Adaptive downgrade check when actively trying to listen.
        boolean tryingToPlay = together.active()
                ? (together.wantsAuthoritativePlayback() && !gate.hasLocalInterruptionOrPause())
                : player.getPlayWhenReady();
        if (tryingToPlay && !isLocal(current)) {
            String curQuality = requestedQuality(current);
            String downgrade = adaptiveQuality.evaluateDowngrade(current.mediaId, curQuality,
                    availableQualitiesFor(current.mediaId), sourceBitrateFor(current.mediaId),
                    bufferedAhead, initialWait, buffering, policy, now);
            if (downgrade != null && !downgrade.equals(curQuality)) {
                long targetPos = together.active() ? together.authoritativePosition() : player.getCurrentPosition();
                switchQualityPreservingState(downgrade, targetPos, true);
                return;
            }
        }

        // Personal-mode deterministic next-track preload (Together mode triggers its own authoritative preload).
        if (!together.active() && !buffering && !player.getShuffleModeEnabled()
                && player.getRepeatMode() != Player.REPEAT_MODE_ONE) {
            String preloadMode = prefs.getString("preload_next_mode", PlaybackPreloadCache.MODE_SMART);
            if (!PlaybackPreloadCache.shouldAllowPreload(preloadMode, isMeteredNetwork(), isConfirmedUnmeteredWifi())) {
                preloadCache.cancelPreload();
                return;
            }
            long duration = player.getDuration();
            long remaining = duration != C.TIME_UNSET && duration > 0 ? Math.max(0L, duration - player.getCurrentPosition()) : -1L;
            int nextIdx = player.getNextMediaItemIndex();
            boolean bufferedEnough = bufferedAhead >= 8_000L || (remaining >= 0 && bufferedAhead + 500L >= remaining);
            if (nextIdx != C.INDEX_UNSET && remaining >= 0 && remaining <= 16_000L && bufferedEnough) {
                MediaItem nextItem = player.getMediaItemAt(nextIdx);
                ensureSongQualityLoaded(nextItem.mediaId);
                String pref = prefs.getString("quality", "original");
                String nextQuality = adaptiveQuality.peekQualityForNextTrack(nextItem.mediaId, pref,
                        availableQualitiesFor(nextItem.mediaId), sourceBitrateFor(nextItem.mediaId),
                        policy, isMeteredNetwork(), false, now);
                preloadCache.preloadNext(nextItem.mediaId, nextQuality);
            }
        }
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
                if (args.getBoolean("preferred")) {
                    applyPolicyOrPreferredToCurrent(true);
                } else if (current != null && current.mediaId.equals(args.getString(MEDIA_ID))) {
                    adaptiveQuality.markManualSelection(current.mediaId, quality);
                    changeQuality(quality, false);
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
        if (session == null) return;
        // The profile can arrive after a running service has received the login event.
        if (account == next) {
            if (next != null) preloadCache.setAccountId(next.userId);
            return;
        }
        gate.onAccountChanged();
        personalWantsPlay = false;
        player.pause();
        player.stop();
        player.clearMediaItems();
        together.disconnect(true);
        account = next;
        transport.authorize(next);
        preloadCache.setAccountId(next == null ? 0L : next.userId);
        adaptiveQuality.resetForSession();
        observedQualities.clear();
        localQualities.clear();
        songQualityCache.clear();
        loadingSongQuality.clear();
        lastPlayed = "";
        reportedStats = false;
        spectrum.setEnabled(false);
        updateQuality();
    }

    void applyPolicyOrPreferredToCurrent(boolean resetDowngradeHistory) {
        if (session == null || player == null) return;
        if (preloadCache != null) preloadCache.cancelPreload();
        String policy = prefs.getString("adaptive_quality_policy", AdaptiveQualityController.POLICY_ADAPTIVE);
        String pref = qualityOrOriginal(prefs.getString("quality", "original"));
        boolean inTogether = together != null && together.active();
        if (!inTogether && player.getMediaItemCount() > 0) {
            int index = player.getCurrentMediaItemIndex();
            if (index >= 0) {
                updateQueueQuality(0, index, pref);
                updateQueueQuality(index + 1, player.getMediaItemCount(), pref);
            }
        }
        MediaItem current = player.getCurrentMediaItem();
        if ((account == null && !inTogether) || current == null || !current.mediaId.matches("[1-9][0-9]*")) return;
        ensureSongQualityLoaded(current.mediaId);
        String target = adaptiveQuality.applyPolicyOrPreferredChange(
                current.mediaId, pref, availableQualitiesFor(current.mediaId),
                sourceBitrateFor(current.mediaId), policy, isMeteredNetwork(),
                inTogether, SystemClock.elapsedRealtime(), resetDowngradeHistory);
        if (!requestedQuality(current).equals(target)) {
            changeQuality(target, adaptiveQuality.isAutoAdjusted());
        } else {
            updateQuality();
            if (inTogether) together.changed();
        }
    }

    private void changeQuality(String quality, boolean autoAdjusted) {
        long position = together.active() ? together.authoritativePosition() : player.getCurrentPosition();
        switchQualityPreservingState(quality, position, autoAdjusted);
    }

    private void switchQualityPreservingState(String quality, long targetPositionMs, boolean autoAdjusted) {
        MediaItem item = player.getCurrentMediaItem();
        if (item == null || isLocal(item) || requestedQuality(item).equals(quality)) return;
        boolean savedStats = reportedStats;
        int index = player.getCurrentMediaItemIndex();
        boolean shouldKeepPlaying = together.active()
                ? gate.canEmitAudio(together.wantsAuthoritativePlayback())
                : (player.getPlayWhenReady() && gate.canEmitAudio(true));
        replacingCurrentItem = true;
        try {
            player.replaceMediaItem(index, withQuality(item, quality));
            player.seekTo(index, Math.max(0L, targetPositionMs));
            player.prepare();
        } finally {
            replacingCurrentItem = false;
        }
        // Never allow quality switching to bypass active audio focus or headset-lost blockers.
        if (shouldKeepPlaying) emitAudioIfPermitted(true, together.active());
        else player.setPlayWhenReady(false);
        reportedStats = savedStats;
        updateQuality();
        if (together.active()) together.changed();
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
        replacingCurrentItem = true;
        try {
            for (int i = 0; i < player.getMediaItemCount(); i++) {
                MediaItem item = player.getMediaItemAt(i);
                if (item.mediaId.equals(id) && !Objects.equals(item.mediaMetadata.artworkUri, cover)) {
                    player.replaceMediaItem(i, item.buildUpon()
                            .setMediaMetadata(item.mediaMetadata.buildUpon().setArtworkUri(cover).build()).build());
                }
            }
        } finally {
            replacingCurrentItem = false;
        }
    }

    private static String requestedQuality(MediaItem item) {
        Bundle extras = item.mediaMetadata.extras;
        return extras == null ? "original" : extras.getString(QUALITY, "original");
    }

    private static String qualityOrOriginal(String value) {
        return QUALITIES.contains(value) ? value : "original";
    }

    private boolean isLocal(MediaItem item) {
        return item.localConfiguration != null && localQualities.containsKey(item.localConfiguration.uri);
    }

    private void updateQuality() {
        MediaItem current = player.getCurrentMediaItem();
        Bundle extras = new Bundle();
        if (current != null && current.localConfiguration != null) {
            extras.putString(MEDIA_ID, current.mediaId);
            Uri uri = current.localConfiguration.uri;
            boolean local = isLocal(current);
            extras.putBoolean(LOCAL_AUDIO, local);
            extras.putString(QUALITY, local ? localQualities.get(uri) : observedQualities.getOrDefault(uri, requestedQuality(current)));
            extras.putBoolean(QUALITY_AUTO_ADJUSTED, !local && adaptiveQuality.isAutoAdjusted());
        }
        Bundle old = session.getSessionExtras();
        if (!old.getString(MEDIA_ID, "").equals(extras.getString(MEDIA_ID, ""))
                || !old.getString(QUALITY, "").equals(extras.getString(QUALITY, ""))
                || old.getBoolean(LOCAL_AUDIO) != extras.getBoolean(LOCAL_AUDIO)
                || old.getBoolean(QUALITY_AUTO_ADJUSTED, false) != extras.getBoolean(QUALITY_AUTO_ADJUSTED, false)) {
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
        if (prefs != null) prefs.unregisterOnSharedPreferenceChangeListener(prefListener);
        gate.markSessionEnded();
        together.disconnect(false);
        api.unwatchAccount(accountChanged);
        networkChanges.close();
        if (audioController != null) audioController.close();
        main.removeCallbacksAndMessages(null);
        MediaSession released = session;
        session = null;
        account = null;
        released.release();
        artwork.close();
        preloadCache.close();
        reporter.shutdownNow();
        new Thread(transport::close, "MusicCloudPlaybackDisconnect").start();
        player.release();
    }
}
