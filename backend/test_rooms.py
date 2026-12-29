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
        self.advance(1500 + 59900)
        self.call(1, "ENDED", playback_id=old)
        with self.assertRaisesRegex(Denied, "STALE"):
            self.call(1, "ENDED", playback_id=old)
        self.assertEqual(p.current["song_id"], 3)

    def test_mid_track_pause_and_seek(self):
        self.call(1, "ADD", song_id=1)
        self.advance(1500 + 10000)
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
        with self.assertRaisesRegex(Denied, "NO_PERMISSION"):
            self.call(1, "MODE", mode="loop", revision=p.revision)
        self.call(1, "SETTINGS", preset="radio", rights=["manage"])
        self.call(1, "MODE", mode="turn", revision=p.revision)
        self.assertEqual(p.upcoming["user_id"], 1)
        self.call(2, "MOVE", entry_id=p.current["entry_id"], index=1, queue_revision=2)
        with self.assertRaisesRegex(Denied, "STALE"):
            self.call(1, "CLEAR", queue_revision=2)
        for mode in ("shuffle", "one", "loop", "order"):
            self.call(1, "MODE", mode=mode, revision=p.revision)
            before = p.upcoming
            self.advance(1500 + 60000)
            if before:
                self.assertEqual(p.current, before)
        self.call(1, "CLEAR", queue_revision=p.queue_revision)
        self.assertFalse(p.playing)
        self.call(1, "SETTINGS", preset="radio")
        with self.assertRaisesRegex(Denied, "NO_PERMISSION"):
            self.call(2, "ADD", song_id=1)

    def test_requests_play_in_order_and_wait_for_more(self):
        self.call(2, "JOIN")
        p = self.room.player
        for sid in (1, 2, 3):
            self.call(2, "ADD", song_id=sid)
        self.call(1, "PLAY", song_id=4, revision=p.revision)
        self.assertEqual([e["song_id"] for e in p.queue], [4, 2, 3])
        chosen = p.queue[-1]
        self.call(1, "SELECT", entry_id=chosen["entry_id"], revision=p.revision)
        self.assertIs(p.current, chosen)
        self.assertEqual(p.current["user_id"], 2)
        self.assertEqual([e["song_id"] for e in p.queue], [3, 2])
        self.assertEqual(p.upcoming["song_id"], 2)
        self.call(1, "PLAY_NEXT", song_id=5, revision=p.revision, queue_revision=p.queue_revision)
        self.assertEqual([e["song_id"] for e in p.queue], [3, 5, 2])
        self.call(1, "NEXT", revision=p.revision)
        self.assertEqual(p.current["song_id"], 5)
        self.call(1, "PREVIOUS", revision=p.revision)
        self.assertEqual([e["song_id"] for e in p.queue], [3, 5, 2])
        self.advance(61500 * 3)
        self.assertFalse(p.playing)
        self.assertIsNone(p.current)
        self.assertFalse(p.queue)
        self.assertEqual([e["song_id"] for e in p.history], [1, 4, 3, 5, 2])
        self.call(2, "ADD", song_id=6)
        self.assertEqual(p.current["song_id"], 6)
        self.assertTrue(p.start_pending)
        self.call(1, "NEXT", revision=p.revision)
        self.assertFalse(p.playing)
        self.assertFalse(p.queue)

    def test_cancel_only_pending_request_by_owner_or_requester(self):
        self.call(2, "JOIN")
        self.call(3, "JOIN")
        p = self.room.player
        self.call(1, "ADD", song_id=1)
        self.call(2, "ADD", song_id=2)
        self.call(3, "ADD", song_id=2)
        def cancel(uid, item):
            self.call(uid, "REMOVE", entry_id=item["entry_id"], queue_revision=p.queue_revision)
        cancel(2, p.upcoming)
        self.assertEqual(p.upcoming["user_id"], 3)
        self.call(1, "SETTINGS", preset="shared")
        with self.assertRaisesRegex(Denied, "NO_PERMISSION"):
            cancel(2, p.upcoming)
        with self.assertRaisesRegex(Denied, "NO_PERMISSION"):
            self.call(2, "CLEAR", queue_revision=p.queue_revision)
        with self.assertRaisesRegex(Denied, "STALE"):
            cancel(1, p.current)
        with self.assertRaisesRegex(Denied, "BAD_TARGET"):
            self.call(2, "MOVE", entry_id=p.upcoming["entry_id"], index=0, queue_revision=p.queue_revision)
        cancel(1, p.upcoming)
        self.assertIsNone(p.upcoming)
        self.assertEqual(p.current["song_id"], 1)

    def test_common_start_and_legacy_release(self):
        self.call(1, "ADD", song_id=1)
        self.call(1, "ADD", song_id=2)
        p = self.room.player
        first = p.state(self.now)
        self.assertFalse(first["playing"])
        self.assertEqual(first["start_at_ms"], self.now + 1500)
        self.advance(900)
        self.call(2, "JOIN")
        self.assertEqual(self.out[-1][2]["state"]["start_at_ms"], first["start_at_ms"])
        self.call(1, "RATE", revision=p.revision, playback_rate=2)
        self.advance(599)
        self.assertEqual(p.progress(self.now), 0)
        self.out.clear()
        self.advance(1)
        self.assertEqual({d for d, _, _ in self.out}, {"1", "2"})
        self.assertTrue(all(msg["state"]["playing"] for _, _, msg in self.out))
        self.assertIsNone(p.state(self.now)["start_at_ms"])
        self.advance(100)
        self.assertEqual(p.progress(self.now), 200)
        self.advance(29900)
        self.assertNotEqual(p.id, first["playback_id"])
        self.assertEqual(p.current["song_id"], 2)
        self.assertEqual(p.state(self.now)["start_at_ms"], self.now + 1500)

    def test_pending_skip_pause_and_seek(self):
        self.call(1, "ADD", song_id=1)
        self.call(1, "ADD", song_id=2)
        p = self.room.player
        self.advance(1000)
        self.call(1, "NEXT", revision=p.revision)
        self.advance(600)
        self.assertFalse(p.state(self.now)["playing"])
        self.call(1, "PAUSE", revision=p.revision)
        self.advance(1800)
        self.assertFalse(p.playing)
        self.assertIsNone(p.state(self.now)["start_at_ms"])
        self.call(1, "RESUME", revision=p.revision)
        self.assertEqual(p.state(self.now)["start_at_ms"], self.now + 1500)
        self.call(1, "SEEK", revision=p.revision, position_ms=5000)
        self.assertIsNone(p.state(self.now)["start_at_ms"])
        self.advance(100)
        self.assertEqual(p.progress(self.now), 5100)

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

    def test_smart_prepare_fast_all_ready(self):
        hub = Hub(lambda device, kind, **data: self.out.append((device, kind, data)),
                  lambda: self.now, Policy(capacity=4))
        hub.command("1", 1, ("U1", ""), dict(type="CREATE", songs=[1, 2], playing=True, supports_ready=True), {1: 60000, 2: 60000})
        room = hub.users[1]
        hub.command("2", 2, ("U2", ""), dict(type="JOIN", room_id=room.id, invite=room.invite, supports_ready=True), {1: 60000, 2: 60000})
        p = room.player
        st0 = p.state(self.now)
        self.assertEqual(st0["playback_phase"], "PREPARING")
        self.assertIsNotNone(st0["prepare"])
        self.assertEqual(st0["prepare"]["participant_count"], 2)
        self.assertEqual(st0["prepare"]["ready_count"], 0)
        self.now += 100
        hub.command("1", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r1", playback_id=p.id, status="ready"))
        self.assertEqual(p.state(self.now)["playback_phase"], "PREPARING")
        self.assertEqual(p.state(self.now)["prepare"]["ready_count"], 1)
        hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="r2", playback_id=p.id, status="ready"))
        st1 = p.state(self.now)
        self.assertEqual(st1["playback_phase"], "SCHEDULED")
        self.assertEqual(st1["start_at_ms"], 1500)  # prepare_started(1000) + MIN_PREPARE_MS(500)
        self.now = 1500
        hub.sweep()
        st2 = p.state(self.now)
        self.assertEqual(st2["playback_phase"], "PLAYING")
        self.assertTrue(st2["playing"])
        self.assertIsNone(st2["prepare"])

    def test_smart_prepare_slow_member_and_max_cap(self):
        hub = Hub(lambda device, kind, **data: self.out.append((device, kind, data)),
                  lambda: self.now, Policy(capacity=4))
        hub.command("1", 1, ("U1", ""), dict(type="CREATE", songs=[1, 2], playing=True, supports_ready=True), {1: 60000, 2: 60000})
        room = hub.users[1]
        hub.command("2", 2, ("U2", ""), dict(type="JOIN", room_id=room.id, invite=room.invite, supports_ready=True), {1: 60000, 2: 60000})
        p = room.player
        self.now += 100
        hub.command("1", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r1", playback_id=p.id, status="ready"))
        self.now += 2100  # elapsed 2200ms
        hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="r2", playback_id=p.id, status="ready"))
        self.assertEqual(p.state(self.now)["start_at_ms"], self.now + 350)  # START_LEAD_MS
        self.now += 350
        hub.sweep()
        self.assertTrue(p.state(self.now)["playing"])
        # Next track: member 2 never reports READY -> hard cap at 4000ms total
        start_t = self.now
        hub.command("1", 1, ("U1", ""), dict(type="NEXT", room_id=room.id, request_id="n1", revision=p.revision))
        hub.command("1", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r3", playback_id=p.id, status="ready"))
        self.now = start_t + 3999
        hub.sweep()
        self.assertFalse(p.state(self.now)["playing"])
        self.now = start_t + 4000
        hub.sweep()
        self.assertTrue(p.state(self.now)["playing"])

    def test_smart_prepare_standby_failed_disconnect_and_leave(self):
        hub = Hub(lambda device, kind, **data: self.out.append((device, kind, data)),
                  lambda: self.now, Policy(capacity=4))
        hub.command("1", 1, ("U1", ""), dict(type="CREATE", songs=[1, 2, 3], playing=True, supports_ready=True), {1: 60000, 2: 60000, 3: 60000})
        room = hub.users[1]
        hub.command("2", 2, ("U2", ""), dict(type="JOIN", room_id=room.id, invite=room.invite, supports_ready=True), {1: 60000, 2: 60000, 3: 60000})
        p = room.player
        hub.command("1", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r1", playback_id=p.id, status="ready"))
        hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="r2", playback_id=p.id, status="standby"))
        st = p.state(self.now)
        self.assertEqual(st["playback_phase"], "SCHEDULED")
        self.assertEqual(st["prepare"]["participant_count"], 1)
        self.assertEqual(st["prepare"]["ready_count"], 1)
        snap = room.snapshot(self.now)
        m2 = next(m for m in snap["members"] if m["user_id"] == 2)
        self.assertEqual(m2["ready_state"], "away")
        # Next track: member 2 returns then disconnects mid-prepare -> no blocking
        self.now += 600
        hub.sweep()
        hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="r2b", playback_id=p.id, status="ready"))
        hub.command("1", 1, ("U1", ""), dict(type="NEXT", room_id=room.id, request_id="n1", revision=p.revision))
        hub.command("1", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r3", playback_id=p.id, status="ready"))
        self.assertEqual(p.state(self.now)["playback_phase"], "PREPARING")
        hub.detach("2")
        self.assertEqual(p.state(self.now)["playback_phase"], "SCHEDULED")
        # Failed status also stops blocking
        hub.command("2", 2, ("U2", ""), dict(type="RESUME_ROOM", room_id=room.id, supports_ready=True))
        self.now += 600
        hub.sweep()
        hub.command("1", 1, ("U1", ""), dict(type="NEXT", room_id=room.id, request_id="n2", revision=p.revision))
        hub.command("1", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r4", playback_id=p.id, status="ready"))
        hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="r5", playback_id=p.id, status="failed"))
        self.assertEqual(p.state(self.now)["playback_phase"], "SCHEDULED")

    def test_smart_prepare_multi_device_stale_duplicate_and_cross_room(self):
        out = []
        hub = Hub(lambda device, kind, **data: out.append((device, kind, data)),
                  lambda: self.now, Policy(capacity=4))
        hub.command("1a", 1, ("U1", ""), dict(type="CREATE", songs=[1, 2], playing=True, supports_ready=True), {1: 60000, 2: 60000})
        room = hub.users[1]
        hub.command("1b", 1, ("U1", ""), dict(type="RESUME_ROOM", room_id=room.id, supports_ready=True))
        p = room.player
        out.clear()
        # Stale playback_id is ignored with zero broadcasts
        hub.command("1a", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="s1", playback_id="stale-id", status="ready"))
        self.assertEqual(len(out), 0)
        # First device ready -> still waiting for second device before 1500ms
        hub.command("1a", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r1", playback_id=p.id, status="ready"))
        self.assertEqual(p.state(self.now)["playback_phase"], "PREPARING")
        before = len(out)
        # Duplicate READY causes zero extra broadcasts
        hub.command("1a", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r1dup", playback_id=p.id, status="ready"))
        self.assertEqual(len(out), before)
        # Second device ready -> locked
        hub.command("1b", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r2", playback_id=p.id, status="ready"))
        self.assertEqual(p.state(self.now)["playback_phase"], "SCHEDULED")
        # Cross-room READY rejected
        with self.assertRaisesRegex(Denied, "NOT_IN_ROOM"):
            hub.command("1a", 1, ("U1", ""), dict(type="READY", room_id="wrong-room", request_id="r3", playback_id=p.id, status="ready"))

    def test_smart_prepare_mixed_new_and_legacy_room(self):
        hub = Hub(lambda *args, **kwargs: None, lambda: self.now, Policy(capacity=4))
        # Owner is capable, peer is legacy (no supports_ready)
        hub.command("1", 1, ("U1", ""), dict(type="CREATE", songs=[1, 2], playing=True, supports_ready=True), {1: 60000, 2: 60000})
        room = hub.users[1]
        hub.command("2", 2, ("U2", ""), dict(type="JOIN", room_id=room.id, invite=room.invite), {1: 60000, 2: 60000})
        p = room.player
        self.now += 50
        hub.command("1", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r1", playback_id=p.id, status="ready"))
        # Legacy floor of 1500ms is preserved even when capable client is ready early
        self.assertEqual(p.state(self.now)["start_at_ms"], 1000 + 1500)
        self.now = 2500
        hub.sweep()
        self.assertTrue(p.state(self.now)["playing"])
        # Next track: capable client is slow (ready at +2100ms) -> waits for capable client up to 4000ms
        hub.command("1", 1, ("U1", ""), dict(type="NEXT", room_id=room.id, request_id="n1", revision=p.revision))
        self.now += 2100
        hub.command("1", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r2", playback_id=p.id, status="ready"))
        self.assertEqual(p.state(self.now)["start_at_ms"], self.now + 350)

    def test_concurrent_operations_and_chat_client_id(self):
        self.call(2, "JOIN")
        self.call(3, "JOIN")
        self.call(1, "ADMIN", user_id=2, enabled=True)
        p = self.room.player
        for sid in (1, 2, 3, 4):
            self.call(2, "ADD", song_id=sid)
        self.call(3, "ADD", song_id=2)  # duplicate song_id by user 3
        rev = p.revision
        # Owner and admin simultaneously click NEXT with same revision -> advances exactly once
        self.call(1, "NEXT", revision=rev, request_id="owner-next")
        with self.assertRaisesRegex(Denied, "STALE"):
            self.call(2, "NEXT", revision=rev, request_id="admin-next")
        self.assertEqual(p.current["song_id"], 2)
        # Concurrent REMOVE on same entry_id removes once and preserves other user's duplicate song_id entry
        target_entry = next(e for e in p.queue if e["song_id"] == 2 and e["user_id"] == 3)
        qrev = p.queue_revision
        self.call(1, "REMOVE", entry_id=target_entry["entry_id"], queue_revision=qrev, request_id="rm1")
        with self.assertRaisesRegex(Denied, "STALE"):
            self.call(3, "REMOVE", entry_id=target_entry["entry_id"], queue_revision=qrev, request_id="rm2")
        # Simultaneous VOTE majority + owner NEXT
        pid = p.id
        self.call(2, "VOTE", playback_id=pid, request_id="v1")
        self.call(3, "VOTE", playback_id=pid, request_id="v2")  # majority reached -> skips to song 3
        self.assertEqual(p.current["song_id"], 3)
        with self.assertRaisesRegex(Denied, "STALE"):
            self.call(1, "NEXT", revision=p.revision - 1, request_id="late-next")
        # Chat client_id idempotency: retry with new request_id does not duplicate or consume quota
        before_chats = sum(1 for e in self.room.events if e["kind"] == "CHAT")
        self.call(2, "CHAT", text="hello", client_id="cid-1", request_id="chat-req-1")
        self.call(2, "CHAT", text="hello", client_id="cid-1", request_id="chat-req-1-retry")
        after_retry = [e for e in self.room.events if e["kind"] == "CHAT"]
        self.assertEqual(len(after_retry) - before_chats, 1)
        self.assertEqual(after_retry[-1]["client_id"], "cid-1")
        # User intentionally sending identical text twice with different client_ids produces 2 messages
        self.call(2, "CHAT", text="hello", client_id="cid-2", request_id="chat-req-2")
        self.call(2, "CHAT", text="hello", client_id="cid-3", request_id="chat-req-3")
        self.call(2, "CHAT", text="hello", client_id="cid-4", request_id="chat-req-4")
        self.assertEqual(sum(1 for e in self.room.events if e["kind"] == "CHAT") - before_chats, 4)
        # 5th distinct message in 5s is rate-limited
        with self.assertRaisesRegex(Denied, "CHAT_LIMIT"):
            self.call(2, "CHAT", text="hello", client_id="cid-5", request_id="chat-req-5")
        # Retrying an already-accepted client_id even when at limit still succeeds idempotently
        self.call(2, "CHAT", text="hello", client_id="cid-4", request_id="chat-req-4-retry")
        self.assertEqual(sum(1 for e in self.room.events if e["kind"] == "CHAT") - before_chats, 4)

    def test_failed_create_rolls_back_indices_and_allows_immediate_retry(self):
        hub = Hub(lambda *args, **kwargs: None, lambda: self.now, Policy(capacity=4))
        # Out-of-bounds index, missing song, and over-limit queue must all leave 0 dangling indices
        for bad_msg, code in [
            (dict(type="CREATE", songs=[1], index=1, request_id="c1"), "BAD_REQUEST"),
            (dict(type="CREATE", songs=[999], request_id="c2"), "SONG_MISSING"),
            (dict(type="CREATE", songs=[1] * 201, request_id="c3"), "QUEUE_LIMIT"),
        ]:
            with self.assertRaisesRegex(Denied, code):
                hub.command("dev1", 1, ("U1", ""), bad_msg, {1: 60000})
            self.assertEqual((len(hub.users), len(hub.devices), len(hub.rooms)), (0, 0, 0))
        # Immediate valid CREATE on the same connection succeeds without ALREADY_JOINED
        hub.command("dev1", 1, ("U1", ""), dict(type="CREATE", songs=[1], request_id="c4", supports_ready=True), {1: 60000})
        self.assertEqual((len(hub.users), len(hub.devices), len(hub.rooms)), (1, 1, 1))
        # Another user can also create or join cleanly
        room = hub.users[1]
        hub.command("dev2", 2, ("U2", ""), dict(type="JOIN", room_id=room.id, invite=room.invite, supports_ready=True), {1: 60000})
        self.assertEqual(len(room.members), 2)

    def test_stale_and_out_of_order_ready_never_mutate_current_prepare(self):
        out = []
        hub = Hub(lambda d, k, **data: out.append((d, k, data)), lambda: self.now, Policy(capacity=4))
        cat = {1: 60000, 2: 60000, 3: 60000}
        hub.command("1", 1, ("U1", ""), dict(type="CREATE", songs=[1, 2, 3], playing=True, supports_ready=True), cat)
        room = hub.users[1]
        p = room.player
        hub.command("2", 2, ("U2", ""), dict(type="JOIN", room_id=room.id, invite=room.invite, supports_ready=True), cat)
        old_pid = p.id
        # Skip to track 2
        hub.command("1", 1, ("U1", ""), dict(type="NEXT", room_id=room.id, request_id="n1", revision=p.revision), cat)
        self.assertEqual(p.participant_count, 2)
        self.assertEqual(p.updated - self.now, 4000)
        out.clear()
        # Delayed READY messages (standby, ready, failed) for track 1 MUST NOT alter track 2 prepare state
        for idx, st in enumerate(("standby", "ready", "failed")):
            hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id=f"stale-{idx}",
                                                 status=st, playback_id=old_pid), cat)
        self.assertEqual(len(out), 0)
        self.assertEqual(room.standby_devices, set())
        # Host reports ready for track 2 -> still waits for slow peer 2 (full 4000ms cap, not shortened to 500ms)
        hub.command("1", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r1",
                                             status="ready", playback_id=p.id), cat)
        self.assertEqual(p.participant_count, 2)
        self.assertEqual(p.ready_count, 1)
        self.assertEqual(p.updated - self.now, 4000)
        self.assertEqual(room.standby_devices, set())
        # Slow peer 2 catches up at +1800ms -> unified start locks at +2150ms so both hear track 2 intro
        self.now += 1800
        hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="r2",
                                             status="ready", playback_id=p.id), cat)
        self.assertEqual(p.state(self.now)["playback_phase"], "SCHEDULED")
        self.assertEqual(p.state(self.now)["start_at_ms"], self.now + 350)

    def test_active_resume_clears_standby_without_premature_ready(self):
        hub = Hub(lambda *args, **kwargs: None, lambda: self.now, Policy(capacity=4))
        cat = {1: 60000, 2: 60000, 3: 60000, 4: 60000}
        hub.command("1", 1, ("U1", ""), dict(type="CREATE", songs=[1, 2, 3, 4], playing=True, supports_ready=True), cat)
        room = hub.users[1]
        p = room.player
        hub.command("2", 2, ("U2", ""), dict(type="JOIN", room_id=room.id, invite=room.invite, supports_ready=True), cat)
        hub.command("3", 3, ("U3", ""), dict(type="JOIN", room_id=room.id, invite=room.invite, supports_ready=True), cat)

        # Track 2: User 2 and User 3 both pause locally (standby) during prepare
        hub.command("1", 1, ("U1", ""), dict(type="NEXT", room_id=room.id, request_id="n1", revision=p.revision), cat)
        pid2 = p.id
        hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="s2", status="standby", playback_id=pid2), cat)
        hub.command("3", 3, ("U3", ""), dict(type="READY", room_id=room.id, request_id="s3", status="standby", playback_id=pid2), cat)
        hub.command("1", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r1", status="ready", playback_id=pid2), cat)
        self.assertEqual(p.participant_count, 1)

        # Track 2 goes live (prepare is now None); User 2 resumes listening while User 3 stays standby
        self.now = p.updated + 1000
        hub.sweep()
        self.assertTrue(p.state(self.now)["playing"])
        self.assertIsNone(p.state(self.now)["prepare"])
        hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="a2", status="active", playback_id=pid2), cat)
        self.assertNotIn("2", room.standby_devices)
        self.assertIn("3", room.standby_devices)

        # Track 3 starts: User 2 MUST participate again (participants=2, 4000ms cap), while User 3 still does NOT block!
        hub.command("1", 1, ("U1", ""), dict(type="NEXT", room_id=room.id, request_id="n2", revision=p.revision), cat)
        pid3 = p.id
        # Stale 'active' for old pid2 cannot clear User 3's standby!
        hub.command("3", 3, ("U3", ""), dict(type="READY", room_id=room.id, request_id="stale-a3", status="active", playback_id=pid2), cat)
        self.assertIn("3", room.standby_devices)
        hub.command("1", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r1b", status="ready", playback_id=pid3), cat)
        self.assertEqual(p.participant_count, 2)
        self.assertEqual(p.ready_count, 1)
        self.assertEqual(p.updated - self.now, 4000)

        # User 3 resumes listening mid-prepare via status='active' -> joins participants as 'preparing', NOT 'ready'!
        hub.command("3", 3, ("U3", ""), dict(type="READY", room_id=room.id, request_id="a3", status="active", playback_id=pid3), cat)
        self.assertNotIn("3", room.standby_devices)
        self.assertEqual(p.participant_count, 3)
        self.assertEqual(p.ready_count, 1)
        self.assertNotEqual(p.device_ready.get("3"), "ready")
        m3 = next(m for m in room.snapshot(self.now)["members"] if m["user_id"] == 3)
        self.assertEqual(m3["ready_state"], "preparing")

    def test_waiting_state_participation_matrix_and_epoch_isolation(self):
        cat = {1: 60000, 2: 60000, 3: 60000}

        # Scenarios A-D (natural queue drain) and E (owner CLEAR): all 4 (before, after) transitions
        for exit_mode in ("drain", "clear"):
            for before_away in (False, True):
                for after_away in (False, True):
                    now = [10000]
                    hub = Hub(lambda *a, **kw: None, lambda: now[0], Policy(capacity=4))
                    hub.command("1", 1, ("U1", ""), dict(type="CREATE", songs=[1], playing=True, supports_ready=True), cat)
                    room = hub.users[1]
                    p = room.player
                    hub.command("2", 2, ("U2", ""), dict(type="JOIN", room_id=room.id, invite=room.invite, supports_ready=True), cat)
                    now[0] = p.updated + 10
                    p.tick(now[0], room)
                    track1_pid = p.id
                    if before_away:
                        hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="b1",
                                                             playback_id=track1_pid, status="standby"), cat)
                        self.assertIn("2", room.standby_devices)

                    if exit_mode == "drain":
                        now[0] = p.updated + 60001
                        p.tick(now[0], room)
                    else:
                        hub.command("1", 1, ("U1", ""), dict(type="CLEAR", room_id=room.id, request_id="clr",
                                                             queue_revision=p.queue_revision), cat)
                    self.assertIsNone(p.current)
                    wait_snap = room.snapshot(now[0])
                    self.assertEqual(wait_snap["playback_phase"], "WAITING")
                    wait_pid = wait_snap["playback_id"]
                    self.assertTrue(len(wait_pid) >= 16)
                    self.assertNotEqual(wait_pid, track1_pid)

                    # Stale track1_pid and empty "" and track-only ready/failed MUST be ignored during WAITING
                    hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="st-old",
                                                         playback_id=track1_pid, status="active" if before_away else "standby"), cat)
                    hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="st-empty",
                                                         playback_id="", status="active" if before_away else "standby"), cat)
                    hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="st-ready",
                                                         playback_id=wait_pid, status="ready"), cat)
                    hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="st-fail",
                                                         playback_id=wait_pid, status="failed"), cat)
                    self.assertEqual("2" in room.standby_devices, before_away)

                    # Valid WAITING participation update using wait_pid
                    hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="w-upd",
                                                         playback_id=wait_pid, status="standby" if after_away else "active"), cat)
                    self.assertEqual("2" in room.standby_devices, after_away)
                    m2 = next(m for m in room.snapshot(now[0])["members"] if m["user_id"] == 2)
                    self.assertEqual(m2["ready_state"], "away" if after_away else "online")

                    # Refill queue -> server waits for 2 if active, 1 if away; active user is NOT pre-marked ready
                    hub.command("1", 1, ("U1", ""), dict(type="ADD", room_id=room.id, request_id="add2", song_id=2), cat)
                    hub.command("1", 1, ("U1", ""), dict(type="READY", room_id=room.id, request_id="r1",
                                                         playback_id=p.id, status="ready"), cat)
                    self.assertEqual(p.participant_count, 1 if after_away else 2,
                                     f"mode={exit_mode} before={before_away} after={after_away}")
                    self.assertEqual(p.updated - now[0], 500 if after_away else 4000)
                    if not after_away:
                        self.assertNotEqual(p.device_ready.get("2"), "ready")

        # Scenario F: initial empty room (CREATE with no songs) supports standby/active cleanly
        now = [20000]
        hub = Hub(lambda *a, **kw: None, lambda: now[0], Policy(capacity=4))
        hub.command("1", 1, ("U1", ""), dict(type="CREATE", songs=[], supports_ready=True), cat)
        room = hub.users[1]
        p = room.player
        empty_pid = p.id
        self.assertTrue(len(empty_pid) >= 16)
        self.assertEqual(room.snapshot(now[0])["playback_phase"], "WAITING")
        hub.command("2", 2, ("U2", ""), dict(type="JOIN", room_id=room.id, invite=room.invite, supports_ready=True), cat)
        hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="e-sb",
                                             playback_id=empty_pid, status="standby"), cat)
        self.assertIn("2", room.standby_devices)
        hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="e-ac",
                                             playback_id=empty_pid, status="active"), cat)
        self.assertNotIn("2", room.standby_devices)

        # Scenario G: disconnect & reconnect (RESUME_ROOM) during WAITING, then re-report standby
        hub.command("2", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="e-sb2",
                                             playback_id=empty_pid, status="standby"), cat)
        hub.detach("2")
        now[0] += 3000
        hub.command("2-new", 2, ("U2", ""), dict(type="RESUME_ROOM", room_id=room.id, supports_ready=True), cat)
        self.assertNotIn("2-new", room.standby_devices)
        hub.command("2-new", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="e-sb3",
                                                 playback_id=p.id, status="standby"), cat)
        self.assertIn("2-new", room.standby_devices)

        # Scenario I: consecutive WAITING epochs reject delayed messages from previous WAITING cycle
        hub.command("2-new", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="e-ac2",
                                                 playback_id=p.id, status="active"), cat)
        hub.command("1", 1, ("U1", ""), dict(type="ADD", room_id=room.id, request_id="a1", song_id=1), cat)
        hub.command("1", 1, ("U1", ""), dict(type="CLEAR", room_id=room.id, request_id="c1",
                                             queue_revision=p.queue_revision), cat)
        wait1_pid = p.id
        hub.command("1", 1, ("U1", ""), dict(type="ADD", room_id=room.id, request_id="a2", song_id=2), cat)
        hub.command("1", 1, ("U1", ""), dict(type="CLEAR", room_id=room.id, request_id="c2",
                                             queue_revision=p.queue_revision), cat)
        wait2_pid = p.id
        self.assertNotEqual(wait1_pid, wait2_pid)
        out = []
        hub.emit = lambda d, k, **data: out.append((d, k, data))
        hub.command("2-new", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="late-w1",
                                                 playback_id=wait1_pid, status="standby"), cat)
        self.assertEqual(len(out), 0)
        self.assertNotIn("2-new", room.standby_devices)
        # Valid update on wait2_pid works immediately
        hub.command("2-new", 2, ("U2", ""), dict(type="READY", room_id=room.id, request_id="valid-w2",
                                                 playback_id=wait2_pid, status="standby"), cat)
        self.assertIn("2-new", room.standby_devices)
        self.assertTrue(len(out) > 0)
