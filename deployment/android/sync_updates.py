"""Keep the HTTPS update directory synchronized with the latest GitHub Release."""

import hashlib
import json
import re
import shutil
import tempfile
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import urlopen

REPOSITORY = "zsy2009/LocalMusic1"
METADATA = "musiccloud-update.json"
MAX_MANIFEST = 48 * 1024
MAX_APK = 256 * 1024 * 1024
VERSION = re.compile(r"[0-9]{1,5}(?:\.[0-9]{1,5}){2}")
FILENAME = re.compile(r"MusicCloud-[0-9]{8}-v[0-9.]+\.apk")
SHA256 = re.compile(r"[0-9a-f]{64}")
STATE = Path("/var/lib/musiccloud-updates")


def validate(data):
    if not isinstance(data, dict):
        raise ValueError("Invalid update manifest")
    code, version, notes, digest, name, size = (
        data.get(key) for key in ("versionCode", "versionName", "notes", "sha256", "filename", "size")
    )
    if (type(code) is not int or not 0 < code <= 2_100_000_000
            or not isinstance(version, str) or not VERSION.fullmatch(version)
            or not isinstance(notes, str) or not notes.strip() or len(notes) > 8000
            or not isinstance(digest, str) or not SHA256.fullmatch(digest)
            or not isinstance(name, str) or not FILENAME.fullmatch(name) or not name.endswith(f"-v{version}.apk")
            or type(size) is not int or not 0 < size <= MAX_APK):
        raise ValueError("Invalid update manifest")
    return data


def read_manifest(raw):
    if len(raw) > MAX_MANIFEST:
        raise ValueError("Update manifest is too large")
    return validate(json.loads(raw))


def apk_path(release):
    return Path(release["sha256"], release["filename"])


def download(url, destination, size, digest):
    checksum = hashlib.sha256()
    length = 0
    with urlopen(url, timeout=20) as response, destination.open("wb") as output:
        while chunk := response.read(256 * 1024):
            length += len(chunk)
            if length > size:
                raise ValueError("APK exceeds its advertised size")
            checksum.update(chunk)
            output.write(chunk)
    if length != size or checksum.hexdigest() != digest:
        raise ValueError("APK checksum or size mismatch")


def prune(state, current):
    for directory in state.glob("release-*"):
        if directory != current and directory.is_dir() and not directory.is_symlink():
            shutil.rmtree(directory)


def sync(state=STATE, repository=REPOSITORY):
    base = f"https://github.com/{repository}/releases"
    live = state / "current"
    prune(state, live.resolve())
    try:
        with urlopen(f"{base}/latest/download/{METADATA}", timeout=15) as response:
            raw = response.read(MAX_MANIFEST + 1)
    except HTTPError as error:
        if error.code == 404:
            return
        raise
    release = read_manifest(raw)
    relative_apk = apk_path(release)
    if live.is_dir():
        current = read_manifest((live / "latest.json").read_bytes())
        if current["versionCode"] >= release["versionCode"]:
            return

    stage = Path(tempfile.mkdtemp(prefix="release-", dir=state))
    link = state / ".next"
    try:
        staged_apk = stage / relative_apk
        staged_apk.parent.mkdir()
        tag = "v" + release["versionName"]
        download(f"{base}/download/{tag}/{staged_apk.name}", staged_apk, release["size"], release["sha256"])
        staged_apk.chmod(0o644)
        staged_apk.parent.chmod(0o755)
        manifest = stage / "latest.json"
        manifest.write_bytes(raw)
        manifest.chmod(0o644)
        stage.chmod(0o755)

        # Metadata and APK become visible together. Open downloads can finish on the old inode.
        link.unlink(missing_ok=True)
        link.symlink_to(stage.name, target_is_directory=True)
        link.replace(live)
    finally:
        link.unlink(missing_ok=True)
        prune(state, live.resolve())
    print(f"Serving {release['filename']}", flush=True)


if __name__ == "__main__":
    import fcntl

    with (STATE / "sync.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        sync()
