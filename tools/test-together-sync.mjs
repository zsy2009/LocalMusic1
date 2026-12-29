import assert from 'node:assert/strict';
import {
    SyncClock, SyncController, NetworkHealth,
    correction, target, queueWaitInfo, findDuplicateSong,
} from '../frontend/together-sync.js';

// 1. SyncClock median filter + steady-state outlier dampening
const clock = new SyncClock();
for (const [a, b, c] of [[0, 10020, 40], [100, 10119, 140], [200, 10220, 240], [300, 11900, 2850]]) {
    clock.sample(a, b, c);
}
assert.equal(clock.offset, 10000);
assert.equal(clock.rtt, 40);
// Sudden jitter spike should be dampened (not jump by > 120ms)
clock.sample(400, 11000, 1200);
assert.ok(Math.abs(clock.offset - 10000) <= 120);

const room = {current: {duration_ms: 20000000}, playing: true, position_ms: 500, updated_at_ms: 10000, playback_rate: 1};
const scheduled = {...room, playing: false, position_ms: 0, start_at_ms: 11500, updated_at_ms: 11500};
assert.equal(target(scheduled, 11000), 0);
assert.equal(target(scheduled, 11500), 0);
assert.equal(target(scheduled, 11650), 150);

// 2. 2-hour virtual timeline with 600 ppm drift across multiple playback rates
for (const rate of [0.75, 1, 1.25, 1.5, 2]) {
    const r = {...room, playback_rate: rate};
    const ctrl = new SyncController();
    let actual = 0, peak = 0, seeks = 0;
    for (let elapsed = 0; elapsed <= 7200000; elapsed += 500) {
        const desired = target(r, elapsed + 10000);
        const step = ctrl.evaluate({
            nowMs: elapsed, targetPosMs: desired, actualPosMs: actual,
            bufferedAheadMs: 6000, playing: true, dynamic: true, explicitForce: elapsed === 0,
        });
        if (step.seek) { actual = desired; seeks++; }
        peak = Math.max(peak, Math.abs(actual - desired));
        actual += 500 * rate * step.factor * 1.0006;
    }
    assert.ok(peak < 130, `rate=${rate} peak=${peak}`);
    assert.equal(seeks, 1, `rate=${rate} seeks=${seeks}`);
}
assert.equal(target({...room, playing: false}, 7654321), 500);

// 3. Stateless correction bands aligned with P0-02
assert.equal(correction(80, true, true, false).seek, undefined);
assert.equal(correction(80, true, true, false).factor, 1);
assert.ok(correction(200, true, true, false).factor > 1.01 && correction(200, true, true, false).factor < 1.03);
assert.ok(correction(500, true, true, false).factor > 1.04 && correction(500, true, true, false).factor < 1.05);
assert.equal(correction(1200, true, true, false).seek, undefined); // 800-1500ms gentle rate catch-up in stateless helper
assert.equal(correction(1600, true, true, false).seek, true); // > 1500ms seeks
assert.equal(correction(360, true, false, false).seek, true); // non-dynamic >= 350ms seeks

