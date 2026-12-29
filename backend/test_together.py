"""Loopback tests using the real ASGI app, JWT functions and SQL query helpers."""

import asyncio
import hashlib
import hmac
import json
import os
import secrets
import socket
import ssl
import tempfile
import unittest
import wave
from dataclasses import replace
from datetime import timedelta
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import ANY, AsyncMock, patch

import httpx
import jwt
import uvicorn
from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed, InvalidStatus


ORIGIN = "https://music.yuzusoft.cn"
ADDRESS = "192.0.2.27"
RELAY = secrets.token_urlsafe(32).encode()
PROXY = hmac.new(RELAY, b"musiccloud-public-proxy-v1", hashlib.sha256).hexdigest()
HEADERS = {"X-MusicCloud-Proxy-Token": PROXY, "X-Real-IP": ADDRESS}


def setUpModule():
    global main, auth
    # main runs schema initialization on import. Block the driver as well as
    # replacing the connection factory BEFORE importing any project entry point.
    enter = unittest.enterModuleContext
    state = Path(enter(tempfile.TemporaryDirectory()))
    (state / "relay-token").write_bytes(RELAY)
    enter(patch.dict(os.environ, JWT_SECRET_KEY=secrets.token_hex(32), AMAP_KEY="test",
                     WEATHER_API_KEY="test", MUSICCLOUD_DISABLE_SCHEDULER="1",
                     MUSICCLOUD_ANDROID_STATE=str(state), MUSICCLOUD_TOGETHER_ORIGINS=ORIGIN))
    enter(patch("dotenv.load_dotenv", return_value=False))
    driver = enter(patch("pyodbc.connect", side_effect=AssertionError("SQL Server disabled in tests")))
    unittest.addModuleCleanup(driver.assert_not_called)
    enter(patch("database.get_db_connection"))
    import auth
    import main


class LyricPriorityTests(unittest.TestCase):
    def setUp(self):
        import lyrics
        self.lrc = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.custom = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.object(lyrics, "LRC_DIR", self.lrc))
        self.enterContext(patch.object(main, "CUSTOM_LYRICS_DIR", str(self.custom)))
        self.remote = self.enterContext(patch.object(main, "get_or_fetch_lyrics", return_value="online"))
        db = self.enterContext(patch.object(lyrics, "get_db_connection"))
        self.cursor = db.return_value.cursor.return_value
        self.cursor.fetchall.return_value = [
            SimpleNamespace(Title="示例", ArtistName=name, FilePath=r"D:\test\01-demo.flac")
            for name in ("甲", "乙")]
        self.cursor.fetchone.return_value = None

    def test_priority_and_live_replacement(self):
        local = self.lrc / "song_7.lrc"
        local.write_text("local", encoding="utf-8-sig")
        custom = self.custom / "song_7.lrc"
        custom.write_text("custom", encoding="utf-8")
        self.assertEqual(main.resolve_lyrics(7), ("custom", "custom"))
        custom.unlink()
        self.assertEqual(main.resolve_lyrics(7), ("local", "lrc"))
        local.write_text("新版", encoding="utf-16")
        with patch.object(main, "translation_info", return_value={"translations": {"0": "test"}}) as tr:
            main.translate_lyrics(7, "rev")
            tr.assert_called_once_with("新版", "rev")
        self.remote.assert_not_called()
        local.unlink()
        self.assertEqual(main.resolve_lyrics(7), ("online", "netease"))
        self.remote.assert_called_once_with(7, cached_only=False)
        self.remote.return_value = None
        with self.assertRaises(main.HTTPException) as error:
            main.lyrics(7)
        self.assertEqual(error.exception.status_code, 404)

    def test_names_encoding_and_ambiguous_title(self):
        for name in ("示例", "01-demo", "示例 - 甲", "甲 - 示例", "甲、乙 - 示例"):
            (self.lrc / (name + ".lrc")).write_text(name, encoding="gb18030")
            self.assertEqual(main.resolve_lyrics(7), (name, "lrc"))
        self.remote.assert_not_called()
        for f in self.lrc.iterdir():
            if f.name != "示例.lrc":
                f.unlink()
        self.cursor.fetchone.return_value = (8,)
        self.assertEqual(main.resolve_lyrics(7), ("online", "netease"))

    def test_empty_oversize_and_unsafe_names(self):
        import lyrics
        (self.lrc / "song_7.lrc").write_text("   ", encoding="utf-8")
        (self.lrc / "01-demo.lrc").write_bytes(b"x" * (lyrics.LRC_LIMIT + 1))
        self.assertEqual(main.resolve_lyrics(7), ("online", "netease"))
        self.assertIsNone(lyrics._read_lrc("../song_7"))
        self.assertIsNone(lyrics._read_lrc("C:\\other"))


