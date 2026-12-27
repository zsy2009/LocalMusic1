"""Authenticated WebSocket endpoint. SQL work runs off the event loop."""

import asyncio
import logging
import os
import time
from contextlib import closing
from dataclasses import dataclass

import jwt
from fastapi import APIRouter, HTTPException, WebSocket, WebSocketDisconnect

from .connections import Connections
from .protocol import Failure, receive, reject, send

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


class Together:
    def __init__(self, connect, fetch_active_ban, load_auth_user, decode_token):
        self.connect = connect
        self.fetch_active_ban = fetch_active_ban
        self.load_auth_user = load_auth_user
        self.decode_token = decode_token
        self.connections = Connections()
        self.limits = Limits()
        origins = os.getenv("MUSICCLOUD_TOGETHER_ORIGINS", "https://music.yuzusoft.cn")
        self.origins = {value.strip() for value in origins.split(",") if value.strip()}
        self.router = APIRouter()
        self.router.add_api_websocket_route("/api/ws", self.endpoint)

    def _check(self, ip: str, username: str | None):
        # Cancelling an asyncio wait cannot stop an ODBC call already running in a thread.
        with closing(self.connect(login_timeout=self.limits.db_timeout)) as conn:
            conn.timeout = self.limits.db_timeout
            with closing(conn.cursor()) as cursor:
                if self.fetch_active_ban(cursor, "ip", ip, "stream"):
                    raise Failure("FORBIDDEN", 4403)
                if username is not None:
                    return self.load_auth_user(cursor, username, "stream")["UserID"]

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
        if (not socket.client or not socket.client.host or socket.scope["query_string"]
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
                user_id = await self._authorize(ip, username)
        except TimeoutError:
            raise Failure("AUTH_TIMEOUT", 4408) from None
        if expires <= time.time():
            raise Failure("TOKEN_EXPIRED", 4401)

        with self.connections.register(user_id, socket) as connection:
            await send(socket, "AUTH_SUCCESS", user_id=user_id, connection_id=connection.id,
                       heartbeat_timeout_ms=int(self.limits.heartbeat_timeout * 1000))
            await self._listen(socket, ip, username, user_id, expires)

    async def _listen(self, socket: WebSocket, ip: str, username: str, user_id: int, expires: int):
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
                if await self._authorize(ip, username) != user_id:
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
            if message != {"type": "PING"}:
                raise Failure("INVALID_MESSAGE", 4400)
            heartbeat = now + self.limits.heartbeat_timeout
            await send(socket, "PONG")
