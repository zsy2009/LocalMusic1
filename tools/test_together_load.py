"""Local-only room load checks. The two-hour clock is accelerated, not a wall-clock soak."""
import asyncio
import gc
import json
import os
import secrets
import socket
import statistics
import sys
import time
import tracemalloc
from contextlib import AsyncExitStack
from pathlib import Path

import uvicorn
from fastapi import FastAPI
from websockets.asyncio.client import connect

sys.path.insert(0, str(Path(__file__).resolve().parents[1]/"backend"))
os.environ["JWT_SECRET_KEY"] = secrets.token_hex(32)
from auth import create_access_token, decode_token
from test_together import TestDatabase
from together import Together
from together.rooms import Hub


async def receive(ws, kind):
    message = json.loads(await asyncio.wait_for(ws.recv(), 5))
    assert message["type"] == kind, message.get("code")
    return message


async def send(ws, kind, **kwargs):
    await ws.send(json.dumps(dict(type=kind, **kwargs)))


async def load():
    db = TestDatabase()
    api = Together(db.connect, lambda *args: None, lambda c, name, scope: {"UserID":int(name)}, decode_token)
    api.enabled = True
    api.stop_file = Path(__file__).parent / "test-only.disabled"
    api._catalog = lambda ids: {i:180000 for i in ids}
    app = FastAPI()
    app.include_router(api.router)
    sock = socket.socket()
    sock.bind(("127.0.0.1",0))
    url = f"ws://127.0.0.1:{sock.getsockname()[1]}/api/ws"
    server = uvicorn.Server(uvicorn.Config(app, proxy_headers=False, lifespan="off", log_level="error"))
    task = asyncio.create_task(server.serve(sockets=[sock]))
    samples = []
    try:
        while not server.started:
            await asyncio.sleep(.02)
        async with AsyncExitStack() as clients:
            async def login(i):
                ws = await clients.enter_async_context(connect(url, proxy=None))
                await send(ws,"AUTH",access_token=create_access_token({"sub":str(i)}))
                await receive(ws,"AUTH_SUCCESS")
                return ws

            peers = await asyncio.gather(*(login(i) for i in range(1,18)))
            assert api.connections.total == 17

            async def group(ws, number):
                host = ws[0]
                await send(host,"CREATE",songs=[number],playing=True,preset="shared")
                rid = (await receive(host,"STATE"))["state"]["room_id"]
                await send(host,"INVITE",room_id=rid,request_id="invite")
                token = (await receive(host,"INVITE"))["invite"]
                for i, other in enumerate(ws[1:],1):
                    await send(other,"JOIN",room_id=rid,invite=token)
                    await asyncio.gather(*(receive(w,"STATE") for w in ws[:i+1]))
                assert len(api.hub.rooms[rid].members)==len(ws)

                async def observe(w):
                    state = None
                    async with asyncio.timeout(5):
                        while True:
                            state = (await receive(w, "STATE"))["state"]
                            assert state["room_id"] == rid and state["song_id"] == number
                            if len(state["queue"]) == len(ws) + 1:
                                return state
                await asyncio.gather(*(send(w,"ADD",room_id=rid,song_id=number*100+i,request_id="add")
                                       for i,w in enumerate(ws)))
                results = await asyncio.gather(*(observe(w) for w in ws))
                assert all(state["queue"]==results[0]["queue"] for state in results)
                assert len(results[0]["queue"]) == len(ws)+1
                for n in range(6):
                    begin = time.perf_counter()
                    await send(host, "SEEK",room_id=rid,revision=results[0]["revision"],
                               position_ms=n*1000,request_id=f"seek{n}")
                    async def wait_seek(w, pos):
                        async with asyncio.timeout(5):
                            while True:
                                s = (await receive(w, "STATE"))["state"]
                                if s["position_ms"] == pos:
                                    return s
                    results = await asyncio.gather(*(wait_seek(w, n*1000) for w in ws))
                    assert all(s["position_ms"]==n*1000 for s in results)
                    samples.append(1000*(time.perf_counter()-begin))
                print(f"{len(ws)} clients: isolated broadcast, concurrent additions, six seeks OK")
                return rid
            groups = (peers[:2],peers[2:7],peers[7:])
            ids = await asyncio.gather(*(group(ws,n+1) for n,ws in enumerate(groups)))
            assert len(set(ids))==3
            await asyncio.sleep(1.1)
            for ws,rid in zip(groups,ids):
                await send(ws[0],"CLOSE",room_id=rid,request_id="close")
                await asyncio.gather(*(receive(w,"LEFT") for w in ws))
        async with asyncio.timeout(4):
            while api.connections.total:
                await asyncio.sleep(.01)
        assert not api.hub.rooms and not api.hub.devices and not api.hub.users and not api.outputs
        print("17 connections cleaned. Loopback command to all peers ms: median %.2f max %.2f" %
              (statistics.median(samples),max(samples)))
    finally:
        server.should_exit = True
        await task


