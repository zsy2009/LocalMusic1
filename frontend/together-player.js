import {target, SyncController} from './together-sync.js?v=228';

const QUALITY_LADDER = ['original', 'hires', 'lossless', 'high', 'standard'];
const CONSERVATIVE_QUALITIES = ['original', 'high', 'standard'];

export function effectiveBitrateBps(q, audioInfo = null) {
    if (q === 'hires') return 2800000;
    if (q === 'lossless') return 1000000;
    if (q === 'high') return 320000;
    if (q === 'standard') return 120000;
    if (q === 'original') {
        if (audioInfo?.bit_rate > 0) return audioInfo.bit_rate;
        if (audioInfo?.is_lossless && audioInfo?.sample_rate >= 96000 && audioInfo?.bits_per_sample >= 24) {
            return 2800000;
        }
        return 1000000;
    }
    return 1000000;
}

export function stepDownQuality(current, available, audioInfo = null) {
    const pool = Array.isArray(available) && available.length ? available : CONSERVATIVE_QUALITIES;
    const curBps = effectiveBitrateBps(current, audioInfo);
    let best = null;
    let bestBps = -1;
    for (const candidate of QUALITY_LADDER) {
        if (candidate === current || candidate === 'hires' || !pool.includes(candidate)) continue;
        const candBps = effectiveBitrateBps(candidate, audioInfo);
        if (candBps < curBps && candBps > bestBps) {
            bestBps = candBps;
            best = candidate;
        }
    }
    return best;
}

export function stepUpQuality(current, preferred, available, audioInfo = null) {
    if (current === preferred) return preferred;
    const pool = Array.isArray(available) && available.length ? available : CONSERVATIVE_QUALITIES;
    const curBps = effectiveBitrateBps(current, audioInfo);
    const prefBps = effectiveBitrateBps(preferred, audioInfo);
    if (curBps >= prefBps) return pool.includes(preferred) ? preferred : current;
    let best = null;
    let bestBps = Infinity;
    for (const candidate of QUALITY_LADDER) {
        if (candidate === current || !pool.includes(candidate)) continue;
        if (candidate === 'hires' && preferred !== 'hires') continue;
        const candBps = effectiveBitrateBps(candidate, audioInfo);
        if (candBps > curBps && candBps <= prefBps) {
            if (candBps < bestBps || (candBps === bestBps && candidate === preferred)) {
                bestBps = candBps;
                best = candidate;
            }
        }
    }
    return best || (pool.includes(preferred) ? preferred : current);
}

function preloadByteCap(q) {
    if (q === 'standard') return 512 * 1024;
    if (q === 'high') return 1024 * 1024;
    if (q === 'hires') return 2048 * 1024;
    return 1536 * 1024;
}

