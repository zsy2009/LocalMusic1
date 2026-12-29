package org.musiccloud.android;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.ForwardingPlayer;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.musiccloud.android.MusicCloudApi.json;

/**
 * MediaSession sends system/headset intents here; in-app explicit room buttons call appToggle/appSkip/appSeek.
 * Only the raw ExoPlayer applies authoritative room snapshots, strictly gated by LocalPlaybackGate.
 */
@OptIn(markerClass = UnstableApi.class)
final class TogetherPlayer extends ForwardingPlayer implements TogetherWire.Sink {
    static final long SKIP_DEBOUNCE_MS = 450L;
    static final long SKIP_LOCK_TIMEOUT_MS = 2_500L;
    static final long ADD_DEBOUNCE_MS = 500L;
    static final long COMMAND_ACK_TIMEOUT_MS = 4_000L;

    interface ServiceHost {
        boolean requestEmitAudio(boolean wantPlay);
        void applyVolume(float volume);
        float userVolume();
        boolean isMeteredNetwork();
        boolean isConfirmedUnmeteredWifi();
        boolean hasExternalSink();
        List<String> availableQualities(String songId);
        long sourceBitrateBps(String songId);
        void ensureSongQualityLoaded(String songId);
        void switchQualityPreservingState(String quality, long targetPositionMs, boolean autoAdjusted);
        void onPersonalPlayWhenReady(boolean play);
        void restorePersonalFromTogether(boolean wantPlay);
    }

    private record Intent(String type, Object[] fields) { }
    private record PendingAdd(long songId, String op) { }
    private record SentGoal(String requestId, String type, String playbackId, String entryId) { }

    private final Context context;
    private final ExoPlayer raw;
    final LocalPlaybackGate gate;
    private final PlaybackPreloadCache preloadCache;
    final AdaptiveQualityController adaptiveQuality;
    private final ServiceHost host;
    private final SharedPreferences prefs;
    private final Handler timer = new Handler(Looper.getMainLooper());
    private final Map<Long, MusicCatalog.Song> songs = new HashMap<>();
    private final ArrayList<MediaItem> saved = new ArrayList<>();
    final TogetherClock.SyncCalibrator calibrator = new TogetherClock.SyncCalibrator();
    final TogetherInbox inbox = new TogetherInbox();
    final TogetherChatState chatState = new TogetherChatState();

    private JSONObject personal;
    private boolean synced, explicitAlign;
    private String instance = "";
    private String reportedReadyInstance = "";
    private String reportedReadyStatus = "";
    private boolean serverStandby;
    private String serverStandbyInstance = "";
    private int lastWireGeneration = -1;
    private long readyStateSinceMs = -1L;
    private long resyncBannerUntilMs = -1L;
    private long pendingSeekTargetMs = -1L;
    private long pendingSeekUntilMs = -1L;

    // P0-03 command reliability: per-playback_id skip guard, coalesced play/pause intent, add/remove dedup.
    private final ArrayDeque<Intent> intents = new ArrayDeque<>();
    private final Map<String, PendingAdd> pendingAdds = new HashMap<>();
    private final Set<String> pendingRemovals = new HashSet<>();
    private String pendingRequest;
    private long pendingRequestAtMs = -1L;
    private SentGoal lastSentGoal;
    private Boolean coalescedPlayIntent;
    private String pendingSkipPlaybackId = "";
    private long pendingSkipLockAtMs = -1L;
    private long lastSkipTapAtMs = -1L;
    private long lastAddSongId = -1L;
    private long lastAddAtMs = -1L;

    TogetherWire wire;
    JSONObject state;
    long uid;
    boolean away;
    String expiredRoomId = "";
    Runnable listener;
    Runnable previewListener;

    TogetherPlayer(Context context, ExoPlayer player, LocalPlaybackGate gate,
                   PlaybackPreloadCache preloadCache, AdaptiveQualityController adaptiveQuality,
                   ServiceHost host) {
        super(player);
        this.context = context;
        this.raw = player;
        this.gate = gate;
        this.preloadCache = preloadCache;
        this.adaptiveQuality = adaptiveQuality;
        this.host = host;
        this.prefs = context.getSharedPreferences("native_preferences", Context.MODE_PRIVATE);
        player.addListener(new Player.Listener() {
            @Override public void onPlaybackStateChanged(int playbackState) {
                if (!active()) return;
                if (playbackState == STATE_READY) {
                    if (readyStateSinceMs < 0) readyStateSinceMs = SystemClock.elapsedRealtime();
                    maybeReportReady();
                } else {
                    readyStateSinceMs = -1L;
                }
                if (playbackState == STATE_ENDED && !away && !gate.hasLocalInterruptionOrPause()
                        && state.optBoolean("playing")) {
                    command("ENDED");
                }
                changed();
            }

            @Override public void onPlayerError(PlaybackException error) {
                if (!active()) return;
                gate.setPlaybackError(true);
                reportReadyIfNeeded("failed");
                changed();
            }
        });
    }

    private void resetIntents() {
        pendingRequest = null;
        pendingRequestAtMs = -1L;
        lastSentGoal = null;
        coalescedPlayIntent = null;
        pendingSkipPlaybackId = "";
        pendingSkipLockAtMs = -1L;
        pendingRemovals.clear();
        intents.clear();
    }

    boolean messagesVisible() { return prefs.getBoolean("together_messages", true); }

    void refreshInbox() {
        inbox.update(state, uid, messagesVisible());
        if (previewListener != null) previewListener.run();
    }

    void readChat() {
        if (inbox.count() == 0) return;
        inbox.read();
        if (previewListener != null) previewListener.run();
    }

    boolean active() { return state != null; }
    boolean pending() { return wire != null && wire.pending(); }
    boolean isWaitingForTrack() { return active() && (state.isNull("current") || state.optLong("song_id") <= 0); }
    boolean hasExpiredMembership() { return !active() && !expiredRoomId.isEmpty(); }
    void clearExpiredMembership() { expiredRoomId = ""; }
    private String key() { return "together.resume." + uid; }