// 4. SyncController P0-02 weak-network recovery scenarios
{
    // 4a. 1-second buffer stall recovery: guard window prevents immediate hard seek, catches up smoothly
    const ctrl = new SyncController();
    ctrl.onBufferingEnded(10000, 1);
    assert.equal(ctrl.isRecovering(10400), true);
    const duringGuard = ctrl.evaluate({
        nowMs: 10400, targetPosMs: 21000, actualPosMs: 20000,
        bufferedAheadMs: 2000, playing: true, dynamic: true, recentRebuffers30s: 1,
    });
    assert.equal(duringGuard.seek, false);
    assert.ok(duringGuard.factor > 1);
    assert.equal(ctrl.autoSeekCount, 0);

    // 4b. 3-second buffer stall recovery with healthy buffer after guard -> single seek, then cooldown blocks repeat
    const ctrl3 = new SyncController();
    ctrl3.onBufferingEnded(20000, 1);
    const afterGuard = ctrl3.evaluate({
        nowMs: 21500, targetPosMs: 33000, actualPosMs: 30000,
        bufferedAheadMs: 4000, playing: true, dynamic: true, recentRebuffers30s: 1,
    });
    assert.equal(afterGuard.seek, true);
    const immediatelyAfter = ctrl3.evaluate({
        nowMs: 22000, targetPosMs: 35000, actualPosMs: 33000,
        bufferedAheadMs: 4000, playing: true, dynamic: true, recentRebuffers30s: 1,
    });
    assert.equal(immediatelyAfter.seek, false); // cooldown prevents seek loop
    assert.equal(ctrl3.autoSeekCount, 1);

    // 4c. 3 consecutive short buffers with low buffer -> 0 seek loops!
    const ctrlBurst = new SyncController();
    let t = 5000;
    for (let i = 1; i <= 3; i++) {
        assert.equal(ctrlBurst.evaluate({
            nowMs: t, targetPosMs: 15000 + i * 1000, actualPosMs: 14000,
            bufferedAheadMs: 500, playing: true, buffering: true, dynamic: true, recentRebuffers30s: i,
        }).seek, false);
        t += 600;
        ctrlBurst.onBufferingEnded(t, i);
        t += 500;
        const res = ctrlBurst.evaluate({
            nowMs: t, targetPosMs: 15000 + i * 1000, actualPosMs: 13800,
            bufferedAheadMs: 1000, playing: true, buffering: false, dynamic: true, recentRebuffers30s: i,
        });
        assert.equal(res.seek, false);
    }
    assert.equal(ctrlBurst.autoSeekCount, 0);

    // 4d. 800-1500ms band: low buffer uses rate catch-up; high buffer + non-shrinking error allows single seek
    const ctrlBand = new SyncController();
    const lowBuf = ctrlBand.evaluate({
        nowMs: 5000, targetPosMs: 21200, actualPosMs: 20000,
        bufferedAheadMs: 1200, playing: true, dynamic: true,
    });
    assert.equal(lowBuf.seek, false);
    assert.ok(lowBuf.factor > 1.05);
    const highBuf = ctrlBand.evaluate({
        nowMs: 6000, targetPosMs: 21300, actualPosMs: 20000,
        bufferedAheadMs: 5000, playing: true, dynamic: true,
    });
    assert.equal(highBuf.seek, true);

    // 4e. Hysteresis around 100ms deadband (enter at >=100, exit at <65)
    const ctrlHyst = new SyncController();
    assert.equal(ctrlHyst.evaluate({nowMs: 1000, targetPosMs: 10090, actualPosMs: 10000, playing: true}).factor, 1);
    assert.ok(ctrlHyst.evaluate({nowMs: 1500, targetPosMs: 10120, actualPosMs: 10000, playing: true}).factor > 1);
    assert.ok(ctrlHyst.evaluate({nowMs: 2000, targetPosMs: 10080, actualPosMs: 10000, playing: true}).factor > 1);
    assert.equal(ctrlHyst.evaluate({nowMs: 2500, targetPosMs: 10050, actualPosMs: 10000, playing: true}).factor, 1);

    // 4f. Explicit user seek bypasses cooldown
    const explicit = ctrlBand.evaluate({
        nowMs: 6100, targetPosMs: 50000, actualPosMs: 21300, playing: true, explicitForce: true,
    });
    assert.equal(explicit.seek, true);
}

// 5. NetworkHealth hysteresis (P1-07)
{
    const nh = new NetworkHealth();
    nh.record(40); nh.record(45);
    assert.equal(nh.evaluate({connected: true}).level, 'connected');
    // Single spike does not flip immediately
    nh.record(420);
    assert.equal(nh.evaluate({connected: true}).level, 'fluctuating'); // spread 380 >= 260
    nh.record(50);
    // Requires 2 stable samples to exit fluctuating
    assert.equal(nh.evaluate({connected: true}).level, 'fluctuating');
    nh.record(55);
    assert.equal(nh.evaluate({connected: true}).level, 'connected');
    // Silent reconnect stays "已连接"
    assert.equal(nh.evaluate({connected: false, pending: true, silentReconnect: true}).label, '已连接');
    assert.equal(nh.evaluate({connected: false, pending: true, silentReconnect: false}).label, '正在重连');
    assert.equal(nh.evaluate({connected: true, prepare: {ready_count: 3, participant_count: 4}}).label, '已就绪 3/4');
}