export class RoomPlayer {
    constructor(clock, warn, hooks = {}) {
        this.clock = clock;
        this.warn = warn;
        this.hooks = hooks;
        this.sync = new SyncController();
        this.dynamic = localStorage.getItem('together_adjust') !== 'off';
        this.preloadMode = localStorage.getItem('musiccloud_preload_next') || 'smart';
        this.qualityPolicy = localStorage.getItem('musiccloud_quality_policy') || 'adaptive';
        this.mediaControl = localStorage.getItem('together_media_control') || 'local';
        this.away = false;
        this.localPaused = false;
        this.loading = false;
        this.blocked = false;
        this.buffering = false;
        this.autoAdjustedQuality = false;
        this.activeEffectiveQuality = 'original';
        this.manualQualitySongId = null;
        this.lastDowngradeAt = -Infinity;
        this.lowBwStreak = 0;
        this.rollingBps = 0;
        this.rebuffers = [];
        this.rebufferStart = -1;
        this.readySince = -1;
        this.reportedReady = {id: '', status: ''};
        this.serverStandby = false;
        this.standbyPid = null;
        this.audio = audioPlayer;
        this.nextPreload = null;
        this._onConnectionChange = () => {
            if (!this.canPreloadAudio()) this.cancelAudioPreload();
        };
        this._onManualQualitySelect = (e) => {
            if (!this.state?.song_id || !e?.target?.value) return;
            this.manualQualitySongId = this.state.song_id;
            this.activeEffectiveQuality = e.target.value;
            this.autoAdjustedQuality = false;
            this.lowBwStreak = 0;
            this.hooks.onLocalChange?.();
        };

        this.audio.addEventListener('waiting', () => {
            if (!this.state || this.loading) return;
            this.buffering = true;
            if (this.rebufferStart < 0) this.rebufferStart = performance.now();
            this.cancelAudioPreload();
        });
        this.audio.addEventListener('playing', () => {
            if (!this.state || this.loading) return;
            const now = performance.now();
            if (this.buffering) {
                this.buffering = false;
                this.recordRebufferEnd(now);
                this.sync.onBufferingEnded(now, this.recentRebufferCount(now));
            }
            this.align(false);
        });
        for (const name of ['loadeddata', 'canplay', 'canplaythrough', 'progress']) {
            this.audio.addEventListener(name, () => {
                if (!this.state || this.loading) return;
                if (this.audio.readyState >= 3 && this.readySince < 0) this.readySince = performance.now();
                this.maybeReportReady();
                if (name === 'canplay' && this.buffering) {
                    const now = performance.now();
                    this.buffering = false;
                    this.recordRebufferEnd(now);
                    this.sync.onBufferingEnded(now, this.recentRebufferCount(now));
                }
            });
        }
        this.audio.addEventListener('seeked', () => {
            if (this.state && !this.loading) this.align(false);
        });
        this.audio.addEventListener('error', () => {
            if (!this.state) return;
            this.reportReady('failed');
            if (typeof activeAudioQuality !== 'undefined' && activeAudioQuality === 'original') {
                this.warn('音频暂时不可用，请重试或换一首');
            }
        });
    }

    bufferedAheadMs() {
        const a = this.audio;
        const pos = a.currentTime || 0;
        const ranges = a.buffered;
        if (!ranges || !ranges.length) return 0;
        for (let i = 0; i < ranges.length; i++) {
            if (ranges.start(i) <= pos + 0.25 && ranges.end(i) >= pos) {
                return Math.max(0, Math.round((ranges.end(i) - pos) * 1000));
            }
        }
        return 0;
    }

    recordRebufferEnd(now) {
        if (this.rebufferStart < 0) return;
        const dur = Math.max(0, now - this.rebufferStart);
        this.rebufferStart = -1;
        if (dur >= 250) this.rebuffers.push({at: now, dur});
        this.pruneRebuffers(now);
    }

    pruneRebuffers(now) {
        while (this.rebuffers.length && now - this.rebuffers[0].at > 30000) this.rebuffers.shift();
    }

    recentRebufferCount(now = performance.now()) {
        this.pruneRebuffers(now);
        return this.rebuffers.length + (this.rebufferStart >= 0 && now - this.rebufferStart >= 250 ? 1 : 0);
    }

    countRebuffersReadOnly(now = performance.now()) {
        let count = 0;
        for (const e of this.rebuffers) {
            if (now - e.at <= 30000) count++;
        }
        if (this.rebufferStart >= 0 && now - this.rebufferStart >= 250) count++;
        return count;
    }

    recentRebufferDuration(now = performance.now()) {
        this.pruneRebuffers(now);
        let total = this.rebuffers.reduce((acc, e) => acc + e.dur, 0);
        if (this.rebufferStart >= 0) total += Math.max(0, now - this.rebufferStart);
        return total;
    }

    isStandby() { return this.away || this.localPaused || this.blocked; }

    onReconnected() {
        this.serverStandby = false;
        this.standbyPid = null;
        this.reportedReady = {id: '', status: ''};
    }

    setAway(away) {
        this.away = Boolean(away);
        if (!this.away) this.localPaused = false;
        this.syncParticipation();
    }