    void bind(MusicCloudApi api, MusicCloudApi.Account account, Map<Long, MusicCatalog.Song> library) {
        if (account == null || account.userId == 0) return;
        songs.clear();
        songs.putAll(library);
        if (preloadCache != null) preloadCache.setAccountId(account.userId);
        if (wire != null && uid == account.userId) return;
        uid = account.userId;
        wire = new TogetherWire(api, account, this);
        try {
            String data = prefs.getString(key(), "");
            if (data.isEmpty()) return;
            personal = new JSONObject(data);
            JSONArray ids = personal.optJSONArray("songs");
            if (ids != null) for (int i = 0; i < ids.length(); i++) {
                MusicCatalog.Song song = songs.get(ids.optLong(i));
                if (song != null) saved.add(item(song, preferredQuality()));
            }
            wire.start(json("type", "RESUME_ROOM", "room_id", personal.optString("room_id")));
        } catch (JSONException bad) { prefs.edit().remove(key()).apply(); }
    }

    void disconnect(boolean forget) {
        if (wire != null) {
            if (forget && active() && wire.ready) command("LEAVE");
            wire.stop();
        }
        if (forget && uid != 0) prefs.edit().remove(key()).apply();
        timer.removeCallbacksAndMessages(null);
        resetIntents();
        pendingAdds.clear();
        chatState.clearAll();
        calibrator.reset();
        if (preloadCache != null) preloadCache.cancelPreload();
        listener = null;
        wire = null;
        uid = 0;
        saved.clear();
        songs.clear();
        personal = state = null;
        expiredRoomId = "";
        refreshInbox();
        away = synced = explicitAlign = false;
        instance = reportedReadyInstance = reportedReadyStatus = "";
        serverStandby = false;
        serverStandbyInstance = "";
        lastWireGeneration = -1;
        lastSkipTapAtMs = -1L;
        readyStateSinceMs = pendingSeekTargetMs = pendingSeekUntilMs = resyncBannerUntilMs = -1L;
    }

    private String preferredQuality() { return prefs.getString("quality", "original"); }

    private MediaItem item(MusicCatalog.Song song, String quality) {
        return PlaybackService.withQuality(song.mediaItem(quality, PlaybackSource.home(song).metadata(uid)), quality);
    }

    void create(boolean inherit, String preset) {
        expiredRoomId = "";
        JSONArray ids = new JSONArray();
        int current = Math.max(0, raw.getCurrentMediaItemIndex());
        int first = inherit ? Math.max(0, current - 100) : current;
        for (int i = first; i < Math.min(raw.getMediaItemCount(), first + (inherit ? 200 : 1)); i++)
            ids.put(Long.parseLong(raw.getMediaItemAt(i).mediaId));
        wire.start(json("type", "CREATE", "songs", ids, "index", current - first, "preset", preset,
                "playing", raw.getPlayWhenReady(), "position_ms", Math.max(0, raw.getCurrentPosition())));
    }

    void join(String code) {
        String[] parts = code.trim().replaceFirst("^.*#together=", "").split("\\.");
        if (parts.length != 2 || !parts[0].matches("[a-f0-9]{20}") || !parts[1].matches("[A-Za-z0-9_-]{32}")) {
            notice("请粘贴完整邀请链接");
            return;
        }
        expiredRoomId = "";
        wire.start(json("type", "JOIN", "room_id", parts[0], "invite", parts[1]));
    }

    private void savePersonal(String roomId) {
        JSONArray ids = new JSONArray();
        for (int i = 0; i < raw.getMediaItemCount(); i++) {
            MediaItem media = raw.getMediaItemAt(i);
            saved.add(media);
            ids.put(media.mediaId);
        }
        personal = json("room_id", roomId, "songs", ids, "index", raw.getCurrentMediaItemIndex(),
                "position", raw.getCurrentPosition(), "playing", raw.getPlayWhenReady(),
                "speed", raw.getPlaybackParameters().speed, "shuffle", raw.getShuffleModeEnabled(),
                "repeat", raw.getRepeatMode());
        prefs.edit().putString(key(), personal.toString()).apply();
    }

    void leave() {
        if (active() && wire != null && wire.ready) command("LEAVE");
        else finish(false);
    }

    private void finish(boolean membershipExpired) {
        String priorRoomId = state == null ? "" : state.optString("room_id");
        boolean pausedDuringInterruption = gate.hasDeviceInterruption()
                && gate.hasBlocker(LocalPlaybackGate.Blocker.USER_PAUSED);
        gate.onExitRoomSession();
        if (wire != null) wire.stop();
        timer.removeCallbacksAndMessages(null);
        resetIntents();
        pendingAdds.clear();
        chatState.clearAll();
        calibrator.reset();
        if (preloadCache != null) preloadCache.cancelPreload();
        state = null;
        away = synced = explicitAlign = false;
        instance = reportedReadyInstance = reportedReadyStatus = "";
        serverStandby = false;
        serverStandbyInstance = "";
        lastWireGeneration = -1;
        lastSkipTapAtMs = -1L;
        readyStateSinceMs = pendingSeekTargetMs = pendingSeekUntilMs = resyncBannerUntilMs = -1L;
        if (membershipExpired && !priorRoomId.isEmpty()) expiredRoomId = priorRoomId;
        prefs.edit().remove(key()).apply();
        if (personal != null) {
            raw.pause();
            raw.setPlaybackSpeed((float) personal.optDouble("speed", 1));
            raw.setRepeatMode(personal.optInt("repeat"));
            raw.setShuffleModeEnabled(personal.optBoolean("shuffle"));
            if (saved.isEmpty()) {
                raw.clearMediaItems();
                host.restorePersonalFromTogether(false);
            } else {
                int i = Math.min(saved.size() - 1, Math.max(0, personal.optInt("index")));
                raw.setMediaItems(new ArrayList<>(saved), i, Math.max(0, personal.optLong("position")));
                raw.prepare();
                boolean wantPersonalPlay = personal.optBoolean("playing") && !pausedDuringInterruption;
                host.restorePersonalFromTogether(wantPersonalPlay);
            }
        }
        personal = null;
        saved.clear();
        changed();
    }