// 6. queueWaitInfo (P1-06) & findDuplicateSong (P1-05)
{
    const st = {
        preset: 'host', mode: 'order', playing: true, playback_rate: 1,
        current: {entry_id: 'e1', song_id: 10, duration_ms: 180000, user_id: 1, name: 'Alice'},
        queue: [
            {entry_id: 'e1', song_id: 10, duration_ms: 180000, user_id: 1, name: 'Alice'},
            {entry_id: 'e2', song_id: 20, duration_ms: 120000, user_id: 2, name: 'Bob'},
            {entry_id: 'e3', song_id: 20, duration_ms: 120000, user_id: 3, name: 'Carol'},
            {entry_id: 'e4', song_id: 30, duration_ms: 240000, user_id: 1, name: 'Alice'},
        ],
        history: [{entry_id: 'h1', song_id: 99, duration_ms: 180000, user_id: 1, name: 'Alice'}],
    };
    const wait = queueWaitInfo(st, 60000, 0);
    assert.equal(wait.byEntryId.get('e2').positionLabel, '下一首');
    assert.equal(wait.byEntryId.get('e2').aheadCount, 0);
    assert.equal(wait.byEntryId.get('e2').reliable, true);
    assert.equal(wait.byEntryId.get('e3').positionLabel, '前面还有 1 首');
    assert.equal(wait.byEntryId.get('e4').positionLabel, '前面还有 2 首');

    // Paused hides ETA
    const pausedWait = queueWaitInfo({...st, playing: false}, 60000, 0);
    assert.equal(pausedWait.byEntryId.get('e2').reliable, false);
    assert.equal(pausedWait.byEntryId.get('e2').etaLabel, '');

    // Radio shuffle hides ETA
    const shuffleWait = queueWaitInfo({...st, preset: 'radio', mode: 'shuffle'}, 60000, 0);
    assert.equal(shuffleWait.byEntryId.get('e2').reliable, false);

    // Duplicate lookup excludes history and distinguishes current vs pending
    assert.equal(findDuplicateSong(st, 99), null);
    const curDup = findDuplicateSong(st, 10);
    assert.equal(curDup.isCurrent, true);
    const pendDup = findDuplicateSong(st, 20);
    assert.equal(pendDup.isCurrent, false);
    assert.equal(pendDup.aheadCount, 0);
    assert.equal(pendDup.totalPendingMatches, 2);
}

