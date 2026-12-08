import hmac
import re
from ipaddress import ip_address
from pathlib import Path

from starlette.datastructures import Headers
from starlette.responses import PlainTextResponse


class PublicProxyHeaders:
    """Accept client addresses only from the authenticated public reverse proxy."""

    def __init__(self, app, secret_file: Path | None = None):
        self.app = app
        self.token = None
        if secret_file:
            relay_token = secret_file.read_bytes().strip()
            if not re.fullmatch(rb"[A-Za-z0-9_-]{43}", relay_token):
                raise ValueError("The MusicCloud relay token is invalid")
            self.token = hmac.new(relay_token, b"musiccloud-public-proxy-v1", "sha256").hexdigest().encode("ascii")

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        headers = Headers(scope=scope)
        tokens = headers.getlist("x-musiccloud-proxy-token")
        if not tokens:
            await self.app(scope, receive, send)
            return

        if (not self.token or len(tokens) != 1 or not scope.get("client")
                or scope["client"][0] not in {"127.0.0.1", "::1"}
                or not hmac.compare_digest(tokens[0].encode("latin-1"), self.token)):
            await PlainTextResponse("Untrusted MusicCloud proxy", status_code=403)(scope, receive, send)
            return

        addresses = headers.getlist("x-real-ip")
        try:
            if len(addresses) != 1:
                raise ValueError("Expected one client address")
            client_ip = str(ip_address(addresses[0]))
        except ValueError:
            await PlainTextResponse("Invalid client address", status_code=400)(scope, receive, send)
            return

        forwarded_scope = {**scope, "client": (client_ip, 0), "headers": [
            (name, value) for name, value in scope["headers"] if name != b"x-musiccloud-proxy-token"
        ]}
        await self.app(forwarded_scope, receive, send)
