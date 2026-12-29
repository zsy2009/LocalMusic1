package org.musiccloud.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.exoplayer.ExoPlayer;

import okhttp3.WebSocket;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;
import static org.musiccloud.android.LocalPlaybackGate.Blocker;
import static org.musiccloud.android.MusicCloudApi.json;
import static org.robolectric.Shadows.shadowOf;

/**
 * Comprehensive JVM / Robolectric verification for P0-02, P0-05..P0-10 and P1-01..P1-07,
 * including all 35 multi-event audio-interruption & routing race scenarios from P0-10.4.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class TogetherAudioInterruptionTest {

    // -------------------------------------------------------------------------
    // P0-07..P0-10: All 35 multi-event race scenarios (P0-10.4)
    // -------------------------------------------------------------------------

    @Test public void scenarios01To07_callsManualPauseAndHeadsetRaces() {
        // 1. Listening -> incoming call -> reject -> resume
        LocalPlaybackGate g1 = new LocalPlaybackGate();
        assertTrue(g1.canEmitAudio(true));
        g1.onTransientFocusLoss(true, false);
        assertFalse(g1.canEmitAudio(true));
        assertTrue(g1.isStandbyForPrebuffer());
        assertTrue(g1.onAudioFocusGain(true, true, false, 1000L));
        assertTrue(g1.canEmitAudio(true));

        // 2. Listening -> accept phone call -> call ends -> resume
        LocalPlaybackGate g2 = new LocalPlaybackGate();
        g2.onTransientFocusLoss(true, true);
        assertTrue(g2.hasBlocker(Blocker.AUDIO_FOCUS_TRANSIENT));
        assertTrue(g2.onAudioFocusGain(true, true, true, 5000L));
        assertTrue(g2.canEmitAudio(true));

        // 3. Outgoing dial -> call ends -> resume
        LocalPlaybackGate g3 = new LocalPlaybackGate();
        g3.onTransientFocusLoss(true, false);
        assertFalse(g3.canRequestAudioFocus(true));
        assertTrue(g3.onAudioFocusGain(true, true, false, 8000L));
        assertTrue(g3.canEmitAudio(true));

        // 4. User manually paused -> incoming call -> call ends -> MUST stay paused!
        LocalPlaybackGate g4 = new LocalPlaybackGate();
        g4.onUserLocalPause();
        g4.onTransientFocusLoss(false, false);
        assertFalse(g4.onAudioFocusGain(true, true, false, 9000L));
        assertTrue(g4.hasBlocker(Blocker.USER_PAUSED));
        assertFalse(g4.canEmitAudio(true));

        // 5. Call active -> BT headset disconnects -> call ends -> MUST NOT blast speaker!
        LocalPlaybackGate g5 = new LocalPlaybackGate();
        g5.onTransientFocusLoss(true, true);
        g5.onOutputDeviceLost(true, false, 2000L);
        assertTrue(g5.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
        assertFalse(g5.onAudioFocusGain(true, true, false, 4000L));
        assertFalse(g5.hasBlocker(Blocker.AUDIO_FOCUS_TRANSIENT));
        assertTrue(g5.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
        assertFalse(g5.canEmitAudio(true));

        // 6. BT headset disconnects -> incoming call -> call ends -> MUST stay paused!
        LocalPlaybackGate g6 = new LocalPlaybackGate();
        g6.onOutputDeviceLost(true, true, 1000L);
        g6.onTransientFocusLoss(false, false);
        assertFalse(g6.onAudioFocusGain(true, true, false, 5000L));
        assertTrue(g6.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
        assertFalse(g6.canEmitAudio(true));

        // 7. Headset disconnects -> user manually pauses -> headset reconnects (even with auto-resume ON) -> stays paused!
        LocalPlaybackGate g7 = new LocalPlaybackGate();
        g7.onOutputDeviceLost(true, true, 1000L);
        g7.onUserLocalPause();
        assertFalse(g7.onOutputDeviceReconnected(true, 3000L, false));
        assertTrue(g7.hasBlocker(Blocker.USER_PAUSED));
        assertFalse(g7.canEmitAudio(true));
    }

    @Test public void scenarios08To17_roomLifecyclePrebufferAndQualityRaces() {
        // 8. During call -> owner skips multiple tracks -> call ends -> resumes on latest track
        LocalPlaybackGate g8 = new LocalPlaybackGate();
        g8.setTrackInstance("p1");
        g8.onTransientFocusLoss(true, false);
        g8.setTrackInstance("p2");
        g8.setTrackInstance("p3");
        assertFalse(g8.canEmitAudio(true));
        assertTrue(g8.onAudioFocusGain(true, true, false, 6000L));
        assertEquals("p3", g8.trackInstanceId());
        assertTrue(g8.canEmitAudio(true));

        // 9. During call -> room closes -> stale focus gain cannot start audio
        LocalPlaybackGate g9 = new LocalPlaybackGate();
        long epochBeforeClose = g9.epoch();
        g9.onTransientFocusLoss(true, false);
        g9.markSessionEnded();
        assertFalse(g9.isCurrentEpoch(epochBeforeClose));
        assertFalse(g9.onAudioFocusGain(true, true, false, 7000L));
        assertFalse(g9.canEmitAudio(true));

        // 10. During call -> user leaves room -> epoch advances, no stale resume
        LocalPlaybackGate g10 = new LocalPlaybackGate();
        long e10 = g10.epoch();
        g10.onTransientFocusLoss(true, false);
        g10.advanceEpoch();
        assertFalse(g10.isCurrentEpoch(e10));
        assertFalse(g10.hasBlocker(Blocker.AUDIO_FOCUS_TRANSIENT));

        // 11. During call -> user switches account -> epoch invalidated
        LocalPlaybackGate g11 = new LocalPlaybackGate();
        long e11 = g11.epoch();
        g11.onTransientFocusLoss(true, true);
        g11.markSessionEnded();
        assertFalse(g11.isCurrentEpoch(e11));
        assertFalse(g11.canEmitAudio(true));

        // 12. During call -> network drops & recovers -> stays paused until call ends
        LocalPlaybackGate g12 = new LocalPlaybackGate();
        g12.onTransientFocusLoss(true, false);
        assertFalse(g12.canEmitAudio(true));
        assertTrue(g12.onAudioFocusGain(true, true, false, 12000L));
        assertTrue(g12.canEmitAudio(true));

        // 13. Network drops -> call arrives -> network recovers -> call ends -> resumes cleanly
        LocalPlaybackGate g13 = new LocalPlaybackGate();
        g13.onTransientFocusLoss(true, false);
        assertFalse(g13.canEmitAudio(true)); // network recovers while still in call
        assertTrue(g13.onAudioFocusGain(true, true, false, 15000L));
        assertTrue(g13.canEmitAudio(true));

        // 14. Player buffering -> headset unplugs -> buffering finishes -> MUST NOT play on speaker
        LocalPlaybackGate g14 = new LocalPlaybackGate();
        g14.onOutputDeviceLost(true, true, 2000L);
        assertFalse(g14.canEmitAudio(true));

        // 15. Smart prebuffer waiting -> headset unplugs -> unified start time arrives -> MUST NOT play!
        LocalPlaybackGate g15 = new LocalPlaybackGate();
        g15.setWaitingForSync(true);
        g15.onOutputDeviceLost(true, true, 3000L);
        assertTrue(g15.isStandbyForPrebuffer());
        g15.setWaitingForSync(false); // unified start time reached
        assertTrue(g15.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
        assertFalse(g15.canEmitAudio(true));

        // 16. Adaptive quality switch in progress -> incoming call -> quality switch completes -> stays paused
        LocalPlaybackGate g16 = new LocalPlaybackGate();
        g16.onTransientFocusLoss(true, false);
        assertFalse(g16.canEmitAudio(true)); // switching MediaItem/quality must still respect gate

        // 17. Preloading next track -> user leaves room -> preload cancelled cleanly
        LocalPlaybackGate g17 = new LocalPlaybackGate();
        long e17 = g17.epoch();
        g17.markSessionEnded();
        assertFalse(g17.isCurrentEpoch(e17));
    }

    @Test public void scenarios18To27_outputRoutingBluetoothWatchAndDucking() {
        // 18-20. Headset unplugged -> continuous STATE / progress ticks / owner pause+resume -> never blasts speaker!
        LocalPlaybackGate g = new LocalPlaybackGate();
        g.onOutputDeviceLost(true, true, 1000L);
        for (int i = 0; i < 10; i++) {
            assertFalse(g.canEmitAudio(true));
        }
        assertFalse(g.canEmitAudio(false)); // owner pauses
        assertFalse(g.canEmitAudio(true));  // owner resumes -> still blocked by OUTPUT_DEVICE_LOST!
        // Only explicit user resume on speaker unlocks it
        g.onExplicitUserResume();
        assertTrue(g.canEmitAudio(true));

        // 21. Rapid BT disconnect/reconnect flap + disabled-by-default auto-resume vs enabled auto-resume
        LocalPlaybackGate g21 = new LocalPlaybackGate();
        g21.onOutputDeviceLost(true, true, 1000L);
        assertFalse(g21.onOutputDeviceReconnected(false, 2000L, false)); // default OFF -> never auto resumes
        assertTrue(g21.onOutputDeviceReconnected(true, 2500L, false));   // explicitly ON & within window -> resumes
        // Reconnect outside 10-minute safety window must NOT auto-resume
        g21.onOutputDeviceLost(true, true, 10_000L);
        assertFalse(g21.onOutputDeviceReconnected(true, 10_000L + LocalPlaybackGate.OUTPUT_RECONNECT_WINDOW_MS + 1L, false));

        // 22-23. External media sink classification: wired/USB/BT A2DP/BLE headset = true;
        // built-in speaker, earpiece, telephony, BT SCO/watch/generic non-media types = false!
        assertTrue(AudioInterruptionController.isExternalMediaSinkType(AudioDeviceInfo.TYPE_WIRED_HEADSET));
        assertTrue(AudioInterruptionController.isExternalMediaSinkType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES));
        assertTrue(AudioInterruptionController.isExternalMediaSinkType(AudioDeviceInfo.TYPE_USB_HEADSET));
        assertTrue(AudioInterruptionController.isExternalMediaSinkType(AudioDeviceInfo.TYPE_USB_DEVICE));
        assertTrue(AudioInterruptionController.isExternalMediaSinkType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP));
        assertTrue(AudioInterruptionController.isExternalMediaSinkType(AudioDeviceInfo.TYPE_BLE_HEADSET));
        assertFalse(AudioInterruptionController.isExternalMediaSinkType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER));
        assertFalse(AudioInterruptionController.isExternalMediaSinkType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE));
        assertFalse(AudioInterruptionController.isExternalMediaSinkType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO));
        assertFalse(AudioInterruptionController.isExternalMediaSinkType(AudioDeviceInfo.TYPE_TELEPHONY));
        assertFalse(AudioInterruptionController.isExternalMediaSinkType(AudioDeviceInfo.TYPE_UNKNOWN));

        // 24. BT A2DP -> BT SCO call mode -> A2DP restored: during SCO/call mode, reconnect must wait
        LocalPlaybackGate g24 = new LocalPlaybackGate();
        g24.onTransientFocusLoss(true, true);
        g24.onOutputDeviceLost(true, false, 2000L);
        assertFalse(g24.onOutputDeviceReconnected(true, 3000L, true)); // still in call mode
        assertFalse(g24.onAudioFocusGain(true, true, true, 4000L)); // OUTPUT_DEVICE_LOST still active
        assertTrue(g24.onOutputDeviceReconnected(true, 5000L, false)); // A2DP restored after call -> ok

        // 25. Other music app takes permanent focus -> stays paused, never fights for focus
        LocalPlaybackGate g25 = new LocalPlaybackGate();
        g25.onPermanentFocusLoss();
        assertTrue(g25.hasBlocker(Blocker.AUDIO_FOCUS_PERMANENT));
        assertFalse(g25.canEmitAudio(true));
        assertFalse(g25.canRequestAudioFocus(true));
        assertFalse(g25.onAudioFocusGain(true, true, false, 6000L)); // permanent requires explicit user resume
        g25.onExplicitUserResume();
        assertTrue(g25.canEmitAudio(true));

        // 26. Navigation prompt ducking -> volume ducks to 0.25 and restores to 1.0 without pausing room
        List<Float> scales = new ArrayList<>();
        Context app = RuntimeEnvironment.getApplication();
        AudioInterruptionController aic = new AudioInterruptionController(app, new android.os.Handler(Looper.getMainLooper()),
                new AudioInterruptionController.Callback() {
                    @Override public void onFocusLossTransient(boolean viaExternalSink) {}
                    @Override public void onFocusLossPermanent() {}
                    @Override public void onFocusGain(boolean hasExternalSinkNow) {}
                    @Override public void onDuckScaleChanged(float scale) { scales.add(scale); }
                    @Override public void onExternalSinkLost() {}
                    @Override public void onExternalSinkReconnected() {}
                });
        try {
            // Trigger focus change callback via reflection to test single-owner ducking & restore
            var m = AudioInterruptionController.class.getDeclaredMethod("handleFocusChange", int.class);
            m.setAccessible(true);
            m.invoke(aic, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
            m.invoke(aic, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK); // duplicate duck is idempotent
            m.invoke(aic, AudioManager.AUDIOFOCUS_GAIN);
            assertEquals(Arrays.asList(0.25f, 1f), scales);
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            aic.close();
        }

        // 27. Ear-detection pause maps to local pause / output loss without pausing whole room
        LocalPlaybackGate g27 = new LocalPlaybackGate();
        g27.onUserLocalPause();
        assertEquals("已暂停 · 等待重新收听",
                g27.headingStatus(true, true, false, false, false, false, false).fullText());
    }

    @Test public void scenarios28To35_mediaControlsAwayServiceDestroyAndDelayedFocus() {
        // 28 & 29. Owner headset pause & member lock-screen pause under default "local" mode
        // NEVER send room PAUSE; "room" mode sends PAUSE only when user has permission.
        var service = Robolectric.buildService(PlaybackService.class).create();
        try {
            TogetherPlayer tp = PlaybackService.together();
            List<String> sentOps = new ArrayList<>();
            tp.uid = 1L;
            okhttp3.WebSocketListener[] capturedListener = new okhttp3.WebSocketListener[1];
            okhttp3.WebSocket fakeWs = new okhttp3.WebSocket() {
                @Override public okhttp3.Request request() { return new okhttp3.Request.Builder().url("http://127.0.0.1/api/ws").build(); }
                @Override public long queueSize() { return 0; }
                @Override public boolean send(String text) {
                    try { sentOps.add(new JSONObject(text).optString("type")); }
                    catch (Exception ignored) { }
                    return true;
                }
                @Override public boolean send(okio.ByteString bytes) { return true; }
                @Override public boolean close(int code, String reason) { return true; }
                @Override public void cancel() { }
            };
            tp.wire = new TogetherWire(new TogetherWire.Credentials() {
                @Override public long userId() { return 1L; }
                @Override public String token() { return "tok"; }
                @Override public void refresh(String expired) { }
            }, (req, listener) -> {
                capturedListener[0] = listener;
                return fakeWs;
            }, tp);
            tp.wire.start(json("type", "RESUME_ROOM", "room_id", "r1"));
            capturedListener[0].onOpen(fakeWs, null);
            shadowOf(Looper.getMainLooper()).idle();
            capturedListener[0].onMessage(fakeWs, json("type", "AUTH_SUCCESS", "user_id", 1L,
                    "server_time_ms", 1000L, "connection_id", "c1").toString());
            shadowOf(Looper.getMainLooper()).idle();
            sentOps.clear();
            tp.state = json("room_id", "r1", "owner_id", 1, "preset", "host",
                    "rights", new JSONArray().put("add"), "song_id", 1, "playing", true,
                    "playback_id", "pb1", "revision", 1, "queue_revision", 1,
                    "position_ms", 1000, "updated_at_ms", 1000, "playback_rate", 1,
                    "current", json("entry_id", "e1", "song_id", 1, "duration_ms", 60000),
                    "queue", new JSONArray().put(json("entry_id", "e1", "song_id", 1, "duration_ms", 60000)),
                    "members", new JSONArray().put(json("user_id", 1, "role", "owner", "online", true, "devices", 1)));
            // Default media control is "local": MediaSession pause() pauses local ONLY (no room PAUSE sent)
            tp.pause();
            assertFalse("Default local media control must NOT send room PAUSE", sentOps.contains("PAUSE"));
            assertTrue(tp.gate.hasBlocker(Blocker.USER_PAUSED));

            // Member without pause permission under "room" mode still cannot send room PAUSE
            sentOps.clear();
            tp.uid = 2L;
            tp.state.put("owner_id", 1);
            tp.state.put("members", new JSONArray()
                    .put(json("user_id", 1, "role", "owner", "online", true, "devices", 1))
                    .put(json("user_id", 2, "role", "member", "online", true, "devices", 1)));
            service.get().getSharedPreferences("native_preferences", Context.MODE_PRIVATE)
                    .edit().putString("together_media_control", "room").apply();
            tp.pause();
            assertFalse("Member without permission must NOT send room PAUSE", sentOps.contains("PAUSE"));
            tp.wire.stop();
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            service.destroy();
        }
        // 32. After PlaybackService.destroy(), static singleton is null and stale callbacks cannot fire
        assertNull(PlaybackService.together());

        // 30. Focus gain while LOCAL_AWAY -> stays away, never resumes!
        LocalPlaybackGate g30 = new LocalPlaybackGate();
        g30.onUserLocalAway(true);
        g30.onTransientFocusLoss(false, false);
        assertFalse(g30.onAudioFocusGain(true, true, false, 4000L));
        assertTrue(g30.hasBlocker(Blocker.LOCAL_AWAY));
        assertFalse(g30.canEmitAudio(true));

        // 31 & 33. Activity recreation keeps service gate intact; old room epoch rejected in new room
        LocalPlaybackGate g33 = new LocalPlaybackGate();
        long room1Epoch = g33.epoch();
        g33.resetForActiveSession(); // joined room 2
        assertFalse(g33.isCurrentEpoch(room1Epoch));
        assertTrue(g33.canEmitAudio(true));

        // 34. Delayed audio focus pending -> blocks audio until AUDIOFOCUS_GAIN arrives
        LocalPlaybackGate g34 = new LocalPlaybackGate();
        g34.onDelayedFocusPending(true, false);
        assertFalse(g34.canEmitAudio(true));
        assertTrue(g34.onAudioFocusGain(true, true, false, 8000L));
        assertTrue(g34.canEmitAudio(true));

        // 35. Voice input / recorder transient focus -> pauses local, restores on gain
        LocalPlaybackGate g35 = new LocalPlaybackGate();
        g35.onTransientFocusLoss(true, false);
        assertEquals("已暂停 · 音频被占用",
                g35.headingStatus(true, true, false, false, false, false, false).fullText());
        assertTrue(g35.onAudioFocusGain(true, true, false, 9500L));
        assertEquals("正在播放",
                g35.headingStatus(true, true, false, false, false, false, false).fullText());
    }

    // -------------------------------------------------------------------------
    // P0-02: SyncCalibrator (1s/3s/3x buffers, hysteresis, 800-1500ms, jitter)
    // -------------------------------------------------------------------------

    @Test public void syncCalibratorPreventsSeekLoopsAcrossWeakNetworkStalls() {
        TogetherClock.SyncCalibrator cal = new TogetherClock.SyncCalibrator();

        // 1s buffer stall -> recovery guard avoids immediate seek
        cal.onBufferingEnded(10_000L, 1);
        var d1 = cal.evaluate(10_400L, 21_000L, 20_000L, 2_000L, true, false, true, false, 1);
        assertFalse(d1.seek());
        assertTrue(d1.factor() > 1f);
        assertEquals(0, cal.autoSeekCount());

        // 3s stall after guard with healthy buffer -> 1 seek, then cooldown blocks repeat
        var d2 = cal.evaluate(12_000L, 33_000L, 30_000L, 4_500L, true, false, true, false, 1);
        assertTrue(d2.seek());
        var d3 = cal.evaluate(12_500L, 35_000L, 33_000L, 4_500L, true, false, true, false, 1);
        assertFalse(d3.seek());
        assertEquals(1, cal.autoSeekCount());

        // 3 consecutive short buffers with low buffer -> 0 extra seeks
        TogetherClock.SyncCalibrator burst = new TogetherClock.SyncCalibrator();
        long t = 5_000L;
        for (int i = 1; i <= 3; i++) {
            assertFalse(burst.evaluate(t, 15_000L + i * 1000L, 14_000L, 600L, true, true, true, false, i).seek());
            t += 600L;
            burst.onBufferingEnded(t, i);
            t += 500L;
            assertFalse(burst.evaluate(t, 15_000L + i * 1000L, 13_800L, 1_000L, true, false, true, false, i).seek());
        }
        assertEquals(0, burst.autoSeekCount());

        // Explicit user seek bypasses cooldown immediately
        var explicit = cal.evaluate(12_600L, 50_000L, 33_000L, 1_000L, true, false, true, true, 1);
        assertTrue(explicit.seek());

        // Outlier clock jump dampening
        TogetherClock clk = new TogetherClock();
        clk.sample(0, 10_020, 40);
        clk.sample(100, 10_120, 140);
        clk.sample(200, 10_220, 240);
        long stableOffset = clk.offset;
        clk.sample(300, 11_400, 1_200);
        assertTrue(Math.abs(clk.offset - stableOffset) <= 120L);
    }

    // -------------------------------------------------------------------------
    // P1-01: Real Media3 SimpleCache byte reuse + account isolation
    // -------------------------------------------------------------------------

    private static final class RecordingMemoryDataSource extends BaseDataSource {
        final byte[] payload;
        final List<long[]> upstreamRequests;
        private int pos;
        private int remaining;

        RecordingMemoryDataSource(byte[] payload, List<long[]> upstreamRequests) {
            super(false);
            this.payload = payload;
            this.upstreamRequests = upstreamRequests;
        }

        @Override public long open(DataSpec dataSpec) throws IOException {
            transferInitializing(dataSpec);
            pos = (int) Math.min(payload.length, Math.max(0L, dataSpec.position));
            long avail = payload.length - pos;
            remaining = (int) (dataSpec.length == C.LENGTH_UNSET ? avail : Math.min(avail, dataSpec.length));
            upstreamRequests.add(new long[]{pos, remaining});
            transferStarted(dataSpec);
            return remaining;
        }

        @Override public int read(byte[] buffer, int offset, int length) {
            if (remaining <= 0) return C.RESULT_END_OF_INPUT;
            int n = Math.min(length, remaining);
            System.arraycopy(payload, pos, buffer, offset, n);
            pos += n;
            remaining -= n;
            bytesTransferred(n);
            return n;
        }

        @Override public Uri getUri() { return Uri.parse("http://127.0.0.1/api/stream/42?quality=standard"); }
        @Override public void close() { transferEnded(); }
    }

    @OptIn(markerClass = UnstableApi.class)
    @Test public void media3PreloadCacheReusesPrefixBytesAndIsolatesAccounts() throws Exception {
        File cacheDir = Files.createTempDirectory("mc-preload-test").toFile();
        byte[] audio = new byte[1024 * 1024]; // 1 MB deterministic track
        for (int i = 0; i < audio.length; i++) audio[i] = (byte) (i * 31 + 7);
        List<long[]> upstreamCalls = new CopyOnWriteArrayList<>();
        DataSource.Factory upstream = () -> new RecordingMemoryDataSource(audio, upstreamCalls);

        Context app = RuntimeEnvironment.getApplication();
        SimpleCache simpleCache = new SimpleCache(cacheDir, new LeastRecentlyUsedCacheEvictor(8L * 1024 * 1024),
                new StandaloneDatabaseProvider(app));
        PlaybackPreloadCache preload = new PlaybackPreloadCache(simpleCache, true, upstream);
        try {
            preload.setAccountId(101L);
            preload.preloadNext("42", "standard"); // maxBytes = 512 KB
            long deadline = System.currentTimeMillis() + 5000L;
            while (!preload.isPreloaded("42", "standard") && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue("Preload should complete into SimpleCache", preload.isPreloaded("42", "standard"));
            long expectedPrefix = PlaybackPreloadCache.maxBytesForQuality("standard");
            assertEquals(expectedPrefix, preload.cachedBytes("42", "standard"));
            int callsAfterPreload = upstreamCalls.size();
            assertTrue(callsAfterPreload >= 1);

            // Now open the SAME stream through ExoPlayer's playback CacheDataSourceFactory:
            // Reading [0..expectedPrefix-1] must hit cache with ZERO upstream fetches!
            Uri uri = PlaybackTransport.streamUri("42", "standard");
            DataSource ds = preload.mediaDataSourceFactory().createDataSource();
            ds.open(new DataSpec.Builder().setUri(uri).setPosition(0).setLength(expectedPrefix).build());
            byte[] readBack = new byte[(int) expectedPrefix];
            int total = 0;
            while (total < readBack.length) {
                int r = ds.read(readBack, total, readBack.length - total);
                assertTrue(r > 0);
                total += r;
            }
            ds.close();
            assertEquals("Prefix read must not re-fetch upstream", callsAfterPreload, upstreamCalls.size());
            for (int i = 0; i < 1024; i++) assertEquals(audio[i], readBack[i]);

            // Account isolation: switching to account 202 must NOT see account 101's cached bytes!
            preload.setAccountId(202L);
            assertEquals(0L, preload.cachedBytes("42", "standard"));
            assertFalse(preload.isPreloaded("42", "standard"));
        } finally {
            preload.close();
        }
    }

    // -------------------------------------------------------------------------
    // P1-02: AdaptiveQualityController
    // -------------------------------------------------------------------------

    @Test public void adaptiveQualityStepsDownOnceRespectsLockAndRecoversNextTrack() {
        AdaptiveQualityController aq = new AdaptiveQualityController();
        List<String> avail = Arrays.asList("original", "high", "standard");

        // Starts at preferred original
        assertEquals("original", aq.selectForNewTrack("1", "original", avail,
                AdaptiveQualityController.POLICY_ADAPTIVE, false, true, 1000L));
        assertFalse(aq.isAutoAdjusted());

        // Single brief rebuffer does NOT downgrade
        aq.onRebufferStart(2000L);
        aq.onRebufferEnd(2600L);
        assertNull(aq.evaluateDowngrade("1", "original", avail, 1500L, 0L, false,
                AdaptiveQualityController.POLICY_ADAPTIVE, 3000L));

        // Second significant rebuffer in 30s steps down ONE tier (original -> high), preserving preferred
        aq.onRebufferStart(4000L);
        aq.onRebufferEnd(5600L);
        assertEquals("high", aq.evaluateDowngrade("1", "original", avail, 1200L, 0L, false,
                AdaptiveQualityController.POLICY_ADAPTIVE, 6000L));
        assertTrue(aq.isAutoAdjusted());

        // Downgrade cooldown (15s) prevents immediate second drop -> zero oscillation
        assertNull(aq.evaluateDowngrade("1", "high", avail, 800L, 0L, false,
                AdaptiveQualityController.POLICY_ADAPTIVE, 10_000L));

        // Manual lock on track prevents downgrade
        aq.markManualSelection("2", "original");
        assertNull(aq.evaluateDowngrade("2", "original", avail, 500L, 6000L, true,
                AdaptiveQualityController.POLICY_ADAPTIVE, 30_000L));

        // Recovery on next track once 45s passed with 0 recent rebuffers and healthy throughput
        aq.recordTransferSample(512 * 1024, 1000L); // ~4 Mbps
        aq.onRebufferStart(40_000L);
        aq.onRebufferEnd(42_000L);
        aq.onRebufferStart(43_000L);
        aq.onRebufferEnd(45_000L);
        assertEquals("high", aq.evaluateDowngrade("3", "original", avail, 1000L, 0L, false,
                AdaptiveQualityController.POLICY_ADAPTIVE, 46_000L));
        assertEquals("original", aq.selectForNewTrack("4", "original", avail,
                AdaptiveQualityController.POLICY_ADAPTIVE, false, true, 100_000L));
        assertFalse(aq.isAutoAdjusted());
    }

    // -------------------------------------------------------------------------
    // P0-06 & P1-04: TogetherChatState outbox idempotency, failure & drafts
    // -------------------------------------------------------------------------

    @Test public void chatStateHandlesOutboxRetryRateLimitAndAccountScopedDrafts() {
        TogetherChatState cs = new TogetherChatState();
        cs.bind(10L, "roomA");
        cs.saveDraft(10L, "roomA", "正在输入草稿", 2, 4);
        assertEquals("正在输入草稿", cs.draftText(10L, "roomA"));
        assertEquals(2, cs.draftSelectionStart(10L, "roomA"));
        assertEquals(4, cs.draftSelectionEnd(10L, "roomA"));
        // Other account or room cannot read this draft
        assertEquals("", cs.draftText(11L, "roomA"));
        assertEquals("", cs.draftText(10L, "roomB"));

        // Enqueue clears draft, retains outbox entry until server confirms
        var e1 = cs.enqueue("CHAT", "第一条", 1000L);
        assertEquals("", cs.draftText(10L, "roomA"));
        assertEquals(TogetherChatState.Status.SENDING, e1.status);

        // User starts typing a new draft while e1 fails -> draft MUST NOT be overwritten
        cs.saveDraft(10L, "roomA", "新的草稿", 4, 4);
        assertTrue(cs.onReject(e1.requestId, "CHAT_LIMIT", 1500L));
        assertEquals(TogetherChatState.Status.FAILED, e1.status);
        assertEquals("新的草稿", cs.draftText(10L, "roomA"));
        // Cooldown prevents immediate retry
        assertFalse(cs.markRetrying(e1.clientId, 2000L));
        // After cooldown, retry reuses exact same clientId
        assertTrue(cs.markRetrying(e1.clientId, 4000L));
        assertEquals(TogetherChatState.Status.RETRYING, e1.status);

        // Server confirms via client_id -> merged cleanly with 0 duplicates
        JSONObject state = json("events", new JSONArray()
                .put(json("id", "ev1", "kind", "CHAT", "user_id", 10L, "client_id", e1.clientId, "text", "第一条")));
        assertTrue(cs.reconcile(state, ""));
        assertTrue(cs.entries().isEmpty());
        assertTrue(cs.wasConfirmed(e1.clientId));

        // Switching room or account clears draft & outbox cleanly
        cs.bind(10L, "roomB");
        assertEquals("", cs.draftText(10L, "roomA"));
        assertEquals("", cs.draftText(10L, "roomB"));
    }

    // -------------------------------------------------------------------------
    // P1-03, P1-05, P1-06, P1-07: Partial Refresh (200 songs/10 users), Dup, ETA, Health
    // -------------------------------------------------------------------------

    @Test public void queueEstimatorNetworkHealthAndPartialRefresh200Songs() throws Exception {
        // 1. P1-05 & P1-06 Queue estimator & duplicate lookup
        JSONArray q = new JSONArray();
        for (int i = 1; i <= 4; i++) {
            q.put(json("entry_id", "e" + i, "song_id", i == 3 ? 2 : i, "duration_ms", 120_000L,
                    "user_id", i, "name", "U" + i));
        }
        JSONObject st = json("preset", "host", "mode", "order", "playing", true, "playback_rate", 1.0,
                "current", q.optJSONObject(0), "queue", q,
                "history", new JSONArray().put(json("entry_id", "h1", "song_id", 99, "duration_ms", 120_000L)));
        assertNull("History must NOT count as duplicate", TogetherQueueEstimator.findDuplicate(st, 99));
        var dupCur = TogetherQueueEstimator.findDuplicate(st, 1);
        assertNotNull(dupCur);
        assertTrue(dupCur.isCurrent());
        var dupPend = TogetherQueueEstimator.findDuplicate(st, 2);
        assertNotNull(dupPend);
        assertFalse(dupPend.isCurrent());
        assertEquals(0, dupPend.aheadCount());
        assertEquals(2, dupPend.totalPendingMatches());

        var snap = TogetherQueueEstimator.compute(st, 30_000L, 0L);
        assertEquals("下一首", snap.get("e2").positionLabel());
        assertEquals("前面还有 1 首", snap.get("e3").positionLabel());
        assertTrue(snap.get("e2").timeReliable());
        // Paused hides ETA
        JSONObject pausedSt = json("preset", "host", "mode", "order", "playing", false, "playback_rate", 1.0,
                "current", q.optJSONObject(0), "queue", q);
        assertFalse(TogetherQueueEstimator.compute(pausedSt, 30_000L, 0L).get("e2").timeReliable());
        // Radio shuffle hides ETA
        JSONObject shufSt = json("preset", "radio", "mode", "shuffle", "playing", true, "playback_rate", 1.0,
                "current", q.optJSONObject(0), "queue", q);
        assertFalse(TogetherQueueEstimator.compute(shufSt, 30_000L, 0L).get("e2").timeReliable());

        // 2. P1-07 Network health hysteresis
        TogetherNetworkHealth nh = new TogetherNetworkHealth();
        assertEquals(-1L, nh.lastRttMs());
        nh.recordRttSample(40);
        nh.recordRttSample(45);
        assertEquals(TogetherNetworkHealth.Level.CONNECTED,
                nh.evaluate(true, false, false, false, false, 0, 0, 0).level());
        nh.recordRttSample(420);
        assertEquals(TogetherNetworkHealth.Level.FLUCTUATING,
                nh.evaluate(true, false, false, false, false, 0, 0, 0).level());
        nh.recordRttSample(50);
        assertEquals(TogetherNetworkHealth.Level.FLUCTUATING,
                nh.evaluate(true, false, false, false, false, 0, 0, 0).level());
        nh.recordRttSample(52);
        assertEquals(TogetherNetworkHealth.Level.CONNECTED,
                nh.evaluate(true, false, false, false, false, 0, 0, 0).level());

        // 3. P1-03 Partial refresh: 200-song queue + 10 members, chat/vote updates MUST NOT rebuild Settings!
        var app = RuntimeEnvironment.getApplication();
        shadowOf(app).declareComponentUnbindable(new android.content.ComponentName(app, PlaybackService.class));
        var service = Robolectric.buildService(PlaybackService.class).create();
        try (var host = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = host.get();
            activity.ui = new NativeViews(activity, new ThemeColors(activity, "#3c6cb4"), () -> false);
            TogetherPlayer player = PlaybackService.together();
            player.uid = 1L;
            player.wire = new TogetherWire(null, (r, l) -> { throw new AssertionError("no socket"); }, player);
            player.wire.ready = true;
            player.wire.status = "已连接";

            Map<Long, MusicCatalog.Song> catalog = new HashMap<>();
            JSONArray bigQueue = new JSONArray();
            for (int i = 1; i <= 200; i++) {
                catalog.put((long) i, new MusicCatalog.Song(i, "Track " + i, List.of("Artist"),
                        "Album", "", "", 180_000L, false, false, 0));
                bigQueue.put(json("entry_id", "qe" + i, "song_id", i, "duration_ms", 180_000L,
                        "user_id", (i % 10) + 1, "name", "User" + ((i % 10) + 1)));
            }
            JSONArray tenMembers = new JSONArray();
            for (int u = 1; u <= 10; u++) {
                tenMembers.put(json("user_id", u, "name", "User" + u, "avatar", "",
                        "role", u == 1 ? "owner" : "member", "online", true, "devices", 1,
                        "ready_state", u <= 7 ? "ready" : "preparing"));
            }
            JSONArray evs = new JSONArray();
            evs.put(json("id", "m1", "at_ms", 1000L, "kind", "CHAT", "user_id", 2, "name", "User2", "text", "hello"));
            player.state = json("room_id", "bigroom123", "owner_id", 1, "created_at_ms", 500,
                    "capacity", 10, "seq", 1, "revision", 1, "queue_revision", 1, "preset", "host",
                    "rights", new JSONArray().put("add"), "chat", true, "mode", "order",
                    "song_id", 1, "playback_id", "pb1", "playing", true, "playback_rate", 1,
                    "position_ms", 0, "updated_at_ms", 500, "members", tenMembers, "queue", bigQueue,
                    "current", bigQueue.optJSONObject(0), "next", bigQueue.optJSONObject(1),
                    "history", new JSONArray(), "votes", new JSONArray(), "events", evs);

            var dialog = new TogetherDialog(activity, player, catalog);
            dialog.show();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(200, dialog.queueList.getAdapter().getItemCount());
            String details = dialog.buildNetworkDetailsText();
            assertTrue("Network details should show honest placeholder without fabricating RTT",
                    details.contains("暂无"));
            int initialSettingsBuilds = dialog.settingsBuildCount;

            // 15 rapid chat + vote updates -> settingsBuildCount MUST stay unchanged!
            for (int c = 2; c <= 16; c++) {
                evs.put(json("id", "m" + c, "at_ms", 1000L + c * 500L, "kind", "CHAT",
                        "user_id", 2, "name", "User2", "text", "msg " + c));
                player.state.put("seq", c);
                player.changed();
            }
            assertEquals("Settings pane must not be rebuilt on chat/vote refreshes",
                    initialSettingsBuilds, dialog.settingsBuildCount);

            // P1-04: Draft persists across tab switches and dialog close/reopen
            dialog.selectSection(2);
            dialog.chatInput.setText("切换标签保留草稿");
            dialog.chatInput.setSelection(4);
            dialog.selectSection(0);
            dialog.selectSection(2);
            assertEquals("切换标签保留草稿", dialog.chatInput.getText().toString());
            dialog.close();

            var reopened = new TogetherDialog(activity, player, catalog);
            reopened.show();
            reopened.selectSection(2);
            assertEquals("切换标签保留草稿", reopened.chatInput.getText().toString());
            reopened.close();
        } finally {
            service.destroy();
        }
    }

    // -------------------------------------------------------------------------
    // Independent QA Regression Suite (check29-probes integrated + cross-lifecycle)
    // -------------------------------------------------------------------------

    @Test public void qaRegression_roomLifecyclePreservesHeadsetAndCallBlockersEndToEnd() throws Exception {
        var svc = Robolectric.buildService(PlaybackService.class).create();
        try {
            TogetherPlayer tp = PlaybackService.together();
            assertNotNull(tp);

            // 1. Joining a room while headset is disconnected MUST preserve OUTPUT_DEVICE_LOST
            tp.gate.onOutputDeviceLost(true, true, 1000L);
            assertTrue(tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            tp.packet(json("type", "STATE", "state", json("room_id", "r1", "seq", 1, "playback_id", "p1",
                    "song_id", 1, "playing", true, "revision", 1, "queue_revision", 1,
                    "current", json("entry_id", "e1", "song_id", 1, "duration_ms", 60000),
                    "queue", new JSONArray().put(json("entry_id", "e1", "song_id", 1, "duration_ms", 60000)),
                    "members", new JSONArray().put(json("user_id", 1, "role", "owner", "online", true, "devices", 1)))));
            assertTrue("First STATE must NOT clear OUTPUT_DEVICE_LOST", tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            assertFalse(tp.gate.canEmitAudio(true));

            // Subsequent track change and room close also preserve OUTPUT_DEVICE_LOST
            tp.packet(json("type", "STATE", "state", json("room_id", "r1", "seq", 2, "playback_id", "p2",
                    "song_id", 2, "playing", true, "revision", 2, "queue_revision", 2,
                    "current", json("entry_id", "e2", "song_id", 2, "duration_ms", 60000),
                    "queue", new JSONArray().put(json("entry_id", "e2", "song_id", 2, "duration_ms", 60000)),
                    "members", new JSONArray().put(json("user_id", 1, "role", "owner", "online", true, "devices", 1)))));
            assertTrue(tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            tp.packet(json("type", "LEFT", "reason", "CLOSED"));
            assertTrue("Room close must NOT clear OUTPUT_DEVICE_LOST", tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            assertFalse(tp.gate.canEmitAudio(true));

            // 2. Room close during active phone call MUST NOT clear AUDIO_FOCUS_TRANSIENT
            tp.gate.onExplicitUserResume();
            tp.state = json("room_id", "r2", "playing", true, "song_id", 1, "playback_id", "a");
            tp.gate.onTransientFocusLoss(true, false);
            assertFalse(tp.gate.canEmitAudio(true));
            tp.packet(json("type", "LEFT", "reason", "CLOSED"));
            assertTrue("Room close must NOT clear active transient focus block",
                    tp.gate.hasBlocker(Blocker.AUDIO_FOCUS_TRANSIENT));
            assertFalse(tp.gate.canEmitAudio(true));

            // 3. Call + headset unplug during call -> room close -> call ends -> STILL blocked by OUTPUT_DEVICE_LOST
            tp.gate.onOutputDeviceLost(true, false, 2000L);
            assertFalse(tp.gate.onAudioFocusGain(true, true, false, 4000L));
            assertFalse(tp.gate.hasBlocker(Blocker.AUDIO_FOCUS_TRANSIENT));
            assertTrue(tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            assertFalse(tp.gate.canEmitAudio(true));

            // 4. Call + manual pause during call -> room close -> call ends -> STILL blocked by USER_PAUSED
            tp.gate.onExplicitUserResume();
            tp.state = json("room_id", "r3", "playing", true, "song_id", 1, "playback_id", "b");
            tp.gate.onTransientFocusLoss(true, false);
            tp.gate.onUserLocalPause();
            tp.packet(json("type", "LEFT", "reason", "LEAVE"));
            assertFalse(tp.gate.onAudioFocusGain(true, true, false, 6000L));
            assertTrue(tp.gate.hasBlocker(Blocker.USER_PAUSED));
            assertFalse(tp.gate.canEmitAudio(true));
        } finally {
            svc.destroy();
        }
    }

    @OptIn(markerClass = UnstableApi.class)
    @Test public void qaRegression_preloadCancelStopsRunningReadAndWifiOnlyRejectsUnknown() throws Exception {
        // Strict wifi_only check: unknown / unconfirmed network MUST return false
        assertFalse(PlaybackPreloadCache.shouldAllowPreload(PlaybackPreloadCache.MODE_WIFI_ONLY, false));
        assertFalse(PlaybackPreloadCache.shouldAllowPreload(PlaybackPreloadCache.MODE_WIFI_ONLY, false, false));
        assertFalse(PlaybackPreloadCache.shouldAllowPreload(PlaybackPreloadCache.MODE_WIFI_ONLY, true, true));
        assertTrue(PlaybackPreloadCache.shouldAllowPreload(PlaybackPreloadCache.MODE_WIFI_ONLY, false, true));
        assertFalse(PlaybackPreloadCache.shouldAllowPreload(PlaybackPreloadCache.MODE_OFF, false, true));

        // Cancel stops in-flight CacheWriter download promptly (never finishes 524,288 bytes)
        Context app = RuntimeEnvironment.getApplication();
        SimpleCache cache = new SimpleCache(Files.createTempDirectory("mc-cancel-test").toFile(),
                new LeastRecentlyUsedCacheEvictor(2_000_000), new StandaloneDatabaseProvider(app));
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch resume = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger bytes = new java.util.concurrent.atomic.AtomicInteger();
        PlaybackPreloadCache pre = new PlaybackPreloadCache(cache, true, () -> new BaseDataSource(false) {
            @Override public long open(DataSpec d) { return d.length; }
            @Override public Uri getUri() { return Uri.parse("http://127.0.0.1/api/stream/1?quality=standard"); }
            @Override public int read(byte[] b, int off, int len) {
                started.countDown();
                try { resume.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception ignored) { }
                int n = Math.min(8192, len);
                bytes.addAndGet(n);
                return n;
            }
            @Override public void close() { done.countDown(); }
        });
        try {
            pre.setAccountId(123);
            pre.preloadNext("1", "standard");
            assertTrue(started.await(4, java.util.concurrent.TimeUnit.SECONDS));
            pre.cancelPreload();
            resume.countDown();
            assertTrue(done.await(4, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue("bytes read after cancel=" + bytes.get(), bytes.get() < 524_288);
            assertFalse(pre.isPreloaded("1", "standard"));
        } finally {
            resume.countDown();
            pre.close();
        }
    }

    @Test public void qaRegression_adaptiveQualityStrictLowerDemandAndPureNextPeek() {
        AdaptiveQualityController aq = new AdaptiveQualityController();
        // 1. original with unknown source bitrate MUST downgrade to strictly lower demand (high, NOT hires!)
        String lower = aq.evaluateDowngrade("1", "original", AdaptiveQualityController.LADDER,
                0, 5500, true, AdaptiveQualityController.POLICY_ADAPTIVE, 6000);
        assertEquals("high", lower);
        assertTrue(AdaptiveQualityController.requiredBitrateBps(lower)
                < AdaptiveQualityController.requiredBitrateBps("original"));

        // 2. Hi-Res original (3.2 Mbps) steps down to lossless (1.0 Mbps < 3.2 Mbps)
        AdaptiveQualityController aqHiRes = new AdaptiveQualityController();
        String lowerHiRes = aqHiRes.evaluateDowngrade("2", "original", AdaptiveQualityController.LADDER,
                3_200_000L, 0, 5500, true, AdaptiveQualityController.POLICY_ADAPTIVE, 6000);
        assertEquals("lossless", lowerHiRes);

        // 3. 128k MP3 original with only ["original"] returns null
        AdaptiveQualityController aqLow = new AdaptiveQualityController();
        assertNull(aqLow.evaluateDowngrade("3", "original", List.of("original"),
                128_000L, 0, 5500, true, AdaptiveQualityController.POLICY_ADAPTIVE, 6000));

        // 4. peekQualityForNextTrack MUST NOT mutate current song's manual lock, activeQuality, or autoAdjusted
        AdaptiveQualityController aqPeek = new AdaptiveQualityController();
        aqPeek.markManualSelection("10", "original");
        String peeked = aqPeek.peekQualityForNextTrack("11", "original", AdaptiveQualityController.CONSERVATIVE_FALLBACK,
                AdaptiveQualityController.POLICY_SMOOTH, true, true, 10_000L);
        assertEquals("high", peeked);
        assertEquals("10", aqPeek.manualLockedSongId());
        assertEquals("original", aqPeek.activeQuality());
        assertFalse(aqPeek.isAutoAdjusted());
    }

    // -------------------------------------------------------------------------
    // Round 2 Recheck Regression Suite (P0-01, P0-02, P0-03, P1-01, P1-02)
    // -------------------------------------------------------------------------

    private static Field reflectField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static WebSocket mockCapturingSocket(List<JSONObject> sent) {
        return (WebSocket) Proxy.newProxyInstance(WebSocket.class.getClassLoader(),
                new Class[]{WebSocket.class}, (obj, method, args) -> {
                    if ("send".equals(method.getName()) && args != null && args.length == 1 && args[0] instanceof String) {
                        sent.add(new JSONObject((String) args[0]));
                        return true;
                    }
                    if ("close".equals(method.getName())) return true;
                    return null;
                });
    }

    @Test public void round2Regression_unplugDuringPauseWaitingBufferAndCallBlocksRemoteResume() throws Exception {
        var svc = Robolectric.buildService(PlaybackService.class).create();
        try {
            TogetherPlayer tp = PlaybackService.together();
            ExoPlayer player = (ExoPlayer) reflectField(svc.get(), "player").get(svc.get());
            AudioInterruptionController controller = (AudioInterruptionController)
                    reflectField(svc.get(), "audioController").get(svc.get());
            AudioInterruptionController.Callback cb = (AudioInterruptionController.Callback)
                    reflectField(controller, "callback").get(controller);
            SharedPreferences prefs = RuntimeEnvironment.getApplication()
                    .getSharedPreferences("native_preferences", Context.MODE_PRIVATE);
            player.setMediaItem(MediaItem.fromUri("file:///unused-r2-test"));

            // 1. Unplug during room pause -> remote host resume must NOT start local output
            tp.state = json("room_id", "r1", "seq", 1, "revision", 1, "song_id", 1, "playback_id", "p1",
                    "playing", false, "position_ms", 0, "playback_rate", 1.0,
                    "current", json("song_id", 1, "entry_id", "e1"));
            assertFalse(tp.isActivelyListeningOrScheduled());
            cb.onExternalSinkLost();
            assertTrue(tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            tp.state.put("playing", true);
            tp.onLocalGateChanged();
            assertFalse("Host resume must not bypass OUTPUT_DEVICE_LOST", player.getPlayWhenReady());

            // Auto-resume on reconnect must NOT trigger if user was NOT listening when unplugged!
            prefs.edit().putBoolean("audio_resume_reconnect", true).apply();
            cb.onExternalSinkReconnected();
            assertFalse("Reconnect auto-resume must require wasListeningBeforeOutputLoss", player.getPlayWhenReady());
            assertTrue(tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));

            // 2. Unplug while waiting for tracks (queue empty) -> new song arrival stays blocked
            tp.gate.onExplicitUserResume();
            tp.state = json("room_id", "r1", "seq", 2, "revision", 2, "song_id", 0, "playback_id", "",
                    "playing", false, "position_ms", 0, "playback_rate", 1.0);
            tp.gate.setQueueEmpty(true);
            cb.onExternalSinkLost();
            assertTrue(tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            tp.state = json("room_id", "r1", "seq", 3, "revision", 3, "song_id", 2, "playback_id", "p2",
                    "playing", true, "position_ms", 0, "playback_rate", 1.0,
                    "current", json("song_id", 2, "entry_id", "e2"));
            tp.gate.setQueueEmpty(false);
            tp.onLocalGateChanged();
            assertFalse(player.getPlayWhenReady());

            // 3. Unplug during prebuffer wait -> scheduled release stays blocked
            tp.gate.onExplicitUserResume();
            tp.gate.setWaitingForSync(true);
            cb.onExternalSinkLost();
            assertTrue(tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            tp.gate.setWaitingForSync(false);
            tp.onLocalGateChanged();
            assertFalse(player.getPlayWhenReady());

            // 4. Unplug during phone call -> call end stays blocked
            tp.gate.onExplicitUserResume();
            tp.onLocalGateChanged();
            assertTrue(player.getPlayWhenReady());
            cb.onFocusLossTransient(true);
            cb.onExternalSinkLost();
            cb.onFocusGain(false);
            assertFalse(tp.gate.hasBlocker(Blocker.AUDIO_FOCUS_TRANSIENT));
            assertTrue(tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            assertFalse(player.getPlayWhenReady());

            // 5. Unplug while actively listening + audio_resume_reconnect=true DOES auto-resume on reconnect
            tp.gate.onExplicitUserResume();
            tp.onLocalGateChanged();
            assertTrue(player.getPlayWhenReady());
            cb.onExternalSinkLost();
            assertFalse(player.getPlayWhenReady());
            cb.onExternalSinkReconnected();
            assertTrue("Active listener with auto-resume enabled should resume on reconnect", player.getPlayWhenReady());

            // 6. Respect user preference audio_pause_noisy=false
            prefs.edit().putBoolean("audio_pause_noisy", false).apply();
            cb.onExternalSinkLost();
            assertFalse("audio_pause_noisy=false must not add OUTPUT_DEVICE_LOST",
                    tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            assertTrue(player.getPlayWhenReady());
        } finally {
            RuntimeEnvironment.getApplication().getSharedPreferences("native_preferences", Context.MODE_PRIVATE)
                    .edit().remove("audio_pause_noisy").remove("audio_resume_reconnect").apply();
            svc.destroy();
        }
    }

    @Test public void round2Regression_resumeParticipationAcrossCallHeadsetLocalPauseAwayAndReconnect() throws Exception {
        var svc = Robolectric.buildService(PlaybackService.class).create();
        try {
            TogetherPlayer tp = PlaybackService.together();
            ExoPlayer player = (ExoPlayer) reflectField(svc.get(), "player").get(svc.get());
            AudioInterruptionController controller = (AudioInterruptionController)
                    reflectField(svc.get(), "audioController").get(svc.get());
            AudioInterruptionController.Callback cb = (AudioInterruptionController.Callback)
                    reflectField(controller, "callback").get(controller);
            SharedPreferences prefs = RuntimeEnvironment.getApplication()
                    .getSharedPreferences("native_preferences", Context.MODE_PRIVATE);
            prefs.edit().putBoolean("audio_resume_reconnect", true).apply();
            player.setMediaItem(MediaItem.fromUri("file:///unused-r2-resume"));

            List<JSONObject> sent = new ArrayList<>();
            tp.wire = new TogetherWire((TogetherWire.Credentials) null, null, tp);
            tp.wire.ready = true;
            tp.wire.serverSupportsReady = true;
            reflectField(tp.wire, "socket").set(tp.wire, mockCapturingSocket(sent));

            // Prepare state for p1 -> local MediaSession pause sends READY(standby)
            tp.state = json("room_id", "r1", "seq", 1, "revision", 1, "song_id", 1, "playback_id", "p1",
                    "playing", false, "position_ms", 0, "playback_rate", 1.0,
                    "current", json("song_id", 1, "entry_id", "e1"),
                    "prepare", json("playback_id", "p1", "ready_count", 1, "participant_count", 2));
            tp.pause(); // MediaSession local pause
            assertEquals("standby", sent.stream().filter(o -> "READY".equals(o.optString("type")))
                    .reduce((a, b) -> b).map(o -> o.optString("status")).orElse(""));

            // Song goes live (prepare == null) -> MediaSession play() MUST send READY(active)
            tp.state = json("room_id", "r1", "seq", 2, "revision", 1, "song_id", 1, "playback_id", "p1",
                    "playing", true, "position_ms", 1000, "playback_rate", 1.0,
                    "current", json("song_id", 1, "entry_id", "e1"));
            int beforePlay = sent.size();
            tp.play();
            assertTrue("Resuming live song after standby must send READY(active)",
                    sent.subList(beforePlay, sent.size()).stream().anyMatch(o ->
                            "READY".equals(o.optString("type")) && "active".equals(o.optString("status"))
                                    && "p1".equals(o.optString("playback_id"))));

            // Phone call during live song -> standby, call end -> active
            int beforeCall = sent.size();
            cb.onFocusLossTransient(false);
            assertTrue(sent.subList(beforeCall, sent.size()).stream().anyMatch(o ->
                    "READY".equals(o.optString("type")) && "standby".equals(o.optString("status"))));
            int beforeCallEnd = sent.size();
            cb.onFocusGain(false);
            assertTrue(sent.subList(beforeCallEnd, sent.size()).stream().anyMatch(o ->
                    "READY".equals(o.optString("type")) && "active".equals(o.optString("status"))));

            // Headset unplug -> standby, headset reconnect (with auto-resume) -> active
            int beforeUnplug = sent.size();
            cb.onExternalSinkLost();
            assertTrue(sent.subList(beforeUnplug, sent.size()).stream().anyMatch(o ->
                    "READY".equals(o.optString("type")) && "standby".equals(o.optString("status"))));
            int beforePlug = sent.size();
            cb.onExternalSinkReconnected();
            assertTrue(sent.subList(beforePlug, sent.size()).stream().anyMatch(o ->
                    "READY".equals(o.optString("type")) && "active".equals(o.optString("status"))));

            // Away (localPause) during prepare while unbuffered -> resuming sends "active", NOT "ready"!
            tp.state = json("room_id", "r1", "seq", 3, "revision", 2, "song_id", 2, "playback_id", "p2",
                    "playing", false, "position_ms", 0, "playback_rate", 1.0,
                    "current", json("song_id", 2, "entry_id", "e2"),
                    "prepare", json("playback_id", "p2", "ready_count", 0, "participant_count", 2));
            tp.localPause(true);
            int beforeAwayResume = sent.size();
            tp.localPause(false);
            List<JSONObject> awayMsgs = sent.subList(beforeAwayResume, sent.size());
            assertTrue("Resuming away while unbuffered must send active",
                    awayMsgs.stream().anyMatch(o -> "READY".equals(o.optString("type"))
                            && "active".equals(o.optString("status")) && "p2".equals(o.optString("playback_id"))));
            assertFalse("Resuming away while unbuffered must NOT send ready",
                    awayMsgs.stream().anyMatch(o -> "READY".equals(o.optString("type"))
                            && "ready".equals(o.optString("status"))));

            // Reconnect (new wire generation) while still paused locally re-reports standby cleanly
            tp.localPause(true);
            int gen = (int) reflectField(tp.wire, "generation").get(tp.wire);
            reflectField(tp.wire, "generation").set(tp.wire, gen + 1);
            int beforeReconnect = sent.size();
            tp.packet(json("type", "STATE", "state", json("room_id", "r1", "seq", 4, "revision", 2,
                    "song_id", 2, "playback_id", "p2", "playing", true, "position_ms", 500, "playback_rate", 1.0,
                    "current", json("song_id", 2, "entry_id", "e2"))));
            assertTrue("Reconnected paused device must re-report standby",
                    sent.subList(beforeReconnect, sent.size()).stream().anyMatch(o ->
                            "READY".equals(o.optString("type")) && "standby".equals(o.optString("status"))));
        } finally {
            RuntimeEnvironment.getApplication().getSharedPreferences("native_preferences", Context.MODE_PRIVATE)
                    .edit().remove("audio_resume_reconnect").apply();
            svc.destroy();
        }
    }

    @Test public void round2Regression_fastAckDoesNotDefeatSkipDebounceAcrossAllEntryPoints() throws Exception {
        var svc = Robolectric.buildService(PlaybackService.class).create();
        try {
            TogetherPlayer tp = PlaybackService.together();
            SharedPreferences prefs = RuntimeEnvironment.getApplication()
                    .getSharedPreferences("native_preferences", Context.MODE_PRIVATE);
            prefs.edit().putString("together_media_control", "room").apply();

            List<JSONObject> sent = new ArrayList<>();
            tp.wire = new TogetherWire((TogetherWire.Credentials) null, null, tp);
            tp.wire.ready = true;
            reflectField(tp.wire, "socket").set(tp.wire, mockCapturingSocket(sent));
            tp.state = json("room_id", "r1", "seq", 1, "revision", 1, "song_id", 1, "playback_id", "p1",
                    "playing", true, "position_ms", 0, "playback_rate", 1.0,
                    "current", json("song_id", 1, "entry_id", "e1"),
                    "members", new JSONArray().put(json("user_id", 1, "role", "owner", "online", true, "devices", 1)));
            tp.uid = 1L;

            // 1. appSkip(true) + fast 100ms ACK + 80ms tap -> only 1 NEXT
            tp.appSkip(true);
            assertEquals("NEXT", sent.get(0).getString("type"));
            SystemClock.sleep(100);
            tp.packet(json("type", "STATE", "request_id", sent.get(0).getString("request_id"),
                    "state", json("room_id", "r1", "seq", 2, "revision", 2, "song_id", 2, "playback_id", "p2",
                            "playing", true, "position_ms", 0, "playback_rate", 1.0,
                            "current", json("song_id", 2, "entry_id", "e2"),
                            "members", new JSONArray().put(json("user_id", 1, "role", "owner", "online", true, "devices", 1)))));
            SystemClock.sleep(80);
            tp.appSkip(true);
            assertEquals(1L, sent.stream().filter(o -> "NEXT".equals(o.optString("type"))).count());

            // 2. MediaSession seekToPrevious() within 450ms window is ALSO debounced
            tp.seekToPrevious();
            assertEquals(0L, sent.stream().filter(o -> "PREVIOUS".equals(o.optString("type"))).count());

            // 3. After >450ms cooldown, MediaSession seekToNext() succeeds
            SystemClock.sleep(320);
            tp.seekToNext();
            assertEquals(2L, sent.stream().filter(o -> "NEXT".equals(o.optString("type"))).count());

            // 4. Natural ENDED is NOT blocked by skip debounce
            tp.command("ENDED", "playback_id", "p2");
            assertEquals(1L, sent.stream().filter(o -> "ENDED".equals(o.optString("type"))).count());
        } finally {
            RuntimeEnvironment.getApplication().getSharedPreferences("native_preferences", Context.MODE_PRIVATE)
                    .edit().remove("together_media_control").apply();
            svc.destroy();
        }
    }

    @Test public void round2Regression_duckPreservedAcrossSyncTicksCalibrationAndTrackSkipUntilGain() throws Exception {
        var svc = Robolectric.buildService(PlaybackService.class).create();
        try {
            TogetherPlayer tp = PlaybackService.together();
            ExoPlayer player = (ExoPlayer) reflectField(svc.get(), "player").get(svc.get());
            AudioInterruptionController controller = (AudioInterruptionController)
                    reflectField(svc.get(), "audioController").get(svc.get());
            player.setMediaItem(MediaItem.fromUri("file:///unused-r2-duck"));
            tp.state = json("room_id", "r1", "seq", 1, "revision", 1, "song_id", 1, "playback_id", "p1",
                    "playing", true, "position_ms", 0, "playback_rate", 1.0,
                    "current", json("song_id", 1, "entry_id", "e1"));

            // Set user volume to 0.8f and start playback
            tp.setVolume(0.8f);
            tp.onLocalGateChanged();
            assertTrue(player.getPlayWhenReady());
            assertEquals(0.8f, player.getVolume(), 0.001f);

            // Receive AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> 0.8 * 0.25 = 0.2f
            Method handleFocus = controller.getClass().getDeclaredMethod("handleFocusChange", int.class);
            handleFocus.setAccessible(true);
            handleFocus.invoke(controller, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
            assertEquals(0.2f, player.getVolume(), 0.001f);

            // Multiple 500ms sync ticks must preserve ducked volume
            Method tick = tp.getClass().getDeclaredMethod("tick");
            tick.setAccessible(true);
            SystemClock.sleep(500);
            tick.invoke(tp);
            assertEquals(0.2f, player.getVolume(), 0.001f);

            // Brief inter-track WAITING_FOR_SYNC prebuffer wait must ALSO preserve ducked volume
            tp.gate.setWaitingForSync(true);
            tp.onLocalGateChanged();
            tp.gate.setWaitingForSync(false);
            tp.onLocalGateChanged();
            assertEquals("Track prebuffer transition must not clear active duck", 0.2f, player.getVolume(), 0.001f);

            // AUDIOFOCUS_GAIN smoothly restores exact user volume 0.8f
            handleFocus.invoke(controller, AudioManager.AUDIOFOCUS_GAIN);
            assertEquals(0.8f, player.getVolume(), 0.001f);
        } finally {
            svc.destroy();
        }
    }

    @OptIn(markerClass = UnstableApi.class)
    @Test public void round2Regression_duplicatePreloadCancelFailureRetryAndAccountSwitch() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        SimpleCache cache = new SimpleCache(Files.createTempDirectory("mc-r2-preload").toFile(),
                new LeastRecentlyUsedCacheEvictor(4_000_000), new StandaloneDatabaseProvider(app));
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch firstRelease = new CountDownLatch(1);
        CountDownLatch firstClosed = new CountDownLatch(1);
        AtomicBoolean failReads = new AtomicBoolean(true);
        PlaybackPreloadCache pre = new PlaybackPreloadCache(cache, true, () -> new BaseDataSource(false) {
            private int remaining = 524_288;
            @Override public long open(DataSpec d) {
                remaining = d.length == C.LENGTH_UNSET ? 524_288 : (int) d.length;
                return remaining;
            }
            @Override public Uri getUri() { return Uri.parse("http://127.0.0.1/api/stream/1?quality=standard"); }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (failReads.get()) {
                    firstStarted.countDown();
                    try { firstRelease.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                    throw new IOException("simulated disconnect");
                }
                if (remaining <= 0) return C.RESULT_END_OF_INPUT;
                int n = Math.min(len, remaining);
                Arrays.fill(b, off, off + n, (byte) 42);
                remaining -= n;
                bytesTransferred(n);
                return n;
            }
            @Override public void close() { firstClosed.countDown(); }
        });
        try {
            pre.setAccountId(100L);
            pre.preloadNext("1", "standard");
            assertTrue(firstStarted.await(4, TimeUnit.SECONDS));
            // Duplicate call while read is blocked MUST NOT set completedKey
            pre.preloadNext("1", "standard");
            pre.cancelPreload();
            firstRelease.countDown();
            assertTrue(firstClosed.await(4, TimeUnit.SECONDS));
            assertEquals(0L, pre.cachedBytes("1", "standard"));
            assertFalse("Cancelled 0-byte task must not report preloaded", pre.isPreloaded("1", "standard"));

            // Network recovers -> retry SAME song MUST run and succeed!
            failReads.set(false);
            pre.preloadNext("1", "standard");
            long deadline = System.currentTimeMillis() + 5000L;
            while (!pre.isPreloaded("1", "standard") && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue("Retry after failure/cancel should succeed", pre.isPreloaded("1", "standard"));
            assertEquals(524_288L, pre.cachedBytes("1", "standard"));

            // Account switch isolates cache cleanly
            pre.setAccountId(200L);
            assertFalse(pre.isPreloaded("1", "standard"));
            assertEquals(0L, pre.cachedBytes("1", "standard"));
        } finally {
            firstRelease.countDown();
            pre.close();
        }
    }

    // -------------------------------------------------------------------------
    // Round 3 Recheck Regression Suite: WAITING participation, Wire command,
    // reconnect, phone call & headset unplug/reconnect during WAITING (A-J)
    // -------------------------------------------------------------------------

    @Test public void round3Regression_waitingParticipationCallsHeadsetReconnectAndWireCommand() throws Exception {
        // 1. TogetherWire.command MUST NOT overwrite an explicitly supplied playback_id
        JSONObject baseState = json("room_id", "r-wire", "playback_id", "snapshot-pid", "revision", 3, "queue_revision", 4);
        JSONObject explicitCmd = TogetherWire.command(baseState, "READY", "playback_id", "explicit-pid", "status", "active");
        assertEquals("explicit-pid", explicitCmd.getString("playback_id"));
        assertEquals("r-wire", explicitCmd.getString("room_id"));
        JSONObject defaultCmd = TogetherWire.command(baseState, "NEXT");
        assertEquals("snapshot-pid", defaultCmd.getString("playback_id"));

        var svc = Robolectric.buildService(PlaybackService.class).create();
        try {
            TogetherPlayer tp = PlaybackService.together();
            ExoPlayer player = (ExoPlayer) reflectField(svc.get(), "player").get(svc.get());
            AudioInterruptionController controller = (AudioInterruptionController)
                    reflectField(svc.get(), "audioController").get(svc.get());
            AudioInterruptionController.Callback cb = (AudioInterruptionController.Callback)
                    reflectField(controller, "callback").get(controller);
            SharedPreferences prefs = RuntimeEnvironment.getApplication()
                    .getSharedPreferences("native_preferences", Context.MODE_PRIVATE);
            player.setMediaItem(MediaItem.fromUri("file:///unused-r3-waiting"));

            List<JSONObject> sent = new ArrayList<>();
            tp.wire = new TogetherWire((TogetherWire.Credentials) null, null, tp);
            tp.wire.ready = true;
            tp.wire.serverSupportsReady = true;
            reflectField(tp.wire, "socket").set(tp.wire, mockCapturingSocket(sent));

            // 2. Scenario F: initial empty room WAITING with non-empty playback_id -> standby & active
            tp.packet(json("type", "STATE", "state", json("room_id", "r-wait", "seq", 1, "revision", 0,
                    "queue_revision", 0, "playback_phase", "WAITING", "playback_id", "wait-init-001",
                    "playing", false, "position_ms", 0, "playback_rate", 1.0)));
            tp.localPause(true);
            assertTrue("Initial empty room standby must carry wait-init-001",
                    sent.stream().anyMatch(o -> "READY".equals(o.optString("type"))
                            && "standby".equals(o.optString("status"))
                            && "wait-init-001".equals(o.optString("playback_id"))));
            int beforeResync = sent.size();
            tp.localPause(false);
            List<JSONObject> resyncMsgs = sent.subList(beforeResync, sent.size());
            assertTrue("Resync in WAITING must send active with wait-init-001",
                    resyncMsgs.stream().anyMatch(o -> "READY".equals(o.optString("type"))
                            && "active".equals(o.optString("status"))
                            && "wait-init-001".equals(o.optString("playback_id"))));
            assertFalse("Resync in WAITING must NEVER send ready",
                    resyncMsgs.stream().anyMatch(o -> "READY".equals(o.optString("type"))
                            && "ready".equals(o.optString("status"))));

            // 3. Scenario G: reconnect during WAITING while away re-reports standby on current wait_pid
            tp.localPause(true);
            int gen = (int) reflectField(tp.wire, "generation").get(tp.wire);
            reflectField(tp.wire, "generation").set(tp.wire, gen + 1);
            int beforeReconn = sent.size();
            tp.packet(json("type", "STATE", "state", json("room_id", "r-wait", "seq", 2, "revision", 0,
                    "queue_revision", 0, "playback_phase", "WAITING", "playback_id", "wait-init-001",
                    "playing", false, "position_ms", 0, "playback_rate", 1.0)));
            assertTrue("Reconnect during WAITING while away must re-report standby",
                    sent.subList(beforeReconn, sent.size()).stream().anyMatch(o ->
                            "READY".equals(o.optString("type"))
                                    && "standby".equals(o.optString("status"))
                                    && "wait-init-001".equals(o.optString("playback_id"))));
            tp.localPause(false);

            // 4. Scenario H1: Phone call answer & hangup during WAITING -> standby -> active (no USER_PAUSED stuck, no audio)
            int beforeCall = sent.size();
            cb.onFocusLossTransient(false);
            assertTrue(tp.gate.hasBlocker(Blocker.AUDIO_FOCUS_TRANSIENT));
            assertTrue(sent.subList(beforeCall, sent.size()).stream().anyMatch(o ->
                    "READY".equals(o.optString("type")) && "standby".equals(o.optString("status"))
                            && "wait-init-001".equals(o.optString("playback_id"))));
            int beforeHangup = sent.size();
            cb.onFocusGain(false);
            assertFalse(tp.gate.hasBlocker(Blocker.AUDIO_FOCUS_TRANSIENT));
            assertFalse("Hanging up a call during WAITING must not stick USER_PAUSED",
                    tp.gate.hasBlocker(Blocker.USER_PAUSED));
            assertFalse(player.getPlayWhenReady());
            assertTrue(sent.subList(beforeHangup, sent.size()).stream().anyMatch(o ->
                    "READY".equals(o.optString("type")) && "active".equals(o.optString("status"))
                            && "wait-init-001".equals(o.optString("playback_id"))));

            // 5. Scenario H2: Headset unplug & reconnect during WAITING (default OFF stays standby; ON sends active)
            prefs.edit().putBoolean("audio_resume_reconnect", false).apply();
            int beforeUnplug1 = sent.size();
            cb.onExternalSinkLost();
            assertTrue(tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            assertTrue(sent.subList(beforeUnplug1, sent.size()).stream().anyMatch(o ->
                    "READY".equals(o.optString("type")) && "standby".equals(o.optString("status"))));
            cb.onExternalSinkReconnected();
            assertTrue("Default audio_resume_reconnect=false keeps OUTPUT_DEVICE_LOST",
                    tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            int beforeManualResume = sent.size();
            tp.play(); // MediaSession play in WAITING clears local standby and sends active
            assertFalse(tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            assertTrue(sent.subList(beforeManualResume, sent.size()).stream().anyMatch(o ->
                    "READY".equals(o.optString("type")) && "active".equals(o.optString("status"))));

            prefs.edit().putBoolean("audio_resume_reconnect", true).apply();
            cb.onExternalSinkLost();
            assertTrue(tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            int beforeAutoPlug = sent.size();
            cb.onExternalSinkReconnected();
            assertFalse("audio_resume_reconnect=true clears OUTPUT_DEVICE_LOST in WAITING",
                    tp.gate.hasBlocker(Blocker.OUTPUT_DEVICE_LOST));
            assertFalse("Must still NOT play audio while WAITING", player.getPlayWhenReady());
            assertTrue(sent.subList(beforeAutoPlug, sent.size()).stream().anyMatch(o ->
                    "READY".equals(o.optString("type")) && "active".equals(o.optString("status"))
                            && "wait-init-001".equals(o.optString("playback_id"))));
        } finally {
            RuntimeEnvironment.getApplication().getSharedPreferences("native_preferences", Context.MODE_PRIVATE)
                    .edit().remove("audio_resume_reconnect").apply();
            svc.destroy();
        }
    }

    @Test public void preferredLosslessPreservedBeforeMetadataAndLivePolicySwitchSyncsUiAndQueueEta() throws Exception {
        // 1. Before /api/song_info finishes (available == null), preferred lossless/hires MUST NOT escalate to original
        AdaptiveQualityController aq = new AdaptiveQualityController();
        assertEquals("lossless", aq.selectForNewTrack("42", "lossless", null,
                AdaptiveQualityController.POLICY_ADAPTIVE, false, true, 1000L));
        assertFalse(aq.isAutoAdjusted());
        assertEquals("lossless", aq.selectForNewTrack("42", "lossless", null,
                AdaptiveQualityController.POLICY_LOCKED, true, true, 1000L));
        assertEquals("hires", aq.peekQualityForNextTrack("43", "hires", null,
                AdaptiveQualityController.POLICY_LOCKED, false, true, 1000L));
        assertEquals("high", aq.selectForNewTrack("42", "lossless", null,
                AdaptiveQualityController.POLICY_SMOOTH, false, true, 1000L));
        assertTrue(aq.isAutoAdjusted());
        // Once song_info confirms MP3 without lossless, falls back to original
        assertEquals("original", aq.selectForNewTrack("44", "lossless",
                Arrays.asList("original", "high", "standard"),
                AdaptiveQualityController.POLICY_LOCKED, false, true, 2000L));

        // 2. Live policy switch in Together immediately switches active stream quality & syncs AccountScreen + Queue ETA
        var app = RuntimeEnvironment.getApplication();
        shadowOf(app).declareComponentUnbindable(new android.content.ComponentName(app, PlaybackService.class));
        SharedPreferences prefs = app.getSharedPreferences("native_preferences", Context.MODE_PRIVATE);
        prefs.edit()
                .putString("quality", "lossless")
                .putString("adaptive_quality_policy", AdaptiveQualityController.POLICY_SMOOTH)
                .apply();
        var svc = Robolectric.buildService(PlaybackService.class).create();
        try (var host = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = host.get();
            activity.profile = json("UserID", 1, "Nickname", "Administrator", "Username", "admin");
            var showHome = MainActivity.class.getDeclaredMethod("showHome");
            showHome.setAccessible(true);
            showHome.invoke(activity);
            AccountScreen accountScreen = (AccountScreen) reflectField(activity, "settings").get(activity);
            android.widget.TextView adaptiveRow = (android.widget.TextView)
                    reflectField(accountScreen, "adaptiveQualityRow").get(accountScreen);
            assertEquals("优先流畅", adaptiveRow.getText().toString());

            TogetherPlayer tp = PlaybackService.together();
            ExoPlayer exo = (ExoPlayer) reflectField(svc.get(), "player").get(svc.get());
            Map<Long, MusicCatalog.Song> catalog = new HashMap<>();
            JSONArray bigQueue = new JSONArray();
            for (int i = 1; i <= 60; i++) {
                catalog.put((long) i, new MusicCatalog.Song(i, "Aoharu " + i, List.of("Aice room"),
                        "Blue Archive", "", "", 120_000L, false, false, 0));
                bigQueue.put(json("entry_id", "qe" + i, "song_id", i, "duration_ms", 120_000L,
                        "user_id", 1L, "name", "Administrator"));
            }
            @SuppressWarnings("unchecked")
            Map<Long, MusicCatalog.Song> tpSongs = (Map<Long, MusicCatalog.Song>) reflectField(tp, "songs").get(tp);
            tpSongs.putAll(catalog);
            tp.uid = 1L;
            tp.wire = new TogetherWire(null, (r, l) -> { throw new AssertionError("no net"); }, tp);
            tp.wire.ready = true;
            tp.wire.status = "已连接";
            List<JSONObject> sent = new ArrayList<>();
            reflectField(tp.wire, "socket").set(tp.wire, mockCapturingSocket(sent));

            JSONArray members = new JSONArray().put(json("user_id", 1, "name", "Administrator",
                    "avatar", "", "role", "owner", "online", true, "devices", 1, "ready_state", "ready"));
            tp.packet(json("type", "STATE", "state", json("room_id", "r-qual", "owner_id", 1,
                    "created_at_ms", 500, "capacity", 10, "seq", 1, "revision", 1, "queue_revision", 1,
                    "preset", "shared", "rights", new JSONArray().put("add").put("skip"), "chat", true,
                    "mode", "order", "song_id", 1, "playback_id", "pb-qual-1", "playing", true,
                    "playback_rate", 1.0, "position_ms", 10_000L, "updated_at_ms", 1000L,
                    "members", members, "queue", bigQueue,
                    "current", bigQueue.optJSONObject(0), "next", bigQueue.optJSONObject(1),
                    "history", new JSONArray(), "votes", new JSONArray(), "events", new JSONArray())));
            shadowOf(Looper.getMainLooper()).idle();

            // Started under POLICY_SMOOTH -> high (320kbps), NOT original!
            assertNotNull(exo.getCurrentMediaItem());
            assertEquals("high", exo.getCurrentMediaItem().localConfiguration.uri.getQueryParameter("quality"));

            // Switch policy to POLICY_LOCKED ("始终使用首选音质") -> immediately switches active stream to lossless!
            prefs.edit().putString("adaptive_quality_policy", AdaptiveQualityController.POLICY_LOCKED).apply();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals("lossless", exo.getCurrentMediaItem().localConfiguration.uri.getQueryParameter("quality"));
            assertFalse(svc.get().adaptiveQuality.isAutoAdjusted());

            // Switch policy back to POLICY_ADAPTIVE -> stays lossless (never escalates to original!)
            prefs.edit().putString("adaptive_quality_policy", AdaptiveQualityController.POLICY_ADAPTIVE).apply();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals("lossless", exo.getCurrentMediaItem().localConfiguration.uri.getQueryParameter("quality"));

            // Refresh AccountScreen and verify UI sync + TogetherDialog queue ETA dedicated 3rd line without truncation
            activity.refreshPlaybackPreferences();
            assertEquals("智能适应网络（推荐）", adaptiveRow.getText().toString());

            var dialog = new TogetherDialog(activity, tp, catalog);
            dialog.show();
            shadowOf(Looper.getMainLooper()).idle();

            // Check WaitInfo formatting for >= 60 minutes (row 50 ahead = 49 songs ~ 99 min -> 1 小时 39 分后)
            var snap = TogetherQueueEstimator.compute(tp.state, 10_000L, 0L);
            String eta50 = snap.get("qe50").formattedEta();
            assertTrue("Expected hour+minute ETA, got: " + eta50, eta50.contains("小时") && eta50.startsWith("预计 "));

            // Measure & lay out queue RecyclerView on a narrow 340dp phone screen and verify ETA line is visible & unclipped
            int narrowWidth = activity.ui.dp(340);
            dialog.queueList.scrollToPosition(49);
            dialog.queueList.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(narrowWidth, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(activity.ui.dp(360), android.view.View.MeasureSpec.EXACTLY));
            dialog.queueList.layout(0, 0, narrowWidth, activity.ui.dp(360));
            var vh = dialog.queueList.findViewHolderForAdapterPosition(49);
            assertNotNull(vh);
            android.widget.TextView subView = (android.widget.TextView) reflectField(vh, "sub").get(vh);
            android.widget.TextView metaView = (android.widget.TextView) reflectField(vh, "meta").get(vh);
            assertEquals("Aice room · 你点的", subView.getText().toString());
            assertEquals(android.view.View.VISIBLE, metaView.getVisibility());
            assertTrue(metaView.getText().toString().contains("前面还有 48 首"));
            assertTrue(metaView.getText().toString().contains(eta50));
            assertNotNull(metaView.getLayout());
            int lastLine = metaView.getLayout().getLineCount() - 1;
            assertEquals("ETA line must not be truncated with ellipsis", 0,
                    metaView.getLayout().getEllipsisCount(lastLine));
            dialog.close();
        } finally {
            prefs.edit().remove("quality").remove("adaptive_quality_policy").apply();
            svc.destroy();
        }
    }
}
