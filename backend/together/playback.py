"""Authoritative timeline and queue. Called only from Hub's synchronous command path."""
import secrets
from collections import deque

from .validation import Denied, number, require, text

MODES = ("order", "shuffle", "one", "loop", "turn")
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
        self.position = 0
        self.updated = now
        self.rate = 1.0
        self.mode = "loop"
        self.id = ""
        self.votes = set()

    def configure(self, msg, uid, name, catalog, limit, now):
        self.queue = [entry(uid, name, sid, catalog) for sid in song_ids(msg, limit)]
        if self.queue:
            index = number(msg.get("index", 0), 0, len(self.queue) - 1)
            self.start(self.queue[index], now)
            self.position = min(number(msg.get("position_ms", 0), 0), self.current["duration_ms"])
            self.playing = msg.get("playing") is True
            self.queue_revision = 1

    def progress(self, now):
        elapsed = max(0, now - self.updated) * self.rate if self.playing else 0
        return min(int(self.position + elapsed), self.current["duration_ms"]) if self.current else 0

    def state(self, now):
        return dict(song_id=self.current and self.current["song_id"], current=self.current,
                    next=self.upcoming, playing=self.playing, position_ms=self.position,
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

    def start(self, item, now, playing=True):
        if self.current:
            self.history.append(self.current)
        self.current = item
        self.position, self.updated = 0, now
        self.playing = bool(item and playing)
        self.id = secrets.token_hex(12)
        self.votes.clear()
        self.upcoming = self.choose()
        self.revision += 1

    def advance(self, now, natural=False):
        target = self.upcoming
        if not natural and (not target or self.mode == "one"):
            target = self.choose(manual=True)
        if not target and self.current:
            self.playing = False
            self.position = self.current["duration_ms"]
            self.updated = now
            self.revision += 1
            self.votes.clear()
            return
        self.start(target, now)

    def tick(self, now):
        # Carry overshoot forward so scheduler latency never accumulates.
        changed = False
        for _ in range(100):
            if not self.playing or self.progress(now) < self.current["duration_ms"]:
                break
            end = self.updated + round((self.current["duration_ms"] - self.position) / self.rate)
            self.advance(end, natural=True)
            changed = True
        return changed

    def operate(self, msg, member, rights, catalog, limit, online, now):
        op = msg["type"]
        if op in ("ENDED", "VOTE"):
            require(self.current and msg.get("playback_id") == self.id, "STALE")
            if op == "ENDED":
                require(self.playing and self.current["duration_ms"] - self.progress(now) <= 250, "TOO_EARLY")
                self.advance(now, natural=True)
            else:
                self.votes.intersection_update(online)
                self.votes.add(member.uid)
                if len(self.votes) > len(online) // 2:
                    self.advance(now)
            return
        require(op in ACTIONS, "UNKNOWN_COMMAND")
        require(ACTIONS[op] in rights, "NO_PERMISSION")
        if op in ("MOVE", "REMOVE", "CLEAR", "PLAY_NEXT"):
            require(number(msg.get("queue_revision"), 0) == self.queue_revision, "STALE")
        if op in ("NEXT", "PREVIOUS", "SEEK", "PLAY", "SELECT", "PAUSE", "RESUME", "RATE", "MODE", "PLAY_NEXT"):
            require(number(msg.get("revision"), 0) == self.revision, "STALE")
        q = self.queue
        if op in ("REMOVE", "MOVE", "SELECT"):
            item = next((e for e in q if e["entry_id"] == msg.get("entry_id")), None)
            require(item, "STALE")
        if op in ("PLAY", "PLAY_NEXT", "ADD"):
            require(len(q) < limit, "QUEUE_LIMIT")
            item = entry(member.uid, member.name, number(msg.get("song_id")), catalog)
            if op == "PLAY_NEXT" and self.current:
                q.insert(q.index(self.current) + 1, item)
                self.upcoming = item
            else:
                q.append(item)
                if not self.current or op == "PLAY":
                    self.start(item, now, playing=op == "PLAY" or "skip" in rights)
                elif self.mode != "shuffle" or self.upcoming == self.current:
                    self.upcoming = self.choose()
            self.queue_revision += 1
        elif op in ("REMOVE", "CLEAR", "MOVE"):
            if op == "CLEAR":
                q.clear()
                self.start(None, now)
            elif op == "REMOVE":
                index = q.index(item)
                q.remove(item)
                if self.current == item:
                    self.start(q[index % len(q)] if q else None, now, self.playing)
            else:
                target = number(msg.get("index"), 0, len(q)-1)
                q.remove(item)
                q.insert(target, item)
            self.upcoming = self.choose()
            self.queue_revision += 1
        elif op == "MODE":
            require(msg.get("mode") in MODES)
            self.mode = msg["mode"]
            self.upcoming = self.choose()
            self.revision += 1
        elif op == "SELECT":
            self.start(item, now)
        else:
            require(self.current, "NO_TRACK")
            if op == "NEXT":
                return self.advance(now)
            if op == "PREVIOUS":
                previous = next((e for e in reversed(self.history) if e in q), None)
                return self.start(previous or q[q.index(self.current)-1], now)
            pos = self.progress(now)
            if op == "SEEK":
                pos = number(msg.get("position_ms"), 0, self.current["duration_ms"])
            if op == "RATE":
                rate = msg.get("playback_rate")
                require(type(rate) in (int, float) and 0.5 <= rate <= 2)
                self.rate = rate
            if op in ("RESUME", "PAUSE"):
                self.playing = op == "RESUME"
                if self.playing and pos >= self.current["duration_ms"]:
                    return self.start(self.current, now)
            self.position, self.updated = pos, now
            self.revision += 1
