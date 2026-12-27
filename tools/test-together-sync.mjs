import assert from 'node:assert/strict';
import {SyncClock, correction, target} from '../frontend/together-sync.js';
const clock = new SyncClock();
for (const [a,b,c] of [[0,10020,40],[100,10119,140],[200,10220,240],[300,11900,2850]])
    clock.sample(a,b,c);
assert.equal(clock.offset,10000);
assert.equal(clock.rtt,40);
const room = {current:{duration_ms:10000000}, playing:true, position_ms:500, updated_at_ms:10000, playback_rate:1};
let actual = 0, peak = 0, seeks = 0;
for(let elapsed=0; elapsed<=7200000; elapsed+=500) {
    const desired = target(room, elapsed+clock.offset);
    const {factor,seek} = correction(desired-actual,true,true,elapsed===0);
    if (seek) { actual=desired; seeks++; }
    peak=Math.max(peak,Math.abs(actual-desired));
    actual+=500*factor*1.0006;
}
assert.ok(peak < 110);
assert.equal(seeks,1);
assert.equal(target({...room,playing:false},7654321),500);
assert.equal(correction(310,true,false,false).seek,true);
assert.equal(correction(1200,true,true,false).seek,true);
console.log('2h virtual timeline, 600 ppm drift, peak ms:',peak,'seeks:',seeks);