    private void notice(String message) { Toast.makeText(context, message, Toast.LENGTH_SHORT).show(); }

    @Override public void changed() {
        if (wire == null || !wire.ready) {
            // Do not clear chat outbox; only reset unconfirmed transient playback queue.
            pendingRequest = null;
            coalescedPlayIntent = null;
            intents.clear();
        }
        refreshInbox();
        if (listener != null) listener.run();
    }

    /** Called by PlaybackService when audio focus or headset routing alters LocalPlaybackGate. */
    void onLocalGateChanged() { onLocalGateChanged(false); }

    void onLocalGateChanged(boolean resyncedFromInterruption) {
        if (!active()) return;
        away = gate.hasBlocker(LocalPlaybackGate.Blocker.LOCAL_AWAY);
        if (!gate.isStandbyForPrebuffer() && resyncedFromInterruption) {
            explicitAlign = true;
            resyncBannerUntilMs = SystemClock.elapsedRealtime() + 1_200L;
        }
        syncParticipationAndReady();
        timer.removeCallbacksAndMessages(null);
        tick();
        changed();
    }

    void onRebufferRecovered(long nowMs) {
        if (!active()) return;
        calibrator.onBufferingEnded(nowMs, adaptiveQuality.recentRebufferCount(nowMs));
        resyncBannerUntilMs = nowMs + 1_200L;
        changed();
    }

    boolean wantsAuthoritativePlayback() {
        if (!active() || isWaitingForTrack()) return false;
        long wait = wire == null ? 0L : wire.clock.startDelay(state, SystemClock.elapsedRealtime());
        return state.optBoolean("playing") || (!state.isNull("start_at_ms") && wait == 0L);
    }

    boolean isActivelyListeningOrScheduled() {
        if (!active() || isWaitingForTrack()) return false;
        if (gate.hasLocalInterruptionOrPause()) return false;
        return state.optBoolean("playing") || !state.isNull("start_at_ms");
    }

    boolean scheduled() {
        return active() && !away && !gate.hasLocalInterruptionOrPause()
                && raw.getPlayerError() == null && !state.isNull("start_at_ms");
    }

    boolean isLocalReadyWaitingRoom() {
        if (!scheduled() || wire == null) return false;
        long wait = wire.clock.startDelay(state, SystemClock.elapsedRealtime());
        return wait > 0 && "ready".equals(reportedReadyStatus) && instance.equals(reportedReadyInstance);
    }

    boolean isSkipPending() {
        if (!active()) return false;
        long now = SystemClock.elapsedRealtime();
        if (lastSkipTapAtMs >= 0 && now - lastSkipTapAtMs < SKIP_DEBOUNCE_MS) {
            return true;
        }
        if (pendingSkipPlaybackId.isEmpty()) return false;
        if (pendingSkipLockAtMs < 0 || now - pendingSkipLockAtMs >= SKIP_LOCK_TIMEOUT_MS) {
            pendingSkipPlaybackId = "";
            pendingSkipLockAtMs = -1L;
            return false;
        }
        return pendingSkipPlaybackId.equals(state.optString("playback_id"));
    }

    long pendingSeekOrPosition() {
        long now = SystemClock.elapsedRealtime();
        if (pendingSeekTargetMs >= 0 && now < pendingSeekUntilMs) return pendingSeekTargetMs;
        pendingSeekTargetMs = -1L;
        return raw.getCurrentPosition();
    }

    long authoritativePosition() {
        if (state == null || wire == null) return 0L;
        return wire.clock.target(state, SystemClock.elapsedRealtime());
    }

    long startDelayMs() {
        if (state == null || wire == null) return 0L;
        return wire.clock.startDelay(state, SystemClock.elapsedRealtime());
    }

    LocalPlaybackGate.HeadingStatus currentHeadingStatus() {
        long now = SystemClock.elapsedRealtime();
        boolean disconnected = wire != null && !wire.ready && !wire.pending();
        boolean reconnecting = wire != null && wire.isVisibleReconnecting();
        boolean buffering = raw.getPlayerError() == null && !isWaitingForTrack()
                && (raw.getPlaybackState() == STATE_BUFFERING
                || (scheduled() && !isLocalReadyWaitingRoom()));
        boolean resyncing = !buffering && resyncBannerUntilMs > now && !gate.hasLocalInterruptionOrPause();
        return gate.headingStatus(active(), wantsAuthoritativePlayback(), disconnected, reconnecting,
                buffering, resyncing, isLocalReadyWaitingRoom());
    }

    TogetherNetworkHealth.Summary networkSummary() {
        if (wire == null) {
            return new TogetherNetworkHealth.Summary(TogetherNetworkHealth.Level.DISCONNECTED, "未连接", -1L, -1L);
        }
        JSONObject prep = state == null ? null : state.optJSONObject("prepare");
        boolean preparing = prep != null && !isWaitingForTrack();
        int readyCount = prep == null ? 0 : prep.optInt("ready_count", 0);
        int participants = prep == null ? 0 : prep.optInt("participant_count", 0);
        int rebuf = adaptiveQuality.recentRebufferCount(SystemClock.elapsedRealtime());
        return wire.health.evaluate(wire.ready, wire.pending(), wire.isSilentReconnecting(),
                away || gate.hasBlocker(LocalPlaybackGate.Blocker.LOCAL_AWAY),
                preparing, readyCount, participants, rebuf);
    }

    String sendChat(String kind, String text) {
        if (!active()) return "";
        long now = SystemClock.elapsedRealtime();
        chatState.bind(uid, state.optString("room_id"));
        TogetherChatState.OutboxEntry entry = chatState.enqueue(kind, text, now);
        dispatchOutboxEntry(entry);
        changed();
        return entry.clientId;
    }

