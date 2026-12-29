import {RoomLink, target, queueWaitInfo, findDuplicateSong} from './together-sync.js';
import {RoomPlayer} from './together-player.js';

const modes = {loop:'列表循环',order:'顺序播放',shuffle:'随机播放',one:'单曲循环',turn:'轮流点歌'};
const presets = {host:'房主控制',shared:'共同听歌',radio:'私人电台'};
const descriptions = {
    host:'成员可以点歌，房主和管理员控制播放与队列。',
    shared:'成员都能点歌、暂停、拖动进度、切歌和整理队列。',
    radio:'成员只能收听，不能点歌、控制播放或投票切歌。'
};
const rights = {add:'点歌',pause:'暂停与继续',skip:'切歌',seek:'拖动进度',manage:'管理队列'};
const roles = {owner:'房主',admin:'管理员',member:'成员'};
const memberReadyLabels = {online:'在线',preparing:'准备中',ready:'已就绪',away:'暂时离开',offline:'离线',reconnecting:'正在重连'};
const errors = {
    NO_PERMISSION:'当前角色没有此权限', ROOM_FULL:'房间已满', INVALID_INVITE:'邀请码无效或已撤销',
    BAD_TARGET:'成员状态已变化', ROOM_GONE:'房间已结束', MEMBERSHIP_EXPIRED:'离线保留时间已过，请重新加入',
    ALREADY_JOINED:'当前账号已在房间，先退出或恢复原房间', STALE:'状态已更新，请重新操作',
    FORBIDDEN:'当前账号无法使用一起听', TOKEN_EXPIRED:'登录已过期，请重新登录',
    CHAT_LIMIT:'消息发送过快，稍后再试', CHAT_DISABLED:'房间已关闭聊天', QUEUE_LIMIT:'队列最多 200 首',
    SONG_MISSING:'歌曲不存在或时长未知', NO_TRACK:'请先点歌', DISCONNECTED:'连接未恢复，已返回个人播放'
};
const $ = id => document.getElementById('tg-'+id);
const song = id => songMap[id]?.Title || '歌曲 #' + id;
const format = ms => Math.floor(ms/60000)+':'+String(Math.floor(ms/1000)%60).padStart(2,'0');
function uidToken() { return crypto.getRandomValues(new Uint32Array(4)).join('-'); }
function node(tag, value='', cls='') {
    const n=document.createElement(tag);
    n.textContent = value;
    n.className = cls;
    return n;
}
function button(title, click, cls='') {
    const n=node('button', title, cls);
    n.type='button';
    n.onclick=click;
    return n;
}
function select(options, selected, changed) {
    const n=node('select');
    for (const [key,value] of Object.entries(options)) n.add(new Option(value,key));
    n.value=selected;
    n.onchange=()=>changed(n.value);
    return n;
}
function check(title, value, changed) {
    const label=node('label'), n=node('input');
    n.type='checkbox';
    n.checked=value;
    n.onchange=()=>changed(n.checked);
    label.append(n, ' '+title);
    return label;
}

