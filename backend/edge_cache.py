"""Private pull protocol for the MusicCloud relay. Playback always authenticates first."""
import asyncio
import hashlib
import hmac
import logging
import re
import threading
import time
from contextlib import closing
from pathlib import Path

from fastapi import HTTPException, Request
from fastapi.responses import StreamingResponse
from together.prefetch import targets

log = logging.getLogger(__name__)


def key_for(sid, path, stat):
    return hashlib.sha256(repr((sid, str(path), stat.st_size, stat.st_mtime_ns)).encode()).hexdigest()


class Edge:
    def __init__(self, state, connect):
        self.connect = connect
        self.secret = None
        self.pause_file = None
        if state:
            token = (Path(state) / "relay-token").read_bytes().strip()
            proxy = hmac.new(token, b"musiccloud-public-proxy-v1", "sha256").hexdigest()
            self.secret = hmac.new(proxy.encode(), b"musiccloud-cache-v1", "sha256").hexdigest()
            self.pause_file = Path(state) / "cache.paused"
        self.seen = 0
        self.ready = frozenset()
        self.plan = {}
        self.stats = {}
        self.lock = threading.Lock()
        self.hits = self.misses = 0
        self.paused = bool(self.pause_file and self.pause_file.exists())
        self.hot = []
        self.refresh = 0
        self.protected = set()

    def check(self, request: Request):
        if (not self.secret or request.client.host not in ("127.0.0.1", "::1")
                or not hmac.compare_digest(request.headers.get("x-mc-worker", "").encode(), self.secret.encode())):
            raise HTTPException(404)

    def online(self):
        return self.seen > 0 and time.monotonic() - self.seen < 18

    def status(self):
        return dict(online=self.online(), paused=self.paused, hits=self.hits, misses=self.misses,
                    queued=len(self.plan.keys() - self.ready),
                    cached=len(self.ready), **self.stats)

    def report(self, data):
        self.seen = time.monotonic()
        self.ready = frozenset(k for k in data["ready"] if re.fullmatch("[0-9a-f]{64}", k))
        self.stats = {k: int(data.get(k, 0)) for k in ("used", "limit", "free", "pulled", "errors", "active")}
        return dict(jobs=[] if self.paused else [
            dict(key=k, size=v[1], urgent=v[2]) for k, v in self.plan.items() if k not in self.ready
        ], protect=list(self.protected | self.plan.keys()))

    def candidates(self, urgent, current):
        now = time.monotonic()
        with closing(self.connect(login_timeout=4)) as conn, closing(conn.cursor()) as cursor:
            conn.timeout = 5
            if now >= self.refresh:
                cursor.execute("""SELECT TOP 12 SongID FROM PlayStats
                    WHERE LastPlayed >= DATEADD(day,-7,GETDATE())
                    GROUP BY SongID HAVING SUM(play_count)>=2
                    ORDER BY COUNT(*) DESC, SUM(play_count) DESC, MAX(LastPlayed) DESC""")
                self.hot = [int(row[0]) for row in cursor.fetchall()]
                self.refresh = now + 900
            ids = list(dict.fromkeys(sorted(urgent) + self.hot + sorted(current)))[:500]
            if not ids:
                return {}, set()
            cursor.execute("SELECT SongID,FilePath FROM Songs WHERE SongID IN (" +
                           ",".join("?" for _ in ids) + ")", tuple(ids))
            paths = dict((int(row[0]), row[1]) for row in cursor.fetchall())
        plan, protected = {}, set()
        hot_budget = 512 * 1024**2
        for sid in ids:
            try:
                path = Path(paths[sid])
                stat = path.stat()
            except (KeyError, OSError, TypeError):
                continue
            key = key_for(sid, path, stat)
            if sid in current:
                protected.add(key)
            if sid not in urgent and sid in self.hot:
                if stat.st_size > hot_budget:
                    continue
                hot_budget -= stat.st_size
            if (sid in urgent or sid in self.hot) and 0 < stat.st_size <= 512 * 1024**2:
                plan[key] = (path, stat.st_size, sid in urgent, sid)
        return plan, protected

    async def run(self, hub):
        since, previous, due = {}, None, 0
        while True:
            await asyncio.sleep(1)
            if self.paused or not self.online():
                self.plan, previous = {}, None
                continue
            wanted, current = targets(hub.rooms.values())
            now = time.monotonic()
            since = {sid: since.get(sid, now) for sid in wanted}
            urgent = {sid for sid in wanted if now - since[sid] >= 5}
            if previous == (urgent, current) and now < due:
                continue
            try:
                self.plan, self.protected = await asyncio.to_thread(self.candidates, urgent, current)
                previous, due = (urgent, current), now + 60
            except Exception as exc:
                log.warning("Cache scheduler unavailable: %s", type(exc).__name__)
                self.plan = {}
                await asyncio.sleep(5)

    def download(self, key):
        if self.paused or key not in self.plan:
            raise HTTPException(404)
        path, size, _, sid = self.plan[key]
        if key_for(sid, path, path.stat()) != key:
            raise HTTPException(409)
        with path.open("rb") as f:
            digest = hashlib.file_digest(f, "sha256").hexdigest()

        def chunks():
            with path.open("rb") as f:
                while block := f.read(128 * 1024):
                    if self.paused or key not in self.plan:
                        return
                    yield block
        return StreamingResponse(chunks(), headers={"Content-Length": str(size), "X-MC-SHA256": digest,
                                                    "Cache-Control": "no-store"})

    def hit(self, request, sid, path, stat):
        if (not request.scope.get("mc_proxy") or request.headers.get("x-mc-edge") != "1"
                or not self.online() or self.paused):
            return None
        key = key_for(sid, path, stat)
        with self.lock:
            if key not in self.ready:
                self.misses += 1
                return None
            self.hits += 1
        return "/_mc_audio/" + key