    boolean retryChat(String clientId) {
        if (!active()) return false;
        long now = SystemClock.elapsedRealtime();
        if (!chatState.markRetrying(clientId, now)) {
            notice("发送过快，请稍后再试");
            return false;
        }
        TogetherChatState.OutboxEntry entry = chatState.findByClientId(clientId);
        if (entry != null) dispatchOutboxEntry(entry);
        changed();
        return true;
    }

    private void dispatchOutboxEntry(TogetherChatState.OutboxEntry entry) {
        if (!active() || wire == null || !wire.ready) {
            chatState.markFailed(entry.clientId, "当前正在重连，未发送", 0L, SystemClock.elapsedRealtime());
            return;
        }
        JSONObject msg = TogetherWire.command(state, entry.kind,
                "request_id", entry.requestId,
                "client_id", entry.clientId,
                "text", entry.text);
        if (!wire.send(msg)) {
            chatState.markFailed(entry.clientId, "网络连接异常，未发送", 0L, SystemClock.elapsedRealtime());
        }
    }

    @Override public void packet(JSONObject message) {
        String type = message.optString("type"), code = message.optString("code");
        String ackReqId = message.optString("request_id", "");
        long now = SystemClock.elapsedRealtime();
        switch (type) {
            case "STATE" -> {
                JSONObject next = message.optJSONObject("state");
                if (next == null || (state != null && (!next.optString("room_id").equals(state.optString("room_id"))
                        || next.optLong("seq") < state.optLong("seq")))) return;
                boolean firstState = state == null;
                long prevRevision = state == null ? -1L : state.optLong("revision");
                if (personal == null) savePersonal(next.optString("room_id"));
                if (firstState) gate.onEnterRoomSession();
                explicitAlign = firstState || prevRevision != next.optLong("revision");
                state = next;
                expiredRoomId = "";
                if (wire != null) {
                    wire.setOwnerRole(state.optLong("owner_id") == uid);
                    if (wire.generation() != lastWireGeneration) {
                        lastWireGeneration = wire.generation();
                        serverStandby = false;
                        serverStandbyInstance = "";
                        reportedReadyInstance = "";
                        reportedReadyStatus = "";
                    }
                }
                chatState.bind(uid, state.optString("room_id"));
                chatState.reconcile(state, ackReqId);

                boolean emptyQueue = isWaitingForTrack();
                gate.setQueueEmpty(emptyQueue);
                gate.setWaitingForSync(!emptyQueue && !state.isNull("start_at_ms")
                        && wire != null && wire.clock.startDelay(state, now) > 0);

                if (prevRevision != state.optLong("revision")) {
                    pendingSeekTargetMs = -1L;
                    pendingSeekUntilMs = -1L;
                }
                if (!pendingSkipPlaybackId.isEmpty() && !pendingSkipPlaybackId.equals(state.optString("playback_id"))) {
                    // Release per-track in-flight lock ONLY; preserve cross-track 450ms click debounce (lastSkipTapAtMs).
                    pendingSkipPlaybackId = "";
                    pendingSkipLockAtMs = -1L;
                }
                if (!ackReqId.isEmpty()) {
                    PendingAdd added = pendingAdds.remove(ackReqId);
                    if (added != null) {
                        notice(TogetherQueueEstimator.formatConfirmedAddFeedback(
                                state, uid, added.songId, added.op, authoritativePosition(), startDelayMs()));
                    }
                    pendingRemovals.clear();
                }

                String nextInstance = state.optString("playback_id");
                if (!synced || !instance.equals(nextInstance)) {
                    synced = true;
                    instance = nextInstance;
                    reportedReadyInstance = "";
                    reportedReadyStatus = "";
                    readyStateSinceMs = -1L;
                    calibrator.reset();
                    load();
                } else if (emptyQueue && raw.getCurrentMediaItem() != null) {
                    raw.pause();
                    raw.clearMediaItems();
                }

                timer.removeCallbacksAndMessages(null);
                tick();
                changed();

                if (pendingRequest != null && pendingRequest.equals(ackReqId)) {
                    pendingRequest = null;
                    pendingRequestAtMs = -1L;
                    lastSentGoal = null;
                    flushNextIntent();
                } else if (pendingRequest != null && prevRevision != state.optLong("revision")) {
                    // Another member changed playback state: do not blindly overwrite their action.
                    coalescedPlayIntent = null;
                }
            }
            case "INVITE" -> {
                String url = MusicCloudEndpoint.ORIGIN + "/#together=" + message.optString("room_id")
                        + "." + message.optString("invite");
                ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
                ClipData clip = ClipData.newPlainText("一起听", url);
                android.os.PersistableBundle flags = new android.os.PersistableBundle();
                flags.putBoolean("android.content.extra.IS_SENSITIVE", true);
                clip.getDescription().setExtras(flags);
                clipboard.setPrimaryClip(clip);
                notice("已复制私密邀请链接");
            }
            case "LEFT" -> {
                finish(false);
                String reason = message.optString("reason");
                notice("CLOSED".equals(reason) ? "房间已解散"
                        : "KICKED".equals(reason) ? "已被移出房间" : "已退出一起听");
            }
            case "ERROR", "REJECT" -> {
                if ("TOO_EARLY".equals(code)) return;
                if ("REJECT".equals(type) && !ackReqId.isEmpty() && chatState.onReject(ackReqId, code, now)) {
                    if ("CHAT_LIMIT".equals(code) || "CHAT_DISABLED".equals(code)) {
                        notice(TogetherChatState.failureCodeToShortLabel(code));
                    }
                    changed();
                    return;
                }
                if (!ackReqId.isEmpty()) pendingAdds.remove(ackReqId);
                pendingSeekTargetMs = -1L;
                pendingSeekUntilMs = -1L;

                // Benign STALE convergence: suppress noisy error if peer already achieved our goal.
                boolean benignStale = "STALE".equals(code) && isGoalAlreadyAchieved(lastSentGoal, state);
                resetIntents();
                if (!active() || type.equals("ERROR") || code.equals("NOT_IN_ROOM")
                        || code.equals("ROOM_GONE") || code.equals("MEMBERSHIP_EXPIRED")) {
                    finish("MEMBERSHIP_EXPIRED".equals(code));
                }
                if (benignStale) {
                    changed();
                    return;
                }
                notice(switch (code) {
                    case "NO_PERMISSION" -> "当前角色没有此权限";
                    case "ROOM_FULL" -> "房间已满";
                    case "STALE" -> "状态已更新，请重新操作";
                    case "CHAT_LIMIT" -> "每 5 秒最多发送 4 条，请稍后再试";
                    case "CHAT_DISABLED" -> "房主已关闭聊天";
                    case "ALREADY_JOINED" -> "你已在其他房间，请选择恢复当前账号的房间";
                    case "MEMBERSHIP_EXPIRED" -> "离线超过保留时间，请使用邀请链接重新加入";
                    case "SONG_MISSING" -> "歌曲不可用，请换一首";
                    case "QUEUE_LIMIT" -> "队列最多 200 首";
                    case "UNAVAILABLE", "DISABLED" -> "一起听暂未开放，仍可使用个人播放";
                    case "DISCONNECTED" -> "连接未恢复，已返回个人播放";
                    case "INVALID_INVITE", "ROOM_GONE" -> "邀请无效或房间已结束";
                    default -> "一起听暂时不可用 · " + code;
                });
            }
        }
    }