// 7. RoomPlayer QA regression tests (MediaSession isolation, wifi_only, Range abort, adaptive quality wiring)
{
    const {RoomPlayer, effectiveBitrateBps, stepDownQuality} = await import('../frontend/together-player.js');
    let plays = 0;
    const handlers = {};
    const connListeners = [];
    const mockConn = {
        type: undefined,
        saveData: false,
        addEventListener(k, fn) { if (k === 'change') connListeners.push(fn); },
        removeEventListener(k, fn) { const i = connListeners.indexOf(fn); if (i >= 0) connListeners.splice(i, 1); },
    };
    Object.defineProperty(globalThis, 'localStorage', {value: {getItem: () => null}, configurable: true});
    Object.defineProperty(globalThis, 'navigator', {
        value: {
            mediaSession: {setActionHandler(k, fn) { handlers[k] = fn; }},
            connection: mockConn,
        },
        configurable: true,
    });
    globalThis.audioPlayer = {
        addEventListener() {},
        pause() { this.paused = true; },
        paused: true,
        currentTime: 55,
        duration: 60,
        readyState: 4,
        buffered: {length: 1, start: () => 0, end: () => 60},
        play() { plays++; this.paused = false; return Promise.resolve(); },
    };
    const sentActs = [];
    let clockNow = 1000;
    const rp = new RoomPlayer({now: () => clockNow}, () => {}, {
        can: () => true,
        act: (t, f) => sentActs.push({t, f}),
    });
    rp.installRoomMediaSession();

    // 7a. MediaSession play while room is paused -> 0 play() calls
    rp.state = {current: {duration_ms: 60000}, song_id: 1, playing: false, start_at_ms: null, playback_id: 'a', playback_rate: 1};
    handlers.play();
    assert.equal(plays, 0, 'System play while room paused must NOT call audio.play()');

    // 7b. MediaSession play 3000ms before scheduled start -> 0 play() calls
    rp.state.start_at_ms = 4000;
    handlers.play();
    assert.equal(plays, 0, 'System play before start_at_ms must NOT call audio.play()');

    // 7c. Room control mode sends RESUME when paused, still 0 premature play() calls until STATE confirms
    rp.mediaControl = 'room';
    rp.state.start_at_ms = null;
    handlers.play();
    assert.equal(sentActs.length, 1);
    assert.equal(sentActs[0].t, 'RESUME');
    assert.equal(plays, 0);

    // 7d. Strict wifi_only: unknown / undefined / cellular / saveData all return false; wifi/ethernet returns true
    rp.preloadMode = 'wifi_only';
    mockConn.type = undefined;
    assert.equal(rp.canPreloadAudio(), false);
    mockConn.type = 'unknown';
    assert.equal(rp.canPreloadAudio(), false);
    mockConn.type = 'cellular';
    assert.equal(rp.canPreloadAudio(), false);
    mockConn.type = 'wifi';
    assert.equal(rp.canPreloadAudio(), true);
    mockConn.saveData = true;
    assert.equal(rp.canPreloadAudio(), false);
    mockConn.saveData = false;

    // 7e. HTTP 200 ignoring Range MUST abort without reading 8 MiB body
    rp.preloadMode = 'smart';
    rp.prepareNext({song_id: 1, next: {song_id: 2}});
    rp.nextPreload.response = {ok: true};
    globalThis.API_BASE = 'http://127.0.0.1';
    globalThis.getToken = () => '';
    let readBytes = 0;
    let aborted = false;
    globalThis.fetch = async (_, opts) => {
        opts.signal.addEventListener('abort', () => { aborted = true; });
        return {
            ok: true,
            status: 200,
            arrayBuffer: async () => { readBytes = 8 * 1024 * 1024; return new ArrayBuffer(readBytes); },
        };
    };
    rp.maybeTriggerStagedPreload();
    await new Promise(r => setImmediate(r));
    assert.equal(readBytes, 0);
    assert.equal(aborted, true);
    assert.equal(rp.nextPreload.audioWarmed, false);

    // 7f. Valid HTTP 206 within cap succeeds; Wi-Fi -> cellular change aborts active preload
    let read206 = 0;
    globalThis.fetch = async () => ({
        ok: true,
        status: 206,
        headers: {get: k => k.toLowerCase() === 'content-length' ? '4096' : null},
        arrayBuffer: async () => { read206 = 4096; return new ArrayBuffer(4096); },
    });
    rp.maybeTriggerStagedPreload();
    await new Promise(r => setImmediate(r));
    assert.equal(read206, 4096);
    assert.equal(rp.nextPreload.audioWarmed, true);

    // 7g. Bitrate downgrade order: original NEVER downgrades to hires; strict bitrate reduction
    const fullAvail = ['original', 'hires', 'lossless', 'high', 'standard'];
    const lowerFromOrig = stepDownQuality('original', fullAvail, null);
    assert.equal(lowerFromOrig, 'high');
    assert.ok(effectiveBitrateBps(lowerFromOrig) < effectiveBitrateBps('original'));
    // Hi-Res original (3.2 Mbps) steps down to lossless (1.0 Mbps < 3.2 Mbps)
    const lowerFromHiResOrig = stepDownQuality('original', fullAvail, {is_lossless: true, sample_rate: 96000, bits_per_sample: 24, bit_rate: 3200000});
    assert.equal(lowerFromHiResOrig, 'lossless');
    // 128k MP3 original with only ['original'] returns null
    assert.equal(stepDownQuality('original', ['original'], {bit_rate: 128000}), null);

    // 7h. Next-track preload peekNextQuality does NOT mutate current song's manualQualitySongId or adaptive state
    rp.manualQualitySongId = 1;
    rp.activeEffectiveQuality = 'original';
    rp.autoAdjustedQuality = false;
    rp.qualityPolicy = 'smooth';
    const peeked = rp.peekNextQuality(['original', 'high', 'standard'], null, 'original');
    assert.equal(peeked.quality, 'high');
    assert.equal(rp.manualQualitySongId, 1);
    assert.equal(rp.activeEffectiveQuality, 'original');
    assert.equal(rp.autoAdjustedQuality, false);

    // 7i. RoomPlayer.apply() passes adaptive quality callback to playSong so actual playback uses chosen quality
    let receivedQuality = null;
    globalThis.songMap = {2: {SongID: 2, Title: 'Track 2'}};
    globalThis.playSong = async (song, opts) => {
        receivedQuality = typeof opts.quality === 'function'
            ? opts.quality(['original', 'high', 'standard'], null, 'original')
            : opts.quality;
    };
    globalThis.document = {getElementById: () => ({classList: {add() {}, remove() {}}, addEventListener() {}, removeEventListener() {}})};
    globalThis.currentPlayingSong = null; globalThis.currentPlayingPlaylist = []; globalThis.currentPlayingIndex = 0; globalThis.currentPlayingContext = null;
    globalThis.playStatsTimer = null; globalThis.playbackRequest = 0; globalThis.activeAudioSource = null;
    rp.apply({song_id: 2, current: {song_id: 2, duration_ms: 60000}, playing: true, position_ms: 0, updated_at_ms: 1000, playback_rate: 1, playback_id: 'b', revision: 2});
    await new Promise(r => setImmediate(r));
    assert.equal(receivedQuality, 'high', 'Web playSong must receive adaptive quality (high under smooth policy)');

    // 7j. Round 2 QA: standby during prepare -> live playback resume emits 'active';
    // resuming during prepare while unbuffered emits 'active' (NOT 'ready') until buffered; 0-byte 206 not warmed
    const readyMsgs = [];
    const handlers2 = {};
    Object.defineProperty(globalThis, 'navigator', {
        value: {mediaSession: {setActionHandler(k, fn) { handlers2[k] = fn; }}, connection: mockConn},
        configurable: true,
    });
    globalThis.audioPlayer = {
        addEventListener() {},
        pause() { this.paused = true; },
        play() { this.paused = false; return Promise.resolve(); },
        paused: true, currentTime: 0, duration: 60, playbackRate: 1, readyState: 4,
        buffered: {length: 1, start: () => 0, end: () => 60},
    };
    const rp2 = new RoomPlayer({now: () => 5000}, () => {}, {
        onReady: (playback_id, status) => readyMsgs.push({playback_id, status}),
    });
    rp2.installRoomMediaSession();
    // Pause during prepare -> sends standby
    rp2.state = {playback_id: 'pid-live', song_id: 1, current: {duration_ms: 60000}, playing: false,
        start_at_ms: 6000, updated_at_ms: 6000, playback_rate: 1, prepare: {playback_id: 'pid-live'}};
    handlers2.pause();
    assert.deepEqual(readyMsgs[0], {playback_id: 'pid-live', status: 'standby'});
    // Track goes live (prepare=null) -> resume via MediaSession play -> sends 'active' & resumes audio
    rp2.state = {playback_id: 'pid-live', song_id: 1, current: {duration_ms: 60000}, playing: true,
        start_at_ms: null, updated_at_ms: 4000, playback_rate: 1, prepare: null};
    handlers2.play();
    assert.deepEqual(readyMsgs[1], {playback_id: 'pid-live', status: 'active'});
    assert.equal(globalThis.audioPlayer.paused, false);
    assert.equal(rp2.isStandby(), false);

    // Resuming from away during prepare while audio is NOT buffered yet (readyState=1) MUST send 'active', NOT 'ready'
    readyMsgs.length = 0;
    globalThis.audioPlayer.readyState = 1;
    rp2.state = {playback_id: 'pid-next', song_id: 2, current: {duration_ms: 60000}, playing: false,
        start_at_ms: 9000, updated_at_ms: 9000, playback_rate: 1, prepare: {playback_id: 'pid-next'}};
    rp2.setAway(true);
    assert.deepEqual(readyMsgs[0], {playback_id: 'pid-next', status: 'standby'});
    rp2.setAway(false);
    assert.deepEqual(readyMsgs[1], {playback_id: 'pid-next', status: 'active'});
    // Once buffered (readyState=4), maybeReportReady upgrades to 'ready'
    globalThis.audioPlayer.readyState = 4;
    rp2.maybeReportReady();
    assert.deepEqual(readyMsgs[2], {playback_id: 'pid-next', status: 'ready'});

    // 0-byte 206 preload MUST NOT be marked audioWarmed
    rp2.preloadMode = 'smart';
    rp2.prepareNext({song_id: 2, next: {song_id: 3}});
    rp2.nextPreload.response = {ok: true};
    globalThis.audioPlayer.currentTime = 55;
    globalThis.fetch = async () => ({
        ok: true, status: 206,
        headers: {get: k => k.toLowerCase() === 'content-length' ? '0' : null},
        arrayBuffer: async () => new ArrayBuffer(0),
    });
    rp2.maybeTriggerStagedPreload();
    await new Promise(r => setImmediate(r));
    assert.equal(rp2.nextPreload.audioWarmed, false);

    // 7k. Round 3 QA regressions: WAITING participation (standby/active), reconnect in WAITING, no ready in WAITING
    readyMsgs.length = 0;
    globalThis.playbackRequest = 0;
    globalThis.activeAudioSource = null;
    globalThis.resetPlayerUI = () => {};
    globalThis.resetLyricsView = () => {};
    globalThis.audioPlayer.removeAttribute = () => {};
    globalThis.audioPlayer.load = () => {};
    const rp3 = new RoomPlayer({now: () => 10000}, () => {}, {
        onReady: (playback_id, status) => readyMsgs.push({playback_id, status}),
    });
    // Playing track 1 -> away -> enters WAITING -> resync sends active with wait_pid
    rp3.state = {playback_id: 't1', song_id: 1, current: {duration_ms: 60000}, playing: true,
        start_at_ms: null, updated_at_ms: 9000, playback_rate: 1, prepare: null, playback_phase: 'PLAYING'};
    rp3.setAway(true);
    assert.deepEqual(readyMsgs.splice(0), [{playback_id: 't1', status: 'standby'}]);
    rp3.apply({playback_id: 'wait-1', song_id: null, current: null, playing: false,
        start_at_ms: null, updated_at_ms: 10000, playback_rate: 1, prepare: null, playback_phase: 'WAITING'});
    assert.deepEqual(readyMsgs.splice(0), [{playback_id: 'wait-1', status: 'standby'}]);
    // Reconnect while still away in WAITING MUST re-report standby on same wait-1
    rp3.onReconnected();
    rp3.apply({playback_id: 'wait-1', song_id: null, current: null, playing: false,
        start_at_ms: null, updated_at_ms: 10000, playback_rate: 1, prepare: null, playback_phase: 'WAITING'});
    assert.deepEqual(readyMsgs.splice(0), [{playback_id: 'wait-1', status: 'standby'}]);
    // Resync during WAITING sends active with wait-1 and NEVER ready
    rp3.setAway(false);
    assert.deepEqual(readyMsgs.splice(0), [{playback_id: 'wait-1', status: 'active'}]);
    rp3.reportReady('ready');
    rp3.reportReady('failed');
    assert.deepEqual(readyMsgs, []);

    // 7l. Preferred lossless preserved before song_info loads, live setQualityPolicy switch, and >=60m ETA format
    globalThis.preferredAudioQuality = () => 'lossless';
    const rp4 = new RoomPlayer({now: () => 5000}, () => {});
    rp4.qualityPolicy = 'adaptive';
    assert.deepEqual(rp4.peekNextQuality(null, null), {quality: 'lossless', autoAdjusted: false});
    rp4.qualityPolicy = 'locked';
    assert.deepEqual(rp4.peekNextQuality(null, null), {quality: 'lossless', autoAdjusted: false});
    rp4.qualityPolicy = 'smooth';
    assert.deepEqual(rp4.peekNextQuality(null, null), {quality: 'high', autoAdjusted: true});

    const switchedSources = [];
    globalThis.availableAudioQualities = ['original', 'hires', 'lossless', 'high', 'standard'];
    globalThis.currentAudioInfo = {is_lossless: true, sample_rate: 192000, bits_per_sample: 24, bit_rate: 6000000};
    globalThis.activeAudioQuality = 'high';
    globalThis.setAudioSource = (id, q, opts) => {
        globalThis.activeAudioQuality = q;
        switchedSources.push({id, q, pos: opts.position});
    };
    rp4.state = {playback_id: 'p-live', song_id: 88, current: {song_id: 88, duration_ms: 180000},
        playing: true, start_at_ms: null, position_ms: 20000, updated_at_ms: 5000, playback_rate: 1};
    rp4.setQualityPolicy('locked');
    assert.equal(switchedSources.length, 1);
    assert.equal(switchedSources[0].q, 'lossless');
    rp4.setQualityPolicy('smooth');
    assert.equal(switchedSources.length, 2);
    assert.equal(switchedSources[1].q, 'high');
    rp4.setQualityPolicy('adaptive');
    assert.equal(switchedSources.length, 3);
    assert.equal(switchedSources[2].q, 'lossless');

    // Long queue >= 60 min formats hours + minutes cleanly
    const longQ = Array.from({length: 50}, (_, idx) => ({
        entry_id: 'lq' + idx, song_id: idx + 1, duration_ms: 120000, user_id: 1, name: 'Admin',
    }));
    const longWait = queueWaitInfo({preset: 'shared', mode: 'order', playing: true, playback_rate: 1,
        current: longQ[0], queue: longQ}, 0, 0);
    const eta49 = longWait.byEntryId.get('lq49').etaLabel;
    assert.ok(eta49.includes('小时') && eta49.startsWith('预计 '), `Expected hour+min ETA, got ${eta49}`);
}

console.log('PASS: SyncClock, SyncController (P0-02), NetworkHealth (P1-07), queueWaitInfo (P1-06), findDuplicateSong (P1-05), RoomPlayer R1+R2+R3+Quality/ETA regressions');
