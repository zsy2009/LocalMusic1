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
import androidx.media3.common.ForwardingPlayer;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.musiccloud.android.MusicCloudApi.json;

/** MediaSession sends user intents here. Only the raw player applies authoritative snapshots. */
@OptIn(markerClass = UnstableApi.class)
final class TogetherPlayer extends ForwardingPlayer implements TogetherWire.Sink {
    private final Context context;
    private final ExoPlayer raw;
    private final SharedPreferences prefs;
    private final Handler timer = new Handler(Looper.getMainLooper());
    private final Map<Long, MusicCatalog.Song> songs = new HashMap<>();
    private final ArrayList<MediaItem> saved = new ArrayList<>();
    private JSONObject personal;
    private boolean synced, force, focusPaused;
    private long lastSeek;
    private String instance = "";
    private record Intent(String type, Object[] fields) {}
    private final ArrayDeque<Intent> intents = new ArrayDeque<>();
    private String pendingRequest;
    private void resetIntents() { pendingRequest = null; intents.clear(); }
    TogetherWire wire;
    JSONObject state;
    long uid;
    boolean away;
    Runnable listener;
    Runnable previewListener;
    final TogetherInbox inbox = new TogetherInbox();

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

    TogetherPlayer(Context context, ExoPlayer player) {
        super(player);
        this.context = context;
        raw = player;
        prefs = context.getSharedPreferences("native_preferences", Context.MODE_PRIVATE);
        player.addListener(new Player.Listener() {
            @Override public void onPlayWhenReadyChanged(boolean ready, int reason) {
                if (!active()) return;
                if (!ready && (reason == PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                        || reason == PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)) {
                    focusPaused = true;
                    changed();
                }
            }
            @Override public void onPlaybackStateChanged(int playbackState) {
                if (!active()) return;
                if (playbackState == STATE_READY) force = true;
                if (playbackState == STATE_ENDED && !away && state.optBoolean("playing")) command("ENDED");
            }
        });
    }

    boolean active() { return state != null; }
    boolean pending() { return wire != null && wire.pending(); }
    private String key() { return "together.resume." + uid; }