    setLocalPaused(paused) {
        this.localPaused = Boolean(paused);
        if (this.localPaused) this.audio.pause();
        this.syncParticipation();
    }

    /** Unified check before calling audio.play() from any path including Media Session. */
    canEmitAudioNow() {
        const s = this.state;
        if (!s?.song_id || this.loading || this.audio?.error) return false;
        if (this.away || this.localPaused) return false;
        return Boolean(s.playing || (s.start_at_ms != null && this.clock.now() >= s.start_at_ms));
    }

    installRoomMediaSession() {
        if (typeof navigator === 'undefined' || !('mediaSession' in navigator)) return;
        const set = (action, fn) => { try { navigator.mediaSession.setActionHandler(action, fn); } catch {} };
        set('play', () => {
            if (!this.state) return;
            if (this.isStandby()) {
                this.away = this.localPaused = this.blocked = false;
                this.syncParticipation();
                this.hooks.onLocalChange?.();
            }
            if (this.mediaControl === 'room' && this.hooks.can?.('pause')
                && this.state.current && !this.state.playing && this.state.start_at_ms == null) {
                // Wait for authoritative server STATE before emitting audio.
                this.hooks.act?.('RESUME');
                return;
            }
            if (this.canEmitAudioNow()) {
                this.align(true);
            }
        });
        set('pause', () => {
            if (!this.state) return;
            if (this.mediaControl === 'room' && this.hooks.can?.('pause') && this.state.current) {
                this.hooks.act?.('PAUSE');
            } else {
                // Default safe policy: system/headset pause only pauses this device, never the whole room.
                this.localPaused = true;
                this.audio.pause();
                this.syncParticipation();
                this.hooks.onLocalChange?.();
            }
        });
        set('nexttrack', () => {
            if (this.state && this.mediaControl === 'room' && this.hooks.can?.('skip') && this.state.current) {
                this.hooks.act?.('NEXT');
            }
        });
        set('previoustrack', () => {
            if (this.state && this.mediaControl === 'room' && this.hooks.can?.('skip') && this.state.current) {
                this.hooks.act?.('PREVIOUS');
            }
        });
    }

    restorePersonalMediaSession() {
        if (typeof navigator === 'undefined' || !('mediaSession' in navigator)) return;
        const set = (action, fn) => { try { navigator.mediaSession.setActionHandler(action, fn); } catch {} };
        set('play', () => window.together?.active() ? window.together.act('RESUME') : audioPlayer.play());
        set('pause', () => window.together?.active() ? window.together.act('PAUSE') : audioPlayer.pause());
        set('previoustrack', () => playPrev());
        set('nexttrack', () => playNext());
    }

    save() {
        const a = this.audio;
        this.personal = {song: currentPlayingSong, list: currentPlayingPlaylist, index:currentPlayingIndex,
            context:currentPlayingContext, position:a.currentTime || 0, autoplay:!a.paused, rate:a.playbackRate,
            preload:a.preload};
        a.preload = 'auto';
        clearTimeout(playStatsTimer);
        a.pause();
        document.getElementById('player-bar').classList.add('room-active');
        this.installRoomMediaSession();
        navigator.connection?.addEventListener?.('change', this._onConnectionChange);
        if (typeof document !== 'undefined') {
            for (const id of ['sel-quality-desktop', 'sel-quality-mobile']) {
                document.getElementById(id)?.addEventListener('change', this._onManualQualitySelect);
            }
        }
    }

    cancelAudioPreload() {
        if (this.nextPreload?.audioController) {
            this.nextPreload.audioController.abort();
            this.nextPreload.audioController = null;
        }
    }

    canPreloadAudio() {
        if (this.preloadMode === 'off') return false;
        const conn = typeof navigator !== 'undefined' ? navigator.connection : null;
        if (conn?.saveData) return false;
        if (this.preloadMode === 'wifi_only') {
            // Strictly require confirmed unmetered Wi-Fi or Ethernet; never allow when type is unknown.
            return Boolean(conn && (conn.type === 'wifi' || conn.type === 'ethernet'));
        }
        return true;
    }

