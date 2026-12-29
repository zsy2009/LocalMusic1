"""Authenticated WebSocket endpoint. SQL work runs off the event loop."""

import asyncio
import logging
import os
import time
from contextlib import closing
from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path

from mutagen import File as AudioFile
from mutagen import MutagenError

import jwt
from fastapi import APIRouter, HTTPException, WebSocket, WebSocketDisconnect

from .connections import Connections
from .protocol import Failure, receive, reject, send
from .rooms import Denied, Hub
from .playback import song_ids

log = logging.getLogger(__name__)


@dataclass(frozen=True)
class Limits:
    auth_timeout: float = 5
    heartbeat_timeout: float = 60
    recheck_interval: float = 30
    db_timeout: int = 5
    per_ip: int = 32
    messages_per_second: int = 10


def credentials(message: dict, decode_token) -> tuple[str, int]:
    if message["type"] != "AUTH":
        raise Failure("AUTH_REQUIRED", 4401)
    token = message.get("access_token")
    if set(message) != {"type", "access_token"} or not isinstance(token, str) or not token:
        raise Failure("INVALID_TOKEN", 4401)
    try:
        claims = decode_token(token)
    except jwt.ExpiredSignatureError:
        raise Failure("TOKEN_EXPIRED", 4401) from None
    except (jwt.PyJWTError, ValueError, TypeError, OverflowError, RecursionError):
        raise Failure("INVALID_TOKEN", 4401) from None
    username, expires = claims.get("sub"), claims.get("exp")
    # Existing access tokens omit type. Refresh tokens cannot authenticate a socket.
    if (claims.get("type") not in (None, "access") or type(expires) is not int
            or not isinstance(username, str) or not username.strip()):
        raise Failure("INVALID_TOKEN", 4401)
    return username, expires


@lru_cache(maxsize=4096)
def measured_duration(path, size, modified, fallback):
    """Songs.Duration is stored as whole seconds. Keep the end of the last second."""
    try:
        audio = AudioFile(path)
        if audio is not None and getattr(audio.info, "length", 0) > 0:
            return max(1, round(audio.info.length * 1000))
    except (MutagenError, OSError, ValueError):
        pass
    return int(fallback * 1000)


