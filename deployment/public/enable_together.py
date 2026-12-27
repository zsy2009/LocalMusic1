"""Enable the MusicCloud Upgrade headers on the relay. Preview by default."""
import argparse
import difflib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

SITE = Path("/etc/nginx/conf.d/music.yuzusoft.cn.https.conf")
MAPS = """map "$uri:$http_upgrade" $musiccloud_upgrade {
    default "";
    ~*^/api/ws:websocket$ websocket;
}
map $musiccloud_upgrade $musiccloud_connection {
    default "";
    websocket upgrade;
}

"""
OLD = '        proxy_set_header Connection "";'
NEW = """        proxy_set_header Upgrade $musiccloud_upgrade;
        proxy_set_header Connection $musiccloud_connection;"""


def upgrade(text):
    if MAPS in text and NEW in text:
        return text
    for required in ("server_name music.yuzusoft.cn;", "proxy_pass https://127.0.0.1:18443;",
                     "proxy_http_version 1.1;", "proxy_ssl_verify on;", "proxy_set_header X-Real-IP $remote_addr;",
                     "include /etc/musiccloud-public/proxy-token.conf;", OLD):
        if text.count(required) != 1:
            raise ValueError("Expected the standard, authenticated MusicCloud HTTPS site")
    if "proxy_set_header Upgrade" in text or "$musiccloud_" in text:
        raise ValueError("Existing custom Upgrade rules require manual review")
    return MAPS + text.replace(OLD, NEW)


def replace(path, contents):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as output:
        tmp = Path(output.name)
        output.write(contents)
    try:
        stat = path.stat()
        os.chown(tmp, stat.st_uid, stat.st_gid)
        shutil.copymode(path, tmp)
        tmp.replace(path)
    finally:
        tmp.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply", action="store_true", help="Back up, validate and gracefully reload the relay")
    args = parser.parse_args()
    if SITE.is_symlink() or not SITE.is_file():
        raise ValueError("Expected a regular HTTPS site configuration")
    original = SITE.read_bytes()
    source = original.decode()
    candidate = upgrade(source)
    if source == candidate:
        print("Together configuration already installed")
        subprocess.run(["nginx", "-t"], check=True)
        return
    print("".join(difflib.unified_diff(source.splitlines(True), candidate.splitlines(True), n=0)))
    if not args.apply:
        print("Preview only. Use --apply after reviewing the changes.")
        return
    subprocess.run(["nginx", "-t"], check=True)
    backup = Path(tempfile.mkdtemp(prefix="musiccloud-backup-", dir="/var/backups")) / SITE.name
    shutil.copy2(SITE, backup)
    print("Backup", backup, flush=True)
    if SITE.read_bytes() != original or backup.read_bytes() != original:
        raise RuntimeError("Site changed during preparation")
    replace(SITE, candidate.encode())
    try:
        subprocess.run(["nginx", "-t"], check=True)
        subprocess.run(["systemctl", "reload", "nginx"], check=True)
    except BaseException:
        replace(SITE, original)
        subprocess.run(["nginx", "-t"], check=True)
        subprocess.run(["systemctl", "reload", "nginx"], check=True)
        raise


if __name__ == "__main__":
    main()
