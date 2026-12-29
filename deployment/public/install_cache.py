"""Deploy from a verified zip containing this script and cache_worker.py."""
import hmac
import os
import shutil
import subprocess
import tempfile
import time
from pathlib import Path

SITE = Path("/etc/nginx/conf.d/music.yuzusoft.cn.https.conf")
WORKER = Path("/opt/musiccloud-edge/cache_worker.py")
UNIT = Path("/etc/systemd/system/musiccloud-edge.service")
TOKEN = Path("/etc/musiccloud-public/edge-token")
SERVICE = """[Unit]
Description=MusicCloud audio prefetch
After=network-online.target

[Service]
User=nginx
CacheDirectory=musiccloud-edge
CacheDirectoryMode=0700
LoadCredential=token:/etc/musiccloud-public/edge-token
LoadCredential=ca.pem:/etc/musiccloud-android/ca.pem
ExecStart=/usr/bin/python3 -u /opt/musiccloud-edge/cache_worker.py
Restart=on-failure
RestartSec=10
NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
MemoryMax=160M
UMask=0077

[Install]
WantedBy=multi-user.target
"""


def render(site):
    if "# MusicCloud edge v1" in site:
        return site
    marker = "    location / {"
    if site.count(marker) != 1:
        raise ValueError("Unexpected site")
    prefix, tail = site.split(marker)
    body, rest = tail.split("\n    }", 1)
    upstream = "proxy_pass https://127.0.0.1:18443;"
    if upstream not in body or "proxy_ssl_verify on;" not in body or "proxy-token.conf" not in body:
        raise ValueError("Unexpected relay configuration")
    fallback = body.replace(upstream, "proxy_pass https://127.0.0.1:18443$request_uri;")
    return prefix + """    # MusicCloud edge v1
    location ^~ /_mc_pull/ { return 404; }
    location ^~ /_mc_audio/ {
        internal;
        alias /var/cache/musiccloud-edge/;
        error_page 403 404 = @mc_origin;
        add_header Cache-Control "private, max-age=300";
        add_header Access-Control-Allow-Origin "*";
        add_header X-MusicCloud-Quality original;
        add_header X-MusicCloud-Cache HIT;
        sendfile on;
        max_ranges 1;
    }
    location @mc_origin {
        proxy_set_header X-MC-Edge "";
""" + fallback + """
    }
    location / {
        proxy_set_header X-MC-Edge 1;
""" + body + "\n    }" + rest


def run(*args):
    subprocess.run(args, check=True)


def install(payload):
    site = render(SITE.read_text())
    backup = Path(tempfile.mkdtemp(prefix="musiccloud-edge-", dir="/var/backups"))
    print("Backup", backup, flush=True)
    files = (SITE, WORKER, UNIT, TOKEN)
    for path in files:
        if path.exists():
            shutil.copy2(path, backup / path.name)
    secret = Path("/etc/musiccloud-android/relay-token").read_bytes().strip()
    proxy = hmac.new(secret, b"musiccloud-public-proxy-v1", "sha256").hexdigest()
    WORKER.parent.mkdir(exist_ok=True)
    try:
        with tempfile.NamedTemporaryFile(dir=TOKEN.parent, delete=False) as tmp:
            tmp.write(hmac.new(proxy.encode(), b"musiccloud-cache-v1", "sha256").hexdigest().encode())
        os.replace(tmp.name, TOKEN)
        WORKER.write_bytes(payload)
        UNIT.write_text(SERVICE)
        SITE.write_text(site)
        run("nginx", "-t")
        run("systemctl", "daemon-reload")
        run("systemctl", "restart", UNIT.name)
        time.sleep(4)
        run("systemctl", "is-active", UNIT.name)
        run("systemctl", "reload", "nginx")
        run("systemctl", "enable", UNIT.name)
    except Exception:
        subprocess.run(["systemctl", "stop", UNIT.name])
        for path in files:
            old = backup / path.name
            if old.exists():
                shutil.copy2(old, path)
            else:
                path.unlink(missing_ok=True)
        run("systemctl", "daemon-reload")
        run("systemctl", "reload", "nginx")
        if UNIT.exists():
            run("systemctl", "start", UNIT.name)
        raise
    print("MusicCloud edge installed", flush=True)


if __name__ == "__main__":
    install(Path(__file__).with_name("cache_worker.py").read_bytes())