class Together:
    def __init__(self, connect, fetch_active_ban, load_auth_user, decode_token):
        self.connect = connect
        self.fetch_active_ban = fetch_active_ban
        self.load_auth_user = load_auth_user
        self.decode_token = decode_token
        self.connections = Connections()
        self.enabled = os.getenv("MUSICCLOUD_TOGETHER", "1").lower() not in {"0", "off", "false"}
        self.stop_file = Path(__file__).resolve().parents[1] / "data" / "together.disabled"
        self.hub = Hub(self._emit)
        self.outputs = {}
        self.timer = None
        self.limits = Limits()
        origins = os.getenv("MUSICCLOUD_TOGETHER_ORIGINS", "https://music.yuzusoft.cn")
        self.origins = {value.strip() for value in origins.split(",") if value.strip()}
        self.router = APIRouter()
        self.router.add_api_websocket_route("/api/ws", self.endpoint)

    def available(self):
        return self.enabled and not self.stop_file.exists()

    def _check(self, ip: str, username: str | None):
        # Cancelling an asyncio wait cannot stop an ODBC call already running in a thread.
        with closing(self.connect(login_timeout=self.limits.db_timeout)) as conn:
            conn.timeout = self.limits.db_timeout
            with closing(conn.cursor()) as cursor:
                if self.fetch_active_ban(cursor, "ip", ip, "stream"):
                    raise Failure("FORBIDDEN", 4403)
                if username is not None:
                    user = self.load_auth_user(cursor, username, "stream")
                    cursor.execute("SELECT Nickname, AvatarUrl FROM Users WHERE UserID = ?", (user["UserID"],))
                    nickname, avatar = cursor.fetchone()
                    return user["UserID"], (str(nickname or user["Username"])[:60], str(avatar or "")[:300])

    async def _authorize(self, ip: str, username: str | None = None):
        try:
            async with asyncio.timeout(self.limits.db_timeout):
                return await asyncio.to_thread(self._check, ip, username)
        except HTTPException as exc:
            if exc.status_code == 401:
                raise Failure("INVALID_TOKEN", 4401) from None
            if exc.status_code == 403:
                raise Failure("FORBIDDEN", 4403) from None
            raise
        except Failure:
            raise
        except Exception as exc:
            log.error("Together access check failed (%s)", type(exc).__name__)
            raise Failure("SERVICE_UNAVAILABLE", 1011) from None

    async def endpoint(self, socket: WebSocket):
        origins = socket.headers.getlist("origin")
        if (not self.available() or not socket.client or not socket.client.host or socket.scope["query_string"]
                or (origins and (len(origins) != 1 or origins[0] not in self.origins))):
            await socket.close(code=1008)
            return
        ip = socket.client.host
        with self.connections.reserve(ip, self.limits.per_ip) as available:
            if not available:
                await socket.close(code=1008)
                return
            accepted = False
            try:
                await self._authorize(ip)
                await socket.accept()
                accepted = True
                await self._session(socket, ip)
                return
            except (WebSocketDisconnect, ConnectionError):
                return
            except Failure as exc:
                failure = exc
            except Exception as exc:
                # Avoid logging auth frames, SQL parameters or forwarded headers.
                log.error("Together connection failed (%s)", type(exc).__name__)
                failure = Failure("SERVICE_UNAVAILABLE", 1011)
            if accepted:
                await reject(socket, failure)
            else:
                await socket.close(code=1008)

    async def _session(self, socket: WebSocket, ip: str):
        try:
            async with asyncio.timeout(self.limits.auth_timeout):
                username, expires = credentials(await receive(socket), self.decode_token)
                user_id, profile = await self._authorize(ip, username)
        except TimeoutError:
            raise Failure("AUTH_TIMEOUT", 4408) from None
        if expires <= time.time():
            raise Failure("TOKEN_EXPIRED", 4401)

        with self.connections.register(user_id, socket) as connection:
            await send(socket, "AUTH_SUCCESS", user_id=user_id, connection_id=connection.id,
                       heartbeat_timeout_ms=int(self.limits.heartbeat_timeout * 1000),
                       protocol_version=1, capabilities=["ready", "chat_ack"])
            output = asyncio.Queue(maxsize=24)
            self.outputs[connection.id] = output
            writer = asyncio.create_task(self._write(socket, output))
            reader = asyncio.create_task(self._listen(connection, ip, username, profile, expires))
            try:
                done, _ = await asyncio.wait((reader, writer), return_when=asyncio.FIRST_COMPLETED)
                for task in done:
                    task.result()
            finally:
                self.hub.detach(connection.id)
                self.outputs.pop(connection.id, None)
                for task in (reader, writer):
                    task.cancel()
                await asyncio.gather(reader, writer, return_exceptions=True)

    def _emit(self, device, kind, **fields):
        queue = self.outputs.get(device)
        if queue is None:
            return
        if queue.full():
            # A slow peer must not hold up the rest of the room.
            while not queue.empty():
                queue.get_nowait()
            queue.put_nowait(("OVERLOADED", {}))
            return
        queue.put_nowait((kind, fields))

    async def _write(self, socket, output):
        while True:
            kind, fields = await output.get()
            if kind == "OVERLOADED":
                raise Failure("SLOW_CLIENT", 1013)
            await send(socket, kind, **fields)

    def _catalog(self, ids):
        with closing(self.connect(login_timeout=self.limits.db_timeout)) as conn:
            conn.timeout = self.limits.db_timeout
            with closing(conn.cursor()) as cursor:
                slots = ",".join("?" for _ in ids)
                cursor.execute(f"SELECT SongID, Duration, FilePath FROM Songs WHERE SongID IN ({slots})", tuple(ids))
                rows = cursor.fetchall()
        catalog = {}
        for sid, seconds, path in rows:
            try:
                stat = Path(path).stat()
            except (OSError, TypeError):
                continue
            duration = measured_duration(path, stat.st_size, stat.st_mtime_ns, seconds or 0)
            if duration > 0:
                catalog[int(sid)] = duration
        return catalog

    def _tick(self):
        self.timer = None
        try:
            self.hub.sweep()
        finally:
            self._schedule()

    def _schedule(self):
        if self.hub.rooms and (not self.timer or self.timer.cancelled()):
            self.timer = asyncio.get_running_loop().call_later(0.25, self._tick)

    async def _listen(self, connection, ip, username, profile, expires):
        socket, user_id, device = connection.socket, connection.user_id, connection.id
        # One reader and a deadline for the next event. No detached heartbeat tasks.
        clock = asyncio.get_running_loop().time
        window = clock()
        received = 0
        heartbeat = window + self.limits.heartbeat_timeout
        recheck = window + self.limits.recheck_interval
        while True:
            now = clock()
            remaining = expires - time.time()
            if remaining <= 0:
                raise Failure("TOKEN_EXPIRED", 4401)
            if now >= heartbeat:
                raise Failure("HEARTBEAT_TIMEOUT", 4408)
            if now >= recheck:
                if not self.available():
                    raise Failure("DISABLED", 4403)
                if (await self._authorize(ip, username))[0] != user_id:
                    raise Failure("FORBIDDEN", 4403)
                recheck = clock() + self.limits.recheck_interval
                continue
            try:
                async with asyncio.timeout(min(remaining, heartbeat - now, recheck - now)):
                    message = await receive(socket)
            except TimeoutError:
                continue
            now = clock()
            if now - window >= 1:
                received, window = 0, now
            received += 1
            if received > self.limits.messages_per_second:
                raise Failure("RATE_LIMITED", 4429)
            if message["type"] == "PING":
                stamp = message.get("client_ms")
                if stamp is not None and (type(stamp) is not int or not 0 <= stamp < 2**53):
                    raise Failure("INVALID_MESSAGE", 4400)
                heartbeat = now + self.limits.heartbeat_timeout
                self._emit(device, "PONG", client_ms=stamp)
            elif message["type"] == "AUTH":
                raise Failure("INVALID_MESSAGE", 4400)
            else:
                try:
                    if not self.available():
                        raise Failure("DISABLED", 4403)
                    ids = song_ids(message, self.hub.policy.queue_limit)
                    catalog = None
                    if ids:
                        if message["type"] == "CREATE" and user_id in self.hub.users:
                            raise Denied("ALREADY_JOINED")
                        if message["type"] != "CREATE" and device not in self.hub.devices:
                            raise Denied("NOT_IN_ROOM")
                        try:
                            async with asyncio.timeout(self.limits.db_timeout):
                                catalog = await asyncio.to_thread(self._catalog, ids)
                        except Exception as exc:
                            log.warning("Together catalog unavailable (%s)", type(exc).__name__)
                            raise Denied("CATALOG_UNAVAILABLE") from None
                    if expires <= time.time():
                        raise Failure("TOKEN_EXPIRED", 4401)
                    self.hub.command(device, user_id, profile, message, catalog)
                    self._schedule()
                except Denied as exc:
                    req_id = message.get("request_id")
                    extra = {"request_id": req_id.strip()} if isinstance(req_id, str) and 0 < len(req_id.strip()) <= 80 else {}
                    self._emit(device, "REJECT", code=str(exc), **extra)
                    if str(exc) == "STALE" and device in self.hub.devices:
                        room = self.hub.users[user_id]
                        self._emit(device, "STATE", state=room.snapshot(self.hub.clock()))
