"""One registry per ASGI event loop. Only authenticated sockets are addressable."""

from collections import Counter
from contextlib import contextmanager
from dataclasses import dataclass
from uuid import uuid4

from fastapi import WebSocket


@dataclass(frozen=True)
class Connection:
    id: str
    user_id: int
    socket: WebSocket


class Connections:
    def __init__(self):
        self._by_user: dict[int, dict[str, Connection]] = {}
        self._by_ip: Counter[str] = Counter()

    @property
    def total(self) -> int:
        """Includes pending handshakes and clients waiting to authenticate."""
        return self._by_ip.total()

    def for_user(self, user_id: int) -> tuple[Connection, ...]:
        return tuple(self._by_user.get(user_id, {}).values())

    @contextmanager
    def reserve(self, ip: str, limit: int):
        if self._by_ip[ip] >= limit:
            yield False
            return
        self._by_ip[ip] += 1
        try:
            yield True
        finally:
            self._by_ip[ip] -= 1
            if not self._by_ip[ip]:
                del self._by_ip[ip]

    @contextmanager
    def register(self, user_id: int, socket: WebSocket):
        connection = Connection(uuid4().hex, user_id, socket)
        devices = self._by_user.setdefault(user_id, {})
        devices[connection.id] = connection
        try:
            yield connection
        finally:
            del devices[connection.id]
            if not devices:
                del self._by_user[user_id]