export function mount() {
    const sheet=node('link');
    sheet.rel='stylesheet';
    sheet.href='/together.css?v=225opt';
    document.head.append(sheet);
    const launcher=button('一起听', () => open(!panel.hidden));
    launcher.id='tg-launch';
    launcher.setAttribute('aria-controls','tg-panel');
    launcher.setAttribute('aria-expanded','false');
    document.querySelector('#player-bar .custom-controls').prepend(launcher);
    const bar=node('div');
    bar.id='tg-bar';
    bar.innerHTML='<button id="tg-toggle"></button><input type="range" id="tg-seek" aria-label="房间进度"><span id="tg-time"></span><input id="tg-volume" type="range" min="0" max="100" aria-label="个人音量">';
    document.getElementById('player-bar').append(bar);
    const panel=node('aside');
    panel.id='tg-panel';
    panel.hidden=true;
    panel.setAttribute('aria-label','一起听');
    panel.innerHTML=`
        <header>
          <svg width="32" height="32" viewBox="0 0 32 32" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" aria-hidden="true">
            <path d="M4 20v-4a12 12 0 0 1 24 0v4M4 18h4v8H6a2 2 0 0 1-2-2zm24 0h-4v8h2a2 2 0 0 0 2-2zM12 17v5m4-9v12m4-8v5"/>
          </svg>
          <div><strong>一起听</strong><span class="tg-beta">2.2.5 Beta</span><small id="tg-status" class="tg-status-btn" tabindex="0" role="button"><span id="tg-dot" class="tg-dot"></span><span id="tg-status-text">私密房间 · 最多 10 人</span></small></div>
          <button id="tg-help" aria-expanded="false" aria-controls="tg-guide">玩法与规则</button>
          <button id="tg-hide" aria-label="收起一起听">✕</button>
        </header>
        <section id="tg-net-details" class="tg-net-details" hidden></section>
        <section id="tg-guide" hidden tabindex="-1">
          <h3>第一次一起听</h3>
          <p>选一首歌，选好房间模式，点「创建并进入」。房主点「复制邀请」私发给朋友。收到邀请后登录，打开链接或在「加入房间」粘贴完整链接。</p>
          <h4>谁能控制播放？</h4>
          <p>房主控制 · 成员可点歌，由房主和管理员控制播放。<br>共同听歌 · 大家都能控制播放和队列。<br>私人电台 · 成员默认只能收听，不能投票。</p>
          <p>房主可在「设置」调整成员权限，在「成员」任命管理员或转让房主。管理员可移出普通成员。只有房主能解散房间。</p>
          <h4>点歌和切歌</h4>
          <p>「点歌」排到队尾，「下一首」等当前歌曲播完，「立即插播」把所选歌曲排到下一首并马上切过去。投票超过在线账号半数也会切歌。</p>
          <p>新歌开始时，成员缓冲就绪后会按统一服务器时间同步开播，最长等待 4 秒。房主控制和共同听歌按队列从上到下播放，播完等待新点歌。</p>
          <h4>只想自己停一下？</h4>
          <p>点「暂时离开」，回来点「重新同步」。音量、音质与耳机/系统媒体暂停默认只影响本机，不打断房间内其他人。</p>
          <h4>聊天、草稿与重连</h4>
          <p>未发出的聊天草稿在切换分页、收起面板或重连后会自动保留；发送失败会保留原文并支持点击重试或编辑。每条最多 240 字，每 5 秒最多 4 条。</p>
          <p>短暂断网会先静默重连且尽量保持已有缓冲音频播放。全部设备断线后成员保留 30 秒，房主保留 60 秒。</p>
          <button id="tg-back" class="primary">返回一起听</button>
        </section>
        <div id="tg-warn" role="status"></div>
        <div id="tg-prompt" class="tg-prompt" hidden role="dialog" aria-modal="false"></div>
        <section id="tg-home">
          <div id="tg-expired" class="tg-expired" hidden></div>
          <div class="tg-create-box">
            <h3>创建房间</h3><small id="tg-inherit"></small>
            <div id="tg-create-options"></div>
            <button id="tg-create" class="primary">创建并进入</button>
            <small>进房后点「复制邀请」，把链接私发给朋友。</small>
          </div>
          <h3>有朋友邀请你？</h3>
          <div class="tg-join-row">
            <input id="tg-code" autocomplete="off" aria-label="私密邀请链接" placeholder="粘贴邀请链接或邀请码">
            <button id="tg-join">加入房间</button>
          </div>
          <small>邀请自生成起 24 小时内有效，请勿公开转发。</small>
          <button id="tg-recover">恢复当前账号的房间</button>
        </section>
        <section id="tg-room" hidden>
          <div id="tg-track"></div><div id="tg-tools"></div>
          <small id="tg-access"></small>
          <nav id="tg-tabs"></nav>
          <input id="tg-search" type="search" autocomplete="off" hidden placeholder="搜索歌名或歌手点歌" aria-label="搜索曲库点歌">
          <div id="tg-list"></div>
          <form id="tg-form"><input maxlength="240" id="tg-text" autocomplete="off" placeholder="说点什么…"><button>发送</button></form>
        </section><footer id="tg-footer"></footer><pre id="tg-debug" hidden></pre>`;
    document.getElementById('player-panel').append(panel);
    const key='together-room-'+userProfile.UserID;
    let state=null, tab='队列', preset='host', inherit=false, search='', starting=false;
    let showMessages=localStorage.getItem('together_messages')!=='off';
    let detailsOpen=false, expiredNotice=false;

    // P1-04 in-memory session-scoped chat drafts keyed by `${uid}:${room_id}`
    const drafts = new Map();
    // P0-06 local chat outbox & confirmed set
    const outbox = [];
    const confirmedClientIds = new Set();
    let outboxVersion = 0;

    // P0-03 command reliability state
    const ordered=new Set(['PLAY','NEXT','PREVIOUS','PAUSE','RESUME','MODE','RATE','SEEK','SELECT','PLAY_NEXT']);
    let pending=null, pendingAt=0, lastGoal=null, coalescedPlay=null;
    const actions=[];
    const pendingAdds=new Map();
    const pendingRemovals=new Set();
    let pendingSkipPid='', pendingSkipLockAt=-Infinity, lastUserSkipAt=-Infinity, lastAddSid=0, lastAddAt=0;
    let pendingSeekTarget=null, pendingSeekUntil=0;
    let lastObservedSocket=null;

    // P1-03 dirty region signatures
    let lastRowsKey='', lastTrackKey='', lastToolsKey='';

    const link=new RoomLink(message, () => { updateStatusLine(); }, getToken, async () => {
        if (!togetherRefreshToken) return false;
        const previous=getToken();
        try {
            const response=await fetch('/api/auth/refresh',{method:'POST',headers:{'Content-Type':'application/json'},
                body:JSON.stringify({refresh_token:togetherRefreshToken})});
            const data=await response.json();
            if (!response.ok || !data.access_token || getToken()!==previous) return false;
            setToken(data.access_token);
            togetherRefreshToken=data.refresh_token;
            return true;
        } catch { return false; }
    });
    let noticeTimer;
    function warn(info) {
        clearTimeout(noticeTimer);
        $('warn').textContent=info;
        $('warn').classList.toggle('success',info.startsWith('已复制') || info.startsWith('点歌成功') || info.startsWith('已加入队列'));
        if (info) noticeTimer=setTimeout(()=>{ $('warn').textContent=''; },6500);
        if (panel.hidden && info) showToast(info,true);
    }
    const role=()=>state?.members.find(m=>m.user_id===link.uid)?.role || 'member';
    const can=r=>state && (role()!=='member'||state.rights.includes(r));
    const player=new RoomPlayer(link.clock, warn, {
        can,
        act: (t, f) => act(t, f),
        onLocalChange: () => { render(); update(); },
        onReady: (playbackId, status) => {
            if (!state || !link.connected) return;
            if (!link.serverSupportsReady && !state.prepare && !state.playback_phase) return;
            link.send({type:'READY', room_id:state.room_id, request_id:uidToken(), playback_id:playbackId, status});
        }
    });

    function draftKey() { return state && link.uid ? `${link.uid}:${state.room_id}` : ''; }
    function saveDraft() {
        const k = draftKey();
        if (!k) return;
        const input = $('text');
        drafts.set(k, {text: input.value, start: input.selectionStart || 0, end: input.selectionEnd || 0});
    }
    function restoreDraft() {
        const k = draftKey();
        if (!k) return;
        const d = drafts.get(k);
        const input = $('text');
        if (d && input.value !== d.text) {
            input.value = d.text;
            try { input.setSelectionRange(d.start, d.end); } catch {}
        }
    }
    function clearDraft() {
        const k = draftKey();
        if (k) drafts.delete(k);
    }

    function hidePrompt() {
        $('prompt').hidden = true;
        $('prompt').replaceChildren();
    }
    function showPrompt(title, bodyLines, buttons) {
        const box = $('prompt');
        box.replaceChildren();
        box.append(node('strong', title));
        for (const line of bodyLines) if (line) box.append(node('small', line));
        const row = node('div', '', 'tg-prompt-actions');
        for (const [label, cls, fn] of buttons) {
            row.append(button(label, () => { hidePrompt(); fn?.(); }, cls));
        }
        box.append(row);
        box.hidden = false;
    }

    function open(hide=false) {
        if (hide) saveDraft();
        panel.hidden=hide;
        launcher.setAttribute('aria-expanded',String(!hide));
        if (hide) {
            guide(false);
            detailsOpen = false;
            $('net-details').hidden = true;
            if (panel.contains(document.activeElement)) launcher.focus();
        } else {
            restoreDraft();
            render();
            $('hide').focus({preventScroll:true});
        }
    }
    function guide(show) {
        $('guide').hidden=!show;
        $('help').setAttribute('aria-expanded',String(show));
        $('help').textContent=show?'返回':'玩法与规则';
        panel.scrollTop=0;
        if (show) $('guide').focus();
        else if (!panel.hidden) $('help').focus();
    }
    $('help').onclick=()=>guide($('guide').hidden);
    $('back').onclick=()=>guide(false);
    $('status').onclick=()=>{
        if (!state) return;
        detailsOpen = !detailsOpen;
        $('net-details').hidden = !detailsOpen;
        if (detailsOpen) renderNetworkDetails();
    };
    $('status').onkeydown=e=>{ if(e.key==='Enter'||e.key===' ') { e.preventDefault(); $('status').click(); } };
    $('code').onkeydown=e=>{if(e.key==='Enter' && !e.isComposing) $('join').click();};
    function closeTop() {
        if (!$('prompt').hidden) hidePrompt();
        else if (!$('guide').hidden) guide(false);
        else open(true);
    }
    $('hide').onclick=()=>open(true);
    document.addEventListener('keydown',e=>{if (e.key==='Escape' && !panel.hidden) closeTop();});
    const hint=node('small',descriptions[preset]);
    const chooser=select(presets,preset,v=>{preset=v; hint.textContent=descriptions[v];});
    chooser.setAttribute('aria-label','房间模式');
    $('create-options').append(chooser,hint,
        check('导入个人播放队列（最多 200 首）',false,v=>inherit=v));
    function start(initial) {
        starting=true;
        expiredNotice=false;
        link.attempt=0;
        warn('');
        link.connect(initial);
        render();
    }
    $('create').onclick=()=>{
        let items=currentSongId?[currentSongId]:[];
        if (inherit && currentPlayingPlaylist.length) {
            const start=Math.max(0,currentPlayingIndex-100);
            items=currentPlayingPlaylist.slice(start,start+200).map(s=>s.SongID);
        }
        start({type:'CREATE',preset,songs:items,index:Math.max(0,items.indexOf(currentSongId)),
            playing:!audioPlayer.paused,position_ms:Math.round((audioPlayer.currentTime||0)*1000)});
    };
    $('recover').onclick=()=>start({type:'RECOVER'});
    $('join').onclick=()=>{
        const pair=$('code').value.trim().split('#together=').pop().split('.');
        if (pair.length!==2 || !/^[a-f0-9]{20}$/.test(pair[0]) || !/^[A-Za-z0-9_-]{32}$/.test(pair[1])) return warn('请粘贴完整邀请链接');
        $('code').value='';
        start({type:'JOIN',room_id:pair[0],invite:pair[1]});
    };

    function resetIntents() {
        pending=null; pendingAt=0; lastGoal=null; coalescedPlay=null;
        pendingSkipPid=''; pendingSkipLockAt=-Infinity;
        pendingRemovals.clear();
        actions.length=0;
    }

    function goalSatisfied(goal, s) {
        if (!goal || !s) return false;
        if (goal.type==='PAUSE') return !s.playing && s.start_at_ms == null;
        if (goal.type==='RESUME') return s.playing || s.start_at_ms != null;
        if (goal.type==='NEXT' || goal.type==='PREVIOUS') return goal.playbackId && goal.playbackId !== s.playback_id;
        if (goal.type==='SELECT') return s.current?.entry_id === goal.entryId;
        if (goal.type==='REMOVE') return !(s.queue||[]).some(e => e.entry_id === goal.entryId);
        return false;
    }

    function requestSongWithDuplicateCheck(op, songId) {
        if (!state) return;
        const match = findDuplicateSong(state, songId);
        const sObj = songMap[songId];
        const title = sObj?.Title || song(songId);
        const artists = sObj?.Artists?.join(' / ') || '';
        if (op === 'PLAY') {
            if (!match) return act('PLAY', {song_id: songId});
            if (match.isCurrent) return warn('这首歌正在播放');
            if (match.totalPendingMatches === 1) return act('SELECT', {entry_id: match.entryId});
            showPrompt(`队列中有 ${match.totalPendingMatches} 条相同歌曲点播`,
                [title, artists, '可移动最前一条立即播放（保留其余点播），或新增一条独立插播。'],
                [['移动已有条目', 'primary', () => {
                    const fresh = findDuplicateSong(state, songId);
                    if (fresh && !fresh.isCurrent) act('SELECT', {entry_id: fresh.entryId});
                    else act('PLAY', {song_id: songId});
                }], ['新增并插播', '', () => act('PLAY', {song_id: songId})], ['取消', '', null]]);
            return;
        }
        if (!match) return act(op, {song_id: songId});
        if (match.isCurrent) {
            showPrompt('这首歌正在播放，是否排到队尾再听一次？', [title, artists],
                [['再听一次', 'primary', () => act(op, {song_id: songId})], ['取消', '', null]]);
            return;
        }
        const ahead = match.aheadCount === 0 ? '下一首即将播放' : `前面还有 ${match.aheadCount} 首`;
        showPrompt('这首歌已经在队列中', [title, artists, `由 ${match.requester} 点播 · ${ahead}`],
            [['查看队列', '', () => { search=''; tab='队列'; lastRowsKey=''; render(); }],
             ['仍然点歌', 'primary', () => act(op, {song_id: songId})],
             ['取消', '', null]]);
    }

    function act(type, fields={}) {
        const now = performance.now();
        if (!state) return;
        if (type === 'NEXT' || type === 'PREVIOUS') {
            if (now - lastUserSkipAt < 450) return;
            if (pendingSkipPid && pendingSkipPid === state.playback_id && now - pendingSkipLockAt < 2500) return;
            lastUserSkipAt = now;
            pendingSkipPid = state.playback_id;
            pendingSkipLockAt = now;
        }
        if (type === 'ADD') {
            if (fields.song_id === lastAddSid && now - lastAddAt < 500) return;
            lastAddSid = fields.song_id;
            lastAddAt = now;
        }
        if (type === 'REMOVE' && fields.entry_id) {
            if (pendingRemovals.has(fields.entry_id)) return;
            pendingRemovals.add(fields.entry_id);
        }
        if ((type === 'PAUSE' || type === 'RESUME') && pending && pending.socket === link.socket) {
            coalescedPlay = type === 'RESUME';
            return;
        }
        if (ordered.has(type) && pending && pending.socket === link.socket) {
            if (type !== 'NEXT' && type !== 'PREVIOUS' && actions.length < 2) actions.push({type, fields});
            return;
        }
        const request_id = fields.request_id || uidToken();
        if (!link.send({type, room_id:state.room_id, request_id,
            revision:state.revision, queue_revision:state.queue_revision, playback_id:state.playback_id, ...fields})) {
            resetIntents();
            warn('正在重连房间，请稍候');
            return;
        }
        if (type === 'ADD' || type === 'PLAY_NEXT') {
            pendingAdds.set(request_id, {songId: fields.song_id, op: type});
        }
        if (type === 'SEEK') {
            pendingSeekTarget = fields.position_ms;
            pendingSeekUntil = now + 1500;
        }
        if (ordered.has(type)) {
            pending = {request_id, socket:link.socket};
            pendingAt = now;
            lastGoal = {type, playbackId: state.playback_id, entryId: fields.entry_id || ''};
        } else if (type === 'REMOVE') {
            lastGoal = {type, playbackId: state.playback_id, entryId: fields.entry_id || ''};
        }
    }

    function sendChat(kind, text) {
        if (!state) return;
        const id = uidToken();
        const now = performance.now();
        const entry = {clientId: id, requestId: id, kind, text, status: 'SENDING', errorReason: '', sentAt: now, retryAfter: 0};
        outbox.push(entry);
        outboxVersion++;
        if (kind === 'CHAT') {
            clearDraft();
            $('text').value = '';
        }
        dispatchChat(entry);
        renderRows();
    }

    function dispatchChat(entry) {
        if (!state || !link.connected) {
            entry.status = 'FAILED';
            entry.errorReason = '当前正在重连，未发送';
            outboxVersion++;
            return;
        }
        const ok = link.send({
            type: entry.kind, room_id: state.room_id, request_id: entry.requestId,
            client_id: entry.clientId, text: entry.text,
            revision: state.revision, queue_revision: state.queue_revision, playback_id: state.playback_id,
        });
        if (!ok) {
            entry.status = 'FAILED';
            entry.errorReason = '网络连接异常，未发送';
            outboxVersion++;
        }
    }

    function retryChat(clientId) {
        const entry = outbox.find(e => e.clientId === clientId);
        if (!entry || entry.status !== 'FAILED') return;
        const now = performance.now();
        if (now < entry.retryAfter) return warn('消息发送过快，稍后再试');
        entry.status = 'RETRYING';
        entry.errorReason = '';
        entry.sentAt = now;
        outboxVersion++;
        dispatchChat(entry);
        renderRows();
    }

    function reconcileOutbox(s, ackReqId) {
        if (!outbox.length) return;
        const seenClientIds = new Set(
            (s.events || []).filter(e => e.client_id && e.user_id === link.uid).map(e => e.client_id)
        );
        let changed = false;
        for (let i = outbox.length - 1; i >= 0; i--) {
            const item = outbox[i];
            if (seenClientIds.has(item.clientId) || (ackReqId && ackReqId === item.requestId)) {
                confirmedClientIds.add(item.clientId);
                outbox.splice(i, 1);
                changed = true;
            }
        }
        if (changed) outboxVersion++;
    }

    function end(logout=false, expired=false) {
        if (logout && state && link.connected) act('LEAVE');
        clearDraft();
        link.stop(true);
        resetIntents();
        pendingAdds.clear();
        outbox.length = 0;
        confirmedClientIds.clear();
        outboxVersion++;
        starting=false;
        expiredNotice=expired;
        state=null;
        search=''; tab='队列'; $('text').value='';
        detailsOpen=false; $('net-details').hidden=true;
        hidePrompt();
        lastRowsKey=lastTrackKey=lastToolsKey='';
        $('track').replaceChildren();
        guide(false);
        sessionStorage.removeItem(key);
        player.restore(logout);
        $('status-text').textContent='私密房间 · 最多 10 人';
        $('dot').className='tg-dot';
        $('list').replaceChildren();
        $('debug').textContent='';
        render();
    }

    function message(m) {
        const now = performance.now();
        if (m.type==='ERROR' || m.type==='REJECT') {
            if (m.code==='ALREADY_JOINED' && !state && link.attempt && link.initial?.type==='CREATE') {
                link.send({type:'RECOVER', supports_ready:true});
                return;
            }
            if (m.code==='TOO_EARLY') return;
            if (m.type==='REJECT' && m.request_id) {
                const failedChat = outbox.find(e => e.requestId === m.request_id);
                if (failedChat) {
                    failedChat.status = 'FAILED';
                    failedChat.errorReason = errors[m.code] || ('发送失败 · ' + m.code);
                    failedChat.retryAfter = m.code === 'CHAT_LIMIT' ? now + 2000 : 0;
                    outboxVersion++;
                    if (m.code === 'CHAT_LIMIT' || m.code === 'CHAT_DISABLED') warn(errors[m.code]);
                    renderRows();
                    return;
                }
                pendingAdds.delete(m.request_id);
            }
            pendingSeekTarget = null;
            const benignStale = m.code === 'STALE' && goalSatisfied(lastGoal, state);
            resetIntents();
            if (!state || m.type==='ERROR' || ['MEMBERSHIP_EXPIRED','ROOM_GONE','NOT_IN_ROOM'].includes(m.code)) {
                end(false, m.code === 'MEMBERSHIP_EXPIRED');
            }
            if (!benignStale) warn(errors[m.code] || '操作失败 · '+m.code);
        } else if (m.type==='STATE') {
            if (state && (m.state.room_id!==state.room_id || m.state.seq<state.seq)) return;
            const prevRev = state ? state.revision : -1;
            starting=false;
            expiredNotice=false;
            if (!state) {warn(''); $('code').value='';}
            state=m.state;
            link.setOwnerRole(state.owner_id === link.uid);
            reconcileOutbox(state, m.request_id);
            if (prevRev !== state.revision) pendingSeekTarget = null;
            if (pendingSkipPid && pendingSkipPid !== state.playback_id) { pendingSkipPid = ''; pendingSkipLockAt = -Infinity; }
            if (link.socket !== lastObservedSocket) {
                lastObservedSocket = link.socket;
                player.onReconnected();
            }
            if (m.request_id) {
                pendingRemovals.clear();
                const addInfo = pendingAdds.get(m.request_id);
                if (addInfo) {
                    pendingAdds.delete(m.request_id);
                    const fb = formatAddFeedback(state, addInfo.songId, addInfo.op);
                    if (fb) warn(fb);
                }
            }
            if (!can('add')) search='';
            sessionStorage.setItem(key,state.room_id);
            player.apply(state);
            render();
            if (pending && pending.socket!==link.socket) resetIntents();
            if (pending && m.request_id===pending.request_id) {
                pending=null; pendingAt=0; lastGoal=null;
                if (coalescedPlay != null) {
                    const want = coalescedPlay; coalescedPlay = null;
                    const roomPlaying = state.playing || state.start_at_ms != null;
                    if (want !== roomPlaying) { act(want ? 'RESUME' : 'PAUSE'); return; }
                }
                const next=actions.shift();
                if (next) act(next.type,next.fields);
            } else if (pending && prevRev !== state.revision) {
                coalescedPlay = null;
            }
        } else if (m.type==='LEFT') {
            end();
            warn(({CLOSED:'房间已解散', KICKED:'已被移出房间'})[m.reason] || '已恢复个人播放');
        } else if (m.type==='INVITE') {
            const url=location.origin+'/#together='+m.room_id+'.'+m.invite;
            const fallback=()=>prompt('请复制私密邀请链接，仅分享给受邀者',url);
            if (navigator.clipboard) navigator.clipboard.writeText(url).then(()=>warn('已复制私密邀请链接'),fallback);
            else fallback();
        }
    }

    function formatAddFeedback(s, songId, op) {
        if (s.current?.song_id === songId && s.current?.user_id === link.uid && (s.queue?.length || 0) === 1) {
            return '点歌成功 · 即将开始播放';
        }
        const curId = s.current?.entry_id || '';
        const list = s.queue || [];
        let targetEntry = null;
        if (op === 'PLAY_NEXT') {
            targetEntry = list.find(e => e.song_id === songId && e.user_id === link.uid && e.entry_id !== curId);
        } else {
            for (let i = list.length - 1; i >= 0; i--) {
                const e = list[i];
                if (e.song_id === songId && e.user_id === link.uid && e.entry_id !== curId) { targetEntry = e; break; }
            }
        }
        if (!targetEntry) return '已加入队列';
        const now = link.clock.now();
        const startDelay = s.start_at_ms != null ? Math.max(0, s.start_at_ms - now) : 0;
        const info = queueWaitInfo(s, target(s, now), startDelay).byEntryId.get(targetEntry.entry_id);
        if (!info) return '已加入队列';
        const pos = info.aheadCount === 0 ? '下一首播放' : `前面还有 ${info.aheadCount} 首`;
        return info.etaLabel ? `点歌成功 · ${pos} · ${info.etaLabel}` : `已加入队列 · ${pos}`;
    }

    const mode=()=>state.preset==='radio'
        ? act('MODE',{mode:Object.keys(modes)[(Object.keys(modes).indexOf(state.mode)+1)%5]})
        : warn('按队列顺序播放，播完等待下一次点歌。');
    const selectSong=s=>requestSongWithDuplicateCheck(can('skip')?'PLAY':'ADD', s.SongID);
    $('toggle').onclick=()=>{
        if (player.away || player.localPaused) {
            player.setAway(false); link.wake(); player.align(true); render();
        } else if (player.blocked) {
            player.unlock();
        } else if (!can('pause')) {
            player.setLocalPaused(!player.localPaused);
            if (!player.localPaused) { link.wake(); player.align(true); }
            render();
        } else {
            act(state.playing || state.start_at_ms != null ? 'PAUSE':'RESUME');
        }
    };
    let dragging=false;
    $('seek').onpointerdown=()=>dragging=true;
    $('seek').onpointercancel=()=>dragging=false;
    $('seek').onpointerup=()=>dragging=false;
    $('seek').oninput=()=>{
        if (dragging) $('time').textContent=format(Number($('seek').value))+' / '+format(Number($('seek').max));
    };
    $('seek').onchange=()=>act('SEEK',{position_ms:Number($('seek').value)});
    $('volume').value=audioPlayer.volume*100;
    $('volume').oninput=()=>{audioPlayer.muted=false; audioPlayer.volume=$('volume').value/100;};
    $('text').oninput=saveDraft;
    $('form').onsubmit=e=>{
        e.preventDefault();
        const text=$('text').value.trim();
        if (text) sendChat('CHAT', text);
    };
    $('search').oninput=()=>{ search=$('search').value; lastRowsKey=''; renderRows(); };

    function renderRows() {
        if (!state) return;
        const now = link.clock.now();
        const minuteBucket = Math.floor(target(state, now) / 60000);
        let keyStr = tab + '|';
        if (tab === '队列') {
            keyStr += search + '|' + state.queue_revision + '|' + state.playback_id + '|' + (state.next?.entry_id || '')
                + '|' + (state.playing || state.start_at_ms != null) + '|' + state.playback_rate + '|' + state.owner_id
                + '|' + state.rights.join(',') + '|' + minuteBucket;
        } else if (tab === '成员') {
            keyStr += JSON.stringify(state.members) + '|' + state.owner_id + '|' + link.connected;
        } else if (tab === '聊天') {
            keyStr += state.chat + '|' + showMessages + '|' + outboxVersion + '|' + (state.events || []).map(e => e.id).join(',');
        } else {
            keyStr += state.preset + '|' + state.mode + '|' + state.playback_rate + '|' + state.chat
                + '|' + state.owner_id + '|' + state.rights.join(',')
                + '|' + player.dynamic + '|' + showMessages + '|' + player.preloadMode
                + '|' + player.qualityPolicy + '|' + player.mediaControl;
        }
        if (keyStr === lastRowsKey) return;
        lastRowsKey = keyStr;

        const list=$('list'), offset=list.scrollTop;
        const wasBottom = list.scrollHeight - list.scrollTop - list.clientHeight < 24;
        list.replaceChildren();
        const owner=state.owner_id===link.uid, admin=state.members.find(m=>m.user_id===link.uid)?.role==='admin';
        function row(title, sub) {
            const r=node('div','','tg-row'), label=node('div',title);
            if (sub) label.append(node('small',sub));
            r.append(label);
            list.append(r);
            return r;
        }
        $('search').hidden=tab!=='队列'||!can('add');
        if (tab==='队列') {
            if (can('add')) {
                const input=$('search');
                input.hidden=false;
                if (input.value!==search) input.value=search;
            }
            if (search) {
                for (const s of allSongsRaw.filter(s=>(s.Title+' '+s.Artists).toLowerCase().includes(search.toLowerCase())).slice(0,20)) {
                    const r=row(s.Title,s.Artists?.join(' / '));
                    for (const [op,title,right] of [['ADD','点歌','add'],['PLAY_NEXT','下一首','manage'],['PLAY','立即插播','skip']])
                        if (can(right)) r.append(button(title,()=>{ search=''; lastRowsKey=''; requestSongWithDuplicateCheck(op, s.SongID); }));
                }
            } else {
                const startDelay = state.start_at_ms != null ? Math.max(0, state.start_at_ms - now) : 0;
                const waits = queueWaitInfo(state, target(state, now), startDelay).byEntryId;
                state.queue.forEach((item,i)=>{
                    const id=item.entry_id, data={entry_id:id};
                    const isCur=id===state.current?.entry_id, isNext=!isCur && id===state.next?.entry_id;
                    const w = waits.get(id);
                    const parts = [];
                    if (isCur) parts.push('正在播放');
                    else if (isNext) parts.push('下一首');
                    if (!isCur && item.user_id === link.uid) parts.push('你点的');
                    else parts.push(item.name + ' 点播');
                    if (!isCur && !isNext && w && w.aheadCount > 0) parts.push(`前面还有 ${w.aheadCount} 首`);
                    if (!isCur && w?.etaLabel) parts.push(w.etaLabel);
                    const r=row(song(item.song_id), parts.join(' · '));
                    if (isCur || isNext) r.classList.add('marked');
                    if (!isCur && item.user_id === link.uid) r.classList.add('tg-mine');
                    const radio=state.preset==='radio';
                    if (!isCur && can('skip')) r.append(button('立即插播',()=>act('SELECT',data)));
                    if (can('manage') && (radio || !isCur)) {
                        if(i>(radio?0:1)) r.append(button('↑',()=>act('MOVE',{...data,index:i-1})));
                        if(i+1<state.queue.length) r.append(button('↓',()=>act('MOVE',{...data,index:i+1})));
                    }
                    if (!isCur && (owner || item.user_id===link.uid))
                        r.append(button('取消点歌',()=>act('REMOVE',data)));
                });
                if (state.queue.length && owner) list.append(button('清空队列',()=>confirm('清空所有点歌？')&&act('CLEAR')));
                if (!state.queue.length) list.append(node('p',can('add')?'大家点的歌已播完，搜索喜欢的歌点「点歌」吧。':'大家点的歌已播完，等待下一次点歌。'));
                if (state.history.length) list.append(node('h4','播放历史'));
                for (const entry of [...state.history].reverse()) row(song(entry.song_id),entry.name);
            }
        } else if (tab==='成员') {
            for (const m of state.members) {
                const id=m.user_id;
                const rs = (id === link.uid && !link.connected) ? 'reconnecting'
                    : !m.online ? 'offline' : (m.ready_state || 'online');
                const statusLabel = memberReadyLabels[rs] || (m.online ? '在线' : '离线');
                const devLabel = m.online && m.devices > 1 ? ` · ${m.devices} 台设备` : '';
                const r=row(m.name,roles[m.role]+' · '+statusLabel+devLabel);
                if (m.avatar.startsWith('/avatars/')) {
                    const image=node('img'); image.src=m.avatar; image.alt=''; r.prepend(image);
                } else r.prepend(node('b',m.name.slice(0,1),'tg-avatar'));
                if (id===link.uid) continue;
                if (owner) {
                    r.append(button(m.role==='admin'?'撤职':'设管理',()=>act('ADMIN',{user_id:id,enabled:m.role!=='admin'})));
                    if(m.online) r.append(button('转让',()=>confirm('转让房主给 '+m.name+'？')&&act('TRANSFER',{user_id:id})));
                }
                if(owner || (admin&&m.role==='member'))
                    r.append(button('移出',()=>confirm('将 '+m.name+' 移出？原邀请同时失效。')&&act('KICK',{user_id:id})));
            }
        } else if (tab==='聊天') {
            if (!state.chat) list.append(node('small','房主已关闭聊天。'));
            if (!showMessages) list.append(node('p','已隐藏房间消息，可在设置中开启。'));
            else {
                for (const e of state.events) {
                    const title=({JOINED:'加入房间',LEFT:'离开房间',OWNER:'成为房主',REQUEST:'点播了 '+song(e.text)})[e.kind];
                    const ack = !title && e.user_id===link.uid && e.client_id && confirmedClientIds.has(e.client_id) ? ' · ✓' : '';
                    const r=row(title?e.name+' '+title:e.text,title?'':e.name+ack);
                    if (!title && (owner||admin||e.user_id===link.uid))
                        r.append(button('删除',()=>act('DELETE_MESSAGE',{id:e.id})));
                }
                for (const item of outbox) {
                    const st = item.status === 'FAILED' ? `发送失败 · ${item.errorReason}` : item.status === 'RETRYING' ? '重试中…' : '发送中…';
                    const r = row(item.text, `我 · ${st}`);
                    r.classList.add(item.status === 'FAILED' ? 'tg-msg-failed' : 'tg-msg-sending');
                    if (item.status === 'FAILED') {
                        r.append(
                            button('重试', () => retryChat(item.clientId)),
                            button('编辑', () => {
                                const cur = $('text').value;
                                if (cur.trim() && !confirm('输入框已有新草稿，替换为这条失败消息重新编辑？')) return;
                                const idx = outbox.indexOf(item);
                                if (idx >= 0) { outbox.splice(idx, 1); outboxVersion++; }
                                $('text').value = item.text;
                                saveDraft();
                                $('text').focus();
                                renderRows();
                            }),
                            button('复制', () => navigator.clipboard?.writeText(item.text).then(() => warn('已复制'))),
                            button('删', () => {
                                const idx = outbox.indexOf(item);
                                if (idx >= 0) { outbox.splice(idx, 1); outboxVersion++; renderRows(); }
                            }),
                        );
                    }
                }
            }
            if (state.chat) {
                const strip = node('div', '', 'tg-emoji-row');
                for (const text of ['👏','❤️','🎧','✨','👍']) strip.append(button(text,()=>sendChat('EMOJI', text)));
                list.append(strip);
            }
        } else {
            list.append(
                check('动态变速校准',player.dynamic,v=>{player.dynamic=v;localStorage.setItem('together_adjust',v?'on':'off');}),
                check('显示房间消息',showMessages,v=>{showMessages=v;localStorage.setItem('together_messages',v?'on':'off');}),
                node('h4','提前加载下一首'),
                select({off:'关闭', smart:'智能预加载（推荐）', wifi_only:'仅 Wi-Fi'}, player.preloadMode, v=>{
                    player.preloadMode=v; localStorage.setItem('musiccloud_preload_next', v);
                    if (!player.canPreloadAudio()) player.cancelAudioPreload();
                }),
                node('h4','音质适应策略'),
                select({adaptive:'智能适应网络（推荐）', smooth:'优先流畅', locked:'始终使用首选音质'}, player.qualityPolicy, v=>{
                    player.qualityPolicy=v; localStorage.setItem('musiccloud_quality_policy', v);
                }),
                node('h4','系统媒体键控制'),
                select({local:'仅控制本机（推荐）', room:'按房间权限控制播放'}, player.mediaControl, v=>{
                    player.mediaControl=v; localStorage.setItem('together_media_control', v);
                }),
            );
            if(state.preset!=='radio') list.append(node('p','按队列顺序播放，播完等待下一次点歌。'));
            else if(can('manage')) list.append(node('h4','播放模式'),select(modes,state.mode,v=>act('MODE',{mode:v})));
            if(can('manage')) list.append(node('h4','播放速度'),
                select({'0.75':'0.75×','1':'1×','1.25':'1.25×','1.5':'1.5×','2':'2×'},state.playback_rate,v=>act('RATE',{playback_rate:Number(v)})));
            if(owner) {
                list.append(node('h4','成员权限'),select(presets,state.preset,v=>act('SETTINGS',{preset:v})));
                list.append(node('small','切换模式会重置下方权限。'+descriptions[state.preset]));
                for(const [k,title] of Object.entries(rights))
                    list.append(check(title,state.rights.includes(k),on=>act('SETTINGS',{rights:on?[...state.rights,k]:state.rights.filter(x=>x!==k)})));
                list.append(check('允许聊天',state.chat,chat=>act('SETTINGS',{chat,rights:state.rights})),
                    button('更换邀请链接',()=>confirm('原链接将立即失效，确认更换并复制新链接？')&&act('ROTATE_INVITE')));
            }
        }
        list.scrollTop=(tab==='聊天' && wasBottom)?list.scrollHeight:offset;
    }

    function updateStatusLine() {
        if (!state) {
            $('status-text').textContent = starting ? (link.label || '连接中') : '私密房间 · 最多 10 人';
            $('dot').className = 'tg-dot';
            return;
        }
        const now = link.clock.now();
        const health = link.health.evaluate({
            connected: link.connected,
            pending: Boolean(link.initial),
            silentReconnect: link.isSilentReconnecting(),
            away: player.away,
            prepare: state.prepare,
            recentRebuffers30s: player.recentRebufferCount(),
        });
        $('dot').className = 'tg-dot tg-dot-' + health.level;
        $('status-text').textContent = `${health.label} · ${state.members.length}/${state.capacity} 人 · ${format(now - state.created_at_ms)}`;
        if (detailsOpen) renderNetworkDetails(health);
    }

    function renderNetworkDetails(health) {
        if (!state) return;
        const h = health || link.health.evaluate({
            connected: link.connected, pending: Boolean(link.initial), silentReconnect: link.isSilentReconnecting(),
            away: player.away, prepare: state.prepare, recentRebuffers30s: player.recentRebufferCount(),
        });
        const rttStr = h.rtt != null ? `${h.rtt} ms` : '测量中（暂无样本）';
        const oneWayStr = h.oneWay != null ? `约 ${h.oneWay} ms（估算）` : '—';
        const errStr = player.sync.lastMeasuredErrorMs != null && state.current
            ? `${player.sync.lastMeasuredErrorMs >= 0 ? '+' : ''}${Math.round(player.sync.lastMeasuredErrorMs)} ms`
            : '暂无样本';
        const bufStr = state.current ? `${(player.bufferedAheadMs() / 1000).toFixed(1)} 秒` : '—';
        const qStr = `${activeAudioQuality}${player.autoAdjustedQuality ? ' · 智能调整' : ''}`;
        const prepStr = !state.current ? '等待点歌'
            : state.prepare ? `已就绪 ${state.prepare.ready_count}/${state.prepare.participant_count}`
            : player.blocked ? '等待点击开始收听' : '正常同步中';
        $('net-details').textContent =
            `连接状态：${h.label}  |  WS 往返延迟：${rttStr}  |  单向延迟：${oneWayStr}\n` +
            `同步误差：${errStr}  |  可播放缓冲：${bufStr}  |  当前音质：${qStr}\n` +
            `动态变速：${player.dynamic ? '开启' : '关闭'}  |  准备状态：${prepStr}`;
    }

    function render() {
        launcher.textContent=state?'同听 '+state.members.length:'一起听';
        $('home').hidden=!!state;
        $('room').hidden=!state;
        $('recover').disabled=$('join').disabled=$('create').disabled=starting;
        const footer=$('footer');
        footer.replaceChildren();
        if (!state) {
            const exp = $('expired');
            exp.hidden = !expiredNotice;
            if (expiredNotice) exp.textContent = '离线超过成员保留时间，请粘贴邀请链接重新加入。';
            $('inherit').textContent=currentSongId?'从「'+song(currentSongId)+'」的当前进度开始。':'可以先建空房，进房后再点歌。';
            if (starting) footer.append(button('取消连接',()=>end()));
            updateStatusLine();
            return;
        }
        const s=state;
        const trackKey = (s.current?.entry_id || 'empty') + '|' + (s.next?.entry_id || '') + '|' + s.mode + '|' + can('add') + '|' + s.preset + '|' + role() + '|' + s.rights.join(',');
        if (trackKey !== lastTrackKey) {
            lastTrackKey = trackKey;
            if (!s.current) {
                const goAdd = can('add') ? button('＋ 去点歌', () => {
                    tab='队列'; lastRowsKey=''; render();
                    $('search').focus();
                }, 'primary') : null;
                $('track').replaceChildren(
                    node('strong', '大家点的歌已播完'),
                    node('small', '等待下一次点歌'),
                    ...(goAdd ? [goAdd] : []),
                );
            } else {
                const play=button('',()=>$('toggle').click(),'primary');
                play.id='tg-play';
                $('track').replaceChildren(
                    node('strong', song(s.song_id)),
                    node('small', s.current.name+' 点播 · '+modes[s.mode]+(s.next?' · 下一首 '+song(s.next.song_id):'')),
                    play,
                );
            }
            const allowed=s.rights.map(k=>rights[k]).join('、');
            $('access').textContent=presets[s.preset]+' · '+roles[role()]+' · '+(role()==='member'?(allowed?'可'+allowed:'仅收听'):'可控制全房播放');
        }
        const online=s.members.filter(m=>m.online).length;
        const voted=s.votes.includes(link.uid);
        const toolsKey = player.away + '|' + voted + '|' + s.votes.length + '|' + online + '|' + Boolean(s.current) + '|' + s.preset + '|' + role();
        if (toolsKey !== lastToolsKey) {
            lastToolsKey = toolsKey;
            const vote=button((voted?'已投票 ':'投票切歌 ')+s.votes.length+'/'+(Math.floor(online/2)+1),()=>act('VOTE'));
            vote.disabled=voted||!s.current;
            vote.hidden=!s.current || (s.preset==='radio'&&role()==='member');
            $('tools').replaceChildren(button(player.away?'重新同步':'暂时离开',()=>{
                player.setAway(!player.away);
                if (!player.away) { link.wake(); player.apply(state,true); }
                else { player.align(); }
                render();
            }), vote, button('重新加载',()=>player.apply(state,true)));
        }
        $('tabs').replaceChildren(...['队列','成员','聊天','设置'].map(t=>button(t,()=>{
            if (tab==='聊天') saveDraft();
            tab=t; lastRowsKey=''; render();
            if (t==='聊天') { restoreDraft(); $('list').scrollTop=$('list').scrollHeight; }
            else $('list').scrollTop=0;
        },tab===t?'primary':'')));
        $('form').hidden=tab!=='聊天'||!s.chat;
        if (link.uid===s.owner_id) footer.append(button('复制邀请',()=>act('INVITE'),'primary'),
            button('解散',()=>confirm('确认解散房间？')&&act('CLOSE')));
        footer.append(button('退出',()=>{
            if(!confirm('退出房间并恢复个人播放？')) return;
            if(link.connected) act('LEAVE'); else end();
        }));
        if (!panel.hidden) renderRows();
        update();
    }
    function update() {
        if (!state) return;
        const now=link.clock.now(), perfNow=performance.now();
        // P0-03: Recover cleanly if socket stays alive while a command ACK is delayed/lost.
        if (pending && link.connected && pendingAt > 0 && perfNow - pendingAt >= 4000) {
            pending = null;
            pendingAt = 0;
            lastGoal = null;
            link.send({type:'GET_STATE', room_id:state.room_id, supports_ready:true});
        }
        // Expire timed-out chat outbox messages cleanly (no infinite auto-retry).
        let expiredAny = false;
        for (const item of outbox) {
            if ((item.status === 'SENDING' || item.status === 'RETRYING') && perfNow - item.sentAt >= 6000) {
                item.status = 'FAILED';
                item.errorReason = '网络超时，未确认送达';
                expiredAny = true;
            }
        }
        if (expiredAny) { outboxVersion++; if (!panel.hidden && tab === '聊天') renderRows(); }

        const pos = (pendingSeekTarget != null && perfNow < pendingSeekUntil) ? pendingSeekTarget : target(state, now);
        const actual=Math.round(audioPlayer.currentTime*1000);
        updateStatusLine();
        $('toggle').textContent=player.blocked?'开始收听':(player.away||player.localPaused)?'回到房间':state.playing || state.start_at_ms != null ? '暂停':'播放';
        $('seek').disabled=!state.current || !can('seek');
        $('toggle').disabled=!state.current||(!player.away&&!player.localPaused&&!player.blocked&&!can('pause'));
        const play=$('play');
        if (play) {
            play.hidden=$('toggle').disabled;
            if (play.textContent!==$('toggle').textContent) play.textContent=$('toggle').textContent;
        }
        $('seek').max=state.current?.duration_ms||1;
        if (!dragging) $('seek').value=state.current?pos:0;
        $('time').textContent=state.current?(format(pos)+' / '+format(Number($('seek').max))):'0:00 / 0:00';
        const debug=localStorage.getItem('together_debug')==='1';
        $('debug').hidden=!debug;
        if(debug) $('debug').textContent=JSON.stringify({
            connection:link.label,id:link.id,room:state.room_id,members:state.members.map(m=>[m.user_id,m.online,m.ready_state]),
            server:Math.round(now),rtt:link.clock.rtt,offset:Math.round(now-Date.now()),song:state.song_id,
            phase:state.playback_phase,prepare:state.prepare,
            target:Math.round(pos),actual,error:Math.round(actual-pos),revision:state.revision,
            queue_revision:state.queue_revision,buffering:player.loading||player.buffering||audioPlayer.readyState<3,
            quality:activeAudioQuality,autoAdjusted:player.autoAdjustedQuality,
            retries:link.retries,events:link.log
        },null,2);
    }
    setInterval(()=>{ if(state){ player.align(); update(); } },500);
    const wake=()=>{ if(state && !document.hidden) link.wake(); };
    window.addEventListener('storage',e=>{
        if (e.key==='musiccloud_token' && e.newValue!==e.oldValue && (state || starting)) end(true);
    });
    document.addEventListener('visibilitychange',wake);
    window.addEventListener('online',wake);
    const invitation=location.hash.slice(1);
    if (invitation.startsWith('together=')) {
        $('code').value=invitation.slice(9);
        history.replaceState(null,'',location.pathname+location.search);
        open();
        $('join').focus();
    } else if(sessionStorage.getItem(key)) start({type:'RESUME_ROOM',room_id:sessionStorage.getItem(key)});
    return {active:()=>!!state, act, mode, select:selectSong, logout:()=>end(true),
        ended:()=>{if(!player.loading && state?.playing && audioPlayer.ended) act('ENDED');}};
}
