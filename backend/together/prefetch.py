"""Opt-in, single-process Together rehearsal with a disposable local cache."""
import asyncio
import logging
import tempfile
import threading
import time
from pathlib import Path

log = logging.getLogger(__name__)


def targets(rooms):
    """Read authoritative upcoming entries without advancing or rerolling shuffle."""
    wanted, current = set(), set()
    for room in rooms:
        player = room.player
        if not player.current:
            continue
        sid = player.current["song_id"]
        current.add(sid)
        if (player.playing and player.upcoming and player.upcoming["song_id"] != sid
                and sum(bool(m.devices) for m in room.members.values()) >= 2):
            wanted.add(player.upcoming["song_id"])
    return wanted, current


def version(path):
    stat = path.stat()
    return path, stat.st_size, stat.st_mtime_ns


class PreviewCache:
    def __init__(self, resolve, root, *, limit=1024**3, rate=2_500_000):
        self.resolve = resolve
        self.directory = tempfile.TemporaryDirectory(prefix="together-", dir=root)
        self.limit, self.rate = limit, rate
        self.entries = {}
        self.lock = threading.Lock()
        self.protected = set()
        self.active = None
        self.retry = {}

    def open_audio(self, sid, source, stat):
        # Called only after the normal authorization and source lookup.
        with self.lock:
            item = self.entries.get(sid)
            if item and item[0] == (source, stat.st_size, stat.st_mtime_ns):
                try:
                    if item[1].stat().st_size == stat.st_size:
                        handle = item[1].open("rb")
                        log.info("Together preview hit song=%s", sid)
                        return handle
                except OSError:
                    pass
        return source.open("rb")

    def fill(self, sid, stop):
        source = self.resolve(sid)
        key = version(source)
        size = key[1]
        if not 0 < size <= self.limit or stop.is_set():
            return
        root = Path(self.directory.name)
        final = root / f"{sid}.audio"
        partial = final.with_suffix(".part")
        with self.lock:
            if (self.entries.get(sid, (None,))[0] == key and final.is_file()
                    and final.stat().st_size == size):
                return
            used = sum(v[0][1] for v in self.entries.values())
            for old in list(self.entries):
                if old != sid and (old in self.protected or used + size <= self.limit):
                    continue
                old_key, path = self.entries[old]
                path.unlink(missing_ok=True)
                used -= old_key[1]
                del self.entries[old]
            if used + size > self.limit:
                return
        try:
            copied = 0
            start = time.monotonic()
            with source.open("rb") as src, partial.open("xb") as dest:
                while copied < size:
                    if stop.is_set():
                        return
                    block = src.read(min(128 * 1024, size - copied))
                    if not block:
                        raise IOError("short source")
                    copied += dest.write(block)
                    if stop.wait(max(0, start + copied / self.rate - time.monotonic())):
                        return
            if version(source) != key or partial.stat().st_size != size:
                raise IOError("source changed or incomplete copy")
            with self.lock:
                if not stop.is_set():
                    partial.replace(final)
                    self.entries[sid] = key, final
                    log.info("Together preview ready song=%s bytes=%s", sid, size)
        finally:
            partial.unlink(missing_ok=True)

    def update(self, rooms, now):
        wanted, current = targets(rooms)
        self.protected = wanted | current
        self.retry = {sid: self.retry.get(sid, now + 5) for sid in wanted}
        if self.active:
            sid, stop, task = self.active
            if sid not in wanted:
                stop.set()
            if not task.done():
                return
            self.active = None
            try:
                task.result()
            except Exception as exc:
                log.warning("Together preview skipped song=%s (%s)", sid, type(exc).__name__)
            if sid in wanted and not stop.is_set():
                self.retry[sid] = now + 60
        if wanted:
            sid = min(wanted, key=self.retry.get)
            if now >= self.retry[sid]:
                stop = threading.Event()
                self.active = sid, stop, asyncio.create_task(asyncio.to_thread(self.fill, sid, stop))

    async def run(self, hub):
        try:
            while True:
                self.update(hub.rooms.values(), time.monotonic())
                await asyncio.sleep(0.5)
        finally:
            if self.active:
                _, stop, task = self.active
                stop.set()
                await asyncio.gather(task, return_exceptions=True)
            await asyncio.to_thread(self.directory.cleanup)
