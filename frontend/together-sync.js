// Milliseconds, measured against a monotonic local clock.
export class SyncClock {
    constructor() { this.samples = []; this.rtt = null; this.offset = 0; }
    seed(server, now = performance.now()) {
        this.samples = [];
        this.offset = server - now;
    }
    sample(sent, server, received = performance.now()) {
        const rtt = received - sent;
        if (!Number.isFinite(rtt) || rtt < 0 || rtt > 3000) return;
        this.samples.push({rtt, offset: server - (sent + received) / 2});
        if (this.samples.length > 9) this.samples.shift();
        const best = [...this.samples].sort((a,b) => a.rtt - b.rtt).slice(0, 3);
        this.rtt = best[0].rtt;
        const usable = best.filter(s => s.rtt < this.rtt * 2 + 40).sort((a,b) => a.offset - b.offset);
        this.offset = usable[Math.floor(usable.length / 2)].offset;
    }
    now() { return performance.now() + this.offset; }
}

export function target(s, now) {
    return Math.min(s.current?.duration_ms || 0, s.position_ms +
        (s.playing ? Math.max(0, now - s.updated_at_ms) * s.playback_rate : 0));
}

export function correction(delta, playing, dynamic, force) {
    const error = Math.abs(delta);
    if (error < (force ? 45 : 100)) return {factor: 1};
    if (force || !playing || error > 1000 || (!dynamic && error >= 200))
        return {factor: 1, seek: true};
    if (!dynamic) return {factor: 1};
    return {factor: 1 + Math.sign(delta) * (error < 300 ? 0.025 : 0.06)};
}

export class RoomLink {
    constructor(onMessage, onStatus, token, refresh) {
        Object.assign(this, {onMessage, onStatus, token, refresh});
        this.clock = new SyncClock();
        this.retries = this.attempt = 0;
        this.log = [];
    }
    status(label) {
        this.label = label;
        this.onStatus(label);
    }
    stop() {
        const old = this.socket;
        this.socket = null;
        this.connected = false;
        old?.close();
        clearTimeout(this.retry);
        clearTimeout(this.watch);
        clearInterval(this.beat);
    }
    connect(initial) {
        this.stop();
        this.initial = initial;
        this.status(this.attempt ? '重新连接中' : '连接中');
        const url = new URL('/api/ws', location.href);
        url.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
        const ws = this.socket = new WebSocket(url);
        this.watch = setTimeout(() => ws.close(), 12000);
        ws.onopen = () => {
            if (ws === this.socket) ws.send(JSON.stringify({type:'AUTH', access_token:this.token()}));
        };
        ws.onmessage = async event => {
            if (ws !== this.socket) return;
            const m = JSON.parse(event.data);
            this.log.unshift([new Date().toLocaleTimeString(), m.type, m.code].filter(Boolean).join(' '));
            this.log.length = Math.min(this.log.length, 14);
            if (m.type === 'AUTH_SUCCESS') {
                clearTimeout(this.watch);
                this.id = m.connection_id;
                this.uid = m.user_id;
                this.clock.seed(m.server_time_ms);
                this.connected = true;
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
            } else if (m.type === 'ERROR' && m.code === 'TOKEN_EXPIRED') {
                this.stop();
                const saved = this.initial;
                if (await this.refresh()) {
                    if (!this.socket && this.initial === saved) this.connect(saved);
                } else this.onMessage(m);
            } else if (m.type !== 'ERROR' || ['FORBIDDEN','INVALID_TOKEN','DISABLED'].includes(m.code)) {
                if (m.type === 'STATE') {
                    this.attempt = 0;
                    this.initial = {type:'RESUME_ROOM',room_id:m.state.room_id};
                }
                this.onMessage(m);
            }
        };
        ws.onclose = () => {
            if (ws !== this.socket) return;
            this.stop();
            if (++this.attempt > 8) return this.onMessage({type:'ERROR', code:'DISCONNECTED'});
            this.retries++;
            this.status('连接中断，正在重试');
            this.retry = setTimeout(() => this.connect(this.initial),
                Math.min(12000, 500 * 2 ** this.attempt) * (0.65 + Math.random() * 0.5));
        };
    }
    probe() {
        if (this.connected && !this.send({type:'PING', client_ms:Math.round(performance.now())}))
            this.socket?.close();
    }
    wake() {
        if (!this.connected || performance.now() - this.lastPong > 35000) this.connect(this.initial);
        else {
            this.clock.samples = [];
            this.probe();
            if (this.initial.room_id) this.send({type:'GET_STATE', room_id:this.initial.room_id});
        }
    }
    send(message) {
        if (!this.connected || this.socket?.readyState !== WebSocket.OPEN) return false;
        this.socket.send(JSON.stringify(message));
        return true;
    }
}