    static boolean isGoalAlreadyAchieved(SentGoal goal, JSONObject state) {
        if (goal == null || state == null) return false;
        return switch (goal.type) {
            case "PAUSE" -> !state.optBoolean("playing") && state.isNull("start_at_ms");
            case "RESUME" -> state.optBoolean("playing") || !state.isNull("start_at_ms");
            case "NEXT", "PREVIOUS" -> !goal.playbackId.isEmpty()
                    && !goal.playbackId.equals(state.optString("playback_id"));
            case "SELECT" -> {
                JSONObject cur = state.optJSONObject("current");
                yield cur != null && goal.entryId.equals(cur.optString("entry_id"));
            }
            case "REMOVE" -> {
                if (goal.entryId.isEmpty()) yield false;
                JSONArray queue = state.optJSONArray("queue");
                boolean found = false;
                for (int i = 0; queue != null && i < queue.length(); i++) {
                    JSONObject e = queue.optJSONObject(i);
                    if (e != null && goal.entryId.equals(e.optString("entry_id"))) { found = true; break; }
                }
                yield !found;
            }
            default -> false;
        };
    }

    private void flushNextIntent() {
        if (!active() || wire == null || !wire.ready) return;
        if (coalescedPlayIntent != null) {
            boolean want = coalescedPlayIntent;
            coalescedPlayIntent = null;
            boolean roomPlaying = state.optBoolean("playing") || !state.isNull("start_at_ms");
            if (want != roomPlaying) {
                command(want ? "RESUME" : "PAUSE");
                return;
            }
        }
        Intent nextAction = intents.poll();
        if (nextAction != null) command(nextAction.type(), nextAction.fields());
    }

    private void load() {
        raw.setPlayWhenReady(false);
        raw.setRepeatMode(REPEAT_MODE_OFF);
        raw.setShuffleModeEnabled(false);
        if (preloadCache != null) preloadCache.cancelPreload();
        long songId = state.optLong("song_id");
        MusicCatalog.Song song = songs.get(songId);
        gate.setTrackInstance(state.optString("playback_id"));
        if (song == null) {
            raw.clearMediaItems();
            gate.setQueueEmpty(songId <= 0);
            if (songId > 0) {
                notice("曲库中未找到该歌曲，请刷新曲库");
                reportReadyIfNeeded("failed");
            }
            return;
        }
        gate.setQueueEmpty(false);
        String songIdStr = Long.toString(songId);
        host.ensureSongQualityLoaded(songIdStr);
        String policy = prefs.getString("adaptive_quality_policy", AdaptiveQualityController.POLICY_ADAPTIVE);
        String chosenQuality = adaptiveQuality.selectForNewTrack(songIdStr, preferredQuality(),
                host.availableQualities(songIdStr), host.sourceBitrateBps(songIdStr),
                policy, host.isMeteredNetwork(), true, SystemClock.elapsedRealtime());
        raw.setMediaItem(item(song, chosenQuality), authoritativePosition());
        raw.prepare();
        explicitAlign = true;
        if (gate.isStandbyForPrebuffer()) {
            reportReadyIfNeeded("standby");
        }
    }

    private boolean isBufferReadyForPrepare() {
        if (raw.getPlaybackState() != STATE_READY) return false;
        long now = SystemClock.elapsedRealtime();
        long dur = raw.getDuration();
        long pos = Math.max(0L, raw.getCurrentPosition());
        long bufferedAhead = Math.max(0L, raw.getBufferedPosition() - pos);
        long totalBuf = Math.max(0L, raw.getTotalBufferedDuration());
        long targetBuf = (dur != C.TIME_UNSET && dur > 0 && dur < 3_000L)
                ? Math.min(dur, 1_000L) : 2_000L;
        boolean bufferedToEnd = dur != C.TIME_UNSET && dur > 0 && raw.getBufferedPosition() + 250L >= dur;
        boolean readySustained = readyStateSinceMs > 0 && (now - readyStateSinceMs) >= 350L;
        return bufferedAhead >= targetBuf || totalBuf >= targetBuf || bufferedToEnd || readySustained;
    }

