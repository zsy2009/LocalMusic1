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
        self.hub.command(device or str(uid), uid, (f"U{uid}", ""), msg)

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
