// Milliseconds, measured against a monotonic local clock.
export class SyncClock {
    constructor() { this.samples = []; this.rtt = null; this.lastDelay = null; this.offset = 0; }
    seed(server, now = performance.now()) {
        this.samples = [];
        this.lastDelay = null;
        this.offset = server - now;
    }
    sample(sent, server, received = performance.now()) {
        const rtt = received - sent;
        if (!Number.isFinite(rtt) || rtt < 0 || rtt > 3000) return;
        this.lastDelay = rtt;
        const priorOffset = this.offset;
        const priorCount = this.samples.length;
        this.samples.push({rtt, offset: server - (sent + received) / 2});
        if (this.samples.length > 9) this.samples.shift();
        const best = [...this.samples].sort((a,b) => a.rtt - b.rtt).slice(0, 3);
        this.rtt = best[0].rtt;
        const usable = best.filter(s => s.rtt < this.rtt * 2 + 40).sort((a,b) => a.offset - b.offset);
        const candidate = usable[Math.floor(usable.length / 2)].offset;
        // Dampen single-sample jitter spikes during steady playback.
        if (priorCount >= 3 && rtt > this.rtt * 1.5 + 25 && Math.abs(candidate - priorOffset) > 120) {
            this.offset = priorOffset + Math.sign(candidate - priorOffset) * 120;
        } else {
            this.offset = candidate;
        }
    }
    now() { return performance.now() + this.offset; }
}

export function target(s, now) {
    return Math.min(s.current?.duration_ms || 0, s.position_ms +
        (s.playing || s.start_at_ms != null ? Math.max(0, now - s.updated_at_ms) * s.playback_rate : 0));
}

export function correction(delta, playing, dynamic, force) {
    const error = Math.abs(delta);
    if (error < (force ? 45 : 100)) return {factor: 1};
    if (force || !playing || error > 1500 || (!dynamic && error >= 350))
        return {factor: 1, seek: true};
    if (!dynamic) return {factor: 1};
    return {factor: 1 + Math.sign(delta) * (error < 300 ? 0.02 : error < 800 ? 0.045 : 0.06)};
}