    /**
     * Synchronizes both device listening participation (standby vs active, valid even after prepare ends)
     * and per-track buffer readiness (ready / failed, valid during prepare).
     * Resuming while buffering sends "active" so the device re-joins participants without falsely claiming "ready".
     */
    private void syncParticipationAndReady() {
        if (!active() || wire == null || !wire.ready) return;
        boolean hasPrepare = !isWaitingForTrack() && !state.isNull("prepare");
        if (!wire.serverSupportsReady && !hasPrepare && !state.has("playback_phase")) return;
        String pid = state.optString("playback_id");
        if (pid.isEmpty()) return;

        if (gate.isStandbyForPrebuffer()) {
            if (!serverStandby || !pid.equals(serverStandbyInstance)
                    || (hasPrepare && (!pid.equals(reportedReadyInstance) || !"standby".equals(reportedReadyStatus)))) {
                serverStandby = true;
                serverStandbyInstance = pid;
                reportedReadyInstance = pid;
                reportedReadyStatus = "standby";
                wire.send(TogetherWire.command(state, "READY", "playback_id", pid, "status", "standby"));
            }
            return;
        }

        if (hasPrepare) {
            if (raw.getPlayerError() != null) {
                serverStandby = false;
                serverStandbyInstance = "";
                reportReadyIfNeeded("failed");
            } else if (isBufferReadyForPrepare()) {
                serverStandby = false;
                serverStandbyInstance = "";
                reportReadyIfNeeded("ready");
            } else if (serverStandby) {
                serverStandby = false;
                serverStandbyInstance = "";
                reportedReadyInstance = pid;
                reportedReadyStatus = "active";
                wire.send(TogetherWire.command(state, "READY", "playback_id", pid, "status", "active"));
            }
        } else if (serverStandby) {
            serverStandby = false;
            serverStandbyInstance = "";
            reportedReadyInstance = pid;
            reportedReadyStatus = "active";
            wire.send(TogetherWire.command(state, "READY", "playback_id", pid, "status", "active"));
        }
    }

    private void maybeReportReady() {
        syncParticipationAndReady();
    }

    private void reportReadyIfNeeded(String status) {
        if (!active() || wire == null || !wire.ready) return;
        boolean hasPrepare = !isWaitingForTrack() && !state.isNull("prepare");
        if (!wire.serverSupportsReady && !hasPrepare && !state.has("playback_phase")) return;
        String pid = state.optString("playback_id");
        if (pid.isEmpty()) return;
        if (("ready".equals(status) || "failed".equals(status)) && !hasPrepare) return;
        if ("standby".equals(status)) {
            if (serverStandby && pid.equals(serverStandbyInstance)
                    && (!hasPrepare || (pid.equals(reportedReadyInstance) && "standby".equals(reportedReadyStatus)))) {
                return;
            }
            serverStandby = true;
            serverStandbyInstance = pid;
        } else {
            if ("active".equals(status) && !serverStandby) return;
            serverStandby = false;
            serverStandbyInstance = "";
            if (pid.equals(reportedReadyInstance) && status.equals(reportedReadyStatus)) return;
        }
        reportedReadyInstance = pid;
        reportedReadyStatus = status;
        wire.send(TogetherWire.command(state, "READY", "playback_id", pid, "status", status));
    }

    private void maybePreloadNextTrack(long nowMs) {
        if (!active() || preloadCache == null || isWaitingForTrack()) return;
        JSONObject nextObj = state.optJSONObject("next");
        if (nextObj == null) {
            preloadCache.cancelPreload();
            return;
        }
        String nextId = Long.toString(nextObj.optLong("song_id"));
        if (nextId.equals("0") || nextId.equals(Long.toString(state.optLong("song_id")))) return;
        String mode = prefs.getString("preload_next_mode", PlaybackPreloadCache.MODE_SMART);
        if (!PlaybackPreloadCache.shouldAllowPreload(mode, host.isMeteredNetwork(), host.isConfirmedUnmeteredWifi())) {
            preloadCache.cancelPreload();
            return;
        }
        if (raw.getPlaybackState() == STATE_BUFFERING) {
            preloadCache.cancelPreload();
            return;
        }
        long dur = state.optJSONObject("current") == null ? 0L : state.optJSONObject("current").optLong("duration_ms", 0L);
        if (dur <= 0L && raw.getDuration() != C.TIME_UNSET) dur = raw.getDuration();
        long pos = Math.max(0L, raw.getCurrentPosition());
        long remaining = dur > 0L ? Math.max(0L, dur - pos) : -1L;
        long bufferedAhead = Math.max(0L, raw.getBufferedPosition() - pos);
        long triggerWindowMs = dur > 0L && dur < 35_000L ? Math.max(6_000L, dur / 2) : 16_000L;
        boolean currentSafe = bufferedAhead >= 8_000L || (remaining >= 0 && bufferedAhead + 500L >= remaining);
        if (remaining >= 0 && remaining <= triggerWindowMs && currentSafe) {
            host.ensureSongQualityLoaded(nextId);
            String policy = prefs.getString("adaptive_quality_policy", AdaptiveQualityController.POLICY_ADAPTIVE);
            // Side-effect-free peek: NEVER mutates current track's manual lock, adaptive state, or buffer stats.
            String targetQuality = adaptiveQuality.peekQualityForNextTrack(nextId, preferredQuality(),
                    host.availableQualities(nextId), host.sourceBitrateBps(nextId),
                    policy, host.isMeteredNetwork(), true, nowMs);
            preloadCache.preloadNext(nextId, targetQuality);
        }
    }