    void bind(MusicCloudApi api, MusicCloudApi.Account account, Map<Long, MusicCatalog.Song> library) {
        if (account == null || account.userId == 0) return;
        songs.clear();
        songs.putAll(library);
        if (wire != null && uid == account.userId) return;
        uid = account.userId;
        wire = new TogetherWire(api, account, this);
        try {
            String data = prefs.getString(key(), "");
            if (data.isEmpty()) return;
            personal = new JSONObject(data);
            JSONArray ids = personal.optJSONArray("songs");
            if (ids != null) for (int i=0; i<ids.length(); i++) {
                MusicCatalog.Song song = songs.get(ids.optLong(i));
                if (song != null) saved.add(item(song));
            }
            wire.start(json("type","RESUME_ROOM","room_id",personal.optString("room_id")));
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
        listener = null;
        wire = null;
        uid = 0;
        saved.clear();
        songs.clear();
        personal = state = null;
        refreshInbox();
        away = focusPaused = synced = false;
        instance = "";
    }

    private MediaItem item(MusicCatalog.Song song) {
        String quality = prefs.getString("quality","original");
        return PlaybackService.withQuality(song.mediaItem(quality, PlaybackSource.home(song).metadata(uid)), quality);
    }

    void create(boolean inherit, String preset) {
        JSONArray ids = new JSONArray();
        int current = Math.max(0, raw.getCurrentMediaItemIndex());
        int first = inherit ? Math.max(0, current - 100) : current;
        for (int i=first; i<Math.min(raw.getMediaItemCount(), first + (inherit ? 200 : 1)); i++)
            ids.put(Long.parseLong(raw.getMediaItemAt(i).mediaId));
        wire.start(json("type","CREATE","songs",ids,"index",current-first,"preset",preset,
                "playing",raw.getPlayWhenReady(),"position_ms",Math.max(0, raw.getCurrentPosition())));
    }

    void join(String code) {
        String[] parts = code.trim().replaceFirst("^.*#together=", "").split("\\.");
        if (parts.length != 2 || !parts[0].matches("[a-f0-9]{20}") || !parts[1].matches("[A-Za-z0-9_-]{32}")) {
            notice("请粘贴完整邀请链接");
            return;
        }
        wire.start(json("type","JOIN","room_id",parts[0],"invite",parts[1]));
    }

    private void savePersonal(String roomId) {
        JSONArray ids = new JSONArray();
        for (int i=0; i<raw.getMediaItemCount(); i++) {
            MediaItem media = raw.getMediaItemAt(i);
            saved.add(media);
            ids.put(media.mediaId);
        }
        personal = json("room_id",roomId,"songs",ids,"index",raw.getCurrentMediaItemIndex(),
                "position",raw.getCurrentPosition(),"playing",raw.getPlayWhenReady(),
                "speed",raw.getPlaybackParameters().speed,"shuffle",raw.getShuffleModeEnabled(),"repeat",raw.getRepeatMode());
        prefs.edit().putString(key(),personal.toString()).apply();
    }

    void leave() {
        if (active() && wire.ready) command("LEAVE");
        else finish();
    }

    private void finish() {
        wire.stop();
        timer.removeCallbacksAndMessages(null);
        state = null;
        away = focusPaused = synced = false;
        instance = "";
        prefs.edit().remove(key()).apply();
        if (personal != null) {
            raw.pause();
            raw.setPlaybackSpeed((float)personal.optDouble("speed",1));
            raw.setRepeatMode(personal.optInt("repeat"));
            raw.setShuffleModeEnabled(personal.optBoolean("shuffle"));
            if (saved.isEmpty()) raw.clearMediaItems();
            else {
                int i = Math.min(saved.size()-1, Math.max(0,personal.optInt("index")));
                raw.setMediaItems(new ArrayList<>(saved), i, Math.max(0,personal.optLong("position")));
                raw.prepare();
                raw.setPlayWhenReady(personal.optBoolean("playing"));
            }
        }
        personal = null;
        saved.clear();
        changed();
    }

    private void notice(String message) { Toast.makeText(context,message,Toast.LENGTH_SHORT).show(); }
    @Override public void changed() {
        if (wire == null || !wire.ready) resetIntents();
        refreshInbox();
        if (listener != null) listener.run();
    }

    @Override public void packet(JSONObject message) {
        String type = message.optString("type"), code = message.optString("code");
        switch (type) {
            case "STATE" -> {
                JSONObject next = message.optJSONObject("state");
                if (next == null || (state != null && (!next.optString("room_id").equals(state.optString("room_id"))
                        || next.optLong("seq") < state.optLong("seq")))) return;
                if (personal == null) savePersonal(next.optString("room_id"));
                force = state == null || state.optLong("revision") != next.optLong("revision");
                state = next;
                if (!synced || !instance.equals(state.optString("playback_id"))) {
                    synced = true;
                    instance = state.optString("playback_id");
                    load();
                }
                timer.removeCallbacksAndMessages(null);
                tick();
                changed();
                if (pendingRequest != null && pendingRequest.equals(message.optString("request_id"))) {
                    pendingRequest = null;
                    Intent nextAction = intents.poll();
                    if (nextAction != null) command(nextAction.type(), nextAction.fields());
                }
            }
            case "INVITE" -> {
                String url = MusicCloudEndpoint.ORIGIN + "/#together=" + message.optString("room_id") + "." + message.optString("invite");
                ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
                ClipData clip = ClipData.newPlainText("一起听", url);
                android.os.PersistableBundle flags = new android.os.PersistableBundle();
                flags.putBoolean("android.content.extra.IS_SENSITIVE", true);
                clip.getDescription().setExtras(flags);
                clipboard.setPrimaryClip(clip);
                notice("已复制私密邀请链接");
            }
            case "LEFT" -> { finish(); notice("已退出一起听"); }
            case "ERROR", "REJECT" -> {
                if ("TOO_EARLY".equals(code)) return;
                resetIntents();
                if (!active() || type.equals("ERROR") || code.equals("NOT_IN_ROOM")
                        || code.equals("ROOM_GONE") || code.equals("MEMBERSHIP_EXPIRED")) finish();
                notice(switch (code) {
                    case "NO_PERMISSION" -> "当前角色没有此权限";
                    case "ROOM_FULL" -> "房间已满";
                    case "STALE" -> "状态已变化，请重试";
                    case "CHAT_LIMIT" -> "每 5 秒最多发送 4 条，请稍后再试";
                    case "CHAT_DISABLED" -> "房主已关闭聊天";
                    case "ALREADY_JOINED" -> "你已在其他房间，请选择恢复当前账号的房间";
                    case "MEMBERSHIP_EXPIRED" -> "离线保留时间已过，请使用邀请重新加入";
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

    private long position() { return wire.clock.target(state, SystemClock.elapsedRealtime()); }

    private void load() {
        raw.pause();
        raw.setRepeatMode(REPEAT_MODE_OFF);
        raw.setShuffleModeEnabled(false);
        MusicCatalog.Song song = songs.get(state.optLong("song_id"));
        if (song == null) {
            raw.clearMediaItems();
            if (state.optLong("song_id") > 0) notice("曲库中未找到该歌曲，请刷新曲库");
            return;
        }
        raw.setMediaItem(item(song), position());
        raw.prepare();
        lastSeek = 0;
        force = true;
    }

    private void tick() {
        if (state == null) return;
        timer.postDelayed(this::tick, 500);
        if (away || focusPaused || raw.getPlayerError() != null || raw.getCurrentMediaItem() == null) return;
        boolean playing = state.optBoolean("playing");
        if (playing != raw.getPlayWhenReady()) raw.setPlayWhenReady(playing);
        if (raw.getPlaybackSuppressionReason() != PLAYBACK_SUPPRESSION_REASON_NONE) return;
        if (raw.getPlaybackState() != STATE_READY && !(force && raw.getPlaybackState()==STATE_ENDED)) return;
        long now = SystemClock.elapsedRealtime(), pos = position(), delta = pos - raw.getCurrentPosition();
        boolean dynamic = prefs.getBoolean("together_dynamic", true);
        boolean seek = Math.abs(delta) > (force ? 45 : !playing ? 100 : dynamic ? 1000 : 200);
        float rate = (float)state.optDouble("playback_rate",1) *
                TogetherClock.factor(delta, playing && !seek && dynamic);
        if (Math.abs(raw.getPlaybackParameters().speed-rate) > .001) raw.setPlaybackSpeed(rate);
        if (seek && (lastSeek == 0 || now-lastSeek > 1400)) {
            lastSeek = now;
            raw.seekTo(pos);
        }
        force = false;
    }

    void localPause(boolean pause) {
        away = pause;
        if (pause) raw.pause();
        else {
            focusPaused = false;
            if (raw.getPlayerError() != null) load();
            force = true;
            command("GET_STATE");
        }
        changed();
    }

    void command(String type, Object... fields) {
        if (!active()) return;
        boolean ordered = Arrays.asList("PLAY","NEXT","PREVIOUS","PAUSE","RESUME","MODE","RATE","SEEK","SELECT","PLAY_NEXT").contains(type);
        if (ordered && pendingRequest != null && wire.ready) {
            if (intents.size() < 4) intents.add(new Intent(type,fields));
            return;
        }
        JSONObject message = TogetherWire.command(state,type,fields);
        if (!wire.send(message)) { resetIntents(); notice("正在重新连接房间"); }
        else if (ordered) pendingRequest = message.optString("request_id");
    }

    boolean can(String right) {
        if (!active()) return false;
        JSONArray members = state.optJSONArray("members");
        for (int i = 0; i < members.length(); i++) {
            JSONObject m = members.optJSONObject(i);
            if (m.optLong("user_id") == uid && !"member".equals(m.optString("role"))) return true;
        }
        JSONArray rights = state.optJSONArray("rights");
        for (int i = 0; i < rights.length(); i++) if (right.equals(rights.optString(i))) return true;
        return false;
    }

    @Override public void stop() { if (active()) localPause(true); else super.stop(); }
    @Override public void seekForward() {
        if (active()) seekTo(Math.min(getCurrentPosition()+getSeekForwardIncrement(), Math.max(0,getDuration())));
        else super.seekForward();
    }
    @Override public void seekBack() {
        if (active()) seekTo(getCurrentPosition()-getSeekBackIncrement()); else super.seekBack();
    }
    @Override public void play() { if (active()) setPlayWhenReady(true); else super.play(); }
    @Override public void pause() { if (active()) setPlayWhenReady(false); else super.pause(); }
    @Override public void setPlayWhenReady(boolean value) {
        if (!active()) { super.setPlayWhenReady(value); return; }
        if (value && (away || focusPaused || raw.getPlayerError() != null)) localPause(false);
        else if (!can("pause")) localPause(!value);
        else command(value ? "RESUME" : "PAUSE");
    }
    @Override public void seekTo(long pos) {
        if (active()) command("SEEK","position_ms",Math.max(0, pos)); else super.seekTo(pos);
    }
    @Override public void seekTo(int index,long pos) { if (active()) seekTo(pos); else super.seekTo(index,pos); }
    @Override public void seekToNext() { if (active()) command("NEXT"); else super.seekToNext(); }
    @Override public void seekToPrevious() { if (active()) command("PREVIOUS"); else super.seekToPrevious(); }
    @Override public void seekToPreviousMediaItem() { if (active()) command("PREVIOUS"); else super.seekToPreviousMediaItem(); }
    @Override public void seekToNextMediaItem() { if (active()) command("NEXT"); else super.seekToNextMediaItem(); }
    @Override public Commands getAvailableCommands() {
        Commands base = super.getAvailableCommands();
        return active() ? base.buildUpon().addAll(COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_PREVIOUS,
                COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM).build() : base;
    }
    @Override public boolean isCommandAvailable(int command) { return getAvailableCommands().contains(command); }
}
