import unittest

from together.rooms import Denied, Hub, Policy


class Rooms(unittest.TestCase):
    def setUp(self):
        self.now = 1000
        self.out = []
        self.hub = Hub(lambda device, kind, **data: self.out.append((device, kind, data)),
                       lambda: self.now, Policy(capacity=3))
        self.call(1, "CREATE")
        self.room = self.hub.users[1]

    def call(self, uid, op, device=None, **fields):
        room = getattr(self, "room", None)
        msg = dict(type=op, room_id=room.id if room else "", request_id=str(len(self.out)))
        if room and op == "JOIN":
            msg["invite"] = room.invite
        msg.update(fields)
        self.hub.command(device or str(uid), uid, (f"U{uid}", ""), msg, {i: 60000 for i in range(1, 11)})

    def advance(self, ms):
        self.now += ms
        self.hub.sweep()

    def test_invite_rotation_expiry_and_capacity(self):
        code = self.room.invite
        self.call(1, "ROTATE_INVITE")
        with self.assertRaisesRegex(Denied, "INVALID_INVITE"):
            self.call(2, "JOIN", invite=code)
        self.call(2, "JOIN")
        self.call(3, "JOIN")
        with self.assertRaisesRegex(Denied, "ROOM_FULL"):
            self.call(4, "JOIN")
        self.advance(86_400_001)
        with self.assertRaisesRegex(Denied, "INVALID_INVITE"):
            self.call(4, "JOIN")
        self.assertNotIn("invite", self.room.snapshot(self.now))

    def test_membership_isolation_and_devices(self):
        self.call(1, "RESUME_ROOM", device="phone")
        self.hub.detach("1")
        self.assertEqual(self.room.members[1].devices, {"phone"})
        with self.assertRaises(Denied):
            self.call(1, "GET_STATE")
        with self.assertRaises(Denied):
            self.call(2, "RESUME_ROOM")
        self.call(1, "LEAVE", device="phone")
        self.advance(300001)
        self.assertFalse(self.hub.rooms)

    def test_recover_is_account_bound(self):
        self.hub.detach("1")
        self.call(1, "RECOVER", device="fresh")
        self.assertEqual(self.room.members[1].devices, {"fresh"})
        with self.assertRaises(Denied):
            self.call(2, "RECOVER", device="other")
        self.call(1, "SETTINGS", device="fresh", preset="radio")
        self.call(2, "JOIN")
        with self.assertRaisesRegex(Denied, "NO_PERMISSION"):
            self.call(2, "VOTE")

    def test_failover_and_grace(self):
        self.call(2, "JOIN")
        self.call(3, "JOIN")
        self.hub.detach("1")
        self.hub.detach("2")
        self.advance(31000)
        self.assertNotIn(2, self.room.members)
        self.assertEqual(self.room.owner, 1)
        self.call(1, "RESUME_ROOM")
        self.hub.detach("1")
        self.advance(60001)
        self.assertEqual(self.room.owner, 3)
        self.call(3, "CLOSE")
        self.assertFalse(self.hub.devices)
        self.assertFalse(self.hub.rooms)

    def test_revisions_and_end_once(self):
        for sid in (1, 2, 3):
            self.call(1, "ADD", song_id=sid)
        p = self.room.player
        self.call(1, "NEXT", revision=1, request_id="skip")
        self.call(1, "NEXT", revision=1, request_id="skip")
        with self.assertRaisesRegex(Denied, "STALE"):
            self.call(1, "NEXT", revision=1)
        self.assertEqual(p.current["song_id"], 2)
        old = p.id
        self.advance(59900)
        self.call(1, "ENDED", playback_id=old)
        with self.assertRaisesRegex(Denied, "STALE"):
            self.call(1, "ENDED", playback_id=old)
        self.assertEqual(p.current["song_id"], 3)

    def test_mid_track_pause_and_seek(self):
        self.call(1, "ADD", song_id=1)
        self.advance(10000)
        self.call(2, "JOIN")
        self.assertEqual(self.out[-1][2]["state"]["progress_ms"], 10000)
        self.call(1, "PAUSE", revision=1)
        self.advance(12345)
        self.call(3, "JOIN")
        self.assertEqual(self.out[-1][2]["state"]["progress_ms"], 10000)
        self.call(1, "SEEK", revision=2, position_ms=30100)
        self.call(1, "RESUME", revision=3)
        self.advance(1000)
        self.assertEqual(self.room.player.progress(self.now), 31100)

    def test_modes_queue_and_permissions(self):
        self.call(2, "JOIN")
        self.call(2, "ADD", song_id=2)
        with self.assertRaisesRegex(Denied, "NO_PERMISSION"):
            self.call(2, "RESUME", revision=1)
        self.call(1, "SETTINGS", preset="shared")
        self.call(2, "RESUME", revision=1)
        self.call(1, "ADD", song_id=1)
        p = self.room.player
        self.call(1, "MODE", mode="turn", revision=p.revision)
        self.assertEqual(p.upcoming["user_id"], 1)
        self.call(2, "MOVE", entry_id=p.current["entry_id"], index=1, queue_revision=2)
        with self.assertRaisesRegex(Denied, "STALE"):
            self.call(2, "CLEAR", queue_revision=2)
        for mode in ("shuffle", "one", "loop", "order"):
            self.call(1, "MODE", mode=mode, revision=p.revision)
            before = p.upcoming
            self.advance(60000)
            if before:
                self.assertEqual(p.current, before)
        self.call(1, "CLEAR", queue_revision=p.queue_revision)
        self.assertFalse(p.playing)
        self.call(1, "SETTINGS", preset="radio")
        with self.assertRaisesRegex(Denied, "NO_PERMISSION"):
            self.call(2, "ADD", song_id=1)

    def test_votes_chat_and_limits(self):
        self.call(1, "ADD", song_id=1)
        self.call(2, "JOIN")
        p = self.room.player
        pid = p.id
        for _ in range(2):
            self.call(1, "VOTE", playback_id=pid)
        self.assertEqual(p.id, pid)
        self.call(2, "VOTE", playback_id=pid)
        self.assertNotEqual(p.id, pid)
        for _ in range(4):
            self.call(2, "CHAT", text="hi")
        with self.assertRaisesRegex(Denied, "CHAT_LIMIT"):
            self.call(2, "CHAT", text="hi")
        self.call(1, "DELETE_MESSAGE", id=self.room.events[-1]["id"])
        self.call(1, "SETTINGS", chat=False)
        with self.assertRaisesRegex(Denied, "CHAT_DISABLED"):
            self.call(2, "EMOJI", text="🎵")

    def test_transfer_admin_and_kick(self):
        self.call(2, "JOIN")
        self.call(3, "JOIN")
        with self.assertRaises(Denied):
            self.call(2, "CLOSE")
        self.call(1, "ADMIN", user_id=2, enabled=True)
        with self.assertRaises(Denied):
            self.call(2, "KICK", user_id=1)
        self.call(2, "KICK", user_id=3)
        self.assertNotIn(3, self.hub.users)
        self.call(1, "TRANSFER", user_id=2)
        self.assertEqual(self.room.owner, 2)