def simulated():
    now = 10000
    hub = Hub(lambda *args, **kwargs: None, lambda: now)
    # 1. Use radio preset for continuous 2-hour loop drift verification
    hub.command("1", 1, ("A", ""), dict(type="CREATE", songs=[1, 2], playing=True, preset="radio"),
                {1: 181023, 2: 181023})
    room = hub.users[1]
    tracemalloc.start()
    sizes = []
    for i in range(2200):
        hub.command("2", 2, ("B", ""), dict(type="JOIN", room_id=room.id, invite=room.invite))
        hub.command("2", 2, ("B", ""), dict(type="LEAVE", room_id=room.id))
        if i in (199, 1199, 2199):
            gc.collect()
            sizes.append(tracemalloc.get_traced_memory()[0])
    tracemalloc.stop()
    assert len(hub.devices) == len(hub.users) == len(room.members) == 1
    assert len(room.events) <= 40 and sizes[-1] - sizes[0] < 65536
    print("2200 join/leave cycles; traced bytes after 200,1200,2200:", sizes)

    # Clear initial 1500ms prebuffer, then measure 2h of continuous playback across natural track transitions
    track_len = 181023
    prebuffer = 1500
    for _ in range(6):  # 1500ms
        now += 250
        hub.sweep()
    assert room.player.playing and room.player.progress(now) == 0
    total_ms = 7200000
    for _ in range(total_ms // 250):
        now += 250
        hub.sweep()
    # Account for each natural track transition's 1500ms prebuffer in legacy mode
    cycle = track_len + prebuffer
    expected = min(track_len, total_ms % cycle)
    assert abs(room.player.progress(now) - expected) <= 250, (room.player.progress(now), expected)
    print("2h simulated (radio preset, 250ms ticks): progress=%dms expected=%dms (no accumulated drift)" %
          (room.player.progress(now), expected))

    # 2. Request-queue (host preset) 200-song queue drain-to-waiting + refill check
    hub2 = Hub(lambda *args, **kwargs: None, lambda: now)
    catalog200 = {i: 60000 for i in range(1, 201)}
    hub2.command("1", 1, ("A", ""), dict(type="CREATE", songs=list(range(1, 201)), playing=True, preset="host",
                                         supports_ready=True), catalog200)
    r2 = hub2.users[1]
    assert len(r2.player.queue) == 200
    hub2.command("1", 1, ("A", ""), dict(type="CLEAR", room_id=r2.id, request_id="clr",
                                         queue_revision=r2.player.queue_revision))
    st_wait = r2.player.state(now)
    assert st_wait["playback_phase"] == "WAITING" and st_wait["current"] is None and not st_wait["playing"]
    hub2.command("1", 1, ("A", ""), dict(type="ADD", room_id=r2.id, request_id="refill", song_id=1), catalog200)
    st_refill = r2.player.state(now)
    assert st_refill["playback_phase"] == "PREPARING" and st_refill["song_id"] == 1
    print("200-song request queue + drain-to-waiting + refill OK")


if __name__ == "__main__":
    simulated()
    asyncio.run(load())
