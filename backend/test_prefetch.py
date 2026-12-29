import asyncio
import tempfile
import threading
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

from together.playback import Playback
from together.prefetch import PreviewCache, targets


class PreviewTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        root = self.enterContext(tempfile.TemporaryDirectory())
        self.source = Path(root) / "fixture.flac"
        self.source.write_bytes(bytes(range(128)))
        self.resolve = Mock(return_value=self.source)
        self.cache = PreviewCache(self.resolve, root, limit=256, rate=10**8)
        self.addCleanup(self.cache.directory.cleanup)
        self.player = Playback(0)
        self.player.configure(dict(type="CREATE", songs=[1, 2, 3], playing=True),
                              1, "a", {1: 60000, 2: 60000, 3: 60000}, 10, 0)
        self.members = {1: SimpleNamespace(devices={"a", "b"}), 2: SimpleNamespace(devices={"c"})}
        self.room = SimpleNamespace(player=self.player, members=self.members)

    def test_online_accounts_and_shuffle(self):
        self.members[2].devices.clear()
        self.assertEqual(targets([self.room])[0], set())
        self.members[2].devices.add("c")
        self.player.set_preset("radio")
        self.player.mode = "shuffle"
        self.player.upcoming = self.player.queue[2]
        self.player.choose = Mock(side_effect=AssertionError("reroll"))
        self.assertEqual(targets([self.room]), ({3}, {1}))
        self.player.playing = False
        self.assertFalse(targets([self.room])[0])

    async def test_debounce_reorder_and_shared_job(self):
        cache = self.cache
        rooms = [self.room, self.room]
        cache.update(rooms, 0)
        self.player.upcoming = self.player.queue[2]
        cache.update(rooms, 4)
        cache.update(rooms, 8)
        self.assertIsNone(cache.active)
        cache.update(rooms, 9)
        await cache.active[2]
        cache.update(rooms, 10)
        self.resolve.assert_called_once_with(3)
        self.assertEqual(cache.entries[3][1].read_bytes(), self.source.read_bytes())

    async def test_close_cancels_partial(self):
        cache = self.cache
        cache.rate = 1
        cache.update([self.room], 0)
        cache.update([self.room], 5)
        partial = Path(cache.directory.name) / "2.part"
        async with asyncio.timeout(3):
            while not partial.exists():
                await asyncio.sleep(.01)
            cache.update([], 6)
            await cache.active[2]
        self.assertFalse(partial.exists())
        self.assertFalse(cache.entries)

    def test_protected_eviction_and_stale_source(self):
        cache = self.cache
        cache.protected = {1}
        for sid in (1, 2, 3):
            cache.fill(sid, threading.Event())
        self.assertEqual(set(cache.entries), {1, 3})
        self.source.write_bytes(b"updated")
        with cache.open_audio(1, self.source, self.source.stat()) as f:
            self.assertEqual(f.read(), b"updated")