/** Hysteretic, buffer-aware sync controller aligned with Android TogetherClock.SyncCalibrator (P0-02). */
export class SyncController {
    constructor() { this.reset(); }
    reset() {
        this.adjustingSpeed = false;
        this.lastSeekAt = -Infinity;
        this.lastSeekTarget = -Infinity;
        this.recoverUntil = -Infinity;
        this.lastAbsDelta = Infinity;
        this.lastMeasuredErrorMs = null;
        this.autoSeekCount = 0;
    }
    onBufferingEnded(nowMs, recentRebuffers30s = 0) {
        const guard = 750 + Math.min(3, Math.max(0, recentRebuffers30s)) * 250;
        this.recoverUntil = Math.max(this.recoverUntil, nowMs + guard);
        this.adjustingSpeed = false;
    }
    isRecovering(nowMs) { return nowMs < this.recoverUntil; }
    canAutoSeek(nowMs, targetPosMs, cooldownMs) {
        if (nowMs - this.lastSeekAt < cooldownMs) return false;
        if (nowMs - this.lastSeekAt < 2500 && Math.abs(targetPosMs - this.lastSeekTarget) < 250) return false;
        return true;
    }
    evaluate({nowMs, targetPosMs, actualPosMs, bufferedAheadMs = 5000, playing, buffering = false,
              dynamic = true, explicitForce = false, recentRebuffers30s = 0}) {
        const delta = targetPosMs - actualPosMs;
        const abs = Math.abs(delta);
        this.lastMeasuredErrorMs = actualPosMs - targetPosMs;
        if (buffering) {
            this.adjustingSpeed = false;
            return {factor: 1, seek: false, targetPosMs};
        }
        if (explicitForce) {
            this.adjustingSpeed = false;
            this.lastAbsDelta = abs;
            if (abs > 45) {
                this.lastSeekAt = nowMs;
                this.lastSeekTarget = targetPosMs;
                return {factor: 1, seek: true, targetPosMs};
            }
            return {factor: 1, seek: false, targetPosMs};
        }
        const cooldown = recentRebuffers30s >= 2 ? 3500 : 2200;
        if (!playing) {
            this.adjustingSpeed = false;
            this.lastAbsDelta = abs;
            if (abs > 100 && this.canAutoSeek(nowMs, targetPosMs, 1800)) {
                this.lastSeekAt = nowMs;
                this.lastSeekTarget = targetPosMs;
                this.autoSeekCount++;
                return {factor: 1, seek: true, targetPosMs};
            }
            return {factor: 1, seek: false, targetPosMs};
        }
        if (this.isRecovering(nowMs)) {
            this.lastAbsDelta = abs;
            if (abs > 3500 && bufferedAheadMs >= 2500 && this.canAutoSeek(nowMs, targetPosMs, cooldown)) {
                this.adjustingSpeed = false;
                this.lastSeekAt = nowMs;
                this.lastSeekTarget = targetPosMs;
                this.autoSeekCount++;
                return {factor: 1, seek: true, targetPosMs};
            }
            if (dynamic && abs >= 150) {
                this.adjustingSpeed = true;
                return {factor: 1 + Math.sign(delta) * (abs < 400 ? 0.02 : 0.045), seek: false, targetPosMs};
            }
            this.adjustingSpeed = false;
            return {factor: 1, seek: false, targetPosMs};
        }
        if (!dynamic) {
            this.adjustingSpeed = false;
            this.lastAbsDelta = abs;
            if (abs >= 350 && this.canAutoSeek(nowMs, targetPosMs, cooldown)) {
                this.lastSeekAt = nowMs;
                this.lastSeekTarget = targetPosMs;
                this.autoSeekCount++;
                return {factor: 1, seek: true, targetPosMs};
            }
            return {factor: 1, seek: false, targetPosMs};
        }
        const deadband = this.adjustingSpeed ? 65 : 100;
        if (abs < deadband) {
            this.adjustingSpeed = false;
            this.lastAbsDelta = abs;
            return {factor: 1, seek: false, targetPosMs};
        }
        this.adjustingSpeed = true;
        if (abs < 300) {
            this.lastAbsDelta = abs;
            return {factor: 1 + Math.sign(delta) * 0.02, seek: false, targetPosMs};
        }
        if (abs < 800) {
            this.lastAbsDelta = abs;
            return {factor: 1 + Math.sign(delta) * 0.045, seek: false, targetPosMs};
        }
        if (abs <= 1500) {
            const shrinking = abs + 20 < this.lastAbsDelta;
            this.lastAbsDelta = abs;
            if (delta > 0 && bufferedAheadMs < delta + 1500) {
                return {factor: 1.06, seek: false, targetPosMs};
            }
            if (!shrinking && bufferedAheadMs >= Math.max(0, delta) + 2000 && this.canAutoSeek(nowMs, targetPosMs, cooldown)) {
                this.adjustingSpeed = false;
                this.lastSeekAt = nowMs;
                this.lastSeekTarget = targetPosMs;
                this.autoSeekCount++;
                return {factor: 1, seek: true, targetPosMs};
            }
            return {factor: 1 + Math.sign(delta) * 0.06, seek: false, targetPosMs};
        }
        this.lastAbsDelta = abs;
        if (delta > 0 && recentRebuffers30s >= 2 && bufferedAheadMs < 1500 && abs <= 4000) {
            return {factor: 1.06, seek: false, targetPosMs};
        }
        if (this.canAutoSeek(nowMs, targetPosMs, cooldown)) {
            this.adjustingSpeed = false;
            this.lastSeekAt = nowMs;
            this.lastSeekTarget = targetPosMs;
            this.autoSeekCount++;
            return {factor: 1, seek: true, targetPosMs};
        }
        return {factor: 1 + Math.sign(delta) * 0.06, seek: false, targetPosMs};
    }
}

