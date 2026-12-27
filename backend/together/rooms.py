"""Single-event-loop room state. All mutations and publication are synchronous."""
import hmac
import secrets
from collections import deque
from dataclasses import dataclass, field

from .playback import Playback, PRESETS
from .protocol import now_ms
from .validation import Denied, number, require, text


@dataclass(frozen=True)
class Policy:
    capacity: int = 10
    owner_grace: int = 60_000
    member_grace: int = 30_000
    empty_ttl: int = 300_000
    invite_ttl: int = 86_400_000
    queue_limit: int = 200
    chat_limit: int = 40
    room_limit: int = 500



@dataclass
class Member:
    uid: int
    name: str
    avatar: str
    devices: set = field(default_factory=set)
    until: int = 0
    admin: bool = False
    requests: deque = field(default_factory=lambda: deque(maxlen=128))
    chat_times: deque = field(default_factory=deque)


class Room:
    def __init__(self, owner, now, policy):
        self.id = secrets.token_hex(10)
        self.owner = owner
        self.policy = policy
        self.created = now
        self.members = {}
        self.empty_since = None
        self.seq = 0
        self.events = deque(maxlen=policy.chat_limit)
        self.player = Playback(now)
        self.preset = "host"
        self.rights = set(PRESETS[self.preset])
        self.chat = True
        self.rotate(now)

    def rotate(self, now):
        self.invite = secrets.token_urlsafe(24)
        self.expires = now + self.policy.invite_ttl

    def role(self, uid):
        return "owner" if uid == self.owner else "admin" if self.members[uid].admin else "member"

    def event(self, now, kind, member, content=""):
        self.events.append(dict(id=secrets.token_hex(8), at_ms=now, kind=kind,
                                user_id=member.uid, name=member.name, text=content))

    def snapshot(self, now):
        return dict(room_id=self.id, owner_id=self.owner, created_at_ms=self.created,
                    **self.player.state(now), rights=sorted(self.rights), preset=self.preset, chat=self.chat,
                    seq=self.seq, capacity=self.policy.capacity, events=list(self.events),
                    members=[dict(user_id=m.uid, name=m.name, avatar=m.avatar, role=self.role(m.uid),
                                  online=bool(m.devices), devices=len(m.devices))
                             for m in self.members.values()])

    def remove(self, uid, now):
        old = self.members.pop(uid)
        self.player.votes.discard(uid)
        self.event(now, "LEFT", old)
        if not self.members:
            self.empty_since = now
            self.owner = None
        elif uid == self.owner:
            candidate = min(self.members.values(), key=lambda m: (not m.devices, not m.admin))
            self.transfer(candidate, now)
        return old

    def transfer(self, member, now):
        self.owner = member.uid
        member.admin = False
        self.event(now, "OWNER", member)