    // Staged metadata + bounded HTTP Range audio preloading (P1-01).
    prepareNext(s) {
        const id = s.next?.song_id;
        if (this.nextPreload?.id === id) return;
        this.nextPreload?.metaController?.abort();
        this.nextPreload?.audioController?.abort();
        this.nextPreload = null;
        clearTimeout(this.prefetch);
        const saveData = typeof navigator !== 'undefined' && Boolean(navigator.connection?.saveData);
        if (!id || id === s.song_id || this.preloadMode === 'off' || saveData) return;
        this.nextPreload = {id, metaController: null, audioController: null, response: null, info: null, audioWarmed: false, quality: null};
    }

    maybeTriggerStagedPreload() {
        const s = this.state;
        const p = this.nextPreload;
        if (!s?.current || !p || this.loading || this.buffering) return;
        const durMs = s.current.duration_ms || ((this.audio.duration || 0) * 1000);
        const curMs = (this.audio.currentTime || 0) * 1000;
        const remMs = durMs > 0 ? Math.max(0, durMs - curMs) : Infinity;
        const metaWindow = durMs > 0 && durMs < 40000 ? Math.max(10000, durMs * 0.6) : 30000;
        const audioWindow = durMs > 0 && durMs < 35000 ? Math.max(6000, durMs * 0.45) : 16000;

        // Stage 1 (~30s remaining): prefetch next song metadata once and retain parsed info.
        if (remMs <= metaWindow && !p.response && !p.metaController && typeof fetchPlayerData === 'function') {
            const ctrl = p.metaController = new AbortController();
            fetchPlayerData('/api/song_info/' + p.id + '?token=' + encodeURIComponent(getToken()), {signal: ctrl.signal})
                .then(async r => {
                    if (!r.ok || this.nextPreload !== p) return;
                    const info = await r.json();
                    if (this.nextPreload === p) {
                        p.info = info;
                        p.response = {ok: true, status: 200, json: async () => info};
                    }
                })
                .catch(() => {});
        }

        // Stage 2 (~15s remaining): bounded Range audio prefix warm-up when current buffer is healthy.
        const ahead = this.bufferedAheadMs();
        const currentSafe = ahead >= 8000 || (remMs < Infinity && ahead + 500 >= remMs);
        if (remMs <= audioWindow && currentSafe && this.canPreloadAudio() && !p.audioWarmed && !p.audioController) {
            const nextAvail = Array.isArray(p.info?.available_qualities)
                ? ['original', ...p.info.available_qualities.filter(q => q !== 'original')]
                : null;
            // Side-effect-free peek: NEVER mutates current track's manual lock, adaptive state, or stats.
            const {quality: targetQ} = this.peekNextQuality(nextAvail, p.info);
            const cap = preloadByteCap(targetQ);
            const ctrl = p.audioController = new AbortController();
            const t0 = performance.now();
            // Do not log token-bearing URLs.
            const url = `${API_BASE}/api/stream/${p.id}?token=${encodeURIComponent(getToken())}&quality=${targetQ}`;
            fetch(url, {headers: {Range: `bytes=0-${cap - 1}`}, cache: 'default', signal: ctrl.signal})
                .then(async res => {
                    if (!res.ok) {
                        ctrl.abort();
                        return;
                    }
                    const clRaw = res.headers?.get?.('content-length');
                    const cl = clRaw != null && clRaw !== '' ? Number(clRaw) : NaN;
                    const validPartial = res.status === 206 && !(Number.isFinite(cl) && cl > cap);
                    const validTinyFull = res.status === 200 && Number.isFinite(cl) && cl > 0 && cl <= cap;
                    // Strictly abort if server ignored Range (HTTP 200 without small Content-Length <= cap).
                    if (!validPartial && !validTinyFull) {
                        ctrl.abort();
                        try { await res.body?.cancel?.(); } catch {}
                        return;
                    }
                    let totalBytes = 0;
                    if (res.body && typeof res.body.getReader === 'function') {
                        const reader = res.body.getReader();
                        while (true) {
                            const {done, value} = await reader.read();
                            if (done) break;
                            totalBytes += value?.byteLength || 0;
                            if (totalBytes > cap) {
                                try { await reader.cancel(); } catch {}
                                ctrl.abort();
                                return;
                            }
                        }
                    } else {
                        const buf = await res.arrayBuffer();
                        totalBytes = buf.byteLength;
                        if (totalBytes > cap) {
                            ctrl.abort();
                            return;
                        }
                    }
                    if (ctrl.signal.aborted || this.nextPreload !== p || totalBytes <= 0) return;
                    const elapsed = Math.max(1, performance.now() - t0);
                    const bps = Math.round((totalBytes * 8000) / elapsed);
                    this.rollingBps = this.rollingBps > 0 ? Math.round(this.rollingBps * 0.65 + bps * 0.35) : bps;
                    p.audioWarmed = true;
                    p.quality = targetQ;
                })
                .catch(() => {})
                .finally(() => { if (p.audioController === ctrl) p.audioController = null; });
        }
    }

