"""Together M1-01 text frames and terminal protocol errors."""

import asyncio
import json
import time

from fastapi import WebSocket, WebSocketDisconnect


_epoch = time.time_ns() - time.monotonic_ns()


def now_ms():
    return (_epoch + time.monotonic_ns()) // 1_000_000


class Failure(Exception):
    def __init__(self, code: str, close_code: int):
        super().__init__(code)
        self.code = code
        self.close_code = close_code


async def receive(socket: WebSocket) -> dict:
    frame = await socket.receive()
    if frame["type"] == "websocket.disconnect":
        raise WebSocketDisconnect(frame["code"])
    text = frame.get("text")
    if text is None:
        raise Failure("TEXT_REQUIRED", 1003)
    if len(text) > 8192 or len(text.encode("utf-8")) > 8192:
        raise Failure("MESSAGE_TOO_LARGE", 1009)
    try:
        message = json.loads(text)
    except (ValueError, RecursionError):
        raise Failure("INVALID_MESSAGE", 4400) from None
    if not isinstance(message, dict) or not isinstance(message.get("type"), str):
        raise Failure("INVALID_MESSAGE", 4400)
    return message


async def send(socket: WebSocket, kind: str, **fields):
    async with asyncio.timeout(5):
        await socket.send_json({"type": kind, "server_time_ms": now_ms(), **fields})


async def reject(socket: WebSocket, failure: Failure):
    # Never expose database errors, token contents or exception messages to the peer.
    try:
        await send(socket, "ERROR", code=failure.code)
    except (WebSocketDisconnect, OSError):
        pass
    try:
        async with asyncio.timeout(2):
            await socket.close(code=failure.close_code, reason=failure.code)
    except (WebSocketDisconnect, OSError, RuntimeError):
        # The transport may already have closed while sending the error.
        pass
