"""Authoritative timeline and queue. Called only from Hub's synchronous command path."""
import secrets
from collections import deque

from .validation import Denied, number, require, text

MODES = ("order", "shuffle", "one", "loop", "turn")
MIN_PREPARE_MS = 500
LEGACY_PREBUFFER_MS = 1500
PREBUFFER_MS = LEGACY_PREBUFFER_MS
START_LEAD_MS = 350
MAX_PREPARE_WAIT_MS = 4000
READY_STATUSES = ("ready", "standby", "active", "failed")
PRESETS = {"shared": {"add", "pause", "seek", "skip", "manage"},
           "host": {"add"}, "radio": set()}
ACTIONS = {"ADD": "add", "PLAY_NEXT": "manage", "PLAY": "skip", "SELECT": "skip",
           "REMOVE": "manage", "CLEAR": "manage", "MOVE": "manage", "MODE": "manage",
           "PAUSE": "pause", "RESUME": "pause", "SEEK": "seek", "RATE": "manage",
           "NEXT": "skip", "PREVIOUS": "skip"}


def song_ids(msg, limit):
    if msg.get("type") == "CREATE":
        songs = msg.get("songs", [])
        require(isinstance(songs, list) and len(songs) <= limit, "QUEUE_LIMIT")
        return [number(s) for s in songs]
    if msg.get("type") in ("ADD", "PLAY_NEXT", "PLAY"):
        return [number(msg.get("song_id"))]
    return []


def entry(uid, name, song_id, catalog):
    require(catalog and song_id in catalog, "SONG_MISSING")
    return dict(entry_id=secrets.token_hex(8), song_id=song_id, duration_ms=catalog[song_id],
                user_id=uid, name=name)


