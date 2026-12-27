import {RoomLink, target} from './together-sync.js';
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
    sheet.href='/together.css?v=220b';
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
          <div><strong>一起听</strong><span class="tg-beta">2.2.0 Beta</span><small id="tg-status">私密房间 · 最多 10 人</small></div>
          <button id="tg-help" aria-expanded="false" aria-controls="tg-guide">玩法与规则</button>
          <button id="tg-hide" aria-label="收起一起听">✕</button>
        </header>
        <section id="tg-guide" hidden tabindex="-1">
          <h3>第一次一起听</h3>
          <p>选一首歌，选好房间模式，点「创建并进入」。房主点「复制邀请」私发给朋友。收到邀请后登录，打开链接或在「加入房间」粘贴完整链接。</p>
          <h4>谁能控制播放？</h4>
          <p>房主控制 · 成员可点歌，由房主和管理员控制播放。<br>共同听歌 · 大家都能控制播放和队列。<br>私人电台 · 成员默认只能收听，不能投票。</p>
          <p>房主可在「设置」调整成员权限，在「成员」任命管理员或转让房主。管理员可移出普通成员。只有房主能解散房间。</p>
          <h4>点歌和切歌</h4>
          <p>在「队列」搜索歌曲。「点歌」排到队尾，「插播」排到下一首，「立即」会让全房切歌。按在线账号一人一票，超过半数就切歌，例如 4 人在线需要 3 票。</p>
          <h4>只想自己停一下？</h4>
          <p>点「暂时离开」，回来点「重新同步」。音量和音质只影响自己。有权限时，暂停和拖动进度会影响全房。听不到声音时先点「开始收听」。</p>
          <h4>邀请与聊天</h4>
          <p>每房最多 10 个账号。邀请自生成起 24 小时有效，请勿公开转发。房主可在设置换新链接，移出成员也会使旧链接失效。</p>
          <p>请尊重他人，不刷屏，不发隐私或账号凭据。每条最多 240 字，文字和表情合计每 5 秒最多 4 条。房间只保留最近 40 条消息和动态，解散即清空。</p>
          <h4>离开与重连</h4>
          <p>一个账号可用多台设备加入同一房间。「退出」仅退出本机并恢复个人播放。全部设备断线后，成员保留 30 秒，房主保留 60 秒，超时优先由在线管理员接任。服务重启会结束房间。</p>
          <button id="tg-back" class="primary">返回一起听</button>
        </section>
        <div id="tg-warn" role="status"></div>
        <section id="tg-home">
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
    const link=new RoomLink(message, status => { $('status').textContent=status; }, getToken, async () => {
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
        $('warn').classList.toggle('success',info.startsWith('已复制'));
        if (info) noticeTimer=setTimeout(()=>{ $('warn').textContent=''; },6500);
        if (panel.hidden && info) showToast(info,true);
    }
    const player=new RoomPlayer(link.clock,warn);
    function open(hide=false) {
        panel.hidden=hide;
        launcher.setAttribute('aria-expanded',String(!hide));
        if (hide) {
            guide(false);
            if (panel.contains(document.activeElement)) launcher.focus();
        } else { render(); $('hide').focus({preventScroll:true}); }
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
    $('code').onkeydown=e=>{if(e.key==='Enter' && !e.isComposing) $('join').click();};
    function closeTop() {
        if (!$('guide').hidden) guide(false);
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
    // Serialize local playback intents. Never replay them over a new socket or a conflicting revision.
    const ordered=new Set(['PLAY','NEXT','PREVIOUS','PAUSE','RESUME','MODE','RATE','SEEK','SELECT','PLAY_NEXT']);
    let pending=null;
    const actions=[];
    function resetIntents() { pending=null; actions.length=0; }
    function act(type, fields={}) {
        if (ordered.has(type) && pending && pending.socket===link.socket) {
            if (actions.length<4) actions.push({type,fields});
            return;
        }
        const request_id=crypto.getRandomValues(new Uint32Array(4)).join('-');
        if (!state || !link.send({type,room_id:state.room_id,request_id,
            revision:state.revision,queue_revision:state.queue_revision,playback_id:state.playback_id,...fields})) {
            resetIntents();
            warn('连接尚未恢复，请稍后重试');
        } else if (ordered.has(type)) pending={request_id,socket:link.socket};
    }
    function end(logout=false) {
        if (logout && state && link.connected) act('LEAVE');
        link.stop();
        link.initial=null;
        resetIntents();
        starting=false;
        state=null;
        search=''; tab='队列'; $('text').value='';
        $('track').replaceChildren();
        guide(false);
        sessionStorage.removeItem(key);
        player.restore(logout);
        $('status').textContent='私密房间 · 最多 10 人';
        $('list').replaceChildren();
        $('debug').textContent='';
        render();
    }
    function message(m) {
        if (m.type==='ERROR' || m.type==='REJECT') {
            if (m.code==='ALREADY_JOINED' && !state && link.attempt && link.initial?.type==='CREATE') {
                link.send({type:'RECOVER'});
                return;
            }
            if (m.code==='TOO_EARLY') return;
            resetIntents();
            if (!state || m.type==='ERROR' || ['MEMBERSHIP_EXPIRED','ROOM_GONE','NOT_IN_ROOM'].includes(m.code)) end();
            warn(errors[m.code] || '操作失败 · '+m.code);
        } else if (m.type==='STATE') {
            if (state && (m.state.room_id!==state.room_id || m.state.seq<state.seq)) return;
            starting=false;
            if (!state) {warn(''); $('code').value='';}
            state=m.state;
            if (!can('add')) search='';
            sessionStorage.setItem(key,state.room_id);
            player.apply(state);
            render();
            if (pending && pending.socket!==link.socket) resetIntents();
            if (pending && m.request_id===pending.request_id) {
                pending=null;
                const next=actions.shift();
                if (next) act(next.type,next.fields);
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
    const role=()=>state?.members.find(m=>m.user_id===link.uid)?.role || 'member';
    const can=r=>state && (role()!=='member'||state.rights.includes(r));
    const mode=()=>act('MODE',{mode:Object.keys(modes)[(Object.keys(modes).indexOf(state.mode)+1)%5]});
    const selectSong=s=>act(can('skip')?'PLAY':'ADD',{song_id:s.SongID});
    $('toggle').onclick=()=>{
        if (player.away) { player.away=false; link.wake(); player.align(true); render(); }
        else if (player.blocked) player.unlock();
        else act(state.playing?'PAUSE':'RESUME');
    };
    let dragging=false;
    $('seek').onpointerdown=()=>dragging=true;
    $('seek').onpointercancel=()=>dragging=false;
    $('seek').onpointerup=()=>dragging=false;
    $('seek').onchange=()=>act('SEEK',{position_ms:Number($('seek').value)});
    $('volume').value=audioPlayer.volume*100;
    $('volume').oninput=()=>{audioPlayer.muted=false; audioPlayer.volume=$('volume').value/100;};
    $('form').onsubmit=e=>{
        e.preventDefault();
        const text=$('text').value.trim();
        if (text) act('CHAT',{text});
        $('text').value='';
    };
    $('search').oninput=()=>{ search=$('search').value; renderRows(); };
    function renderRows() {
        const list=$('list'), offset=list.scrollTop;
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
                    for (const [op,title,right] of [['ADD','点歌','add'],['PLAY_NEXT','插播','manage'],['PLAY','立即','skip']])
                        if (can(right)) r.append(button(title,()=>{ search='';act(op,{song_id:s.SongID}); }));
                }
            } else {
                state.queue.forEach((item,i)=>{
                    const id=item.entry_id, data={entry_id:id};
                    const badge=id===state.current?.entry_id?'正在播放 · ':id===state.next?.entry_id?'下一首 · ':'';
                    const r=row(song(item.song_id),badge+item.name+' 点播');
                    if (badge) r.classList.add('marked');
                    if (can('skip')) r.append(button('▶',()=>act('SELECT',data)));
                    if (can('manage')) {
                        if(i) r.append(button('↑',()=>act('MOVE',{...data,index:i-1})));
                        if(i+1<state.queue.length) r.append(button('↓',()=>act('MOVE',{...data,index:i+1})));
                        r.append(button('移除',()=>act('REMOVE',data)));
                    }
                });
                if (state.queue.length && can('manage')) list.append(button('清空队列',()=>confirm('清空所有点歌？')&&act('CLEAR')));
                if (!state.queue.length) list.append(node('p',can('add')?'搜索喜欢的歌，点「点歌」加入队列。':'还没有歌曲，等房主选一首吧。'));
                if (state.history.length) list.append(node('h4','播放历史'));
                for (const entry of [...state.history].reverse()) row(song(entry.song_id),entry.name);
            }
        } else if (tab==='成员') {
            for (const m of state.members) {
                const id=m.user_id;
                const r=row(m.name,roles[m.role]+' · '+(m.online?'在线':'暂时离线'));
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
            else for (const e of state.events) {
                const title=({JOINED:'加入房间',LEFT:'离开房间',OWNER:'成为房主',REQUEST:'点播了 '+song(e.text)})[e.kind];
                const r=row(title?e.name+' '+title:e.text,title?'':e.name);
                if (!title && (owner||admin||e.user_id===link.uid))
                    r.append(button('删除',()=>act('DELETE_MESSAGE',{id:e.id})));
            }
            if (state.chat) for (const text of ['👏','❤️','🎧','✨','👍']) list.append(button(text,()=>act('EMOJI',{text})));
        } else {
            list.append(check('动态变速校准',player.dynamic,v=>{player.dynamic=v;localStorage.setItem('together_adjust',v?'on':'off');}),
                check('显示房间消息',showMessages,v=>{showMessages=v;localStorage.setItem('together_messages',v?'on':'off');}));
            if(can('manage')) list.append(node('h4','播放模式'),select(modes,state.mode,v=>act('MODE',{mode:v})),
                select({'0.75':'0.75×','1':'1×','1.25':'1.25×','1.5':'1.5×','2':'2×'},state.playback_rate,v=>act('RATE',{playback_rate:Number(v)})));
            if(owner) {
                list.append(node('h4','成员权限'),select(presets,state.preset,v=>act('SETTINGS',{preset:v})));
                list.append(node('small','切换模式会重置下方权限。'+descriptions[state.preset]));
                for(const [key,title] of Object.entries(rights))
                    list.append(check(title,state.rights.includes(key),on=>act('SETTINGS',{rights:on?[...state.rights,key]:state.rights.filter(x=>x!==key)})));
                list.append(check('允许聊天',state.chat,chat=>act('SETTINGS',{chat,rights:state.rights})),
                    button('更换邀请链接',()=>confirm('原链接将立即失效，确认更换并复制新链接？')&&act('ROTATE_INVITE')));
            }
        }
        list.scrollTop=tab==='聊天'?list.scrollHeight:offset;
    }
    function render() {
        launcher.textContent=state?'同听 '+state.members.length:'一起听';
        $('home').hidden=!!state;
        $('room').hidden=!state;
        $('recover').disabled=$('join').disabled=$('create').disabled=starting;
        const footer=$('footer');
        footer.replaceChildren();
        if (!state) {
            $('inherit').textContent=currentSongId?'从「'+song(currentSongId)+'」的当前进度开始。':'可以先建空房，进房后再点歌。';
            if (starting) footer.append(button('取消连接',()=>end()));
            return;
        }
        const s=state;
        $('track').replaceChildren(node('strong',s.song_id?song(s.song_id):'等待点歌'),
            node('small',(s.current?s.current.name+' 点播 · ':'')+modes[s.mode]+(s.next?' · 下一首 '+song(s.next.song_id):'')));
        const online=s.members.filter(m=>m.online).length;
        const voted=s.votes.includes(link.uid);
        const vote=button((voted?'已投票 ':'投票切歌 ')+s.votes.length+'/'+(Math.floor(online/2)+1),()=>act('VOTE'));
        vote.disabled=voted||!s.current;
        vote.hidden=s.preset==='radio'&&role()==='member';
        const allowed=s.rights.map(k=>rights[k]).join('、');
        $('access').textContent=presets[s.preset]+' · '+roles[role()]+' · '+(role()==='member'?(allowed?'可'+allowed:'仅收听'):'可控制全房播放');
        $('tools').replaceChildren(button(player.away?'重新同步':'暂时离开',()=>{
            player.away=!player.away;
            if (!player.away) {link.wake(); player.apply(state,true);}
            else player.align();
            render();
        }), vote, button('重新加载',()=>player.apply(state,true)));
        const play=button('',()=>$('toggle').click(),'primary');
        play.id='tg-play';
        $('track').append(play);
        $('tabs').replaceChildren(...['队列','成员','聊天','设置'].map(t=>button(t,()=>{tab=t;render(); $('list').scrollTop=t==='聊天'?$('list').scrollHeight:0;},tab===t?'primary':'')));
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
        const now=link.clock.now(), pos=target(state,now), actual=Math.round(audioPlayer.currentTime*1000);
        $('status').textContent=link.label+' · '+format(now-state.created_at_ms)+' · '+state.members.length+'/'+state.capacity+' 人';
        $('toggle').textContent=player.blocked?'开始收听':player.away?'回到房间':state.playing?'暂停':'播放';
        $('seek').disabled=!can('seek');
        $('toggle').disabled=!state.current||(!player.away&&!player.blocked&&!can('pause'));
        const play=$('play');
        play.hidden=$('toggle').disabled;
        if (play.textContent!==$('toggle').textContent) play.textContent=$('toggle').textContent;
        $('seek').max=state.current?.duration_ms||1;
        if (!dragging) $('seek').value=pos;
        $('time').textContent=format(pos)+' / '+format(Number($('seek').max));
        const debug=localStorage.getItem('together_debug')==='1';
        $('debug').hidden=!debug;
        if(debug) $('debug').textContent=JSON.stringify({
            connection:link.label,id:link.id,room:state.room_id,members:state.members.map(m=>[m.user_id,m.online]),
            server:Math.round(now),rtt:link.clock.rtt,offset:Math.round(now-Date.now()),song:state.song_id,
            target:Math.round(pos),actual,error:Math.round(actual-pos),revision:state.revision,
            queue_revision:state.queue_revision,buffering:player.loading||audioPlayer.readyState<3,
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