    /** Pure, side-effect-free quality computation for next-track preloading. */
    peekNextQuality(available = null, audioInfo = null, preferredOverride = null) {
        const prefRaw = preferredOverride || (typeof preferredAudioQuality === 'function' ? preferredAudioQuality() : 'original');
        const pref = QUALITY_LADDER.includes(prefRaw) ? prefRaw : 'original';
        const metadataKnown = Array.isArray(available) && available.length > 0;
        const pool = metadataKnown ? available : CONSERVATIVE_QUALITIES;
        const resolvedPref = (!metadataKnown || pool.includes(pref)) ? pref : 'original';
        const prefBps = effectiveBitrateBps(resolvedPref, audioInfo);

        if (this.qualityPolicy === 'locked') {
            return {quality: resolvedPref, autoAdjusted: false};
        }
        if (this.qualityPolicy === 'smooth') {
            const targetQ = pool.includes('high') ? 'high' : pool.includes('standard') ? 'standard' : resolvedPref;
            if (effectiveBitrateBps(targetQ, audioInfo) < prefBps) {
                return {quality: targetQ, autoAdjusted: targetQ !== resolvedPref};
            }
            return {quality: resolvedPref, autoAdjusted: false};
        }
        const now = performance.now();
        if (this.autoAdjustedQuality && Number.isFinite(this.lastDowngradeAt)
            && effectiveBitrateBps(this.activeEffectiveQuality, audioInfo) < prefBps) {
            const cooled = now - this.lastDowngradeAt >= 45000;
            const stable = this.countRebuffersReadOnly(now) === 0;
            const recoveryPool = (!metadataKnown && !pool.includes(resolvedPref))
                ? QUALITY_LADDER.filter(q => pool.includes(q) || q === resolvedPref)
                : pool;
            const stepUp = stepUpQuality(this.activeEffectiveQuality, resolvedPref, recoveryPool, audioInfo);
            const bwOk = !this.rollingBps || this.rollingBps >= effectiveBitrateBps(stepUp, audioInfo) * 1.25;
            if (cooled && stable && bwOk) {
                return {quality: stepUp, autoAdjusted: stepUp !== resolvedPref};
            }
            if (!metadataKnown || pool.includes(this.activeEffectiveQuality)) {
                return {quality: this.activeEffectiveQuality, autoAdjusted: this.activeEffectiveQuality !== resolvedPref};
            }
        }
        return {quality: resolvedPref, autoAdjusted: false};
    }

    /** Commits adaptive quality state ONLY when actually transitioning to play a new track. */
    commitTrackQuality(songId, available = null, audioInfo = null, preferredOverride = null) {
        this.lowBwStreak = 0;
        this.rebufferStart = -1;
        if (this.manualQualitySongId !== songId) this.manualQualitySongId = null;
        const chosen = this.peekNextQuality(available, audioInfo, preferredOverride);
        this.activeEffectiveQuality = chosen.quality;
        this.autoAdjustedQuality = chosen.autoAdjusted;
        return chosen.quality;
    }