class Hub:
    def __init__(self, emit, clock=now_ms, policy=Policy()):
        self.emit, self.clock, self.policy = emit, clock, policy
        self.rooms = {}
        self.users = {}    # user id -> room, including grace period
        self.devices = {}  # connection id -> user id

    def publish(self, room, now, origin=None, request_id=None):
        room.seq += 1
        state = room.snapshot(now)
        for member in room.members.values():
            for device in member.devices:
                if device == origin:
                    self.emit(device, "STATE", state=state, request_id=request_id)
                else:
                    self.emit(device, "STATE", state=state)

    def detach(self, device, *, leave=False):
        uid = self.devices.pop(device, None)
        if uid is None:
            return
        room, now = self.users[uid], self.clock()
        member = room.members[uid]
        member.devices.discard(device)
        if leave:
            self.emit(device, "LEFT", reason="LEAVE")
        if not member.devices:
            if leave:
                self.remove(room, uid, now, "LEAVE")
            else:
                member.until = now + (self.policy.owner_grace if uid == room.owner else self.policy.member_grace)
        self.publish(room, now)

    def remove(self, room, uid, now, reason):
        member = room.remove(uid, now)
        del self.users[uid]
        for device in member.devices:
            del self.devices[device]
            self.emit(device, "LEFT", reason=reason)

    def sweep(self):
        now = self.clock()
        for room in tuple(self.rooms.values()):
            changed = bool(room.members) and room.player.tick(now)
            for uid, m in tuple(room.members.items()):
                if not m.devices and now >= m.until:
                    self.remove(room, uid, now, "OFFLINE")
                    changed = True
            if room.empty_since is not None and now - room.empty_since >= self.policy.empty_ttl:
                del self.rooms[room.id]
            elif changed:
                self.publish(room, now)

    def attach(self, device, uid, profile, msg, now, catalog):
        op = msg["type"]
        existing = self.users.get(uid)
        if op == "CREATE":
            require(not existing, "ALREADY_JOINED")
            require(len(self.rooms) < self.policy.room_limit, "ROOM_LIMIT")
            room = Room(uid, now, self.policy)
            preset = text(msg.get("preset", "host"))
            require(preset in PRESETS)
            room.preset, room.rights = preset, set(PRESETS[preset])
            room.player.configure(msg, uid, profile[0], catalog, self.policy.queue_limit, now)
            self.rooms[room.id] = room
        else:
            room = existing if op == "RECOVER" else self.rooms.get(text(msg.get("room_id")))
            require(room and room.members, "ROOM_GONE")
            if op in ("RESUME_ROOM", "RECOVER"):
                require(existing is room, "MEMBERSHIP_EXPIRED")
            else:
                code = text(msg.get("invite"))
                require(now < room.expires and hmac.compare_digest(room.invite.encode(), code.encode()),
                        "INVALID_INVITE")
            require(not existing or existing is room, "ALREADY_JOINED")
            require(existing or len(room.members) < self.policy.capacity, "ROOM_FULL")
        if not existing:
            member = Member(uid, *profile)
            room.members[uid] = member
            self.users[uid] = room
            room.event(now, "JOINED", member)
        member = room.members[uid]
        member.devices.add(device)
        member.until = 0
        self.devices[device] = uid
        self.publish(room, now)

    def command(self, device, uid, profile, msg, catalog=None):
        op = text(msg.get("type"), 32)
        require(op == msg["type"])
        now = self.clock()
        if op in ("CREATE", "JOIN", "RESUME_ROOM", "RECOVER"):
            self.sweep()
            return self.attach(device, uid, profile, msg, now, catalog)
        room = self.users.get(uid)
        require(room and self.devices.get(device) == uid and room.id == msg.get("room_id"), "NOT_IN_ROOM")
        member = room.members[uid]
        if op == "GET_STATE":
            return self.emit(device, "STATE", state=room.snapshot(now))
        if op == "LEAVE":
            return self.detach(device, leave=True)
        key = text(msg.get("request_id"))
        if key in member.requests:
            return self.emit(device, "STATE", state=room.snapshot(now), request_id=key)
        owner = uid == room.owner
        if op in ("INVITE", "ROTATE_INVITE"):
            require(owner, "NO_PERMISSION")
            if op == "ROTATE_INVITE" or now >= room.expires:
                room.rotate(now)
            self.emit(device, "INVITE", room_id=room.id, invite=room.invite, expires_at_ms=room.expires)
        elif op == "CLOSE":
            require(owner, "NO_PERMISSION")
            for target in tuple(room.members):
                self.remove(room, target, now, "CLOSED")
            del self.rooms[room.id]
            return
        elif op in ("TRANSFER", "KICK", "ADMIN"):
            target = number(msg.get("user_id"))
            require(target in room.members and target not in (uid, room.owner), "BAD_TARGET")
            other = room.members[target]
            require(owner or (op == "KICK" and member.admin and not other.admin), "NO_PERMISSION")
            if op == "KICK":
                self.remove(room, target, now, "KICKED")
                room.rotate(now)
            elif op == "TRANSFER":
                require(other.devices, "OFFLINE")
                room.transfer(other, now)
            else:
                require(isinstance(msg.get("enabled"), bool))
                other.admin = msg["enabled"]
        elif op == "SETTINGS":
            require(owner, "NO_PERMISSION")
            preset = text(msg.get("preset", room.preset))
            require(preset in PRESETS and type(msg.get("chat", True)) is bool)
            rights = msg.get("rights", list(PRESETS[preset]))
            require(isinstance(rights, list) and all(type(r) is str and r in PRESETS["shared"] for r in rights))
            room.preset, room.rights = preset, set(rights)
            room.chat = msg.get("chat", room.chat)
        elif op in ("CHAT", "EMOJI"):
            require(room.chat, "CHAT_DISABLED")
            content = text(msg.get("text"), 12 if op == "EMOJI" else 240)
            while member.chat_times and now - member.chat_times[0] >= 5000:
                member.chat_times.popleft()
            require(len(member.chat_times) < 4, "CHAT_LIMIT")
            member.chat_times.append(now)
            room.event(now, op, member, content)
        elif op == "DELETE_MESSAGE":
            event = next((e for e in room.events if e["id"] == msg.get("id")), None)
            require(event and event["kind"] in ("CHAT", "EMOJI"), "BAD_TARGET")
            require(owner or member.admin or event["user_id"] == uid, "NO_PERMISSION")
            room.events.remove(event)
        else:
            if op == "VOTE":
                require(owner or member.admin or room.preset != "radio", "NO_PERMISSION")
            rights = PRESETS["shared"] if owner or member.admin else room.rights
            online = {m.uid for m in room.members.values() if m.devices}
            room.player.operate(msg, member, rights, catalog, self.policy.queue_limit, online, now)
            if op in ("ADD", "PLAY", "PLAY_NEXT"):
                room.event(now, "REQUEST", member, str(msg["song_id"]))
        member.requests.append(key)
        if op not in ("INVITE", "ROTATE_INVITE"):
            self.publish(room, now, device, key)