    private void tick() {
        if (state == null) return;
        long now = SystemClock.elapsedRealtime();
        if (chatState.expireTimedOut(now)) changed();
        // P0-03: Recover cleanly if connection stays alive but a command ACK is delayed/lost.
        if (pendingRequest != null && wire != null && wire.ready
                && pendingRequestAtMs > 0 && now - pendingRequestAtMs >= COMMAND_ACK_TIMEOUT_MS) {
            pendingRequest = null;
            pendingRequestAtMs = -1L;
            lastSentGoal = null;
            command("GET_STATE");
        }
        long wait = wire == null ? 0L : wire.clock.startDelay(state, now);
        timer.postDelayed(this::tick, wait > 0 ? Math.min(250L, wait) : 500L);

        boolean emptyQueue = isWaitingForTrack();
        gate.setQueueEmpty(emptyQueue);
        gate.setWaitingForSync(!emptyQueue && !state.isNull("start_at_ms") && wait > 0);
        maybeReportReady();

        if (emptyQueue || raw.getPlayerError() != null || raw.getCurrentMediaItem() == null) {
            host.requestEmitAudio(false);
            return;
        }

        boolean authoritativePlay = state.optBoolean("playing") || (!state.isNull("start_at_ms") && wait == 0L);
        if (gate.canEmitAudio(authoritativePlay)) {
            host.requestEmitAudio(true);
        } else {
            host.requestEmitAudio(false);
        }

        if (gate.hasLocalInterruptionOrPause()) return;
        int pb = raw.getPlaybackState();
        boolean buffering = pb == STATE_BUFFERING;
        if (pb != STATE_READY && !buffering && !(explicitAlign && pb == STATE_ENDED)) return;

        long targetPos = authoritativePosition();
        long actualPos = Math.max(0L, raw.getCurrentPosition());
        long bufferedAhead = Math.max(0L, raw.getBufferedPosition() - actualPos);
        boolean dynamic = prefs.getBoolean("together_dynamic", true);
        int recentRebuf = adaptiveQuality.recentRebufferCount(now);

        TogetherClock.SyncDecision decision = calibrator.evaluate(
                now, targetPos, actualPos, bufferedAhead, authoritativePlay, buffering,
                dynamic, explicitAlign, recentRebuf);
        explicitAlign = false;

        float baseRate = (float) state.optDouble("playback_rate", 1.0);
        float speed = baseRate * decision.factor();
        if (Math.abs(raw.getPlaybackParameters().speed - speed) > .001f) {
            raw.setPlaybackSpeed(speed);
        }
        if (decision.seek()) {
            raw.seekTo(decision.targetPosMs());
        }
        maybePreloadNextTrack(now);
    }

    void localPause(boolean pause) {
        away = pause;
        gate.onUserLocalAway(pause);
        if (pause) {
            host.requestEmitAudio(false);
            syncParticipationAndReady();
        } else {
            gate.onExplicitUserResume();
            if (raw.getPlayerError() != null) load();
            explicitAlign = true;
            resyncBannerUntilMs = SystemClock.elapsedRealtime() + 1_200L;
            syncParticipationAndReady();
            if (wire != null) wire.pingNow();
            command("GET_STATE");
        }
        changed();
    }

    void command(String type, Object... fields) {
        if (!active()) return;
        if ("GET_STATE".equals(type)) {
            if (wire != null) wire.send(json("type", "GET_STATE", "room_id", state.optString("room_id"), "supports_ready", true));
            return;
        }
        long now = SystemClock.elapsedRealtime();
        // P0-03: Separate cross-track 450ms click debounce from per-playback_id in-flight lock.
        boolean isSkipOp = "NEXT".equals(type) || "PREVIOUS".equals(type);
        if (isSkipOp) {
            if (lastSkipTapAtMs >= 0 && now - lastSkipTapAtMs < SKIP_DEBOUNCE_MS) {
                return;
            }
            String curPid = state.optString("playback_id");
            if (!curPid.isEmpty() && curPid.equals(pendingSkipPlaybackId)
                    && pendingSkipLockAtMs >= 0 && now - pendingSkipLockAtMs < SKIP_LOCK_TIMEOUT_MS) {
                return;
            }
            lastSkipTapAtMs = now;
            pendingSkipPlaybackId = curPid;
            pendingSkipLockAtMs = now;
            timer.postDelayed(this::changed, SKIP_DEBOUNCE_MS + 20L);
        }
        // P0-03.4: Prevent accidental double-tap ADD or double REMOVE on same entry_id.
        if ("ADD".equals(type)) {
            long sid = extractLong(fields, "song_id");
            if (sid > 0 && sid == lastAddSongId && now - lastAddAtMs < ADD_DEBOUNCE_MS) return;
            lastAddSongId = sid;
            lastAddAtMs = now;
        }
        if ("REMOVE".equals(type)) {
            String eid = extractString(fields, "entry_id");
            if (!eid.isEmpty() && !pendingRemovals.add(eid)) return;
        }
        // P0-03.2: Rapid Play/Pause coalescing into single latest intent.
        if (("PAUSE".equals(type) || "RESUME".equals(type)) && pendingRequest != null && wire != null && wire.ready) {
            coalescedPlayIntent = "RESUME".equals(type);
            return;
        }
        boolean ordered = Arrays.asList("PLAY", "NEXT", "PREVIOUS", "PAUSE", "RESUME",
                "MODE", "RATE", "SEEK", "SELECT", "PLAY_NEXT").contains(type);
        if (ordered && pendingRequest != null && wire != null && wire.ready) {
            if (!isSkipOp && intents.size() < 2) {
                intents.add(new Intent(type, fields));
            }
            return;
        }
        if (wire == null || !wire.ready) {
            resetIntents();
            if (isSkipOp) lastSkipTapAtMs = -1L;
            notice("正在重连房间，请稍候");
            return;
        }
        JSONObject message = TogetherWire.command(state, type, fields);
        String reqId = message.optString("request_id");
        if (!wire.send(message)) {
            resetIntents();
            if (isSkipOp) lastSkipTapAtMs = -1L;
            notice("正在重连房间，请稍候");
            return;
        }
        if ("ADD".equals(type) || "PLAY_NEXT".equals(type)) {
            pendingAdds.put(reqId, new PendingAdd(extractLong(fields, "song_id"), type));
        }
        if (ordered) {
            pendingRequest = reqId;
            pendingRequestAtMs = now;
            lastSentGoal = new SentGoal(reqId, type, state.optString("playback_id"), extractString(fields, "entry_id"));
        } else if ("REMOVE".equals(type)) {
            lastSentGoal = new SentGoal(reqId, type, state.optString("playback_id"), extractString(fields, "entry_id"));
        }
        if ("SEEK".equals(type)) {
            pendingSeekTargetMs = extractLong(fields, "position_ms");
            pendingSeekUntilMs = now + 1_500L;
        }
        changed();
    }

    private static long extractLong(Object[] fields, String key) {
        for (int i = 0; i + 1 < fields.length; i += 2) {
            if (key.equals(fields[i]) && fields[i + 1] instanceof Number n) return n.longValue();
        }
        return -1L;
    }

    private static String extractString(Object[] fields, String key) {
        for (int i = 0; i + 1 < fields.length; i += 2) {
            if (key.equals(fields[i]) && fields[i + 1] instanceof String s) return s;
        }
        return "";
    }