    /** Updates quality adaptation policy and immediately applies it to active room playback. */
    setQualityPolicy(policy) {
        if (!['adaptive', 'smooth', 'locked'].includes(policy)) return;
        this.qualityPolicy = policy;
        try { localStorage?.setItem?.('musiccloud_quality_policy', policy); } catch {}
        this.manualQualitySongId = null;
        this.lowBwStreak = 0;
        if (policy === 'locked') {
            this.lastDowngradeAt = -Infinity;
            this.autoAdjustedQuality = false;
        }
        this.cancelAudioPreload();
        if (this.nextPreload) {
            this.nextPreload.audioWarmed = false;
            this.nextPreload.quality = null;
        }
        const s = this.state;
        if (!s?.song_id || this.loading) {
            this.hooks.onLocalChange?.();
            return;
        }
        const avail = typeof availableAudioQualities !== 'undefined' && Array.isArray(availableAudioQualities) && availableAudioQualities.length
            ? availableAudioQualities : null;
        const info = typeof currentAudioInfo !== 'undefined' ? currentAudioInfo : null;
        const targetQ = this.commitTrackQuality(s.song_id, avail, info);
        const curQ = typeof activeAudioQuality !== 'undefined' ? activeAudioQuality : this.activeEffectiveQuality;
        if (targetQ !== curQ && typeof setAudioSource === 'function') {
            setAudioSource(s.song_id, targetQ, {
                autoplay: this.canEmitAudioNow(),
                position: target(s, this.clock.now()) / 1000,
            });
        }
        this.hooks.onLocalChange?.();
    }

    evaluateAdaptiveQuality() {
        const s = this.state;
        if (!s?.song_id || this.loading || this.qualityPolicy === 'locked') return;
        if (this.manualQualitySongId === s.song_id) return;
        const now = performance.now();
        if (now - this.lastDowngradeAt < 15000) return;
        const available = typeof availableAudioQualities !== 'undefined' && Array.isArray(availableAudioQualities) && availableAudioQualities.length
            ? availableAudioQualities : ['original'];
        const curQ = typeof activeAudioQuality !== 'undefined' ? activeAudioQuality : this.activeEffectiveQuality;
        const info = typeof currentAudioInfo !== 'undefined' ? currentAudioInfo : null;
        const lower = stepDownQuality(curQ, available, info);
        if (!lower) return;
        const rebufCount = this.recentRebufferCount(now);
        const rebufMs = this.recentRebufferDuration(now);
        const sustainedRebuffers = rebufCount >= 2 && rebufMs >= 1800;
        const reqBps = effectiveBitrateBps(curQ, info);
        if (this.bufferedAheadMs() < 2500 && this.rollingBps > 0 && this.rollingBps < reqBps * 0.72) {
            this.lowBwStreak++;
        } else {
            this.lowBwStreak = 0;
        }
        if (!sustainedRebuffers && this.lowBwStreak < 2) return;
        this.lastDowngradeAt = now;
        this.lowBwStreak = 0;
        this.activeEffectiveQuality = lower;
        this.autoAdjustedQuality = true;
        const playing = this.canEmitAudioNow();
        if (typeof setAudioSource === 'function') {
            setAudioSource(s.song_id, lower, {autoplay: playing, position: target(s, this.clock.now()) / 1000});
        }
        this.hooks.onLocalChange?.();
    }

    isBufferReadyForPrepare() {
        const s = this.state;
        const a = this.audio;
        if (!s?.prepare || !s.playback_id || this.isStandby() || this.loading || a.error) return false;
        if (a.readyState < 3) return false;
        const ahead = this.bufferedAheadMs();
        const durMs = Number.isFinite(a.duration) && a.duration > 0 ? a.duration * 1000 : (s.current?.duration_ms || 0);
        const goal = durMs > 0 && durMs < 3500 ? Math.min(durMs * 0.8, 1200) : 2000;
        const sustained = this.readySince > 0 && (performance.now() - this.readySince) >= 350;
        return a.readyState >= 4 || ahead >= goal || sustained;
    }

