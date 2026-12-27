import {target, correction} from './together-sync.js';

export class RoomPlayer {
    constructor(clock, warn) {
        this.clock = clock;
        this.warn = warn;
        this.dynamic = localStorage.getItem('together_adjust') !== 'off';
        this.away = false;
        this.loading = false;
        this.blocked = false;
        this.lastSeek = -Infinity;
        this.audio = audioPlayer;
        for (const name of ['canplay','playing','seeked']) {
            this.audio.addEventListener(name, () => {
                if (this.state && !this.loading) this.align(name === 'canplay');
            });
        }
        this.audio.addEventListener('error', () => {
            if (this.state && activeAudioQuality === 'original') this.warn('音频暂时不可用，请重试或换一首');
        });
    }
    save() {
        const a = this.audio;
        this.personal = {song: currentPlayingSong, list: currentPlayingPlaylist, index:currentPlayingIndex,
            context:currentPlayingContext, position:a.currentTime || 0, autoplay:!a.paused, rate:a.playbackRate};
        clearTimeout(playStatsTimer);
        a.pause();
        document.getElementById('player-bar').classList.add('room-active');
    }
    // Prefetch one metadata response only. Audio requests are still demand-driven.
    prepareNext(s) {
        const id = s.next?.song_id;
        if (this.next?.id === id) return;
        this.next?.controller.abort();
        this.next = null;
        clearTimeout(this.prefetch);
        if (!id || id === s.song_id || navigator.connection?.saveData) return;
        const pending = this.next = {id, controller:new AbortController()};
        this.prefetch = setTimeout(() => {
            fetchPlayerData('/api/song_info/'+id+'?token='+encodeURIComponent(getToken()),
                {signal:pending.controller.signal}).then(r=>{if(r.ok) pending.response=r;}).catch(()=>{});
        }, 1200);
    }
    apply(state, retry = false) {
        const old = this.state;
        if (!old) this.save();
        this.state = state;
        const preloaded = !retry && this.next?.id === state.song_id ? this.next.response : null;
        if (preloaded) this.next = null;
        this.prepareNext(state);
        if (!state.song_id) {
            if (old && !old.song_id) return;
            ++playbackRequest;
            this.audio.pause();
            this.loading = false;
            activeAudioSource?.controller.abort();
            this.audio.removeAttribute('src');
            this.audio.load();
            resetPlayerUI();
            resetLyricsView();
            return;
        }
        if (retry || old?.song_id !== state.song_id) {
            const song = songMap[state.song_id];
            this.audio.pause();
            this.blocked = false;
            this.loading = true;
            this.lastSeek = -Infinity;
            if (!song) {
                ++playbackRequest;
                this.warn('本地曲库中没有这首歌，请刷新曲库');
                return;
            }
            playSong(song, {autoplay:false, preloaded, position:target(state,this.clock.now()) / 1000,
                save:false, smoothScroll:false, onSource:() => {
                    this.loading = false;
                    this.align(true);
                }}).catch(() => this.warn('歌曲加载失败'));
        } else {
            if (this.audio.ended && old.revision !== state.revision)
                this.audio.currentTime = target(state,this.clock.now()) / 1000;
            this.align(state.revision !== old.revision);
        }
    }
    align(force=false) {
        const s=this.state, a=this.audio;
        if (!s?.song_id || this.loading || a.error) return;
        if (this.away || !s.playing) a.pause();
        if (this.away || a.readyState < 2 || a.seeking || a.ended) return;
        const delta = target(s,this.clock.now()) - a.currentTime*1000;
        const adjust = correction(delta,s.playing,this.dynamic,force);
        const speed = s.playback_rate * adjust.factor;
        if (Math.abs(a.playbackRate-speed) > 0.001) a.playbackRate = speed;
        if (adjust.seek && (force || performance.now() - this.lastSeek > 1800)) {
            this.lastSeek = performance.now();
            a.currentTime = Math.max(0,Math.min(a.duration || Infinity, target(s,this.clock.now()) / 1000));
        }
        if (s.playing && a.paused && !this.blocked && !a.ended) this.unlock();
    }
    unlock() {
        this.blocked = false;
        const id = this.state?.playback_id;
        this.audio.play().catch(error => {
            if (id !== this.state?.playback_id || error.name === 'AbortError') return;
            this.blocked = true;
            this.warn('浏览器已暂停播放，点击「开始收听」');
        });
    }
    restore(logout=false) {
        if (!this.state) return;
        const p=this.personal;
        this.prepareNext({});
        this.state=null;
        this.away=this.blocked=this.loading=false;
        document.getElementById('player-bar').classList.remove('room-active');
        this.audio.pause();
        this.audio.playbackRate=p.rate;
        ++playbackRequest;
        currentPlayingPlaylist=p.list;
        currentPlayingIndex=p.index;
        currentPlayingContext=p.context;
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
