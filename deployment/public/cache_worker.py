"""MusicCloud relay cache. One worker, no listening socket, verified tunnel TLS."""
import hashlib
import http.client
import json
import os
import re
import shutil
import socket
import ssl
import time
from pathlib import Path

ROOT = Path("/var/cache/musiccloud-edge")
LIMIT = 5 * 1024**3
RESERVE = 8 * 1024**3
RATE = 2500000
KEY = re.compile("[0-9a-f]{64}")


def request(route, data=None):
    tls = ssl.create_default_context(cafile=str(Path(os.environ["CREDENTIALS_DIRECTORY"]) / "ca.pem"))
    conn = http.client.HTTPSConnection("musiccloud.home.arpa", 18443, timeout=20, context=tls)
    conn.sock = tls.wrap_socket(socket.create_connection(("127.0.0.1", 18443), timeout=20),
                                server_hostname=conn.host)
    headers = {"X-MC-Worker": (Path(os.environ["CREDENTIALS_DIRECTORY"]) / "token").read_text().strip(),
               "Content-Type": "application/json", "Connection": "close"}
    conn.request("POST" if data is not None else "GET", "/_mc_pull/" + route,
                 json.dumps(data) if data is not None else None, headers)
    response = conn.getresponse()
    if response.status != 200:
        response.close()
        raise RuntimeError("origin status %s" % response.status)
    return response


def inventory():
    return sorted((p for p in ROOT.iterdir() if KEY.fullmatch(p.name) and p.is_file()),
                  key=lambda p: p.stat().st_mtime)


def reserve(files, size, protected):
    used = sum(p.stat().st_size for p in files)
    for path in files:
        if used + size <= LIMIT and shutil.disk_usage(ROOT).free >= size + RESERVE:
            return True
        if path.name not in protected:
            used -= path.stat().st_size
            path.unlink()
    return used + size <= LIMIT and shutil.disk_usage(ROOT).free >= size + RESERVE


class Worker:
    def __init__(self):
        self.pulled = self.errors = 0
        self.until = {}
        self.next_poll = 0

    def poll(self, active=0):
        files = inventory()
        data = dict(ready=[p.name for p in files], used=sum(p.stat().st_size for p in files),
                    limit=LIMIT, free=shutil.disk_usage(ROOT).free, pulled=self.pulled,
                    errors=self.errors, active=active)
        with request("plan", data) as response:
            plan = json.load(response)
        self.next_poll = time.monotonic() + 3
        return plan

    def fill(self, job):
        key, size = job["key"], job["size"]
        temp = ROOT / (key + ".part")
        try:
            with request("audio/" + key) as response:
                if int(response.getheader("Content-Length")) != size:
                    raise ValueError("size mismatch")
                digest = hashlib.sha256()
                start = time.monotonic()
                with temp.open("xb") as out:
                    while out.tell() < size:
                        if time.monotonic() >= self.next_poll:
                            jobs = self.poll(1)["jobs"]
                            if (not any(j["key"] == key for j in jobs)
                                    or (not job["urgent"] and any(j["urgent"] and j["key"] not in self.until for j in jobs))):
                                return
                        block = response.read(min(131072, size - out.tell()))
                        if not block:
                            raise IOError("incomplete")
                        out.write(block)
                        self.pulled += len(block)
                        digest.update(block)
                        time.sleep(max(0, start + out.tell() / RATE - time.monotonic()))
                if digest.hexdigest() != response.getheader("X-MC-SHA256"):
                    raise ValueError("digest mismatch")
            temp.replace(ROOT / key)
        finally:
            temp.unlink(missing_ok=True)

    def run(self):
        for path in ROOT.glob("*.part"):
            if KEY.fullmatch(path.stem):
                path.unlink()
        while True:
            key = None
            try:
                plan = self.poll()
                self.until = {k: v for k, v in self.until.items() if v > time.monotonic()}
                for job in plan["jobs"]:
                    key = job["key"]
                    if not KEY.fullmatch(key) or key in self.until or not 0 < job["size"] <= LIMIT:
                        continue
                    if reserve(inventory(), job["size"], set(plan["protect"])):
                        self.fill(job)
                    else:
                        self.until[key] = time.monotonic() + 60
                    break
            except Exception as exc:
                self.errors += 1
                if key:
                    self.until[key] = time.monotonic() + 60
                print("Cache poll or transfer failed", type(exc).__name__, str(exc)[:110], flush=True)
            time.sleep(3)


if __name__ == "__main__":
    Worker().run()
