"""IPv4 SSH relay with one loopback destination and no shell or tunnelling extras."""

import asyncio
import http.client
import json
import logging
import re
import socket
import ssl
import sys
from pathlib import Path

import asyncssh

HOME_USER = "musiccloud-home"
PHONE_USER = re.compile(r"mc-([0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12})\Z")
PASSWORD = re.compile(r"[A-Za-z0-9_-]{43}\Z")
LOOPBACK = "127.0.0.1"
RECHECK_SECONDS = 10
RECHECK_GRACE_SECONDS = 30


class HomeHTTPS(http.client.HTTPSConnection):
    def __init__(self, host, port, context):
        super().__init__(host, timeout=4, context=context)
        self.relay_port = port

    def connect(self):
        sock = socket.create_connection((LOOPBACK, self.relay_port), self.timeout)
        try:
            self.sock = self._context.wrap_socket(sock, server_hostname=self.host)
        except BaseException:
            sock.close()
            raise


class Relay:
    def __init__(self, config_file):
        config = json.loads(config_file.read_text(encoding="utf-8"))
        state = config_file.parent
        self.tls_host = config["https_host"]
        self.listen_host = config.get("listen_host", "0.0.0.0")
        self.port = int(config["ssh_port"])
        self.relay_port = int(config["relay_port"])
        self.home_key = asyncssh.read_public_key(state / "home.pub").public_data
        self.host_key = state / "ssh_host_ecdsa_key"
        self.token = (state / "relay-token").read_text(encoding="ascii").strip()
        self.tls_context = ssl.create_default_context(cafile=str(state / "ca.pem"))
        self.slots = asyncio.Semaphore(12)

    async def allowed(self, identity, password, new_connection=False):
        async with self.slots:
            return await asyncio.to_thread(self._lookup, identity, password, new_connection)

    def _lookup(self, identity, password, new_connection):
        connection = HomeHTTPS(self.tls_host, self.relay_port, self.tls_context)
        try:
            connection.request("POST", "/api/android-relay/authorize", body=json.dumps({
                "id": identity, "password": password, "new_connection": new_connection,
            }), headers={
                "Authorization": "Bearer " + self.token,
                "Content-Type": "application/json", "Connection": "close",
            })
            return connection.getresponse().status
        except (OSError, http.client.HTTPException):
            return 503
        finally:
            connection.close()


class RestrictedSSH(asyncssh.SSHServer):
    def __init__(self, relay):
        self.relay = relay
        self.user = ""
        self.phone_id = None
        self.password = None
        self.recheck = None

    def connection_made(self, conn):
        self.conn = conn

    def connection_lost(self, exc):
        if self.recheck:
            self.recheck.cancel()

    def begin_auth(self, username):
        self.user = username
        return True

    def public_key_auth_supported(self):
        return self.user == HOME_USER

    def validate_public_key(self, username, key):
        return username == HOME_USER and key.public_data == self.relay.home_key

    def password_auth_supported(self):
        return PHONE_USER.fullmatch(self.user) is not None

    async def validate_password(self, username, password):
        match = PHONE_USER.fullmatch(username)
        if match is None or PASSWORD.fullmatch(password) is None:
            return False
        identity = match[1]
        result = await self.relay.allowed(identity, password, new_connection=True)
        if result == 204:
            self.phone_id, self.password = identity, password
            return True
        if result != 401:
            self.conn.send_auth_banner("MUSICCLOUD_HOME_UNREACHABLE\n")
        return False

    def auth_completed(self):
        if self.phone_id:
            self.recheck = asyncio.create_task(self._check_connected_phone())

    async def _check_connected_phone(self):
        clock = asyncio.get_running_loop().time
        last_verified = clock()
        while True:
            await asyncio.sleep(RECHECK_SECONDS)
            result = await self.relay.allowed(self.phone_id, self.password)
            if result == 204:
                last_verified = clock()
            elif result < 500 or clock() - last_verified >= RECHECK_GRACE_SECONDS:
                self.conn.close()
                return

    def server_requested(self, listen_host, listen_port):
        return self.user == HOME_USER and (listen_host, listen_port) == (LOOPBACK, self.relay.relay_port)

    def connection_requested(self, dest_host, dest_port, orig_host, orig_port):
        return self.phone_id is not None and (dest_host, dest_port) == (LOOPBACK, self.relay.relay_port)


async def main(config_file):
    relay = Relay(config_file)
    acceptor = await asyncssh.listen(
        relay.listen_host, relay.port, family=socket.AF_INET,
        server_factory=lambda: RestrictedSSH(relay), server_host_keys=[relay.host_key],
        login_timeout=15, keepalive_interval=20, keepalive_count_max=3,
        kbdint_auth=False, gss_auth=False, gss_kex=False,
    )
    logging.info("MusicCloud SSH relay listening on IPv4 port %d", relay.port)
    await acceptor.wait_closed()


if __name__ == "__main__":
    logging.basicConfig(level=logging.WARNING)
    asyncio.run(main(Path(sys.argv[1])))
