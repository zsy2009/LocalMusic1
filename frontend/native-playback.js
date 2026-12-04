(() => {
    const bridge = window.MusicCloudPlayback;
    if (!document.documentElement.classList.contains('android-app') || typeof bridge?.postMessage !== 'function') return;

    class NativePlayback extends EventTarget {
        constructor() {
            super();
            this.token = '';
            this.state = { id: '', index: 0, position: 0, duration: null, paused: true, playing: false,
                quality: 'original', speed: 1, muted: false, mode: 0, error: 0 };
            this.sequence = 0;
            this.spectrum = null;
            this.spectrumAt = 0;
            bridge.onmessage = ({ data }) => this.receive(JSON.parse(data));
        }

        send(type, data = {}) {
            bridge.postMessage(JSON.stringify({ type, ...data }));
        }

        attach(token) {
            if (this.connection && token === this.token) return this.connection;
            this.finishAttach?.(false);
            this.token = token;
            this.connection = new Promise(resolve => {
                const timeout = setTimeout(() => this.finishAttach?.(false), 5000);
                this.finishAttach = ok => {
                    clearTimeout(timeout);
                    this.finishAttach = null;
                    if (!ok) this.connection = null;
                    resolve(ok);
                };
            });
            this.send('attach', { token });
            return this.connection;
        }

        clear() {
            this.pending = null;
            return this.attach('');
        }

        async command(type, data) {
            if (!this.token) return false;
            if (!await this.attach(this.token)) return false;
            this.send(type, data);
            return true;
        }

        expect(id) {
            this.pending = { id: String(id), request: ++this.sequence };
        }

        async load(queue) {
            const id = String(queue.songs[queue.index].id);
            this.expect(id);
            const { request } = this.pending;
            if (!this.token || !await this.attach(this.token)) {
                this.receive({ type: 'failed', request });
                return;
            }
            if (this.pending?.request === request) this.send('queue', { request, queue });
        }

        receive({ type, request, data }) {
            switch (type) {
                case 'attached':
                    this.queueIds = data.queue || [];
                    this.apply(data, false);
                    this.finishAttach?.(true);
                    break;
                case 'state':
                    if (!this.pending) this.apply(data);
                    break;
                case 'loaded': {
                    if (this.pending?.request !== request) return;
                    const selectedId = this.pending.id;
                    this.pending = null;
                    if (String(data.id) === selectedId) this.apply(data, true, true);
                    break;
                }
                case 'failed':
                    if (this.pending?.request !== request) return;
                    this.pending = null;
                    this.apply({ ...this.state, error: 1 });
                    break;
                case 'unavailable':
                    this.connection = null;
                    this.finishAttach?.(false);
                    this.pending = null;
                    this.apply({ ...this.state, paused: true, playing: false, error: 1 });
                    break;
                case 'spectrum':
                    if (this.spectrumAt) this.spectrum = Uint8Array.from(atob(data), character => character.charCodeAt(0));
                    break;
            }
        }

        apply(state, reportTrack = true, updateSettings = false) {
            const old = this.state;
            const changedTrack = state.id !== old.id;
            this.state = state;
            if (reportTrack && changedTrack && state.id) this.dispatchEvent(new Event('trackchange'));
            if (changedTrack || old.duration !== state.duration) {
                this.dispatchEvent(new Event('durationchange'));
                if (state.duration != null) this.dispatchEvent(new Event('loadedmetadata'));
            }
            if (old.paused !== state.paused) this.dispatchEvent(new Event(state.paused ? 'pause' : 'play'));
            if (!old.playing && state.playing) this.dispatchEvent(new Event('playing'));
            if (old.error !== state.error && state.error) this.dispatchEvent(new Event('error'));
            if (updateSettings || changedTrack || old.mode !== state.mode || old.quality !== state.quality) {
                this.dispatchEvent(new Event('settingschange'));
            }
            if (changedTrack || old.position !== state.position) this.dispatchEvent(new Event('timeupdate'));
        }

        get id() { return Number(this.state.id); }
        get index() { return this.state.index; }
        get quality() { return this.state.quality; }
        get mode() { return this.state.mode; }
        get paused() { return this.state.paused; }
        get duration() { return this.state.duration ?? NaN; }
        get error() { return this.state.error; }
        get currentTime() { return this.state.position; }
        set currentTime(position) {
            if (!Number.isFinite(position)) return;
            this.state.position = position;
            this.command('seek', { position });
            this.dispatchEvent(new Event('seeked'));
        }
        get playbackRate() { return this.state.speed; }
        set playbackRate(speed) {
            this.state.speed = speed;
            this.command('speed', { speed });
        }
        get muted() { return this.state.muted; }
        set muted(muted) {
            this.state.muted = muted;
            this.command('mute', { muted });
        }

        get src() {
            if (!this.id || !this.token || this.pending) return '';
            const query = new URLSearchParams({ token: this.token, quality: this.quality });
            return `/api/stream/${this.id}?${query}`;
        }
        getAttribute(name) { return name === 'src' ? this.src : null; }

        async play() {
            if (!await this.command('play')) throw new Error('MusicCloud playback service is unavailable');
        }
        pause() { this.command('pause'); }
        next() { this.command('next'); }
        previous() { this.command('previous'); }
        setMode(mode) { this.command('mode', { mode }); }

        readSpectrum() {
            const now = performance.now();
            if (!this.spectrumAt || now - this.spectrumAt >= 100) {
                this.spectrumAt = now;
                this.command('spectrum', { enabled: true });
            }
            return this.spectrum;
        }

        stopSpectrum() {
            if (!this.spectrumAt) return;
            this.spectrumAt = 0;
            this.spectrum = null;
            this.command('spectrum', { enabled: false });
        }
    }

    window.musicCloudPlayback = new NativePlayback();
})();