    reportReady(status) {
        const s = this.state;
        if (!s) return;
        const pid = s.playback_id || '';
        if (!pid) return;
        if ((status === 'ready' || status === 'failed') && (!s.current || !s.prepare)) return;
        if (status === 'standby') {
            if (this.serverStandby && this.standbyPid === pid
                && (!s.prepare || (this.reportedReady.id === pid && this.reportedReady.status === 'standby'))) {
                return;
            }
            this.serverStandby = true;
            this.standbyPid = pid;
        } else {
            if (status === 'active' && !this.serverStandby) return;
            this.serverStandby = false;
            this.standbyPid = null;
            if (this.reportedReady.id === pid && this.reportedReady.status === status) return;
        }
        this.reportedReady = {id: pid, status};
        this.hooks.onReady?.(pid, status);
    }

    /**
     * Synchronizes both device listening participation (standby / active, works even when prepare is null)
     * and per-track buffer readiness (ready / failed, only during prepare).
     * Resuming listening while unbuffered sends 'active' without falsely marking the track 'ready'.
     */
    syncParticipation() {
        const s = this.state;
        if (!s) return;
        const pid = s.playback_id || '';
        if (this.isStandby()) {
            this.reportReady('standby');
            return;
        }
        if (s.prepare && pid) {
            if (this.audio.error) {
                this.reportReady('failed');
            } else if (this.isBufferReadyForPrepare()) {
                this.reportReady('ready');
            } else if (this.serverStandby) {
                this.reportReady('active');
            }
        } else if (this.serverStandby) {
            this.reportReady('active');
        }
    }

    maybeReportReady() {
        this.syncParticipation();
    }

    apply(state, retry = false) {
        const old = this.state;
        if (!old) this.save();
        this.state = state;
        clearTimeout(this.startTimer);
        if (state.start_at_ms != null && state.start_at_ms > this.clock.now())
            this.startTimer = setTimeout(() => this.scheduleStart(), Math.ceil(state.start_at_ms - this.clock.now()));
        const preloaded = !retry && this.nextPreload?.id === state.song_id ? this.nextPreload.response : null;
        if (preloaded) this.nextPreload = null;
        this.prepareNext(state);
        if (!state.song_id) {
            this.syncParticipation();
            if (old && !old.song_id) return;
            ++playbackRequest;
            this.audio.pause();
            this.loading = false;
            this.buffering = false;
            activeAudioSource?.controller.abort();
            this.audio.removeAttribute('src');
            this.audio.load();
            resetPlayerUI();
            resetLyricsView();
            return;
        }
        const instanceChanged = retry || !old || old.playback_id !== state.playback_id;
        if (instanceChanged) {
            const song = songMap[state.song_id];
            this.audio.pause();
            this.blocked = false;
            this.buffering = false;
            this.loading = true;
            this.readySince = -1;
            this.reportedReady = {id: '', status: ''};
            this.sync.reset();
            if (this.isStandby()) this.reportReady('standby');
            if (!song) {
                ++playbackRequest;
                this.loading = false;
                this.reportReady('failed');
                this.warn('本地曲库中没有这首歌，请刷新曲库');
                return;
            }
            playSong(song, {
                autoplay: false,
                preloaded,
                position: target(state, this.clock.now()) / 1000,
                save: false,
                smoothScroll: false,
                quality: (avail, info, pref) => this.commitTrackQuality(state.song_id, avail, info, pref),
                onSource: () => {
                    this.loading = false;
                    if (this.audio.readyState >= 3 && this.readySince < 0) this.readySince = performance.now();
                    this.maybeReportReady();
                    this.align(true);
                },
            }).catch(() => {
                this.loading = false;
                this.reportReady('failed');
                this.warn('歌曲加载失败');
            });
        } else {
            if (this.audio.ended && old.revision !== state.revision)
                this.audio.currentTime = target(state,this.clock.now()) / 1000;
            this.maybeReportReady();
            this.align(state.revision !== old.revision);
        }
    }

