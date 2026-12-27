import {RoomLink, target} from './together-sync.js';
import {RoomPlayer} from './together-player.js';

const modes = {loop:'列表循环',order:'顺序播放',shuffle:'随机播放',one:'单曲循环',turn:'轮流点歌'};
const presets = {host:'房主控制',shared:'共同听歌',radio:'私人电台'};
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
    sheet.href='/together.css?v=1';
    document.head.append(sheet);
    const launcher=button('一起听', () => open(!panel.hidden));
    launcher.id='tg-launch';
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
        <header><div><strong>一起听</strong><small id="tg-status">私人房间</small></div>
        <button id="tg-hide" aria-label="收起一起听">✕</button></header>
        <div id="tg-warn" role="status"></div>
        <section id="tg-home">
          <h3>创建房间</h3><div id="tg-create-options"></div>
          <button id="tg-create" class="primary">创建并进入</button>
          <h3>加入朋友的房间</h3>
          <input id="tg-code" autocomplete="off" placeholder="粘贴私密邀请链接或邀请码">
          <button id="tg-join">加入房间</button>
          <button id="tg-recover">恢复当前账号的房间</button>
        </section>
        <section id="tg-room" hidden>
          <div id="tg-track"></div><div id="tg-tools"></div>
          <nav id="tg-tabs"></nav>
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
    function warn(info) {
        $('warn').textContent=info;
        if (panel.hidden && info) showToast(info,true);
    }
    const player=new RoomPlayer(link.clock,warn);
    function open(hide=false) {
        panel.hidden=hide;
        if (!hide) render();
    }
    $('hide').onclick=()=>open(true);
    document.addEventListener('keydown',e=>{if (e.key==='Escape') open(true);});
    $('create-options').append(select(presets,preset,v=>preset=v),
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
        if (pair.length!==2 || !/^[a-f0-9]{20}$/.test(pair[0])) return warn('请粘贴完整邀请链接');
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
        sessionStorage.removeItem(key);
        player.restore(logout);
        $('status').textContent='私人房间';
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
            state=m.state;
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
    const can=r=>state && (state.members.find(m=>m.user_id===link.uid)?.role!=='member'||state.rights.includes(r));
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
        if (tab==='队列') {
            if (can('add')) {
                const input=node('input');
                input.placeholder='搜索曲库点歌';
                input.value=search;
                input.oninput=()=>{search=input.value; renderRows(); list.firstChild.focus();};
                list.append(input);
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
                if (!state.queue.length) list.append(node('p','还没有歌曲，去曲库挑一首吧。'));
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
                for(const [key,title] of Object.entries(rights))
                    list.append(check(title,state.rights.includes(key),on=>act('SETTINGS',{rights:on?[...state.rights,key]:state.rights.filter(x=>x!==key)})));
                list.append(check('允许聊天',state.chat,chat=>act('SETTINGS',{chat,rights:state.rights})),
                    button('撤销旧邀请并复制新链接',()=>act('ROTATE_INVITE')));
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
            if (starting) footer.append(button('取消连接',()=>end()));
            return;
        }
        const s=state;
        $('track').replaceChildren(node('strong',s.song_id?song(s.song_id):'等待点歌'),
            node('small',(s.current?s.current.name+' 点播 · ':'')+modes[s.mode]+(s.next?' · 下一首 '+song(s.next.song_id):'')));
        $('tools').replaceChildren(button(player.away?'重新同步':'暂时离开',()=>{
            player.away=!player.away;
            if (!player.away) {link.wake(); player.apply(state,true);}
            else player.align();
            render();
        }), button('投票切歌 '+s.votes.length,()=>act('VOTE')),button('重试',()=>player.apply(state,true)));
        $('tabs').replaceChildren(...['队列','成员','聊天','设置'].map(t=>button(t,()=>{tab=t;render();},tab===t?'primary':'')));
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
        $('toggle').disabled=!player.away&&!player.blocked&&!can('pause');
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
    } else if(sessionStorage.getItem(key)) start({type:'RESUME_ROOM',room_id:sessionStorage.getItem(key)});
    return {active:()=>!!state, act, mode, select:selectSong, logout:()=>end(true),
        ended:()=>{if(!player.loading && state?.playing && audioPlayer.ended) act('ENDED');}};
}
