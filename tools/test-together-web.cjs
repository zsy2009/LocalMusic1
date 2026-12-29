const {chromium} = require('playwright');
const assert = require('node:assert/strict');
const origin = process.argv[2];

(async () => {
    const browser = await chromium.launch({channel:'chrome', headless:true, args:['--autoplay-policy=no-user-gesture-required']});
    try {
        const errors=[];
        async function client(name,width) {
            const context = await browser.newContext({viewport:{width,height:800}, serviceWorkers:'block',permissions:['clipboard-read','clipboard-write']});
            await context.route('**/*',route=>route.request().url().startsWith(origin+'/')?route.continue():route.abort());
            const page=await context.newPage();
            page.setDefaultTimeout(12000);
            page.on('websocket',ws=>ws.on('framereceived',({payload})=>{
                const m=JSON.parse(payload);
                if(m.type!=='PONG') console.log(name,m.type,m.code||'',m.state?.seq,m.state?.song_id,m.state?.playing,m.state?.position_ms);
            }));
            page.on('pageerror',e=>errors.push(e.message));
            page.on('dialog',d=>d.accept());
            const {access}=await (await context.request.get(origin+'/test-login/'+name)).json();
            await page.addInitScript(t=>localStorage.setItem('musiccloud_token',t),access);
            await page.goto(origin);
            await page.locator('#tg-launch').click();
            return page;
        }
        if (process.env.TOGETHER_BRIDGE) {
            const page=await client('carol',1320);
            await page.locator('#tg-create-options select').selectOption('shared');
            await page.locator('#tg-create-options input').check();
            await page.locator('#tg-create').click();
            await page.getByText('复制邀请',{exact:true}).click();
            await page.waitForFunction(()=>document.querySelector('#tg-warn').textContent.includes('已复制'));
            const url=await page.evaluate(()=>navigator.clipboard.readText());
            require('fs').writeFileSync(process.env.TOGETHER_BRIDGE,url.split('#together=')[1]);
            await page.getByText('聊天',{exact:true}).click();
            await page.locator('#tg-list').getByText('JVM_OK').waitFor({timeout:240000});
            assert.equal(await page.locator('#tg-track strong').textContent(),'Track 2');
            await page.waitForFunction(()=>document.querySelector('audio').paused &&
                Math.abs(document.querySelector('audio').currentTime-18.4)<0.3 &&
                document.querySelector('#tg-toggle').textContent==='播放');
            await page.click('#tg-toggle');
            await page.waitForFunction(()=>!document.querySelector('audio').paused);
            await page.waitForTimeout(1000);
            assert.deepEqual(errors,[]);
            console.log('PASS: Chrome saw two Android protocol clients, NEXT, SEEK, reconnect, chat and sent RESUME');
            return;
        }
        const a=await client('alice',1320);
        const b=await client('bob',390);
        async function preview(page, name) {
            const panel=page.locator('#tg-panel');
            assert.ok(await panel.evaluate(el=>el.scrollWidth<=el.clientWidth+1));
            if (process.env.TG_PREVIEW) await panel.screenshot({path:require('path').join(process.env.TG_PREVIEW,name+'.png')});
        }
        await preview(a,'desktop');
        await preview(b,'mobile');
        await b.click('#tg-help');
        await b.locator('#tg-guide').getByText('点歌和切歌').waitFor();
        assert.ok(await b.locator('#tg-home').isHidden());
        await preview(b,'guide');
        await b.keyboard.press('Escape');
        await a.locator('#tg-create-options select').selectOption('radio');
        assert.match(await a.locator('#tg-create-options small').textContent(),/不能点歌/);
        await a.locator('#tg-create-options select').selectOption('host');
        await a.locator('#tg-create-options input').check();
        await a.locator('#tg-create').click();
        await a.getByText('复制邀请',{exact:true}).click();
        await a.waitForFunction(()=>document.querySelector('#tg-warn').textContent.includes('已复制'));
        const url=await a.evaluate(()=>navigator.clipboard.readText());
        await a.locator('#tg-toggle').click();
        await a.waitForFunction(()=>document.querySelector('audio').currentTime>1);
        await a.fill('#tg-search','Tra');
        assert.ok(await a.locator('#tg-search').evaluate(el=>el===document.activeElement));
        await a.fill('#tg-search','');
        await b.fill('#tg-code',url);
        await b.click('#tg-join');
        await b.waitForFunction(()=>document.querySelector('#tg-track').textContent.includes('Track 1')&&!document.querySelector('audio').paused);
        await b.waitForTimeout(3500);
        const times=await Promise.all([a,b].map(p=>p.evaluate(()=> Date.now()-document.querySelector('audio').currentTime*1000)));
        const delta=Math.abs(times[0]-times[1]);
        console.log('Two browser timeline delta (ms)',Math.round(delta));
        assert.ok(delta<200);
        await preview(b,'room');
        assert.match(await b.locator('#tg-access').textContent(),/成员.*点歌/);
        assert.ok(await b.locator('#tg-toggle').isDisabled());
        const cancel=page=>page.locator('#tg-list').getByRole('button',{name:'取消点歌'});
        assert.equal(await cancel(b).count(),0);
        const originalCount=await cancel(a).count();
        await b.fill('#tg-search','Track 3');
        await b.locator('#tg-list').getByRole('button',{name:'点歌',exact:true}).click();
        // P1-05: Track 3 is already in Alice's imported queue -> duplicate reminder pops up!
        await b.locator('#tg-prompt').getByText('这首歌已经在队列中').waitFor();
        await b.locator('#tg-prompt').getByRole('button',{name:'仍然点歌'}).click();
        await cancel(b).first().waitFor();
        assert.equal(await cancel(b).count(),1);
        await cancel(a).nth(originalCount).waitFor();
        await cancel(b).first().click();
        await cancel(a).nth(originalCount).waitFor({state:'detached'});
        await cancel(b).first().waitFor({state:'detached'});
        await b.click('#tg-help');
        await b.click('#tg-back');
        await b.getByText('聊天',{exact:true}).click();
        await b.fill('#tg-text','草稿保留验证');
        await b.getByText('成员',{exact:true}).click();
        await b.getByText('聊天',{exact:true}).click();
        assert.equal(await b.inputValue('#tg-text'),'草稿保留验证');
        await b.fill('#tg-text','<b>Hello</b>');
        await b.press('#tg-text','Enter');
        await a.getByText('聊天',{exact:true}).click();
        await a.locator('#tg-list').getByText('<b>Hello</b>').waitFor();
        assert.equal(await a.locator('#tg-list b').count(),0);
        for (const page of [a,b]) await page.evaluate(()=>{
            const audio=document.querySelector('audio');
            audio.addEventListener('playing',()=>{
                window.trackStart={when:Date.now(),position:audio.currentTime};
            }, {once:true});
        });
        const requested=await a.evaluate(()=>{const now=Date.now(); window.together.act('NEXT'); return now;});
        await b.waitForFunction(()=>document.querySelector('#tg-track strong').textContent==='Track 2');
        const starts=await Promise.all([a,b].map(async page=>{
            await page.waitForFunction(()=>window.trackStart);
            return page.evaluate(()=>window.trackStart);
        }));
        console.log('Smart unified start delays (ms)', starts.map(s=>s.when-requested), 'positions (s)',starts.map(s=>s.position));
        assert.ok(starts.every(s=>s.when-requested>=450 && s.when-requested<2400 && s.position<0.2));
        assert.ok(Math.abs(starts[0].when-starts[1].when)<200);
        await a.locator('#tg-toggle').click();
        await b.waitForFunction(()=>document.querySelector('audio').paused);
        await a.evaluate(()=>window.together.act('SEEK',{position_ms:12750}));
        await b.waitForFunction(()=>Math.abs(document.querySelector('audio').currentTime-12.75)<0.15);
        await b.reload();
        await b.waitForFunction(()=>window.together?.active() && Math.abs(document.querySelector('audio').currentTime-12.75)<0.15);
        assert.equal(await b.locator('audio').evaluate(el=>el.paused),true);
        await b.click('#tg-launch');
        // Verify P0-05 waiting-for-song-requests state when queue drains
        await a.getByText('队列',{exact:true}).click();
        await a.evaluate(()=>window.together.act('CLEAR'));
        await a.waitForFunction(()=>document.querySelector('#tg-track').textContent.includes('大家点的歌已播完'));
        await b.waitForFunction(()=>document.querySelector('#tg-track').textContent.includes('大家点的歌已播完'));
        // Round 3 regression: away -> resync during WAITING must include returning member on queue refill
        await b.locator('#tg-tools').getByText('暂时离开',{exact:true}).click();
        await b.locator('#tg-tools').getByText('重新同步',{exact:true}).click();
        await b.locator('#tg-tools').getByText('暂时离开',{exact:true}).waitFor();
        await a.waitForTimeout(300);
        const delayHandler = async route => {
            if (!route.request().url().startsWith(origin+'/')) return route.abort();
            await new Promise(r => setTimeout(r, 1200));
            await route.continue();
        };
        await b.route('**/api/stream/2**', delayHandler);
        for (const page of [a,b]) await page.evaluate(()=>{
            window.refillStart = null;
            const audio = document.querySelector('audio');
            audio.addEventListener('playing', ()=>{
                if (!window.refillStart) window.refillStart = {when: Date.now(), position: audio.currentTime};
            }, {once:true});
        });
        await a.evaluate(()=>window.together.act('ADD', {song_id: 2}));
        const refillStarts = await Promise.all([a,b].map(async page => {
            await page.waitForFunction(()=>window.refillStart);
            return page.evaluate(()=>window.refillStart);
        }));
        await b.unroute('**/api/stream/2**', delayHandler);
        assert.ok(Math.abs(refillStarts[0].when - refillStarts[1].when) < 500, 'returning member missed queue refill');
        assert.ok(refillStarts.every(s => s.position < 0.2), 'returning member missed track intro');
        await b.getByText('退出',{exact:true}).click();
        await b.waitForFunction(()=>!window.together.active() && document.querySelector('audio').src.includes('/stream/1?'));
        await a.getByText('解散',{exact:true}).click();
        await a.waitForFunction(()=>!window.together.active());
        await a.waitForFunction(()=>document.querySelector('audio').src.includes('/stream/1?'));
        await a.click('#tg-hide');
        await a.click('#btn-next');
        await a.waitForFunction(()=>document.querySelector('audio').src.includes('/stream/2?'));
        assert.deepEqual(errors,[]);
        console.log('PASS desktop + mobile layout, play, late join, chat text, next, pause, leave and restore');
    } finally { await browser.close(); }
})().catch(e=>{console.error(e.stack?.split('\n').filter(s=>!s.includes('together=')).join('\n'));process.exitCode=1;});