    scheduleStart() {
        if (!this.state || this.state.start_at_ms == null) return;
        const delay = this.state.start_at_ms - this.clock.now();
        if (delay <= 0) this.align(true);
        else this.startTimer = setTimeout(() => this.scheduleStart(), Math.ceil(delay));
    }

    align(force = false) {
        const s = this.state, a = this.audio;
        if (!s?.song_id || this.loading || a.error) return;
        this.maybeReportReady();
        const playing = s.playing || (s.start_at_ms != null && this.clock.now() >= s.start_at_ms);
        if (this.isStandby() || !playing) {
            if (!a.paused) a.pause();
        }
        if (this.isStandby() || a.readyState < 2 || a.seeking || a.ended) return;
        const nowMs = performance.now();
        const targetPosMs = target(s, this.clock.now());
        const actualPosMs = a.currentTime * 1000;
        const decision = this.sync.evaluate({
            nowMs,
            targetPosMs,
            actualPosMs,
            bufferedAheadMs: this.bufferedAheadMs(),
            playing,
            buffering: this.buffering || a.readyState < 3,
            dynamic: this.dynamic,
            explicitForce: force,
            recentRebuffers30s: this.recentRebufferCount(nowMs),
        });
        const speed = s.playback_rate * decision.factor;
        if (Math.abs(a.playbackRate - speed) > 0.001) a.playbackRate = speed;
        if (decision.seek) {
            a.currentTime = Math.max(0, Math.min(a.duration || Infinity, decision.targetPosMs / 1000));
        }
        if (playing && a.paused && !this.blocked && !a.ended) this.unlock();
        if (playing) {
            this.maybeTriggerStagedPreload();
            this.evaluateAdaptiveQuality();
        }
    }

    unlock() {
        const wasBlocked = this.blocked;
        this.blocked = false;
        if (wasBlocked) this.syncParticipation();
        if (!this.canEmitAudioNow()) {
            this.maybeReportReady();
            return;
        }
        const id = this.state?.playback_id;
        this.audio.play().catch(error => {
            if (id !== this.state?.playback_id || error.name === 'AbortError') return;
            this.blocked = true;
            // Browser autoplay restriction must NOT block the room's smart prebuffer.
            this.syncParticipation();
            this.warn('浏览器已暂停播放，点击「开始收听」');
            this.hooks.onLocalChange?.();
        });
    }

    restore(logout = false) {
        if (!this.state) return;
        const p = this.personal;
        clearTimeout(this.startTimer);
        this.audio.preload = p.preload;
        this.prepareNext({});
        this.restorePersonalMediaSession();
        navigator.connection?.removeEventListener?.('change', this._onConnectionChange);
        if (typeof document !== 'undefined') {
            for (const id of ['sel-quality-desktop', 'sel-quality-mobile']) {
                document.getElementById(id)?.removeEventListener('change', this._onManualQualitySelect);
            }
        }
        this.state = null;
        this.away = this.localPaused = this.blocked = this.loading = this.buffering = false;
        this.serverStandby = false;
        this.standbyPid = null;
        this.reportedReady = {id: '', status: ''};
        this.autoAdjustedQuality = false;
        this.manualQualitySongId = null;
        this.sync.reset();
        document.getElementById('player-bar').classList.remove('room-active');
        this.audio.pause();
        this.audio.playbackRate = p.rate;
        ++playbackRequest;
        currentPlayingPlaylist = p.list;
        currentPlayingIndex = p.index;
        currentPlayingContext = p.context;
        if (p.song && !logout) {
            void playSong(p.song,{autoplay:p.autoplay, save:false, position:p.position, smoothScroll:false});
        } else {
            this.audio.removeAttribute('src');
            this.audio.load();
            resetPlayerUI();
            resetLyricsView();
        }
    }
}