    boolean can(String right) {
        if (!active()) return false;
        JSONArray members = state.optJSONArray("members");
        for (int i = 0; members != null && i < members.length(); i++) {
            JSONObject m = members.optJSONObject(i);
            if (m != null && m.optLong("user_id") == uid && !"member".equals(m.optString("role"))) return true;
        }
        JSONArray rights = state.optJSONArray("rights");
        for (int i = 0; rights != null && i < rights.length(); i++) {
            if (right.equals(rights.optString(i))) return true;
        }
        return false;
    }

    boolean canSkipPrevious() {
        if (!active() || !can("skip")) return false;
        if (!isWaitingForTrack()) return true;
        JSONArray history = state.optJSONArray("history");
        return history != null && history.length() > 0;
    }

    // ── Explicit in-app room transport actions (called from MainActivity UI) ──

    void appTogglePlayPause() {
        if (!active() || isWaitingForTrack()) return;
        if (gate.hasLocalInterruptionOrPause() || raw.getPlayerError() != null) {
            localPause(false);
            return;
        }
        boolean roomPlaying = state.optBoolean("playing") || !state.isNull("start_at_ms");
        if (can("pause")) {
            command(roomPlaying ? "PAUSE" : "RESUME");
        } else {
            localPause(roomPlaying);
        }
    }

    void appSkip(boolean next) {
        if (!active()) return;
        if (next && isWaitingForTrack()) return;
        if (!next && !canSkipPrevious()) return;
        command(next ? "NEXT" : "PREVIOUS");
    }

    void appSeek(long pos) {
        if (!active() || isWaitingForTrack()) return;
        command("SEEK", "position_ms", Math.max(0L, pos));
    }

    // ── MediaSession / Headset / Lock Screen commands (P0-09 isolated policy) ──

    private boolean roomMediaControlEnabled() {
        return "room".equals(prefs.getString("together_media_control", "local"));
    }

    @Override public void setVolume(float volume) {
        host.applyVolume(volume);
    }

    @Override public float getVolume() {
        return host.userVolume();
    }

    @Override public void stop() {
        if (active()) {
            gate.onUserLocalPause();
            host.requestEmitAudio(false);
            reportReadyIfNeeded("standby");
            changed();
        } else {
            host.onPersonalPlayWhenReady(false);
            super.stop();
        }
    }

    @Override public void seekForward() {
        if (active()) {
            if (roomMediaControlEnabled() && can("seek") && !isWaitingForTrack()) {
                appSeek(Math.min(getCurrentPosition() + getSeekForwardIncrement(), Math.max(0, getDuration())));
            }
        } else super.seekForward();
    }

    @Override public void seekBack() {
        if (active()) {
            if (roomMediaControlEnabled() && can("seek") && !isWaitingForTrack()) {
                appSeek(Math.max(0, getCurrentPosition() - getSeekBackIncrement()));
            }
        } else super.seekBack();
    }

    @Override public void play() { setPlayWhenReady(true); }

    @Override public void pause() { setPlayWhenReady(false); }

    @Override public void setPlayWhenReady(boolean value) {
        if (!active()) {
            host.onPersonalPlayWhenReady(value);
            return;
        }
        if (isWaitingForTrack()) {
            if (!value) {
                gate.onUserLocalPause();
                host.requestEmitAudio(false);
                reportReadyIfNeeded("standby");
                changed();
            } else if (gate.hasLocalInterruptionOrPause()) {
                localPause(false);
            }
            return;
        }
        if (!value) {
            if (roomMediaControlEnabled() && can("pause")) {
                command("PAUSE");
            } else {
                // Default safe policy: headset / lock-screen pause NEVER pauses the whole room.
                gate.onUserLocalPause();
                host.requestEmitAudio(false);
                reportReadyIfNeeded("standby");
                changed();
            }
        } else {
            boolean wasBlocked = gate.hasLocalInterruptionOrPause() || raw.getPlayerError() != null;
            if (wasBlocked) {
                localPause(false);
                return;
            }
            if (roomMediaControlEnabled() && can("pause") && !wantsAuthoritativePlayback()) {
                command("RESUME");
            } else {
                localPause(false);
            }
        }
    }

    @Override public void seekTo(long pos) {
        if (active()) {
            if (roomMediaControlEnabled() && can("seek") && !isWaitingForTrack()) appSeek(pos);
        } else super.seekTo(pos);
    }

    @Override public void seekTo(int index, long pos) {
        if (active()) seekTo(pos); else super.seekTo(index, pos);
    }

    @Override public void seekToNext() {
        if (active()) {
            if (roomMediaControlEnabled() && can("skip") && !isWaitingForTrack()) command("NEXT");
        } else super.seekToNext();
    }

    @Override public void seekToPrevious() {
        if (active()) {
            if (roomMediaControlEnabled() && canSkipPrevious()) command("PREVIOUS");
        } else super.seekToPrevious();
    }

    @Override public void seekToPreviousMediaItem() { seekToPrevious(); }
    @Override public void seekToNextMediaItem() { seekToNext(); }

    @Override public Commands getAvailableCommands() {
        Commands base = super.getAvailableCommands();
        if (!active()) return base;
        Commands.Builder builder = base.buildUpon();
        boolean allowSkip = roomMediaControlEnabled() && can("skip") && !isWaitingForTrack();
        if (allowSkip) {
            builder.addAll(COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM);
        } else {
            builder.remove(COMMAND_SEEK_TO_NEXT).remove(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM);
        }
        if (roomMediaControlEnabled() && canSkipPrevious()) {
            builder.addAll(COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM);
        } else {
            builder.remove(COMMAND_SEEK_TO_PREVIOUS).remove(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM);
        }
        if (isWaitingForTrack() || !roomMediaControlEnabled() || !can("seek")) {
            builder.remove(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM);
        }
        return builder.build();
    }

    @Override public boolean isCommandAvailable(int command) {
        return getAvailableCommands().contains(command);
    }
}
