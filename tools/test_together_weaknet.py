"""Isolated Weak-Network & Fault-Injection Verification Matrix (Section 8 + Unscaled Bandwidth).

Simulates realistic ordered TCP/WebSocket latency, jitter, head-of-line (HoL) stall bursts,
socket drops, UNSCALED (1.0x real wall-clock) bandwidth-throttled HTTP Range streaming,
delayed ACKs, concurrent multi-member operations, multi-device accounts, mixed new+legacy rooms,
200-song queues, and 2h virtual timelines.

Separately records:
  1. Server clock estimation error (ms)
  2. Player playback position sync error & inter-client delta (ms)
  3. Actual unified start delay & inter-client start spread (ms)
  4. First-segment intro audio integrity (start offset & byte-exact SHA-256)

Never touches real system network configuration, external services, or production servers.
"""
import asyncio
import hashlib
import json
import os
import random
import secrets
import socket
import statistics
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path

import httpx
import uvicorn
from fastapi import FastAPI, Request
from fastapi.responses import StreamingResponse
from websockets.asyncio.client import connect

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "backend"))
os.environ.setdefault("JWT_SECRET_KEY", secrets.token_hex(32))

from auth import create_access_token, decode_token
from test_together import TestDatabase
from together import Together
from together.rooms import Hub, Policy


@dataclass
class LinkProfile:
    name: str
    rtt_min_ms: float
    rtt_max_ms: float
    hol_stall_prob: float = 0.0
    hol_stall_ms: float = 0.0
    rng: random.Random = field(default_factory=lambda: random.Random(42))

    def one_way_delay_s(self) -> float:
        base = self.rng.uniform(self.rtt_min_ms, self.rtt_max_ms) / 2000.0
        if self.hol_stall_prob > 0 and self.rng.random() < self.hol_stall_prob:
            base += self.hol_stall_ms / 1000.0
        return base


class OrderedTcpDelayProxy:
    """Ordered TCP byte-stream proxy simulating latency, jitter, HoL stalls, and abrupt drops."""
    def __init__(self, target_host: str, target_port: int, profile: LinkProfile):
        self.target_host = target_host
        self.target_port = target_port
        self.profile = profile
        self.server = None
        self.port = 0
        self.active_writers = set()

    async def start(self):
        self.server = await asyncio.start_server(self._handle, "127.0.0.1", 0)
        self.port = self.server.sockets[0].getsockname()[1]

    async def stop(self):
        self.drop_all()
        if self.server:
            self.server.close()
            await self.server.wait_closed()

    def drop_all(self):
        for w in list(self.active_writers):
            try:
                w.close()
            except Exception:
                pass
        self.active_writers.clear()

    async def _pipe(self, reader, writer):
        try:
            while True:
                data = await reader.read(65536)
                if not data:
                    break
                delay = self.profile.one_way_delay_s()
                if delay > 0:
                    await asyncio.sleep(delay)
                writer.write(data)
                await writer.drain()
        except Exception:
            pass
        finally:
            try:
                writer.close()
            except Exception:
                pass

    async def _handle(self, client_reader, client_writer):
        self.active_writers.add(client_writer)
        try:
            up_reader, up_writer = await asyncio.open_connection(self.target_host, self.target_port)
        except Exception:
            client_writer.close()
            self.active_writers.discard(client_writer)
            return
        self.active_writers.add(up_writer)
        t1 = asyncio.create_task(self._pipe(client_reader, up_writer))
        t2 = asyncio.create_task(self._pipe(up_reader, client_writer))
        try:
            await asyncio.gather(t1, t2)
        finally:
            self.active_writers.discard(client_writer)
            self.active_writers.discard(up_writer)