/** Windowed network health & hysteresis evaluator (P1-07). */
export class NetworkHealth {
    constructor() { this.reset(); }
    reset() {
        this.rtts = [];
        this.fluctuating = false;
        this.stableStreak = 0;
        this.lastRtt = null;
    }
    record(rtt) {
        if (!Number.isFinite(rtt) || rtt < 0 || rtt > 10000) return;
        this.lastRtt = Math.round(rtt);
        this.rtts.push(this.lastRtt);
        if (this.rtts.length > 6) this.rtts.shift();
        if (rtt < 240) this.stableStreak++;
        else this.stableStreak = 0;
        const recent = this.rtts.slice(-3);
        if (recent.length >= 2) {
            const sorted = [...recent].sort((a,b) => a - b);
            const median = sorted[Math.floor(sorted.length / 2)];
            const spread = sorted[sorted.length - 1] - sorted[0];
            if (!this.fluctuating) {
                if (median >= 380 || spread >= 260) this.fluctuating = true;
            } else if (this.stableStreak >= 2 && median < 240) {
                this.fluctuating = false;
            }
        }
    }
    evaluate({connected, pending, silentReconnect, away, prepare, recentRebuffers30s = 0}) {
        const rtt = this.lastRtt;
        const oneWay = rtt == null ? null : Math.round(rtt / 2);
        if (away) return {level: 'away', label: '暂时离开', rtt, oneWay};
        if (!connected) {
            if (pending) {
                return silentReconnect
                    ? {level: 'connected', label: '已连接', rtt, oneWay}
                    : {level: 'reconnecting', label: '正在重连', rtt, oneWay};
            }
            return {level: 'disconnected', label: '连接中断', rtt, oneWay};
        }
        if (prepare && prepare.participant_count > 0) {
            return {level: 'preparing', label: `已就绪 ${prepare.ready_count}/${prepare.participant_count}`, rtt, oneWay};
        }
        if (this.fluctuating || recentRebuffers30s >= 2) {
            return {level: 'fluctuating', label: '网络波动', rtt, oneWay};
        }
        return {level: 'connected', label: '已连接', rtt, oneWay};
    }
}

/** Queue position & estimated wait time calculator aligned with Android TogetherQueueEstimator (P1-06). */
export function queueWaitInfo(state, currentProgressMs, startDelayMs = 0) {
    const byEntryId = new Map();
    if (!state?.queue?.length) return {byEntryId, deterministic: false, activePlaying: false};
    const curId = state.current?.entry_id || '';
    const activePlaying = Boolean(state.playing || state.start_at_ms != null);
    const deterministic = state.preset !== 'radio' || state.mode === 'order' || state.mode === 'loop';
    const rate = Math.max(0.5, state.playback_rate || 1);
    const curIndex = curId ? state.queue.findIndex(e => e.entry_id === curId) : -1;
    let pending = [];
    if (state.preset !== 'radio' || curIndex < 0) {
        pending = state.queue.filter((_, i) => i !== curIndex);
    } else {
        pending = state.queue.slice(curIndex + 1);
        if (state.mode === 'loop') pending = pending.concat(state.queue.slice(0, curIndex));
    }
    const curDur = state.current?.duration_ms || 0;
    let reliable = deterministic && activePlaying && state.current != null && curDur > 0;
    let cumulative = 0;
    if (reliable) {
        const rem = Math.max(0, curDur - Math.max(0, currentProgressMs));
        cumulative = Math.max(0, startDelayMs) + Math.round(rem / rate) + 1000;
    }
    for (let k = 0; k < pending.length; k++) {
        const entry = pending[k];
        const waitMs = reliable ? cumulative : -1;
        let etaLabel = '';
        if (reliable) {
            if (waitMs < 20000) etaLabel = '即将播放';
            else if (waitMs < 60000) etaLabel = '预计不到 1 分钟';
            else {
                const mins = Math.max(1, Math.round(waitMs / 60000));
                if (mins < 60) etaLabel = `预计 ${mins} 分钟后`;
                else {
                    const hrs = Math.floor(mins / 60), rem = mins % 60;
                    etaLabel = rem === 0 ? `预计 ${hrs} 小时后` : `预计 ${hrs} 小时 ${rem} 分后`;
                }
            }
        }
        byEntryId.set(entry.entry_id, {
            aheadCount: k,
            waitMs,
            reliable,
            positionLabel: k === 0 ? '下一首' : `前面还有 ${k} 首`,
            etaLabel,
        });
        if (reliable && entry.duration_ms > 0) {
            cumulative += Math.round(entry.duration_ms / rate) + 1000;
        } else {
            reliable = false;
        }
    }
    return {byEntryId, deterministic, activePlaying};
}