class Playback:
    def __init__(self, now):
        self.queue = []
        self.history = deque(maxlen=30)
        self.revision = self.queue_revision = 0
        self.current = self.upcoming = None
        self.playing = False
        self.start_pending = False
        self.prepare_started = 0
        self.prepare_deadline = 0
        self.prepare_locked = False
        self.device_ready = {}
        self.ready_count = 0
        self.participant_count = 0
        self.position = 0
        self.updated = now
        self.rate = 1.0
        self.requests = True
        self.mode = "order"
        self.id = secrets.token_hex(12)
        self.votes = set()

    def set_preset(self, preset):
        requests = preset != "radio"
        if requests == self.requests:
            return
        self.requests = requests
        self.mode = "order" if requests else "loop"
        if self.current:
            if requests:
                self.put_first(self.current)
                self.queue_revision += 1
            self.upcoming = self.choose()
            self.revision += 1

    def put_first(self, item):
        self.queue.remove(item)
        self.queue.insert(0, item)

    def configure(self, msg, uid, name, catalog, limit, now, room=None):
        self.queue = [entry(uid, name, sid, catalog) for sid in song_ids(msg, limit)]
        if self.queue:
            index = number(msg.get("index", 0), 0, len(self.queue) - 1)
            position = min(number(msg.get("position_ms", 0), 0), self.queue[index]["duration_ms"])
            item = self.queue[index]
            if self.requests:
                self.put_first(item)
            self.start(item, now, msg.get("playing") is True, position, room=room)
            self.queue_revision = 1

    def progress(self, now):
        elapsed = max(0, now - self.updated) * self.rate if self.playing else 0
        return min(int(self.position + elapsed), self.current["duration_ms"]) if self.current else 0

    def _clear_prepare(self):
        self.start_pending = False
        self.prepare_started = 0
        self.prepare_deadline = 0
        self.prepare_locked = False
        self.device_ready.clear()
        self.ready_count = 0
        self.participant_count = 0

    def _begin_prepare(self, now, room=None):
        self.start_pending = True
        self.prepare_started = now
        self.prepare_deadline = now + MAX_PREPARE_WAIT_MS
        self.device_ready.clear()
        has_capable = bool(room and any(
            d in room.ready_capable_devices
            for m in room.members.values()
            for d in m.devices
        ))
        if not has_capable:
            # Pure legacy room preserves original fixed 1500ms prebuffer protection.
            self.prepare_locked = True
            self.updated = now + LEGACY_PREBUFFER_MS
            self.ready_count = 0
            self.participant_count = sum(1 for m in room.members.values() if m.devices) if room else 0
            return
        self.prepare_locked = False
        self.updated = self.prepare_deadline
        self.evaluate_prepare(room, now)

    def evaluate_prepare(self, room, now):
        if not self.start_pending or not self.current:
            self.ready_count = self.participant_count = 0
            return False
        if room is None:
            return False
        if now >= self.updated:
            return False
        old_sig = (self.ready_count, self.participant_count, self.updated, self.prepare_locked)
        participants = 0
        ready_now = 0
        all_capable_ready = True
        has_active_legacy = False
        has_any_capable = False
        legacy_elapsed = (now - self.prepare_started) >= LEGACY_PREBUFFER_MS
        multi_device_fallback = legacy_elapsed
        for member in room.members.values():
            if not member.devices:
                continue
            active_devs = [
                d for d in member.devices
                if d not in room.standby_devices and self.device_ready.get(d) not in ("standby", "failed")
            ]
            if not active_devs:
                continue
            participants += 1
            cap_devs = [d for d in active_devs if d in room.ready_capable_devices]
            leg_devs = [d for d in active_devs if d not in room.ready_capable_devices]
            if cap_devs:
                has_any_capable = True
                cap_ready = all(self.device_ready.get(d) == "ready" for d in cap_devs) or (
                    multi_device_fallback and any(self.device_ready.get(d) == "ready" for d in cap_devs)
                )
            else:
                cap_ready = True
            if leg_devs:
                has_active_legacy = True
                leg_ready = legacy_elapsed
            else:
                leg_ready = True
            if not cap_ready:
                all_capable_ready = False
            if cap_ready and leg_ready:
                ready_now += 1
        self.participant_count = participants
        self.ready_count = ready_now
        if not has_any_capable:
            # All remaining active devices are legacy clients: preserve 1500ms floor without 4s stall.
            target = min(self.prepare_deadline, self.prepare_started + LEGACY_PREBUFFER_MS)
            if not self.prepare_locked or target < self.updated:
                self.updated = target
                self.prepare_locked = True
        elif participants == 0 or all_capable_ready:
            floor = self.prepare_started + (LEGACY_PREBUFFER_MS if has_active_legacy else MIN_PREPARE_MS)
            target = min(self.prepare_deadline, max(floor, now + START_LEAD_MS))
            if not self.prepare_locked or target < self.updated:
                self.updated = target
                self.prepare_locked = True
        return (self.ready_count, self.participant_count, self.updated, self.prepare_locked) != old_sig

    def report_ready(self, device, status, playback_id, room, now):
        if status not in READY_STATUSES:
            raise Denied("BAD_REQUEST")
        # Strictly bind every READY update (active track OR WAITING epoch) to current self.id
        # so delayed messages from prior tracks or prior WAITING cycles cannot mutate new epochs.
        if not playback_id or playback_id != self.id:
            return False
        if not self.current and status not in ("standby", "active"):
            # WAITING has no track: only standby/active participation updates are valid.
            return False
        was_standby = device in room.standby_devices
        prev_ready = self.device_ready.get(device)
        if status == "standby":
            room.standby_devices.add(device)
            if self.current:
                self.device_ready[device] = "standby"
        elif status == "active":
            room.standby_devices.discard(device)
            if prev_ready == "standby":
                self.device_ready.pop(device, None)
        elif status == "ready":
            if not self.current:
                return False
            room.standby_devices.discard(device)
            self.device_ready[device] = "ready"
        else:  # "failed"
            if not self.current:
                return False
            room.standby_devices.discard(device)
            self.device_ready[device] = "failed"
        now_standby = device in room.standby_devices
        now_ready = self.device_ready.get(device)
        if was_standby == now_standby and prev_ready == now_ready:
            return False
        if self.start_pending and now < self.updated:
            self.evaluate_prepare(room, now)
        return True

    def member_ready_state(self, member, room, now):
        if not member.devices:
            return "offline"
        if all(d in room.standby_devices or self.device_ready.get(d) == "standby" for d in member.devices):
            return "away"
        if self.start_pending and now < self.updated:
            active_devs = [
                d for d in member.devices
                if d not in room.standby_devices and self.device_ready.get(d) not in ("standby", "failed")
            ]
            if not active_devs:
                return "online"
            cap_devs = [d for d in active_devs if d in room.ready_capable_devices]
            if not cap_devs:
                return "ready" if (now - self.prepare_started) >= LEGACY_PREBUFFER_MS else "online"
            if all(self.device_ready.get(d) == "ready" for d in cap_devs):
                return "ready"
            return "preparing"
        return "online"

    def state(self, now):
        # Older clients prepare paused and receive another STATE when the deadline passes.
        waiting = self.start_pending and now < self.updated
        if not self.current:
            phase = "WAITING"
        elif waiting:
            phase = "SCHEDULED" if self.prepare_locked else "PREPARING"
        elif self.playing:
            phase = "PLAYING"
        else:
            phase = "PAUSED"
        prepare = (
            dict(
                playback_id=self.id,
                revision=self.revision,
                started_at_ms=self.prepare_started,
                deadline_at_ms=self.prepare_deadline,
                start_at_ms=self.updated,
                ready_count=self.ready_count,
                participant_count=self.participant_count,
                locked=self.prepare_locked,
            )
            if waiting else None
        )
        return dict(song_id=self.current and self.current["song_id"], current=self.current,
                    next=self.upcoming, playing=self.playing and not waiting, position_ms=self.position,
                    start_at_ms=self.updated if waiting else None,
                    playback_phase=phase, prepare=prepare,
                    updated_at_ms=self.updated, playback_rate=self.rate, revision=self.revision,
                    queue_revision=self.queue_revision, playback_id=self.id, mode=self.mode,
                    queue=list(self.queue), history=list(self.history), votes=sorted(self.votes),
                    progress_ms=self.progress(now))

    def choose(self, manual=False):
        q = self.queue
        if not q:
            return None
        if self.current not in q:
            return q[0]
        i = q.index(self.current)
        if self.requests:
            return q[1] if len(q) > 1 else None
        if self.mode == "one" and not manual:
            return self.current
        if self.mode == "shuffle" and len(q) > 1:
            return secrets.choice(q[:i] + q[i+1:])
        if self.mode == "order" and i + 1 == len(q) and not manual:
            return None
        if self.mode == "turn":
            # Least recently served requester, then their next entry in queue order.
            others = [e for e in q if e["user_id"] != self.current["user_id"]]
            if others:
                last = {e["user_id"]: n for n, e in enumerate(self.history)}
                user = min(others, key=lambda e: last.get(e["user_id"], -1))["user_id"]
                options = [e for e in others if e["user_id"] == user]
                previous = next((e for e in reversed(self.history) if e in options), None)
                return options[(options.index(previous) + 1) % len(options)] if previous else options[0]
        return q[(i + 1) % len(q)]

    def start(self, item, now, playing=True, position=0, room=None):
        if self.current:
            self.history.append(self.current)
        self.current = item
        self.playing = bool(item and playing)
        self.position = position
        self.id = secrets.token_hex(12)
        self.votes.clear()
        self.upcoming = self.choose()
        self.revision += 1
        if self.playing and position == 0:
            self._begin_prepare(now, room)
        else:
            self._clear_prepare()
            self.updated = now

    def play_now(self, item, now, room=None):
        # Moving an existing request preserves both its entry ID and requester.
        if item == self.current:
            return
        if item in self.queue:
            self.queue.remove(item)
        insert_at = self.queue.index(self.current) + 1 if self.current in self.queue else 0
        self.queue.insert(insert_at, item)
        if self.requests:
            return self.advance(now, room=room)
        self.queue_revision += 1
        self.start(item, now, room=room)

    def advance(self, now, natural=False, room=None):
        if self.requests:
            if not self.current:
                return
            self.queue.pop(0)
            self.queue_revision += 1
            self.start(self.queue[0] if self.queue else None, now, room=room)
            return
        target = self.upcoming
        if not natural and (not target or self.mode == "one"):
            target = self.choose(manual=True)
        if not target and self.current:
            self.playing = False
            self._clear_prepare()
            self.position = self.current["duration_ms"]
            self.updated = now
            self.revision += 1
            self.votes.clear()
            return
        self.start(target, now, room=room)

    def tick(self, now, room=None):
        # Carry overshoot forward so scheduler latency never accumulates.
        changed = False
        if self.start_pending and now < self.updated and room is not None:
            changed = self.evaluate_prepare(room, now)
        for _ in range(100):
            if self.start_pending and now >= self.updated:
                self._clear_prepare()
                changed = True
            if not self.playing or self.start_pending or self.progress(now) < self.current["duration_ms"]:
                break
            end = self.updated + round((self.current["duration_ms"] - self.position) / self.rate)
            self.advance(end, natural=True, room=room)
            changed = True
        return changed

    def operate(self, msg, member, rights, catalog, limit, online, now, *, owner, room=None):
        op = msg["type"]
        if op in ("ENDED", "VOTE"):
            require(self.current and msg.get("playback_id") == self.id, "STALE")
            if op == "ENDED":
                require(self.playing and not self.start_pending and now >= self.updated and
                        self.current["duration_ms"] - self.progress(now) <= 250, "TOO_EARLY")
                self.advance(now, natural=True, room=room)
            else:
                self.votes.intersection_update(online)
                self.votes.add(member.uid)
                if len(self.votes) > len(online) // 2:
                    self.advance(now, room=room)
            return
        require(op in ACTIONS, "UNKNOWN_COMMAND")
        if op != "REMOVE":
            require(ACTIONS[op] in rights, "NO_PERMISSION")
        if op == "CLEAR":
            require(owner, "NO_PERMISSION")
        if op in ("MOVE", "REMOVE", "CLEAR", "PLAY_NEXT"):
            require(number(msg.get("queue_revision"), 0) == self.queue_revision, "STALE")
        if op in ("NEXT", "PREVIOUS", "SEEK", "PLAY", "SELECT", "PAUSE", "RESUME", "RATE", "MODE", "PLAY_NEXT"):
            require(number(msg.get("revision"), 0) == self.revision, "STALE")
        q = self.queue
        if op in ("REMOVE", "MOVE", "SELECT"):
            item = next((e for e in q if e["entry_id"] == msg.get("entry_id")), None)
            require(item, "STALE")
            if op == "REMOVE":
                require(owner or item["user_id"] == member.uid, "NO_PERMISSION")
                require(item != self.current, "STALE")
        if op in ("PLAY", "PLAY_NEXT", "ADD"):
            require(len(q) < limit, "QUEUE_LIMIT")
            item = entry(member.uid, member.name, number(msg.get("song_id")), catalog)
            if op == "PLAY" and self.current:
                return self.play_now(item, now, room=room)
            if op == "PLAY_NEXT" and self.current:
                q.insert(q.index(self.current) + 1, item)
                self.upcoming = item
            else:
                q.append(item)
                if not self.current:
                    self.start(item, now, playing=self.requests or op == "PLAY" or "skip" in rights, room=room)
                elif self.mode != "shuffle" or self.upcoming == self.current:
                    self.upcoming = self.choose()
            self.queue_revision += 1
        elif op in ("REMOVE", "CLEAR", "MOVE"):
            if op == "CLEAR":
                q.clear()
                self.start(None, now, room=room)
            elif op == "REMOVE":
                q.remove(item)
            else:
                target = number(msg.get("index"), 0, len(q)-1)
                require(not self.requests or (target > 0 and item != self.current), "BAD_TARGET")
                q.remove(item)
                q.insert(target, item)
            self.upcoming = self.choose()
            self.queue_revision += 1
        elif op == "MODE":
            require(msg.get("mode") in MODES)
            require(not self.requests or msg["mode"] == "order", "NO_PERMISSION")
            self.mode = msg["mode"]
            self.upcoming = self.choose()
            self.revision += 1
        elif op == "SELECT":
            self.play_now(item, now, room=room)
        else:
            require(self.current, "NO_TRACK")
            if op == "NEXT":
                return self.advance(now, room=room)
            if op == "PREVIOUS":
                if self.requests:
                    if not self.history:
                        return
                    require(len(q) < limit, "QUEUE_LIMIT")
                    previous = dict(self.history.pop(), entry_id=secrets.token_hex(8))
                    q.insert(0, previous)
                    self.queue_revision += 1
                    self.current = None
                    return self.start(previous, now, room=room)
                previous = next((e for e in reversed(self.history) if e in q), None)
                return self.start(previous or q[q.index(self.current)-1], now, room=room)
            pos = self.progress(now)
            if op == "SEEK":
                pos = number(msg.get("position_ms"), 0, self.current["duration_ms"])
            if op == "RATE":
                rate = msg.get("playback_rate")
                require(type(rate) in (int, float) and 0.5 <= rate <= 2)
                self.rate = rate
            if op in ("RESUME", "PAUSE"):
                if op == "RESUME" and self.playing:
                    return
                self.playing = op == "RESUME"
                if self.playing and pos == 0:
                    self._begin_prepare(now, room)
                    self.revision += 1
                    return
                if self.playing and pos >= self.current["duration_ms"]:
                    return self.start(self.current, now, room=room)
            self.position = pos
            if not (self.start_pending and now < self.updated and op == "RATE"):
                self._clear_prepare()
                self.updated = now
            self.revision += 1