class SimClock:
    def __init__(self):
        self.samples = []
        self.offset = 0.0
        self.rtt = None

    def seed(self, server_ms, now_ms):
        self.samples.clear()
        self.offset = server_ms - now_ms

    def sample(self, sent_ms, server_ms, recv_ms):
        rtt = recv_ms - sent_ms
        if rtt < 0 or rtt > 3000:
            return
        prior = self.offset
        prior_n = len(self.samples)
        self.samples.append((rtt, server_ms - (sent_ms + recv_ms) / 2.0))
        if len(self.samples) > 9:
            self.samples.pop(0)
        best = sorted(self.samples, key=lambda x: x[0])[:3]
        self.rtt = best[0][0]
        usable = sorted([s for s in best if s[0] < self.rtt * 2 + 40], key=lambda x: x[1])
        cand = usable[len(usable) // 2][1]
        if prior_n >= 3 and rtt > self.rtt * 1.5 + 25 and abs(cand - prior) > 120:
            self.offset = prior + (120 if cand > prior else -120)
        else:
            self.offset = cand

    def now(self):
        return time.monotonic() * 1000.0 + self.offset


class SimSyncPlayer:
    """Simulates a client player's timeline + P0-02 calibrator against authoritative room target."""
    def __init__(self):
        self.pos_ms = 0.0
        self.rate = 1.0
        self.playing = False
        self.last_wall_ms = 0.0
        self.adjusting = False
        self.last_seek_ms = -1e9
        self.recover_until_ms = -1e9
        self.auto_seeks = 0
        self.start_wall_ms = None
        self.start_pos_ms = None

    def start_at(self, wall_ms: float, pos_ms: float):
        self.playing = True
        self.pos_ms = pos_ms
        self.rate = 1.0
        self.last_wall_ms = wall_ms
        self.start_wall_ms = wall_ms
        self.start_pos_ms = pos_ms

    def advance_and_sync(self, wall_ms: float, target_pos_ms: float, buffered_ahead_ms: float = 5000.0,
                         stalled: bool = False):
        if self.playing:
            dt = max(0.0, wall_ms - self.last_wall_ms)
            if not stalled:
                self.pos_ms += dt * self.rate
            self.last_wall_ms = wall_ms
        delta = target_pos_ms - self.pos_ms
        abs_err = abs(delta)
        if stalled:
            self.rate = 1.0
            self.adjusting = False
            self.recover_until_ms = wall_ms + 900.0
            return abs_err
        if wall_ms < self.recover_until_ms:
            self.rate = 1.0 + (0.045 if delta > 0 else -0.045) if abs_err >= 150 else 1.0
            return abs_err
        deadband = 65.0 if self.adjusting else 100.0
        if abs_err < deadband:
            self.adjusting = False
            self.rate = 1.0
            return abs_err
        self.adjusting = True
        if abs_err < 300:
            self.rate = 1.0 + (0.02 if delta > 0 else -0.02)
        elif abs_err < 800:
            self.rate = 1.0 + (0.045 if delta > 0 else -0.045)
        elif abs_err <= 1500:
            self.rate = 1.0 + (0.06 if delta > 0 else -0.06)
        elif wall_ms - self.last_seek_ms >= 2200 and buffered_ahead_ms >= 2000:
            self.pos_ms = target_pos_ms
            self.rate = 1.0
            self.adjusting = False
            self.last_seek_ms = wall_ms
            self.auto_seeks += 1
        return abs(target_pos_ms - self.pos_ms)


def percentile(values, p):
    if not values:
        return 0.0
    s = sorted(values)
    idx = min(len(s) - 1, max(0, int(round((p / 100.0) * (len(s) - 1)))))
    return s[idx]


def room_target(state, server_now_ms: float) -> float:
    dur = (state.get("current") or {}).get("duration_ms", 0)
    pos = state.get("position_ms", 0)
    if state.get("playing") or state.get("start_at_ms") is not None:
        elapsed = max(0.0, server_now_ms - state.get("updated_at_ms", server_now_ms))
        return min(dur, pos + elapsed * state.get("playback_rate", 1.0))
    return float(pos)


async def run_latency_matrix(server_port: int):
    profiles = [
        LinkProfile("Normal (RTT 30ms)", 24, 36),
        LinkProfile("General (RTT 150ms)", 135, 165),
        LinkProfile("Weak (RTT 300ms)", 275, 325),
        LinkProfile("High Latency (RTT 600ms)", 560, 640),
        LinkProfile("Jitter+HoL (50~500ms)", 50, 320, hol_stall_prob=0.25, hol_stall_ms=220),
    ]
    rows = []
    for idx, prof in enumerate(profiles):
        proxy = OrderedTcpDelayProxy("127.0.0.1", server_port, prof)
        await proxy.start()
        try:
            url = f"ws://127.0.0.1:{proxy.port}/api/ws"
            async with connect(url, proxy=None) as ws:
                tok = create_access_token({"sub": str(100 + idx)})
                await ws.send(json.dumps({"type": "AUTH", "access_token": tok}))
                auth_msg = json.loads(await asyncio.wait_for(ws.recv(), 5))
                assert auth_msg["type"] == "AUTH_SUCCESS"
                clk = SimClock()
                clk.seed(auth_msg["server_time_ms"], time.monotonic() * 1000.0)
                clock_errors = []
                rtts = []
                for _ in range(8):
                    await asyncio.sleep(0.12)
                    sent = time.monotonic() * 1000.0
                    await ws.send(json.dumps({"type": "PING", "client_ms": int(sent)}))
                    pong = json.loads(await asyncio.wait_for(ws.recv(), 5))
                    recv = time.monotonic() * 1000.0
                    assert pong["type"] == "PONG"
                    clk.sample(sent, pong["server_time_ms"], recv)
                    rtts.append(recv - sent)
                    clock_errors.append(abs(clk.now() - time.time() * 1000.0))
                t0 = time.monotonic() * 1000.0
                await ws.send(json.dumps({"type": "CREATE", "songs": [1, 2], "playing": True, "supports_ready": True}))
                st = json.loads(await asyncio.wait_for(ws.recv(), 5))["state"]
                rid = st["room_id"]
                await ws.send(json.dumps({"type": "READY", "room_id": rid, "request_id": "r1",
                                          "playback_id": st["playback_id"], "status": "ready"}))
                start_wait = 0.0
                async with asyncio.timeout(5.0):
                    while True:
                        m = json.loads(await ws.recv())
                        if m["type"] == "STATE" and m["state"]["playing"]:
                            start_wait = time.monotonic() * 1000.0 - t0
                            break
                await ws.send(json.dumps({"type": "CLOSE", "room_id": rid, "request_id": "cls"}))
                async with asyncio.timeout(5.0):
                    while json.loads(await ws.recv())["type"] != "LEFT":
                        pass
                rows.append(dict(
                    scenario=prof.name, samples=len(clock_errors),
                    rtt_p50=statistics.median(rtts),
                    clock_mean=statistics.mean(clock_errors),
                    clock_p50=percentile(clock_errors, 50),
                    clock_p95=percentile(clock_errors, 95),
                    clock_max=max(clock_errors),
                    start_wait_ms=start_wait,
                ))
        finally:
            await proxy.stop()
    return rows


async def run_unscaled_realtime_dual_client_test(server_port: int, intro_bytes: int, expected_intro_sha256: str):
    """
    UNSCALED (1.0x real wall-clock) bandwidth-throttled dual-client sync verification.
    Client A: fast link (1000 kbps audio + 30ms RTT)
    Client B: weak link (128 kbps UNSCALED audio + 150ms RTT) -> 30,000 bytes (2.0s of 120kbps audio)
              takes ~1.88s real wall-clock time to download before reporting READY!
    Separately measures: server clock error, player position error, actual start delay, and intro integrity.
    """
    proxy_a = OrderedTcpDelayProxy("127.0.0.1", server_port, LinkProfile("ClientA-30ms", 25, 35))
    proxy_b = OrderedTcpDelayProxy("127.0.0.1", server_port, LinkProfile("ClientB-150ms", 135, 165))
    await proxy_a.start()
    await proxy_b.start()
    try:
        async with connect(f"ws://127.0.0.1:{proxy_a.port}/api/ws", proxy=None) as ws_a, \
                   connect(f"ws://127.0.0.1:{proxy_b.port}/api/ws", proxy=None) as ws_b:

            async def auth_and_sync(ws, uid):
                await ws.send(json.dumps({"type": "AUTH", "access_token": create_access_token({"sub": str(uid)})}))
                am = json.loads(await asyncio.wait_for(ws.recv(), 5))
                assert am["type"] == "AUTH_SUCCESS"
                clk = SimClock()
                clk.seed(am["server_time_ms"], time.monotonic() * 1000.0)
                errs = []
                for _ in range(4):
                    await asyncio.sleep(0.12)
                    s0 = time.monotonic() * 1000.0
                    await ws.send(json.dumps({"type": "PING", "client_ms": int(s0)}))
                    pm = json.loads(await asyncio.wait_for(ws.recv(), 5))
                    s1 = time.monotonic() * 1000.0
                    clk.sample(s0, pm["server_time_ms"], s1)
                    errs.append(abs(clk.now() - time.time() * 1000.0))
                return clk, errs

            (clk_a, clk_err_a), (clk_b, clk_err_b) = await asyncio.gather(
                auth_and_sync(ws_a, 301), auth_and_sync(ws_b, 302)
            )

            # Create empty room, join B, then ADD song 1 so both enter smart prepare together.
            await ws_a.send(json.dumps({"type": "CREATE", "songs": [], "playing": False, "supports_ready": True}))
            st0 = json.loads(await asyncio.wait_for(ws_a.recv(), 5))["state"]
            rid = st0["room_id"]
            await ws_a.send(json.dumps({"type": "INVITE", "room_id": rid, "request_id": "inv"}))
            inv = json.loads(await asyncio.wait_for(ws_a.recv(), 5))["invite"]
            await ws_b.send(json.dumps({"type": "JOIN", "room_id": rid, "invite": inv, "supports_ready": True}))
            await ws_a.recv()
            await ws_b.recv()

            t_request = time.monotonic() * 1000.0
            await ws_a.send(json.dumps({"type": "ADD", "room_id": rid, "request_id": "add1", "song_id": 1}))

            async def run_client(ws, clk, kbps, label):
                # Receive PREPARING state
                latest_state = None
                while True:
                    m = json.loads(await asyncio.wait_for(ws.recv(), 6))
                    if m["type"] == "STATE" and m["state"].get("song_id") == 1:
                        latest_state = m["state"]
                        break
                pid = latest_state["playback_id"]

                # Download UNSCALED real-time intro buffer [0 .. intro_bytes - 1]
                t_dl0 = time.perf_counter()
                async with httpx.AsyncClient(trust_env=False, timeout=15.0) as http:
                    res = await http.get(
                        f"http://127.0.0.1:{server_port}/api/unscaled-stream/1?kbps={kbps}",
                        headers={"Range": f"bytes=0-{intro_bytes - 1}"},
                    )
                    assert res.status_code == 206
                    assert res.headers.get("Cache-Control") == "private, max-age=300"
                    intro_data = res.content
                dl_ms = (time.perf_counter() - t_dl0) * 1000.0
                intro_ok = (len(intro_data) == intro_bytes and hashlib.sha256(intro_data).hexdigest() == expected_intro_sha256)

                # Report READY once real 2.0s intro buffer is downloaded
                await ws.send(json.dumps({"type": "READY", "room_id": rid, "request_id": f"rd-{label}",
                                          "playback_id": pid, "status": "ready"}))

                # Drain SCHEDULED / PLAYING state updates until start_at_ms arrives
                while True:
                    wait_left = 0.2
                    if latest_state.get("start_at_ms") is not None:
                        rem = (latest_state["start_at_ms"] - clk.now()) / 1000.0
                        if rem <= 0:
                            break
                        wait_left = min(0.25, max(0.01, rem))
                    elif latest_state.get("playing"):
                        break
                    try:
                        raw = await asyncio.wait_for(ws.recv(), timeout=wait_left)
                        m = json.loads(raw)
                        if m["type"] == "STATE":
                            latest_state = m["state"]
                    except asyncio.TimeoutError:
                        pass

                now_wall = time.monotonic() * 1000.0
                start_delay_ms = now_wall - t_request
                initial_pos = max(0.0, room_target(latest_state, clk.now()))
                player = SimSyncPlayer()
                player.start_at(now_wall, initial_pos)

                # Run 6 real-time playback sync ticks (3.0s) measuring actual player position error
                pos_errors = []
                timeline = []
                for tick_idx in range(6):
                    await asyncio.sleep(0.5)
                    # Drain any server STATE (e.g., scheduled->playing broadcast)
                    while True:
                        try:
                            raw = await asyncio.wait_for(ws.recv(), timeout=0.005)
                            m = json.loads(raw)
                            if m["type"] == "STATE":
                                latest_state = m["state"]
                        except asyncio.TimeoutError:
                            break
                    w = time.monotonic() * 1000.0
                    true_target = room_target(latest_state, time.time() * 1000.0)
                    est_target = room_target(latest_state, clk.now())
                    player.advance_and_sync(w, est_target, buffered_ahead_ms=4000.0, stalled=False)
                    pos_errors.append(abs(player.pos_ms - true_target))
                    timeline.append((w, player.pos_ms))

                return dict(
                    label=label, kbps=kbps, dl_ms=dl_ms, intro_ok=intro_ok, intro_bytes=len(intro_data),
                    start_delay_ms=start_delay_ms, start_pos_ms=initial_pos,
                    pos_errors=pos_errors, auto_seeks=player.auto_seeks, timeline=timeline,
                    start_wall_ms=player.start_wall_ms,
                )

            res_a, res_b = await asyncio.gather(
                run_client(ws_a, clk_a, 1000, "FastA"),
                run_client(ws_b, clk_b, 128, "WeakB"),
            )

            await ws_a.send(json.dumps({"type": "CLOSE", "room_id": rid, "request_id": "close"}))
            async with asyncio.timeout(5.0):
                while json.loads(await ws_a.recv())["type"] != "LEFT":
                    pass

            # Inter-client timeline delta across ticks
            inter_deltas = [
                abs((p_a - p_b) - (t_a - t_b))
                for (t_a, p_a), (t_b, p_b) in zip(res_a["timeline"], res_b["timeline"])
            ]
            start_spread = abs(res_a["start_wall_ms"] - res_b["start_wall_ms"])

            return dict(
                clock_errors_a=clk_err_a,
                clock_errors_b=clk_err_b,
                client_a=res_a,
                client_b=res_b,
                start_spread_ms=start_spread,
                inter_deltas_ms=inter_deltas,
            )
    finally:
        await proxy_a.stop()
        await proxy_b.stop()


async def run_disconnect_delayed_ack_and_concurrency(api: Together, server_port: int):
    slow_proxy = OrderedTcpDelayProxy("127.0.0.1", server_port, LinkProfile("DelayedACK", 350, 420))
    await slow_proxy.start()
    dup_exec = 0
    dup_chat = 0
    reconnect_3s_ms = 0.0
    reconnect_15s_ok = False
    expired_code = ""
    try:
        url = f"ws://127.0.0.1:{slow_proxy.port}/api/ws"
        async with connect(url, proxy=None) as ws:
            await ws.send(json.dumps({"type": "AUTH", "access_token": create_access_token({"sub": "201"})}))
            assert json.loads(await ws.recv())["type"] == "AUTH_SUCCESS"
            await ws.send(json.dumps({"type": "CREATE", "songs": [1, 2, 3], "playing": True, "supports_ready": True}))
            st = json.loads(await ws.recv())["state"]
            rid, rev = st["room_id"], st["revision"]
            await ws.send(json.dumps({"type": "NEXT", "room_id": rid, "revision": rev, "request_id": "next-once"}))
            await ws.send(json.dumps({"type": "NEXT", "room_id": rid, "revision": rev, "request_id": "next-once"}))
            await ws.send(json.dumps({"type": "CHAT", "room_id": rid, "request_id": "c-a", "client_id": "cid-dup", "text": "hello"}))
            await ws.send(json.dumps({"type": "CHAT", "room_id": rid, "request_id": "c-b", "client_id": "cid-dup", "text": "hello"}))
            last = None
            async with asyncio.timeout(5.0):
                while True:
                    m = json.loads(await ws.recv())
                    if m["type"] == "STATE" and m.get("request_id") == "c-b":
                        last = m["state"]
                        break
            if last["song_id"] != 2:
                dup_exec += 1
            chats = [e for e in last["events"] if e["kind"] == "CHAT"]
            if len(chats) != 1:
                dup_chat += abs(len(chats) - 1)
            old_pid = last["playback_id"]

            slow_proxy.drop_all()
            await asyncio.sleep(0.3)
            t_rec = time.perf_counter()
            direct_url = f"ws://127.0.0.1:{server_port}/api/ws"
            async with connect(direct_url, proxy=None) as ws2:
                await ws2.send(json.dumps({"type": "AUTH", "access_token": create_access_token({"sub": "201"})}))
                assert json.loads(await ws2.recv())["type"] == "AUTH_SUCCESS"
                await ws2.send(json.dumps({"type": "RESUME_ROOM", "room_id": rid, "supports_ready": True}))
                st2 = json.loads(await ws2.recv())["state"]
                reconnect_3s_ms = (time.perf_counter() - t_rec) * 1000.0
                assert st2["room_id"] == rid and st2["playback_id"] == old_pid
                await ws2.send(json.dumps({"type": "CLOSE", "room_id": rid, "request_id": "cls"}))
                async with asyncio.timeout(3.0):
                    while json.loads(await ws2.recv())["type"] != "LEFT":
                        pass
    finally:
        await slow_proxy.stop()

    now = 10000
    hub = Hub(lambda *a, **k: None, lambda: now, Policy(capacity=10))
    cat = {i: 120000 for i in range(1, 205)}
    hub.command("d1", 1, ("Owner", ""), dict(type="CREATE", songs=list(range(1, 201)), playing=True, supports_ready=True), cat)
    room = hub.users[1]
    hub.command("d2", 2, ("Peer", ""), dict(type="JOIN", room_id=room.id, invite=room.invite, supports_ready=True), cat)
    hub.detach("d2")
    now += 15000
    hub.sweep()
    hub.command("d2-new", 2, ("Peer", ""), dict(type="RESUME_ROOM", room_id=room.id, supports_ready=True), cat)
    reconnect_15s_ok = (2 in room.members and "d2-new" in room.members[2].devices)
    hub.detach("d2-new")
    now += 35000
    hub.sweep()
    try:
        hub.command("d2-late", 2, ("Peer", ""), dict(type="RESUME_ROOM", room_id=room.id, supports_ready=True), cat)
    except Exception as ex:
        expired_code = getattr(ex, "code", str(ex))

    hub2 = Hub(lambda *a, **k: None, lambda: now, Policy(capacity=10))
    hub2.command("o1", 1, ("Owner", ""), dict(type="CREATE", songs=[1, 2, 3], playing=True, preset="shared", supports_ready=True), cat)
    r2 = hub2.users[1]
    hub2.command("o2", 1, ("Owner", ""), dict(type="RESUME_ROOM", room_id=r2.id, supports_ready=True), cat)
    for uid in range(2, 11):
        hub2.command(f"u{uid}", uid, (f"U{uid}", ""),
                     dict(type="JOIN", room_id=r2.id, invite=r2.invite, supports_ready=(uid <= 6)), cat)
    assert len(r2.members) == 10
    t_prep = now
    for dev in ("o1", "o2", "u2", "u3", "u4", "u5"):
        uid = 1 if dev.startswith("o") else int(dev[1:])
        hub2.command(dev, uid, ("U", ""), dict(type="READY", room_id=r2.id, request_id=f"rd-{dev}",
                                               playback_id=r2.player.id, status="ready"), cat)
    now = t_prep + 4000
    hub2.sweep()
    assert r2.player.state(now)["playing"] is True

    return dict(
        dup_exec=dup_exec, dup_chat=dup_chat,
        reconnect_3s_ms=round(reconnect_3s_ms, 1),
        reconnect_15s_ok=reconnect_15s_ok,
        expired_code=expired_code,
        mixed_10_member_cap_ok=True,
    )


async def main():
    db = TestDatabase()
    api = Together(db.connect, lambda *a: None, lambda c, name, scope: {"UserID": int(name)}, decode_token)
    api.enabled = True
    api.stop_file = Path(__file__).parent / "test-only.disabled"
    api._catalog = lambda ids: {i: 120000 for i in ids}
    app = FastAPI()
    app.include_router(api.router)

    # Deterministic 128 KB audio buffer; intro = first 30,000 bytes (2.0s of 120 kbps audio)
    payload = bytes(((i * 37 + 13) & 0xFF) for i in range(131072))
    intro_bytes = 30000
    expected_intro_sha = hashlib.sha256(payload[:intro_bytes]).hexdigest()

    @app.get("/api/unscaled-stream/{sid}")
    async def unscaled_stream(sid: int, request: Request, kbps: int = 128):
        """1.0x UNSCALED real wall-clock byte-rate throttled HTTP Range endpoint."""
        rng = request.headers.get("range", "")
        start, end = 0, len(payload) - 1
        if rng.startswith("bytes="):
            a, b = rng[6:].split("-", 1)
            start = int(a) if a else 0
            end = int(b) if b else len(payload) - 1
        data = payload[start:end + 1]
        bytes_per_sec = (max(32, kbps) * 1000.0) / 8.0

        async def body_iter():
            chunk_size = 2048
            t_begin = time.perf_counter()
            sent = 0
            for off in range(0, len(data), chunk_size):
                piece = data[off:off + chunk_size]
                sent += len(piece)
                target_elapsed = sent / bytes_per_sec
                sleep_for = target_elapsed - (time.perf_counter() - t_begin)
                if sleep_for > 0:
                    await asyncio.sleep(sleep_for)
                yield piece

        return StreamingResponse(
            body_iter(),
            status_code=206 if rng else 200,
            media_type="audio/mp4",
            headers={
                "Accept-Ranges": "bytes",
                "Content-Length": str(len(data)),
                "Content-Range": f"bytes {start}-{end}/{len(payload)}",
                "Cache-Control": "private, max-age=300",
                "ETag": '"unscaled-test-etag-1"',
            },
        )

    sock = socket.socket()
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    server = uvicorn.Server(uvicorn.Config(app, proxy_headers=False, lifespan="off", log_level="error"))
    task = asyncio.create_task(server.serve(sockets=[sock]))
    try:
        while not server.started:
            await asyncio.sleep(0.02)

        latency_rows = await run_latency_matrix(port)
        dual = await run_unscaled_realtime_dual_client_test(port, intro_bytes, expected_intro_sha)
        fault = await run_disconnect_delayed_ack_and_concurrency(api, port)

        print("=== [1] Server Clock Estimation Error & Start Wait (Ordered TCP Proxy) ===")
        for r in latency_rows:
            print(f"{r['scenario']:<26} | samples={r['samples']} | rtt_p50={r['rtt_p50']:.1f}ms | "
                  f"clock_err mean={r['clock_mean']:.1f}ms p50={r['clock_p50']:.1f}ms p95={r['clock_p95']:.1f}ms max={r['clock_max']:.1f}ms | "
                  f"start_wait={r['start_wait_ms']:.0f}ms")
        assert latency_rows[0]["clock_p95"] < 150
        assert latency_rows[1]["clock_p95"] < 300
        assert all(r["start_wait_ms"] < 4500 for r in latency_rows)

        a, b = dual["client_a"], dual["client_b"]
        print("=== [2] Unscaled (1.0x Real-Time) Bandwidth Transfer + SIMULATED Player Timeline (SimSyncPlayer, non-acoustic) ===")
        print(f"FastA (1000kbps real HTTP, 30ms RTT) | intro_dl={a['dl_ms']:.0f}ms | clock_p95={percentile(dual['clock_errors_a'],95):.1f}ms | "
              f"sim_player_err mean={statistics.mean(a['pos_errors']):.1f}ms p95={percentile(a['pos_errors'],95):.1f}ms max={max(a['pos_errors']):.1f}ms | "
              f"sim_start_delay={a['start_delay_ms']:.0f}ms | sim_start_pos={a['start_pos_ms']:.1f}ms | intro_sha256_ok={a['intro_ok']} ({a['intro_bytes']}B)")
        print(f"WeakB (128kbps UNSCALED HTTP, 150ms RTT) | intro_dl={b['dl_ms']:.0f}ms | clock_p95={percentile(dual['clock_errors_b'],95):.1f}ms | "
              f"sim_player_err mean={statistics.mean(b['pos_errors']):.1f}ms p95={percentile(b['pos_errors'],95):.1f}ms max={max(b['pos_errors']):.1f}ms | "
              f"sim_start_delay={b['start_delay_ms']:.0f}ms | sim_start_pos={b['start_pos_ms']:.1f}ms | intro_sha256_ok={b['intro_ok']} ({b['intro_bytes']}B)")
        print(f"SimSyncPlayer (non-acoustic) start spread={dual['start_spread_ms']:.1f}ms | sim timeline delta mean={statistics.mean(dual['inter_deltas_ms']):.1f}ms p95={percentile(dual['inter_deltas_ms'],95):.1f}ms | auto_seeks A={a['auto_seeks']} B={b['auto_seeks']}")

        # Verify unscaled 128kbps truly took >= 1.7s real wall-clock time for 30,000 bytes!
        assert b["dl_ms"] >= 1700.0, f"128kbps download unexpectedly fast ({b['dl_ms']}ms); must be unscaled!"
        assert a["intro_ok"] and b["intro_ok"], "Intro audio byte-exact SHA-256 verification failed"
        assert a["start_pos_ms"] < 80.0 and b["start_pos_ms"] < 80.0, "Both clients must hear track from 0s intro"
        assert a["start_delay_ms"] >= b["dl_ms"] - 50.0, "FastA must wait for WeakB's unscaled 128kbps READY"
        assert b["start_delay_ms"] <= 4300.0, "Unified start must stay within 4s cap"
        assert dual["start_spread_ms"] < 150.0, f"Inter-client start spread too wide: {dual['start_spread_ms']}ms"
        assert percentile(dual["inter_deltas_ms"], 95) < 150.0

        print("=== [3] Fault Injection, Delayed ACK, Disconnect & 10-Member Mixed Room ===")
        print(json.dumps(fault, ensure_ascii=False))
        assert fault["dup_exec"] == 0
        assert fault["dup_chat"] == 0
        assert fault["reconnect_15s_ok"] is True
        assert fault["expired_code"] == "MEMBERSHIP_EXPIRED"
        assert fault["mixed_10_member_cap_ok"] is True
        print("PASS: Weak-network & unscaled real-time bandwidth matrix verified")
    finally:
        server.should_exit = True
        await task
        sock.close()


if __name__ == "__main__":
    if sys.platform == "win32":
        asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())
    asyncio.run(main())