/** Duplicate song lookup excluding history (P1-05). */
export function findDuplicateSong(state, songId) {
    if (!state || !songId) return null;
    const curId = state.current?.entry_id || '';
    const isCurrent = state.current?.song_id === songId;
    let firstPending = null, firstAhead = -1, pendingMatches = 0, pendingIdx = 0;
    for (const entry of state.queue || []) {
        if (curId && entry.entry_id === curId) continue;
        if (entry.song_id === songId) {
            if (!firstPending) { firstPending = entry; firstAhead = pendingIdx; }
            pendingMatches++;
        }
        pendingIdx++;
    }
    if (firstPending) {
        return {
            isCurrent: false, entryId: firstPending.entry_id, songId,
            requester: firstPending.name || '成员', requesterId: firstPending.user_id,
            aheadCount: firstAhead, totalPendingMatches: pendingMatches,
        };
    }
    if (isCurrent) {
        return {
            isCurrent: true, entryId: curId, songId,
            requester: state.current.name || '成员', requesterId: state.current.user_id,
            aheadCount: -1, totalPendingMatches: 0,
        };
    }
    return null;
}

function attachCapabilities(message) {
    if (!message) return message;
    if (['CREATE', 'JOIN', 'RESUME_ROOM', 'RECOVER', 'GET_STATE'].includes(message.type)) {
        return {...message, supports_ready: true};
    }
    return message;
}