class TestDatabase:
    """Only emulate result rows. Run the application's actual auth and ban logic."""
    def __init__(self):
        self.users = {"alice": (7, "alice", "User", True), "bob": (8, "bob", "User", True)}
        self.bans = set()
        self.open_count = 0
        self.fail = False

    def connect(self, *, login_timeout):
        assert login_timeout > 0
        if self.fail:
            raise RuntimeError("private database details")
        self.open_count += 1
        return SimpleNamespace(cursor=lambda: Cursor(self), close=self.close)

    def close(self):
        self.open_count -= 1


class Cursor:
    def __init__(self, db):
        self.db = db

    def execute(self, sql, args):
        if "FROM Users WHERE Username = ?" in sql:
            self.row = self.db.users.get(args[0])
        elif "SELECT Nickname, AvatarUrl" in sql:
            self.row = ("Test", "")
        elif "FROM AbuseBans" in sql:
            kind, value, scope, _ = args
            self.row = None
            if any((kind, value, s) in self.db.bans for s in ("all", scope)):
                self.row = SimpleNamespace(BanID=1, SubjectType=kind, SubjectValue=value,
                                           Scope=scope, Reason="private reason", BannedUntil=None)
        else:
            raise AssertionError("Unexpected SQL")

    def fetchone(self):
        return self.row

    def close(self):
        pass


class TogetherTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.db = TestDatabase()
        self.service = main.app.state.together
        self.enterContext(patch.object(self.service, "enabled", True))
        self.enterContext(patch.object(self.service, "stop_file", Path(os.environ["MUSICCLOUD_ANDROID_STATE"]) / "stop"))
        self.registry = self.service.connections
        self.enterContext(patch.object(self.service, "connect", self.db.connect))
        self.enterContext(patch.object(self.service, "limits", replace(self.service.limits, auth_timeout=1)))
        listener = socket.socket()
        listener.bind(("127.0.0.1", 0))
        self.addCleanup(listener.close)
        self.host = "127.0.0.1:%d" % listener.getsockname()[1]
        config = uvicorn.Config(main.app, lifespan="off", log_config=None, access_log=False,
                                proxy_headers=False, timeout_graceful_shutdown=2)
        self.server = uvicorn.Server(config)
        self.task = asyncio.create_task(self.server.serve(sockets=[listener]))
        self.addAsyncCleanup(self.stop_server)
        async with asyncio.timeout(5):
            while not self.server.started:
                if self.task.done():
                    await self.task
                    self.fail("Uvicorn did not start")
                await asyncio.sleep(0.01)

    async def stop_server(self):
        self.server.should_exit = True
        await asyncio.wait_for(self.task, 5)
        self.assertEqual(self.registry.total, 0)
        self.assertEqual(self.registry.for_user(7), ())
        self.assertEqual(self.registry.for_user(8), ())
        self.assertEqual(self.db.open_count, 0)

    def client(self, headers=HEADERS, origin=ORIGIN, query=""):
        return connect(f"ws://{self.host}/api/ws{query}", additional_headers=headers, origin=origin,
                       proxy=None, open_timeout=3, close_timeout=1, ping_interval=None)

    async def read(self, ws):
        return json.loads(await asyncio.wait_for(ws.recv(), 3))

    async def login(self, ws, name="alice", token=None):
        token = token if token is not None else auth.create_access_token({"sub": name})
        await ws.send(json.dumps({"type": "AUTH", "access_token": token}))

    async def authorized(self, ws, name="alice"):
        await self.login(ws, name)
        result = await self.read(ws)
        self.assertEqual(result["type"], "AUTH_SUCCESS")
        self.assertEqual(result["user_id"], self.db.users[name][0])
        self.assertGreater(result["server_time_ms"], 0)
        return result["connection_id"]

    async def error(self, ws, code, close):
        result = await self.read(ws)
        self.assertEqual(result, {"type": "ERROR", "code": code, "server_time_ms": ANY})
        with self.assertRaises(ConnectionClosed):
            await asyncio.wait_for(ws.recv(), 3)
        self.assertEqual(ws.close_code, close)

    async def denied(self, **kwargs):
        with self.assertRaises(InvalidStatus) as status:
            async with self.client(**kwargs):
                self.fail("Handshake unexpectedly accepted")
        self.assertEqual(status.exception.response.status_code, 403)

    async def wait_total(self, count):
        async with asyncio.timeout(2):
            while self.registry.total != count:
                await asyncio.sleep(0.01)

    async def test_room_socket_flow(self):
        self.enterContext(patch.object(self.service, "_catalog", lambda ids: {i: 120000 for i in ids}))
        async with self.client() as a, self.client() as b:
            await self.authorized(a)
            await self.authorized(b, "bob")
            await a.send(json.dumps(dict(type="CREATE", songs=[1, 2], playing=True, preset="shared")))
            state = (await self.read(a))["state"]
            rid = state["room_id"]
            await a.send(json.dumps(dict(type="INVITE", room_id=rid, request_id="invite")))
            invite = (await self.read(a))["invite"]
            await b.send(json.dumps(dict(type="JOIN", room_id=rid, invite=invite)))
            self.assertEqual((await self.read(a))["state"], (await self.read(b))["state"])
            skip = dict(type="NEXT", revision=state["revision"], room_id=rid, request_id="skip")
            await asyncio.gather(*(ws.send(json.dumps(skip)) for ws in (a, b)))
            self.assertEqual((await self.read(a))["state"]["song_id"], 2)
            self.assertEqual((await self.read(b))["state"]["song_id"], 2)
            self.assertEqual(self.service.hub.rooms[rid].player.revision, 2)
            await a.send(json.dumps(dict(type="CLOSE", room_id=rid, request_id="end")))
            async with asyncio.timeout(2):
                while (await self.read(a))["type"] != "LEFT":
                    pass
            self.assertNotIn(rid, self.service.hub.rooms)

    async def test_edge_requires_auth_and_trusted_proxy(self):
        from edge_cache import Edge, key_for
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        source = root / "sample.flac"
        source.write_bytes(bytes(range(256)))
        edge = Edge(os.environ["MUSICCLOUD_ANDROID_STATE"], None)
        key = key_for(1, source, source.stat())
        edge.report({"ready": [key]})
        with (patch.object(main, "_song_audio_path", return_value=source),
              patch.object(main, "edge", edge),
              patch.object(main, "fetch_active_ban", return_value=None)):
            async with httpx.AsyncClient(base_url=f"http://{self.host}", trust_env=False) as client:
                headers = {**HEADERS, "X-MC-Edge": "1", "Range": "bytes=3-8"}
                url = "/api/stream/1"
                self.assertEqual((await client.get(url, headers=headers)).status_code, 401)
                self.assertEqual((await client.get("/api/admin/cloud-cache")).status_code, 401)
                self.assertEqual((await client.post("/_mc_pull/plan")).status_code, 404)
                with patch.object(main, "get_user_from_query_token", return_value={}):
                    response = await client.get(url, headers=headers)
                    self.assertEqual(response.headers["x-accel-redirect"], "/_mc_audio/" + key)
                    direct = await client.get(url, headers={"X-MC-Edge": "1"})
                    self.assertEqual(direct.content, source.read_bytes())
                    edge.paused = True
                    self.assertEqual((await client.get(url, headers=headers)).content, bytes(range(3, 9)))

    async def test_preview_range_hit_and_fallback(self):
        import threading
        from together.prefetch import PreviewCache
        root = self.enterContext(tempfile.TemporaryDirectory())
        source = Path(root) / "fixture.flac"
        source.write_bytes(bytes(range(256)))
        cache = PreviewCache(lambda sid: source, root)
        self.addCleanup(cache.directory.cleanup)
        cache.fill(1, threading.Event())
        with (patch.object(main.app.state, "preview", cache, create=True),
              patch.object(main, "_song_audio_path", return_value=source),
              patch.object(main, "get_user_from_query_token", return_value={}) as auth_check,
              patch.object(main, "fetch_active_ban", return_value=None)):
            async with httpx.AsyncClient(trust_env=False) as client:
                url = f"http://{self.host}/api/stream/1"
                with self.assertLogs("together.prefetch", level="INFO") as records:
                    result = await client.get(url, headers={"Range": "bytes=25-42"})
                self.assertIn("preview hit", records.output[0])
                auth_check.assert_called_once()
                self.assertEqual(result.status_code, 206)
                self.assertEqual(result.content, bytes(range(25, 43)))
                cache.entries[1][1].unlink()
                self.assertEqual((await client.get(url)).content, source.read_bytes())

    async def test_actual_audio_range_and_transcode(self):
        import audio_quality
        from together.service import measured_duration
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "silent.wav"
            with wave.open(str(source), "wb") as out:
                out.setparams((2, 2, 44100, 0, "NONE", ""))
                out.writeframes(bytes(44100*4*3 + 22050*4))
            stat = source.stat()
            self.assertEqual(measured_duration(str(source), stat.st_size, stat.st_mtime_ns, 3), 3500)
            with patch.object(main, "_song_audio_path", return_value=source), \
                 patch.object(main, "get_user_from_query_token", return_value={}), \
                 patch.object(audio_quality, "CACHE_DIR", Path(directory) / "cache"), \
                 patch.object(main, "fetch_active_ban", return_value=None):
                async with httpx.AsyncClient(trust_env=False) as client:
                    qualities = ["original"] + (["standard", "high"] if audio_quality.media_tool("ffmpeg") else [])
                    for quality in qualities:
                        url = f"http://{self.host}/api/stream/1?quality={quality}"
                        full = await client.get(url)
                        self.assertEqual(full.status_code, 200)
                        self.assertEqual(full.headers["X-MusicCloud-Quality"], quality)
                        self.assertEqual(full.headers.get("Cache-Control"), "private, max-age=300")
                        self.assertTrue(full.headers.get("ETag"))
                        mid = len(full.content)//2
                        chunk = await client.get(url, headers={"Range": f"bytes={mid}-{mid+255}"})
                        self.assertEqual(chunk.status_code, 206)
                        self.assertEqual(chunk.headers.get("Cache-Control"), "private, max-age=300")
                        self.assertEqual(chunk.content, full.content[mid:mid+256])

    async def test_dual_stack_wss(self):
        import run_public
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            cert, key = folder/"test.pem", folder/"key.pem"
            with patch.object(run_public, "TLS_DIR", folder):
                await asyncio.to_thread(run_public._ensure_tls_cert, cert, key)
            trusted = ssl.create_default_context(cafile=str(cert))
            sockets = [run_public._bind_socket("127.0.0.1", 0)]
            try:
                sockets.append(run_public._bind_socket("::1", 0))
            except OSError:
                sockets[0].close()
                self.skipTest("IPv6 loopback unavailable")
            config = uvicorn.Config(main.app, lifespan="off", log_config=None, access_log=False,
                                    proxy_headers=False, ssl_certfile=str(cert), ssl_keyfile=str(key))
            tls = uvicorn.Server(config)
            task = asyncio.create_task(tls.serve(sockets=sockets))
            try:
                async with asyncio.timeout(8):
                    while not tls.started:
                        await asyncio.sleep(.01)
                    for host, sock in zip(("127.0.0.1", "[::1]"), sockets):
                        url = f"wss://{host}:{sock.getsockname()[1]}/api/ws"
                        async with connect(url, ssl=trusted, additional_headers=HEADERS,
                                           origin=ORIGIN, proxy=None) as ws:
                            await self.authorized(ws)
                            await ws.send('{"type":"PING","client_ms":99}')
                            self.assertEqual((await self.read(ws))["client_ms"], 99)
            finally:
                tls.should_exit = True
                await asyncio.wait_for(task, 4)
                for sock in sockets:
                    sock.close()

    async def test_feature_switch(self):
        self.service.limits = replace(self.service.limits, recheck_interval=0.2)
        async with self.client() as ws:
            await self.authorized(ws)
            self.service.stop_file.touch()
            try:
                await self.error(ws, "DISABLED", 4403)
                await self.denied()
            finally:
                self.service.stop_file.unlink()

    async def test_auth_and_heartbeat(self):
        async with self.client() as ws:
            cid = await self.authorized(ws)
            connection, = self.registry.for_user(7)
            self.assertEqual(connection.id, cid)
            self.assertEqual(connection.socket.client.host, ADDRESS)
            self.assertNotIn("x-musiccloud-proxy-token", connection.socket.headers)
            await ws.send('{"type":"PING"}')
            self.assertEqual((await self.read(ws))["type"], "PONG")

    async def test_invalid_credentials(self):
        for token, code in [
            ("bad", "INVALID_TOKEN"),
            (auth.create_refresh_token({"sub": "alice"}), "INVALID_TOKEN"),
            (auth.create_access_token({"sub": "missing"}), "INVALID_TOKEN"),
            (auth.create_access_token({"sub": "alice"}, timedelta(seconds=-5)), "TOKEN_EXPIRED"),
            (jwt.encode({"sub": "alice"}, auth.SECRET_KEY, algorithm="HS256"), "INVALID_TOKEN"),
        ]:
            async with self.client() as ws:
                await self.login(ws, token=token)
                await self.error(ws, code, 4401)
                self.assertFalse(self.registry.for_user(7))

    async def test_auth_timeout_and_pending_cleanup(self):
        self.service.limits = replace(self.service.limits, auth_timeout=0.15)
        async with self.client() as ws:
            self.assertFalse(self.registry.for_user(7))
            await self.error(ws, "AUTH_TIMEOUT", 4408)
        await self.wait_total(0)

    async def test_heartbeat_timeout(self):
        self.service.limits = replace(self.service.limits, heartbeat_timeout=0.2)
        async with self.client() as ws:
            await self.authorized(ws)
            await self.error(ws, "HEARTBEAT_TIMEOUT", 4408)

    async def test_expiry_while_connected(self):
        async with self.client() as ws:
            token = auth.create_access_token({"sub": "alice"}, timedelta(seconds=2))
            await self.login(ws, token=token)
            self.assertEqual((await self.read(ws))["type"], "AUTH_SUCCESS")
            await self.error(ws, "TOKEN_EXPIRED", 4401)

    async def test_disconnect_before_auth(self):
        async with self.client() as ws:
            self.assertEqual(self.registry.total, 1)
            await ws.close()
        await self.wait_total(0)

    async def test_concurrent_devices_and_abrupt_disconnect(self):
        async with self.client() as a, self.client() as b, self.client(origin=None) as c:
            ids = await asyncio.gather(self.authorized(a), self.authorized(b), self.authorized(c, "bob"))
            self.assertEqual(len(set(ids)), 3)
            self.assertEqual(len(self.registry.for_user(7)), 2)
            self.assertEqual(len(self.registry.for_user(8)), 1)
            a.transport.abort()
            await self.wait_total(2)
            self.assertEqual([item.id for item in self.registry.for_user(7)], [ids[1]])
            await b.send('{"type":"PING"}')
            self.assertEqual((await self.read(b))["type"], "PONG")
        await self.wait_total(0)

    async def test_proxy_origin_and_query_validation(self):
        await self.denied(headers={})
        await self.denied(headers={**HEADERS, "X-MusicCloud-Proxy-Token": "invalid"})
        await self.denied(headers={**HEADERS, "X-Real-IP": "invalid"})
        await self.denied(headers=[*HEADERS.items(), ("X-Real-IP", "192.0.2.2")])
        await self.denied(origin="https://untrusted.invalid")
        await self.denied(query="?token=not-supported")

    async def test_direct_mode_ignores_forwarded_address(self):
        from public_proxy import PublicProxyHeaders
        downstream = AsyncMock()
        scope = {"type": "websocket", "headers": [(b"x-real-ip", b"192.0.2.12")],
                 "client": ("192.0.2.81", 1234)}
        await PublicProxyHeaders(downstream)(scope, AsyncMock(), AsyncMock())
        self.assertEqual(downstream.await_args.args[0]["client"][0], "192.0.2.81")
        scope["headers"].append((b"x-musiccloud-proxy-token", PROXY.encode()))
        send = AsyncMock()
        await PublicProxyHeaders(downstream, Path(os.environ["MUSICCLOUD_ANDROID_STATE"]) / "relay-token")(
            scope, AsyncMock(), send)
        send.assert_awaited_once_with({"type": "websocket.close", "code": 1008})
        self.assertEqual(downstream.await_count, 1)

    async def test_ip_ban_before_upgrade(self):
        self.db.bans.add(("ip", ADDRESS, "stream"))
        await self.denied()

    async def test_disabled_and_banned_accounts(self):
        for kind, value, scope in [("user", "7", "all"), ("username", "alice", "stream")]:
            self.db.bans = {(kind, value, scope)}
            async with self.client() as ws:
                await self.login(ws)
                await self.error(ws, "FORBIDDEN", 4403)
        self.db.bans.clear()
        self.db.users["alice"] = (7, "alice", "User", False)
        async with self.client() as ws:
            await self.login(ws)
            await self.error(ws, "FORBIDDEN", 4403)

    async def test_live_bans(self):
        self.service.limits = replace(self.service.limits, recheck_interval=0.15)
        for ban in [("ip", ADDRESS, "all"), ("user", "7", "stream")]:
            async with self.client() as ws:
                await self.authorized(ws)
                self.db.bans.add(ban)
                await self.error(ws, "FORBIDDEN", 4403)
                self.db.bans.clear()

    async def test_protocol_errors(self):
        for frame, code, close in [
            ('{"type":"PING"}', "AUTH_REQUIRED", 4401),
            ("{", "INVALID_MESSAGE", 4400),
            ("[]", "INVALID_MESSAGE", 4400),
            (b"binary", "TEXT_REQUIRED", 1003),
            ("x" * 8193, "MESSAGE_TOO_LARGE", 1009),
        ]:
            async with self.client() as ws:
                await ws.send(frame)
                await self.error(ws, code, close)
        async with self.client() as ws:
            await self.authorized(ws)
            await self.login(ws)
            await self.error(ws, "INVALID_MESSAGE", 4400)

    async def test_connection_and_message_limits(self):
        self.service.limits = replace(self.service.limits, per_ip=1, messages_per_second=1)
        async with self.client() as ws:
            await self.denied()
            await self.authorized(ws)
            await ws.send('{"type":"PING"}')
            await ws.send('{"type":"PING"}')
            self.assertEqual((await self.read(ws))["type"], "PONG")
            await self.error(ws, "RATE_LIMITED", 4429)

    async def test_db_failure_is_closed_and_sanitized(self):
        with self.assertLogs("together.service", level="ERROR") as logs:
            async with self.client() as ws:
                self.db.fail = True
                await self.login(ws)
                await self.error(ws, "SERVICE_UNAVAILABLE", 1011)
            await self.denied()
        self.assertNotIn("private database details", str(logs.output))

    async def test_http_proxy_compatibility(self):
        url = f"http://{self.host}/api/android/ready"
        async with httpx.AsyncClient(trust_env=False) as client:
            self.assertEqual((await client.get(url)).status_code, 200)
            self.assertEqual((await client.get(url, headers=HEADERS)).status_code, 200)
            bad = {**HEADERS, "X-MusicCloud-Proxy-Token": "invalid"}
            self.assertEqual((await client.get(url, headers=bad)).status_code, 403)

    async def test_capabilities_smart_ready_and_chat_ack_over_ws(self):
        self.enterContext(patch.object(self.service, "_catalog", lambda ids: {i: 120000 for i in ids}))
        async with self.client() as a, self.client() as b:
            await self.login(a, "alice")
            auth_a = await self.read(a)
            self.assertEqual(auth_a["type"], "AUTH_SUCCESS")
            self.assertEqual(auth_a.get("protocol_version"), 1)
            self.assertIn("ready", auth_a.get("capabilities", []))
            self.assertIn("chat_ack", auth_a.get("capabilities", []))
            await self.authorized(b, "bob")

            await a.send(json.dumps(dict(type="CREATE", songs=[1, 2], playing=True, preset="shared", supports_ready=True)))
            st0 = (await self.read(a))["state"]
            rid = st0["room_id"]
            self.assertEqual(st0["playback_phase"], "PREPARING")
            await a.send(json.dumps(dict(type="INVITE", room_id=rid, request_id="inv")))
            invite = (await self.read(a))["invite"]
            await b.send(json.dumps(dict(type="JOIN", room_id=rid, invite=invite, supports_ready=True)))
            st_a = (await self.read(a))["state"]
            st_b = (await self.read(b))["state"]
            self.assertEqual(st_a["prepare"]["participant_count"], 2)
            pid = st_a["playback_id"]

            await a.send(json.dumps(dict(type="READY", room_id=rid, request_id="ra", playback_id=pid, status="ready")))
            await b.send(json.dumps(dict(type="READY", room_id=rid, request_id="rb", playback_id=pid, status="ready")))
            # Both receive scheduled/playing transition within 1.4s (faster than legacy 1.5s)
            async with asyncio.timeout(2.0):
                while True:
                    msg = await self.read(a)
                    if msg["type"] == "STATE" and msg["state"]["playing"]:
                        break
            # Chat idempotency & REJECT request_id echo
            await b.send(json.dumps(dict(type="CHAT", room_id=rid, request_id="c1", client_id="cli-1", text="hi")))
            await b.send(json.dumps(dict(type="CHAT", room_id=rid, request_id="c1-retry", client_id="cli-1", text="hi")))
            async with asyncio.timeout(2.0):
                while True:
                    msg = await self.read(b)
                    if msg["type"] == "STATE" and msg.get("request_id") == "c1-retry":
                        chats = [e for e in msg["state"]["events"] if e["kind"] == "CHAT"]
                        self.assertEqual(len(chats), 1)
                        self.assertEqual(chats[0]["client_id"], "cli-1")
                        break
            # Stale NEXT returns REJECT with echoed request_id
            await b.send(json.dumps(dict(type="NEXT", room_id=rid, request_id="stale-req", revision=0)))
            async with asyncio.timeout(2.0):
                while True:
                    msg = await self.read(b)
                    if msg["type"] == "REJECT":
                        self.assertEqual(msg["code"], "STALE")
                        self.assertEqual(msg.get("request_id"), "stale-req")
                        break
            await a.send(json.dumps(dict(type="CLOSE", room_id=rid, request_id="end")))
            async with asyncio.timeout(2.0):
                while (await self.read(a))["type"] != "LEFT":
                    pass

    async def test_mixed_web_and_android_waiting_participation_over_ws(self):
        """Scenario J: Web (with Origin) + Android (no Origin) mixed room WAITING standby/active sync."""
        self.enterContext(patch.object(self.service, "_catalog", lambda ids: {i: 120000 for i in ids}))
        async with self.client(origin=ORIGIN) as web_host, self.client(origin=None) as android_peer:
            await self.authorized(web_host, "alice")
            await self.authorized(android_peer, "bob")
            # Initial empty room (WAITING with non-empty playback_id)
            await web_host.send(json.dumps(dict(type="CREATE", songs=[], preset="shared", supports_ready=True)))
            st0 = (await self.read(web_host))["state"]
            rid = st0["room_id"]
            self.assertEqual(st0["playback_phase"], "WAITING")
            self.assertTrue(st0["playback_id"])
            await web_host.send(json.dumps(dict(type="INVITE", room_id=rid, request_id="inv-m")))
            invite = (await self.read(web_host))["invite"]
            await android_peer.send(json.dumps(dict(type="JOIN", room_id=rid, invite=invite, supports_ready=True)))
            st_a = (await self.read(web_host))["state"]
            st_b = (await self.read(android_peer))["state"]
            wait_pid = st_b["playback_id"]

            # Android peer (user_id=8) goes standby during WAITING -> Web host observes bob='away'
            await android_peer.send(json.dumps(dict(type="READY", room_id=rid, request_id="b-sb",
                                                    playback_id=wait_pid, status="standby")))
            async with asyncio.timeout(2.0):
                while True:
                    st = (await self.read(web_host))["state"]
                    bob = next(m for m in st["members"] if m["user_id"] == 8)
                    if bob["ready_state"] == "away":
                        break

            # Android peer resumes active during WAITING -> Web host observes bob='online'
            await android_peer.send(json.dumps(dict(type="READY", room_id=rid, request_id="b-ac",
                                                    playback_id=wait_pid, status="active")))
            async with asyncio.timeout(2.0):
                while True:
                    st = (await self.read(web_host))["state"]
                    bob = next(m for m in st["members"] if m["user_id"] == 8)
                    if bob["ready_state"] == "online":
                        break

            # Web host adds track -> BOTH Web and Android counted as participants (2), unified start waits for both
            await web_host.send(json.dumps(dict(type="ADD", room_id=rid, request_id="add-m", song_id=1)))
            async with asyncio.timeout(2.0):
                while True:
                    st = (await self.read(web_host))["state"]
                    if st["playback_phase"] == "PREPARING" and st["song_id"] == 1:
                        self.assertEqual(st["prepare"]["participant_count"], 2)
                        track_pid = st["playback_id"]
                        break
            await web_host.send(json.dumps(dict(type="READY", room_id=rid, request_id="w-rdy",
                                                playback_id=track_pid, status="ready")))
            await android_peer.send(json.dumps(dict(type="READY", room_id=rid, request_id="a-rdy",
                                                    playback_id=track_pid, status="ready")))
            async with asyncio.timeout(2.0):
                while True:
                    msg = await self.read(web_host)
                    if msg["type"] == "STATE" and msg["state"]["playback_phase"] == "SCHEDULED":
                        self.assertEqual(msg["state"]["prepare"]["ready_count"], 2)
                        break
            await web_host.send(json.dumps(dict(type="CLOSE", room_id=rid, request_id="cls-m")))
            async with asyncio.timeout(2.0):
                while (await self.read(web_host))["type"] != "LEFT":
                    pass


if __name__ == "__main__":
    unittest.main()