export class RoomLink {
    constructor(onMessage, onStatus, token, refresh) {
        Object.assign(this, {onMessage, onStatus, token, refresh});
        this.clock = new SyncClock();
        this.health = new NetworkHealth();
        this.retries = this.attempt = 0;
        this.disconnectedSince = -1;
        this.hadRoom = false;
        this.ownerRole = false;
        this.serverSupportsReady = false;
        this.log = [];
    }
    setOwnerRole(owner) { this.ownerRole = Boolean(owner); }
    isSilentReconnecting() {
        return !this.connected && this.hadRoom && this.initial && this.disconnectedSince >= 0
            && (performance.now() - this.disconnectedSince) < 2000;
    }
    status(label) {
        this.label = label;
        this.onStatus(label);
    }
    stop(full = false) {
        const old = this.socket;
        this.socket = null;
        this.connected = false;
        old?.close();
        clearTimeout(this.retry);
        clearTimeout(this.watch);
        clearTimeout(this.silentTimer);
        clearInterval(this.beat);
        if (full) {
            this.initial = null;
            this.hadRoom = false;
            this.ownerRole = false;
            this.disconnectedSince = -1;
            this.serverSupportsReady = false;
            this.health.reset();
        }
    }
    connect(initial) {
        this.stop(false);
        this.initial = attachCapabilities(initial);
        if (this.hadRoom) {
            const now = performance.now();
            if (this.disconnectedSince < 0) this.disconnectedSince = now;
            const elapsed = now - this.disconnectedSince;
            this.status(elapsed < 2000 ? '已连接' : '正在重连');
            if (elapsed < 2000) {
                this.silentTimer = setTimeout(() => {
                    if (!this.connected && this.initial && this.hadRoom) this.status('正在重连');
                }, Math.max(50, 2000 - elapsed));
            }
        } else {
            this.status(this.attempt ? '正在重连' : '连接中');
        }
        const url = new URL('/api/ws', location.href);
        url.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
        const ws = this.socket = new WebSocket(url);
        this.watch = setTimeout(() => ws.close(), 10000);
        ws.onopen = () => {
            // Strictly keep AUTH frame to {type, access_token} for backward compatibility.
            if (ws === this.socket) ws.send(JSON.stringify({type:'AUTH', access_token:this.token()}));
        };
        ws.onmessage = async event => {
            if (ws !== this.socket) return;
            const m = JSON.parse(event.data);
            this.log.unshift([new Date().toLocaleTimeString(), m.type, m.code].filter(Boolean).join(' '));
            this.log.length = Math.min(this.log.length, 14);
            if (m.type === 'AUTH_SUCCESS') {
                clearTimeout(this.watch);
                clearTimeout(this.silentTimer);
                this.id = m.connection_id;
                this.uid = m.user_id;
                this.serverSupportsReady = Array.isArray(m.capabilities) && m.capabilities.includes('ready');
                this.clock.seed(m.server_time_ms);
                this.connected = true;
                this.disconnectedSince = -1;
                this.status('已连接');
                this.send(this.initial);
                this.probe();
                for (const delay of [350, 900, 1700]) setTimeout(() => {
                    if (ws === this.socket) this.probe();
                }, delay);
                this.beat = setInterval(() => {
                    if (performance.now() - this.lastPong > 35000) this.connect(this.initial);
                    else this.probe();
                }, 15000);
                this.lastPong = performance.now();
            } else if (m.type === 'PONG') {
                this.lastPong = performance.now();
                this.clock.sample(m.client_ms, m.server_time_ms);
                if (this.clock.lastDelay != null) {
                    this.health.record(this.clock.lastDelay);
                    this.onStatus(this.label);
                }
            } else if (m.type === 'ERROR' && m.code === 'TOKEN_EXPIRED') {
                this.stop(false);
                const saved = this.initial;
                if (await this.refresh()) {
                    if (!this.socket && this.initial === saved) this.connect(saved);
                } else this.onMessage(m);
            } else if (m.type !== 'ERROR' || ['FORBIDDEN','INVALID_TOKEN','DISABLED'].includes(m.code)) {
                if (m.type === 'STATE') {
                    this.attempt = 0;
                    this.disconnectedSince = -1;
                    this.hadRoom = true;
                    if (m.state?.prepare) this.serverSupportsReady = true;
                    this.initial = attachCapabilities({type:'RESUME_ROOM',room_id:m.state.room_id});
                }
                this.onMessage(m);
            }
        };
        ws.onclose = () => {
            if (ws !== this.socket) return;
            this.stop(false);
            const now = performance.now();
            if (this.disconnectedSince < 0) this.disconnectedSince = now;
            const elapsed = now - this.disconnectedSince;
            const budget = this.hadRoom ? (this.ownerRole ? 75000 : 45000) : 25000;
            this.attempt++;
            if (elapsed >= budget || (!this.hadRoom && this.attempt > 6)) {
                return this.onMessage({type:'ERROR', code:'DISCONNECTED'});
            }
            this.retries++;
            this.status(this.hadRoom && elapsed < 2000 ? '已连接' : '正在重连');
            const grace = this.ownerRole ? 62000 : 32000;
            const cap = elapsed < grace ? 4000 : 8000;
            const base = this.attempt === 1 ? 350 : Math.min(cap, Math.round(500 * Math.pow(1.75, Math.min(this.attempt - 1, 6))));
            this.retry = setTimeout(() => this.connect(this.initial),
                Math.max(200, Math.round(base * (0.70 + Math.random() * 0.45))));
        };
    }
    probe() {
        if (this.connected && !this.send({type:'PING', client_ms:Math.round(performance.now())}))
            this.socket?.close();
    }
    wake() {
        if (!this.initial) return;
        if (!this.connected || performance.now() - this.lastPong > 35000) this.connect(this.initial);
        else {
            this.clock.samples = [];
            this.probe();
            if (this.initial.room_id) this.send({type:'GET_STATE', room_id:this.initial.room_id, supports_ready:true});
        }
    }
    send(message) {
        if (!this.connected || this.socket?.readyState !== WebSocket.OPEN) return false;
        this.socket.send(JSON.stringify(message));
        return true;
    }
}
